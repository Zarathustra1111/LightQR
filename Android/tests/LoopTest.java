package cn.lightqr.receiver;
import java.io.*;
import java.util.*;
class LoopTest {
 public static void main(String[] args)throws Exception {
  DataInputStream in=new DataInputStream(new BufferedInputStream(System.in));
  int tests=0;
  while(true){
   int count=in.readInt();if(count==0)break;
   Receiver r=null;
   for(int i=0;i<count;i++){
    byte[] bytes=new byte[in.readInt()];in.readFully(bytes);
    Receiver.Frame f=Receiver.Frame.parse(bytes);
    if(f==null)throw new Error("Frame failed");
    if(r==null)r=new Receiver(f);
    r.add(f);
   }
   if(!r.verified())throw new Error("Failed "+r.received+"/"+r.first.count);
   tests++;
  }
  System.out.println(tests+" multi-pass tests verified");
 }
}
