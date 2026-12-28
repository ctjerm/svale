package dk.svale.ime;

import java.util.*;
import static java.lang.Math.*;

/** The same causally available alternatives feed the device model and the training exporter. */
final class ReviewOptions {
    static final int LIMIT=8, FEATURES=107, STATE=512;
    final float[] state=new float[STATE];
    final LiveReview.Request request;
    final String[] words;
    final float[][] data;
    final int left,right;
    final int fallback;
    // The current spelling always occupies slot zero, even when it ranked last.
    ReviewOptions(LiveReview.Request r,Engine.Layout layout,Meaning vocabulary,Sentence.Decision result,
                  Sentence.Ranker ranker,String trusted,String base){
        request=r;
        String old=r.words[r.index];
        left=r.index==0?101:token(vocabulary,r.words[r.index-1]);
        right=r.last()?102:token(vocabulary,r.words[r.index+1]);
        Engine.Picks top=new Engine.Picks(LIMIT-1);
        String[] pool=new String[result.choices.size()];
        float oldScore=ranker.score(result.choices.get(old)),baseScore=oldScore;
        int n=0,baseId=-1;
        for(Map.Entry<String,float[]> row:result.choices.entrySet()){
            String word=row.getKey();
            if(word.equals(old)||word.length()<2||!SpellingSearch.word(word))continue;
            float score=ranker.score(row.getValue());
            pool[n]=word;
            if(word.equals(base)){baseId=n;baseScore=score;}
            top.add(n++,score);
        }
        // Never lose a trusted edit solely because the teacher has a fixed input width.
        if(baseId>=0&&top.rank(baseId)<0){
            top.ids[top.size-1]=baseId;
            top.scores[top.size-1]=baseScore;
        }
        words=new String[top.size+1];
        data=new float[words.length][];
        fallback=baseId<0?0:1+top.rank(baseId);
        float best=top.size==0?oldScore:max(oldScore,top.scores[0]);
        Motion.Path path=r.picks.path;
        for(int i=0;i<words.length;i++){
            String word=words[i]=i==0?old:pool[top.ids[i-1]];
            float score=i==0?oldScore:top.scores[i-1];
            float[] original=result.choices.get(word);
            float[] x=data[i]=Arrays.copyOf(original,FEATURES);
            x[47]=(score-oldScore)/4;
            x[48]=(score-best)/4;
            x[49]=score/8;
            x[50]=i==fallback?1:0;
            x[51]=i==0?1:0;
            x[52]=word.equals(trusted)?1:0;
            x[53]=r.last()?1:0;
            x[54]=r.words.length/8f;
            x[55]=original.length==Sentence.CONTEXT_INPUTS?1:0;
            x[56]=result.gap/4;
            x[57]=n/32f;
            shape(x,word,path,layout);
            x[74]=word.indexOf('-')>=0?1:0;
            x[75]=r.index>0&&word.equals(r.words[r.index-1])?1:0;
            x[76]=!r.last()&&word.equals(r.words[r.index+1])?1:0;
            x[77]=word.charAt(0)==old.charAt(0)?1:0;
            x[78]=word.charAt(word.length()-1)==old.charAt(old.length()-1)?1:0;
            for(int j=47;j<79;j++)x[j]=Motion.clip(x[j],-5,5);
        }
    }

    // Reuse the three masked states. A split spelling still has useful evidence
    // even when the complete word is missing from the readers' vocabulary.
    void language(Meaning a,Meaning b,Meaning c,Sentence.Features features){
        float[] h=features.firstState,k=features.secondState,z=features.contextState;
        if(h!=null)System.arraycopy(h,0,state,0,a.width);
        if(k!=null)System.arraycopy(k,0,state,a.width,b.width);
        if(z!=null)System.arraycopy(z,0,state,a.width+b.width,c.width);
        List<Integer> ids=new ArrayList<>(4);
        for(int i=0;i<words.length;i++){
            ids.clear();
            a.word(ids,words[i]);
            float[] x=data[i];
            x[79]=ids.size();
            x[80]=ids.contains(100)?1:0;
            pieces(a,h,x,81,ids);
            pieces(b,k,x,89,ids);
            pieces(c,z,x,97,ids);
            x[105]=ids.get(0);
            x[106]=ids.get(ids.size()-1);
        }
    }

    private static void pieces(Meaning model,float[] h,float[] x,int offset,List<Integer> ids){
        int n=ids.size();
        float total=0,bias=0,peak=-Float.MAX_VALUE,low=Float.MAX_VALUE;
        for(int i=0;i<n;i++){
            int t=ids.get(i);
            float v=h==null?0:model.logit(h,t);
            if(i==0)x[offset]=v;
            if(i==n-1)x[offset+1]=v;
            total+=v;bias+=model.bias[t];
            peak=max(peak,v);low=min(low,v);
        }
        x[offset+2]=total/n;
        x[offset+3]=peak;
        x[offset+4]=low;
        x[offset+5]=bias/n;
        x[offset+6]=model.bias[ids.get(0)];
        x[offset+7]=model.bias[ids.get(n-1)];
    }

    private static int token(Meaning vocabulary,String word){
        int id=vocabulary.id(word);
        return id<0?100:id;
    }

    // Distinguish an alternative that follows the trace from a plausible word
    // suggested by context alone. All distances are in the keyboard's key units.
    private static void shape(float[] x,String word,Motion.Path p,Engine.Layout layout){
        int first=-1,last=-1,keys=0;
        float expected=0,mean=0,worst=0;
        for(int i=0;i<word.length();i++){
            int k=word.charAt(i)-'a';
            if(k<0||k>=26||k==last)continue;
            if(first<0)first=k;
            if(last>=0)expected+=Engine.dist(layout.kx[k]-layout.kx[last],layout.ky[k]-layout.ky[last]);
            last=k;keys++;
            float distance=Float.MAX_VALUE;
            for(int t=0;t<Motion.T;t++)
                distance=min(distance,Engine.sq(p.x[t]-layout.kx[k])+Engine.sq(p.y[t]-layout.ky[k]));
            mean+=distance;
            worst=max(worst,distance);
        }
        if(first<0)return;
        int end=Motion.T-1;
        float duration=max(1,p.elapsed[end]);
        x[58]=p.length/10;
        x[59]=(float)log(duration/400);
        x[60]=p.elapsed[6]/duration;
        x[61]=1-p.elapsed[end-6]/duration;
        x[62]=p.x[0]-layout.kx[first];
        x[63]=p.y[0]-layout.ky[first];
        x[64]=p.x[end]-layout.kx[last];
        x[65]=p.y[end]-layout.ky[last];
        x[66]=Engine.dist(x[62],x[63]);
        x[67]=Engine.dist(x[64],x[65]);
        x[68]=(float)sqrt(mean/keys);
        x[69]=(float)sqrt(worst);
        x[70]=keys/6f;
        x[71]=(p.length-expected)/3;
        x[72]=p.length/(1+expected);
        x[73]=duration/(100*keys);
    }
}
