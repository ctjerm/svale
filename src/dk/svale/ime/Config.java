package dk.svale.ime;
import android.content.*;
import android.content.res.AssetFileDescriptor;
import android.content.res.Configuration;
import android.os.*;
import java.util.concurrent.*;
import java.util.*;
import java.io.*;

class Config {
    static SharedPreferences prefs(Context c){return c.getSharedPreferences("controls",Context.MODE_PRIVATE);}
    static boolean black(Context c){return prefs(c).getInt("theme",0)==3;}
    static boolean dark(Context c){
        int choice=prefs(c).getInt("theme",0);
        return choice>=2||choice==0&&(c.getResources().getConfiguration().uiMode&Configuration.UI_MODE_NIGHT_MASK)==Configuration.UI_MODE_NIGHT_YES;
    }
    static final ExecutorService worker=Executors.newSingleThreadExecutor();
    static final Handler ui=new Handler(Looper.getMainLooper());
    static final V2Personal personal=new V2Personal();
    private static final Map<String,ThumbCalibration> thumbProfiles=new HashMap<>();
    static SharedPreferences thumbStore(Context c){return c.getSharedPreferences("thumbcal",Context.MODE_PRIVATE);}
    static synchronized ThumbCalibration thumb(Context c,String profileKey){
        ThumbCalibration cal=thumbProfiles.get(profileKey);
        if(cal==null){
            cal=new ThumbCalibration();
            String saved=thumbStore(c).getString(profileKey,null);
            if(saved!=null)cal.decode(saved);
            thumbProfiles.put(profileKey,cal);
        }
        return cal;
    }
    static synchronized void flushThumb(Context c,String profileKey,boolean force){
        ThumbCalibration cal=thumbProfiles.get(profileKey);
        if(cal!=null&&cal.consumeFlush(force)){
            thumbStore(c).edit().putString(profileKey,cal.encode()).apply();
        }
    }
    static synchronized void flushAllThumb(Context c){
        SharedPreferences.Editor ed=null;
        for(Map.Entry<String,ThumbCalibration> entry:thumbProfiles.entrySet()){
            if(entry.getValue().consumeFlush(true)){
                if(ed==null)ed=thumbStore(c).edit();
                ed.putString(entry.getKey(),entry.getValue().encode());
            }
        }
        if(ed!=null)ed.apply();
    }
    static synchronized void clearThumb(Context c){
        thumbProfiles.clear();
        thumbStore(c).edit().clear().apply();
    }
    static synchronized String thumbSummary(Context c){
        if(!prefs(c).getBoolean("thumbCal",true))return "Off · Uses default key positions.";
        int profiles=0,active=0,touches=0;
        for(Map.Entry<String,?> entry:thumbStore(c).getAll().entrySet()){
            if(!(entry.getValue() instanceof String))continue;
            String raw=(String)entry.getValue();
            if(!raw.startsWith("v2;"))continue;
            int sep=raw.indexOf(';',3);
            if(sep<=3)continue;
            try{
                int hits=Integer.parseInt(raw.substring(3,sep));
                if(hits<=0)continue;
                profiles++;touches+=hits;
                if(hits>=ThumbCalibration.WARMUP_MIN)active++;
            }catch(NumberFormatException ignored){}
        }
        if(active>0)return "Active · "+active+(active==1?" layout":" layouts")+" calibrated ("+touches+" touches). Geometric offsets only.";
        if(touches>0)return "Warming up ("+touches+"/"+ThumbCalibration.WARMUP_MIN+" touches) · Adapts quietly to your thumb position.";
        return "Quietly adapts to your thumb position per layout and grip on this phone. Stores only geometric key offsets.";
    }
    static volatile Engine data;
    static volatile Engine.Layout keyboard;
    static volatile boolean failed;
    static Phrases phrases;
    private static Phrases cachedPhrases;
    static int mode(SharedPreferences prefs){return prefs.getInt("mode",1);}
    static int decoder(SharedPreferences prefs){return prefs.getInt("decoder",2);}
    static boolean wideSearch(SharedPreferences prefs){return prefs.getBoolean("wideSearch",true);}
    static int review(SharedPreferences prefs){
        return prefs.getInt("phraseMode",prefs.getBoolean("review",true)?0:2);
    }
    private static Engine cached;
    private static Engine.Layout cachedLayout;
    private static String lastVocabulary;
    static void warm(Context c,int mode,Runnable cb){
        Context app=c.getApplicationContext();
        String vocab=prefs(app).getString("vocabulary","");
        worker.execute(()->{
            try{
                boolean fresh=cached==null||!vocab.equals(lastVocabulary);
                Engine nextEngine=cached;
                Phrases nextPhrases=cachedPhrases;
                Engine.Layout nextLayout=cachedLayout;
                V2Engine oldV2=null,nextV2=null;
                if(fresh){
                    live=null;pool=null;poolOwner=null;
                    oldV2=v2Engine;
                    nextEngine=new Engine(app.getAssets().open("words.bin"),app.getAssets().open("context.bin"),vocab,app.getAssets().open("extended.bin"));
                    nextEngine.motion=new Motion(nextEngine,app.getAssets().open("motion.bin"));
                    nextEngine.recovery=new Recovery(nextEngine,app.getAssets().open("recovery.bin"));
                    nextEngine.fastStroke=new FastStroke(app.getAssets().open("faststroke.bin"));
                    try{
                        nextEngine.firstRanker=new FirstRanker(app.getAssets().open("firstrank.bin"),app.getAssets().open("shortlist.bin"),nextEngine.builtIn);
                    }catch(IOException ignored){nextEngine.firstRanker=null;}
                    nextPhrases=new Phrases(nextEngine,app.getAssets().open("phrases.bin"));
                    nextPhrases.review=new Review(nextPhrases,Engine.read(app.getAssets().open("review.bin")));
                    nextLayout=nextEngine.new Layout(mode==1);
                    // Warm the gesture networks and correction store off the UI thread.
                    nextEngine.motion.wide(nextLayout,new float[]{4.5f,5.5f},new float[]{1.98f,1.98f},new long[]{0,60},2,"");
                    Motion.Path warmPath=new Motion.Path();
                    warmPath.sample(new float[]{4.5f,5.5f},new float[]{1.98f,1.98f},new long[]{0,60},2);
                    nextEngine.fastStroke.read(warmPath);
                    CorrectionMemory.store(app).getAll();
                    // Rebuild V2 alongside oldV2 before swapping so custom-word saves never drop back to legacy recognition.
                    if(oldV2!=null){
                        nextV2=buildV2(app,nextEngine);
                    }
                    cached=nextEngine;cachedPhrases=nextPhrases;cachedLayout=nextLayout;lastVocabulary=vocab;
                }else if(nextLayout==null||nextLayout.english!=(mode==1)){
                    nextLayout=nextEngine.new Layout(mode==1);
                    cachedLayout=nextLayout;
                }
                final Phrases m=nextPhrases;final Engine d=nextEngine;final Engine.Layout l=nextLayout;
                final V2Engine builtV2=nextV2,retiringV2=oldV2;
                ui.post(()->{
                    if(builtV2!=null){v2Owner=d;v2Engine=builtV2;v2Failed=false;}
                    else if(retiringV2!=null){v2Owner=null;v2Engine=null;v2Failed=false;}
                    phrases=m;data=d;keyboard=l;failed=false;cb.run();
                    if(retiringV2!=null)worker.execute(()->{try{retiringV2.close();}catch(Throwable ignored){}});
                });
            }catch(IOException ex){cached=null;cachedLayout=null;lastVocabulary=null;failed=true;ui.post(cb);}
        });
    }
    // This cache is confined to the single executor. Loading is optional and
    // never blocks the editor. It holds model parameters only.
    private static volatile Meaning meaning;
    static Meaning meaningSnapshot(){return meaning;}
    static Meaning meaning(Context app){
        try{
            if(meaning==null)meaning=new Meaning(app.getAssets().open("meaning.bin"),app.getAssets().open("pieces.txt"));
            return meaning;
        }catch(IOException ex){return null;}
    }
    private static volatile V2Engine v2Engine;
    private static volatile Engine v2Owner;
    private static volatile boolean v2Failed;
    static V2Engine v2Snapshot(Engine owner){
        return owner!=null&&owner==v2Owner?v2Engine:null;
    }
    private static V2Engine buildV2(Context app,Engine owner){
        ConformerStroke conf=null;
        PathMatcher match=null;
        SvaleLM lm=null;
        try{
            int threads=Math.min(4,Math.max(2,Runtime.getRuntime().availableProcessors()/2));
            try(AssetFileDescriptor afd=app.getAssets().openFd("conformer192_v3.svc2")){
                conf=new ConformerStroke(afd.getParcelFileDescriptor().getFd(),afd.getStartOffset(),afd.getLength());
            }
            try(AssetFileDescriptor afd=app.getAssets().openFd("matcher_mini_v3.svm2")){
                match=new PathMatcher(afd.getParcelFileDescriptor().getFd(),afd.getStartOffset(),afd.getLength());
            }
            try(AssetFileDescriptor afd=app.getAssets().openFd("gemma3_270m_v3_enda32k_q4q8.svlm")){
                lm=new SvaleLM(afd.getParcelFileDescriptor().getFd(),afd.getStartOffset(),afd.getLength(),threads);
            }
            try(InputStream rankIn=app.getAssets().open("rank.svs2");
                InputStream formsIn=app.getAssets().open("forms.bin");
                InputStream spellIn=app.getAssets().open("spellings.bin")){
                V2Engine built=new V2Engine(owner,conf,match,lm,rankIn,formsIn,spellIn);
                // Preload compact bidirectional Cloze readers (meaning.bin + reader.bin) alongside V2.
                meaning(app);
                companion(app);
                built.warm();
                return built;
            }
        }catch(Throwable ex){
            if(lm!=null){try{lm.close();}catch(Throwable ignored){}}
            if(match!=null){try{match.close();}catch(Throwable ignored){}}
            if(conf!=null){try{conf.close();}catch(Throwable ignored){}}
            return null;
        }
    }
    /** Load & warm Svale V2 Flagship Offline AI Engine on Config.worker using zero-copy APK asset FDs. */
    static V2Engine v2(Context app,Engine owner){
        if(owner==null||owner!=cached||v2Failed)return null;
        if(v2Engine!=null&&v2Owner==owner)return v2Engine;
        V2Engine built=buildV2(app,owner);
        if(built==null){v2Failed=true;return null;}
        v2Owner=owner;
        v2Engine=built;
        return built;
    }
    private static Meaning companion;
    static Meaning companion(Context app){
        Meaning m=meaning(app);
        if(m==null)return null;
        try{
            if(companion==null)companion=new Meaning(m,app.getAssets().open("reader.bin"));
            return companion;
        }catch(IOException ex){return null;}
    }
    private static Meaning contextualModel;
    static Meaning contextualModel(Context app){
        Meaning m=meaning(app);
        if(m==null)return null;
        try{
            if(contextualModel==null)contextualModel=new Meaning(m,app.getAssets().open("contextual.bin"));
            return contextualModel;
        }catch(IOException ex){return null;}
    }
    private static volatile NextContext.Pool pool;
    private static volatile Engine poolOwner;
    static NextContext.Pool nextPool(Engine owner){
        return owner!=null&&owner==poolOwner?pool:null;
    }
    static NextContext.Pool nextPool(Engine owner,Meaning model){
        if(owner==null||model==null)return null;
        if(owner==poolOwner&&pool!=null)return pool;
        NextContext.Pool built=new NextContext.Pool(owner,model);
        pool=built;poolOwner=owner;
        return built;
    }
    private static LiveReview live;
    static LiveReview live(Context app,Engine owner){
        if(owner!=cached)return null;
        if(live!=null)return live;
        Meaning second=companion(app);
        if(second==null)return null;
        try{
            live=new LiveReview(owner,meaning,second,name->app.getAssets().open(name+".bin"));
            live.warm();
            return live;
        }catch(IOException ex){return null;}
    }
    private static Sentence sentence;
    static LiveReview contextual(Context app,Engine owner){
        LiveReview model=live(app,owner);
        if(model!=null){
            try{model.loadContext(name->app.getAssets().open(name+".bin"),contextualModel(app));}
            catch(IOException unavailable){return model;}
        }
        return model;
    }
    static Sentence sentence(Context app){
        try{
            if(meaning==null)return null;
            if(sentence==null)sentence=new Sentence(name->app.getAssets().open(name+".bin"),meaning);
            return sentence;
        }catch(IOException ex){return null;}
    }
    static SharedPreferences choices(Context c){return c.getSharedPreferences("favorites",Context.MODE_PRIVATE);}
    static void loadChoices(Context c,boolean allow){
        if(data==null)return;
        data.learned.clear();
        if(allow)for(Map.Entry<String,?> entry:choices(c).getAll().entrySet()){
            if(entry.getValue() instanceof Integer)data.learned.put(entry.getKey(),(Integer)entry.getValue());
        }
    }
    static void choose(Context c,String word){
        if(data==null||data.id(word)==0||!prefs(c).getBoolean("learn",false))return;
        if(data.learned.size()>=512&&!data.learned.containsKey(word))return;
        int n=Math.min(3,data.learned.getOrDefault(word,0)+1);
        data.learned.put(word,n);choices(c).edit().putInt(word,n).apply();
    }
    static SharedPreferences shapes(Context c){return c.getSharedPreferences("shapes",Context.MODE_PRIVATE);}
    static void loadShapes(Context c,boolean allow){
        if(data==null)return;
        data.personalPaths.clear();
        if(allow)for(Map.Entry<String,?> entry:shapes(c).getAll().entrySet()){
            if(!(entry.getValue() instanceof String))continue;
            try{
                byte[] raw=android.util.Base64.decode((String)entry.getValue(),android.util.Base64.NO_WRAP);
                if(raw.length!=28)continue;
                float[] sample=new float[28];
                for(int i=0;i<28;i++)sample[i]=(raw[i]&255)/20f;
                data.personalPaths.put(entry.getKey(),sample);
            }catch(IllegalArgumentException ignored){}
        }
    }
    // Only explicitly confirmed words are eligible. No raw motion events, timestamps or text spans.
    static boolean saveShape(Context c,String key,float[] sample){
        if(data==null||sample==null||!prefs(c).getBoolean("shapes",false))return false;
        SharedPreferences store=shapes(c);
        SharedPreferences.Editor edit=store.edit();
        if(!store.contains(key)&&store.getAll().size()>=256){
            String remove=store.getAll().keySet().iterator().next();
            edit.remove(remove);data.personalPaths.remove(remove);
        }
        byte[] raw=new byte[28];float[] old=data.personalPaths.get(key);
        float[] blended=new float[28];
        for(int i=0;i<28;i++){
            blended[i]=old==null?sample[i]:(sample[i]+old[i])*.5f;
            raw[i]=(byte)Math.round(20*blended[i]);
        }
        edit.putString(key,android.util.Base64.encodeToString(raw,android.util.Base64.NO_WRAP)).apply();
        data.personalPaths.put(key,blended);
        return true;
    }
}
