// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.app.Activity;
import android.hardware.camera2.*;
import android.media.Image;
import android.media.ImageReader;
import java.io.*;
import java.net.UnixDomainSocketAddress;
import java.nio.*;
import java.nio.channels.SocketChannel;
import java.nio.file.*;
import java.util.Arrays;
import java.util.function.BooleanSupplier;
import org.json.JSONObject;

// The production CameraLink owns the server, permission gate, callbacks, packing,
// retries and writer. The peer uses a real bidirectional Unix domain socket.
public final class BridgeTest {
    private static void await(BooleanSupplier ready) throws Exception {
        long deadline = System.nanoTime() + 4_000_000_000L;
        while (!ready.getAsBoolean()) {
            if (System.nanoTime() > deadline) throw new AssertionError(CameraLink.report());
            Thread.sleep(5);
        }
    }

    // Three moving BT.601 bars. Padded planes expose accidental tight-row assumptions.
    static final int[][] BARS = {{81,145,41},{90,54,240},{240,34,110}};
    static Image image(int w, int h, int phase, long ts) {
        Image.Plane[] planes = new Image.Plane[3];
        for (int p=0; p<3; p++) {
            int cols = p==0 ? w : w/2, rows = p==0 ? h : h/2, row = cols+16;
            byte[] data = new byte[row*rows];
            for (int x=0; x<cols; x++) data[x] = (byte)BARS[p][(x*3/cols+phase)%3];
            for (int y=1; y<rows; y++) System.arraycopy(data,0,data,y*row,cols);
            planes[p] = new Image.Plane(ByteBuffer.wrap(data),row,1);
        }
        return new Image(w,h,ts,planes);
    }

    final Activity activity = new Activity();
    final CameraManager manager = activity.camera;
    SocketChannel peer;
    OutputStream trace;
    long last;
    int[] sizes;

    ByteBuffer read(int length) throws Exception {
        ByteBuffer b = ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN);
        while (b.hasRemaining()) if (peer.read(b)<0) throw new EOFException();
        trace.write(b.array());
        return b.flip();
    }

    void inventory() throws Exception {
        JSONObject lenses = CameraLink.capabilities(activity);
        for (String side : new String[]{"Front", "Back"}) {
            assert lenses.has(side+" Camera");
            for (String kind : new String[]{"Ultra Wide", "Telephoto"})
                assert !lenses.has(side+" "+kind+" Camera");
        }
        assert ((JSONObject)lenses.get("Back Camera")).get("width").equals(4032);
    }

    void frame(int index, boolean shot, int phase, long ts) throws Exception {
        ImageReader reader = manager.device.session.targets.get(index).reader();
        int w = reader.getWidth(), h = reader.getHeight();
        reader.feed(image(w,h,phase,ts));
        if (sizes==null) {
            sizes = new int[4];
            read(16).asIntBuffer().get(sizes);
            assert Arrays.equals(sizes,new int[]{1920,1080, manager.rejectPair ? 1920:4032,
                    manager.rejectPair ? 1080:3024}) : Arrays.toString(sizes);
        }
        ByteBuffer head = read(9);
        int tag = head.get();
        assert tag == (shot?1:0);
        long pts = head.getLong();
        assert pts>last;
        last = pts;
        assert w==sizes[tag*2] && h==sizes[tag*2+1];
        ByteBuffer data = read(w*h*3/2);
        for (int x=0; x<3; x++) {
            int bar = (x+phase)%3;
            int col = (2*x+1)*w/6;
            assert (data.get((h-1)*w+col)&255)==BARS[0][bar];
            int uv = w*h+(h/2-1)*w+(col&~1);
            assert (data.get(uv)&255)==BARS[1][bar] && (data.get(uv+1)&255)==BARS[2][bar];
        }
    }

    void session(boolean single, Path out) throws Exception {
        manager.rejectPair = single;
        if (single) inventory();
        else activity.allowed = true;
        try (CameraLink link = new CameraLink(activity);
             SocketChannel socket = SocketChannel.open(UnixDomainSocketAddress.of(Kernel.dir.resolve("camera.sock")));
             OutputStream file = new BufferedOutputStream(Files.newOutputStream(out))) {
            trace = file;
            peer = socket;
            peer.write(ByteBuffer.wrap(new byte[]{(byte)(single?5:7)}));
            if (single) {
                await(()->activity.prompts==1);
                link.permissionResult(false);
                link.resume();
                assert manager.opens==0 && activity.prompts==1;
                activity.allowed = true;
                link.resume();
            }
            inventory();
            await(()->manager.device!=null && manager.device.session!=null);
            assert manager.rejected==(single?1:0);
            assert manager.device.getId().equals(single?"rear":"front");
            for (int i=0; i<8; i++) {
                if (i==3) {
                    android.os.Handler.commands.drainPermits();
                    peer.write(ByteBuffer.wrap(new byte[]{1}));
                    assert android.os.Handler.commands.tryAcquire(2,java.util.concurrent.TimeUnit.SECONDS);
                    if (!single) await(()->manager.shots==1);

                }
                if (i==5) {
                    int opens = manager.opens;
                    link.pause();
                    await(()->manager.closes==opens);
                    activity.allowed=false;
                    link.resume();
                    if (!single) { assert activity.prompts==1; link.permissionResult(false); }
                    activity.allowed=true;
                    link.resume();
                    await(()->manager.opens>opens && manager.device.session!=null);
                }
                if (i==6) {
                    CameraDevice previous = manager.device;
                    previous.disconnect();
                    await(()->manager.device!=previous && manager.device.session!=null);
                }
                frame(i==3 && !single?1:0,i==3,i,1_000_000_000L+i*33_333_333L);
            }
            System.out.println(CameraLink.report());
            activity.allowed=false;
            link.permissionResult(false);
            long deadline = System.nanoTime()+1_000_000_000L;
            while(manager.closes!=manager.opens && System.nanoTime()<deadline) Thread.sleep(5);
            assert manager.closes==manager.opens : "denied access left the camera running";
            activity.allowed=true;
            link.permissionResult(true);
            await(()->manager.device.session!=null);
            frame(0,false,8,10L);
        }
    }

    public static void main(String[] args) throws Exception {
        android.os.HandlerThread thread = new android.os.HandlerThread("jpeg-test");
        thread.start();
        android.os.Handler handler = new android.os.Handler(thread.getLooper());
        handler.getLooper().quitSafely();
        assert !handler.post(() -> { throw new AssertionError("post after decoder shutdown"); });
        Kernel.dir = Files.createTempDirectory(Path.of("."),"sock");
        try {
            new BridgeTest().session(true,Path.of(args[0],"single.bin"));
            new BridgeTest().session(false,Path.of(args[0],"dual.bin"));
        } finally { Files.deleteIfExists(Kernel.dir); }
        System.out.println("Camera2 socket contract OK");
    }
}

class Kernel {
    static Path dir;
    static File home(Activity a){return dir.toFile();}
}
class Device {
    static final int PHONE=1;
    static int current(Object c){return PHONE;}
}
class CameraJpeg {
    static byte[] decodeToNv12Frame(byte[] data,int w,int h,int rotation,long timestamp){throw new AssertionError();}
}
class TorchLink {
    interface CameraTorch {void set(boolean on);}
    static void cameraOpening(String id,boolean flash,CameraTorch t){}
    static boolean cameraConfigured(String id,boolean flash,CameraTorch t){return false;}
    static boolean isCurrentCameraRequest(CameraTorch t,boolean on){return true;}
    static void cameraClosed(CameraTorch t){}
    static void cameraTorchSet(CameraTorch t,boolean on){}
}
class VideoEncoderLink {
    static final int MODE_CAMERA_AVC=8,MODE_SCREEN_HEVC=9,MODE_CARPLAY_AVC=11;
    static void serve(Object s,int mode,int rate){throw new AssertionError();}
}
class R {static class string {static int camera_permission_off,camera_black,camera_retry;}}
