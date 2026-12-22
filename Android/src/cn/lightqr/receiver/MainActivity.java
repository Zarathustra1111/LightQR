package cn.lightqr.receiver;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.media.Image;
import android.os.*;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.*;
import android.widget.*;
import java.util.Arrays;
import java.util.Locale;

public final class MainActivity extends Activity {
    private static final int BG=0xff0e1c20, MINT=0xff72edd0, MUTED=0xffaec2c4;
    private final HandlerThread thread=new HandlerThread("LightQR");
    private Handler worker;
    private final GridScanner scanner=new GridScanner();
    private final Chroma colors=new Chroma();
    private static final int FOUR=16,EIGHT=24,FOUR15=30;
    private volatile int mode;
    private long statsSince,lastProgress,transferStart;
    private int scans,bytes;
    private TextView metrics,gridLabel;
    private CameraFeed feed;
    private Preview preview;
    private TextView status, detail, counter;
    private ProgressBar bar;
    private Button action;
    private boolean active, requested;
    private volatile boolean finished, saveFailed, processing;
    private Receiver rx;  // Only accessed on the worker.
    private byte[] previous;
    private long lastRead, lastWarn, lastPreview;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        thread.start();
        worker=new Handler(thread.getLooper());
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);
        LinearLayout root=new LinearLayout(this);
        root.setOrientation(LinearLayout.HORIZONTAL);
        root.setGravity(Gravity.CENTER_VERTICAL);
        root.setBackgroundColor(BG);
        root.setOnApplyWindowInsetsListener((v,in)->{
            v.setPadding(dp(10)+in.getSystemWindowInsetLeft(),dp(5)+in.getSystemWindowInsetTop(),
                    dp(10)+in.getSystemWindowInsetRight(),dp(5)+in.getSystemWindowInsetBottom());
            return in;
        });
        preview=new Preview();
        root.addView(preview,new LinearLayout.LayoutParams(0,-1,1));
        ScrollView scroll=new ScrollView(this);
        int sw=getResources().getDisplayMetrics().widthPixels;
        root.addView(scroll,lp(Math.min(dp(285),Math.max(dp(215),sw/3)),-1));
        scroll.setFillViewport(true);
        LinearLayout panel=new LinearLayout(this);
        scroll.addView(panel);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setGravity(Gravity.CENTER);
        panel.setPadding(dp(9),0,dp(5),0);
        gridLabel=label("光传   /   自动识别  ▾",15,MINT,true);
        gridLabel.setOnClickListener(v->chooseGrid());
        panel.addView(gridLabel,lp(-1,dp(38)));
        status=label("准备扫描",18,Color.WHITE,true);
        detail=label("完整拍入码区",13,MUTED,false);
        counter=label("",13,MINT,true);
        metrics=label("相机启动中",12,MUTED,false);
        panel.addView(status,lp(-1,dp(34)));
        panel.addView(counter,lp(-1,dp(24)));
        bar=new ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal);
        bar.setProgressTintList(android.content.res.ColorStateList.valueOf(MINT));
        bar.setMax(10000);
        panel.addView(bar,lp(-1,dp(14)));
        panel.addView(metrics,lp(-1,dp(44)));
        panel.addView(detail,lp(-1,dp(66)));
        action=new Button(this);
        action.setTextColor(BG);
        action.setTextSize(16);
        GradientDrawable bg=new GradientDrawable();
        bg.setColor(MINT);
        bg.setCornerRadius(dp(15));
        action.setBackground(bg);
        panel.addView(action,lp(-1,dp(44)));
        setContentView(root);
        ready();
    }

    private int dp(int n) { return Math.round(getResources().getDisplayMetrics().density*n); }
    private LinearLayout.LayoutParams lp(int w,int h) { return new LinearLayout.LayoutParams(w,h); }
    private TextView label(String text,int size,int color,boolean bold) {
        TextView t=new TextView(this);
        t.setText(text);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP,size);
        t.setTextColor(color);
        t.setGravity(Gravity.CENTER);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private void button(String text,Runnable fn) {
        action.setText(text);
        action.setEnabled(true);
        action.setOnClickListener(v->fn.run());
    }

    private void chooseGrid() {
        int[] choices={0,FOUR15,15,EIGHT,FOUR,8,12,1};
        String[] names={"自动识别","四色 15 码","黑白 15 码","八色 8 码","四色 8 码","黑白 8 码","黑白 12 码","单码"};
        new AlertDialog.Builder(this).setTitle("与 Mac 的同屏数量一致")
            .setItems(names,(d,i)->{
                mode=choices[i];
                gridLabel.setText("光传   /   "+names[i]+"  ▾");
            }).show();
    }

    private void ready() {
        preview.clear();
        status.setText("对准整片码区");
        detail.setText("码区居中，四周留出深色边缘\n点上方「光传」可指定码数");
        counter.setText("等待画面");
        bar.setProgress(0);
        button("重新扫描",this::reset);
    }

    @Override public void onResume() {
        super.onResume();
        active=true;
        start();
    }
    @Override public void onPause() {
        active=false;
        stop();
        super.onPause();
    }
    @Override public void onDestroy() {
        stop();
        worker.post(scanner::close);
        thread.quitSafely();
        super.onDestroy();
    }

    private void stop() {
        if (feed!=null) feed.stop();
        feed=null;
    }

    private void start() {
        if (!active || feed!=null || finished || processing || saveFailed) return;
        if (checkSelfPermission(Manifest.permission.CAMERA)!=PackageManager.PERMISSION_GRANTED) {
            if (!requested) {
                requested=true;
                requestPermissions(new String[]{Manifest.permission.CAMERA},1);
            } else {
                status.setText("需要相机权限");
                detail.setText("请在系统设置中允许光传使用相机");
                button("打开设置",()->startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:"+getPackageName()))));
            }
            return;
        }
        button("重新扫描",this::reset);
        int degrees=getWindowManager().getDefaultDisplay().getRotation()*90;
        CameraFeed next=new CameraFeed(worker,new CameraFeed.Listener(){
            @Override public void frame(byte[] data,int stride,int width,int height,int rotation,int targetFps,Image.Plane[] planes) {
                process(data,stride,width,height,rotation,targetFps,planes);
            }
            @Override public void error(String text) {
                runOnUiThread(()->{
                    if (finished || processing || saveFailed) return;
                    stop();
                    status.setText("未能启动相机");
                    detail.setText(text);
                    button("重试",MainActivity.this::start);
                });
            }
        });
        feed=next;
        worker.post(()->{
            if (rx==null) runOnUiThread(this::ready);
            statsSince=SystemClock.elapsedRealtime(); scans=bytes=0;
            next.start(getApplicationContext(),degrees);
        });
    }

    @Override public void onRequestPermissionsResult(int code,String[] permissions,int[] results) {
        super.onRequestPermissionsResult(code,permissions,results);
        start();
    }

    private void reset() {
        if (processing) return;
        if (!finished && bar.getProgress()>0) {
            new AlertDialog.Builder(this).setTitle("放弃当前进度？")
                .setMessage("重新扫描将清除已接收的数据。")
                .setNegativeButton("继续接收",null)
                .setPositiveButton("重新扫描",(d,w)->clearTransfer()).show();
        } else clearTransfer();
    }

    private void clearTransfer() {
        stop();
        action.setEnabled(false);
        worker.post(()->{
            if (processing) return;
            rx=null;
            finished=saveFailed=false;
            lastRead=lastWarn=0;
            runOnUiThread(()->{ready(); start();});
        });
    }

    private void process(byte[] data,int stride,int w,int h,int rotation,int targetFps,Image.Plane[] planes) {
        if (processing || finished || saveFailed) return;
        long now=SystemClock.elapsedRealtime();
        int selected=mode;
        GridScanner.Board grid=GridScanner.locate(data,stride,w,h,selected==FOUR15?15:selected>=FOUR?8:selected);
        byte[] chroma=null,second=null;
        int layers=1;
        if ((grid.count()==8 || grid.count()==15) && (selected==0 || selected>=FOUR) && planes.length==3) {
            Image.Plane u=planes[1],v=planes[2];
            int detected=colors.analyze(u.getBuffer(),u.getRowStride(),u.getPixelStride(),
                v.getBuffer(),v.getRowStride(),v.getPixelStride(),grid);
            layers=selected==EIGHT?3:selected==FOUR || selected==FOUR15?2:detected;
            if (grid.count()==15 && layers==3) layers=1;
            if (grid.count()==15 && layers==2) {
                colors.load(u.getBuffer(),u.getRowStride(),u.getPixelStride(),
                    v.getBuffer(),v.getRowStride(),v.getPixelStride(),w/2,h/2);
            } else if (layers>1) {
                chroma=colors.extract(u.getBuffer(),u.getRowStride(),u.getPixelStride(),
                    v.getBuffer(),v.getRowStride(),v.getPixelStride(),w/2,h/2,layers);
                if (layers==3) second=colors.secondPlane();
            }
        }
        Receiver.Frame[] frames=grid.count()==15 && layers==2
            ? scanner.scanFour15(data,stride,w,h,grid,colors)
            : scanner.scan(data,stride,w,h,grid,chroma,second);
        scans++;
        int mask=0;
        for (int i=0;i<frames.length;i++) if (frames[i]!=null) mask|=1<<i;
        if (now-lastPreview>=65) {
            lastPreview=now;
            preview.update(data,stride,w,h,rotation,grid,mask,layers);
        }
        if (now-statsSince>=900) {
            double seconds=(now-statsSince)*.001;
            String kind=layers==3?"八色 8":layers==2?"四色 "+grid.count():"黑白 "+grid.count();
            String meta=String.format(Locale.ROOT,"%d×%d · %s · %s\n处理 %.1f 帧/秒   ·   %.1f KiB/s",
                w,h,targetFps>0?"目标 "+targetFps:"自动",kind,scans/seconds,bytes/1024./seconds);
            runOnUiThread(()->metrics.setText(meta));
            statsSince=now; scans=bytes=0;
        }
        if (mask==0) accept(null,now);
        else for(Receiver.Frame frame:frames) {
            if (frame==null) continue;
            accept(frame,now);
            if (finished || processing || saveFailed || rx==null) break;
        }
    }

    private void accept(Receiver.Frame f,long now) {
        if (f==null) {
            if (now-lastRead>3500 && now-lastWarn>3500) {
                lastWarn=now;
                runOnUiThread(()->detail.setText("请让网格对齐，避开反光\n可降低播放速度或手动指定模式"));
            }
            return;
        }
        lastRead=now;
        if (rx==null) {
            if (Arrays.equals(previous,f.digest)) {
                if (now-lastWarn>1000) {
                    lastWarn=now;
                    runOnUiThread(()->detail.setText("这张照片已保存，请在 Mac 上切换下一张"));
                }
                return;
            }
            transferStart=now;
            rx=new Receiver(f);
        }
        if (!rx.matches(f)) {
            if (now-lastWarn>900) {
                lastWarn=now;
                runOnUiThread(()->detail.setText("图片或传输模式已变化\n切回原图和原模式，或点「重新扫描」"));
            }
            return;
        }
        boolean changed=rx.add(f);
        if (changed) bytes+=f.block;
        if (rx.complete() || (changed && now-lastProgress>=145) || now-lastWarn>850) {
            lastProgress=now;
            lastWarn=now;
            int progress=(int)(10000L*rx.received/f.count);
            String title=String.format(Locale.ROOT,"正在接收   %.1f%%",Math.floor(progress/10.0)/10.0);
            String count=f.tag()+"   ·   "+rx.received+" / "+f.count+" 块";
            String help="正在扫描第 "+(f.group+1)+" / "+rx.groups.length+" 组";
            if (rx.missing+30<=f.group || (!changed && rx.missing<rx.groups.length))
                help+="\n最早缺第 "+(rx.missing+1)+" 组，可等循环补扫";
            else help+="\n最早未完成第 "+(rx.missing+1)+" 组";
            String msg=rx.complete()?"正在合并照片":help;
            runOnUiThread(()->{
                status.setText(title); counter.setText(count); bar.setProgress(progress); detail.setText(msg);
            });
        }
        if (rx.complete()) save();
    }

    private void save() {
        processing=true;
        runOnUiThread(()->{stop(); action.setEnabled(false); status.setText("正在校验并保存");});
        if (!rx.verified()) {
            rx=null;
            processing=false;
            runOnUiThread(()->{
                status.setText("校验失败");
                detail.setText("未写入照片，请重新扫描");
                button("重新扫描",this::clearTransfer);
            });
            return;
        }
        try {
            double sec=Math.max(.001,(SystemClock.elapsedRealtime()-transferStart)/1000.);
            String summary=sec<.10?"单屏接收完成":String.format(Locale.ROOT,
                "用时 %.1f 秒 · 平均 %.1f KiB/s",sec,rx.image.length/1024./sec);
            String name=PhotoStore.save(getContentResolver(),rx);
            previous=rx.first.digest;
            rx=null;
            finished=true;
            saveFailed=false;
            processing=false;
            runOnUiThread(()->{
                preview.success();
                status.setText("照片已保存");
                metrics.setText(summary);
                counter.setText("100%   ·   SHA-256 校验通过");
                bar.setProgress(10000);
                detail.setText("DCIM/Camera\n"+name);
                button("接收下一张",this::clearTransfer);
            });
        } catch (Exception e) {
            saveFailed=true;
            processing=false;
            runOnUiThread(()->{
                status.setText("保存失败");
                detail.setText("请检查可用空间和照片格式\n已保留接收数据，点此可放弃并重扫");
                detail.setOnClickListener(v->{if (saveFailed) reset();});
                button("重试保存",()->{action.setEnabled(false); worker.post(this::save);});
            });
        }
    }

    private final class Preview extends View {
        private static final int W=600,H=338;
        private final int[] pixels=new int[W*H];
        private final Bitmap bitmap=Bitmap.createBitmap(W,H,Bitmap.Config.ARGB_8888);
        private final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG|Paint.FILTER_BITMAP_FLAG);
        private int angle,mask,iw,ih;
        private GridScanner.Board board;
        private boolean ok;
        private int layers;
        Preview() { super(MainActivity.this); }

        synchronized void update(byte[] y,int stride,int w,int h,int rotation,GridScanner.Board b,int valid,int layers) {
            for (int j=0,k=0; j<H; j++) {
                int start=(j*h/H)*stride;
                for (int i=0; i<W; i++) pixels[k++]=0xff000000|((y[start+i*w/W]&255)*0x010101);
            }
            angle=rotation; iw=w; ih=h; board=b; mask=valid; this.layers=layers;
            postInvalidate();
        }
        synchronized void clear() { ok=false; board=null; invalidate(); }
        synchronized void success() { ok=true; invalidate(); }
        @Override protected synchronized void onDraw(Canvas c) {
            float r=Math.min(getWidth(),getHeight())/2f-dp(4);
            if (r<1) return;
            c.translate(getWidth()/2f,getHeight()/2f);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setColor(MINT);
            paint.setStrokeWidth(dp(4));
            if (ok) {
                c.drawCircle(0,0,r*.44f,paint);
                c.drawLine(-r*.2f,0,-r*.055f,r*.14f,paint);
                c.drawLine(-r*.055f,r*.14f,r*.22f,-r*.15f,paint);
            } else if(board!=null) {
                bitmap.setPixels(pixels,0,W,0,0,W,H);
                c.rotate(angle);
                float scale=angle%180==0?Math.min(getWidth()/(float)iw,getHeight()/(float)ih)
                                         :Math.min(getWidth()/(float)ih,getHeight()/(float)iw);
                c.translate(-iw*scale/2,-ih*scale/2);
                paint.setColor(Color.WHITE);
                c.drawBitmap(bitmap,null,new RectF(0,0,iw*scale,ih*scale),paint);
                GridScanner.Board b=board;
                float cw=b.width*scale/b.cols,ch=b.height*scale/b.rows;
                paint.setStrokeWidth(dp(1));
                for (int i=0;i<b.count();i++) {
                    float x=b.left*scale+i%b.cols*cw,y=b.top*scale+i/b.cols*ch;
                    int good=0;
                    for(int layer=0;layer<layers;layer++)
                        if((mask&(1<<(layer*b.count()+i)))!=0) good++;
                    paint.setColor(good==layers?0xff00c89b:
                            good==0?0xffffad42:good==2?0xff28d7ff:0xff587fff);
                    paint.setStrokeWidth(dp(2));
                    c.drawRect(x,y,x+cw,y+ch,paint);
                }
            }
        }
    }
}
