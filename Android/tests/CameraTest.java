package cn.lightqr.receiver;
import java.nio.file.*;
import java.util.*;
class CameraTest {
 public static void main(String[] args)throws Exception {
  Scanner s=new Scanner();
  byte[] want=Files.readAllBytes(Path.of("work/photo.jpg"));
  for(String arg:args){
   byte[] bytes=Files.readAllBytes(Path.of("work/"+arg+".bin"));
   java.nio.ByteBuffer b=java.nio.ByteBuffer.wrap(bytes);
   Receiver rx=null;
   int good=0,cnt=0;
   while(b.hasRemaining()){
    int w=b.getInt(); byte[] a=new byte[w*w];b.get(a);
    byte[] raw=new byte[b.getInt()];b.get(raw);
    int n=800,stride=1296;byte[] y=new byte[n*stride];
    for(int i=0;i<n;i++)for(int j=0;j<n;j++){
      double x=(i-400)/645.0,z=(j-400)/645.0;
      double k=1.0+0.046*x-0.04*z;
      int v=(int)(w*((z-0.046*x)/k+.5)+w)-w,u=(int)(w*((-x-.043*z)/k+.5)+w)-w;
      int col=u<0||u>=w||v<0||v>=w?26:(a[u*w+v]&255)*3/4+33;
      y[j*stride+240+i]=(byte)col;
    }
    for(int j=1;j<n-1;j++)for(int i=241,h=j*stride+i;i<1039;i++,h++) y[h]=(byte)(((y[h]&255)*2+(y[h-1]&255)+(y[h+1]&255)+(y[h-stride]&255)+(y[h+stride]&255))/6);
    cnt++;
    Receiver.Frame f=s.scan(y,stride,n,240,n);
    if(f==null)continue;
    good++;
    if(rx==null)rx=new Receiver(f);rx.add(f);
   }
   System.out.println(arg+" perspective QR decoded "+good+"/"+cnt+" complete "+(rx!=null&&rx.verified()&&Arrays.equals(rx.image,want)));
  }
 }
}
