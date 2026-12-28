package dk.svale.ime;

import android.content.*;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.ImageDecoder;
import android.graphics.drawable.*;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import java.io.*;
import java.util.*;

/** Zero-permission IPC client for the optional Svale Media companion app (dk.svale.media). */
final class MediaBridge {
    static final String PKG="dk.svale.media";
    static final String AUTH="dk.svale.media.provider";
    private static final Uri BASE=Uri.parse("content://"+AUTH);

    static final class Status {
        final boolean installed,signatureOk,ready;
        final String providerLabel,message;
        Status(boolean installed,boolean signatureOk,boolean ready,String providerLabel,String message){
            this.installed=installed;this.signatureOk=signatureOk;this.ready=ready;
            this.providerLabel=providerLabel;this.message=message;
        }
    }

    static final class Item {
        final String id,title,mime;
        final int width,height;
        Item(String id,String title,String mime,int width,int height){
            this.id=id;this.title=title;this.mime=mime;this.width=width;this.height=height;
        }
    }

    static final class Page {
        final List<Item> items;
        final String nextPos,error;
        Page(List<Item> items,String nextPos,String error){
            this.items=items;this.nextPos=nextPos;this.error=error;
        }
    }

    static boolean installed(Context c){
        try{
            c.getPackageManager().getPackageInfo(PKG,0);
            return true;
        }catch(Exception missing){return false;}
    }

    static boolean signatureMatches(Context c){
        try{
            return c.getPackageManager().checkSignatures(c.getPackageName(),PKG)==PackageManager.SIGNATURE_MATCH;
        }catch(Exception ignored){return false;}
    }

    static Status status(Context c){
        if(!installed(c))return new Status(false,false,false,"","Install Svale Media for live GIF & sticker search");
        if(!signatureMatches(c))return new Status(true,false,false,"","Svale Media signature mismatch");
        Uri uri=BASE.buildUpon().appendPath("status").build();
        try(Cursor cur=c.getContentResolver().query(uri,null,null,null,null)){
            if(cur!=null&&cur.moveToFirst()){
                boolean ready=cur.getInt(0)!=0;
                String label=cur.getString(2);
                String msg=cur.getString(3);
                return new Status(true,true,ready,label==null?"":label,msg==null?"":msg);
            }
        }catch(Exception ex){
            return new Status(true,true,false,"","Open Svale Media to finish setup");
        }
        return new Status(true,true,false,"","Open Svale Media to add a free API key");
    }

    static Page search(Context c,String kind,String query,String pos,String lang){
        if(!installed(c)||!signatureMatches(c)){
            return new Page(Collections.emptyList(),"","Svale Media companion not connected");
        }
        Uri.Builder b=BASE.buildUpon().appendPath("search")
            .appendQueryParameter("kind",kind==null?"gif":kind)
            .appendQueryParameter("q",query==null?"":query)
            .appendQueryParameter("lang",lang==null?"en":lang);
        if(pos!=null&&!pos.isEmpty())b.appendQueryParameter("pos",pos);
        List<Item> out=new ArrayList<>();
        String next="",err="";
        try(Cursor cur=c.getContentResolver().query(b.build(),null,null,null,null)){
            if(cur!=null){
                while(cur.moveToNext()){
                    String id=cur.getString(0);
                    String e=cur.getString(6);
                    if(e!=null&&!e.isEmpty()){err=e;break;}
                    if(id==null||id.isEmpty())continue;
                    String title=cur.getString(1);
                    String mime=cur.getString(2);
                    int w=cur.getInt(3),h=cur.getInt(4);
                    String n=cur.getString(5);
                    if(n!=null&&!n.isEmpty())next=n;
                    out.add(new Item(id,title==null?"GIF":title,mime==null?"image/gif":mime,w,h));
                }
            }
        }catch(Exception ex){
            err=ex.getMessage()==null?"Could not reach Svale Media":ex.getMessage();
        }
        return new Page(out,next,err);
    }

    static Drawable loadThumb(Context c,String id,int maxPx){
        if(id==null||id.isEmpty())return null;
        Uri uri=BASE.buildUpon().appendPath("thumb").appendPath(id).build();
        try(ParcelFileDescriptor pfd=c.getContentResolver().openFileDescriptor(uri,"r")){
            if(pfd==null)return null;
            byte[] bytes=readPfd(pfd);
            if(bytes==null||bytes.length<32)return null;
            return Sticker.decodeAnimated(bytes,maxPx);
        }catch(Exception ignored){return null;}
    }

    /** Downloads full media from companion over IPC, caches in Svale's offline recent store, and returns a Sticker. */
    static Sticker fetchMedia(Context c,Item item,boolean savePermanent)throws IOException{
        Uri uri=BASE.buildUpon().appendPath("media").appendPath(item.id).build();
        try(InputStream in=c.getContentResolver().openInputStream(uri)){
            if(in==null)throw new IOException("Media unavailable");
            if(savePermanent)return Sticker.add(c,item.title,in);
            return Sticker.cacheRecent(c,item.title,in);
        }
    }

    private static byte[] readPfd(ParcelFileDescriptor pfd)throws IOException{
        try(InputStream in=new FileInputStream(pfd.getFileDescriptor());
            ByteArrayOutputStream out=new ByteArrayOutputStream()){
            byte[] buf=new byte[16384];int n,total=0;
            while((n=in.read(buf))!=-1){
                total+=n;
                if(total>4*1024*1024)return null;
                out.write(buf,0,n);
            }
            return out.toByteArray();
        }
    }

    static boolean openCompanion(Context c){
        Intent i=c.getPackageManager().getLaunchIntentForPackage(PKG);
        if(i==null)return false;
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try{c.startActivity(i);return true;}
        catch(Exception ignored){return false;}
    }
}
