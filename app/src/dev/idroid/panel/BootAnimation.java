// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.graphics.Canvas;
import android.graphics.Paint;

/** Match the fork launcher mark while the guest starts. */
final class BootAnimation {
    static final float INTRO = 1.2f, WIDTH = 64, TOP = -26, BOTTOM = 26;
    private final Paint pen = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float[] strokes = {-12,-19,-28,0, -28,0,-12,19, 12,-19,28,0, 28,0,12,19, 5,-22,-5,22};

    void draw(Canvas c, float cx, float cy, float unit, float t) {
        pen.setStrokeWidth(6);
        pen.setStrokeCap(Paint.Cap.ROUND);
        pen.setColor(0xff60e4c8);
        pen.setAlpha((int)(255 * Math.min(1, Math.max(0, t * 3))));
        c.save();
        c.translate(cx, cy);
        c.scale(unit, unit);
        c.drawLines(strokes, pen);
        c.restore();
    }
}
