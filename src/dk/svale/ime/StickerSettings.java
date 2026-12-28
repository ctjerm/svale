package dk.svale.ime;

import android.app.AlertDialog;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.text.*;
import android.view.*;
import android.view.inputmethod.EditorInfo;
import android.widget.*;
import java.io.*;
import java.util.*;

final class StickerSettings {
    static void controls(Home home,LinearLayout tools){
        home.divider(tools);
        home.link(tools,"GIFs and stickers   ·   "+Sticker.all(home).size()+" / "+Sticker.LIMIT,v->manage(home));
        home.add(tools,home.label("Import local GIF, PNG, WebP files or ZIP sticker packs (up to 4 MiB per image), or create custom text stickers on this phone.",13,home.muted,false),-1,-2,0,0);
        MediaBridge.Status st=MediaBridge.status(home);
        String mediaTitle=st.ready?"Online GIF search   ·   "+st.providerLabel
            :st.installed?"Online GIF search   ·   Finish setup in Svale Media"
            :"Online GIF search   ·   Companion not installed";
        home.link(tools,mediaTitle,v->{
            if(!MediaBridge.openCompanion(home)){
                new AlertDialog.Builder(home).setTitle("Optional Svale Media companion")
                    .setMessage("To keep Svale keyboard 100% offline with zero permissions, live online GIF and sticker search (KLIPY or GIPHY) runs in the optional Svale Media companion app.\n\nInstall Svale-Media-1.0.0.apk and add a free KLIPY or GIPHY API key to unlock live search right inside Svale.")
                    .setPositiveButton("OK",null).show();
            }
        });
    }
    private static void manage(Home home){
        List<Sticker> images=Sticker.all(home);
        String[] labels=new String[images.size()+2];
        labels[0]="+ Import images or ZIP pack";
        labels[1]="+ Create text / emoji sticker";
        for(int i=0;i<images.size();i++)labels[i+2]=(images.get(i).favorite?"★ ":"")+images.get(i).label;
        new AlertDialog.Builder(home).setTitle("GIFs and stickers").setNegativeButton("Close",null)
            .setItems(labels,(d,n)->{
                if(n==0)LocalFiles.pick(home,LocalFiles.MEDIA,"*/*");
                else if(n==1)createSticker(home);
                else edit(home,images.get(n-2));
            }).show();
    }
    private static void createSticker(Home home){
        LinearLayout form=new LinearLayout(home);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(home.dp(20),home.dp(8),home.dp(20),home.dp(4));
        EditText input=new EditText(home);
        input.setHint("e.g. On my way! or 😂🔥");
        input.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        input.setImeOptions(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING|EditorInfo.IME_ACTION_DONE);
        input.setSingleLine(true);input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(48)});
        form.addView(input);

        int[] palette={0xff0a4542,0xff1e3a5f,0xff5b2149,0xff7c2d12,0xff141f24};
        String[] names={"Teal","Blue","Berry","Coral","Dark"};
        int[] chosen={0};
        LinearLayout swatches=new LinearLayout(home);
        swatches.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams slp=new LinearLayout.LayoutParams(-1,-2);slp.topMargin=home.dp(12);
        form.addView(swatches,slp);
        TextView[] btns=new TextView[palette.length];
        for(int i=0;i<palette.length;i++){
            int idx=i;
            TextView b=home.label(names[i],12,0xffffffff,true);
            b.setGravity(Gravity.CENTER);b.setMinHeight(home.dp(38));
            b.setBackground(home.panel(palette[i],12));
            b.setAlpha(i==0?1f:.55f);
            btns[i]=b;
            LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(0,-2,1);
            if(i>0)lp.setMarginStart(home.dp(5));
            swatches.addView(b,lp);
            b.setOnClickListener(v->{
                chosen[0]=idx;
                for(int j=0;j<btns.length;j++)btns[j].setAlpha(j==idx?1f:.55f);
            });
        }
        AlertDialog d=new AlertDialog.Builder(home).setTitle("Create sticker")
            .setMessage("Renders a transparent PNG sticker locally on this phone.")
            .setView(form).setNegativeButton("Cancel",null).setPositiveButton("Create",null).show();
        d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
            String txt=input.getText().toString().trim();
            if(txt.isEmpty()){input.setError("Enter text or emoji");return;}
            LocalFiles.worker.execute(()->{
                try{
                    Sticker.createTextSticker(home,txt,palette[chosen[0]],0xffffffff);
                    LocalFiles.done(home,"Sticker created");
                }catch(IOException|RuntimeException ex){
                    LocalFiles.done(home,"Could not create sticker: "+ex.getMessage());
                }
            });
            d.dismiss();
        });
    }
    private static void edit(Home home,Sticker sticker){
        EditText name=new EditText(home);
        name.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        name.setImeOptions(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING|EditorInfo.IME_ACTION_DONE);
        name.setSaveEnabled(false);name.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        name.setSingleLine();name.setFilters(new InputFilter[]{new InputFilter.LengthFilter(40)});
        name.setText(sticker.label);
        new AlertDialog.Builder(home).setTitle("Search name").setView(name).setNegativeButton("Cancel",null)
            .setPositiveButton("Save",(d,n)->sticker.save(home,name.getText().toString(),sticker.favorite))
            .setNeutralButton("Remove",(d,n)->new AlertDialog.Builder(home).setTitle("Remove this image from Svale?")
                .setMessage("The original file stays on your device.").setNegativeButton("Cancel",null)
                .setPositiveButton("Remove",(dialog,i)->{
                    if(!sticker.remove(home))Toast.makeText(home,"Could not remove image",Toast.LENGTH_SHORT).show();
                    home.redraw();
                }).show()).show();
    }
    private static String name(Home home,Uri uri){
        try(Cursor row=home.getContentResolver().query(uri,new String[]{OpenableColumns.DISPLAY_NAME},null,null,null)){
            if(row!=null&&row.moveToFirst()&&!row.isNull(0))return row.getString(0);
        }catch(RuntimeException ignored){}
        return "Sticker";
    }
    static void install(Home home,Set<Uri> uris){
        LocalFiles.worker.execute(()->{
            int ok=0;
            for(Uri uri:uris){
                String filename=name(home,uri);
                String mime=home.getContentResolver().getType(uri);
                boolean isZip="application/zip".equals(mime)||filename.toLowerCase(Locale.ROOT).endsWith(".zip");
                try(InputStream input=home.getContentResolver().openInputStream(uri)){
                    if(isZip)ok+=Sticker.addZip(home,input);
                    else{Sticker.add(home,filename,input);ok++;}
                }catch(IOException|RuntimeException invalid){/* Continue with remaining images. */}
            }
            LocalFiles.done(home,"Imported "+ok+(ok==1?" image":" images")+
                (ok==0?". Check file type, size and library space.":""));
        });
    }
}
