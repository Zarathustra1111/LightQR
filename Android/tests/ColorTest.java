package cn.lightqr.receiver;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.*;

/** Exercises the production four- and eight-color paths on synthetic 4K camera data. */
class ColorTest {
    static final int W=3840,H=2160,STRIDE=W+48;
    static final byte[] y=new byte[STRIDE*H];
    static final Chroma chroma=new Chroma();
    static final GridScanner scanner=new GridScanner();

    public static void main(String[] args) throws Exception {
        try {
            int fail=0;
            if (args.length>0) {
                if(!run(600,2,15)) fail++;
            } else for(int size:new int[]{600,960,320}) {
                if(!run(size,2,15)) fail++;
                for(int layers:new int[]{3,2}) if(!run(size,layers,8)) fail++;
            }
            if(fail>0) throw new AssertionError(fail+" incomplete");
        } finally {scanner.close();}
    }

    static boolean run(int size,int layers,int lanes) throws Exception {
        byte[] expected=Files.readAllBytes(Paths.get("work/photo.jpg"));
        Receiver rx=null;
        int frames=0,complete=0;
        int[] good=new int[layers];
        int[] hits=new int[lanes*layers];
        long elapsed=0;
        try(DataInputStream in=new DataInputStream(new BufferedInputStream(
                 new FileInputStream("work/g"+(lanes*layers)+"_"+size+".bin")))) {
            while(in.available()>0) {
                int w=in.readInt(),h=in.readInt();
                byte[] rgb=new byte[w*h*3];
                in.readFully(rgb);
                int px=1+(frames&1),row=px*W/2+32;
                byte[] cb=new byte[row*H/2+2],cr=(px==2?cb:new byte[row*H/2+2]);
                // Fixed camera, 0.6 degree roll, slight perspective, exposure and WB bias.
                double scale=W*.84/w;
                for(int j=0;j<H;j+=2) for(int i=0;i<W;i+=2) {
                    int su=0,sv=0;
                    for(int sy=0;sy<2;sy++) for(int sx=0;sx<2;sx++) {
                        double xx=i+sx-W*.508,yy=j+sy-H*.488;
                        double den=scale*(1+.023*xx/W-.013*yy/H);
                        int x=(int)((xx+.011*yy)/den+1.5*w)-w;
                        int z=(int)((yy-.011*xx)/den+1.5*h)-h;
                        int r=19,g=34,b=36;
                        if(x>=0 && x<w && z>=0 && z<h) {
                            int idx=(z*w+x)*3;
                            r=rgb[idx]&255; g=rgb[idx+1]&255; b=rgb[idx+2]&255;
                        }
                        y[(j+sy)*STRIDE+i+sx]=(byte)(21+((62*r+125*g+23*b)>>8));
                        su+=-43*r-85*g+128*b;
                        sv+=128*r-107*g-21*b;
                    }
                    int k=(j/2)*row+i/2*px;
                    cb[k+1]=(byte)(121+su/1360);
                    cr[k]=(byte)(132+sv/1360);
                }
                blur(y,W,H,STRIDE,1,0);
                blur(cb,W/2,H/2,row,px,1);
                blur(cr,W/2,H/2,row,px,0);
                ByteBuffer u=ByteBuffer.wrap(cb),v=ByteBuffer.wrap(cr);
                u.position(1);
                long start=System.nanoTime();
                GridScanner.Board grid=GridScanner.locate(y,STRIDE,W,H,0);
                if(grid.count()!=lanes || chroma.analyze(u,row,px,v,row,px,grid)!=layers)
                    throw new AssertionError("auto-detection");
                Receiver.Frame[] packets;
                if (lanes==15) {
                    chroma.load(u,row,px,v,row,px,W/2,H/2);
                    packets=scanner.scanFour15(y,STRIDE,W,H,grid,chroma);
                } else {
                    byte[] uv=chroma.extract(u,row,px,v,row,px,W/2,H/2,layers);
                    packets=scanner.scan(y,STRIDE,W,H,grid,uv,layers==3?chroma.secondPlane():null);
                }
                elapsed+=System.nanoTime()-start;
                frames++;
                for(int k=0;k<packets.length;k++) {
                    Receiver.Frame packet=packets[k];
                    if(packet==null)continue;
                    hits[k]++;
                    good[k/lanes]++;
                    if(rx==null)rx=new Receiver(packet);
                    rx.add(packet);
                    if(rx.complete() && complete==0)complete=frames;
                }
            }
        }
        boolean ok=rx!=null && rx.verified() && Arrays.equals(expected,rx.image);
        for(int n:hits) if(n==0)ok=false;
        System.out.printf("%d tiles, %d colors, %d B: layers %s out of %d each, completed screen %d/%d, %.1f ms scan, exact=%b%n",
            lanes,1<<layers,size,Arrays.toString(good),lanes*frames,complete,frames,elapsed/(frames*1e6),ok);
        return ok;
    }
    static void blur(byte[] p,int w,int h,int stride,int px,int start) {
        for(int j=1;j<h-1;j++) for(int x=1,k=j*stride+start+px;x<w-1;x++,k+=px)
            p[k]=(byte)(((p[k]&255)*4+(p[k-px]&255)+(p[k+px]&255)+(p[k-stride]&255)+(p[k+stride]&255))/8);
    }
}
