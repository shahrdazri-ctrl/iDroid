// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.Manifest;
import android.app.Activity;
import android.app.ActivityManager;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.hardware.camera2.*;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.hardware.display.DisplayManager;
import android.content.Context;
import android.view.Display;
import android.util.DisplayMetrics;
import android.util.Size;
import android.util.SizeF;
import android.media.Image;
import android.media.ImageReader;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.view.Surface;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONObject;
import org.json.JSONException;
import dev.idroid.panel.CameraSelection.Request;

/** Foreground Android endpoint for the guest capture service's camera streams. */
final class CameraLink implements Closeable {
    private static final String TAG = "iDroidCamera";
    static final String FULL_STILLS = "iphone_full_stills";
    private static volatile long writingSince;
    private static volatile int sentPreviews, sentStills;
    static String report() {
        long started = writingSince;
        return lastStatus + (started > 0 && now() - started >= 3000
                ? ", guest reader stalled for " + (now() - started) + " ms" : "") + ", sent previews=" + sentPreviews + ", stills=" + sentStills;
    }

    private static volatile String lastStatus = "no stream requested";
    static final String ENABLED = "iphone_camera_enabled";
    static final String HAS_WIDE = "camera_has_ultra_wide";
    static final String PREFER_WIDE = "iphone_prefer_ultra_wide";
    static final int REQUEST = 71;
    private final Activity activity;
    private final HandlerThread thread = new HandlerThread("camera-frames");
    private final Handler handler;
    private final HandlerThread socketThread = new HandlerThread("camera-socket");
    private final Handler sender;
    private static final class Client {
        final LocalSocket socket;
        final boolean front;
        /** The back camera at its widest zoom ratio, the guest's "Back Ultra Wide Camera". */
        final boolean wide;
        final CameraStream stream = new CameraStream();
        final CameraControls controls = new CameraControls();
        CameraCharacteristics info;
        boolean controlsRejected;
        volatile boolean denied;
        boolean asked; // UI thread only, once per guest connection
        // The guest reads the frame sizes once, at the start of its connection: what it was
        // told, as the streams deliver them (before rotation), for every camera opened after.
        String sentCameraId;
        Size sentPreview, sentStill;
        Client(LocalSocket socket, boolean front, boolean wide) {
            this.socket = socket;
            this.front = front;
            this.wide = wide;
        }
    }

    private final File path;
    private LocalSocket bound;
    private LocalServerSocket listener;
    private volatile Client current;
    private final List<LocalSocket> encoders = new ArrayList<>();
    private volatile boolean closed;
    private volatile boolean paused;
    private boolean requestingPermission; // UI thread only
    // Camera handler only. Stale callbacks must never retire another lens.
    private Client activeClient, waiting;
    private boolean waitForDevice;
    private long retryAfter;
    private int generation;
    private final Runnable watchdog = this::checkFrames;
    private final Runnable retry = this::recover;
    private final TorchLink.CameraTorch torch = this::setTorch;
    private boolean torchOn; // Camera handler only
    private final CameraManager.AvailabilityCallback availability = new CameraManager.AvailabilityCallback() {
        // Any camera: with no concurrent cameras, letting another one go frees ours too.
        @Override public void onCameraAvailable(String id) { deviceAvailable(); }
        @Override public void onCameraAccessPrioritiesChanged() { deviceAvailable(); }
    };
    private CameraDevice camera;
    private ImageReader reader;
    private ImageReader stillReader;
    private Size previewSize, photoSize; // dimensions actually packed, excluding any backing padding
    private CameraCaptureSession session;
    private Integer cameraRotation;
    /** CONTROL_ZOOM_RATIO for every request of the open camera, or null for none. */
    private Float zoomRatio;
    /** The name the guest's ultrawide lens has in the capabilities and the D27 profile. */
    static final String ULTRA_WIDE = "Back Ultra Wide Camera";
    private int copyRotation;

    CameraLink(Activity activity) throws IOException {
        this.activity = activity;
        path = new File(Kernel.home(activity), "camera.sock");  // beside the root: where ikernel looks
        path.delete();
        bound = new LocalSocket(LocalSocket.SOCKET_STREAM);
        bound.bind(new LocalSocketAddress(path.toString(), LocalSocketAddress.Namespace.FILESYSTEM));
        listener = new LocalServerSocket(bound.getFileDescriptor());
        thread.start();
        handler = new Handler(thread.getLooper());
        try {
            CameraManager manager = activity.getSystemService(CameraManager.class);
            if (manager != null) manager.registerAvailabilityCallback(availability, handler);
        } catch (RuntimeException e) { Log.w(TAG, "Camera availability callbacks unavailable", e); }
        socketThread.start();
        sender = new Handler(socketThread.getLooper());
        new Thread(this::serve, "camera-link").start();
    }

    private void serve() {
        while (!closed) {
            try {
                LocalSocket peer = listener.accept();
                if (closed) {
                    try { peer.close(); } catch (IOException ignored) {}
                    break;
                }
                new Thread(() -> handleClient(peer), "camera-peer").start();
            } catch (IOException e) {
                if (closed) return;
                Log.w(TAG, "Camera accept failed, retrying", e);
                try { Thread.sleep(250); }
                catch (InterruptedException stop) { Thread.currentThread().interrupt(); return; }
            }
        }
    }

    private void handleClient(LocalSocket peer) {
        Client client = null;
        try (LocalSocket socket = peer) {
            if (socket.getPeerCredentials().getUid() != android.os.Process.myUid()) return;
            socket.setSoTimeout(5000);
            InputStream in = new LocalSocketInput(socket.getInputStream());
            int mode = in.read();
            if (mode == 8 || mode == 9) {
                synchronized (this) {
                    if (closed) return;
                    encoders.add(socket);
                }
                try { VideoEncoderLink.serve(socket, mode == 9); }
                finally {
                    synchronized (this) { encoders.remove(socket); }
                }
                return;
            }
            if (mode != 5 && mode != 6 && mode != 7) return;
            socket.setSoTimeout(0);
            client = new Client(socket, mode == 7, mode == 6);
            Client previous;
            synchronized (this) {
                if (closed) return;
                previous = current;
                current = client;
                sentPreviews = sentStills = 0;
            }
            if (previous != null) {
                // The replacement may leave before open() releases the old camera.
                handler.post(() -> releaseCameraIf(previous));
                disconnect(previous.socket);
            }
            Client active = client;
            activity.runOnUiThread(() -> startWhenAllowed(active));
            for (int n; (n = in.read()) >= 0;) {
                final int command = n;
                handler.post(() -> {
                    if (current != active) return;
                    if (command == 1) {
                        active.stream.shutter();
                        captureStill(active);
                    } else if (!active.controlsRejected && active.controls.change(command)
                            && activeClient == active && session != null && usable(active)) {
                        try {
                            session.setRepeatingRequest(request(CameraDevice.TEMPLATE_PREVIEW,
                                    reader.getSurface()), null, handler);
                        } catch (CameraAccessException | RuntimeException rejected) {
                            active.controlsRejected = true;
                            Log.w(TAG, "Metering unavailable, keeping previous request", rejected);
                        }
                    }
                });
            }
        } catch (IOException e) {
            if (!closed) Log.w("iDroidCamera", "Capture connection closed", e);
        } finally {
            if (client != null) {
                Client finishing = client;
                boolean wasCurrent;
                synchronized (this) {
                    wasCurrent = (current == finishing);
                    if (wasCurrent) current = null;
                }
                if (wasCurrent) Log.i("iDroidCamera", "stream ended" + (paused ? " while away" : ""));
                if (wasCurrent) handler.post(() -> releaseCameraIf(finishing));
            }
        }
    }

    private void startWhenAllowed(Client client) {
        if (closed || paused || current != client || requestingPermission) return;
        if (granted()) {
            client.denied = false;
            handler.post(() -> open(client));
        } else if (!client.asked) {
            lastStatus = "waiting for camera permission";
            client.asked = requestingPermission = true;
            activity.requestPermissions(new String[]{Manifest.permission.CAMERA}, REQUEST);
        }
    }

    private boolean granted() {
        return activity.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
    }

    void permissionResult(boolean allowed) {
        requestingPermission = false;
        Client client = current;
        if (closed || client == null) return;
        client.asked = true;
        client.denied = !allowed;
        if (allowed) handler.post(() -> open(client));
        else {
            lastStatus = "camera permission denied";
            // Stop an already active reader as well as outstanding retries.
            handler.post(() -> releaseCameraIf(client));
        }
        // A denial must not cut the guest socket. The user can grant access in Android
        // settings and return to the same preview without relaunching Camera.
        if (!allowed && !paused) android.widget.Toast.makeText(activity, R.string.camera_permission_off,
                android.widget.Toast.LENGTH_LONG).show();
    }

    private boolean usable(Client client) {
        return !closed && !paused && !client.denied && current == client;
    }

    private void status(Client client, String state) {
        lastStatus = (client.front ? "front" : client.wide ? "ultrawide" : "back") + " " + state
                + " profile=" + client.stream.profile;
        Log.i(TAG, lastStatus);
    }

    private void open(Client client) {
        if (!usable(client) || activeClient == client || !granted()) return;
        releaseCamera();
        if (client.stream.deferOpen()) {
            status(client, "waiting for guest reader");
            return;
        }
        final int opened = generation;
        activeClient = client;
        client.stream.opening(now());
        handler.postDelayed(watchdog, client.stream.nextTimeout(now()));
        status(client, "opening");
        try {
            CameraManager manager = activity.getSystemService(CameraManager.class);
            if (manager == null) { fail(client, "no camera service", false); return; }
            boolean preferWide = !client.front && Device.current(activity) == Device.PHONE
                    && activity.getSharedPreferences("panel", Context.MODE_PRIVATE).getBoolean(PREFER_WIDE, false);
            Request request = client.front ? Request.FRONT : client.wide ? Request.WIDE
                    : preferWide && client.stream.profile == CameraStream.DEFAULT ? Request.PREFER_WIDE : Request.BACK;
            // Once the guest knows our geometry, keep the very same logical
            // device even if its optional sub-1x range disappears on resume.
            if (request == Request.WIDE && client.sentCameraId != null) request = Request.PREFER_WIDE;
            Source source = sources(activity, manager, request, client.sentCameraId).selected();
            if (source == null) { fail(client, "lens unavailable", false); return; }
            CameraCharacteristics info = source.info;
            Integer mount = info.get(CameraCharacteristics.SENSOR_ORIENTATION);
            int degrees = mount == null ? 0 : (mount + 270) % 360;
            Integer rotation = client.stream.profile == CameraStream.DEFAULT ? scalerRotation(info, degrees) : null;
            int softwareRotation = rotation != null && rotation != CaptureRequest.SCALER_ROTATE_AND_CROP_NONE
                    ? 0 : degrees;
            manager.openCamera(source.id, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice device) {
                    if (opened != generation || !usable(client)) {
                        closeResource(device);
                        return;
                    }
                    camera = device;
                    cameraRotation = rotation;
                    client.info = info;
                    // A logical rear camera may advertise a zoom ratio that the
                    // HAL rejects. Try it with a single stream before dropping the
                    // optional zoom control on the two smaller fallback profiles.
                    zoomRatio = client.stream.useWideZoom() ? source.zoom : null;
                    if (source.zoom != null && zoomRatio == null)
                        Log.i(TAG, "Retrying rear camera at its default zoom");
                    copyRotation = softwareRotation;
                    startPreview(client, source);
                }
                @Override public void onDisconnected(CameraDevice device) {
                    if (camera != device) closeResource(device);
                    if (opened == generation) fail(client, "disconnected", false);
                }
                @Override public void onError(CameraDevice device, int error) {
                    if (camera != device) closeResource(device);
                    if (opened == generation) fail(client, "camera error " + error,
                            error == ERROR_CAMERA_DEVICE || error == ERROR_CAMERA_SERVICE);
                }
            }, handler);
        } catch (CameraAccessException | RuntimeException e) {
            Log.w(TAG, "Camera open failed", e);
            fail(client, "open failed", e instanceof IllegalArgumentException);
        }
    }

    private static Size[] yuvSizes(CameraCharacteristics info) {
        StreamConfigurationMap map = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        return map == null ? null : map.getOutputSizes(ImageFormat.YUV_420_888);
    }

    private static Size previewSize(Context context, Size[] sizes) {
        int w = 0, h = 0;
        try {
            DisplayManager dm = context.getSystemService(DisplayManager.class);
            Display display = dm == null ? null : dm.getDisplay(Display.DEFAULT_DISPLAY);
            Display.Mode mode = display == null ? null : display.getMode();
            if (mode != null) {
                w = mode.getPhysicalWidth();
                h = mode.getPhysicalHeight();
            }
        } catch (RuntimeException unavailable) {
            Log.w(TAG, "Display mode unavailable during camera setup", unavailable);
        }
        if (w <= 0 || h <= 0) {
            DisplayMetrics metrics = context.getResources().getDisplayMetrics();
            w = metrics.widthPixels;
            h = metrics.heightPixels;
        }
        if (w <= 0 || h <= 0) {
            w = 1920;
            h = 1080;
        }
        // Camera2 PREVIEW is bounded by the display and 1080p when paired with maximum YUV.
        return selectSize(sizes, Math.min(1920, Math.max(w, h)),
                          Math.min(1080, Math.min(w, h)));
    }

    private static boolean constrainedMemory(Context context) {
        ActivityManager.MemoryInfo info = new ActivityManager.MemoryInfo();
        try {
            ActivityManager am = context.getSystemService(ActivityManager.class);
            if (am == null) return true;
            am.getMemoryInfo(info);
        } catch (RuntimeException unavailable) { return true; }
        if (info.totalMem <= 0) return true;
        // 8 GB phones expose ~7.3–7.8 GiB totalMem; 12 GB+ phones expose >10.5 GiB.
        return (info.totalMem > 0 && info.totalMem <= 9L * 1024 * 1024 * 1024)
                || PhonePerformance.lowMemory(info.totalMem, info.availMem, info.threshold, info.lowMemory);
    }

    private static Size stillSize(Context context, CameraCharacteristics info, Size[] sizes) {
        // On 8 GB devices, pairing a 12 MP YUV_420_888 burst stream with preview causes
        // Android's camera HAL (DMA-BUF/ISP rings), ImageReader, and guest pixel-buffer
        // pools to spike hundreds of megabytes and trigger Android LMK seconds after
        // opening Camera. Reuse the preview stream for stills on 8 GB phones, falling
        // back to the smallest valid YUV size if no preview size fits the display.
        if ((Device.current(context) == Device.PHONE
                && !context.getSharedPreferences("panel", Context.MODE_PRIVATE).getBoolean(FULL_STILLS, false)) || constrainedMemory(context)) {
            Size preview = previewSize(context, sizes);
            if (preview != null) return preview;
            return selectSmallestSize(sizes, 4096, 3072);
        }
        int[] caps = null;
        try { caps = info.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES); }
        catch (RuntimeException unavailable) {
            Log.w(TAG, "Burst capabilities unavailable, using one camera stream", unavailable);
        }
        if (caps != null) {
            for (int cap : caps)
                if (cap == CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BURST_CAPTURE)
                    return selectSize(sizes, 4096, 3072);
        }
        Size preview = previewSize(context, sizes);
        return preview != null ? preview : selectSmallestSize(sizes, 4096, 3072);
    }

    static Size selectSmallestSize(Size[] sizes, int maxLongSide, int maxShortSide) {
        Size best = null;
        long bestArea = Long.MAX_VALUE;
        for (Size size : sizes) {
            if (size == null) continue;
            int w = size.getWidth(), h = size.getHeight();
            long longSide = Math.max(w, h), shortSide = Math.min(w, h);
            if (w < 2 || h < 2 || ((w | h) & 1) != 0 || longSide > maxLongSide || shortSide > maxShortSide) continue;
            long area = (long) w * h;
            if (area < bestArea) {
                best = size;
                bestArea = area;
            }
        }
        return best;
    }

    // Prefer pixels that survive the guest sensor's 4:3 crop within the stream's budget.
    static Size selectSize(Size[] sizes, int maxLongSide, int maxShortSide) {
        Size best = null;
        long bestUsable = 0, bestArea = Long.MAX_VALUE;
        for (Size size : sizes) {
            if (size == null) continue;
            int w = size.getWidth(), h = size.getHeight();
            long area = (long) w * h;
            long longSide = Math.max(w, h), shortSide = Math.min(w, h);
            if (w < 2 || h < 2 || ((w | h) & 1) != 0 || longSide > maxLongSide || shortSide > maxShortSide) continue;
            long usable = Math.min(longSide, shortSide * 4 / 3) * Math.min(shortSide, longSide * 3 / 4);
            if (usable > bestUsable || (usable == bestUsable && area < bestArea)) {
                best = size;
                bestUsable = usable;
                bestArea = area;
            }
        }
        return best;
    }

    /**
     * The lowest CONTROL_ZOOM_RATIO of a camera whose range goes below 1x (a logical camera that
     * switches to its ultrawide lens there, as the S24 Ultra's back camera does at 0.6x), or null.
     */
    static Float widestZoom(CameraCharacteristics info) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null;
        android.util.Range<Float> range;
        try { range = info.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE); }
        catch (RuntimeException e) {
            Log.w(TAG, "Ignoring unsupported camera zoom metadata", e);
            return null;
        }
        if (range == null || range.getLower() == null || !(range.getLower() > 0 && range.getLower() < 0.95f))
            return null;
        return range.getLower();
    }

    private static final class Source {
        final String id;
        final CameraCharacteristics info;
        final Size[] sizes;
        final Size still;
        final Float zoom;

        Source(String id, CameraCharacteristics info, Size[] sizes, Size still, Float zoom) {
            this.id = id;
            this.info = info;
            this.sizes = sizes;
            this.still = still;
            this.zoom = zoom;
        }
    }

    // Use the same selection for fwprep's inventory and the live stream. At open, stop
    // on the requested lens. Keep the first rear source as fallback for a stale preference.
    private static CameraSelection<Source> sources(Context context, CameraManager manager,
            Request request, String fixedId) throws CameraAccessException {
        CameraSelection<Source> cameras = new CameraSelection<>(request);
        for (String id : manager.getCameraIdList()) {
            // A resumed connection cannot renegotiate sizes if a preference changed while away.
            if (fixedId != null && !fixedId.equals(id)) continue;
            try {
                CameraCharacteristics info = manager.getCameraCharacteristics(id);
                Integer facing = info.get(CameraCharacteristics.LENS_FACING);
                if (facing == null || (facing != CameraCharacteristics.LENS_FACING_FRONT &&
                                      facing != CameraCharacteristics.LENS_FACING_BACK)) continue;
                boolean front = facing == CameraCharacteristics.LENS_FACING_FRONT;
                Float zoom = !front && request != Request.BACK && request != Request.FRONT ? widestZoom(info) : null;
                if (!cameras.needs(front, zoom != null)) continue;
                Size[] sizes = yuvSizes(info);
                if (sizes == null) continue;
                Size still = stillSize(context, info, sizes);
                if (still == null) continue;
                cameras.add(new Source(id, info, sizes, still, zoom), front, zoom != null);
            } catch (CameraAccessException | RuntimeException e) {
                // Some logical or auxiliary IDs disappear during a switch. A
                // bad entry must not suppress the other usable lenses.
                Log.w(TAG, "Skipping unavailable Camera2 source", e);
                continue;
            }
            if (cameras.complete()) break;
        }
        return cameras;
    }

    static JSONObject capabilities(Context context) throws CameraAccessException, JSONException {
        return capabilities(context, false);
    }

    static JSONObject capabilities(Context context, boolean noUltraWide) throws CameraAccessException, JSONException {
        CameraManager manager = context.getSystemService(CameraManager.class);
        JSONObject lenses = new JSONObject();
        if (manager == null) return lenses;
        CameraSelection<Source> cameras = sources(context, manager, Request.INVENTORY, null);
        if (cameras.front != null) lenses.put("Front Camera", describe(cameras.front));
        if (cameras.back != null) lenses.put("Back Camera", describe(cameras.back));
        if (!noUltraWide && cameras.wide != null) try {
            CameraCharacteristics info = cameras.wide.info;
            Size still = cameras.wide.still;
            float[] focal = info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
            Float zoom = cameras.wide.zoom;
            // The logical camera's stream at its widest zoom: its size, and a focal length
            // scaled by the ratio. Aperture, pixel size and focus are the ultra wide sensor's
            // own where Camera2 names it (the widest of the physical cameras), else left out
            // rather than taken from the wide lens.
            JSONObject wide = new JSONObject();
            wide.put("width", still.getWidth()).put("height", still.getHeight());
            if (focal != null && focal.length > 0) wide.put("FocalLength", focal[0] * zoom);
            CameraCharacteristics ultra = widestPhysical(manager, info);
            if (ultra != null) {
                float[] uApertures = ultra.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES);
                SizeF uPhysical = ultra.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
                Size uPixels = ultra.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
                Float uFocus = ultra.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
                if (uPhysical != null && uPixels != null && uPixels.getWidth() > 0)
                    wide.put("PixelSize", 1000.0 * uPhysical.getWidth() / uPixels.getWidth());
                if (uApertures != null && uApertures.length > 0) wide.put("LensFNumber", uApertures[0]);
                if (uFocus != null) wide.put("hasAutoFocus", uFocus > 0);
            }
            lenses.put(ULTRA_WIDE, wide);
        } catch (JSONException | RuntimeException e) {
            Log.w(TAG, "Skipping optional ultrawide calibration", e);
            lenses.put(ULTRA_WIDE, geometry(cameras.wide));
        }
        return lenses;
    }

    private static JSONObject describe(Source source) throws JSONException {
        try { return lens(source); }
        catch (JSONException | RuntimeException e) {
            Log.w(TAG, "Skipping optional camera calibration", e);
            return geometry(source);
        }
    }

    private static JSONObject geometry(Source source) throws JSONException {
        Size still = source.still;
        return new JSONObject().put("width", still.getWidth()).put("height", still.getHeight());
    }

    private static JSONObject lens(Source source) throws JSONException {
        CameraCharacteristics info = source.info;
        JSONObject lens = geometry(source);
        float[] focal = info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        float[] apertures = info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES);
        SizeF physical = info.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        Size pixels = info.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
        if (physical != null && pixels != null && pixels.getWidth() > 0)
            lens.put("PixelSize", 1000.0 * physical.getWidth() / pixels.getWidth());
        if (focal != null && focal.length > 0) lens.put("FocalLength", focal[0]);
        if (apertures != null && apertures.length > 0) lens.put("LensFNumber", apertures[0]);
        Float focus = info.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
        if (focus != null) lens.put("hasAutoFocus", focus > 0);
        return lens;
    }

    /**
     * The physical camera behind a logical one with the shortest focal length, shorter than the
     * logical camera's own: its ultra wide sensor. Null where Camera2 names none (API < 28, a
     * camera that is not logical, or no physical camera wider than the logical one).
     */
    private static CameraCharacteristics widestPhysical(CameraManager manager, CameraCharacteristics logical) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null;
        float[] own = logical.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        float best = own != null && own.length > 0 ? own[0] : Float.MAX_VALUE;
        CameraCharacteristics widest = null;
        for (String id : logical.getPhysicalCameraIds()) {
            try {
                CameraCharacteristics c = manager.getCameraCharacteristics(id);
                float[] f = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
                if (f != null && f.length > 0 && f[0] < best) {
                    best = f[0];
                    widest = c;
                }
            } catch (CameraAccessException | RuntimeException e) {
                // not readable: not this one
            }
        }
        return widest;
    }

    private static Integer scalerRotation(CameraCharacteristics info, int degrees) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null;
        int[] modes;
        try { modes = info.get(CameraCharacteristics.SCALER_AVAILABLE_ROTATE_AND_CROP_MODES); }
        catch (RuntimeException unavailable) {
            Log.w(TAG, "Hardware rotation metadata unavailable, rotating in software", unavailable);
            return null;
        }
        if (modes == null) return null;
        // Avoid AUTO's extra rotation or crop under Android compatibility mode.
        // Quarter turns must actually exchange width and height on the wire.
        int wanted = degrees == 180 ? CaptureRequest.SCALER_ROTATE_AND_CROP_180
                : CaptureRequest.SCALER_ROTATE_AND_CROP_NONE;
        for (int mode : modes) if (mode == wanted) return mode;
        for (int mode : modes) if (mode == CaptureRequest.SCALER_ROTATE_AND_CROP_NONE) return mode;
        return null;
    }

    private CaptureRequest request(int template, Surface target) throws CameraAccessException {
        CaptureRequest.Builder builder = camera.createCaptureRequest(template);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && cameraRotation != null)
            builder.set(CaptureRequest.SCALER_ROTATE_AND_CROP, cameraRotation);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && zoomRatio != null)
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoomRatio);
        if (torchOn) builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH);
        Client client = activeClient;
        if (client != null && !client.controlsRejected && client.stream.profile == CameraStream.DEFAULT) {
            try { client.controls.apply(client.info, builder); }
            catch (RuntimeException rejected) {
                client.controlsRejected = true;
                return request(template, target);
            }
        }
        builder.addTarget(target);
        return builder.build();
    }

    private void startPreview(Client client, Source source) {
        try {
            OutputStream out = client.socket.getOutputStream();
            int profile = client.stream.profile;
            Size preview = client.sentPreview != null ? client.sentPreview : previewSize(activity, source.sizes);
            if (preview == null) preview = source.still;
            if (profile >= CameraStream.SMALL) {
                Size smaller = selectSize(source.sizes, profile == CameraStream.VGA ? 640 : 1280,
                        profile == CameraStream.VGA ? 480 : 960);
                if (smaller == null) smaller = selectSmallestSize(source.sizes, 4096, 3072);
                if (smaller != null && area(smaller) < area(preview)) preview = smaller;
            }
            Size still = profile == CameraStream.DEFAULT ? source.still : preview;
            // A change in available RAM may shrink, but never enlarge, an existing stream.
            if (client.sentStill != null && area(still) > area(client.sentStill)) still = preview;
            previewSize = preview;
            photoSize = still;
            reader = makeReader(client, out, preview, 0);
            if (!still.equals(preview)) stillReader = makeReader(client, out, still, 1);
            configureSession(client);
        } catch (IOException e) {
            disconnect(client.socket);
        } catch (CameraAccessException | RuntimeException e) {
            Log.w(TAG, "Preview configuration failed", e);
            fail(client, "configuration rejected", true);
        }
    }

    private static long area(Size size) { return (long) size.getWidth() * size.getHeight(); }

    private void configureSession(Client client) throws CameraAccessException {
        List<Surface> targets = new ArrayList<>();
        targets.add(reader.getSurface());
        if (stillReader != null) targets.add(stillReader.getSurface());
        CaptureRequest preview = request(CameraDevice.TEMPLATE_PREVIEW, reader.getSurface());
        final int opened = generation;
        camera.createCaptureSession(targets, new CameraCaptureSession.StateCallback() {
            @Override public void onConfigured(CameraCaptureSession configured) {
                if (opened != generation || !usable(client)) {
                    closeResource(configured);
                    return;
                }
                session = configured;
                try {
                    configured.setRepeatingRequest(preview, null, handler);
                    TorchLink.cameraStreaming(camera.getId(), torch);
                    status(client, "waiting for frames " + reader.getWidth() + "x" + reader.getHeight());
                } catch (CameraAccessException | RuntimeException e) {
                    Log.w(TAG, "Cannot start repeating preview", e);
                    fail(client, "preview rejected", true);
                }
            }
            @Override public void onConfigureFailed(CameraCaptureSession failed) {
                if (opened == generation) fail(client, "configuration failed", true);
            }
        }, handler);
    }

    // Do not lock a guest into a rejected configuration. Commit dimensions only
    // with the first correctly packed preview. All writes use the same sender.
    private byte[] dimensions(Client client) {
        client.sentPreview = previewSize;
        client.sentStill = photoSize;
        client.sentCameraId = camera.getId();
        boolean swap = copyRotation == 90 || copyRotation == 270;
        ByteBuffer header = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
        for (Size size : new Size[]{client.sentPreview, client.sentStill}) {
            header.putInt(swap ? size.getHeight() : size.getWidth());
            header.putInt(swap ? size.getWidth() : size.getHeight());
        }
        return header.array();
    }

    private static ByteBuffer pixels(Image.Plane plane, int x, int y, int w, int h) {
        return CameraYuv.cropped(plane.getBuffer(), plane.getRowStride(), plane.getPixelStride(), x, y, w, h);
    }

    private ImageReader makeReader(Client client, OutputStream out, Size size, int tag) {
        int width = size.getWidth(), height = size.getHeight(), rotation = copyRotation;
        int payload = 1 + Long.BYTES;
        int opened = generation;
        byte[] frame = new byte[payload + width * height * 3 / 2];
        CameraYuv yuv = new CameraYuv(width, height, rotation);
        ByteBuffer header = ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN);
        // acquireLatestImage needs two free slots in addition to the waiting preview.
        int maxImages = tag == 1 ? 2 : 3;
        ImageReader images = ImageReader.newInstance(width, height, ImageFormat.YUV_420_888, maxImages);
        images.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
            private boolean sending;
            private Image pending;
            private boolean pendingShot;
            private final CameraScale[] scales = new CameraScale[2];

            private boolean live() { return opened == generation && usable(client); }

            @Override public void onImageAvailable(ImageReader source) {
                if (!live() || sending && tag == 1) return;
                try {
                    Image next = tag == 1 ? source.acquireNextImage() : source.acquireLatestImage();
                    if (next == null) return;
                    // A preview held before the shutter cannot satisfy a newer request.
                    boolean shot = tag == 1 || stillReader == null && client.stream.ready()
                            && client.stream.wantsShot();
                    if (sending) {
                        client.stream.received(now());
                        if (pending != null) pending.close();
                        pending = next;
                        pendingShot = shot;
                    } else {
                        send(source, next, shot);
                    }
                } catch (RuntimeException e) {
                    Log.w(TAG, "Reader unavailable", e);
                    fail(client, "reader failed", true);
                }
            }

            private byte[] wire(int kind) {
                Size dest = kind == 1 ? client.sentStill : client.sentPreview;
                if (size.equals(dest)) return frame;
                if (scales[kind] == null) {
                    boolean swap = rotation == 90 || rotation == 270;
                    scales[kind] = new CameraScale(swap ? height : width, swap ? width : height,
                            swap ? dest.getHeight() : dest.getWidth(), swap ? dest.getWidth() : dest.getHeight(), payload);
                }
                return scales[kind].fit(frame, payload);
            }

            private void send(ImageReader source, Image next, boolean shot) {
                try (Image image = next) {
                    if (image.getFormat() != ImageFormat.YUV_420_888)
                        throw new IllegalArgumentException("Unexpected Camera2 format");
                    int left = 0, top = 0;
                    if (image.getWidth() != width || image.getHeight() != height) {
                        android.graphics.Rect crop = image.getCropRect();
                        if (crop.width() != width || crop.height() != height || crop.left < 0 || crop.top < 0
                                || ((crop.left | crop.top) & 1) != 0
                                || crop.right > image.getWidth() || crop.bottom > image.getHeight())
                            throw new IllegalArgumentException("Unexpected Camera2 crop");
                        left = crop.left;
                        top = crop.top;
                    }
                    Image.Plane[] planes = image.getPlanes();
                    Image.Plane y = planes[0], u = planes[1], v = planes[2];
                    yuv.copy(frame, payload,
                            pixels(y, left, top, width, height), y.getRowStride(), y.getPixelStride(),
                            pixels(u, left/2, top/2, width/2, height/2), u.getRowStride(), u.getPixelStride(),
                            pixels(v, left/2, top/2, width/2, height/2), v.getRowStride(), v.getPixelStride());
                    header.putLong(1, client.stream.timestamp(image.getTimestamp(), System.nanoTime()));
                } catch (RuntimeException e) {
                    Log.w(TAG, "Invalid YUV frame", e);
                    fail(client, "invalid frame", true);
                    return;
                }
                byte[] first = client.sentPreview == null ? dimensions(client) : null;
                if (tag == 0) {
                    if (!client.stream.ready()) status(client, "frames " + size + " wire " +
                            client.sentPreview + "/" + client.sentStill + " rotation=" + rotation);
                    client.stream.preview(now());
                    boolean wasBlack = client.stream.blackInput();
                    if (client.stream.warnBlack(frame, payload, width * height))
                        notice(client, R.string.camera_black);
                    if (wasBlack != client.stream.blackInput())
                        status(client, wasBlack ? "frames resumed" : "uniform black input");
                }
                frame[0] = (byte)(shot ? 1 : 0);
                byte[] data = wire(frame[0]);
                if (shot) client.stream.delivered();
                sending = true;
                client.stream.queued();
                sender.post(() -> {
                    try {
                        writingSince = now();
                        if (first != null) out.write(first);
                        out.write(data);
                        if (current == client) {
                            if (shot) sentStills++;
                            else sentPreviews++;
                        }
                    } catch (IOException e) {
                        disconnect(client.socket);
                        return;
                    } finally { writingSince = 0; }
                    handler.post(() -> {
                        sending = false;
                        if (client.stream.written()) {
                            open(client); // rechecks foreground, owner and permission
                            return;
                        }
                        if (!live()) return; // ImageReader.close released its acquired images.
                        if (trimStillIfIdle(client)) return;
                        if (tag == 1) onImageAvailable(source);
                        else if (pending != null) {
                            Image latest = pending;
                            pending = null;
                            send(source, latest, pendingShot);
                        }
                        if (live()) captureStill(client);
                    });
                });
            }
        }, handler);
        return images;
    }

    private void captureStill(Client client) {
        if (!usable(client) || activeClient != client || session == null || stillReader == null
                || !client.stream.ready() || !client.stream.wantsShot()) return;
        try {
            CaptureRequest shot = request(CameraDevice.TEMPLATE_STILL_CAPTURE, stillReader.getSurface());
            client.stream.submitted(now());
            session.capture(shot, new CameraCaptureSession.CaptureCallback() {
                @Override public void onCaptureFailed(CameraCaptureSession s, CaptureRequest req,
                                                      CaptureFailure failure) {
                    if (session == s && !failure.wasImageCaptured()) fail(client, "still failed", true);
                }
            }, handler);
        } catch (CameraAccessException | RuntimeException e) { fail(client, "shutter rejected", true); }
    }

    private void setTorch(boolean on) {
        handler.post(() -> {
            if (session == null) return;
            if (torchOn != on) {
                torchOn = on;
                try {
                    session.setRepeatingRequest(request(CameraDevice.TEMPLATE_PREVIEW, reader.getSurface()), null, handler);
                } catch (CameraAccessException | RuntimeException e) {
                    fail(activeClient, "torch rejected", true);
                    return;
                }
            }
            TorchLink.cameraTorchSet(torch, torchOn);
        });
    }

    private static long now() { return android.os.SystemClock.uptimeMillis(); }

    // Retire the large still reader at an idle shutter boundary only. The
    // guest retains its negotiated dimensions until this connection ends.
    void memoryPressure() {
        handler.post(() -> {
            Client client = activeClient;
            if (client == null || !usable(client) || stillReader == null) return;
            client.stream.requestTrim();
            trimStillIfIdle(client);
        });
    }

    // Pressure can arrive while the still reader is busy. Check again when
    // each write finishes so a one-off Android trim signal isn't lost.
    private boolean trimStillIfIdle(Client client) {
        if (stillReader == null || !client.stream.trimStill()) return false;
        releaseCamera();
        open(client);
        return true;
    }

    private void checkFrames() {
        Client client = activeClient;
        if (client == null || !usable(client)) return;
        long start = writingSince;
        if (start != 0 && now() - start >= 15000) {
            // Never cut a partial frame or stack another capture session
            // behind a blocked writer. Resume only once the sender drains.
            releaseCamera();
            if (client.stream.deferOpen()) status(client, "waiting for guest reader");
            else open(client);
            return;
        }
        long delay = client.stream.nextTimeout(now());
        if (delay > 0) handler.postDelayed(watchdog, delay);
        else fail(client, "frame timeout", true);
    }

    // Keep the guest socket alive. The D27 provider does not reconnect a cut stream.
    private void fail(Client client, String reason, boolean simplify) {
        if (activeClient != client) return;
        releaseCamera();
        if (!usable(client)) return;
        long delay = client.stream.failed(simplify);
        status(client, reason + (delay < 0 ? " paused" : " retry in " + delay + " ms"));
        waiting = client;
        // Closing a device emits onCameraAvailable. Do not turn a bad size or
        // a silent HAL into an infinite, immediate close/reopen cycle.
        waitForDevice = delay < 0 && !simplify;
        retryAfter = now() + (delay < 0 ? 5000 : delay);
        if (delay >= 0) handler.postDelayed(retry, delay);
        else notice(client, R.string.camera_retry);
    }

    private void deviceAvailable() {
        Client client = waiting;
        if (!waitForDevice || client == null || !usable(client)) return;
        long delay = client.stream.availabilityDelay(retryAfter - now());
        if (delay < 0) return;
        waitForDevice = false;
        handler.postDelayed(retry, delay);
    }

    private void recover() {
        Client client = waiting;
        if (client != null && usable(client)) open(client);
    }

    private void notice(Client client, int message) {
        activity.runOnUiThread(() -> {
            if (usable(client)) android.widget.Toast.makeText(activity, message,
                    android.widget.Toast.LENGTH_LONG).show();
        });
    }

    private void releaseCameraIf(Client owner) {
        if (activeClient == owner || waiting == owner) releaseCamera();
    }

    private static void closeResource(AutoCloseable resource) {
        if (resource == null) return;
        try { resource.close(); }
        catch (Exception e) { Log.w(TAG, "Closing camera resource", e); }
    }

    private void releaseCamera() {
        generation++;
        handler.removeCallbacks(watchdog);
        handler.removeCallbacks(retry);
        waiting = activeClient = null;
        torchOn = false;
        TorchLink.cameraClosed(torch);
        closeResource(session);
        closeResource(camera);
        closeResource(reader);
        closeResource(stillReader);
        session = null;
        camera = null;
        reader = stillReader = null;
        previewSize = photoSize = null;
    }

    private static void disconnect(LocalSocket peer) {
        try { peer.shutdownInput(); } catch (IOException ignored) {}
        try { peer.shutdownOutput(); } catch (IOException ignored) {}
    }

    /** The activity is out of sight: let Android's camera go, but keep the guest's connection.
     *  iOS does not reconnect a stream that is cut, and its preview stayed frozen. */
    void pause() {
        paused = true;
        Log.i("iDroidCamera", "paused, " + (current != null ? "iOS connected" : "no stream"));
        // paused stops delivery immediately. The same handler orders
        // teardown before any following resume, even during a fast switch.
        handler.post(this::releaseCamera);
    }

    void resume() {
        boolean returning = paused;
        paused = false;
        Client client = current;
        if (client == null || (!returning && !granted())) return;
        handler.post(() -> {
            if (usable(client) && activeClient != client) {
                client.stream.resume();
                if (waiting == client) releaseCamera();
            }
        });
        Log.i(TAG, "resumed with a guest stream");
        startWhenAllowed(client);
    }

    @Override public void close() {
        Client peer;
        synchronized (this) {
            closed = true;
            peer = current;
            current = null;
            for (LocalSocket encoder : encoders) disconnect(encoder);
        }
        if (peer != null) disconnect(peer.socket);
        try { listener.close(); } catch (IOException ignored) {}
        try { bound.close(); } catch (IOException ignored) {}
        path.delete();
        try {
            CameraManager manager = activity.getSystemService(CameraManager.class);
            if (manager != null) manager.unregisterAvailabilityCallback(availability);
        } catch (RuntimeException e) { Log.w(TAG, "Camera availability callback cleanup", e); }
        // quitSafely drains already posted work. Never wait for a slow
        // CameraDevice.close() on the Activity thread.
        handler.post(this::releaseCamera);
        thread.quitSafely();
        socketThread.quitSafely();
    }
}
