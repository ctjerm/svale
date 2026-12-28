package dk.svale.ime;
import java.io.*;
import java.util.*;
import static java.lang.Math.*;

/** Extra swipe hypotheses. Never edits the field or changes the winner.
 * The beam runs with a length credit before pruning, then exact forward
 * likelihoods on both networks are compared with the original first choice.
 * Saved outlines can nominate a word even when neither beam returned it. */
final class Recovery {
    final Engine e;
    final Motion second;
    static final float CREDIT=3.6000001f,WEIGHT=.50f;
    static final int CAP=16;
    Recovery(Engine e,InputStream stream)throws IOException{
        this.e=e;second=new Motion(e,stream,e.motion.trie);
    }
    static final class Pool {
        final Engine.Picks first;
        Motion.Path alternate;
        final int[] ids=new int[48];
        final float[] base=new float[48],geo=new float[48],other=new float[48],priors=new float[48],shape=new float[48];
        int size;
        Pool(Engine.Picks p){first=p;}
        int add(int id){
            int i=0;while(i<size&&ids[i]!=id)i++;
            if(i==size)ids[size++]=id;
            return i;
        }
        int index(int id){for(int i=0;i<size;i++)if(ids[i]==id)return i;return -1;}
        Engine.Picks top(float weight,boolean personalize){
            if(size==0)return first;
            Engine.Picks tail=new Engine.Picks(CAP);
            int keep=min(first.size,4);
            for(int i=0;i<size;i++){
                if(i<keep)continue;
                float s=base[i]*(1-weight)+weight*(other[i]+priors[i]);
                // A very similar profile is direct evidence, even outside both word lists.
                if(personalize&&shape[i]>.54f)s=max(s,-3.0f+5*(shape[i]-.54f));
                tail.add(ids[i],s);
            }
            Engine.Picks r=new Engine.Picks(CAP);r.path=first.path;
            r.geometry=new float[CAP];
            for(int i=0;i<keep;i++){r.add(first.ids[i],first.scores[i]);r.geometry[i]=first.geometry[i];}
            for(int j=0;j<tail.size&&r.size<CAP;j++){
                int k=index(tail.ids[j]);
                float s=min(r.scores[keep-1],r.scores[0]+tail.scores[j]);
                r.geometry[r.size]=first.geometry[0]+geo[k];r.add(ids[k],s);
            }
            return r;
        }
    }
    Engine.Picks expand(Engine.Layout layout,Engine.Picks p,String history,int mode){
        return pool(layout,p,history,mode,CREDIT).top(WEIGHT,e.personalize);
    }
    Pool pool(Engine.Layout layout,Engine.Picks first,String history,int mode,float credit){
        Pool out=new Pool(first);
        if(mode!=1||!layout.english||first.size==0||first.path==null||first.geometry==null)return out;
        Motion.Path raw=first.path,alt=new Motion.Path();
        out.alternate=alt;
        alt.length=raw.length;
        System.arraycopy(raw.x,0,alt.x,0,Motion.T);System.arraycopy(raw.y,0,alt.y,0,Motion.T);
        Engine.Picks more;
        // The networks share the dictionary and its temporary slots.
        synchronized(e.motion){
            try{
                second.encode(layout,alt);
                float factor=(float)exp(credit);
                Motion.Path search=new Motion.Path();
                for(int i=0;i<alt.emit.length;i++)search.emit[i]=factor*alt.emit[i];
                more=second.search(search,mode);
            }finally{second.clearWork();}
        }
        for(int i=0;i<min(16,first.size);i++)out.add(first.ids[i]);
        for(int i=0;i<min(22,more.size);i++)out.add(more.ids[i]);
        if(e.personalize&&!e.personalPaths.isEmpty()){
            float[] shape=raw.outline();Engine.Picks saved=new Engine.Picks(4);
            for(Map.Entry<String,float[]> entry:e.personalPaths.entrySet()){
                String key=entry.getKey();
                if(!key.startsWith("e."))continue;
                int id=e.id(key.substring(2));if(id==0||e.freq(id,1)==0)continue;
                float sim=Motion.similarity(shape,entry.getValue());
                if(sim>.54f)saved.add(id,sim);
            }
            for(int i=0;i<saved.size;i++)out.shape[out.add(saved.ids[i])]=saved.scores[i];
        }
        Engine.Context ctx=e.new Context(history);
        int id0=first.ids[0];String w0=e.word[id0];float prior=second.prior(ctx,id0,mode);
        double ref=raw.score(w0),ref2=alt.score(w0);
        int n0=Motion.letters(w0);
        for(int i=0;i<out.size;i++){
            int id=out.ids[i],rank=first.rank(id);String w=e.word[id];
            if(i<min(4,first.size))continue;
            float priorGap=second.prior(ctx,id,mode)-prior;
            float length=Motion.strength(Motion.letters(w)-n0);
            float a=rank>=0?first.geometry[rank]-first.geometry[0]:.5f*((float)(raw.score(w)-ref)+length);
            out.priors[i]=priorGap;
            out.other[i]=.5f*((float)(alt.score(w)-ref2)+length);
            out.geo[i]=a;
            out.base[i]=rank>=0?first.scores[rank]-first.scores[0]:a+priorGap-.35f;
        }
        return out;
    }
}
