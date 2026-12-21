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
    'android.graphics.ImageFormat': 'class ImageFormat {public static int YUV_420_888=35;}',
    'android.graphics.Rect': 'class Rect {public int left,right,top,bottom; public int width(){return 0;} public int height(){return 0;}}',
    'android.util.Size': 'record Size(int getWidth,int getHeight) {}',
    'android.util.SizeF': 'record SizeF(float getWidth,float getHeight) {}',
    'android.util.Range': 'record Range<T>(T getLower) {}',
    'android.util.DisplayMetrics': 'class DisplayMetrics {public int widthPixels=1080,heightPixels=1920;}',
    'android.hardware.display.DisplayManager': 'class DisplayManager {public android.view.Display getDisplay(int n){return null;}}',
    'android.view.Display': '''class Display {public static int DEFAULT_DISPLAY; public Mode getMode(){return null;}
        public record Mode(int getPhysicalWidth,int getPhysicalHeight) {}}''',
    'android.view.Surface': 'record Surface(android.media.ImageReader reader) {}',
    'android.util.Log': '''class Log {
        public static void i(String tag,String msg){System.out.println(msg);}
        public static void w(String tag,String msg,Throwable t){System.err.println(msg+": "+t);}
    }''',
    'android.os.SystemClock': 'class SystemClock {public static long uptimeMillis(){return System.nanoTime()/1000000;}}',
    'android.os.Process': 'class Process {public static int myUid(){return 1000;}}',
    'android.os.Build': '''class Build {public static class VERSION {public static int SDK_INT=35;}
        public static class VERSION_CODES {public static int P=28,R=30,S=31;}}''',
    'android.os.HandlerThread': '''class HandlerThread {
        ScheduledThreadPoolExecutor exec = new ScheduledThreadPoolExecutor(1);
        public HandlerThread(String name){exec.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);}
        public void start(){}
        public ScheduledThreadPoolExecutor getLooper(){return exec;}
        public void quitSafely(){exec.shutdown();}
    }''',
    'android.os.Handler': '''class Handler {
        final ScheduledThreadPoolExecutor exec;
        final Map<Runnable,Future<?>> timers=new ConcurrentHashMap<>();
        public Handler(ScheduledThreadPoolExecutor exec){this.exec=exec;}
        public static final Semaphore commands = new Semaphore(0);
        public void post(Runnable r){
            exec.execute(guard(r));
            if(Thread.currentThread().getName().equals("camera-peer"))exec.execute(commands::release);
        }
        Runnable guard(Runnable r){return ()->{try{r.run();}catch(Throwable t){t.printStackTrace(); System.exit(2);}};}
        public void postDelayed(Runnable r,long ms){timers.put(r,exec.schedule(guard(r),ms,TimeUnit.MILLISECONDS));}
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
    'android.net.LocalSocket': '''class LocalSocket implements Closeable {
        public static int SOCKET_STREAM=1;
        ServerSocketChannel server;
        SocketChannel socket;
        public LocalSocket(int kind)throws IOException{server=ServerSocketChannel.open(java.net.StandardProtocolFamily.UNIX);}
        LocalSocket(SocketChannel socket){this.socket=socket;}
        public void bind(LocalSocketAddress addr)throws IOException{server.bind(java.net.UnixDomainSocketAddress.of(addr.path()));}
        public ServerSocketChannel getFileDescriptor(){return server;}
        public LocalSocket getPeerCredentials(){return this;}
        public int getUid(){return 1000;}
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
        public android.util.Size[] getOutputSizes(int format){return new android.util.Size[]{
            new android.util.Size(640,480), new android.util.Size(1920,1080),new android.util.Size(4032,3024)};}
    }''',
    'android.hardware.camera2.CameraCharacteristics': '''class CameraCharacteristics {
        public static int LENS_FACING_FRONT=0,LENS_FACING_BACK=1,REQUEST_AVAILABLE_CAPABILITIES_BURST_CAPTURE=6;
        public static String LENS_FACING="side",SENSOR_ORIENTATION="mount",SCALER_STREAM_CONFIGURATION_MAP="map",
            REQUEST_AVAILABLE_CAPABILITIES="caps",CONTROL_ZOOM_RATIO_RANGE="zoom",LENS_INFO_AVAILABLE_FOCAL_LENGTHS="lens",
            LENS_INFO_AVAILABLE_APERTURES="f", SENSOR_INFO_PHYSICAL_SIZE="size",SENSOR_INFO_PIXEL_ARRAY_SIZE="pixels",
            LENS_INFO_MINIMUM_FOCUS_DISTANCE="focus",SCALER_AVAILABLE_ROTATE_AND_CROP_MODES="rotate";
        final boolean front;
        CameraCharacteristics(boolean front){this.front=front;}
        public Set<String> getPhysicalCameraIds(){return Set.of();}
        @SuppressWarnings("unchecked") public <T>T get(String k){
            Object value=switch(k){
                case "side" -> front?0:1;
                case "mount" -> 90;
                case "map" -> new android.hardware.camera2.params.StreamConfigurationMap();
                case "caps" -> new int[]{6};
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
    'android.hardware.camera2.CaptureRequest': '''class CaptureRequest {
        public static int SCALER_ROTATE_AND_CROP_NONE=0,SCALER_ROTATE_AND_CROP_180=2,SCALER_ROTATE_AND_CROP,
            CONTROL_ZOOM_RATIO,FLASH_MODE,FLASH_MODE_TORCH;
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
        public static class CaptureCallback {public void onCaptureFailed(CameraCaptureSession s,CaptureRequest req,CaptureFailure fail){}}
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
           'CameraLink CameraYuv CameraScale CameraStream CameraSelection LocalSocketInput PhonePerformance'.split()]
with tempfile.TemporaryDirectory(dir="build") as tmp:
    for key, code in stubs.items():
        package, name = key.rsplit('.', 1)
        file = Path(tmp, name + '.java')
        file.write_text(f'package {package};\n{imports}public {code}\n')
        sources.append(file)
    subprocess.run(['javac', '-d', tmp, *sources, 'tests/camera/BridgeTest.java'], check=True)
    subprocess.run(['java', '-ea', '-cp', tmp, 'dev.idroid.panel.BridgeTest', *sys.argv[1:]],
                   timeout=45, check=True)
