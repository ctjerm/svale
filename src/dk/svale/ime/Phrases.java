package dk.svale.ime;

import java.io.*;
import java.util.*;
import static java.lang.Math.*;

/** Local bilingual n-gram evidence for sequences of completed words. */
final class Phrases {
    final int[] freq;
    Review review;
    final long[][] keys=new long[5][];
    final byte[][] counts=new byte[5][];
    final int[] common;
    final Engine e;
    final float[] log=new float[256];
    Phrases(Engine e,InputStream in)throws IOException{
        this.e=e;
        try(DataInputStream d=new DataInputStream(new BufferedInputStream(in,65536))){
            freq=new int[1+d.readInt()];
            for(int i=0;i<freq.length;i++)freq[i]=d.readInt();
            for(int n=2;n<=4;n++){
                int length=d.readInt();keys[n]=new long[length];counts[n]=new byte[length];
                // Bulk conversion avoids a virtual read for every byte of the index.
                byte[] tmp=new byte[65536];
                for(int i=0;i<length;){
                    int size=min(tmp.length/8,length-i);d.readFully(tmp,0,8*size);
                    java.nio.ByteBuffer.wrap(tmp).asLongBuffer().get(keys[n],i,size);i+=size;
                }
                d.readFully(counts[n]);
            }
        }
        for(int i=0;i<256;i++)log[i]=(float)log1p(pow(2,i/12.0));log[0]=0;
        common=new int[3501];
        for(int i=1;i<e.builtIn;i++)if(e.embed[i]>0&&e.embed[i]<common.length)common[e.embed[i]]=i;
    }
    int seen(int id){return freq[e.embed[id]];}
    float count(int n,long key){
        int i=Arrays.binarySearch(keys[n],key);
        return i<0?0:log[counts[n][i]&255];
    }
    // Evidence gained when a new word closes a bigram, trigram, or four-word phrase.
    float link(int a,int b,int c,int d){
        int w=e.embed[d],v=e.embed[c],u=e.embed[b],t=e.embed[a];
        if(v==0||w==0)return 0;
        long key=((long)v<<15)|w;
        float p=count(2,key);
        if(p==0)return 0;
        float result=min(4.6f,p*.68f);
        if(u>0){
            key|=(long)u<<30;
            float three=count(3,key);
            result+=min(3.9f,three*.73f);
            if(t>0&&three>0)result+=min(3.2f,count(4,key|((long)t<<45))*.68f);
        }
        return result;
    }
    static final class Fix {
        String text,oldLabel,newLabel;
        int offset,changed;
        boolean automatic;
        float gain,margin;
        public String toString(){return String.format(Locale.ROOT,"%s -> %s  %.1f / %.1f %s",oldLabel,newLabel,gain,margin,automatic?"auto":"ask");}
    }
    static class Path {
        int[] words;
        float value;
        int edits;
        Path(int[] w){words=w;}
    }
    static boolean in(String list,String w){return list.contains(" "+w+" ");}
    static final String[] GROUPS={
        " to too two "," then than them "," it if id its it's "," of if off "," your you're "," there their they're ",
        " were we're where "," its it's "," from form "," through though thought "," loose lose "," here hear ",
        " weather whether "," know no now "," for four "," affect effect "," our are "," write right "," break brake ",
        " who's whose "," by buy "," is if it "," he be "," has had "," was way "," took tool toll "," me my ",
        " det de den "," og at "," er et en "," har her "," får for "," sin sit sine "," vil vi "," til tip "
    };
    static boolean related(String w,String alt){
        for(String g:GROUPS)if(in(g,w)&&in(g,alt))return true;
        return false;
    }
    static float shape(Engine.Layout l,int orig,int alt){
        if(orig==0||alt==0||l.length[orig]==0||l.length[alt]==0)return 99;
        int a=l.offset(orig),b=l.offset(alt);
        float start=Engine.sq(l.curve[a]-l.curve[b])+Engine.sq(l.curve[a+1]-l.curve[b+1]);
        if(start>440)return 99;
        int j=(Engine.N-1)*2;
        float end=Engine.sq(l.curve[a+j]-l.curve[b+j])+Engine.sq(l.curve[a+j+1]-l.curve[b+j+1]);
        if(end>830)return 99;
        float sum=0;
        for(int k=0;k<j;k+=6)sum+=Engine.sq(l.curve[a+k]-l.curve[b+k])+Engine.sq(l.curve[a+k+1]-l.curve[b+k+1]);
        return (.36f*start+.22f*end+sum*.085f)/144;
    }
    boolean protectedWord(String text,String lower){
        return e.custom.containsKey(lower)||e.learned.containsKey(lower)||
            !text.equals(lower)&&!text.equals("I")||lower.length()<2||!lower.matches("[a-zæøå']+");
    }
    Engine.Picks options(int id,Engine.Layout l,int mode,Engine.Picks actual){
        String w=e.word[id];
        Engine.Picks p=new Engine.Picks(24);p.add(id,0);
        if(id==0)return p;
        for(String group:GROUPS)if(in(group,w)){
            for(String s:group.trim().split(" ")){
                int x=e.id(s);if(x==id||e.freq(x,mode)==0)continue;
                offer(p,x,-2.35f);
            }
        }
        if(actual!=null)for(int j=1;j<actual.size;j++){
            int x=actual.ids[j];float gap=actual.scores[0]-actual.scores[j];
            if(gap<=6&&e.freq(x,mode)>0)offer(p,x,-1.62f-gap*.54f);
        }
        if(seen(id)<1000||e.freq(id,mode)<82){
            for(int x:common){
                if(x==0||x==id||e.freq(x,mode)==0||abs(w.length()-e.word[x].length())>2)continue;
                float distance=shape(l,id,x);
                if(distance>5.1f)continue;
                float penalty=3.0f+distance*.78f+min(1.7f,e.embed[x]*.003f);
                offer(p,x,-penalty);
            }
        }
        return p;
    }
    static void offer(Engine.Picks p,int id,float score){
        for(int i=0;i<p.size;i++)if(p.ids[i]==id){p.scores[i]=max(p.scores[i],score);return;}
        p.add(id,score);
    }
    float scoreAt(int[] w,int i){
        return link(i<3?0:w[i-3],i<2?0:w[i-2],i<1?0:w[i-1],w[i]);
    }
    static void insert(Path[] list,Path p){
        int j=list.length-1;
        if(list[j]!=null&&list[j].value>=p.value)return;
        while(j>0&&(list[j-1]==null||list[j-1].value<p.value)){list[j]=list[j-1];j--;}
        list[j]=p;
    }
    // Agreement and function-word constraints where frequency alone is misleading.
    static final String SINGULAR=" doesn't isn't hasn't wasn't seems appears looks sounds feels works makes goes needs takes ";
    static final String REPORT=" think believe guess hope feel assume suspect reckon ";
    static final String VERBS=" change correct replace update support recognize fix detect predict check show read find remove save send add handle keep include use give process store understand remember learn follow ";
    static final String OBJECT=" my his your our their these those every each any all more other old new previous recent past future common wrong multiple different ";
    static String singular(String v){
        if(v.endsWith("x")||v.endsWith("ch")||v.endsWith("ss"))return v+"es";
        return v+"s";
    }
    Fix rule(String line,int a,int b,String value,boolean auto){
        Fix x=new Fix();x.offset=a;x.oldLabel=line.substring(a,b);
        if(Character.isUpperCase(x.oldLabel.charAt(0)))value=Character.toUpperCase(value.charAt(0))+value.substring(1);
        x.newLabel=value;x.text=value+line.substring(b);x.changed=1;x.automatic=auto;
        return x;
    }
    boolean reserved(String s){return e.custom.containsKey(s)||e.learned.containsKey(s);}
    Fix grammar(String line,int[] at,String[] raw,int mode){
        int n=raw.length;
        if(mode==2||n<2)return null;
        String[] w=new String[n];
        for(int j=0;j<n;j++)w[j]=raw[j].toLowerCase(Locale.ROOT).replace('’','\'');
        for(int i=n-2;i>=max(0,n-5);i--){
            String a=w[i],b=w[i+1],prior=i>0?w[i-1]:"";
            if(reserved(a)||!raw[i].equals(a)&&at[i]!=0||raw[i].equals(a.toUpperCase(Locale.ROOT)))continue;
            if(a.equals("to")&&in(" much many soon late early far long often expensive difficult easy hard fast slow young ",b)&&
                !in(" according compared related next due back lead leads leading close access used listen refer refers thanks return returned ",prior))
                return rule(line,at[i],at[i+1]-1,"too",true);
            if(a.equals("your")&&in(" welcome wrong late early ready going doing ",b)&&
               (i==0||in(" think guess know glad sure ",prior)))return rule(line,at[i],at[i+1]-1,"you're",true);
            if(in(" if uf id ",a)&&in(SINGULAR,b)&&(!a.equals("id")||in(" when that because think why what how and but ",prior)))
                return rule(line,at[i],at[i+1]-1,"it",true);
            if(in(" id uf ",a)&&in(" know see check wonder ask sure tell decide find remember ",prior)&&
               in(" i you it he she they we this that there ",b))return rule(line,at[i],at[i+1]-1,"if",true);
            if(in(REPORT,prior)&&in(" if it uf ",a)&&in(VERBS,b)&&!reserved(b)&&raw[i+1].equals(b)){
                if(i+2<n&&in(OBJECT,w[i+2]))return rule(line,at[i],at[i+2]-1,"it "+singular(b),true);
            }
        }
        return null;
    }
    /** The caller supplies only the uninterrupted span entered here. The newest word supplies right context. */
    Fix check(String line,Engine.Layout layout,int mode,Map<Integer,Engine.Picks> traces){
        Fix original=sequence(line,layout,mode,traces);
        if(review==null||traces==null||traces.isEmpty())return original;
        return review.decide(line,mode,traces,original);
    }
    Fix sequence(String line,Engine.Layout layout,int mode,Map<Integer,Engine.Picks> traces){
        int end=line.length();if(end==0||end>160)return null;

        int comma=line.lastIndexOf(", ");
        if(mode!=2&&comma>0&&line.indexOf(' ',comma+2)<0){
            String pronoun=Engine.prefix(line.substring(0,comma)).toLowerCase(Locale.ROOT);
            String next=line.substring(comma+2).toLowerCase(Locale.ROOT).replace('’','\'');
            if(!reserved(pronoun)&&in(" i you we they he she it ",pronoun)&&in(" don't doesn't didn't won't haven't hasn't can't couldn't wouldn't ",next))
                return rule(line,comma-pronoun.length(),line.length(),pronoun+" "+next,true);
        }
        int[] offsets=new int[8];int from=8;
        while(from>0&&end>0){
            int pos=end;
            while(pos>0&&Engine.letter(line.charAt(pos-1)))pos--;
            if(pos==end)break;
            offsets[--from]=pos;
            if(pos<=1||line.charAt(pos-1)!=' ')break;
            end=pos-1;
        }
        int n=8-from;if(n<2)return null;
        int[] orig=new int[n],at=new int[n];
        String[] parts=new String[n];
        for(int i=0;i<n;i++){
            int pos=offsets[i+from];at[i]=pos;
            parts[i]=line.substring(pos,i==n-1?line.length():offsets[i+from+1]-1);
            orig[i]=e.id(parts[i].toLowerCase(Locale.ROOT).replace('’','\''));
        }
        Fix grammar=grammar(line,at,parts,mode);
        if(grammar!=null)return grammar;
        if(orig[n-1]==0)return null;
        Path[] live=new Path[28];live[0]=new Path(orig);
        float[] base=new float[n];
        for(int i=0;i<n;i++)base[i]=scoreAt(orig,i);
        for(int i=max(0,n-5);i<n;i++){
            int old=orig[i];String lower=e.word[old];
            boolean initial=at[i]==0&&parts[i].length()>1&&old>0&&parts[i].substring(1).equals(lower.substring(1));
            Engine.Picks choices=null;
            if(i<n-1&&old>0&&e.freq(old,mode)>0&&!protectedWord(initial?lower:parts[i],lower)){
                choices=options(old,layout,mode,traces==null?null:traces.get(at[i]));
            }
            Path[] next=new Path[28];
            for(Path path:live){
                if(path==null)break;
                for(int j=0;j<(choices==null?1:choices.size);j++){
                    if(j!=0&&path.edits>=3)break;
                    int x=j==0?old:choices.ids[j];
                    Path p=new Path(path.words.clone());p.words[i]=x;
                    p.edits=path.edits+(j>0?1:0);
                    p.value=path.value+scoreAt(p.words,i)-base[i];
                    if(j>0){
                        p.value+=choices.scores[j];
                        p.value+=max(-1f,min(.55f,(e.freq(x,mode)-e.freq(old,mode))*.015f));
                        if(mode==0&&i>0&&e.freq(p.words[i-1],1)>e.freq(p.words[i-1],2)+28&&e.freq(x,1)==0)p.value-=3;
                    }
                    insert(next,p);
                }
            }
            live=next;
        }
        Path best=live[0];
        if(best.edits==0||best.value<.85f)return null;
        int first=n,last=0;
        for(int i=0;i<n;i++)if(best.words[i]!=orig[i]){first=min(first,i);last=i;}
        float right=0;
        for(int i=last+1;i<n;i++)right+=scoreAt(best.words,i)-base[i];
        if(right<.6f)return null;
        Fix result=new Fix();result.offset=at[first];result.changed=best.edits;
        result.gain=best.value;result.margin=best.value-(live[1]==null?0:live[1].value);
        StringBuilder text=new StringBuilder();int labelEnd=last;
        for(int i=first;i<n;i++){
            if(i!=first)text.append(' ');
            if(orig[i]==best.words[i])text.append(parts[i]);
            else{
                String w=e.word[best.words[i]];
                if(Character.isUpperCase(parts[i].charAt(0)))w=Character.toUpperCase(w.charAt(0))+w.substring(1);
                text.append(w);
            }
            if(i==labelEnd)result.newLabel=text.toString();
        }
        result.text=text.toString();result.oldLabel=line.substring(at[first],at[last+1]-1);
        boolean family=related(e.word[orig[first]],e.word[best.words[first]]);
        Engine.Picks real=traces==null?null:traces.get(at[first]);
        boolean near=false;
        if(real!=null)for(int j=1;j<real.size;j++)
            if(real.ids[j]==best.words[first]&&real.scores[0]-real.scores[j]<1.65f)near=true;
        boolean cluster=best.edits>=2&&result.margin>4&&best.value>14&&right>=3;
        for(int i=first;i<=last;i++)if(orig[i]!=best.words[i]&&(base[i]>1||seen(orig[i])>450))cluster=false;
        if(best.edits>1&&!cluster&&(best.value<12||result.margin<3))return null;
        if(!family&&!near&&!cluster&&(best.edits==1||best.value<9))return null;
        if(!family&&!cluster&&result.margin<1.6f)return null;
        result.automatic=cluster||best.edits==1&&result.margin>=1.55f&&best.value>=2.1f&&right>=1.5f&&
            (family||near&&abs(e.word[orig[first]].length()-e.word[best.words[first]].length())<=1&&best.value>5f&&base[first+1]==0&&shape(layout,orig[first],best.words[first])<.9f);
        if(best.edits==1&&e.word[orig[first]].equals("if")&&e.word[best.words[first]].equals("it's"))result.automatic=false;
        return result;
    }
}
