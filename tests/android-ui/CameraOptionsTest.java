// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.ActivityManager;
import android.content.Context;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.util.Range;
import android.util.Size;
import android.util.SizeF;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowBuild;
import org.robolectric.shadows.ShadowCameraCharacteristics;
import org.robolectric.shadows.StreamConfigurationMapBuilder;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/** Camera2 inventory on a simulated S23 Ultra. No device or camera permissions. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {36, 37}, qualifiers = "en-rUS-w360dp-h772dp-xxhdpi")
public class CameraOptionsTest {
    private static final long MIB = 1L << 20;
    // Construct Android framework objects inside each Robolectric sandbox.
    private final Size PREVIEW = new Size(1440, 1080);
    private final Size COMPACT = new Size(2048, 1536);
    private final Size LARGE = new Size(4032, 3024);
    private final Size[] FORMATS = {LARGE, new Size(1920, 1080), COMPACT, PREVIEW, new Size(640, 480)};

    private Size selected(Context context, CameraCharacteristics camera) {
        return ReflectionHelpers.callStaticMethod(CameraLink.class, "stillSize",
                ClassParameter.from(Context.class, context),
                ClassParameter.from(CameraCharacteristics.class, camera),
                ClassParameter.from(Size[].class, FORMATS));
    }

    private CameraCharacteristics addSource(Context app, String id, int facing) {
        CameraCharacteristics camera = ShadowCameraCharacteristics.newCameraCharacteristics();
        shadowOf(camera).set(CameraCharacteristics.LENS_FACING, facing);
        shadowOf(camera).set(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES,
                new int[]{CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE});
        StreamConfigurationMapBuilder map = StreamConfigurationMapBuilder.newBuilder();
        map.addOutputSize(ImageFormat.YUV_420_888, new Size(1920, 1080));
        shadowOf(camera).set(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP, map.build());
        shadowOf(app.getSystemService(CameraManager.class)).addCamera(id, camera);
        return camera;
    }

    @Test public void s23LensInventorySurvivesMissingPhysicalCameraAccess() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        ShadowBuild.setManufacturer("samsung");
        ShadowBuild.setDevice("dm3q");
        ShadowBuild.setModel("SM-S918B");
        CameraCharacteristics back = addSource(app, "0", CameraCharacteristics.LENS_FACING_BACK);
        shadowOf(back).set(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE, new Range<>(.6f, 30f));
        addSource(app, "1", CameraCharacteristics.LENS_FACING_FRONT);
        JSONObject lenses = CameraLink.capabilities(app);
        assertEquals(3, lenses.length());
        for (String name : new String[]{"Back Camera", "Front Camera", CameraLink.ULTRA_WIDE}) {
            JSONObject lens = lenses.getJSONObject(name);
            assertEquals(1920, lens.getInt("width"));
            assertEquals(1080, lens.getInt("height"));
            assertTrue(lens.getDouble("PixelSize") > 0);
            assertTrue(lens.getDouble("FocalLength") > 0);
            assertEquals("Back Camera".equals(name) ? 1.7 : 2.2, lens.getDouble("LensFNumber"), .001);
            assertFalse(lens.has("hasAutoFocus"));
        }
        assertFalse(CameraLink.capabilities(app, true).has(CameraLink.ULTRA_WIDE));
        ShadowBuild.setModel("SM-S911B");
        ShadowBuild.setDevice("dm1q");
        assertFalse(CameraLink.capabilities(app).getJSONObject("Back Camera").has("FocalLength"));
    }

    @Test public void malformedOptionalValueDoesNotEraseOtherLensData() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        ShadowBuild.setManufacturer("samsung");
        ShadowBuild.setDevice("SC-52D");
        ShadowBuild.setModel("SC-52D");
        CameraCharacteristics camera = addSource(app, "0", CameraCharacteristics.LENS_FACING_BACK);
        shadowOf(camera).set(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE, new SizeF(9.6f, 7.2f));
        shadowOf(camera).set(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES, new float[]{Float.NaN});
        shadowOf(camera).set(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS, new float[]{6.25f});
        shadowOf(camera).set(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE, 0f);
        JSONObject back = CameraLink.capabilities(app).getJSONObject("Back Camera");
        assertEquals(6.25, back.getDouble("FocalLength"), .001);
        assertEquals(5., back.getDouble("PixelSize"), .001);
        assertEquals(1.7, back.getDouble("LensFNumber"), .001);
        assertFalse(back.getBoolean("hasAutoFocus"));
    }

    @Test public void onlyOptInWithFreeMemory() {
        Context app = RuntimeEnvironment.getApplication();
        ShadowBuild.setManufacturer("samsung");
        ShadowBuild.setDevice("dm3q");
        ShadowBuild.setModel("SM-S918B");
        ActivityManager manager = app.getSystemService(ActivityManager.class);
        ActivityManager.MemoryInfo memory = new ActivityManager.MemoryInfo();
        memory.totalMem = 7512 * MIB;
        memory.availMem = 2856 * MIB;
        memory.threshold = 800 * MIB;
        shadowOf(manager).setMemoryInfo(memory);
        CameraCharacteristics camera = ShadowCameraCharacteristics.newCameraCharacteristics();
        StreamConfigurationMapBuilder map = StreamConfigurationMapBuilder.newBuilder();
        for (Size size : FORMATS) {
            map.addOutputSize(ImageFormat.YUV_420_888, size);
            // The builder takes HAL formats. Camera2 exposes HAL_PIXEL_FORMAT_BLOB
            // with the JFIF data space through getOutputSizes(ImageFormat.JPEG).
            map.addOutputSize(0x21, size);
        }
        shadowOf(camera).set(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP, map.build());
        shadowOf(camera).set(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES,
                new int[]{CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BURST_CAPTURE});
        assertEquals(PREVIEW, selected(app, camera));
        app.getSharedPreferences("panel", Context.MODE_PRIVATE).edit().putBoolean(CameraLink.FULL_STILLS, true).apply();
        assertEquals(COMPACT, selected(app, camera));
        memory.lowMemory = true;
        shadowOf(manager).setMemoryInfo(memory);
        assertEquals(PREVIEW, selected(app, camera));
        memory.lowMemory = false;
        memory.availMem = 1800 * MIB;
        shadowOf(manager).setMemoryInfo(memory);
        assertEquals(PREVIEW, selected(app, camera));
        memory.totalMem = 11280 * MIB;
        memory.availMem = 3500 * MIB;
        shadowOf(manager).setMemoryInfo(memory);
        assertEquals(LARGE, selected(app, camera));
    }

    @Test public void compactPhotoRequiresCompatibleGeometry() {
        Size useful = new Size(2016, 1512);
        Size[] jpeg = {null, LARGE, COMPACT, useful, new Size(2048, 1152), new Size(2004, 1503)};
        Size[] yuv = {new Size(2004, 1503), null, useful, LARGE, PREVIEW, new Size(2048, 1152)};
        assertEquals(useful, CameraLink.compactPhoto(PREVIEW, yuv, jpeg));
        assertEquals(COMPACT, CameraLink.compactPhoto(PREVIEW, jpeg, jpeg));
        assertEquals(PREVIEW, CameraLink.compactPhoto(PREVIEW, FORMATS, new Size[]{LARGE, PREVIEW}));
        assertEquals(PREVIEW, CameraLink.compactPhoto(PREVIEW, FORMATS, null));
        assertEquals(PREVIEW, CameraLink.compactPhoto(PREVIEW, null, jpeg));
        assertNull(CameraLink.compactPhoto(null, yuv, jpeg));
        Size portrait = new Size(1536, 2048);
        assertEquals(portrait, CameraLink.compactPhoto(PREVIEW, new Size[]{portrait}, new Size[]{portrait}));
    }
}
