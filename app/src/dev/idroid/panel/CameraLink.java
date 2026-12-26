// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.Manifest;
import android.app.Activity;
import android.app.ActivityManager;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.hardware.camera2.params.MeteringRectangle;
import android.util.Range;
import android.util.Rational;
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
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;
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
    // Accessed only on the camera handler. Preview-only sessions and
    // YUV cameras never need a JPEG thread, even with a long-lived guest.
    private Handler jpegDecoder;
    private static final class FpsRequest {
        final int min, max;
        FpsRequest(int min, int max) {
            this.min = min;
            this.max = max;
        }
    }
    private static final class Client {
        final LocalSocket socket;
        final int peerPid;
        final boolean front;
        /** The back camera at its widest zoom ratio, the guest's "Back Ultra Wide Camera". */
        final boolean wide;
        final CameraStream stream = new CameraStream();
        volatile boolean denied;
        // Camera handler only. Each shutter byte needs its own frame on a preview-only stream.
        final CameraMetering.Point point = new CameraMetering.Point();
        int bias;
        boolean scanning;
        int rotation;
        // Camera handler only. Tracks preview-only plain and flashed still captures independently.
        final CameraFlash.PreviewShotTracker previewShots = new CameraFlash.PreviewShotTracker();
        boolean retryingPreviewFlash;
        // Camera handler only. Shutters deferred during an AF scan survive pause/resume.
        final ArrayDeque<Integer> pendingStillShots = new ArrayDeque<>();
        boolean writingStill, writingMeta;
        // Set by camera-peer when the guest opts in to tag-2 scene metadata packets.
        volatile boolean sceneMetaEnabled;
        boolean asked; // UI thread only, once per guest connection
        // The guest reads the frame sizes once, at the start of its connection: what it was
        // told, as the streams deliver them (before rotation), for every camera opened after.
        String sentCameraId;
        Size sentPreview, sentStill;
        Boolean sentStillJpeg;
        Float userGuestZoom;
        volatile float maxGuestZoom = -1f;
        // Written only by the stream's socket reader thread; read by camera handler and mode 8 encoder.
        volatile FpsRequest requestedFps;
        // Written only by camera handler after validating the live Camera2 source and preview size.
        volatile boolean supportsHighFps;
        Client(LocalSocket socket, int peerPid, boolean front, boolean wide) {
            this.socket = socket;
            this.peerPid = peerPid;
            this.front = front;
            this.wide = wide;
        }
    }

    private final File path;
    private LocalSocket bound;
    private LocalServerSocket listener;
    private volatile Client current;
    private final List<LocalSocket> encoders = new ArrayList<>();
    private final List<LocalSocket> zoomPeers = new ArrayList<>();
    private long zoomEpoch;
    private volatile long currentZoomEpoch;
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
    private CameraCharacteristics cameraInfo;
    private boolean cameraHasAutoFocus;
    private boolean cameraHasFlash;
    private float cameraAperture = 1.8f;
    private boolean stillReaderIsJpeg;
    private ImageReader reader;
    private ImageReader stillReader;
    private Size previewSize, photoSize; // dimensions actually packed, excluding any backing padding
    private CameraCaptureSession session;
    private Integer cameraRotation;
    /** Baseline CONTROL_ZOOM_RATIO of the selected source (e.g., 0.6x for ultra-wide), or null for 1x. */
    private Float baseZoomRatio;
    /** CONTROL_ZOOM_RATIO for every request of the open camera, or null for none. */
    private Float zoomRatio;
    /** CONTROL_AE_TARGET_FPS_RANGE for high-FPS (> 30) preview/video requests, or null for default. */
    private android.util.Range<Integer> targetFpsRange;
    private int lastAfState = CaptureResult.CONTROL_AF_STATE_INACTIVE;
    private int lastAeState = CaptureResult.CONTROL_AE_STATE_INACTIVE;
    private CameraFlash.SceneMeta lastSceneMeta;
    private CameraFlash.SceneMeta lastSentSceneMeta;
    private int framesSinceSceneMeta;
    private int unstableAeFrames;
    private boolean lastKnownDarkScene;
    private boolean lastDarkCameraFront;
    private boolean afTimeoutScheduled;
    private final Runnable afCaptureTimeout = this::firePendingAfCaptures;
    private volatile Float pendingGuestZoom;
    private final Runnable applyZoomTask = this::applyPendingZoom;
    private String lastPhysicalId;
    private int activeFlashCaptureMode;
    private boolean waitingForAePrecapture;
    private boolean deferredFocusRelease;
    private long precaptureTriggerFrame = -1;
    private final Runnable aePrecaptureTimeout = this::finishAePrecapture;
    private static final long AE_PRECAPTURE_TIMEOUT_MS = 1500;
    private final Runnable previewFlashTimeout = this::recoverPreviewFlash;
    private static final long PREVIEW_FLASH_TIMEOUT_MS = 3000;
    /** The name the guest's ultrawide lens has in the capabilities and the D27 profile. */
    static final String ULTRA_WIDE = "Back Ultra Wide Camera";
    private int copyRotation;

    private final CameraCaptureSession.CaptureCallback previewCallback = new CameraCaptureSession.CaptureCallback() {
        @Override public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest req, TotalCaptureResult result) {
            if (s != session) return;
            Integer af = result.get(CaptureResult.CONTROL_AF_STATE);
            if (af != null) {
                lastAfState = af;
            }
            Integer ae = result.get(CaptureResult.CONTROL_AE_STATE);
            if (ae != null) {
                lastAeState = ae;
            }
            maybeSendSceneMeta(result);
            if (waitingForAePrecapture) {
                if (precaptureTriggerFrame >= 0 && result.getFrameNumber() >= precaptureTriggerFrame
                        && ae != null && CameraFlash.isAePrecaptureDone(ae)) {
                    finishAePrecapture();
                }
                return;
            }
            if (af != null && activeFlashCaptureMode == 0) {
                Client active = activeClient;
                if (active != null && !active.pendingStillShots.isEmpty()
                        && af != CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN
                        && af != CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN) {
                    firePendingAfCaptures();
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                String phys = result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID);
                if (phys != null && !phys.equals(lastPhysicalId)) {
                    lastPhysicalId = phys;
                    Log.i("iDroidCamera", "active physical camera -> " + phys
                            + (zoomRatio == null ? "" : " (zoom " + zoomRatio + ")"));
                }
            }
        }
    };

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
            android.net.Credentials creds = socket.getPeerCredentials();
            if (creds.getUid() != android.os.Process.myUid()) return;
            int peerPid = creds.getPid();
            socket.setSoTimeout(5000);
            InputStream in = new LocalSocketInput(socket.getInputStream());
            int mode = in.read();
            if (mode == VideoEncoderLink.MODE_CAMERA_AVC
                    || mode == VideoEncoderLink.MODE_SCREEN_HEVC
                    || mode == VideoEncoderLink.MODE_CARPLAY_AVC) {
                int cameraRate = 30;
                synchronized (this) {
                    if (closed) return;
                    encoders.add(socket);
                    // Mode 8 is shared by cameracaptured and airplayd's ftvc display encoder;
                    // apply the camera's 60 fps rate only to encoder connections from the same
                    // process that owns a live 60 fps-capable camera stream.
                    if (mode == VideoEncoderLink.MODE_CAMERA_AVC && !paused && current != null
                            && current.peerPid == peerPid && current.supportsHighFps) {
                        FpsRequest req = current.requestedFps;
                        if (req != null && req.max == 60) cameraRate = 60;
                    }
                }
                try { VideoEncoderLink.serve(socket, mode, cameraRate); }
                finally {
                    synchronized (this) { encoders.remove(socket); }
                }
                return;
            }
            if (mode == 10) {
                // Rear zoom channel from /dev/idroid-camera-zoom:
                //   host -> guest handshake: float32 LE maxGuestZoom (1.0f if unavailable)
                //   guest -> host commands:  [1, float32 LE guestZoom]
                final Client owner;
                final long peerEpoch;
                synchronized (this) {
                    if (closed) return;
                    owner = current;
                    peerEpoch = zoomEpoch;
                    if (owner == null || owner.front) {
                        // Do not advertise hardware zoom or accept commands before a rear stream
                        // exists; closing the socket prompts the guest to renegotiate once ready.
                        byte[] unavailable = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
                                .putFloat(1.0f).array();
                        socket.getOutputStream().write(unavailable);
                        return;
                    }
                    zoomPeers.add(socket);
                }
                try {
                    float maxZoom = rearMaxGuestZoom(owner);
                    if (peerEpoch != currentZoomEpoch) return;
                    byte[] handshake = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
                            .putFloat(maxZoom).array();
                    socket.getOutputStream().write(handshake);
                    socket.setSoTimeout(0);
                    int tag;
                    while ((tag = in.read()) == 1) {
                        byte[] raw = new byte[4];
                        if (!readFully(in, raw)) break;
                        float zoom = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).getFloat();
                        if (Float.isFinite(zoom) && zoom > 0f) setZoomRatio(zoom, peerEpoch);
                    }
                } finally {
                    synchronized (this) { zoomPeers.remove(socket); }
                }
                return;
            }
            if (mode != 5 && mode != 6 && mode != 7) return;
            socket.setSoTimeout(0);
            client = new Client(socket, peerPid, mode == 7, mode == 6);
            Client previous;
            List<LocalSocket> staleZoomPeers = null;
            synchronized (this) {
                if (closed) return;
                previous = current;
                current = client;
                sentPreviews = sentStills = 0;
                currentZoomEpoch = ++zoomEpoch;
                pendingGuestZoom = null;
                if (!zoomPeers.isEmpty()) staleZoomPeers = new ArrayList<>(zoomPeers);
            }
            if (staleZoomPeers != null) for (LocalSocket zp : staleZoomPeers) disconnect(zp);
            if (previous != null) {
                // The replacement may leave before open() releases the old camera.
                handler.post(() -> releaseCameraIf(previous));
                disconnect(previous.socket);
            }
            Client active = client;
            activity.runOnUiThread(() -> startWhenAllowed(active));
            DataInputStream commands = new DataInputStream(in);
            for (;;) {
                int command = commands.read();
                if (CameraFlash.isStillCommand(command)) {
                    final int flashMode = command;
                    handler.post(() -> captureStill(active, flashMode));
                } else if (command == CameraFlash.CMD_ENABLE_SCENE_META) {
                    active.sceneMetaEnabled = true;
                    handler.post(() -> {
                        if (activeClient == active) lastSentSceneMeta = null;
                    });
                } else if (command == CameraFlash.CMD_TARGET_FPS) {
                    int minFps = commands.readUnsignedByte(), maxFps = commands.readUnsignedByte();
                    active.requestedFps = new FpsRequest(minFps, maxFps);
                    handler.post(() -> applyTargetFps(active));
                } else if (command >= 128) {
                    int width = commands.readUnsignedShort(), height = commands.readUnsignedShort();
                    handler.post(() -> meter(active, command, width, height));
                } else if (command == CameraMetering.CLEAR_POINT || command >= 64)
                    handler.post(() -> meter(active, command, 0, 0));
                else break;
            }
        } catch (IOException e) {
            if (!closed) Log.w("iDroidCamera", "Capture connection closed", e);
        } finally {
            if (client != null) {
                Client finishing = client;
                boolean wasCurrent;
                List<LocalSocket> staleZoomPeers = null;
                synchronized (this) {
                    wasCurrent = (current == finishing);
                    if (wasCurrent) {
                        current = null;
                        currentZoomEpoch = ++zoomEpoch;
                        pendingGuestZoom = null;
                        if (!zoomPeers.isEmpty()) staleZoomPeers = new ArrayList<>(zoomPeers);
                    }
                }
                if (wasCurrent) Log.i("iDroidCamera", "stream ended" + (paused ? " while away" : ""));
                if (staleZoomPeers != null) for (LocalSocket zp : staleZoomPeers) disconnect(zp);
                if (wasCurrent) handler.post(() -> releaseCameraIf(finishing));
            }
        }
    }

    private static boolean readFully(InputStream in, byte[] dst) throws IOException {
        int off = 0;
        while (off < dst.length) {
            int n = in.read(dst, off, dst.length - off);
            if (n < 0) return false;
            off += n;
        }
        return true;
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
        if (client.front != lastDarkCameraFront) {
            lastKnownDarkScene = false;
            lastDarkCameraFront = client.front;
        }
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
            boolean hasFlash = Boolean.TRUE.equals(optional(info, CameraCharacteristics.FLASH_INFO_AVAILABLE));
            TorchLink.cameraOpening(source.id, !client.front && hasFlash, torch);
            manager.openCamera(source.id, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice device) {
                    if (opened != generation || !usable(client)) {
                        closeResource(device);
                        return;
                    }
                    camera = device;
                    try {
                        client.rotation = degrees;
                        cameraInfo = info;
                        Float minFocus = optional(info, CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
                        cameraHasAutoFocus = minFocus != null && minFocus > 0f;
                        cameraHasFlash = hasFlash;
                        float[] apertures = optional(info, CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES);
                        cameraAperture = (apertures != null && apertures.length > 0 && apertures[0] > 0f)
                                ? apertures[0] : 1.8f;
                        cameraRotation = rotation;
                        baseZoomRatio = client.stream.useWideZoom() ? source.zoom : null;
                        if (!client.front) {
                            float maxGuest = sourceMaxGuestZoom(source);
                            float prevMax = client.maxGuestZoom;
                            client.maxGuestZoom = maxGuest;
                            if (prevMax > 0f && Math.abs(prevMax - maxGuest) > 0.01f)
                                resetZoomPeers();
                        }
                        Float guestZoom = !client.front ? pendingGuestZoom : null;
                        if (guestZoom == null && !client.front) guestZoom = client.userGuestZoom;
                        zoomRatio = client.stream.useWideZoom() ? resolveZoom(info, baseZoomRatio, guestZoom) : null;
                        if (guestZoom != null && zoomRatio != null) client.userGuestZoom = guestZoom;
                        targetFpsRange = null;
                        copyRotation = softwareRotation;
                        startPreview(client, source);
                    } catch (RuntimeException e) {
                        Log.w(TAG, "Camera metadata unavailable", e);
                        fail(client, "cannot start preview", true);
                    }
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

    private static <T> T optional(CameraCharacteristics info, CameraCharacteristics.Key<T> key) {
        try { return info.get(key); }
        catch (RuntimeException unavailable) {
            Log.w(TAG, "Optional camera metadata unavailable", unavailable);
            return null;
        }
    }

    private static Size[] yuvSizes(CameraCharacteristics info) {
        StreamConfigurationMap map = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        return map == null ? null : map.getOutputSizes(ImageFormat.YUV_420_888);
    }

    private static Size[] jpegSizes(CameraCharacteristics info) {
        try {
            StreamConfigurationMap map = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            return map == null ? null : map.getOutputSizes(ImageFormat.JPEG);
        } catch (RuntimeException unavailable) { return null; }
    }

    private static boolean supportsSize(Size[] sizes, Size wanted) {
        if (sizes == null || wanted == null) return false;
        for (Size s : sizes) if (wanted.equals(s)) return true;
        return false;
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

    private static ActivityManager.MemoryInfo cameraMemory(Context context) {
        ActivityManager.MemoryInfo info = new ActivityManager.MemoryInfo();
        try {
            ActivityManager am = context.getSystemService(ActivityManager.class);
            if (am == null) return null;
            am.getMemoryInfo(info);
        } catch (RuntimeException unavailable) { return null; }
        return info;
    }

    private static boolean constrainedMemory(Context context) {
        return constrainedMemory(cameraMemory(context));
    }

    private static boolean constrainedMemory(ActivityManager.MemoryInfo info) {
        if (info == null || info.totalMem <= 0) return true;
        // 8 GB phones expose ~7.3–7.8 GiB totalMem; 12 GB+ phones expose >10.5 GiB.
        return info.totalMem <= 9L * 1024 * 1024 * 1024
                || PhonePerformance.lowMemory(info.totalMem, info.availMem, info.threshold, info.lowMemory);
    }

    // Only gain resolution after the guest's 4:3 crop. At 2048 x 1536
    // the decoded bitmap is at most 12 MiB and its NV12 output 4.5 MiB.
    // Stay in the ordinary stream map, never opt into a remosaic mode.
    static Size compactPhoto(Size preview, Size[] yuv, Size[] jpeg) {
        if (preview == null || jpeg == null || yuv == null) return preview;
        Size best = preview;
        for (Size size : jpeg) {
            if (size == null) continue;
            int w = size.getWidth(), h = size.getHeight();
            int longer = Math.max(w, h), shorter = Math.min(w, h);
            if (shorter < 2 || longer > 2048 || ((w | h) & 1) != 0 || longer * 3 != shorter * 4) continue;
            if (area(size) > area(best) && supportsSize(yuv, size)) best = size;
        }
        return best;
    }

    private static Size stillSize(Context context, CameraCharacteristics info, Size[] sizes) {
        // On 8 GB devices, pairing a 12 MP YUV_420_888 burst stream with preview causes
        // Android's camera HAL (DMA-BUF/ISP rings), ImageReader, and guest pixel-buffer
        // pools to spike hundreds of megabytes and trigger Android LMK seconds after
        // opening Camera. Keep one stream by default. The S23 Ultra can
        // opt into a smaller JPEG pair, never a second large YUV reader.
        boolean phone = Device.current(context) == Device.PHONE;
        boolean requested = !phone || context.getSharedPreferences("panel", Context.MODE_PRIVATE)
                .getBoolean(FULL_STILLS, false);
        ActivityManager.MemoryInfo memory = requested ? cameraMemory(context) : null;
        if (!requested || constrainedMemory(memory)) {
            Size preview = previewSize(context, sizes);
            if (preview == null) return selectSmallestSize(sizes, 4096, 3072);
            if (requested && phone && memory != null && CameraSelection.compactPhotoAllowed(
                    Build.MANUFACTURER, Build.MODEL, Build.DEVICE,
                    memory.totalMem, memory.availMem, memory.threshold, memory.lowMemory))
                return compactPhoto(preview, sizes, jpegSizes(info));
            return preview;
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
        boolean preferWide = Device.current(context) == Device.PHONE
                && context.getSharedPreferences("panel", Context.MODE_PRIVATE).getBoolean(PREFER_WIDE, false);
        Source backFpsSource = CameraSelection.rearCapabilitySource(preferWide, cameras.back, cameras.wide);
        if (cameras.front != null) lenses.put("Front Camera", describe(context, cameras.front, cameras.front));
        if (cameras.back != null) lenses.put("Back Camera", describe(context, cameras.back, backFpsSource));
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
            int maxFps = advertisedMaxFrameRate(context, cameras.wide);
            if (maxFps > 30) wide.put("maxFrameRate", maxFps);
            if (focal != null && focal.length > 0) wide.put("FocalLength", focal[0] * zoom);
            CameraCharacteristics ultra = widestPhysical(manager, info);
            if (ultra != null) {
                float[] uApertures = ultra.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES);
                SizeF uPhysical = ultra.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
                Float uFocus = ultra.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
                double uPixelSize = uPhysical == null ? 0.0 : CameraLensGeometry.effectivePixelSizeUm(
                        uPhysical.getWidth(), uPhysical.getHeight(), still.getWidth(), still.getHeight());
                if (uPixelSize > 0.0) wide.put("PixelSize", uPixelSize);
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

    private static JSONObject describe(Context context, Source source, Source fpsSource) throws JSONException {
        try { return lens(context, source, fpsSource); }
        catch (JSONException | RuntimeException e) {
            Log.w(TAG, "Skipping optional camera calibration", e);
            return geometry(source);
        }
    }

    private static JSONObject geometry(Source source) throws JSONException {
        Size still = source.still;
        return new JSONObject().put("width", still.getWidth()).put("height", still.getHeight());
    }

    private static JSONObject lens(Context context, Source source, Source fpsSource) throws JSONException {
        CameraCharacteristics info = source.info;
        Size still = source.still;
        JSONObject lens = new JSONObject();
        lens.put("width", still.getWidth()).put("height", still.getHeight());
        int maxFps = advertisedMaxFrameRate(context, fpsSource);
        if (maxFps > 30) lens.put("maxFrameRate", maxFps);
        float[] focal = info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        float[] apertures = info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES);
        SizeF physical = info.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        double pixelSize = physical == null ? 0.0 : CameraLensGeometry.effectivePixelSizeUm(
                physical.getWidth(), physical.getHeight(), still.getWidth(), still.getHeight());
        if (pixelSize > 0.0) lens.put("PixelSize", pixelSize);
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

    private void meter(Client client, int command, int width, int height) {
        if (current != client) return;
        boolean clear = command == CameraMetering.CLEAR_POINT;
        if (clear || command >= 128) {
            if (!clear && (width == 0 || height == 0)) return;
            client.point.update(command, width, height);
        } else client.bias = command;
        if (activeClient != client || session == null || activeFlashCaptureMode != 0) return;
        if (clear && client.scanning) {
            handler.removeCallbacks(releaseFocus);
            releaseFocus.run();
            return;
        }
        try {
            repeatPreview(client, command >= 128);
        } catch (CameraAccessException | IllegalStateException | IllegalArgumentException e) {
            Log.w("iDroidCamera", "Cannot update metering", e);
        }
    }

    // Cancel in AUTO before rebuilding the repeating request with the
    // template's normal AF mode. A session close discards the pending release.
    private final Runnable releaseFocus = () -> {
        if (activeClient == null || session == null) return;
        if (activeFlashCaptureMode != 0) {
            deferredFocusRelease = true;
            return;
        }
        try {
            try {
                triggerFocus(CaptureRequest.CONTROL_AF_TRIGGER_CANCEL);
            } finally {
                activeClient.scanning = false;
                repeatPreview(activeClient, false);
            }
        } catch (CameraAccessException | IllegalStateException | IllegalArgumentException e) {
            Log.w("iDroidCamera", "Cannot release focus", e);
        }
    };

    private void triggerFocus(int action) throws CameraAccessException {
        CaptureRequest.Builder builder = requestBuilder(CameraDevice.TEMPLATE_PREVIEW, reader.getSurface());
        builder.set(CaptureRequest.CONTROL_AF_TRIGGER, action);
        session.capture(builder.build(), null, handler);
    }

    private void repeatPreview(Client client, boolean focus) throws CameraAccessException {
        // Continuous START may lock the old distance. Without AUTO, leave
        // the advertised template mode running with the new regions.
        boolean scan = focus && supported(cameraInfo.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF))
                && supportsMode(cameraInfo, CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES,
                                CaptureRequest.CONTROL_AF_MODE_AUTO);
        if (scan) {
            handler.removeCallbacks(releaseFocus);
            client.scanning = true;
            handler.postDelayed(releaseFocus, 3000);
        }
        CaptureRequest preview = request(CameraDevice.TEMPLATE_PREVIEW, reader.getSurface());
        session.setRepeatingRequest(preview, previewCallback, handler);
        if (scan) {
            triggerFocus(CaptureRequest.CONTROL_AF_TRIGGER_CANCEL);
            triggerFocus(CaptureRequest.CONTROL_AF_TRIGGER_START);
        }
    }

    private static boolean supported(Integer count) { return count != null && count > 0; }

    private void applyMetering(Client client, CaptureRequest.Builder builder) {
        CameraCharacteristics info = cameraInfo;
        if (client.bias != 0) {
            Range<Integer> range = info.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
            Rational step = info.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP);
            if (range != null && step != null && step.floatValue() > 0)
                builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION,
                        range.clamp(Math.round((client.bias - 96) / (6 * step.floatValue()))));
        }
        // CANCEL must still use AUTO after the point has been cleared.
        if (client.scanning) builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO);
        if (!client.point.hasPoint()) return;
        Rect sensor = info.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        if (sensor == null || sensor.isEmpty()) return;
        boolean swap = copyRotation == 90 || copyRotation == 270;
        CameraMetering box = new CameraMetering(sensor.width(), sensor.height(),
                swap ? reader.getHeight() : reader.getWidth(), swap ? reader.getWidth() : reader.getHeight(),
                client.point.cropWidth, client.point.cropHeight, client.rotation, client.point.command);
        MeteringRectangle[] regions = {new MeteringRectangle(sensor.left + box.left, sensor.top + box.top,
                box.size, box.size, MeteringRectangle.METERING_WEIGHT_MAX)};
        if (supported(info.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE)))
            builder.set(CaptureRequest.CONTROL_AE_REGIONS, regions);
        if (supported(info.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF))) {
            builder.set(CaptureRequest.CONTROL_AF_REGIONS, regions);
        }
    }

    private static boolean supportsMode(CameraCharacteristics info, CameraCharacteristics.Key<int[]> key, int wanted) {
        return info != null && CameraMetering.hasMode(optional(info, key), wanted);
    }

    private static Float resolveZoom(CameraCharacteristics info, Float baseZoom, Float guestZoom) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || info == null) return baseZoom;
        android.util.Range<Float> range = optional(info, CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
        if (range == null) return baseZoom;
        return CameraSelection.effectiveZoomRatio(baseZoom, guestZoom, range.getLower(), range.getUpper());
    }

    private static float sourceMaxGuestZoom(Source source) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || source == null || source.info == null)
            return 1.0f;
        android.util.Range<Float> range = optional(source.info, CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
        if (range == null) return 1.0f;
        return CameraSelection.maxGuestZoom(source.zoom, range.getLower(), range.getUpper());
    }

    private float rearMaxGuestZoom(Client owner) {
        if (owner != null && !owner.front && owner.maxGuestZoom > 0f) return owner.maxGuestZoom;
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return 1.0f;
        CameraManager manager = activity.getSystemService(CameraManager.class);
        if (manager == null) return 1.0f;
        try {
            boolean preferWide = Device.current(activity) == Device.PHONE
                    && activity.getSharedPreferences("panel", Context.MODE_PRIVATE).getBoolean(PREFER_WIDE, false);
            Request req = (owner != null && !owner.front && owner.wide) ? Request.WIDE
                    : preferWide ? Request.PREFER_WIDE : Request.BACK;
            Source source = sources(activity, manager, req, owner != null ? owner.sentCameraId : null).selected();
            float max = sourceMaxGuestZoom(source);
            if (owner != null && !owner.front && owner.maxGuestZoom <= 0f) owner.maxGuestZoom = max;
            return max;
        } catch (CameraAccessException | SecurityException e) {
            return 1.0f;
        }
    }

    private void resetZoomPeers() {
        List<LocalSocket> toClose;
        synchronized (this) {
            if (zoomPeers.isEmpty()) return;
            currentZoomEpoch = ++zoomEpoch;
            toClose = new ArrayList<>(zoomPeers);
        }
        for (LocalSocket zoomPeer : toClose) disconnect(zoomPeer);
    }

    private void setZoomRatio(float targetZoom, long peerEpoch) {
        synchronized (this) {
            if (closed || peerEpoch != zoomEpoch) return;
            pendingGuestZoom = targetZoom;
        }
        handler.removeCallbacks(applyZoomTask);
        handler.post(applyZoomTask);
    }

    private void applyPendingZoom() {
        Float requested = pendingGuestZoom;
        Client client = activeClient;
        if (requested == null || closed || paused || session == null || camera == null
                || reader == null || client == null || client != current || client.front || !client.stream.useWideZoom()) return;
        Float target = resolveZoom(cameraInfo, baseZoomRatio, requested);
        if (target == null) return;
        if (zoomRatio != null && Math.abs(zoomRatio - target) < 0.005f) return;
        zoomRatio = target;
        if (activeFlashCaptureMode != 0) {
            client.userGuestZoom = requested;
            return;
        }
        try {
            session.setRepeatingRequest(request(CameraDevice.TEMPLATE_PREVIEW, reader.getSurface()),
                    previewCallback, handler);
            client.userGuestZoom = requested;
        } catch (CameraAccessException | RuntimeException e) {
            client.userGuestZoom = requested;
            Log.w("iDroidCamera", "Failed to apply zoom " + target + ", recovering", e);
            fail(client, "request rejected", true);
        }
    }

    private static int advertisedMaxFrameRate(Context context, Source source) {
        if (source == null || source.info == null) return 30;
        Size preview = previewSize(context, source.sizes);
        if (preview == null) preview = source.still;
        Size still = source.still;
        boolean separateStill = still != null && !still.equals(preview);
        boolean stillIsJpeg = separateStill && supportsSize(jpegSizes(source.info), still);
        return advertisedMaxFrameRate(context, source.info, preview, separateStill ? still : null, stillIsJpeg);
    }

    private static int advertisedMaxFrameRate(Context context, CameraCharacteristics info,
                                              Size preview, Size still, boolean stillIsJpeg) {
        if (info == null || preview == null) return 30;
        android.util.Range<Integer>[] ranges =
                info.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        if (ranges == null || ranges.length == 0) return 30;
        StreamConfigurationMap map =
                info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        if (map == null) return 30;
        long minDur = map.getOutputMinFrameDuration(ImageFormat.YUV_420_888, preview);
        long pairedYuvStillDur = (still != null && !stillIsJpeg && !still.equals(preview))
                ? map.getOutputMinFrameDuration(ImageFormat.YUV_420_888, still) : 0L;
        int[] lowers = new int[ranges.length];
        int[] uppers = new int[ranges.length];
        for (int i = 0; i < ranges.length; i++) {
            lowers[i] = ranges[i].getLower();
            uppers[i] = ranges[i].getUpper();
        }
        return CameraSelection.advertisedMaxFrameRate(
                constrainedMemory(context), lowers, uppers, minDur, pairedYuvStillDur);
    }

    private android.util.Range<Integer> resolveFpsRange(CameraCharacteristics info, Size preview,
                                                        Size still, boolean stillIsJpeg, FpsRequest req) {
        if (info == null || preview == null || req == null || req.max != 60) return null;
        if (advertisedMaxFrameRate(activity, info, preview, still, stillIsJpeg) < 60) return null;
        android.util.Range<Integer>[] ranges =
                info.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        if (ranges == null || ranges.length == 0) return null;
        int[] lowers = new int[ranges.length];
        int[] uppers = new int[ranges.length];
        for (int i = 0; i < ranges.length; i++) {
            lowers[i] = ranges[i].getLower();
            uppers[i] = ranges[i].getUpper();
        }
        int idx = CameraSelection.selectFpsRangeIndex(lowers, uppers, req.min, req.max);
        return idx >= 0 ? ranges[idx] : null;
    }

    private void applyTargetFps(Client client) {
        if (closed || current != client || activeClient != client || paused || !client.supportsHighFps
                || session == null || camera == null || reader == null)
            return;
        Size preview = new Size(reader.getWidth(), reader.getHeight());
        Size still = stillReader != null ? new Size(stillReader.getWidth(), stillReader.getHeight()) : null;
        FpsRequest req = client.requestedFps;
        android.util.Range<Integer> resolved = resolveFpsRange(cameraInfo, preview, still, stillReaderIsJpeg, req);
        if (resolved == null ? targetFpsRange == null : resolved.equals(targetFpsRange)) return;
        targetFpsRange = resolved;
        Log.i("iDroidCamera", "Camera2 target FPS -> "
                + (resolved == null ? "default (<=30)" : resolved)
                + (req == null ? "" : " (requested " + req.min + "-" + req.max + ")"));
        // Remember the new range, but do not replace an active flash metering request.
        if (activeFlashCaptureMode != 0) return;
        try {
            repeatPreview(client, false);
        } catch (CameraAccessException | RuntimeException e) {
            Log.w("iDroidCamera", "Failed to apply target FPS " + resolved + ", recovering", e);
            fail(client, "request rejected", true);
        }
    }

    private CaptureRequest request(int template, Surface target) throws CameraAccessException {
        return requestBuilder(template, target).build();
    }

    private CaptureRequest.Builder requestBuilder(int template, Surface target) throws CameraAccessException {
        return requestBuilder(template, target, CameraFlash.CMD_STILL_FLASH_OFF,
                CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE);
    }

    private CaptureRequest request(int template, Surface target, int flashMode, int aePrecaptureTrigger)
            throws CameraAccessException {
        return requestBuilder(template, target, flashMode, aePrecaptureTrigger).build();
    }

    private CaptureRequest.Builder requestBuilder(int template, Surface target, int flashMode,
                                                  int aePrecaptureTrigger) throws CameraAccessException {
        CaptureRequest.Builder builder = camera.createCaptureRequest(template);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && cameraRotation != null)
            builder.set(CaptureRequest.SCALER_ROTATE_AND_CROP, cameraRotation);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && zoomRatio != null)
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoomRatio);
        boolean highFps = template == CameraDevice.TEMPLATE_PREVIEW
                && targetFpsRange != null && targetFpsRange.getUpper() > 30;
        if (highFps) {
            builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, targetFpsRange);
        }
        if (highFps && supportsMode(cameraInfo, CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES,
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO))
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
        else if (supportsMode(cameraInfo, CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES,
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE))
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
        boolean supportsAeOn = supportsMode(cameraInfo, CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES,
                CaptureRequest.CONTROL_AE_MODE_ON);
        boolean supportsAeAutoFlash = supportsMode(cameraInfo, CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES,
                CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH);
        boolean supportsAeAlwaysFlash = supportsMode(cameraInfo, CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES,
                CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH);
        int aeMode = CameraFlash.resolveAeMode(flashMode, torchOn, cameraHasFlash,
                supportsAeOn, supportsAeAutoFlash, supportsAeAlwaysFlash);
        if (aeMode >= 0) builder.set(CaptureRequest.CONTROL_AE_MODE, aeMode);
        if (supportsMode(cameraInfo, CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES,
                CaptureRequest.CONTROL_AWB_MODE_AUTO))
            builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO);
        if (supportsMode(cameraInfo, CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION,
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON))
            builder.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON);
        if (template == CameraDevice.TEMPLATE_STILL_CAPTURE) {
            if (stillReaderIsJpeg) {
                builder.set(CaptureRequest.JPEG_QUALITY, (byte) 97);
                builder.set(CaptureRequest.JPEG_ORIENTATION, 0);
            }
            if (supportsMode(cameraInfo, CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES, CaptureRequest.EDGE_MODE_HIGH_QUALITY))
                builder.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_HIGH_QUALITY);
            if (supportsMode(cameraInfo, CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES,
                    CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY))
                builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY);
        }
        int hwFlash = CameraFlash.resolveFlashMode(flashMode, template == CameraDevice.TEMPLATE_STILL_CAPTURE,
                torchOn, cameraHasFlash, supportsAeAlwaysFlash);
        builder.set(CaptureRequest.FLASH_MODE, hwFlash);
        if (aePrecaptureTrigger != CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE)
            builder.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, aePrecaptureTrigger);
        applyMetering(activeClient, builder);
        builder.addTarget(target);
        return builder;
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
            stillReaderIsJpeg = false;
            if (!still.equals(preview)) {
                boolean wantJpeg = client.sentStillJpeg != null
                        ? client.sentStillJpeg
                        : supportsSize(jpegSizes(source.info), still);
                if (wantJpeg && (client.sentStill == null || still.equals(client.sentStill))) {
                    stillReaderIsJpeg = true;
                    stillReader = makeJpegStillReader(client, out, still);
                } else if (constrainedMemory(activity)) {
                    // Reopen after a JPEG error without a second YUV stream.
                    photoSize = preview;
                    client.stream.profile = CameraStream.SINGLE;
                } else {
                    stillReader = makeReader(client, out, still, 1);
                }
            }
            configureSessionOrRetry(client);
        } catch (IOException e) {
            disconnect(client.socket);
        } catch (CameraAccessException | RuntimeException e) {
            Log.w(TAG, "Preview configuration failed", e);
            fail(client, "configuration rejected", true);
        }
    }

    private static long area(Size size) { return (long) size.getWidth() * size.getHeight(); }

    private void configureSessionOrRetry(Client client) throws CameraAccessException, IOException {
        while (true) {
            try {
                configureSession(client);
                return;
            } catch (IllegalArgumentException e) {
                if (!stepDownConfiguration(client)) throw e;
            }
        }
    }

    private void configureSession(Client client) throws CameraAccessException {
        List<Surface> targets = new ArrayList<>();
        targets.add(reader.getSurface());
        if (stillReader != null) targets.add(stillReader.getSurface());
        final int opened = generation;
        camera.createCaptureSession(targets, new CameraCaptureSession.StateCallback() {
            @Override public void onConfigured(CameraCaptureSession configured) {
                if (opened != generation || current != client || closed || paused) {
                    closeResource(configured);
                    return;
                }
                session = configured;
                try {
                    // Consume any zoom update that arrived while the capture session was configuring.
                    if (!client.front && client.stream.useWideZoom()) {
                        Float guestZoom = pendingGuestZoom != null ? pendingGuestZoom : client.userGuestZoom;
                        Float resolved = resolveZoom(cameraInfo, baseZoomRatio, guestZoom);
                        if (resolved != null) {
                            zoomRatio = resolved;
                            if (guestZoom != null) client.userGuestZoom = guestZoom;
                        }
                    }
                    client.supportsHighFps = false;
                    try {
                        Size paired = stillReader == null ? null : photoSize;
                        client.supportsHighFps = client.stream.profile < CameraStream.SMALL &&
                                advertisedMaxFrameRate(activity, cameraInfo, previewSize, paired, stillReaderIsJpeg) >= 60;
                        if (client.supportsHighFps)
                            targetFpsRange = resolveFpsRange(cameraInfo, previewSize, paired,
                                    stillReaderIsJpeg, client.requestedFps);
                    } catch (RuntimeException unavailable) {
                        Log.w(TAG, "Using default preview rate", unavailable);
                        client.supportsHighFps = false;
                    }
                    client.sentStillJpeg = stillReaderIsJpeg;
                    torchOn = TorchLink.cameraConfigured(camera.getId(), !client.front && cameraHasFlash, torch);
                    Log.i("iDroidCamera", "Camera2 " + camera.getId() + " preview " + reader.getWidth() + "x" +
                          reader.getHeight() + " still " + photoSize.getWidth() + "x" + photoSize.getHeight()
                          + (stillReaderIsJpeg ? " (JPEG)" : " (YUV)") + " copy rotation " + copyRotation
                          + (zoomRatio == null ? "" : " zoom " + zoomRatio)
                          + (targetFpsRange == null ? "" : " fps " + targetFpsRange)
                          + (torchOn ? " torch=on" : ""));
                    repeatPreview(client, client.point.hasPoint());
                    TorchLink.cameraTorchSet(torch, torchOn);
                } catch (CameraAccessException | RuntimeException e) {
                    Log.w(TAG, "Preview request failed", e);
                    fail(client, "preview rejected", true);
                }
            }
            @Override public void onConfigureFailed(CameraCaptureSession failed) {
                closeResource(failed);
                if (opened != generation || !usable(client)) return;
                try {
                    if (stepDownConfiguration(client)) configureSessionOrRetry(client);
                    else fail(client, "configuration rejected", true);
                } catch (IOException e) {
                    disconnect(client.socket);
                } catch (CameraAccessException | RuntimeException e) {
                    Log.w(TAG, "Preview configuration failed", e);
                    fail(client, "configuration rejected", true);
                }
            }
        }, handler);
    }

    // Try YUV instead of JPEG, then use a single preview stream. CameraScale
    // preserves the dimensions already announced on the guest connection.
    private boolean stepDownConfiguration(Client client) throws IOException {
        if (stillReader == null) return false;
        closeResource(stillReader);
        stillReader = null;
        boolean tryYuv = stillReaderIsJpeg && !constrainedMemory(activity);
        stillReaderIsJpeg = false;
        if (tryYuv) {
            stillReader = makeReader(client, client.socket.getOutputStream(), photoSize, 1);
        } else {
            photoSize = previewSize;
            client.stream.profile = CameraStream.SINGLE;
        }
        return true;
    }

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

    // There is only one outstanding hardware shutter. Keep it at the front of
    // the queue until its bytes are ready, so a pause, camera disconnect or
    // failed JPEG decode cannot lose it or submit it twice after recovery.
    private void writeFrame(Client client, OutputStream out, byte[] first, byte[] data,
                            boolean shot, Runnable drained) {
        if (shot) {
            client.pendingStillShots.removeFirst();
            client.stream.delivered();
            client.writingStill = true;
        }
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
            } finally {
                writingSince = 0;
                handler.post(() -> {
                    if (shot) client.writingStill = false;
                    if (client.stream.written()) open(client);
                    else if (usable(client) && activeClient == client && !trimStillIfIdle(client)) drained.run();
                });
            }
        });
    }

    private boolean decodeLater(Runnable decode) {
        if (closed) return false;
        if (jpegDecoder == null) {
            HandlerThread worker = new HandlerThread("camera-jpeg");
            try {
                worker.start();
                jpegDecoder = new Handler(worker.getLooper());
            } catch (RuntimeException | OutOfMemoryError e) {
                worker.quitSafely();
                return false;
            }
        }
        return jpegDecoder.post(decode);
    }

    private ImageReader makeJpegStillReader(Client client, OutputStream out, Size size) {
        int width = size.getWidth(), height = size.getHeight(), rotation = copyRotation;
        boolean swap = rotation == 90 || rotation == 270;
        int wireW = swap ? height : width;
        int wireH = swap ? width : height;
        final int readerGeneration = generation;
        ImageReader images = ImageReader.newInstance(width, height, ImageFormat.JPEG, 2);
        images.setOnImageAvailableListener(source -> {
            if (!usable(client) || source != stillReader || readerGeneration != generation) return;
            byte[] jpeg;
            long ts;
            try (Image image = source.acquireNextImage()) {
                if (image == null || client.pendingStillShots.isEmpty()) return;
                ts = image.getTimestamp();
                ByteBuffer buf = image.getPlanes()[0].getBuffer();
                jpeg = new byte[buf.remaining()];
                buf.get(jpeg);
            } catch (RuntimeException | OutOfMemoryError e) {
                client.sentStillJpeg = false;
                fail(client, "JPEG capture failed", e instanceof OutOfMemoryError);
                return;
            }
            boolean queued = decodeLater(() -> {
                if (!usable(client)) return;
                byte[] frame;
                try {
                    frame = CameraJpeg.decodeToNv12Frame(jpeg, wireW, wireH, rotation, ts);
                } catch (OutOfMemoryError exhausted) {
                    // Do not replace the JPEG reader with two full-size YUV
                    // buffers after an allocation failure. Retry at preview size.
                    handler.post(() -> {
                        if (usable(client) && source == stillReader && readerGeneration == generation)
                            fail(client, "not enough memory for JPEG", true);
                    });
                    return;
                } catch (RuntimeException e) {
                    Log.w(TAG, "Cannot decode still", e);
                    frame = null;
                }
                byte[] decoded = frame;
                handler.post(() -> {
                    if (!usable(client) || source != stillReader || readerGeneration != generation) return;
                    if (decoded == null) {
                        client.sentStillJpeg = false;
                        fail(client, "retrying still without JPEG", false);
                        return;
                    }
                    // Previews kept flowing during decode. Stamp in socket order.
                    ByteBuffer.wrap(decoded).order(ByteOrder.LITTLE_ENDIAN).putLong(1,
                            client.stream.timestamp(ts, System.nanoTime()));
                    writeFrame(client, out, null, decoded, true, () -> drainDeferredStillShots(client));
                });
            });
            if (!queued && usable(client)) fail(client, "JPEG decoder unavailable", true);
        }, handler);
        return images;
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
            private final int readerGen = client.previewShots.readerGeneration();
            private final Runnable drain = () -> onImageAvailable(images);
            private boolean sending;
            private Image pending;
            private boolean pendingShot;
            private final CameraScale[] scales = new CameraScale[2];

            private boolean live() {
                return opened == generation && usable(client) && images == (tag == 1 ? stillReader : reader);
            }

            @Override public void onImageAvailable(ImageReader source) {
                if (!live() || sending && tag == 1) return;
                try {
                    acquire(source);
                } catch (RuntimeException e) {
                    Log.w(TAG, "Reader unavailable", e);
                    fail(client, "reader failed", true);
                }
            }

            private void acquire(ImageReader source) {
                if (tag == 1) {
                    Image next = source.acquireNextImage();
                    if (next == null) return;
                    if (client.pendingStillShots.isEmpty()) next.close();
                    else send(source, next, true);
                    return;
                }
                // Drain in timestamp order while waiting for a flashed preview-only capture so a
                // later ordinary preview cannot skip over or replace the flashed frame.
                if (client.previewShots.deferUntilFlashTimestamp(drain)) return;
                boolean ordered = client.previewShots.awaitingFlash();
                for (;;) {
                    Image next = ordered ? source.acquireNextImage() : source.acquireLatestImage();
                    if (next == null) return;
                    client.stream.received(now());
                    int action = client.previewShots.onFrameAcquired(next.getTimestamp(), sending);
                    if (ordered && !client.previewShots.awaitingFlash()) {
                        handler.removeCallbacks(previewFlashTimeout);
                        client.retryingPreviewFlash = false;
                    }
                    if (action == CameraFlash.PreviewShotTracker.ACTION_DROP) {
                        next.close();
                        if (!ordered) return;
                        continue;
                    }
                    if (action == CameraFlash.PreviewShotTracker.ACTION_STORE_PREVIEW
                            || action == CameraFlash.PreviewShotTracker.ACTION_STORE_STILL) {
                        if (pending != null) pending.close();
                        pending = next;
                        pendingShot = action == CameraFlash.PreviewShotTracker.ACTION_STORE_STILL;
                        if (!ordered || pendingShot) return;
                        continue;
                    }
                    send(source, next, action == CameraFlash.PreviewShotTracker.ACTION_SEND_STILL);
                    return;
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
                sending = true;
                writeFrame(client, out, first, data, shot, () -> {
                    sending = false;
                    if (!live()) return;
                    if (pending != null) {
                        Image latest = pending;
                        pending = null;
                        client.previewShots.clearPending(readerGen);
                        send(source, latest, pendingShot);
                    } else if (tag == 0 && client.previewShots.awaitingFlash()) {
                        onImageAvailable(source);
                    }
                    if (live()) drainDeferredStillShots(client);
                });
            }
        }, handler);
        return images;
    }

    private void captureStill(Client client, int flashMode) {
        if (current != client || closed) return;
        client.pendingStillShots.addLast(flashMode);
        client.stream.shutter();
        drainDeferredStillShots(client);
    }

    private boolean canSubmit(Client client) {
        return activeClient == client && usable(client) && session != null && client.stream.ready()
                && client.stream.wantsShot() && !client.writingStill && activeFlashCaptureMode == 0;
    }

    private void drainDeferredStillShots(Client client) {
        if (!canSubmit(client) || afTimeoutScheduled) return;
        boolean afScanning = cameraHasAutoFocus && (lastAfState == CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN
                || lastAfState == CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN);
        if (afScanning) {
            afTimeoutScheduled = true;
            handler.postDelayed(afCaptureTimeout, 350);
        } else firePendingAfCaptures();
    }

    private void firePendingAfCaptures() {
        handler.removeCallbacks(afCaptureTimeout);
        afTimeoutScheduled = false;
        Client client = activeClient;
        if (client == null || !canSubmit(client)) return;
        client.stream.submitted(now());
        startStillCapture(client, client.pendingStillShots.getFirst());
    }

    private void startStillCapture(Client client, int flashMode) {
        if (current != client || activeClient != client || session == null) return;
        boolean supportsAeAutoFlash = supportsMode(cameraInfo, CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES,
                CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH);
        boolean supportsAeAlwaysFlash = supportsMode(cameraInfo, CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES,
                CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH);
        // Only take the bright-scene Auto shortcut when live exposure metadata confirms bright light.
        boolean isDarkOrUnknown = lastSceneMeta == null || !lastSceneMeta.isConfirmedBright();
        if (CameraFlash.needsAePrecapture(flashMode, torchOn, cameraHasFlash,
                supportsAeAutoFlash, supportsAeAlwaysFlash, lastAeState, isDarkOrUnknown)) {
            beginAePrecapture(client, flashMode);
            return;
        }
        boolean previewStillRequest = !torchOn && cameraHasFlash
                && (flashMode == CameraFlash.CMD_STILL_FLASH_ON
                    || (flashMode == CameraFlash.CMD_STILL_FLASH_AUTO && supportsAeAutoFlash && isDarkOrUnknown));
        if (stillReader == null && !previewStillRequest) {
            client.retryingPreviewFlash = false;
            client.previewShots.requestPlainShot();
            return;
        }
        fireStillCapture(client, flashMode);
    }

    private void beginAePrecapture(Client client, int flashMode) {
        if (current != client || activeClient != client || session == null || reader == null) return;
        activeFlashCaptureMode = flashMode;
        waitingForAePrecapture = true;
        precaptureTriggerFrame = -1;
        final CameraCaptureSession activeSession = session;
        try {
            session.setRepeatingRequest(
                    request(CameraDevice.TEMPLATE_PREVIEW, reader.getSurface(), flashMode,
                            CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE),
                    previewCallback, handler);
            CaptureRequest precapture = request(CameraDevice.TEMPLATE_PREVIEW, reader.getSurface(),
                    flashMode, CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_START);
            session.capture(precapture, new CameraCaptureSession.CaptureCallback() {
                @Override public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest req,
                                                         TotalCaptureResult result) {
                    if (s != session || s != activeSession || !waitingForAePrecapture) return;
                    precaptureTriggerFrame = result.getFrameNumber();
                    Integer ae = result.get(CaptureResult.CONTROL_AE_STATE);
                    if (ae != null) {
                        lastAeState = ae;
                        if (CameraFlash.isAePrecaptureDone(ae)) finishAePrecapture();
                    }
                }
                @Override public void onCaptureFailed(CameraCaptureSession s, CaptureRequest req,
                                                      CaptureFailure failure) {
                    if (s == session && s == activeSession && waitingForAePrecapture)
                        finishAePrecapture();
                }
            }, handler);
            handler.removeCallbacks(aePrecaptureTimeout);
            handler.postDelayed(aePrecaptureTimeout, AE_PRECAPTURE_TIMEOUT_MS);
        } catch (CameraAccessException | RuntimeException e) {
            if (stillReader == null) {
                recoverPreviewFlash();
                return;
            }
            activeFlashCaptureMode = 0;
            waitingForAePrecapture = false;
            precaptureTriggerFrame = -1;
            fail(client, "capture interrupted", true);
        }
    }

    private void finishAePrecapture() {
        handler.removeCallbacks(aePrecaptureTimeout);
        if (!waitingForAePrecapture) return;
        waitingForAePrecapture = false;
        precaptureTriggerFrame = -1;
        Client client = activeClient;
        int flashMode = activeFlashCaptureMode;
        if (client == null || current != client || session == null) {
            activeFlashCaptureMode = 0;
            return;
        }
        fireStillCapture(client, flashMode);
    }

    private void fireStillCapture(Client client, int flashMode) {
        if (current != client || activeClient != client || session == null) return;
        Surface target = stillReader != null ? stillReader.getSurface() : reader != null ? reader.getSurface() : null;
        if (target == null) return;
        final boolean finishFlash = activeFlashCaptureMode != 0;
        final boolean previewFlashShot = stillReader == null;
        final CameraCaptureSession activeSession = session;
        if (previewFlashShot) client.previewShots.expectFlashShot(flashMode);
        try {
            if (flashMode != CameraFlash.CMD_STILL_FLASH_OFF)
                Log.i("iDroidCamera", "capturing still with flash=" + flashMode + " ae=" + lastAeState);
            CaptureRequest shot = request(CameraDevice.TEMPLATE_STILL_CAPTURE, target,
                    flashMode, CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE);
            session.capture(shot, new CameraCaptureSession.CaptureCallback() {
                @Override public void onCaptureStarted(CameraCaptureSession s, CaptureRequest req,
                                                       long timestamp, long frameNumber) {
                    if (previewFlashShot && s == session && s == activeSession && current == client)
                        client.previewShots.setFlashTimestamp(timestamp);
                }
                @Override public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest req,
                                                         TotalCaptureResult result) {
                    if (finishFlash && s == session && s == activeSession)
                        finishFlashCapture(client);
                }
                @Override public void onCaptureFailed(CameraCaptureSession s, CaptureRequest req,
                                                      CaptureFailure failure) {
                    if (s != session || s != activeSession || current != client) return;
                    if (previewFlashShot) {
                        handler.removeCallbacks(previewFlashTimeout);
                        client.previewShots.cancelFlashShot();
                    }
                    if (finishFlash) finishFlashCapture(client);
                    if (!paused) fail(client, "still capture failed", true);
                }
            }, handler);
            if (previewFlashShot) handler.postDelayed(previewFlashTimeout, PREVIEW_FLASH_TIMEOUT_MS);
        } catch (CameraAccessException | RuntimeException e) {
            activeFlashCaptureMode = 0;
            if (previewFlashShot) {
                recoverPreviewFlash();
                return;
            }
            fail(client, "still capture failed", true);
        }
    }

    private void recoverPreviewFlash() {
        Client client = activeClient;
        if (client == null || client != current
                || (!waitingForAePrecapture && !client.previewShots.awaitingFlash())) return;
        if (client.retryingPreviewFlash) {
            // Some cameras never report the flash timestamp. Do not restart
            // forever or label an unrelated preview as the flashed frame.
            client.pendingStillShots.removeFirst();
            client.pendingStillShots.addFirst(CameraFlash.CMD_STILL_FLASH_OFF);
        }
        client.retryingPreviewFlash = true;
        fail(client, "no matching flash frame", false);
    }

    private void finishFlashCapture(Client client) {
        activeFlashCaptureMode = 0;
        if (session == null || reader == null || current != client || activeClient != client) return;
        if (deferredFocusRelease) {
            deferredFocusRelease = false;
            releaseFocus.run();
            if (!client.pendingStillShots.isEmpty()) drainDeferredStillShots(client);
            return;
        }
        try {
            session.setRepeatingRequest(
                    request(CameraDevice.TEMPLATE_PREVIEW, reader.getSurface()),
                    previewCallback, handler);
        } catch (CameraAccessException | RuntimeException e) {
            fail(client, "capture interrupted", true);
            return;
        }
        if (!client.pendingStillShots.isEmpty()) drainDeferredStillShots(client);
    }

    private void maybeSendSceneMeta(TotalCaptureResult result) {
        Client client = activeClient;
        if (client == null || current != client || closed || !client.sceneMetaEnabled
                || client.sentPreview == null || activeFlashCaptureMode != 0 || torchOn) return;
        boolean aeSettled = lastAeState == CaptureResult.CONTROL_AE_STATE_CONVERGED
                || lastAeState == CaptureResult.CONTROL_AE_STATE_LOCKED
                || lastAeState == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED;
        if (!aeSettled) {
            // Avoid overwriting persisted dark-scene metadata with un-converged AE frames
            // right after a Video preview -> record stream reopen. Allow fallback after 10
            // frames for HALs that always report AE_STATE_INACTIVE.
            if (++unstableAeFrames < 10) return;
        } else {
            unstableAeFrames = 0;
        }
        Long expNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME);
        Integer iso = result.get(CaptureResult.SENSOR_SENSITIVITY);
        Float aperture = result.get(CaptureResult.LENS_APERTURE);
        boolean prevDark = lastSceneMeta != null ? lastSceneMeta.isDark() : lastKnownDarkScene;
        CameraFlash.SceneMeta meta = CameraFlash.computeSceneMeta(
                expNs != null ? expNs : 0L,
                iso != null ? iso : 0,
                aperture != null ? aperture : cameraAperture,
                lastAeState,
                prevDark);
        lastSceneMeta = meta;
        lastKnownDarkScene = meta.isDark();
        framesSinceSceneMeta++;
        if (client.writingMeta) return;
        if (!CameraFlash.shouldSendSceneMeta(lastSentSceneMeta, meta, framesSinceSceneMeta)) return;
        lastSentSceneMeta = meta;
        framesSinceSceneMeta = 0;
        byte[] packet = CameraFlash.encodeSceneMeta(meta);
        client.writingMeta = true;
        sender.post(() -> {
            try {
                if (current == client && !closed) client.socket.getOutputStream().write(packet);
            } catch (IOException e) {
                disconnect(client.socket);
            } finally {
                handler.post(() -> client.writingMeta = false);
            }
        });
    }

    private void setTorch(boolean on) {
        handler.post(() -> {
            if (activeClient == null || session == null) return;
            // The socket reader can accept a newer ON/OFF while this setter waits behind
            // onConfigured. Do not replay a request that the newer command already revoked.
            if (!TorchLink.isCurrentCameraRequest(torch, on)) return;
            if (torchOn != on) {
                torchOn = on;
                if (activeFlashCaptureMode == 0) {
                    try {
                        session.setRepeatingRequest(request(CameraDevice.TEMPLATE_PREVIEW, reader.getSurface()), previewCallback, handler);
                    } catch (CameraAccessException | RuntimeException e) {
                        fail(activeClient, "torch request failed", true);
                        return;
                    }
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
        handler.removeCallbacks(releaseFocus);
        deferredFocusRelease = false;
        if (activeClient != null) activeClient.scanning = false;
        handler.removeCallbacks(afCaptureTimeout);
        afTimeoutScheduled = false;
        lastAfState = CaptureResult.CONTROL_AF_STATE_INACTIVE;
        handler.removeCallbacks(applyZoomTask);
        lastPhysicalId = null;
        handler.removeCallbacks(aePrecaptureTimeout);
        handler.removeCallbacks(previewFlashTimeout);
        activeFlashCaptureMode = 0;
        waitingForAePrecapture = false;
        precaptureTriggerFrame = -1;
        lastAeState = CaptureResult.CONTROL_AE_STATE_INACTIVE;
        lastSceneMeta = null;
        lastSentSceneMeta = null;
        framesSinceSceneMeta = 0;
        unstableAeFrames = 0;
        if (activeClient != null) {
            activeClient.previewShots.onReaderClosed(false);
            activeClient.supportsHighFps = false;
        }
        baseZoomRatio = null;
        targetFpsRange = null;
        cameraInfo = null;
        cameraHasAutoFocus = false;
        cameraHasFlash = false;
        stillReaderIsJpeg = false;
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
            for (LocalSocket zoomPeer : zoomPeers) disconnect(zoomPeer);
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
        handler.post(() -> {
            if (jpegDecoder != null) {
                jpegDecoder.getLooper().quitSafely();
                jpegDecoder = null;
            }
            releaseCamera();
        });
        thread.quitSafely();
        socketThread.quitSafely();
    }
}
