package cn.lightqr.receiver;

import java.nio.ByteBuffer;

/** Separate Cb/Cr or their difference for the two color modes. Handles planar and interleaved 420. */
final class Chroma {
    private byte[] u=new byte[0], v=new byte[0], output=new byte[0];

    private final int[] histU=new int[256], histV=new int[256];
    private final byte[] tableU=new byte[256], tableV=new byte[256];
    private byte[] second=new byte[0];
    private int rowCb,pxCb,rowCr,pxCr;
    private int midpoint;

    // Four-color 5x3 mode reads chroma at the module centres, skipping the
    // full-size color conversion. Buffers remain unchanged until all tiles finish.
    int diff(int x,int y) {
        return (u[y*rowCb+x*pxCb]&255)-(v[y*rowCr+x*pxCr]&255)-midpoint;
    }


    // Use the central distribution of camera samples to recalibrate each frame.
    // Four-color Cb/Cr move in opposite directions. Eight-color Cb/Cr carry
    // independent bits, so the correlation distinguishes the two formats.
    int analyze(ByteBuffer cb,int rowU,int pxU,ByteBuffer cr,int rowV,int pxV,
                GridScanner.Board board) {
        java.util.Arrays.fill(histU,0);
        java.util.Arrays.fill(histV,0);
        int ou=cb.position(),ov=cr.position();
        long su=0,sv=0,suu=0,svv=0,suv=0;
        final int rows=47,cols=97,n=rows*cols;
        for(int j=0;j<rows;j++) {
            int y=(board.top+(2*j+1)*board.height/(2*rows))/2;
            for(int i=0;i<cols;i++) {
                int x=(board.left+(2*i+1)*board.width/(2*cols))/2;
                int a=cb.get(ou+rowU*y+pxU*x)&255;
                int b=cr.get(ov+rowV*y+pxV*x)&255;
                histU[a]++; histV[b]++;
                su+=a; sv+=b; suu+=a*a; svv+=b*b; suv+=a*b;
            }
        }
        int rangeU=calibrate(histU,tableU,n),rangeV=calibrate(histV,tableV,n);
        midpoint=(percentileCenter(histU,n)-percentileCenter(histV,n))/2;
        double varU=suu*n-su*su,varV=svv*n-sv*sv;
        if (Math.min(rangeU,rangeV)<20) return 1;
        return (suv*n-su*sv)<-.65*Math.sqrt(varU*varV)?2:3;
    }

    private static int percentileCenter(int[] hist,int n) {
        int lo=0,hi=255,rest=n/7;
        while(lo<255 && (rest-=hist[lo])>0)lo++;
        rest=n/7;
        while(hi>0 && (rest-=hist[hi])>0)hi--;
        return hi+lo;
    }

    private static int calibrate(int[] hist,byte[] table,int n) {
        int lo=0,hi=255,rest=n/7;
        while(lo<255 && (rest-=hist[lo])>0)lo++;
        rest=n/7;
        while(hi>0 && (rest-=hist[hi])>0)hi--;
        int spread=Math.max(16,hi-lo);
        for(int i=0;i<256;i++) {
            int normalized=128+(2*i-hi-lo)*64/spread;
            table[i]=(byte)Math.max(0,Math.min(255,normalized));
        }
        return hi-lo;
    }

    void load(ByteBuffer cb,int rowU,int pxU,ByteBuffer cr,int rowV,int pxV,int w,int h) {
        rowCb=rowU; pxCb=pxU; rowCr=rowV; pxCr=pxV;
        int lenU=(h-1)*rowU+(w-1)*pxU+1,lenV=(h-1)*rowV+(w-1)*pxV+1;
        if(u.length<lenU) u=new byte[lenU];
        if(v.length<lenV) v=new byte[lenV];
        cb.duplicate().get(u,0,lenU);
        cr.duplicate().get(v,0,lenV);
    }

    byte[] secondPlane() { return second; }

    byte[] extract(ByteBuffer cb,int rowU,int pxU,ByteBuffer cr,int rowV,int pxV,int w,int h,
                   int layers) {
        load(cb,rowU,pxU,cr,rowV,pxV,w,h);
        if(output.length!=w*h) output=new byte[w*h];
        if (layers==3) {
            if (second.length!=w*h) second=new byte[w*h];
            for(int j=0,k=0;j<h;j++) {
                int p=j*rowU,q=j*rowV;
                for(int i=0;i<w;i++,p+=pxU,q+=pxV) {
                    output[k]=tableU[u[p]&255];
                    second[k++]=tableV[v[q]&255];
                }
            }
            return output;
        }
        for(int j=0,k=0;j<h;j++) {
            int p=j*rowU,q=j*rowV;
            for(int i=0;i<w;i++,p+=pxU,q+=pxV) {
                int value=128+(u[p]&255)-(v[q]&255);
                output[k++]=(byte)Math.max(0,Math.min(255,value));
            }
        }
        return output;
    }
}
