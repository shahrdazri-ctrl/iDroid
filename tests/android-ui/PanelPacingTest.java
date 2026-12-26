// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import static org.junit.Assert.*;

import android.view.VelocityTracker;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;
import org.robolectric.util.ReflectionHelpers;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {36, 37}, qualifiers = "en-rUS-w360dp-h772dp-xxhdpi")
@LooperMode(LooperMode.Mode.PAUSED)
public class PanelPacingTest {
    private PanelView phone() {
        PanelView panel = new PanelView(Robolectric.buildActivity(MainActivity.class).get());
        ReflectionHelpers.setField(panel, "requestedHz", 120);
        ReflectionHelpers.setField(panel, "appliedHz", 120);
        ReflectionHelpers.setField(panel, "saverOn", false);
        return panel;
    }

    @Test public void homeAndScrollUseTheLiveRateDuringPressureAndRecovery() {
        PanelView panel = phone();
        assertEquals(120, panel.gestureRate(true));
        assertEquals(0, panel.gestureRate(false));
        ReflectionHelpers.setField(panel, "velocity", VelocityTracker.obtain());
        // Thermal callbacks can arrive before the display switches modes.
        panel.setRuntimeLimit(60);
        assertNull(ReflectionHelpers.getField(panel, "velocity"));
        assertEquals(0, panel.gestureRate(true));
        panel.setRuntimeLimit(30);
        assertEquals(0, panel.gestureRate(true));
        ReflectionHelpers.setField(panel, "appliedHz", 60);
        panel.setRuntimeLimit(0);
        assertEquals(0, panel.gestureRate(true));
        ReflectionHelpers.setField(panel, "appliedHz", 120);
        assertEquals(120, panel.gestureRate(true));
    }

    @Test public void batterySaverAndUserRefreshChoicesRemainIndependent() {
        PanelView panel = phone();
        ReflectionHelpers.setField(panel, "saverOn", true);
        assertEquals(0, panel.gestureRate(true));
        ReflectionHelpers.setField(panel, "saverOn", false);
        ReflectionHelpers.setField(panel, "velocity", VelocityTracker.obtain());
        ReflectionHelpers.callInstanceMethod(panel, "applyRate",
                ReflectionHelpers.ClassParameter.from(int.class, 60));
        assertNull(ReflectionHelpers.getField(panel, "velocity"));
        assertEquals(0, panel.gestureRate(true));
        // An ordinary 60 Hz guest still gets its usual fling behavior.
        ReflectionHelpers.setField(panel, "requestedHz", 60);
        assertEquals(60, panel.gestureRate(true));
        panel.clearFailure(true);
        assertEquals(0, panel.gestureRate(true));
    }
}
