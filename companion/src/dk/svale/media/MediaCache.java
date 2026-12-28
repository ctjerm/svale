package dk.svale.media;

import android.content.Context;
import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.*;

/** Bounded LRU disk cache (40 MiB) + in-memory URL directory for preview/full media. */
final class MediaCache {
    static final long MAX_BYTES=40L*1024*1024;
    static final int MAX_FILE_BYTES=4*1024*1024;

    static final class Entry {
        final String id,title,mime,thumbUrl,mediaUrl;
        final int width,height;
        Entry(String id,String title,String mime,String thumbUrl,String mediaUrl,int width,int height){
            this.id=id;this.title=title;this.mime=mime;
            this.thumbUrl=thumbUrl;this.mediaUrl=mediaUrl;
            this.width=width;this.height=height;
        }
    }

    private static final Map<String,MediaCache.Entry> directory=Collections.synchronizedMap(
        new LinkedHashMap<String,MediaCache.Entry>(256,0.75f,true){
            @Override protected boolean removeEldestEntry(Map.Entry<String,MediaCache.Entry> eldest){
                return size()>400;
            }
        }
    );

    static void remember(Entry entry){
        if(entry!=null&&entry.id!=null)directory.put(entry.id,entry);
    }
    static Entry lookup(String id){
        return id==null?null:directory.get(id);
    }
    static File dir(Context c){
        File f=new File(c.getCacheDir(),"media");
        if(!f.isDirectory())f.mkdirs();
        return f;
    }
    static String safeKey(String raw){
        try{
            byte[] digest=MessageDigest.getInstance("SHA-256").digest(raw.getBytes("UTF-8"));
            StringBuilder sb=new StringBuilder(32);
            for(int i=0;i<16;i++)sb.append(String.format(Locale.ROOT,"%02x",digest[i]&255));
            return sb.toString();
        }catch(Exception e){
            return raw.replaceAll("[^a-zA-Z0-9]","_");
        }
    }

    static File fetch(Context c,String id,boolean full)throws IOException{
        Entry e=lookup(id);
        if(e==null)throw new FileNotFoundException("Unknown media id");
        String url=full?e.mediaUrl:e.thumbUrl;
        if(url==null||url.isEmpty())url=full?e.thumbUrl:e.mediaUrl;
        if(url==null||!url.startsWith("https://"))throw new IOException("Unsafe or missing URL");
        String ext=extFrom(url,e.mime);
        File target=new File(dir(c),(full?"m_":"t_")+safeKey(id)+"."+ext);
        if(target.isFile()&&target.length()>64){
            target.setLastModified(System.currentTimeMillis());
            return target;
        }
        File tmp=File.createTempFile("dl-",".part",dir(c));
        try{
            download(url,tmp);
            validateMedia(tmp);
            if(!tmp.renameTo(target)){
                copy(tmp,target);
                tmp.delete();
            }
            prune(dir(c));
            return target;
        }finally{
            if(tmp.exists())tmp.delete();
        }
    }

    private static String extFrom(String url,String mime){
        String low=url.toLowerCase(Locale.ROOT);
        int q=low.indexOf('?');
        if(q>0)low=low.substring(0,q);
        if(low.endsWith(".webp")||"image/webp".equals(mime))return "webp";
        if(low.endsWith(".png")||"image/png".equals(mime))return "png";
        return "gif";
    }

    private static void download(String urlStr,File dest)throws IOException{
        HttpURLConnection conn=(HttpURLConnection)new URL(urlStr).openConnection();
        conn.setConnectTimeout(6000);
        conn.setReadTimeout(12000);
        conn.setInstanceFollowRedirects(true);
        conn.setRequestProperty("User-Agent","SvaleMedia/1.0");
        try{
            int code=conn.getResponseCode();
            if(code<200||code>=300)throw new IOException("HTTP "+code);
            try(InputStream in=new BufferedInputStream(conn.getInputStream());
                OutputStream out=new BufferedOutputStream(new FileOutputStream(dest))){
                byte[] buf=new byte[16384];
                int n,total=0;
                while((n=in.read(buf))!=-1){
                    total+=n;
                    if(total>MAX_FILE_BYTES)throw new IOException("Media exceeds 4 MiB");
                    out.write(buf,0,n);
                }
                if(total<32)throw new IOException("Empty media response");
            }
        }finally{conn.disconnect();}
    }

    private static void validateMedia(File file)throws IOException{
        byte[] h=new byte[12];
        try(InputStream in=new FileInputStream(file)){
            if(in.read(h)<12)throw new IOException("Truncated media");
        }
        boolean gif=h[0]=='G'&&h[1]=='I'&&h[2]=='F'&&h[3]=='8';
        boolean webp=h[0]=='R'&&h[1]=='I'&&h[2]=='F'&&h[3]=='F'&&h[8]=='W'&&h[9]=='E'&&h[10]=='B'&&h[11]=='P';
        boolean png=(h[0]&255)==0x89&&h[1]=='P'&&h[2]=='N'&&h[3]=='G';
        if(!gif&&!webp&&!png)throw new IOException("Unsupported media header");
    }

    private static void copy(File src,File dst)throws IOException{
        try(InputStream in=new FileInputStream(src);OutputStream out=new FileOutputStream(dst)){
            byte[] b=new byte[16384];int n;
            while((n=in.read(b))!=-1)out.write(b,0,n);
        }
    }

    static synchronized void prune(File folder){
        File[] files=folder.listFiles();
        if(files==null)return;
        long total=0;
        for(File f:files)if(f.isFile())total+=f.length();
        if(total<=MAX_BYTES)return;
        Arrays.sort(files,(a,b)->Long.compare(a.lastModified(),b.lastModified()));
        for(File f:files){
            if(total<=MAX_BYTES*3/4)break;
            if(f.isFile()){
                long len=f.length();
                if(f.delete())total-=len;
            }
        }
    }

    static long cacheSize(Context c){
        File[] files=dir(c).listFiles();
        if(files==null)return 0;
        long total=0;
        for(File f:files)if(f.isFile())total+=f.length();
        return total;
    }

    static void clear(Context c){
        directory.clear();
        File[] files=dir(c).listFiles();
        if(files!=null)for(File f:files)if(f.isFile())f.delete();
    }
}
