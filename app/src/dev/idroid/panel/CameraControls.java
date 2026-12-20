// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.graphics.Rect;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.MeteringRectangle;
import android.util.Range;
import android.util.Rational;

/** Optional metering and exposure hints for the current logical sensor. */
final class CameraControls {
    private int focus = -1, exposure = -1, thirds;

    // Single bytes on the existing shutter channel. A partial write cannot
    // turn a control parameter into a shutter. Coordinates are in sensor space.
    boolean change(int command) {
        // Repeated metering points during a drag can quantize to the same
        // region. Avoid rebuilding and resubmitting the repeating request.
        if (command >= 64 && command < 128 && focus != command - 64) focus = command - 64;
        else if (command >= 128 && command < 192 && exposure != command - 128) exposure = command - 128;
        else if (command >= 20 && command <= 44 && thirds != command - 32) thirds = command - 32;
        else return false;
        return true;
    }

    private static MeteringRectangle[] region(Rect sensor, int point) {
        int w = Math.max(1, sensor.width() / 8), h = Math.max(1, sensor.height() / 8);
        return new MeteringRectangle[]{new MeteringRectangle(sensor.left + w * (point % 8),
                sensor.top + h * (point / 8), w, h, MeteringRectangle.METERING_WEIGHT_MAX)};
    }

    void apply(CameraCharacteristics info, CaptureRequest.Builder b) {
        if (info == null) return;
        if (thirds != 0) {
            Range<Integer> range = info.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
            Rational step = info.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP);
            if (range != null && step != null && step.floatValue() > 0)
                b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION,
                        range.clamp(Math.round(thirds / (3 * step.floatValue()))));
        }
        if (focus < 0 && exposure < 0) return;
        Rect sensor = info.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        if (sensor == null || sensor.width() < 8 || sensor.height() < 8) return;
        Integer af = info.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF);
        Integer ae = info.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE);
        if (focus >= 0 && af != null && af > 0) {
            int[] modes = info.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
            if (modes != null) for (int mode : modes)
                if (mode == CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE) {
                    b.set(CaptureRequest.CONTROL_AF_MODE, mode);
                    break;
                }
            b.set(CaptureRequest.CONTROL_AF_REGIONS, region(sensor, focus));
        }
        if (exposure >= 0 && ae != null && ae > 0)
            b.set(CaptureRequest.CONTROL_AE_REGIONS, region(sensor, exposure));
    }
}
