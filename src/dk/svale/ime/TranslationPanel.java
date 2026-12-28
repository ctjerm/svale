package dk.svale.ime;

import android.widget.*;
import java.io.*;
import java.util.concurrent.*;

/** On-demand, local translation with a cancellable preview and one explicit editor transaction. */
final class TranslationPanel extends KeyPanel {
    private final Passage passage;
    private final TextView direction,apply,preview;
    private TranslationPack pack;
    private Future<?> job;
    private int revision;
    private String result;

    TranslationPanel(Board b){
        super(b);
        LinearLayout header=header();
        direction=button(header,"",0,()->{pack=pack.other();start();});fit(direction,15);
        background(direction,b.panel,20);direction.setTextColor(b.accent);
        apply=button(header,"Apply",dp(64),this::apply);
        ScrollView scroll=new ScrollView(ime);addView(scroll,new LayoutParams(-1,0,1));
        scroll.setPadding(dp(4),dp(4),dp(4),dp(4));scroll.setFillViewport(true);
        preview=label("",17,b.ink);previewText(preview);scroll.addView(preview);
        LinearLayout bottom=row(b.header);
        tools(bottom);
        TextView hint=label("Check names and numbers",13,b.muted);fit(hint,13);
        bottom.addView(hint,new LayoutParams(0,-1,1));
        icon(bottom,"prefs","Settings",()->Home.openTools(ime));
        passage=Passage.read(ime);
        boolean danish=ime.mode==2||ime.mode==0&&ime.ready()&&passage!=null&&
            Config.data.new Context(passage.text).language<0;
        pack=danish?TranslationPack.DA_EN:TranslationPack.EN_DA;
        start();
    }
    private void cancel(){
        revision++;
        if(job!=null){job.cancel(true);job=null;}
    }
    @Override protected void onDetachedFromWindow(){cancel();super.onDetachedFromWindow();}
    private void show(String status,String value){
        result=value;apply.setEnabled(value!=null);apply.setAlpha(value==null?.5f:1f);
        style(apply,value!=null);preview.setText(status);
    }
    private void start(){
        cancel();
        direction.setText(pack.label+"  ⇄");
        direction.setContentDescription(pack.label+". Switch translation direction");
        if(passage==null){
            show("Select a short phrase or place the cursor after a sentence.",null);return;
        }
        if(!passage.matches(ime)){stale();return;}
        File dir=ime.getNoBackupFilesDir();
        if(!pack.installed(dir)){
            show("Import "+pack.file(dir).getName()+" in Svale settings to translate offline.",null);return;
        }
        show("Translating on this phone…",null);
        int ticket=revision;
        TranslationPack selected=pack;
        job=LocalFiles.worker.submit(()->{
            String text=null,error="Could not read the language pack. Import it again in settings.";
            try{
                Marian model=new Marian(selected.file(dir),selected.pair);
                text=model.translate(passage.text);
            }catch(CancellationException stop){return;}
            catch(IllegalArgumentException invalid){error="Select a shorter phrase without special symbols.";}
            catch(IOException|RuntimeException invalid){/* Never report source text to diagnostics. */}
            String translation=text,message=error;
            Config.ui.post(()->{
                if(!active()||ticket!=revision)return;
                if(!passage.matches(ime)){stale();return;}
                if(translation==null){show(message,null);return;}
                int first=0,last=passage.text.length();
                while(first<last&&Character.isWhitespace(passage.text.charAt(first)))first++;
                while(last>first&&Character.isWhitespace(passage.text.charAt(last-1)))last--;
                String value=passage.text.substring(0,first)+translation+passage.text.substring(last);
                show(translation,value.equals(passage.text)?null:value);
            });
        });
    }
    private void apply(){
        if(result!=null&&!passage.apply(ime,result))stale();
    }
    private void stale(){show("The editor changed. Open Translate again.",null);}
}
