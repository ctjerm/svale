package dk.svale.media;

import android.content.*;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.*;
import java.io.*;
import java.util.List;

/** Signature-verified IPC bridge. Only accepts calls from the matching Svale signing key. */
public final class MediaProvider extends ContentProvider {
    @Override public boolean onCreate(){return true;}

    private void enforceCaller(){
        int calling=Binder.getCallingUid();
        int mine=android.os.Process.myUid();
        if(calling==mine)return;
        Context c=getContext();
        if(c==null)throw new SecurityException("No context");
        if(c.getPackageManager().checkSignatures(mine,calling)!=PackageManager.SIGNATURE_MATCH){
            throw new SecurityException("Unauthorized caller");
        }
    }

    @Override public Cursor query(Uri uri,String[] proj,String sel,String[] args,String sort){
        enforceCaller();
        Context c=getContext();
        if(c==null)return null;
        List<String> segs=uri.getPathSegments();
        if(segs==null||segs.isEmpty())return null;
        String action=segs.get(0);
        if("status".equals(action)){
            String prov=MediaConfig.provider(c);
            boolean ready=MediaConfig.ready(c);
            MatrixCursor cur=new MatrixCursor(new String[]{"ready","provider","provider_label","message"});
            cur.addRow(new Object[]{
                ready?1:0,
                prov,
                MediaConfig.providerLabel(prov),
                ready?"Connected via "+MediaConfig.providerLabel(prov):"Add a free API key in Svale Media"
            });
            return cur;
        }
        if("search".equals(action)){
            String kind=uri.getQueryParameter("kind");
            String q=uri.getQueryParameter("q");
            String pos=uri.getQueryParameter("pos");
            String lang=uri.getQueryParameter("lang");
            MediaApi.Page page=MediaApi.fetch(c,kind,q,pos,lang);
            MatrixCursor cur=new MatrixCursor(new String[]{"id","title","mime","width","height","next_pos","error"});
            if(!page.error.isEmpty()){
                cur.addRow(new Object[]{"","","",0,0,"",page.error});
                return cur;
            }
            for(MediaCache.Entry e:page.items){
                cur.addRow(new Object[]{e.id,e.title,e.mime,e.width,e.height,page.nextPos,""});
            }
            return cur;
        }
        return null;
    }

    @Override public String getType(Uri uri){
        enforceCaller();
        List<String> segs=uri.getPathSegments();
        if(segs==null||segs.size()<2)return null;
        MediaCache.Entry e=MediaCache.lookup(segs.get(1));
        return e==null?"image/gif":e.mime;
    }

    @Override public ParcelFileDescriptor openFile(Uri uri,String mode)throws FileNotFoundException{
        enforceCaller();
        if(!"r".equals(mode))throw new FileNotFoundException("Read-only provider");
        Context c=getContext();
        List<String> segs=uri.getPathSegments();
        if(c==null||segs==null||segs.size()<2)throw new FileNotFoundException("Invalid URI");
        boolean full="media".equals(segs.get(0));
        if(!full&&!"thumb".equals(segs.get(0)))throw new FileNotFoundException("Unknown path");
        try{
            File file=MediaCache.fetch(c,segs.get(1),full);
            return ParcelFileDescriptor.open(file,ParcelFileDescriptor.MODE_READ_ONLY);
        }catch(IOException ex){
            throw new FileNotFoundException(ex.getMessage());
        }
    }

    @Override public Uri insert(Uri uri,ContentValues v){throw new UnsupportedOperationException();}
    @Override public int update(Uri uri,ContentValues v,String s,String[] a){throw new UnsupportedOperationException();}
    @Override public int delete(Uri uri,String s,String[] a){throw new UnsupportedOperationException();}
}
