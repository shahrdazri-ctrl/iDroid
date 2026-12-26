// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

/**
 * Effective pixel pitch in micrometres for the configured SensorWidth x SensorHeight geometry.
 * Camera2 reports SENSOR_INFO_PHYSICAL_SIZE for the full sensor array, while fwprep configures
 * FigCaptureStreamFormats with the chosen still/output size (often downscaled or aspect-cropped).
 */
final class CameraLensGeometry {
    private CameraLensGeometry() {}

    // Nominal S23 Ultra optics for when Camera2 withholds part of the
    // calibration. Model a 4:3 active area and rectilinear diagonal angle.
    // Use these estimates only for missing fields, never for sensor control.
    // Sources and limitations are in guest/camera/README.md.
    enum S23Lens {
        BACK(200, .60, 85, 1.7),
        ULTRA_WIDE(12, 1.40, 120, 2.2),
        FRONT(12, 1.12, 80, 2.2);

        final double widthMm, aperture;
        private final double diagonalFactor;

        S23Lens(int megapixels, double pitchUm, int fieldOfView, double aperture) {
            widthMm = Math.sqrt(megapixels * 4.0 / 3.0) * pitchUm;
            this.aperture = aperture;
            diagonalFactor = .5 / Math.tan(Math.toRadians(fieldOfView * .5));
        }

        double nominalFocalLength(double width, double height) {
            double diagonal = width > 0 && height > 0 && Double.isFinite(width) && Double.isFinite(height)
                    ? Math.hypot(width, height) : 1.25 * widthMm;
            return diagonal * diagonalFactor;
        }

        double nominalPixelSizeUm(int width, int height) {
            return effectivePixelSizeUm(widthMm, widthMm * .75, width, height);
        }
    }

    static float firstPositive(float[] values) {
        if (values != null) for (float value : values)
            if (value > 0 && Float.isFinite(value)) return value;
        return 0;
    }

    static double effectivePixelSizeUm(double physWidthMm, double physHeightMm,
                                       int sensorWidthPx, int sensorHeightPx) {
        if (!(physWidthMm > 0.0) || !(physHeightMm > 0.0)
                || !Double.isFinite(physWidthMm) || !Double.isFinite(physHeightMm)
                || sensorWidthPx <= 0 || sensorHeightPx <= 0) {
            return 0.0;
        }
        double longPhys = Math.max(physWidthMm, physHeightMm);
        double shortPhys = Math.min(physWidthMm, physHeightMm);
        double longPx = Math.max(sensorWidthPx, sensorHeightPx);
        double shortPx = Math.min(sensorWidthPx, sensorHeightPx);
        return 1000.0 * Math.min(longPhys / longPx, shortPhys / shortPx);
    }
}
