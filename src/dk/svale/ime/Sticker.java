package dk.svale.ime;

import android.content.*;
import android.graphics.*;
import android.graphics.drawable.*;
import android.net.Uri;
import android.os.Build;
import android.text.TextUtils;
import android.view.inputmethod.*;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.*;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** Only explicitly imported, created, or cached media can be inserted or granted to an editor. */
final class Sticker {
    static final int LIMIT=256,RECENT_LIMIT=24;
    static final String[] TYPES={"image/png","image/webp","image/gif"};
    static final String[] PICK_TYPES={"image/png","image/webp","image/gif","application/zip"};
    private static final Pattern ID=Pattern.compile("(?:r_)?[a-f0-9]{32}\\.(?:gif|webp|png)");
    final String id,label,mime;
    final boolean favorite,recent;

    private Sticker(String id,String label,boolean favorite,boolean recent){
        this.id=id;this.label=label;this.favorite=favorite;this.recent=recent;
        mime="image/"+id.substring(id.lastIndexOf('.')+1);
    }
    private static SharedPreferences library(Context c){return c.getSharedPreferences("stickers",Context.MODE_PRIVATE);}
    private static SharedPreferences recentStore(Context c){return c.getSharedPreferences("stickers_recent",Context.MODE_PRIVATE);}
    private static File dir(Context c){return new File(c.getNoBackupFilesDir(),"stickers");}
    private static File recentDir(Context c){return new File(dir(c),"recent");}
    File file(Context c){return recent?new File(recentDir(c),id):new File(dir(c),id);}
    Uri uri(Context c){return new Uri.Builder().scheme("content").authority(c.getPackageName()+".stickers").appendPath(id).build();}

    static Sticker lookup(Context c,Uri uri){
        String id=uri.getLastPathSegment();
        if(id==null||!ID.matcher(id).matches())return null;
        boolean isRecent=id.startsWith("r_");
        if(isRecent){
            String label=recentStore(c).getString("t_"+id,null);
            if(label==null)return null;
            Sticker s=new Sticker(id,label,false,true);
            return s.uri(c).equals(uri)&&s.file(c).isFile()?s:null;
        }
        String value=library(c).getString(id,"");
        if(value.length()<2)return null;
        Sticker sticker=new Sticker(id,value.substring(1),value.charAt(0)=='1',false);
        return sticker.uri(c).equals(uri)&&sticker.file(c).isFile()?sticker:null;
    }

    static List<Sticker> all(Context c){
        List<Sticker> result=new ArrayList<>();
        for(Map.Entry<String,?> entry:library(c).getAll().entrySet()){
            String id=entry.getKey(),value=entry.getValue().toString();
            if(!id.startsWith("r_")&&ID.matcher(id).matches()&&value.length()>1)
                result.add(new Sticker(id,value.substring(1),value.charAt(0)=='1',false));
        }
        result.sort((a,b)->a.favorite!=b.favorite?(a.favorite?-1:1):a.label.compareToIgnoreCase(b.label));
        return result;
    }

    static List<Sticker> recents(Context c){
        List<Sticker> out=new ArrayList<>();
        SharedPreferences p=recentStore(c);
        String order=p.getString("order","");
        if(order.isEmpty())return out;
        for(String id:order.split(",")){
            if(id.isEmpty()||!id.startsWith("r_")||!ID.matcher(id).matches())continue;
            String label=p.getString("t_"+id,"GIF");
            Sticker s=new Sticker(id,label,false,true);
            if(s.file(c).isFile())out.add(s);
        }
        return out;
    }

    static String title(String name){
        if(name==null)return "Sticker";
        String value=name.replaceFirst("(?i)\\.(gif|png|webp)$","")
            .replaceAll("[^\\p{L}\\p{N}]+"," ").trim();
        if(value.isEmpty())return "Sticker";
        return value.substring(0,Math.min(value.length(),40));
    }
    void save(Context c,String name,boolean starred){
        if(recent)return;
        library(c).edit().putString(id,(starred?"1":"0")+title(name)).apply();
    }
    boolean remove(Context c){
        if(!file(c).delete()&&file(c).exists())return false;
        if(recent){
            SharedPreferences p=recentStore(c);
            ArrayList<String> list=new ArrayList<>(Arrays.asList(p.getString("order","").split(",")));
            list.remove(id);list.removeIf(String::isEmpty);
            p.edit().remove("t_"+id).putString("order",TextUtils.join(",",list)).apply();
        }else library(c).edit().remove(id).apply();
        c.revokeUriPermission(uri(c),Intent.FLAG_GRANT_READ_URI_PERMISSION);
        return true;
    }

    /** Promote a recent cached item into the permanent offline library. */
    Sticker saveToLibrary(Context c)throws IOException{
        if(!recent)return this;
        try(InputStream in=new BufferedInputStream(new FileInputStream(file(c)))){
            Sticker saved=add(c,label,in);
            saved.save(c,saved.label,true);
            return saved;
        }
    }

    private static Bitmap decode(File file,BitmapFactory.Options opts)throws IOException{
        try(InputStream input=new BufferedInputStream(new FileInputStream(file))){
            return BitmapFactory.decodeStream(input,null,opts);
        }
    }
    private static BitmapFactory.Options bounds(File file)throws IOException{
        BitmapFactory.Options opts=new BitmapFactory.Options();
        opts.inJustDecodeBounds=true;decode(file,opts);
        if(!Arrays.asList(TYPES).contains(opts.outMimeType)||opts.outWidth<=0||opts.outHeight<=0||
            opts.outWidth>2048||opts.outHeight>2048)throw new IOException("Unsupported image format or dimensions");
        return opts;
    }
    static Bitmap thumbnail(File file)throws IOException{return thumbnail(file,bounds(file));}
    private static Bitmap thumbnail(File file,BitmapFactory.Options opts)throws IOException{
        opts.inJustDecodeBounds=false;opts.inSampleSize=1;
        while(Math.max(opts.outWidth,opts.outHeight)/opts.inSampleSize>192)opts.inSampleSize*=2;
        Bitmap image=decode(file,opts);
        if(image==null)throw new IOException("Unreadable image");
        return image;
    }

    /** Native Android ImageDecoder animated GIF/WebP loader (API 28+, zero external libraries). */
    static Drawable loadAnimated(File file,int maxPx){
        if(file==null||!file.isFile())return null;
        if(Build.VERSION.SDK_INT>=28){
            try{
                ImageDecoder.Source src=ImageDecoder.createSource(file);
                return decodeSource(src,maxPx);
            }catch(Throwable ignored){}
        }
        try{return new BitmapDrawable(null,thumbnail(file));}
        catch(Throwable ignored){return null;}
    }

    static Drawable decodeAnimated(byte[] bytes,int maxPx){
        if(bytes==null||bytes.length<32)return null;
        if(Build.VERSION.SDK_INT>=28){
            try{
                ImageDecoder.Source src=ImageDecoder.createSource(ByteBuffer.wrap(bytes));
                return decodeSource(src,maxPx);
            }catch(Throwable ignored){}
        }
        Bitmap bm=BitmapFactory.decodeByteArray(bytes,0,bytes.length);
        return bm==null?null:new BitmapDrawable(null,bm);
    }

    private static Drawable decodeSource(ImageDecoder.Source src,int maxPx)throws IOException{
        Drawable d=ImageDecoder.decodeDrawable(src,(decoder,info,s)->{
            int maxDim=Math.max(info.getSize().getWidth(),info.getSize().getHeight());
            int sample=1;
            while(maxPx>0&&maxDim/sample>maxPx*2)sample*=2;
            if(sample>1)decoder.setTargetSampleSize(sample);
            decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
        });
        if(d instanceof AnimatedImageDrawable)((AnimatedImageDrawable)d).start();
        return d;
    }

    static Sticker add(Context c,String name,InputStream input)throws IOException{
        if(input==null||library(c).getAll().size()>=LIMIT)throw new IOException("Missing image or library full");
        File folder=dir(c);
        if(!folder.isDirectory()&&!folder.mkdirs())throw new IOException("Missing private storage");
        File partial=File.createTempFile("import-",".part",folder);
        try{
            copyBounded(input,partial);
            BitmapFactory.Options opts=bounds(partial);
            String type=opts.outMimeType;
            thumbnail(partial,opts).recycle();
            String id=UUID.randomUUID().toString().replace("-","")+"."+type.substring(6);
            Sticker sticker=new Sticker(id,title(name),false,false);
            Files.move(partial.toPath(),sticker.file(c).toPath());
            sticker.save(c,sticker.label,false);
            return sticker;
        }finally{Files.deleteIfExists(partial.toPath());}
    }

    static Sticker cacheRecent(Context c,String name,InputStream input)throws IOException{
        if(input==null)throw new IOException("Missing media");
        File folder=recentDir(c);
        if(!folder.isDirectory()&&!folder.mkdirs())throw new IOException("Missing cache dir");
        File partial=File.createTempFile("rec-",".part",folder);
        try{
            byte[] sha=copyBoundedHash(input,partial);
            BitmapFactory.Options opts=bounds(partial);
            String type=opts.outMimeType;
            StringBuilder hex=new StringBuilder("r_");
            for(int i=0;i<16;i++)hex.append(String.format(Locale.ROOT,"%02x",sha[i]&255));
            String id=hex.toString()+"."+type.substring(6);
            Sticker sticker=new Sticker(id,title(name),false,true);
            File dest=sticker.file(c);
            if(dest.exists())dest.delete();
            Files.move(partial.toPath(),dest.toPath());
            recordRecent(c,sticker);
            return sticker;
        }finally{Files.deleteIfExists(partial.toPath());}
    }

    private static synchronized void recordRecent(Context c,Sticker s){
        SharedPreferences p=recentStore(c);
        ArrayList<String> order=new ArrayList<>();
        String saved=p.getString("order","");
        if(!saved.isEmpty())for(String item:saved.split(","))if(!item.isEmpty()&&!item.equals(s.id))order.add(item);
        order.add(0,s.id);
        SharedPreferences.Editor ed=p.edit().putString("t_"+s.id,s.label);
        while(order.size()>RECENT_LIMIT){
            String evicted=order.remove(order.size()-1);
            ed.remove("t_"+evicted);
            new File(recentDir(c),evicted).delete();
        }
        ed.putString("order",TextUtils.join(",",order)).apply();
    }

    /** Import multiple PNG/WebP/GIF stickers from a local ZIP pack. */
    static int addZip(Context c,InputStream input)throws IOException{
        int added=0;
        try(ZipInputStream zin=new ZipInputStream(new BufferedInputStream(input))){
            ZipEntry entry;
            while((entry=zin.getNextEntry())!=null){
                if(entry.isDirectory())continue;
                String name=entry.getName();
                int slash=Math.max(name.lastIndexOf('/'),name.lastIndexOf('\\'));
                if(slash>=0)name=name.substring(slash+1);
                String low=name.toLowerCase(Locale.ROOT);
                if(!low.endsWith(".png")&&!low.endsWith(".webp")&&!low.endsWith(".gif"))continue;
                if(library(c).getAll().size()>=LIMIT)break;
                try{
                    ByteArrayOutputStream buf=new ByteArrayOutputStream();
                    byte[] tmp=new byte[16384];int n,total=0;
                    boolean tooBig=false;
                    while((n=zin.read(tmp))!=-1){
                        total+=n;
                        if(total>4*1024*1024){tooBig=true;break;}
                        buf.write(tmp,0,n);
                    }
                    if(!tooBig&&total>32){
                        add(c,name,new ByteArrayInputStream(buf.toByteArray()));
                        added++;
                    }
                }catch(IOException ignored){}
            }
        }
        return added;
    }

    /** Render a crisp 512x512 transparent PNG reaction sticker on-device (100% offline). */
    static Sticker createTextSticker(Context c,String rawText,int bgColor,int fgColor)throws IOException{
        String text=rawText==null?"":rawText.trim();
        if(text.isEmpty())throw new IOException("Empty sticker text");
        if(text.length()>48)text=text.substring(0,48);
        int size=512;
        Bitmap bm=Bitmap.createBitmap(size,size,Bitmap.Config.ARGB_8888);
        Canvas canvas=new Canvas(bm);
        Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG|Paint.SUBPIXEL_TEXT_FLAG);
        // Rounded badge card with subtle shadow.
        RectF card=new RectF(28,88,size-28,size-88);
        paint.setColor(0x3a000000);
        canvas.drawRoundRect(new RectF(card.left,card.top+12,card.right,card.bottom+12),72,72,paint);
        paint.setColor(bgColor);
        canvas.drawRoundRect(card,72,72,paint);
        paint.setStyle(Paint.Style.STROKE);paint.setStrokeWidth(8);paint.setColor(0x38ffffff);
        canvas.drawRoundRect(card,72,72,paint);
        // Auto-fit multi-line centered text.
        paint.setStyle(Paint.Style.FILL);paint.setColor(fgColor);
        paint.setTypeface(Typeface.create("sans-serif-medium",Typeface.BOLD));
        paint.setTextAlign(Paint.Align.CENTER);
        String[] lines=wrapLines(text,14);
        float maxW=card.width()-72f,maxH=card.height()-72f;
        float sp=lines.length==1&&text.length()<=4?156f:lines.length==1?92f:68f;
        while(sp>28f){
            paint.setTextSize(sp);
            float widest=0;
            for(String l:lines)widest=Math.max(widest,paint.measureText(l));
            float totalH=lines.length*(paint.descent()-paint.ascent())*1.15f;
            if(widest<=maxW&&totalH<=maxH)break;
            sp-=4f;
        }
        float lineH=(paint.descent()-paint.ascent())*1.12f;
        float startY=card.centerY()-(lines.length-1)*lineH*.5f-(paint.ascent()+paint.descent())*.5f;
        for(int i=0;i<lines.length;i++){
            canvas.drawText(lines[i],card.centerX(),startY+i*lineH,paint);
        }
        ByteArrayOutputStream png=new ByteArrayOutputStream();
        bm.compress(Bitmap.CompressFormat.PNG,100,png);
        bm.recycle();
        return add(c,text+".png",new ByteArrayInputStream(png.toByteArray()));
    }

    private static String[] wrapLines(String s,int maxChars){
        if(s.length()<=maxChars||!s.contains(" "))return new String[]{s};
        ArrayList<String> lines=new ArrayList<>();
        StringBuilder cur=new StringBuilder();
        for(String w:s.split("\\s+")){
            if(cur.length()>0&&cur.length()+1+w.length()>maxChars&&lines.size()<2){
                lines.add(cur.toString());cur.setLength(0);
            }
            if(cur.length()>0)cur.append(' ');
            cur.append(w);
        }
        if(cur.length()>0)lines.add(cur.toString());
        return lines.toArray(new String[0]);
    }

    private static void copyBounded(InputStream input,File dest)throws IOException{
        try(FileOutputStream file=new FileOutputStream(dest)){
            byte[] buffer=new byte[32768];int total=0,n;
            while((n=input.read(buffer))!=-1){
                total+=n;
                if(n==0||total>4*1024*1024)throw new IOException("Image exceeds 4 MiB");
                file.write(buffer,0,n);
            }
        }
    }

    private static byte[] copyBoundedHash(InputStream input,File dest)throws IOException{
        MessageDigest md;
        try{md=MessageDigest.getInstance("SHA-256");}
        catch(Exception e){throw new IOException(e);}
        try(FileOutputStream file=new FileOutputStream(dest)){
            byte[] buffer=new byte[32768];int total=0,n;
            while((n=input.read(buffer))!=-1){
                total+=n;
                if(n==0||total>4*1024*1024)throw new IOException("Image exceeds 4 MiB");
                md.update(buffer,0,n);
                file.write(buffer,0,n);
            }
        }
        return md.digest();
    }

    boolean supported(EditorInfo editor){
        if(editor==null||editor.contentMimeTypes==null)return false;
        for(String type:editor.contentMimeTypes)
            if(type!=null&&ClipDescription.compareMimeTypes(mime,type))return true;
        return false;
    }

    boolean insert(Keyboard ime){
        if(!ime.personalField()||!supported(ime.getCurrentInputEditorInfo())||lookup(ime,uri(ime))==null)return false;
        InputConnection ic=ime.getCurrentInputConnection();
        if(ic==null)return false;
        InputContentInfo content=new InputContentInfo(uri(ime),new ClipDescription("Svale",new String[]{mime}),null);
        try{
            if(!ic.commitContent(content,InputConnection.INPUT_CONTENT_GRANT_READ_URI_PERMISSION,null))return false;
        }catch(SecurityException|IllegalArgumentException|IllegalStateException unavailable){return false;}
        ime.events.expire();
        ime.clear();ime.resetSpan();ime.bar.history.forget();ime.board.switchPage(0);
        return true;
    }
}
