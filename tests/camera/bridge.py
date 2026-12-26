#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Compile the unmodified bridge on JDK 17+ against a small simulated Android API."""
from pathlib import Path
import subprocess
import sys
import tempfile

stubs = {
    'android.Manifest': 'class Manifest {public static class permission {public static String CAMERA="camera";}}',
    'android.content.pm.PackageManager': 'class PackageManager {public static int PERMISSION_GRANTED=0;}',
    'android.app.Activity': '''class Activity extends android.content.Context {
        public volatile boolean allowed;
        public volatile int prompts;
        public void runOnUiThread(Runnable r){
            Thread t = new Thread(r,"ui");
            t.start();
            try {t.join();}catch(InterruptedException e){throw new AssertionError(e);}
        }
        public int checkSelfPermission(String p){return allowed?0:-1;}
        public void requestPermissions(String[] p,int code){prompts++;}
    }''',
    'android.content.Context': '''class Context {
        public static int MODE_PRIVATE;
        public final CameraManager camera = new CameraManager();
        public <T> T getSystemService(Class<T> cls){
            if(cls==CameraManager.class)return cls.cast(camera);
            if(cls==android.app.ActivityManager.class)return cls.cast(new android.app.ActivityManager());
            return null;
        }
        public Context getSharedPreferences(String key,int flags){return this;}
        public boolean getBoolean(String key,boolean def){return key.equals("iphone_full_stills");}
        public Context getResources(){return this;}
        public android.util.DisplayMetrics getDisplayMetrics(){return new android.util.DisplayMetrics();}
    }''',
    'android.app.ActivityManager': '''class ActivityManager {
        public static class MemoryInfo {public long totalMem=12L<<30,availMem=8L<<30,threshold; public boolean lowMemory;}
        public void getMemoryInfo(MemoryInfo i){}
    }''',
    'android.graphics.ImageFormat': 'class ImageFormat {public static int YUV_420_888=35,JPEG=256;}',
    'android.graphics.Rect': 'class Rect {public int left,right,top,bottom; public int width(){return right-left;} public int height(){return bottom-top;} public boolean isEmpty(){return width()<=0||height()<=0;}}',
    'android.util.Rational': 'record Rational(float floatValue) {}',
    'android.hardware.camera2.params.MeteringRectangle': '''record MeteringRectangle(int x,int y,int w,int h,int weight){
        public static int METERING_WEIGHT_MAX=1000;
    }''',
    'android.util.Size': 'record Size(int getWidth,int getHeight) {}',
    'android.util.SizeF': 'record SizeF(float getWidth,float getHeight) {}',
    'android.util.Range': 'record Range<T extends Comparable<T>>(T getLower,T getUpper) {public T clamp(T value){return value.compareTo(getLower)<0?getLower:value.compareTo(getUpper)>0?getUpper:value;}}',
    'android.util.DisplayMetrics': 'class DisplayMetrics {public int widthPixels=1080,heightPixels=1920;}',
    'android.hardware.display.DisplayManager': 'class DisplayManager {public android.view.Display getDisplay(int n){return null;}}',
    'android.view.Display': '''class Display {public static int DEFAULT_DISPLAY; public Mode getMode(){return null;}
        public record Mode(int getPhysicalWidth,int getPhysicalHeight) {}}''',
    'android.view.Surface': 'record Surface(android.media.ImageReader reader) {}',
    'android.util.Log': '''class Log {
        public static void i(String tag,String msg){System.out.println(msg);}
        public static void w(String tag,String msg){System.err.println(msg);}
        public static void w(String tag,String msg,Throwable t){System.err.println(msg+": "+t);}
    }''',
    'android.os.SystemClock': 'class SystemClock {public static long uptimeMillis(){return System.nanoTime()/1000000;}}',
    'android.os.Process': 'class Process {public static int myUid(){return 1000;}}',
    'android.os.Build': '''class Build {public static String MANUFACTURER="samsung",MODEL="SM-S918B",DEVICE="dm3q";
        public static class VERSION {public static int SDK_INT=35;}
        public static class VERSION_CODES {public static int P=28,Q=29,R=30,S=31;}}''',
    'android.os.Looper': '''class Looper extends ScheduledThreadPoolExecutor {
        Looper(){super(1);setExecuteExistingDelayedTasksAfterShutdownPolicy(false);}
        public void quitSafely(){shutdown();}
    }''',
    'android.os.HandlerThread': '''class HandlerThread {
        final Looper exec = new Looper();
        public HandlerThread(String name){}
        public void start(){}
        public Looper getLooper(){return exec;}
        public boolean quitSafely(){exec.quitSafely();return true;}
    }''',
    'android.os.Handler': '''class Handler {
        final Looper exec;
        final Map<Runnable,Future<?>> timers=new ConcurrentHashMap<>();
        public Handler(Looper exec){this.exec=exec;}
        public Looper getLooper(){return exec;}
        public static final Semaphore commands = new Semaphore(0);
        public boolean post(Runnable r){
            // Android declines the post after quitSafely, including a concurrent shutdown.
            boolean command=Thread.currentThread().getName().equals("camera-peer");
            try{exec.execute(guard(()->{r.run(); if(command)commands.release();}));return true;}
            catch(RejectedExecutionException closed){return false;}
        }
        Runnable guard(Runnable r){return ()->{try{r.run();}catch(Throwable t){t.printStackTrace(); System.exit(2);}};}
        public boolean postDelayed(Runnable r,long ms){
            try{timers.put(r,exec.schedule(guard(r),ms,TimeUnit.MILLISECONDS));return true;}
            catch(RejectedExecutionException closed){return false;}
        }
        public void removeCallbacks(Runnable r){Future<?> f=timers.remove(r); if(f!=null)f.cancel(false);}
    }''',
    'android.widget.Toast': '''class Toast {public static int LENGTH_LONG;
        public static Toast makeText(Object c,int id,int d){return new Toast();} public void show(){}}''',
    'org.json.JSONException': 'class JSONException extends Exception {}',
    'org.json.JSONObject': '''class JSONObject {final Map<String,Object> map=new HashMap<>(); public Object get(String key){return map.get(key);}
        public JSONObject put(String k,Object v)throws JSONException{map.put(k,v);return this;}
        public boolean has(String k){return map.containsKey(k);}
    }''',
    'android.net.LocalSocketAddress': '''record LocalSocketAddress(String path,Namespace ns){
        public enum Namespace{FILESYSTEM}}''',
    'android.net.LocalServerSocket': '''record LocalServerSocket(ServerSocketChannel fd) {
        public LocalSocket accept()throws IOException{return new LocalSocket(fd.accept());}
        public void close()throws IOException{fd.close();}
    }''',
    'android.net.Credentials': 'record Credentials(int getPid,int getUid) {}',
    'android.net.LocalSocket': '''class LocalSocket implements Closeable {
        public static int SOCKET_STREAM=1;
        ServerSocketChannel server;
        SocketChannel socket;
        public LocalSocket(int kind)throws IOException{server=ServerSocketChannel.open(java.net.StandardProtocolFamily.UNIX);}
        LocalSocket(SocketChannel socket){this.socket=socket;}
        public void bind(LocalSocketAddress addr)throws IOException{server.bind(java.net.UnixDomainSocketAddress.of(addr.path()));}
        public ServerSocketChannel getFileDescriptor(){return server;}
        public Credentials getPeerCredentials(){return new Credentials(1234,1000);}
        public void setSoTimeout(int ms){}
        public InputStream getInputStream(){return Channels.newInputStream(socket);}
        public OutputStream getOutputStream()throws IOException{return new OutputStream(){
            public void write(int b)throws IOException{write(new byte[]{(byte)b});}
            public void write(byte[] b,int off,int len)throws IOException{
                ByteBuffer buf=ByteBuffer.wrap(b,off,len); while(buf.hasRemaining())socket.write(buf);
            }
        };}
        public void shutdownInput()throws IOException{socket.shutdownInput();}
        public void shutdownOutput()throws IOException{socket.shutdownOutput();}
        public void close()throws IOException{if(server!=null)server.close();else socket.close();}
    }''',
    'android.hardware.camera2.CameraAccessException': 'class CameraAccessException extends Exception {}',
    'android.hardware.camera2.params.StreamConfigurationMap': '''class StreamConfigurationMap {
        public long getOutputMinFrameDuration(int format,android.util.Size size){return 16666666L;}
        public android.util.Size[] getOutputSizes(int format){
            if(format==android.graphics.ImageFormat.JPEG)return null;
            return new android.util.Size[]{
            new android.util.Size(640,480), new android.util.Size(1920,1080),new android.util.Size(4032,3024)};}
    }''',
    'android.hardware.camera2.CameraCharacteristics': '''class CameraCharacteristics {
        public static int LENS_FACING_FRONT=0,LENS_FACING_BACK=1,REQUEST_AVAILABLE_CAPABILITIES_BURST_CAPTURE=6;
        public record Key<T>(String name){}
        public static Key<Integer> LENS_FACING=new Key<>("side"),SENSOR_ORIENTATION=new Key<>("mount"),
            CONTROL_MAX_REGIONS_AE=new Key<>("maxAe"),CONTROL_MAX_REGIONS_AF=new Key<>("maxAf");
        public static Key<android.hardware.camera2.params.StreamConfigurationMap> SCALER_STREAM_CONFIGURATION_MAP=new Key<>("map");
        public static Key<int[]> REQUEST_AVAILABLE_CAPABILITIES=new Key<>("caps"),SCALER_AVAILABLE_ROTATE_AND_CROP_MODES=new Key<>("rotate"),
            CONTROL_AE_AVAILABLE_MODES=new Key<>("ae"),CONTROL_AF_AVAILABLE_MODES=new Key<>("af"),
            CONTROL_AWB_AVAILABLE_MODES=new Key<>("awb"),EDGE_AVAILABLE_EDGE_MODES=new Key<>("edge"),
            NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES=new Key<>("noise"),LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION=new Key<>("ois");
        public static Key<android.util.Range<Float>> CONTROL_ZOOM_RATIO_RANGE=new Key<>("zoom");
        public static Key<android.util.Range<Integer>[]> CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES=new Key<>("fps");
        public static Key<android.util.Range<Integer>> CONTROL_AE_COMPENSATION_RANGE=new Key<>("comp");
        public static Key<android.util.Rational> CONTROL_AE_COMPENSATION_STEP=new Key<>("step");
        public static Key<android.util.SizeF> SENSOR_INFO_PHYSICAL_SIZE=new Key<>("size");
        public static Key<android.graphics.Rect> SENSOR_INFO_ACTIVE_ARRAY_SIZE=new Key<>("array");
        public static Key<float[]> LENS_INFO_AVAILABLE_FOCAL_LENGTHS=new Key<>("lens"),LENS_INFO_AVAILABLE_APERTURES=new Key<>("f");
        public static Key<Float> LENS_INFO_MINIMUM_FOCUS_DISTANCE=new Key<>("focus");
        public static Key<Boolean> FLASH_INFO_AVAILABLE=new Key<>("flash");
        final boolean front;
        CameraCharacteristics(boolean front){this.front=front;}
        public Set<String> getPhysicalCameraIds(){return Set.of();}
        @SuppressWarnings("unchecked") public <T>T get(Key<T> k){
            Object value=switch(k.name()){
                case "side" -> front?0:1;
                case "mount" -> 90;
                case "map" -> new android.hardware.camera2.params.StreamConfigurationMap();
                case "caps" -> new int[]{6};
                case "fps" -> new android.util.Range[]{new android.util.Range<>(30,60)};
                case "zoom" -> new android.util.Range<>(1f,4f);
                default -> null;
            };
            return (T)value;
        }
    }''',
    'android.hardware.camera2.CameraManager': '''class CameraManager {
        public volatile int opens,closes,rejected,shots;
        public volatile boolean rejectPair;
        public volatile CameraDevice device;
        public static class AvailabilityCallback {public void onCameraAvailable(String id){} public void onCameraAccessPrioritiesChanged(){}}
        public void registerAvailabilityCallback(AvailabilityCallback c, Handler h){}
        public void unregisterAvailabilityCallback(AvailabilityCallback c){}
        public String[] getCameraIdList()throws CameraAccessException{return new String[]{"rear","front"};}
        public CameraCharacteristics getCameraCharacteristics(String id)throws CameraAccessException{
            return new CameraCharacteristics(id.equals("front"));
        }
        public void openCamera(String id,CameraDevice.StateCallback cb,Handler h)throws CameraAccessException{
            opens++; device=new CameraDevice(this,id,cb,h); cb.onOpened(device);
        }
    }''',
    'android.hardware.camera2.CameraDevice': '''class CameraDevice implements AutoCloseable {
        public static int TEMPLATE_PREVIEW=1,TEMPLATE_STILL_CAPTURE=2;
        public static abstract class StateCallback {
            public static int ERROR_CAMERA_DEVICE=4,ERROR_CAMERA_SERVICE=5;
            public abstract void onOpened(CameraDevice d);
            public abstract void onDisconnected(CameraDevice d);
            public abstract void onError(CameraDevice d,int err);
        }
        final CameraManager m;
        final String id;
        final StateCallback cb;
        final Handler h;
        public volatile CameraCaptureSession session;
        CameraDevice(CameraManager m,String id,StateCallback cb,Handler h){this.m=m;this.id=id;this.cb=cb;this.h=h;}
        public void disconnect(){h.post(()->cb.onDisconnected(this));}
        public String getId(){return id;}
        public CaptureRequest.Builder createCaptureRequest(int t){return new CaptureRequest.Builder();}
        public void createCaptureSession(List<Surface> targets,CameraCaptureSession.StateCallback s,Handler h)throws CameraAccessException{
            CameraCaptureSession next=new CameraCaptureSession(m,targets);
            if(m.rejectPair && targets.size()==2){m.rejected++;s.onConfigureFailed(next);}
            else {s.onConfigured(next);session=next;}
        }
        public void close(){session=null;m.closes++;}
    }''',
    'android.hardware.camera2.CaptureResult': '''class CaptureResult {
        public static int CONTROL_AE_STATE,CONTROL_AF_STATE,CONTROL_AE_STATE_INACTIVE,CONTROL_AE_STATE_CONVERGED=2,
            CONTROL_AE_STATE_LOCKED=3,CONTROL_AE_STATE_FLASH_REQUIRED=4,CONTROL_AF_STATE_INACTIVE,
            CONTROL_AF_STATE_ACTIVE_SCAN=3,CONTROL_AF_STATE_PASSIVE_SCAN=1,LENS_APERTURE,
            LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID,SENSOR_EXPOSURE_TIME,SENSOR_SENSITIVITY;
        public <T> T get(int key){return null;}
        public long getFrameNumber(){return 1;}
    }''',
    'android.hardware.camera2.TotalCaptureResult': 'class TotalCaptureResult extends CaptureResult {}',
    'android.hardware.camera2.CaptureRequest': '''class CaptureRequest {
        public static int SCALER_ROTATE_AND_CROP_NONE=0,SCALER_ROTATE_AND_CROP_180=2,SCALER_ROTATE_AND_CROP,
            CONTROL_AE_EXPOSURE_COMPENSATION, CONTROL_AE_MODE, CONTROL_AE_MODE_ON,
            CONTROL_AE_MODE_ON_ALWAYS_FLASH, CONTROL_AE_MODE_ON_AUTO_FLASH,
            CONTROL_AE_PRECAPTURE_TRIGGER, CONTROL_AE_PRECAPTURE_TRIGGER_IDLE,
            CONTROL_AE_PRECAPTURE_TRIGGER_START, CONTROL_AE_REGIONS, CONTROL_AE_TARGET_FPS_RANGE,
            CONTROL_AF_MODE, CONTROL_AF_MODE_AUTO, CONTROL_AF_MODE_CONTINUOUS_PICTURE,
            CONTROL_AF_MODE_CONTINUOUS_VIDEO, CONTROL_AF_REGIONS, CONTROL_AF_TRIGGER,
            CONTROL_AF_TRIGGER_CANCEL, CONTROL_AF_TRIGGER_START, CONTROL_AWB_MODE,
            CONTROL_AWB_MODE_AUTO, CONTROL_ZOOM_RATIO, EDGE_MODE, EDGE_MODE_HIGH_QUALITY,
            FLASH_MODE, JPEG_ORIENTATION, JPEG_QUALITY, LENS_OPTICAL_STABILIZATION_MODE,
            LENS_OPTICAL_STABILIZATION_MODE_ON, NOISE_REDUCTION_MODE,
            NOISE_REDUCTION_MODE_HIGH_QUALITY;
        public static class Builder {
            public void set(int k,Object v){}
            public void addTarget(Surface target){}
            public CaptureRequest build(){return new CaptureRequest();}
        }
    }''',
    'android.hardware.camera2.CaptureFailure': 'class CaptureFailure {public boolean wasImageCaptured(){return false;}}',
    'android.hardware.camera2.CameraCaptureSession': '''class CameraCaptureSession implements AutoCloseable {
        public static abstract class StateCallback {
            public abstract void onConfigured(CameraCaptureSession s);
            public abstract void onConfigureFailed(CameraCaptureSession s);
        }
        public static class CaptureCallback {
            public void onCaptureStarted(CameraCaptureSession s,CaptureRequest req,long timestamp,long number){}
            public void onCaptureFailed(CameraCaptureSession s,CaptureRequest req,CaptureFailure fail){}
            public void onCaptureCompleted(CameraCaptureSession s,CaptureRequest req,TotalCaptureResult result){}
        }
        public final List<Surface> targets;
        final CameraManager m;
        CameraCaptureSession(CameraManager m,List<Surface> targets){this.m=m;this.targets=targets;}
        public void setRepeatingRequest(CaptureRequest r,CaptureCallback cb,Handler h)throws CameraAccessException{}
        public void capture(CaptureRequest r,CaptureCallback cb,Handler h)throws CameraAccessException{m.shots++;}
        public void close(){}
    }''',
    'android.media.ImageReader': '''class ImageReader implements AutoCloseable {
        public interface OnImageAvailableListener {void onImageAvailable(ImageReader src);}
        int w,h;
        Handler handler;
        OnImageAvailableListener listener;
        Image image;
        public static ImageReader newInstance(int w,int h,int f,int n){ImageReader r=new ImageReader();r.w=w;r.h=h;return r;}
        public void setOnImageAvailableListener(OnImageAvailableListener l,Handler h){listener=l;handler=h;}
        public void feed(Image next){handler.post(()->{image=next;listener.onImageAvailable(this);});}
        public Image acquireNextImage(){Image next=image;image=null;return next;}
        public Image acquireLatestImage(){return acquireNextImage();}
        public Surface getSurface(){return new Surface(this);}
        public int getWidth(){return w;}
        public int getHeight(){return h;}
        public void close(){}
    }''',
    'android.media.Image': '''record Image(int getWidth,int getHeight,long getTimestamp,Plane[] getPlanes) implements AutoCloseable {
        public record Plane(ByteBuffer getBuffer,int getRowStride,int getPixelStride){}
        public int getFormat(){return 35;}
        public android.graphics.Rect getCropRect(){return null;}
        public void close(){}
    }''',
}
imports = """
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.*;
import java.util.*;
import java.util.concurrent.*;
import android.hardware.camera2.*;
import android.view.Surface;
import android.os.Handler;
"""
panel = Path('app/src/dev/idroid/panel')
sources = [panel / (name + '.java') for name in
           'CameraLink CameraYuv CameraScale CameraStream CameraSelection CameraMetering CameraFlash CameraLensGeometry LocalSocketInput PhonePerformance'.split()]
with tempfile.TemporaryDirectory(dir="build") as tmp:
    for key, code in stubs.items():
        package, name = key.rsplit('.', 1)
        file = Path(tmp, name + '.java')
        file.write_text(f'package {package};\n{imports}public {code}\n')
        sources.append(file)
    subprocess.run(['javac', '-d', tmp, *sources, 'tests/camera/BridgeTest.java'], check=True)
    subprocess.run(['java', '-ea', '-cp', tmp, 'dev.idroid.panel.BridgeTest', *sys.argv[1:]],
                   timeout=45, check=True)
