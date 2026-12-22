package cn.lightqr.receiver;

import com.google.zxing.*;
import com.google.zxing.common.*;
import com.google.zxing.qrcode.decoder.Decoder;
import com.google.zxing.qrcode.detector.Detector;
import com.google.zxing.qrcode.QRCodeReader;
import java.util.EnumMap;
import java.util.List;

final class Scanner {
    private final QRCodeReader reader = new QRCodeReader();
    private final EnumMap<DecodeHintType,Object> hints=new EnumMap<>(DecodeHintType.class);
    Scanner() {
        hints.put(DecodeHintType.CHARACTER_SET,"ISO-8859-1");
        hints.put(DecodeHintType.TRY_HARDER,Boolean.TRUE);
    }

    Receiver.Frame scan(byte[] y,int stride,int height,int x,int size) {
        LuminanceSource src=new PlanarYUVLuminanceSource(y,stride,height,x,0,size,size,false);
        Receiver.Frame f=decode(src);
        if (f!=null) return f;
        // Retry at half resolution, rotated 180 degrees, to avoid false finder patterns.
        int n=size/2;
        if (rotated.length!=n*n) rotated=new byte[n*n];
        for (int j=0,k=n*n-1; j<n; j++)
            for (int i=0,p=2*j*stride+x; i<n; i++,p+=2) rotated[k--]=y[p];
        f=decode(new PlanarYUVLuminanceSource(rotated,n,n,0,0,n,n,false));
        if (f!=null) return f;
        hints.put(DecodeHintType.PURE_BARCODE,Boolean.TRUE);
        try { return decode(src); }
        finally { hints.remove(DecodeHintType.PURE_BARCODE); }
    }
    private byte[] rotated=new byte[0];

    private final Decoder decoder=new Decoder();

    Receiver.Frame decodeMatrix(BitMatrix matrix) {
        try {
            DecoderResult r=decoder.decode(matrix,hints);
            List<byte[]> segments=r.getByteSegments();
            if (segments!=null && segments.size()==1) {
                Receiver.Frame f=Receiver.Frame.parse(segments.get(0));
                if(f!=null)return f;
            }
            return Receiver.Frame.parse(r.getText().getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
        } catch (ReaderException | RuntimeException ignored) { return null; }
    }

    DetectorResult locate(byte[] pixels,int n) throws ReaderException {
        LuminanceSource src=new PlanarYUVLuminanceSource(pixels,n,n,0,0,n,n,false);
        return new Detector(new HybridBinarizer(src).getBlackMatrix()).detect(hints);
    }

    static PerspectiveTransform transform(DetectorResult grid) {
        int dim=grid.getBits().getWidth();
        ResultPoint[] pts=grid.getPoints();
        ResultPoint bl=pts[0],tl=pts[1],tr=pts[2];
        float near=3.5f,far=dim-near,corner=far;
        float right=tr.getX()+bl.getX()-tl.getX(), bottom=tr.getY()+bl.getY()-tl.getY();
        if (pts.length>3) {
            corner-=3;
            right=pts[3].getX();
            bottom=pts[3].getY();
        }
        return PerspectiveTransform.quadrilateralToQuadrilateral(
            near,near, far,near, corner,corner, near,far,
            tl.getX(),tl.getY(), tr.getX(),tr.getY(), right,bottom, bl.getX(),bl.getY());
    }

    // Use the higher-resolution luma finders to register the two 4:2:0 planes.
    // Each layer still has its own correction, framing and CRC.
    void registered(byte[] pixels,int n,int left,int top,float scale,
                    byte[] cb,byte[] cr,int w,int h,Receiver.Frame[] out,int slot) {
        try {
            DetectorResult grid=locate(pixels,n);
            int dim=grid.getBits().getWidth();
            out[slot]=decodeMatrix(grid.getBits());
            PerspectiveTransform transform=transform(grid);
            BitMatrix u=new BitMatrix(dim),v=new BitMatrix(dim);
            float[] row=new float[2*dim];
            for (int j=0;j<dim;j++) {
                for(int i=0;i<dim;i++) {
                    row[i*2]=i+.5f;
                    row[i*2+1]=j+.5f;
                }
                transform.transformPoints(row);
                for(int i=0;i<dim;i++) {
                    int x=(int)((left+row[2*i]*scale)*.5f);
                    int y=(int)((top+row[2*i+1]*scale)*.5f);
                    if (x<0 || x>=w || y<0 || y>=h) return;
                    int pos=y*w+x;
                    if ((cb[pos]&255)<128) u.set(i,j);
                    if ((cr[pos]&255)<128) v.set(i,j);
                }
            }
            out[slot+8]=decodeMatrix(u);
            out[slot+16]=decodeMatrix(v);
        } catch (ReaderException | RuntimeException ignored) {
            // Unreadable or differently sized layers are retried independently.
        }
    }

    private Receiver.Frame decode(LuminanceSource src) {
        try {
            Result result=reader.decode(new BinaryBitmap(new HybridBinarizer(src)),hints);
            if (result.getResultMetadata()==null) return null;
            Object segments=result.getResultMetadata().get(ResultMetadataType.BYTE_SEGMENTS);
            if (segments instanceof List && ((List<?>)segments).size()==1) {
                Receiver.Frame f=Receiver.Frame.parse((byte[])((List<?>)segments).get(0));
                if (f!=null) return f;
            }
            return Receiver.Frame.parse(result.getText().getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
        } catch (ReaderException | RuntimeException ignored) { return null; }
        finally { reader.reset(); }
    }
}
