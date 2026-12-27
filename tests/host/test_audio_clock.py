# SPDX-License-Identifier: GPL-3.0-or-later
"""Exercise the production HAL clock with a controlled Mach time source."""

from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


DRIVER = Path(__file__).resolve().parents[2] / "guest/audio/idroid_audio.c"


def driver_clock():
    source = DRIVER.read_text()
    state = source[source.index("static pthread_mutex_t gLock"):source.index("static int gSpeaker")]
    methods = source[source.index("static int device_index("):source.index("static OSStatus WillDoIOOperation(")]
    return PREAMBLE + state + methods + SCENARIO


PREAMBLE = r"""
#include <assert.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stdint.h>
#include <unistd.h>
typedef uint64_t UInt64;
typedef uint32_t UInt32, AudioObjectID;
typedef int OSStatus;
typedef double Float64;
typedef void *AudioServerPlugInDriverRef;
enum { kSpeaker, kActuator, kInput, kDeviceCount, kPeriodFrames = 4800,
       kAudioHardwareNoError = 0, kAudioHardwareBadObjectError = -1 };
enum { kObjDevice = 2, kObjInput, kObjActuator };
static UInt64 ticks;
static UInt64 mach_absolute_time(void) { return ticks; }
static int gMic = -1;
static bool mic_available(void) { return true; }
static bool is_apple_tv(void) { return false; }
static void haptic_open(void) {}
#define os_log(log, fmt, dev, client, running) ((void)(running))
// A real-time callback cannot block behind a control thread. Make any
// attempt to acquire that busy lock fail immediately and reproducibly.
#define pthread_mutex_lock(lock) assert(pthread_mutex_trylock(lock) == 0)
"""

SCENARIO = r"""
static UInt64 stamp(AudioObjectID d, UInt64 sample, UInt64 host) {
  Float64 out;
  UInt64 at, seed;
  assert(!GetZeroTimeStamp(NULL, d, 1, &out, &at, &seed));
  assert(out == sample && at == host && seed);
  return seed;
}

int main(void) {
  gHostTicksPerFrame = 500;  // 24 MHz, 48 kHz
  const UInt64 start = (1ull << 53) + 17, period = 2400000;
  ticks = start;
  assert(!StartIO(NULL, kObjDevice, 1));
  const UInt64 seed = stamp(kObjDevice, 0, start);
  ticks += period - 1;
  assert(!StartIO(NULL, kObjDevice, 2));
  assert(stamp(kObjDevice, 0, start) == seed);
  ++ticks;
  assert(stamp(kObjDevice, 4800, ticks) == seed);
#if !IDROID_AUDIO_MAC
  assert(!StartIO(NULL, kObjInput, 3));
  stamp(kObjInput, 0, ticks);
#endif
  assert(!StopIO(NULL, kObjDevice, 1));
  ticks = start + period * 12001 + 1;
  // Simulate a haptic reopen or microphone drain in progress.
  pthread_mutex_lock(&gLock);
  assert(stamp(kObjDevice, 4800 * 12001, ticks - 1) == seed);
#if !IDROID_AUDIO_MAC
  stamp(kObjInput, 4800 * 12000, ticks - 1);
#endif
  pthread_mutex_unlock(&gLock);
  assert(!StopIO(NULL, kObjDevice, 2));
  assert(!StartIO(NULL, kObjDevice, 4));
  assert(stamp(kObjDevice, 0, ticks) != seed);
  assert(GetZeroTimeStamp(NULL, 123, 0, NULL, NULL, NULL) == kAudioHardwareBadObjectError);
}
"""


@unittest.skipUnless(shutil.which("cc"), "requires a C compiler")
class AudioClock(unittest.TestCase):
    def test_callback_under_contention_and_after_a_restart(self):
        with tempfile.TemporaryDirectory() as tmp:
            binary = Path(tmp) / "clock"
            for mac in (0, 1):
                with self.subTest(mac=mac):
                    subprocess.run(["cc", "-x", "c", "-std=c11", "-pthread", "-O2", f"-DIDROID_AUDIO_MAC={mac}",
                                    "-", "-o", binary], input=driver_clock(), text=True, check=True)
                    subprocess.run([binary], cwd=tmp, check=True, timeout=5)


if __name__ == "__main__":
    unittest.main()
