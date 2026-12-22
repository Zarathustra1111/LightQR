package cn.lightqr.receiver;

import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Locale;
import java.util.zip.CRC32;

/** Single-threaded, independent of the Android UI and camera. */
final class Receiver {
    static final int K = 24;
    private static final int LIMIT = 32 * 1024 * 1024;
    private static final byte[][] MUL = new byte[256][256];
    private static final int[] INV = new int[256];

    static {
        for (int a=1; a<256; a++) {
            for (int b=1; b<256; b++) {
                int x=a, v=0;
                for (int y=b; y!=0; y>>=1) {
                    if ((y & 1) != 0) v ^= x;
                    x <<= 1;
                    if (x >= 256) x ^= 0x11D;
                }
                MUL[a][b]=(byte)v;
                if (v==1) INV[a]=b;
            }
        }
    }

    static class Frame {
        byte[] digest, payload;
        int size, block, group, row, count, n;

        static Frame parse(byte[] data) {
            if (data == null || data.length < 49) return null;
            ByteBuffer buf=ByteBuffer.wrap(data);
            if (buf.getInt()!=0x4c513031) return null;
            Frame f=new Frame();
            f.digest=new byte[32];
            buf.get(f.digest);
            f.size=buf.getInt();
            f.block=buf.getShort() & 65535;
            f.group=buf.getShort() & 65535;
            f.row=buf.get() & 255;
            if (f.size<4 || f.size>LIMIT || data.length!=49+f.block ||
                (f.block!=320 && f.block!=600 && f.block!=960)) return null;
            f.count=(f.size+f.block-1)/f.block;
            f.n=Math.min(K, f.count-f.group*K);
            if (f.n<=0 || f.row>=f.n+(256-K)) return null;
            CRC32 crc=new CRC32();
            crc.update(data,0,data.length-4);
            if (buf.getInt(data.length-4)!=(int)crc.getValue()) return null;
            f.payload=new byte[f.block];
            buf.get(f.payload);
            return f;
        }

        String tag() {
            return String.format(Locale.ROOT,"%02X%02X%02X%02X",digest[0],digest[1],digest[2],digest[3]);
        }
    }

    // Each incoming row is reduced against previous pivot rows for this group.
    static class Group {
        final byte[][] rows;
        int rank;
        final java.util.BitSet seen=new java.util.BitSet(256);
        Group(int n) { rows=new byte[n][]; }

        void add(Frame f) {
            if (seen.get(f.row)) return;
            seen.set(f.row);
            int n=rows.length;
            byte[] row=new byte[n+f.block];
            if (f.row<n) row[f.row]=1;
            else for (int i=0; i<n; i++) row[i]=(byte)INV[(K+f.row-n)^i];
            System.arraycopy(f.payload,0,row,n,f.block);
            int pivot=-1;
            for (int i=0; i<n; i++) {
                if (row[i]==0) continue;
                if (rows[i]!=null) eliminate(row,rows[i],i);
                else if (pivot<0) pivot=i;
            }
            if (pivot<0) return;
            byte[] scale=MUL[INV[row[pivot]&255]];
            for (int j=pivot; j<row.length; j++) row[j]=scale[row[j]&255];
            for (byte[] r:rows) if (r!=null && r[pivot]!=0) eliminate(r,row,pivot);
            rows[pivot]=row;
            rank++;
        }
        static void eliminate(byte[] d,byte[] s,int p) {
            byte[] table=MUL[d[p]&255];
            for (int i=p; i<d.length; i++) d[i]^=table[s[i]&255];
        }
    }

    final Frame first;
    final byte[] image;
    final Group[] groups;
    final boolean[] done;
    int received, missing;

    Receiver(Frame f) {
        first=f;
        groups=new Group[(f.count+K-1)/K];
        done=new boolean[groups.length];
        image=new byte[f.size];
    }

    boolean matches(Frame f) {
        return Arrays.equals(f.digest,first.digest) && f.size==first.size && f.block==first.block;
    }

    boolean add(Frame f) {
        if (!matches(f) || done[f.group]) return false;
        Group g=groups[f.group];
        if (g==null) groups[f.group]=g=new Group(f.n);
        int prev=g.rank;
        g.add(f);
        if (g.rank==prev) return false;
        received++;
        if (g.rank==f.n) {
            for (int i=0; i<f.n; i++) {
                int offset=(f.group*K+i)*f.block;
                System.arraycopy(g.rows[i],f.n,image,offset,Math.min(f.block,image.length-offset));
            }
            groups[f.group]=null;
            done[f.group]=true;
            while (missing<done.length && done[missing]) missing++;
        }
        return true;
    }

    boolean complete() { return received==first.count; }

    boolean verified() {
        if (!complete() || image[0]!=(byte)255 || image[1]!=(byte)216 || image[2]!=(byte)255) return false;
        try {
            return MessageDigest.isEqual(first.digest,MessageDigest.getInstance("SHA-256").digest(image));
        } catch (java.security.NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }
}
