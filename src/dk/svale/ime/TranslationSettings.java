package dk.svale.ime;

import android.app.AlertDialog;
import android.net.Uri;
import android.widget.*;
import java.io.*;
import java.util.Set;

final class TranslationSettings {
    static void controls(Home home,LinearLayout tools){
        home.add(tools,home.label("Offline translation",16,home.ink,true),-1,-2,4,0);
        home.add(tools,home.label("Import one or both Svale .svmt packs from this device. Each direction uses 76 MB. Open Translate from the keyboard tools to preview a translation.",13,home.muted,false),-1,-2,7,0);
        home.link(tools,"Import language packs",v->LocalFiles.pick(home,LocalFiles.PACK,"*/*"));
        File dir=home.getNoBackupFilesDir();
        for(TranslationPack pack:TranslationPack.values())if(pack.installed(dir)){
            TextView remove=home.label(pack.label+"   ·   Remove",15,home.accent,true);
            home.add(tools,remove,-1,44,0,0);
            home.click(remove,0,12,v->new AlertDialog.Builder(home).setTitle("Remove "+pack.label+"?")
                .setMessage("Remove Svale’s private copy. The original file stays on your device.")
                .setNegativeButton("Cancel",null).setPositiveButton("Remove",(d,n)->LocalFiles.worker.execute(()->{
                    boolean removed=pack.file(dir).delete();
                    LocalFiles.done(home,removed?"Language pack removed":"Could not remove language pack");
                })).show());
        }
    }

    static void install(Home home,Set<Uri> uris){
        Toast.makeText(home,"Checking language packs…",Toast.LENGTH_SHORT).show();
        LocalFiles.worker.execute(()->{
            int ok=0;
            for(Uri uri:uris){
                try(InputStream input=home.getContentResolver().openInputStream(uri)){
                    TranslationPack.install(home.getNoBackupFilesDir(),input);
                    ok++;
                }catch(IOException|RuntimeException invalid){/* A rejected file never replaces a valid pack. */}
            }
            LocalFiles.done(home,ok==uris.size()?"Language packs installed on this phone":
                ok==0?"Could not verify a pack. Choose a Svale .svmt file and check free space.":
                "One pack installed. The other file could not be verified.");
        });
    }
}
