package dk.svale.ime;

import android.app.Activity;
import android.content.*;
import android.net.Uri;
import android.widget.Toast;
import java.util.*;
import java.util.concurrent.*;

/** Picker grants apply only to the local documents selected by the user. */
final class LocalFiles {
    static final int PACK=418,MEDIA=419;
    static final ExecutorService worker=Executors.newSingleThreadExecutor();

    static void pick(Home home,int code,String type){
        Intent intent=new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType(type).putExtra(Intent.EXTRA_LOCAL_ONLY,true).putExtra(Intent.EXTRA_ALLOW_MULTIPLE,true);
        if(code==MEDIA)intent.putExtra(Intent.EXTRA_MIME_TYPES,Sticker.PICK_TYPES);
        try{home.startActivityForResult(intent,code);}
        catch(ActivityNotFoundException unavailable){
            Toast.makeText(home,"No document picker is available",Toast.LENGTH_SHORT).show();
        }
    }
    static void result(Home home,int code,int status,Intent data){
        if(status!=Activity.RESULT_OK||data==null||code!=PACK&&code!=MEDIA)return;
        int limit=code==PACK?2:Sticker.LIMIT;
        Set<Uri> uris=new LinkedHashSet<>();
        if(data.getData()!=null)uris.add(data.getData());
        ClipData clips=data.getClipData();
        if(clips!=null)for(int i=0;i<clips.getItemCount()&&i<limit&&uris.size()<limit;i++)uris.add(clips.getItemAt(i).getUri());
        uris.removeIf(uri->uri==null||!ContentResolver.SCHEME_CONTENT.equals(uri.getScheme()));
        if(uris.isEmpty())return;
        if(code==PACK)TranslationSettings.install(home,uris);
        else StickerSettings.install(home,uris);
    }
    static void done(Home home,String message){
        Config.ui.post(()->{
            Toast.makeText(home.getApplicationContext(),message,Toast.LENGTH_LONG).show();
            if(!home.isDestroyed()&&!home.isFinishing())home.redraw();
        });
    }
}
