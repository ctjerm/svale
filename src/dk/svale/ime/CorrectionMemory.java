package dk.svale.ime;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.util.Base64;
import java.util.Locale;

/** One consistent alternative per language and recognizer result, confirmed by similar swipes. */
final class CorrectionMemory {
    static final int LIMIT=128;
    private static final long RETRY_MS=6000;
    private final Keyboard ime;
    Sample current;
    Retry retry;
    private String undoKey,undoValue,undoWritten;

    CorrectionMemory(Keyboard ime){this.ime=ime;}
    static SharedPreferences store(Context c){return c.getSharedPreferences("corrections",Context.MODE_PRIVATE);}
    private int level(){return ime.prefs.getInt("memory",0);}
    private boolean enabled(){return level()!=0&&ime.personalField()&&ime.ready();}

    static final class Sample {
        final String key,source;
        final float[] shape;
        String alternative;
        boolean apply;
        Sample(int mode,String source,float[] shape){
            this.source=source;key=mode+"."+source;this.shape=shape;
        }
    }

    private static final class Entry {
        final String target;
        final int count;
        final float[] shape=new float[28];
        Entry(String target,int count,byte[] points){
            this.target=target;this.count=count;
            for(int j=0;j<shape.length;j++)shape[j]=(points[j]&255)/20f;
        }
        static Entry read(String value){
            if(value==null)return null;
            String[] parts=value.split(" ");
            if(parts.length!=3||!parts[1].matches("[1-3]"))return null;
            try{
                byte[] points=Base64.decode(parts[2],Base64.NO_WRAP);
                return points.length==28?new Entry(parts[0],parts[1].charAt(0)-'0',points):null;
            }catch(IllegalArgumentException invalid){return null;}
        }
        static String encode(String word,int count,float[] shape){
            byte[] points=new byte[28];
            for(int j=0;j<points.length;j++)points[j]=(byte)Math.min(255,Math.max(0,Math.round(shape[j]*20)));
            return word+" "+count+" "+Base64.encodeToString(points,Base64.NO_WRAP);
        }
        float match(float[] path){
            if(Engine.dist(path[26]-shape[26],path[27]-shape[27])>.65f)return 0;
            return Motion.similarity(path,shape);
        }
    }

    private boolean known(String word){
        Engine data=Config.data;
        int id=data.id(word);
        return id>0&&id<data.builtIn&&data.freq(id,ime.mode)>0&&!data.custom.containsKey(word);
    }

    Sample recognize(String source,Motion.Path path){
        if(path==null||!enabled()||!known(source))return null;
        Sample sample=new Sample(ime.mode,source,path.outline());
        Entry saved=Entry.read(store(ime).getString(sample.key,null));
        if(saved==null||saved.count<2||!known(saved.target)||ime.rules.skip(source,saved.target))return sample;
        float score=saved.match(sample.shape);
        if(score<.65f)return sample;
        sample.alternative=saved.target;
        int key=Engine.LETTERS.indexOf(saved.target.charAt(saved.target.length()-1));
        Engine.Layout layout=Config.keyboard;
        sample.apply=level()==2&&ime.phraseMode==0&&saved.count>=3&&score>=.84f&&key>=0&&
            Engine.dist(sample.shape[26]-layout.kx[key],sample.shape[27]-layout.ky[key])<=.75f;
        return sample;
    }

    void learn(Sample sample,String word){
        if(sample==null||!enabled()||!sample.key.equals(ime.mode+"."+sample.source))return;
        String target=word.toLowerCase(Locale.ROOT);
        if(!known(target))return;
        SharedPreferences prefs=store(ime);
        String previous=prefs.getString(sample.key,null);
        String next=null;
        if(target.equals(sample.source)){
            if(!sample.apply)return;
        }else{
            if(previous==null&&prefs.getAll().size()>=LIMIT)return;
            Entry old=Entry.read(previous);
            int count=old!=null&&old.target.equals(target)&&old.match(sample.shape)>=.65f?Math.min(3,old.count+1):1;
            next=Entry.encode(target,count,sample.shape);
        }
        undoKey=sample.key;undoValue=previous;undoWritten=next;
        prefs.edit().putString(sample.key,next).apply();
    }

    /** Keep the anchor in memory only for a direct delete and retry at the same cursor. */
    static final class Retry {
        final Sample sample;
        final String anchor;
        final boolean space,truncated;
        final long since=SystemClock.uptimeMillis();
        String typed="",remaining="";
        Retry(Sample sample,String anchor,boolean space,boolean truncated){
            this.sample=sample;this.anchor=anchor;this.space=space;this.truncated=truncated;
        }
    }
    boolean matchesRetry(String before){
        Retry r=retry;
        if(r==null||SystemClock.uptimeMillis()-r.since>=RETRY_MS||!enabled())return false;
        String expected=Keyboard.tail(r.anchor+r.remaining+(r.space&&!r.typed.isEmpty()?" ":"")+r.typed);
        return (r.truncated?before.endsWith(expected):before.equals(expected))&&ime.atEnd(before);
    }
    Retry continuing(String before){
        return retry!=null&&retry.remaining.isEmpty()&&matchesRetry(before)?retry:null;
    }
    Retry erasing(){
        // Idle and earlier-word edits intentionally leave Backspace in character mode.
        Retry r=retry;
        if(r!=null){
            if(r.remaining.isEmpty()||!matchesRetry(ime.before()))return null;
        }else{
            if(current==null||ime.lastWord.isEmpty()||!enabled())return null;
            String before=ime.before();
            if(!ime.valid(before)||!before.endsWith(ime.lastWord)||!ime.atEnd(before))return null;
            r=new Retry(current,before.substring(0,before.length()-ime.lastWord.length()),false,before.length()==128);
            r.remaining=ime.lastWord;
        }
        r.remaining=r.remaining.substring(0,r.remaining.length()-1);
        return r;
    }
    Retry dragged(EditorRange range,int count){
        if(current==null||!enabled()||!range.right.isEmpty()||count!=ime.lastWord.length()||
                !ime.valid(range.left)||!range.left.endsWith(ime.lastWord))return null;
        return new Retry(current,Keyboard.tail(range.left.substring(0,range.left.length()-count)),false,false);
    }

    Runnable undo(String left,String removed){
        Sample sample=current;
        if(undoKey==null&&(sample==null||removed.isEmpty()))return null;
        String key=undoKey,previous=undoValue,written=undoWritten;
        int language=ime.mode;
        android.view.inputmethod.EditorInfo editor=ime.getCurrentInputEditorInfo();
        return ()->{
            if(!enabled()||ime.mode!=language||editor!=ime.getCurrentInputEditorInfo())return;
            if(key!=null){
                SharedPreferences prefs=store(ime);
                if(java.util.Objects.equals(written,prefs.getString(key,null)))
                    prefs.edit().putString(key,previous).apply();
            }
            if(!removed.isEmpty()&&sample!=null){
                // Deleting from a full editor window exposes more of the preceding text.
                retry=new Retry(sample,left,removed.startsWith(" "),left.length()+removed.length()==128);
            }
        };
    }
    void reset(){current=null;retry=null;undoKey=undoValue=undoWritten=null;}
}
