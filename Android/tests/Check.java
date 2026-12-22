package cn.lightqr.receiver;
import java.nio.file.*;
import java.util.*;
import java.awt.image.BufferedImage;
import javax.imageio.ImageIO;
class Check {
 public static void main(String[] args)throws Exception {
  if(args.length==0){
   BufferedImage im=new BufferedImage(320,320,BufferedImage.TYPE_INT_RGB);
   Random r=new Random(42);
   for(int i=0;i<320;i++)for(int j=0;j<320;j++) im.setRGB(i,j,r.nextInt());
   ImageIO.write(im,"jpg",new java.io.File("work/photo.jpg"));return;
  }
  Scanner s=new Scanner();
  byte[] want=Files.readAllBytes(Path.of("work/photo.jpg"));
  for(String arg:args){
   byte[] bytes=Files.readAllBytes(Path.of("work/"+arg+".bin"));
   java.nio.ByteBuffer b=java.nio.ByteBuffer.wrap(bytes);
   Receiver rx=null;
   int good=0, cnt=0, lost=0;
   ArrayList<Receiver.Frame> frames=new ArrayList<>();
   while(b.hasRemaining()){
    int w=b.getInt(); byte[] a=new byte[w*w];b.get(a);
    byte[] raw=new byte[b.getInt()];b.get(raw);
    int n=w*7;byte[] y=new byte[n*n];
    for(int i=0;i<n;i++)for(int j=0;j<n;j++) y[j*n+i]=a[j/7*w+i/7];
    Receiver.Frame f=s.scan(y,n,n,0,n);
    cnt++;
    if(f==null){lost++;continue;}
    if(!Arrays.equals(f.payload,Receiver.Frame.parse(raw).payload))throw new Error("bytes");
    raw[51]^=1;if(Receiver.Frame.parse(raw)!=null)throw new Error("CRC");
    good++;frames.add(f);
   }
   System.out.println(arg+" QR decoded "+good+"/"+cnt);
   if(good!=cnt)throw new Error("clean QR decoding failed");
   Collections.shuffle(frames,new Random(12));
   rx=new Receiver(frames.get(0));
   for(Receiver.Frame f:frames){
    if(f.row<6)continue;
    rx.add(f);if(rx.add(f))throw new Error("duplicate");
   }
   System.out.println("6 erasures/group "+rx.received+"/"+rx.first.count);
   if(!rx.verified())throw new Error("erasure recovery");
   for(Receiver.Frame f:frames)rx.add(f);
   if(!rx.verified() || !Arrays.equals(rx.image,want))throw new Error("bad transfer");
  }
 }
}
