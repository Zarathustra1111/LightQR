package cn.lightqr.receiver;
import java.io.*;
import java.nio.file.*;
import java.util.*;

class GridTest {
    public static void main(String[] args) throws Exception {
        GridScanner s=new GridScanner();
        try {
            int bad=0;
            for (int m:new int[]{600,960,320}) for (int lanes:new int[]{8,12,15,1})
                if (!run(s,m,lanes,3840,2160)) bad++;
            if (bad>0) throw new AssertionError(bad+" failed transfers");
        } finally { s.close(); }
    }

    static boolean run(GridScanner s,int block,int lanes,int w,int h) throws Exception {
        byte[] want=Files.readAllBytes(Paths.get("work/photo.jpg"));
        byte[] y=new byte[(w+64)*h];
        int stride=w+64, good=0,total=0,miss=0,pages=0;
        Receiver rx=null;
        double millis=0;
        try (DataInputStream in=new DataInputStream(new BufferedInputStream(
            new FileInputStream("work/g"+lanes+"_"+block+".bin")))) {
            while (in.available()>0) {
                int a=in.readInt(),b=in.readInt();
                byte[] pixels=new byte[a*b];
                in.readFully(pixels);
                double scale=Math.min(w/(double)a,h/(double)b)*(.80+.025*Math.cos(pages));
                double tilt=.021*Math.cos(.7*pages);
                double dx=w*.022*Math.sin(pages*.6),dy=h*.014*Math.cos(pages*.4);
                for (int j=0;j<h;j++) {
                    double z=j-h*.5+dy;
                    for (int i=0,k=j*stride;i<w;i++,k++) {
                        double x=i-w*.5+dx;
                        double factor=scale*(1+.03*x/w-.018*z/h);
                        int u=(int)((x+tilt*z)/factor+1.5*a)-a;
                        int v=(int)((z-tilt*x)/factor+1.5*b)-b;
                        y[k]=(byte)(u<0||u>=a||v<0||v>=b?32:((pixels[u+v*a]&255)*3/4+35));
                    }
                }
                for(int j=1;j<h-1;j++)for(int i=1,k=j*stride+1;i<w-1;i++,k++)
                    y[k]=(byte)(((y[k]&255)*2+(y[k-1]&255)+(y[k+1]&255)+(y[k-stride]&255)+(y[k+stride]&255))/6);
                long t=System.nanoTime();
                GridScanner.Board grid=GridScanner.locate(y,stride,w,h,0);
                if(grid.count()!=lanes)miss++;
                Receiver.Frame[] frames=s.scan(y,stride,w,h,grid);
                millis+=(System.nanoTime()-t)/1e6;
                pages++;
                total+=lanes;
                for (Receiver.Frame f:frames) if(f!=null){
                    good++;
                    if(rx==null) rx=new Receiver(f);
                    rx.add(f);
                }
                if (rx!=null&&rx.complete()) break;
            }
        }
        boolean ok=rx!=null&&rx.verified()&&Arrays.equals(rx.image,want);
        System.out.printf("%d x %d, decoded %d/%d, mislocated %d, %.1f ms/board, verified %b%n",
            lanes,block,good,total,miss,millis/pages,ok);
        return ok;
    }
}
