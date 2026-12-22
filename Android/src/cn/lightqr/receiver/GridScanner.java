package cn.lightqr.receiver;

import java.util.*;
import java.util.concurrent.*;

/** Locate a white board against a dark surround and decode its cells independently. */
final class GridScanner {
    static final class Board {
        final int left,top,width,height,cols,rows;
        Board(int x,int y,int w,int h,int count) {
            left=x; top=y; width=w; height=h;
            cols=count==1?1:(count==15?5:4);
            rows=count==1?1:(count==8?2:3);
        }
        int count() { return cols*rows; }
    }

    static final class Tile {
        final Scanner scanner=new Scanner();
        byte[] pixels=new byte[0];
        int x,top,n,step;
        void prepare(byte[] y,int stride,int w,int h,Board b,int i) {
            int cx=b.left+(2*(i%b.cols)+1)*b.width/(2*b.cols);
            int cy=b.top+(2*(i/b.cols)+1)*b.height/(2*b.rows);
            int side=Math.min(Math.min(w,h),Math.max(b.width/b.cols,b.height/b.rows)*109/100);
            x=Math.max(0,Math.min(w-side,cx-side/2)); top=Math.max(0,Math.min(h-side,cy-side/2));
            // Bound CPU and allocation cost even for a 4K source, keep small cells at native resolution.
            n=Math.min(720,side);
            if (pixels.length<n*n) pixels=new byte[720*720];
            step=(side<<16)/n;
            for (int j=0,pos=0; j<n; j++) {
                int src=(top+((j*step)>>16))*stride+x;
                if (side==n) {
                    System.arraycopy(y,src,pixels,pos,n);
                    pos+=n;
                } else {
                    for (int u=0,k=0; k<n; k++,u+=step) pixels[pos++]=y[src+(u>>16)];
                }
            }
        }
        Receiver.Frame read(byte[] y,int stride,int w,int h,Board b,int i) {
            prepare(y,stride,w,h,b,i);
            return scanner.scan(pixels,n,n,0,n);
        }
    }

    private final FixedTile[] fixed=new FixedTile[15];
    GridScanner() {
        for (int i=0;i<fixed.length;i++) fixed[i]=new FixedTile();
    }

    private final ExecutorService pool=Executors.newFixedThreadPool(
        Math.min(6,Math.max(2,Runtime.getRuntime().availableProcessors()-1)));
    private final ThreadLocal<Tile> tiles=ThreadLocal.withInitial(Tile::new);

    private static int edge(byte[] y,int stride,int w,int h,boolean horizontal,int direction,int level) {
        int length=horizontal?w:h;
        int cross=horizontal?h:w;
        int step=Math.max(1,length/720), gap=0;
        // Start near the middle, so objects outside the Mac display are ignored.
        for (int d=length/6;d<length/2;d+=step) {
            int coord=length/2+direction*d;
            int bright=0;
            for (int i=0;i<84;i++) {
                int a=cross/4+(2*i+1)*cross/336;
                int p=horizontal?a*stride+coord:coord*stride+a;
                if ((y[p]&255)>level) bright++;
            }
            if (bright<12) gap+=step;
            else gap=0;
            if (gap>=length/90) return coord-direction*(gap-step);
        }
        return direction>0?length:0;
    }

    static Board locate(byte[] y,int stride,int w,int h,int mode) {
        int lo=255,hi=0;
        for (int j=h/4;j<3*h/4;j+=17) for (int i=w/4;i<3*w/4;i+=19) {
            int v=y[j*stride+i]&255;
            lo=Math.min(v,lo); hi=Math.max(v,hi);
        }
        int level=(lo+hi)/2;
        int x=edge(y,stride,w,h,true,-1,level),r=edge(y,stride,w,h,true,1,level);
        int t=edge(y,stride,w,h,false,-1,level),b=edge(y,stride,w,h,false,1,level);
        float ratio=(float)(r-x)/(b-t);
        int count=mode!=0?mode:(ratio>1.82f?8:ratio>1.5f?15:ratio>1.16f?12:1);
        Board board=new Board(x,t,r-x,b-t,count);
        if (hi-lo<45 || Math.abs(ratio*board.rows/board.cols-1)>.13f ||
            board.width<w*.37 || board.height<h*.37 || x==0 || t==0 || r==w || b==h) {
            count=mode==0?8:mode;
            Board guide=new Board(0,0,w,h,count);
            int pitch=(int)(.84*Math.min(w/guide.cols,h/guide.rows));
            int bw=pitch*guide.cols,bh=pitch*guide.rows;
            return new Board((w-bw)/2,(h-bh)/2,bw,bh,count);
        }
        return board;
    }

    Receiver.Frame[] scan(byte[] y,int stride,int w,int h,Board b) {
        return scan(y,stride,w,h,b,null,null);
    }

    Receiver.Frame[] scan(byte[] y,int stride,int w,int h,Board b,byte[] chroma,byte[] second) {
        return run(y,stride,w,h,b,chroma,second,null);
    }

    Receiver.Frame[] scanFour15(byte[] y,int stride,int w,int h,Board b,Chroma colors) {
        if(b.count()!=15) throw new IllegalArgumentException("Expected a 5x3 grid");
        return run(y,stride,w,h,b,null,null,colors);
    }

    private Receiver.Frame[] run(byte[] y,int stride,int w,int h,Board b,
                                 byte[] chroma,byte[] second,Chroma colors) {
        int count=b.count();
        Board half=chroma==null?null:new Board(b.left/2,b.top/2,b.width/2,b.height/2,count);
        Receiver.Frame[] result=new Receiver.Frame[count*(colors!=null?2:half==null?1:second==null?2:3)];
        CountDownLatch latch=new CountDownLatch(count);
        for(int i=0;i<count;i++) {
            final int lane=i;
            pool.execute(()->{
                try {
                    Tile tile=tiles.get();
                    if (colors!=null) {
                        fixed[lane].read(tile,y,stride,w,h,b,lane,colors,result);
                        return;
                    }
                    tile.prepare(y,stride,w,h,b,lane);
                    if (second!=null && count==8)
                        tile.scanner.registered(tile.pixels,tile.n,tile.x,tile.top,tile.step/65536f,
                                chroma,second,w/2,h/2,result,lane);
                    if(result[lane]==null)
                        result[lane]=tile.scanner.scan(tile.pixels,tile.n,tile.n,0,tile.n);
                    if(chroma!=null && result[count+lane]==null)
                        result[count+lane]=tile.read(chroma,w/2,w/2,h/2,half,lane);
                    if(second!=null && result[2*count+lane]==null)
                        result[2*count+lane]=tile.read(second,w/2,w/2,h/2,half,lane);
                }
                finally { latch.countDown(); }
            });
        }
        // The camera buffer can only be reused once all readers are finished.
        boolean interrupted=false;
        for (;;) {
            try { latch.await(); break; }
            catch (InterruptedException e) { interrupted=true; }
        }
        if (interrupted) Thread.currentThread().interrupt();
        return result;
    }
    void close() { pool.shutdown(); }
}
