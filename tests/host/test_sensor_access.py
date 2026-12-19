# SPDX-License-Identifier: GPL-3.0-or-later
"""Exercise panel sensor registration when a service denies just one source."""
from pathlib import Path
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
STUBS = {
    "android.os.Handler": "class Handler {}",
    "android.util.Log": "class Log {public static int w(String t, String m, Throwable e) {return 0;}}",
    "android.hardware.SensorEventListener": "interface SensorEventListener {}",
    "android.hardware.Sensor": """class Sensor {
        public static final int TYPE_ALL=-1;
        public int getType() {return 1;}
    }""",
    "android.hardware.SensorManager": """class SensorManager {
        public boolean offline;
        public int interval, latency, released;
        public Sensor getDefaultSensor(int type) {
            if (type == 5) throw new SecurityException();
            return new Sensor();
        }
        public java.util.List<Sensor> getSensorList(int type) {throw new IllegalStateException();}
        public boolean registerListener(SensorEventListener l, Sensor s, int us, int max, android.os.Handler h) {
            if (offline) throw new IllegalArgumentException();
            interval = us; latency = max;
            return true;
        }
        public void unregisterListener(SensorEventListener l) {throw new IllegalStateException();}
        public void unregisterListener(SensorEventListener l, Sensor s) {released++;}
    }""",
}

CHECK = """
package dev.idroid.panel;
import android.hardware.*;
public final class Check {
    public static void main(String[] args) {
        SensorManager m = new SensorManager();
        SensorEventListener l = new SensorEventListener() {};
        assert SensorAccess.get(null, 2) == null;
        assert SensorAccess.list(m).isEmpty();
        assert SensorAccess.get(m, 5) == null;
        Sensor working = SensorAccess.get(m, 1);
        assert working != null;
        m.offline = true;
        assert !SensorAccess.listen(m, l, working, 5000, 0, null);
        m.offline = false;
        assert SensorAccess.listen(m, l, working, 10000, 20000, null);
        assert m.interval == 10000 && m.latency == 20000;
        SensorAccess.stop(m, l, null);
        SensorAccess.stop(m, l, working);
        assert m.released == 1;
    }
}
"""


class SensorRegistration(unittest.TestCase):
    def test_failure_is_local(self):
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            for key, body in STUBS.items():
                package, name = key.rsplit(".", 1)
                (folder / (name + ".java")).write_text(f"package {package}; public {body}\n")
            (folder / "Check.java").write_text(CHECK)
            source = ROOT / "app/src/dev/idroid/panel/SensorAccess.java"
            subprocess.run(["javac", "--release", "8", "-d", folder, *folder.glob("*.java"), source], check=True)
            subprocess.run(["java", "-ea", "-cp", folder, "dev.idroid.panel.Check"], check=True)
