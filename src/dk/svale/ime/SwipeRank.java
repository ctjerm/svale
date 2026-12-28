package dk.svale.ime;

import static java.lang.Math.*;

/** Extra checks for ordinary English wide swipes. Never changes the Motion beam in place. */
final class SwipeRank {
    private static final int LAST=Motion.T-1;
    private final Engine e;
    private final Engine.Layout layout;
    private final Motion.Path path;
    private Motion.Path other;

    SwipeRank(Engine engine,Engine.Layout layout,Motion.Path path){
        e=engine;this.layout=layout;this.path=path;
    }

    // Only measure the shortlisted spellings. There is no second dictionary search.
    private float evidence(String word){
        if(other==null){
            other=new Motion.Path();
            other.length=path.length;
            System.arraycopy(path.x,0,other.x,0,Motion.T);
            System.arraycopy(path.y,0,other.y,0,Motion.T);
            synchronized(e.motion){
                try{e.recovery.second.encode(layout,other);}
                finally{e.recovery.second.clearWork();}
            }
        }
        return .5f*((float)other.score(word)+Motion.strength(Motion.letters(word)));
    }

    // A frequency advantage can outweigh a well traced longer word. Give back
    // a fraction of that advantage only when both gesture networks agree.
    Engine.Picks first(Engine.Picks p){
        int top=p.ids[0],freq=e.freq(top,1);
        String old=e.word[top];
        int length=Motion.letters(old);
        int end=Engine.LETTERS.indexOf(old.charAt(old.length()-1));
        if(freq<80||length<4||LiveReview.protectedWord(e,old)||end<0||distance(LAST,end)<1)return p;
        int best=0;
        float score=p.scores[0];
        for(int i=1;i<p.size;i++){
            int id=p.ids[i],f=e.freq(id,1);
            float adjusted=p.scores[i]+.018f*(freq-f);
            if(f<50||adjusted<=score||p.geometry[i]-p.geometry[0]<2)continue;
            String candidate=e.word[id];
            // A stray tail can look like a plural or a possessive. Preserve
            // these choices for the bar and the sentence reviewer.
            if(candidate.endsWith("'s")||candidate.equals(old+"s"))continue;
            if(Motion.letters(candidate)<max(5,length)||LiveReview.protectedWord(e,candidate))continue;
            int start=Engine.LETTERS.indexOf(candidate.charAt(0));
            int finish=Engine.LETTERS.indexOf(candidate.charAt(candidate.length()-1));
            if(start<0||finish<0||distance(0,start)>.75f||distance(LAST,finish)>.75f)continue;
            if(evidence(candidate)-evidence(old)<2)continue;
            best=i;score=adjusted;
        }
        if(best==0)return p;
        Engine.Picks result=new Engine.Picks(p.size);
        result.path=path;result.geometry=new float[p.size];
        result.add(p.ids[best],score);result.geometry[0]=p.geometry[best];
        for(int i=0;i<p.size;i++)if(i!=best){
            result.geometry[result.size]=p.geometry[i];
            result.add(p.ids[i],p.scores[i]);
        }
        return result;
    }

    private float distance(int t,int k){
        return Engine.dist(path.x[t]-layout.kx[k],path.y[t]-layout.ky[k]);
    }

    // Two-key abbreviations can be pruned before the final key is reached.
    // A straight swipe ending near a different key may nominate one for the bar only.
    private int shortAlternative(int id){
        String top=e.word[id];
        int last=Engine.LETTERS.indexOf(top.charAt(top.length()-1));
        if(last<0||Motion.letters(top)>3||(distance(LAST,last)<1&&e.freq(id,1)>=80)||
                path.length>1.12f*Engine.dist(path.x[LAST]-path.x[0],path.y[LAST]-path.y[0]))return 0;
        int best=0;
        float score=0;
        for(int b=0;b<26;b++)if(distance(LAST,b)<=.55f){
            for(int a=0;a<26;a++){
                float start=distance(0,a);
                if(a==b||start>1.7f)continue;
                int candidate=e.id(""+(char)('a'+a)+(char)('a'+b));
                if(candidate==0||candidate>=e.builtIn||e.freq(candidate,1)<80)continue;
                float value=e.freq(candidate,1)-12*start-24*distance(LAST,b);
                if(value>score){best=candidate;score=value;}
            }
        }
        return best;
    }

    // The IME has already submitted the insertion. Keep the display order
    // separate from the scores used by the sentence reviewer and More words.
    int[] alternatives(Engine.Picks p){
        int first=p.ids[0],extra=shortAlternative(first);
        boolean close=p.size>1&&p.scores[0]-p.scores[1]<=2;
        if(!close&&extra==0)return java.util.Arrays.copyOf(p.ids,p.size);
        Engine.Picks bar=new Engine.Picks(p.size+1);
        bar.add(first,Float.POSITIVE_INFINITY);
        float reference=close?evidence(e.word[first]):0;
        for(int i=1;i<p.size;i++){
            int id=p.ids[i];
            String w=e.word[id];
            int a=Engine.LETTERS.indexOf(w.charAt(0)),b=Engine.LETTERS.indexOf(w.charAt(w.length()-1));
            float score=p.scores[i];
            if(close&&i<12&&a>=0&&b>=0){
                float change=evidence(w)-reference-(p.geometry[i]-p.geometry[0]);
                score+=.2f*Motion.clip(change,-6,6)-.25f*(distance(0,a)+distance(LAST,b))
                    +.01f*(e.freq(first,1)-e.freq(id,1));
                if(e.freq(id,1)>=80&&p.scores[0]-p.scores[i]<=4&&favors(layout,path,w,e.word[first]))
                    score=max(score,p.scores[0]);
            }
            bar.add(id,score);
        }
        return withShort(first,java.util.Arrays.copyOf(bar.ids,bar.size));
    }

    int[] withShort(int first,int[] ids){
        int extra=shortAlternative(first);
        if(extra==0)return ids;
        int rank=-1;
        for(int i=0;i<ids.length;i++)if(ids[i]==extra){rank=i;break;}
        if(rank>=0&&rank<=3)return ids;
        int slot=min(3,ids.length);
        int[] out=rank<0?java.util.Arrays.copyOf(ids,ids.length+1):ids.clone();
        int from=rank<0?ids.length:rank;
        System.arraycopy(out,slot,out,slot+1,from-slot);
        out[slot]=extra;
        return out;
    }

    // Only a clear two-ended contradiction qualifies. A single off-center
    // key is common, and the next word can still justify a contextual edit.
    static boolean favors(Engine.Layout l,Motion.Path p,String kept,String other){
        return closer(l,p,0,kept.charAt(0),other.charAt(0))&&
            closer(l,p,LAST,kept.charAt(kept.length()-1),other.charAt(other.length()-1));
    }
    private static boolean closer(Engine.Layout l,Motion.Path p,int t,char a,char b){
        if(a==b||a<'a'||a>'z'||b<'a'||b>'z')return false;
        int i=a-'a',j=b-'a';
        return Engine.dist(l.kx[i]-p.x[t],l.ky[i]-p.y[t])<=.55f&&
            Engine.dist(l.kx[j]-p.x[t],l.ky[j]-p.y[t])>=.8f;
    }
}
