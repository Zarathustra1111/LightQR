package cn.lightqr.receiver;

import com.google.zxing.ReaderException;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.common.DetectorResult;
import com.google.zxing.common.PerspectiveTransform;

/** One tile in the 5x3 color mode. A single scan owns this entry until the latch completes. */
final class FixedTile {
    private int w,h,stride,dim;
    private int[] light=new int[0],xy=new int[0];
    private final Layer luma=new Layer(),color=new Layer();
    private int age;

    private static final class Layer {
        BitMatrix sampled,last;
        Receiver.Frame packet;
        BitMatrix clear(int size) {
            if (sampled==null || sampled.getWidth()!=size) sampled=new BitMatrix(size);
            else sampled.clear();
            return sampled;
        }
        Receiver.Frame decode(Scanner scanner) {
            // Only reuse a CRC-validated packet when all sampled modules match.
            if (packet!=null && sampled.equals(last)) return packet;
            // ZXing unmasks its argument in place.
            Receiver.Frame f=scanner.decodeMatrix(sampled.clone());
            if (f!=null) {
                BitMatrix swap=last; last=sampled; sampled=swap; packet=f;
            }
            return f;
        }
    }

    private boolean map(DetectorResult grid,GridScanner.Tile tile,int stride,int w,int h) {
        this.stride=stride; this.w=w; this.h=h;
        dim=0;
        int n=grid.getBits().getWidth();
        if (light.length<n*n) { light=new int[n*n]; xy=new int[n*n]; }
        PerspectiveTransform transform=Scanner.transform(grid);
        float scale=tile.step/65536f;
        float[] row=new float[n*2];
        for(int j=0,k=0;j<n;j++) {
            for(int i=0;i<n;i++) { row[2*i]=i+.5f; row[2*i+1]=j+.5f; }
            transform.transformPoints(row);
            for(int i=0;i<n;i++,k++) {
                int x=(int)(tile.x+row[2*i]*scale),y=(int)(tile.top+row[2*i+1]*scale);
                if(x<0 || y<0 || x>=w || y>=h)return false;
                light[k]=y*stride+x;
                xy[k]=((y/2)<<16)|(x/2);
            }
        }
        dim=n;
        return true;
    }

    private void sample(Scanner scanner,byte[] y,Chroma uv,Receiver.Frame[] out,int id) {
        // Estimate brightness locally. QR payload masking balances light and dark.
        int sum=0,total=0;
        for(int i=0;i<dim*dim;i+=17) { sum+=y[light[i]]&255; total++; }
        int threshold=sum/total;
        BitMatrix lum=luma.clear(dim),tint=color.clear(dim);
        for(int j=0,k=0;j<dim;j++)for(int i=0;i<dim;i++,k++) {
            if((y[light[k]]&255)<threshold) lum.set(i,j);
            int a=xy[k];
            if(uv.diff(a&65535,a>>>16)<0)tint.set(i,j);
        }
        if(out[id]==null)out[id]=luma.decode(scanner);
        if(out[id+15]==null)out[id+15]=color.decode(scanner);
    }

    void read(GridScanner.Tile tile,byte[] y,int stride,int w,int h,GridScanner.Board b,
              int id,Chroma uv,Receiver.Frame[] out) {
        if(dim!=0 && stride==this.stride && w==this.w && h==this.h) {
            sample(tile.scanner,y,uv,out,id);
            if(out[id]!=null && out[id+15]!=null)return;
        }
        // Reacquire after motion, damage, a different QR version, or a mode change.
        ++age;
        tile.prepare(y,stride,w,h,b,id);
        try {
            DetectorResult grid=tile.scanner.locate(tile.pixels,tile.n);
            if(map(grid,tile,stride,w,h)) {
                sample(tile.scanner,y,uv,out,id);
                if(out[id]==null)out[id]=tile.scanner.decodeMatrix(grid.getBits());
            }
        } catch (ReaderException | RuntimeException ignored) {
            // Independent retries below also work when only one layer is readable.
        }
        if(out[id]==null)out[id]=tile.scanner.scan(tile.pixels,tile.n,tile.n,0,tile.n);
        if(out[id+15]==null && (out[id]!=null || age%3==1)) {
            int side=Math.min(Math.min(720,Math.min(w/2,h/2)),Math.max(1,(tile.n*tile.step>>16)/2));
            int left=Math.min(w/2-side,tile.x/2),top=Math.min(h/2-side,tile.top/2);
            for(int j=0,k=0;j<side;j++)for(int i=0;i<side;i++)
                tile.pixels[k++]=(byte)Math.min(255,Math.max(0,128+uv.diff(left+i,top+j)));
            out[id+15]=tile.scanner.scan(tile.pixels,side,side,0,side);
        }
    }
}
