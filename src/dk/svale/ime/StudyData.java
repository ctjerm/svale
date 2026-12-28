package dk.svale.ime;
import java.util.*;
import static java.lang.Math.*;

/** The only calls to this session are from the standalone study screen.
 * No normal keyboard input, surrounding text, IDs, contacts or wall times. */
final class StudyData {
    static final int HALF=16;
    static final String[] PROMPTS=("i in o on if t it a of d do s is h as y "+
            "of i at y to o is h in t do a if s it d").split(" ");
    static final float BASE=.43f;
    static final class Attempt {
        final String prompt;
        final boolean tap;
        final float[] x,y;
        final long[] dt;
        final int n;
        final float distance2;
        String first="",wide="",personal="";
        float[] outline;
        Attempt(String target,float[] u,float[] v,long[] t,int count){
            if(count<=0||count>640||count>u.length||count>v.length||count>t.length)throw new IllegalArgumentException();
            prompt=target;tap=target.length()==1;
            x=Arrays.copyOf(u,count);y=Arrays.copyOf(v,count);dt=Arrays.copyOf(t,count);
            float maxDist=0;
            for(int i=0;i<count;i++){
                dt[i]-=t[0];
                if(!Float.isFinite(x[i])||!Float.isFinite(y[i])||x[i]<0||x[i]>10||y[i]<0||y[i]>3.96f||dt[i]<0||i>0&&dt[i]<dt[i-1])
                    throw new IllegalArgumentException();
                maxDist=max(maxDist,Engine.sq(x[i]-x[0])+Engine.sq((y[i]-y[0])/1.32f));
            }
            distance2=maxDist;
            // Last timestamp is kept for export, not added to the decoder as a duplicate point.
            n=count>=2&&x[count-1]==x[count-2]&&y[count-1]==y[count-2]?count-1:count;
        }
        boolean swipe(float threshold2){return distance2>threshold2&&n>=2;}
        String top(Engine e,Engine.Picks p){return p.size==0?"":e.word[p.ids[0]];}
        void read(Engine e,Engine.Layout layout){
            if(!swipe(.25f*.25f))return;
            Engine.Picks z=layout.version(x,y,dt,n,"",1,true);
            first=top(e,z);wide=top(e,e.motion.wide(layout,x,y,dt,n,""));
            if(z.path!=null)outline=z.path.outline();
        }
    }
    final ArrayList<Attempt> attempts=new ArrayList<>();
    final LinkedHashMap<String,float[]> examples=new LinkedHashMap<>();
    int taps,words,falseTaps,missed,baseHits,wideHits,personalHits,calHits,calFalse,calMiss;
    float threshold2=BASE;
    boolean done(){return attempts.size()==PROMPTS.length;}
    void add(float[] u,float[] v,long[] t,int count){
        if(!done())attempts.add(new Attempt(PROMPTS[attempts.size()],u,v,t,count));
    }
    void back(){if(!attempts.isEmpty())attempts.remove(attempts.size()-1);}
    float fit(){
        // Freeze one candidate on the first half, with a conservative tie break.
        float best=BASE;int bestValue=Integer.MIN_VALUE;
        for(float th:new float[]{BASE,.55f*.55f,.45f*.45f,.35f*.35f,.25f*.25f}){
            int value=0;
            for(int i=0;i<HALF;i++){
                Attempt a=attempts.get(i);
                if(a.swipe(th))value+=a.tap?-4:a.first.equals(a.prompt)?1:-1;
            }
            if(value>bestValue){bestValue=value;best=th;}
        }
        return best;
    }
    // Requires an isolated dictionary and no active user profile. The labels of
    // round two never affect the threshold, saved outlines or either prediction.
    void score(Engine e,Engine.Layout layout){
        if(!done()||!layout.english||!e.personalPaths.isEmpty()||!e.learned.isEmpty()||!e.custom.isEmpty())throw new IllegalStateException();
        taps=words=falseTaps=missed=baseHits=wideHits=personalHits=calHits=calFalse=calMiss=0;
        examples.clear();
        for(int i=0;i<HALF;i++){
            Attempt a=attempts.get(i);a.read(e,layout);
            if(!a.tap&&a.swipe(BASE)&&a.outline!=null&&e.id(a.prompt)!=0){
                float[] quantized=a.outline.clone();
                for(int j=0;j<quantized.length;j++)quantized[j]=round(20*quantized[j])/20f;
                examples.put("e."+a.prompt,quantized);
            }
        }
        threshold2=fit();
        for(int i=HALF;i<attempts.size();i++){
            Attempt a=attempts.get(i);a.read(e,layout);a.personal="";
            if(a.swipe(BASE)){
                try{
                    e.personalPaths.putAll(examples);
                    a.personal=a.top(e,layout.version(a.x,a.y,a.dt,a.n,"",1,true));
                }finally{e.personalPaths.clear();}
            }
            if(a.tap){
                taps++;
                if(a.swipe(BASE))falseTaps++;
                if(a.swipe(threshold2))calFalse++;
            }else{
                words++;
                if(!a.swipe(BASE))missed++;
                else{
                    if(a.prompt.equals(a.first))baseHits++;
                    if(a.prompt.equals(a.wide))wideHits++;
                    if(a.prompt.equals(a.personal))personalHits++;
                }
                if(!a.swipe(threshold2))calMiss++;
                else if(a.prompt.equals(a.first))calHits++;
            }
        }
    }
    String csv(){
        if(!done())throw new IllegalStateException();
        StringBuilder out=new StringBuilder("round,trial,task,target,sample,x_milli,y_milli,elapsed_ms\n");
        for(int i=0;i<attempts.size();i++){
            Attempt a=attempts.get(i);
            String key=(i/HALF+1)+","+(i+1)+","+(a.tap?"tap":"swipe")+","+a.prompt+",";
            for(int j=0;j<a.x.length;j++)
                out.append(key).append(j).append(',').append(round(1000*a.x[j])).append(',').append(round(1000*a.y[j])).append(',').append(a.dt[j]).append('\n');
        }
        return out.toString();
    }
}
