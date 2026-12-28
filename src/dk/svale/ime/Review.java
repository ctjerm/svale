package dk.svale.ime;

import java.util.*;
import static java.lang.Math.*;

/** A masked-word network and an independent physical evidence check. Neighbours
 * are what was actually entered. The session buffer never leaves this process. */
final class Review {
    final Engine e;
    final Phrases m;
    final byte[] net;
    final int hidden;
    static final int SHORT=12;
    final int[] incoming;
    static final String PROTECTED=" not no never nothing none neither nor cannot can't won't don't doesn't didn't shouldn't wouldn't couldn't haven't isn't aren't hasn't wasn't weren't ikke nej ingen aldrig intet ";
    Review(Phrases m,byte[] net){
        this.m=m;this.e=m.e;this.net=net;
        hidden=e.hidden;
        if(net.length!=7*hidden*32)throw new IllegalArgumentException("Invalid review model");
        int[] ids=new int[hidden];
        for(int i=1;i<e.classicCount;i++)if(e.embed[i]!=0)ids[e.embed[i]]=i;
        incoming=new int[hidden*SHORT];int[] freq=new int[incoming.length];
        for(int i=0;i<m.keys[2].length;i++){
            int b=(int)(m.keys[2][i]&32767),a=(int)(m.keys[2][i]>>>15);
            int off=b*SHORT,score=m.counts[2][i]&255;
            int k=off+SHORT-1;if(score<=freq[k])continue;
            while(k>off&&score>freq[k-1]){incoming[k]=incoming[k-1];freq[k]=freq[k-1];k--;}
            incoming[k]=ids[a];freq[k]=score;
        }
    }
    static boolean protectedMeaning(String w){return w.endsWith("n't")||Phrases.in(PROTECTED,w);}
    float[] context(int[] words,int pos){
        float[] h=new float[32];
        for(int side=0;side<2;side++)for(int j=0;j<3;j++){
            int i=side==0?pos-j-1:pos+j+1;
            if(i<0||i>=words.length||e.embed[words[i]]==0)break;
            int off=((side*3+j)*hidden+e.embed[words[i]])*32;
            float w=(j==0?1:j==1?.7f:.45f)/3969;
            for(int k=0;k<32;k++)h[k]+=w*net[off+k];
        }
        return h;
    }
    float predict(float[] h,int id){
        if(e.embed[id]==0)return 0;
        float z=0;int off=(6*hidden+e.embed[id])*32;
        for(int j=0;j<32;j++)z+=h[j]*net[off+j];
        return max(-6,min(6,z));
    }
    static final class Evidence {
        final Engine.Picks picks;
        final Engine e;
        final Engine.Context prior;
        final int old,mode;
        double ref=Double.NaN;
        Evidence(Engine engine,Engine.Picks p,String left,int lang){
            e=engine;picks=p;mode=lang;old=p.ids[0];prior=e.new Context(left);
        }
        // Returns ~half log odds. Re-run the CTC dynamic program when word
        // was absent from the beam. Never substitute dictionary shape here.
        float physical(int candidate){
            int rank=picks.rank(candidate);
            if(rank>=0)return picks.geometry[rank]-picks.geometry[0];
            if(Double.isNaN(ref))ref=forced(old);
            return (float)(forced(candidate)-ref);
        }
        double forced(int id){
            String w=e.word[id];
            return .5*(picks.path.score(w)+Motion.strength(Motion.letters(w)));
        }
        float gap(int id,float physical){
            int rank=picks.rank(id);
            if(rank>=0)return picks.scores[rank]-picks.scores[0];
            return physical+e.motion.prior(prior,id,mode)-e.motion.prior(prior,old,mode);
        }
    }
    // Even strong fixed expressions must agree with the path. Explicitly
    // selected spellings and edits crossing a sensitive token stay untouched.
    Phrases.Fix constrain(Phrases.Fix f,String line,Map<Integer,Engine.Picks> traces,int mode){
        if(f==null)return null;
        String[] old=f.oldLabel.split(" "),now=f.newLabel.split(" ");
        int at=f.offset;
        if(old.length!=now.length)return null;
        if(f.changed>1||line.substring(f.offset).split(" ").length>3)f.automatic=false;
        for(int j=0;j<old.length;j++){
            String a=old[j].toLowerCase(Locale.ROOT),b=now[j].toLowerCase(Locale.ROOT);
            Engine.Picks p=traces.get(at);
            if(!a.equals(b)){
                if(m.reserved(a)||protectedMeaning(a)||protectedMeaning(b))f.automatic=false;
                if(at>0&&!old[j].equals(a))f.automatic=false;
                if(p!=null&&p.path!=null&&!a.equals(b+",")){
                    int id=e.id(b);
                    if(id==0||e.freq(id,mode)==0||p.size==0||!e.word[p.ids[0]].equals(a))return null;
                    Evidence ev=new Evidence(e,p,line.substring(0,at),mode);
                    float g=ev.physical(id);
                    if(g< -8||ev.gap(id,g)< -7)return null;
                    if(g< -1.6f||ev.gap(id,g)< -1.15f||p.rank(id)<0||e.embed[p.ids[0]]==0)f.automatic=false;
                }
            }
            at+=old[j].length()+1;
        }
        return f;
    }
    Phrases.Fix decide(String line,int mode,Map<Integer,Engine.Picks> traces,Phrases.Fix oldFix){
        Phrases.Fix fallback=constrain(oldFix,line,traces,mode);
        if(fallback!=null&&fallback.automatic)return fallback;
        int n=0,end=line.length();int[] starts=new int[10];
        while(end>0&&n<starts.length){
            int j=end;while(j>0&&Engine.letter(line.charAt(j-1)))j--;
            if(j==end)break;
            starts[starts.length-1-n++]=j;
            if(j<2||line.charAt(j-1)!=' ')break;
            end=j-1;
        }
        if(n<2)return fallback;
        int[] at=Arrays.copyOfRange(starts,starts.length-n,starts.length);
        int[] words=new int[n];
        for(int j=0;j<n;j++)
            words[j]=e.id(line.substring(at[j],j==n-1?line.length():at[j+1]-1).toLowerCase(Locale.ROOT).replace('’','\''));
        Phrases.Fix best=null;
        for(int j=n-2;j>=max(0,n-4);j--){
            Engine.Picks p=traces.get(at[j]);int cur=words[j],right=words[j+1];
            if(p==null||p.path==null||p.size==0||p.ids[0]!=cur||e.embed[right]==0||cur==0)continue;
            String before=e.word[cur];
            if(m.reserved(before)||protectedMeaning(before)||before.length()<2)continue;
            String orig=line.substring(at[j],at[j+1]-1);
            boolean initial=at[j]==0&&orig.substring(1).equals(before.substring(1));
            if(!initial&&!orig.equals(before))continue;
            float[] state=context(words,j);
            float start=predict(state,cur);
            float links=0;
            for(int q=j+1;q<n&&q<=j+3;q++)links+=m.scoreAt(words,q);
            Evidence ev=new Evidence(e,p,line.substring(0,at[j]),mode);
            float first=0,second=0,winRight=0,winGap=0,winPhysical=0;
            int choice=0;
            int count=p.size+(j==n-2?SHORT:0);
            for(int k=1;k<count;k++){
                int alt=k<p.size?p.ids[k]:incoming[e.embed[right]*SHORT+k-p.size];
                if(alt==0||alt==cur||e.embed[alt]==0||e.freq(alt,mode)==0)continue;
                if(k>=p.size&&p.rank(alt)>=0)continue;
                String other=e.word[alt];
                if(other.length()<2||protectedMeaning(other)||abs(other.length()-before.length())>3)continue;
                float phys=ev.physical(alt);
                if(phys< -8)continue;
                float diff=ev.gap(alt,phys);
                if(diff< -7)continue;
                float nn=predict(state,alt)-start;
                words[j]=alt;
                float rn=-links;
                for(int q=j+1;q<n&&q<=j+3;q++)rn+=m.scoreAt(words,q);
                words[j]=cur;
                float score=diff+.53f*nn+.42f*rn;
                if(score>first){
                    second=first;first=score;choice=alt;winRight=rn;winGap=diff;winPhysical=phys;
                }else if(score>second)second=score;
            }
            if(choice==0||first<1.6f||first-second<.85f||winRight<.75f)continue;
            Phrases.Fix fix=m.rule(line,at[j],at[j+1]-1,e.word[choice],false);
            fix.gain=first;fix.margin=first-second;
            fix.automatic=j>=n-3&&e.embed[cur]!=0&&p.rank(choice)>0&&winGap>=-1.6f&&winPhysical>=-2.0f
                &&first>=4.8f&&fix.margin>=3.3f&&winRight>=3.7f&&m.seen(choice)>100
                &&m.seen(cur)>40&&!m.reserved(e.word[choice]);
            if(best==null||fix.automatic&&!best.automatic||fix.automatic==best.automatic&&fix.margin>best.margin)best=fix;
        }
        return best!=null&&(best.automatic||fallback==null)?best:fallback;
    }
}
