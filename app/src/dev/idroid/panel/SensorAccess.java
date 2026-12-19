// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.hardware.Sensor;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Handler;
import android.util.Log;

import java.util.Collections;
import java.util.List;

/** Isolate an unavailable sensor from the panel, its socket and the other sensors. */
final class SensorAccess {
    private SensorAccess() {}

    static Sensor get(SensorManager manager, int type) {
        if (manager == null) return null;
        try { return manager.getDefaultSensor(type); }
        catch (RuntimeException e) {
            Log.w("iDroid", "Sensor type " + type + " unavailable", e);
            return null;
        }
    }

    static List<Sensor> list(SensorManager manager) {
        if (manager == null) return Collections.emptyList();
        try { return manager.getSensorList(Sensor.TYPE_ALL); }
        catch (RuntimeException e) {
            Log.w("iDroid", "Sensor inventory unavailable", e);
            return Collections.emptyList();
        }
    }

    static boolean listen(SensorManager manager, SensorEventListener listener, Sensor sensor,
                          int interval, int latency, Handler handler) {
        if (manager == null || sensor == null) return false;
        try { return manager.registerListener(listener, sensor, interval, latency, handler); }
        catch (RuntimeException e) {
            Log.w("iDroid", "Cannot start sensor type " + sensor.getType(), e);
            return false;
        }
    }

    static void stop(SensorManager manager, SensorEventListener listener, Sensor sensor) {
        if (manager == null) return;
        try {
            if (sensor == null) manager.unregisterListener(listener);
            else manager.unregisterListener(listener, sensor);
        } catch (RuntimeException e) {
            Log.w("iDroid", "Sensor service unavailable during shutdown", e);
        }
    }
}
