// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import dev.idroid.panel.CameraLensGeometry.S23Lens;

/** Feed the app's missing-metadata estimates to fwprep on a disposable guest. */
public final class S23LensInventory {
    private static String entry(String name, S23Lens lens) {
        return "\"" + name + "\":{\"width\":1920,\"height\":1080,\"PixelSize\":"
                + lens.nominalPixelSizeUm(1920, 1080) + ",\"FocalLength\":"
                + lens.nominalFocalLength(0, 0) + ",\"LensFNumber\":" + lens.aperture + "}";
    }

    public static void main(String[] args) {
        System.out.println("{" + entry("Back Camera", S23Lens.BACK) + ","
                + entry("Back Ultra Wide Camera", S23Lens.ULTRA_WIDE) + ","
                + entry("Front Camera", S23Lens.FRONT) + "}");
    }
}
