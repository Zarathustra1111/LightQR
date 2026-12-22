package cn.lightqr.receiver;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.*;
import android.hardware.camera2.*;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.*;
import android.os.Handler;
import android.util.Size;
import android.util.Range;
import java.nio.ByteBuffer;
import java.util.Collections;

final class CameraFeed {
    interface Listener {
        void frame(byte[] data,int stride,int width,int height,int rotation,int targetFps,Image.Plane[] planes);
        void error(String text);
    }
    private final Handler handler;
    private final Listener listener;
    private CameraDevice camera;
    private CameraCaptureSession session;
    private ImageReader reader;
    private volatile boolean stopped;
    private byte[] data=new byte[0];
    private int rotation;
    private Integer focus;
    private Range<Integer> fps;
    private Size fallback;
    private boolean retried;

    CameraFeed(Handler h, Listener l) { handler=h; listener=l; }

    @SuppressLint("MissingPermission")
    void start(Context context,int displayDegrees) {
        CameraManager manager=context.getSystemService(CameraManager.class);
        try {
            for (String id:manager.getCameraIdList()) {
                CameraCharacteristics c=manager.getCameraCharacteristics(id);
                if (!Integer.valueOf(CameraCharacteristics.LENS_FACING_BACK).equals(
                        c.get(CameraCharacteristics.LENS_FACING))) continue;
                StreamConfigurationMap map=c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                if (map==null) continue;
                Size[] sizes=map.getOutputSizes(ImageFormat.YUV_420_888);
                Size best=null;
                long score=Long.MAX_VALUE;
                if (sizes!=null) for (Size s:sizes) {
                    int w=s.getWidth(),h=s.getHeight();
                    if (w<h || w>3840 || h>2160) continue;
                    long duration=map.getOutputMinFrameDuration(ImageFormat.YUV_420_888,s);
                    long cost=(duration>33700000L?100000:0)
                            +Math.abs(3840-w)+Math.abs(2160-h)+Math.abs(9*w-16*h)/3;
                    if (cost<score) {score=cost; best=s;}
                    if (w==1920 && h==1080) fallback=s;
                }
                if (best==null) continue;
                if (best.equals(fallback) || best.getWidth()<1920) fallback=null;
                Range<Integer>[] rates=c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
                if (rates!=null) for (Range<Integer> r:rates) {
                    if (r.getUpper()>30 || (fps!=null && (fps.getUpper()>r.getUpper()
                        || (fps.getUpper().equals(r.getUpper()) && fps.getLower()>=r.getLower())))) continue;
                    fps=r;
                }
                if (fps==null && rates!=null) for(Range<Integer> r:rates)
                    if(r.contains(30)) { fps=r; break; }
                rotation=(c.get(CameraCharacteristics.SENSOR_ORIENTATION)-displayDegrees+360)%360;
                int[] af=c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
                if (af!=null) for (int mode:af) {
                    if (mode==CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE) { focus=mode; break; }
                    if (mode==CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO) focus=mode;
                }
                createReader(best);
                manager.openCamera(id,callback,handler);
                return;
            }
            fail("找不到支持的后置相机");
        } catch (Exception e) { fail("相机不可用，请检查权限或关闭其他相机应用"); }
    }

    private void createReader(Size size) {
        reader=ImageReader.newInstance(size.getWidth(),size.getHeight(),ImageFormat.YUV_420_888,3);
        reader.setOnImageAvailableListener(this::onImage,handler);
    }

    private void retry() {
        if (stopped) return;
        if (retried) { fail("相机配置失败，请重试"); return; }
        retried=true;
        fps=null;
        if (session!=null) { session.close(); session=null; }
        if (fallback!=null) {
            reader.close();
            createReader(fallback);
        }
        configure();
    }

    private void configure() {
        try {
            CaptureRequest.Builder req=camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            req.addTarget(reader.getSurface());
            if (focus!=null) req.set(CaptureRequest.CONTROL_AF_MODE,focus);
            if (fps!=null) req.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,fps);
            camera.createCaptureSession(Collections.singletonList(reader.getSurface()),
                new CameraCaptureSession.StateCallback() {
                    @Override public void onConfigured(CameraCaptureSession s) {
                        if (stopped) { s.close(); return; }
                        session=s;
                        try { s.setRepeatingRequest(req.build(),null,handler); }
                        catch (Exception e) { retry(); }
                    }
                    @Override public void onConfigureFailed(CameraCaptureSession s) {
                        s.close(); retry();
                    }
                },handler);
        } catch (Exception e) { retry(); }
    }

    private final CameraDevice.StateCallback callback=new CameraDevice.StateCallback() {
        @Override public void onOpened(CameraDevice device) {
            if (stopped) { device.close(); return; }
            camera=device;
            configure();
        }
        @Override public void onDisconnected(CameraDevice d) { d.close(); fail("相机已断开，请重试"); }
        @Override public void onError(CameraDevice d,int error) { d.close(); fail("相机被占用或不可用，请重试"); }
    };

    private void onImage(ImageReader r) {
        if (stopped || reader!=r) return;
        try (Image img=r.acquireLatestImage()) {
            if (img==null) return;
            Image.Plane[] planes=img.getPlanes();
            Image.Plane plane=planes[0];
            int stride=plane.getRowStride(), size=img.getHeight();
            ByteBuffer buf=plane.getBuffer();
            if (data.length!=stride*size) data=new byte[stride*size];
            buf.get(data,0,Math.min(buf.remaining(),data.length));
            listener.frame(data,stride,img.getWidth(),size,rotation,fps==null?0:fps.getUpper(),planes);
        }
    }

    private void fail(String msg) {
        if (!stopped) { listener.error(msg); stop(); }
    }

    void stop() {
        stopped=true;
        handler.post(()->{
            if (session!=null) session.close();
            if (camera!=null) camera.close();
            if (reader!=null) reader.close();
        });
    }
}
