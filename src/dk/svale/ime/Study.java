package dk.svale.ime;

import android.app.*;
import android.content.*;
import android.content.res.Configuration;
import android.net.Uri;
import android.view.*;
import android.widget.*;
import java.util.*;
import java.io.*;

/** A standalone prompted session. This activity has no editor and no IME connection. */
public final class Study extends Lab {
    static final int EXPORT=241;
    StudyData data=new StudyData();
    boolean running,scoring,scored,saved;
    TextView titleBar;
    ProgressBar meter;
    @Override void load(){active=running&&!scoring&&!scored&&!data.done();}
    @Override void render(){
        lang=1;palette();
        root=new LinearLayout(this);root.setOrientation(1);root.setBackgroundColor(bg);
        root.setOnApplyWindowInsetsListener((v,in)->{
            v.setPadding(in.getSystemWindowInsetLeft(),in.getSystemWindowInsetTop(),in.getSystemWindowInsetRight(),in.getSystemWindowInsetBottom());return in;});
        LinearLayout bar=box(root,2,true);bar.setPadding(dp(7),0,dp(7),0);
        button(bar,"Back",dp(62),48,0,0,accent,v->leave());
        titleBar=label("Swipe study",20,ink,true);titleBar.setGravity(Gravity.CENTER);add(bar,titleBar,0,48,0,1);
        button(bar,"Reset",dp(62),48,0,0,accent,v->resetStudy());
        scroll=new ScrollView(this);add(root,scroll,-1,0,0,1);
        page=body=new LinearLayout(this);page.setOrientation(1);
        int edge=Math.max(dp(16),(getResources().getDisplayMetrics().widthPixels-dp(510))/2);
        page.setPadding(edge,dp(7),edge,dp(20));scroll.addView(page);
        pad=new Pad();add(root,pad,-1,padHeight(),2,0);
        setContentView(root);display();
    }
    int padHeight(){return getResources().getConfiguration().orientation==2?112:168;}
    @Override public void onConfigurationChanged(Configuration c){
        super.onConfigurationChanged(c);
        pad.cancel();pad.getLayoutParams().height=dp(padHeight());pad.requestLayout();
        int edge=Math.max(dp(16),(getResources().getDisplayMetrics().widthPixels-dp(510))/2);
        page.setPadding(edge,dp(7),edge,dp(20));display();
    }
    void leave(){
        if(!data.attempts.isEmpty()&&!saved){
            new AlertDialog.Builder(this).setTitle("Leave the study?")
                .setMessage("This discards the session on this screen. Files you exported stay where you saved them.")
                .setNegativeButton("Stay",null).setPositiveButton("Leave",(d,i)->finish()).show();
        }else finish();
    }
    @Override public void onBackPressed(){leave();}
    void resetStudy(){
        if(scoring||data.attempts.isEmpty())return;
        new AlertDialog.Builder(this).setTitle("Start over?")
            .setMessage("Discard these attempts. Previously saved shapes and exported files stay unchanged.")
            .setNegativeButton("Keep going",null).setPositiveButton("Reset",(d,i)->{
                data=new StudyData();running=scored=saved=false;display();
            }).show();
    }
    LinearLayout hero(String tag,String heading,String desc){
        LinearLayout c=group(0);c.setBackground(panel(0xff0a4542,20));
        TextView chip=label(tag,12,0xff91e8c6,true);chip.setLetterSpacing(.08f);add(c,chip,-1,-2,0,0);
        add(c,label(heading,27,0xffffffff,true),-1,-2,4,0);
        add(c,label(desc,15,0xffd0e7e2,false),-1,-2,5,0);
        return c;
    }
    void info(LinearLayout parent,String text){add(parent,label(text,14,muted,false),-1,-2,7,0);}
    TextView action(String text,boolean primary,View.OnClickListener cmd){
        LinearLayout line=box(page,10,true);
        return button(line,text,-1,50,0,primary?accent:tint,primary?bg:accent,cmd);
    }
    void display(){
        page.removeAllViews();scroll.scrollTo(0,0);
        int n=data.attempts.size(),length=StudyData.PROMPTS.length;
        load();pad.setVisibility(active?View.VISIBLE:View.GONE);
        if(!running){
            hero("ENGLISH    /    32 TOUCHES","How do you swipe?","Compare deliberate taps and short swipes on the same keys.");
            LinearLayout q=group(12);
            add(q,label("Two rounds of 16",18,ink,true),-1,-2,0,0);
            info(q,"Use one finger at your normal speed. The first round teaches a temporary model. The second tests it on fresh attempts.");
            info(q,"Keep natural misses. Use Undo only if you followed the wrong prompt.");
            divider(q);info(q,"This screen uses only the touches you make here. Paths stay in memory until you leave. You can choose to save word shapes or export a file at the end.");
            action("Start study",true,v->{running=true;display();});
        }else if(!data.done()){
            boolean round=n>=StudyData.HALF;
            String word=StudyData.PROMPTS[n];boolean tap=word.length()==1;
            if(getResources().getConfiguration().orientation==2){
                add(page,label((tap?"Tap   ":"Swipe   ")+word+"      ·      "+(n+1)+" / "+length,21,ink,true),-1,-2,0,0);
            }else{
                hero((round?"CHECK":"PRACTICE")+"    /    "+(n+1)+" OF "+length,(tap?"Tap   ":"Swipe   ")+word,
                    tap?"Touch one key and lift.":"Slide across both letters, then lift.");
                meter=new ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal);
                meter.setMax(length);meter.setProgress(n);meter.setProgressTintList(android.content.res.ColorStateList.valueOf(accent));
                add(page,meter,-1,12,10,0);
            }
            if(n>0)action("Undo last attempt",false,v->{pad.cancel();data.back();display();});
            if(n>0&&getResources().getConfiguration().orientation!=2){
                LinearLayout a=group(14);
                add(a,label("Previous touch",16,ink,true),-1,-2,0,0);
                StudyData.Attempt last=data.attempts.get(n-1);
                info(a,(last.tap?"Tap  ":"Swipe  ")+last.prompt+"    ·    "+last.dt[last.dt.length-1]+" ms");
                info(a,"Follow the prompt even if your finger misses a key. Scores appear after both rounds.");
            }
        }else if(scoring){
            hero("ON DEVICE","Checking the results","Comparing each recognizer on the same touches…");
        }else if(!scored){
            hero("32 OF 32","Ready to compare","Confirm you attempted each prompt as shown. A genuine missed swipe counts.");
            action("Confirm and compare",true,v->analyze());
            action("Undo last attempt",false,v->{data.back();display();});
            info(page,"You can export the confirmed study after viewing your results. No keyboard settings change during the test.");
        }else results();
    }
    void metric(LinearLayout parent,String name,int count,int of){
        LinearLayout r=box(parent,4,true);
        add(r,label(name,15,ink,false),0,-2,0,1);
        add(r,label(count+" / "+of,16,accent,true),-2,-2,0,0);
    }
    void results(){
        hero("ROUND TWO    /    ENGLISH","Your results","Eight new taps and eight new swipes. Each score uses the same touches.");
        LinearLayout q=group(12);
        add(q,label("Correct words",18,ink,true),-1,-2,0,0);
        metric(q,"Refined",data.baseHits,data.words);
        metric(q,"Wide search",data.wideHits,data.words);
        metric(q,"With practice shapes",data.personalHits,data.words);
        metric(q,"Adjusted sensitivity",data.calHits,data.words);
        divider(q);
        info(q,"Only round one informed the new settings. This small sample is a guide. Sensitivity stays unchanged in your keyboard.");
        LinearLayout m=group(12);
        add(m,label("Touch detection",18,ink,true),-1,-2,0,0);
        metric(m,"Taps read as swipes",data.falseTaps,data.taps);
        metric(m,"Swipes read as taps",data.missed,data.words);
        info(m,"With adjusted sensitivity, "+data.calFalse+" taps looked like swipes and "+data.calMiss+" swipes looked like taps.");
        if(!data.examples.isEmpty()){
            TextView remember=action(saved?"Shapes saved":"Save "+data.examples.size()+" practice shapes",true,v->learn());
            remember.setEnabled(!saved);
        }
        action("Export study CSV",false,v->export());
        action("Done",false,v->finish());
        info(page,"Done clears the session. Only word shapes you saved and files you exported remain.");
    }
    void learn(){
        if(!scored||saved)return;
        List<String> words=new ArrayList<>();for(String k:data.examples.keySet())words.add(k.substring(2));
        new AlertDialog.Builder(this).setTitle("Learn these shapes?")
            .setMessage(String.join(", ",words)+"\n\nSave these first-round outlines on this phone and enable Learn swipe shapes. Svale will also learn words you explicitly choose in the bar. You can clear saved shapes in settings.")
            .setNegativeButton("Cancel",null).setPositiveButton("Enable and save",(d,i)->{
                if(Config.data==null){message("Open Svale again to load the keyboard.");return;}
                prefs.edit().putBoolean("shapes",true).apply();
                Config.loadShapes(this,true);
                for(Map.Entry<String,float[]> a:data.examples.entrySet())Config.saveShape(this,a.getKey(),a.getValue());
                saved=true;display();message("Saved on this phone");
            }).show();
    }
    void message(String msg){Toast.makeText(this,msg,Toast.LENGTH_SHORT).show();}
    void analyze(){
        if(!data.done()||scoring||scored)return;
        scoring=true;display();final StudyData session=data;
        Config.worker.execute(()->{
            try{
                Engine e=new Engine(getAssets().open("words.bin"),getAssets().open("context.bin"),"",getAssets().open("extended.bin"));
                e.motion=new Motion(e,getAssets().open("motion.bin"));
                session.score(e,e.new Layout(true));
                Config.ui.post(()->{if(!isFinishing()&&!isDestroyed()){scoring=false;scored=true;display();}});
            }catch(IOException|RuntimeException ex){
                Config.ui.post(()->{if(!isFinishing()&&!isDestroyed()){scoring=false;display();message("Could not compare. Your attempts are still here.");}});
            }
        });
    }
    void export(){
        if(!scored)return;
        new AlertDialog.Builder(this).setTitle("Export these 32 touches?")
            .setMessage("The CSV includes only the prompted actions, targets, relative times and finger paths. Gestures can reveal personal patterns. Choose a trusted location. Other typing is never included.")
            .setNegativeButton("Cancel",null).setPositiveButton("Choose file",(d,i)->{
                try{
                    startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                        .setType("text/csv").putExtra(Intent.EXTRA_TITLE,"Svale-study.csv"),EXPORT);
                }catch(ActivityNotFoundException e){message("No file picker installed");}
            }).show();
    }
    @Override protected void onActivityResult(int request,int result,Intent intent){
        super.onActivityResult(request,result,intent);
        if(request!=EXPORT||result!=RESULT_OK||intent==null||intent.getData()==null)return;
        if(!scored){message("This session has ended. No study data was saved.");return;}
        Uri uri=intent.getData();String content=data.csv();
        Config.worker.execute(()->{
            try(OutputStream stream=getContentResolver().openOutputStream(uri,"wt")){
                if(stream==null)throw new IOException();
                stream.write(content.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }catch(IOException|RuntimeException ex){Config.ui.post(()->message("Could not save this file"));return;}
            Config.ui.post(()->message("Study exported"));
        });
    }
    @Override void stroke(float[] x,float[] y,long[] t,int n){
        if(!active||n<1||data.done())return;
        data.add(x,y,t,n);display();
    }
}
