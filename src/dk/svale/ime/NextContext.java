package dk.svale.ime;

import java.util.*;

/** Precomputed masked-transformer context for the upcoming English word. Pure Java. */
final class NextContext {
    static final int MAX_WORDS=7;
    static final int POOL_SIZE=1200;
    private static final int CANDIDATE_LIMIT=12;
    private static final float WEIGHT=.40f,BAR_WEIGHT=.35f;
    private static final float DEEP_GAIN=1.75f,FAST_GAIN=2.00f;
    private static final float MAX_GEOM=2.5f,MAX_SCORE=5f;

    /** Immutable snapshot published from the model worker and read lock-free on UI. */
    static final class State {
        final String anchor;
        final Meaning small,deep;
        final float[] h12,hc8;
        State(String anchor,Meaning small,float[] h12,Meaning deep,float[] hc8){
            this.anchor=anchor;this.small=small;this.h12=h12;this.deep=deep;this.hc8=hc8;
        }
        float delta(int tok,int tok0,boolean requireAgree){
            float d12=h12!=null&&small!=null?clamp(small.logit(h12,tok)-small.logit(h12,tok0)):0f;
            if(hc8==null||deep==null)return d12;
            float d8=clamp(deep.logit(hc8,tok)-deep.logit(hc8,tok0));
            if(h12==null||small==null)return d8;
            if(requireAgree&&(d12<=0f||d8<=0f))return -1f;
            return .5f*(d12+d8);
        }
    }

    /** Pre-indexed frequent English vocabulary for background next-word prediction. */
    static final class Pool {
        final int[] ids,tokens;
        Pool(Engine e,Meaning m){
            Engine.Picks top=new Engine.Picks(POOL_SIZE);
            for(int i=1;i<e.builtIn;i++){
                String w=e.word[i];
                int f=e.freq(i,1);
                if(f>=60&&(w.length()>=2||w.equals("i")||w.equals("a"))&&m.id(w)>=0)top.add(i,f);
            }
            ids=new int[top.size];
            tokens=new int[top.size];
            for(int i=0;i<top.size;i++){
                ids[i]=top.ids[i];
                tokens[i]=m.id(e.word[ids[i]]);
            }
        }
    }

    private static float clamp(float v){return v<-8f?-8f:v>8f?8f:v;}

    private static float[] average(float[] a,float[] b){
        if(a==null)return b;
        if(b==null)return a;
        float[] out=new float[a.length];
        for(int i=0;i<out.length;i++)out[i]=.5f*(a[i]+b[i]);
        return out;
    }

    /** Extract up to MAX_WORDS lowercase words after the last sentence boundary. */
    static String anchor(String left){
        if(left==null||left.isEmpty())return "";
        int start=0;
        for(int i=left.length()-1;i>=0;i--){
            char c=left.charAt(i);
            if(c=='.'||c=='!'||c=='?'||c=='\n'||c=='\r'||c==';'){start=i+1;break;}
        }
        String tail=left.substring(start).replace('’','\'').toLowerCase(Locale.ROOT);
        ArrayList<String> words=new ArrayList<>(8);
        int i=0,n=tail.length();
        while(i<n){
            while(i<n&&!tokenChar(tail.charAt(i)))i++;
            int a=i;
            while(i<n&&tokenChar(tail.charAt(i)))i++;
            int b=i;
            while(a<b&&(tail.charAt(a)=='\''||tail.charAt(a)=='-'))a++;
            while(b>a&&(tail.charAt(b-1)=='\''||tail.charAt(b-1)=='-'))b--;
            if(b>a)words.add(tail.substring(a,b));
        }
        if(words.isEmpty())return "";
        int from=Math.max(0,words.size()-MAX_WORDS);
        StringBuilder sb=new StringBuilder();
        for(int k=from;k<words.size();k++){
            if(k>from)sb.append(' ');
            sb.append(words.get(k));
        }
        return sb.toString();
    }

    private static boolean tokenChar(char c){return Engine.letter(c)||c=='-';}

    private static String[] query(String anchor){
        String[] parts=anchor.split(" ");
        String[] q=Arrays.copyOf(parts,parts.length+1);
        q[parts.length]="";
        return q;
    }

    /** Fast two-layer average state (~2.4 ms JVM / ~14 ms phone). */
    static State fast(String left,Meaning first,Meaning second){
        if(first==null)return null;
        String key=anchor(left);
        if(key.isEmpty())return null;
        String[] q=query(key);
        int mask=q.length-1;
        float[] h12=average(first.masked(q,mask,false),second==null?null:second.masked(q,mask,false));
        return h12==null?null:new State(key,first,h12,null,null);
    }

    /** Upgrade or compute the eight-layer contextual state for the same anchor. */
    static State upgrade(State current,String left,Meaning first,Meaning second,Meaning deep){
        String key=anchor(left);
        if(key.isEmpty())return null;
        if(current!=null&&key.equals(current.anchor)&&current.hc8!=null)return current;
        String[] q=query(key);
        int mask=q.length-1;
        Meaning small=current!=null&&key.equals(current.anchor)?current.small:first;
        float[] h12=current!=null&&key.equals(current.anchor)?current.h12:null;
        if(h12==null&&first!=null){
            small=first;
            h12=average(first.masked(q,mask,false),second==null?null:second.masked(q,mask,false));
        }
        float[] hc8=deep==null?null:deep.masked(q,mask,false);
        if(h12==null&&hc8==null)return null;
        return new State(key,small,h12,deep,hc8);
    }

    /** Conservative first-choice promotion using only a precomputed State (microseconds on UI). */
    static Engine.Picks first(Engine e,Engine.Layout layout,Engine.Picks p,String left,State state){
        if(state==null||state.h12==null||state.small==null||p==null||p.size<2||p.geometry==null)return p;
        String key=anchor(left);
        if(key.isEmpty()||!key.equals(state.anchor))return p;
        String w0=e.word[p.ids[0]];
        if(LiveReview.protectedWord(e,w0))return p;
        int tok0=state.small.id(w0);
        if(tok0<0)return p;
        float minGain=state.hc8!=null?DEEP_GAIN:FAST_GAIN;
        int best=0;
        float bestScore=p.scores[0],bestBoosted=p.scores[0];
        int limit=Math.min(CANDIDATE_LIMIT,p.size);
        for(int j=1;j<limit;j++){
            if(p.scores[0]-p.scores[j]>MAX_SCORE||p.geometry[0]-p.geometry[j]>MAX_GEOM)continue;
            String cand=e.word[p.ids[j]];
            if(LiveReview.protectedWord(e,cand))continue;
            if(p.path!=null&&SwipeRank.favors(layout,p.path,w0,cand))continue;
            int tk=state.small.id(cand);
            if(tk<0)continue;
            float d=state.delta(tk,tok0,true);
            if(d<=0f)continue;
            float sc=p.scores[j]+WEIGHT*d;
            if(sc>bestBoosted&&sc-bestScore>minGain){best=j;bestBoosted=sc;}
        }
        if(best==0)return p;
        // Preserve the original top score so background LiveReview keeps an unbiased baseline.
        Engine.Picks res=new Engine.Picks(p.size);
        res.path=p.path;res.geometry=new float[p.size];
        res.add(p.ids[best],p.scores[0]);res.geometry[0]=p.geometry[best];
        for(int i=0;i<p.size;i++)if(i!=best){
            res.geometry[res.size]=p.geometry[i];
            res.add(p.ids[i],p.scores[i]);
        }
        return res;
    }

    /** Zero-spoil-risk suggestion-bar reranking using the precomputed State. */
    static int[] alternatives(Engine e,Engine.Picks p,int[] order,String left,State state){
        if(state==null||state.h12==null||state.small==null||p==null||p.size<2||order==null||order.length<=2)return order;
        String key=anchor(left);
        if(key.isEmpty()||!key.equals(state.anchor))return order;
        int tok0=state.small.id(e.word[order[0]]);
        if(tok0<0)return order;
        Engine.Picks ranked=new Engine.Picks(order.length);
        ranked.add(order[0],Float.POSITIVE_INFINITY);
        for(int i=1;i<order.length;i++){
            int id=order[i];
            int rank=p.rank(id);
            float base=(rank>=0?p.scores[rank]:p.scores[0]-2.5f)-.05f*i;
            int tk=i<CANDIDATE_LIMIT?state.small.id(e.word[id]):-1;
            float boost=tk>=0?BAR_WEIGHT*state.delta(tk,tok0,false):0f;
            ranked.add(id,base+boost);
        }
        return Arrays.copyOf(ranked.ids,ranked.size);
    }

    /** Score outgoing bigrams + frequent English pool with contextual.bin + immutable prior. */
    static int[] predict(Engine e,String text,State state,Pool pool,int count){
        if(state==null||state.hc8==null||state.deep==null||pool==null||count<=0)return null;
        String key=anchor(text);
        if(key.isEmpty()||!key.equals(state.anchor))return null;
        Engine.Context ec=e.new Context(text);
        int prev=ec.prev;
        if(prev<=0)return null;
        Meaning deep=state.deep;
        float[] hc8=state.hc8;
        Engine.Picks top=new Engine.Picks(count);
        int from=e.pairStart[prev],to=e.pairStart[prev+1];
        for(int j=from;j<to;j++){
            int id=e.pairTo[j];
            if(id<=0||id>=e.builtIn)continue;
            int f=e.en[id]&255;
            if(f==0)continue;
            int tk=deep.id(e.word[id]);
            float lm=tk>=0?deep.logit(hc8,tk):-15f;
            float prior=(f-80)*.054f+ec.fit(id);
            top.add(id,lm+prior);
        }
        for(int j=0;j<pool.ids.length;j++){
            int id=pool.ids[j];
            float lm=deep.logit(hc8,pool.tokens[j]);
            float prior=((e.en[id]&255)-80)*.054f+ec.fit(id);
            float sc=lm+prior;
            if(top.size==count&&sc<=top.scores[count-1])continue;
            if(top.rank(id)>=0)continue;
            if(Arrays.binarySearch(e.pairTo,from,to,id)>=0)continue;
            top.add(id,sc);
        }
        return top.size==0?null:Arrays.copyOf(top.ids,top.size);
    }
}
