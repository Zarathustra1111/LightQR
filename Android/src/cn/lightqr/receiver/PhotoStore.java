package cn.lightqr.receiver;

import android.content.*;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;
import java.io.*;
import java.text.SimpleDateFormat;
import java.util.*;

final class PhotoStore {
    static String save(ContentResolver resolver, Receiver rx) throws IOException {
        BitmapFactory.Options opts=new BitmapFactory.Options();
        opts.inJustDecodeBounds=true;
        BitmapFactory.decodeByteArray(rx.image,0,rx.image.length,opts);
        if (opts.outWidth<=0 || opts.outHeight<=0 || !"image/jpeg".equals(opts.outMimeType))
            throw new IOException("图片格式无效");
        String time=new SimpleDateFormat("yyyyMMdd_HHmmss",Locale.ROOT).format(new Date());
        String name="IMG_"+time+"_"+rx.first.tag()+".jpg";
        ContentValues v=new ContentValues();
        v.put(MediaStore.Images.Media.DISPLAY_NAME,name);
        v.put(MediaStore.Images.Media.MIME_TYPE,"image/jpeg");
        v.put(MediaStore.Images.Media.RELATIVE_PATH,Environment.DIRECTORY_DCIM+"/Camera");
        v.put(MediaStore.Images.Media.IS_PENDING,1);
        Uri uri=resolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),v);
        if (uri==null) throw new IOException("无法创建照片");
        try {
            try (OutputStream out=resolver.openOutputStream(uri,"w")) {
                if (out==null) throw new IOException("无法打开文件");
                out.write(rx.image);
            }
            v.clear();
            v.put(MediaStore.Images.Media.IS_PENDING,0);
            if (resolver.update(uri,v,null,null)<1) throw new IOException("无法发布照片");
            return name;
        } catch (IOException | RuntimeException e) {
            resolver.delete(uri,null,null);
            throw e;
        }
    }
}
