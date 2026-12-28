package dk.svale.ime;

import java.util.Arrays;
import java.util.Locale;

/** Read contiguous continuations from the existing sorted three- and four-word tables. */
final class Compose {
    private static final String OPEN=" a an the my your our their to of for at by and or very so with in on from that "+
        "en et og i med på for at til af fra min din mit dit ";
    private static final String NAMES=" tom mary john boston tom's mary's ";
    private static final int MASK=32767;
    // Counts use 12 units per doubling. Prefer a finished phrase on a close call.
    private static final int COMPLETE_BONUS=9;
    private static boolean open(String word){return OPEN.contains(" "+word+" ");}
    private static boolean eligible(Keyboard ime,int id){
        Engine e=Config.data;
        String word=e.word[id];
        return e.freq(id,ime.mode)>0&&!NAMES.contains(" "+word+" ")&&!ime.rules.skip("",word)&&
            !e.custom.containsKey(word);
    }

    private static int start(long[] keys,long key){
        int i=Arrays.binarySearch(keys,key);
        return i<0?~i:i;
    }

    static String suggest(Keyboard ime,String text){
        Phrases p=Config.phrases;
        if(p==null||p.e!=Config.data||!ime.personalField())return "";
        Engine e=p.e;
        String left=text.trim().toLowerCase(Locale.ROOT).replace('’','\'');
        String last=Engine.prefix(left);
        int current=e.embed[e.id(last)];
        if(current==0)return "";
        String before=left.substring(0,left.length()-last.length()).trim();
        int prior=e.embed[e.id(Engine.prefix(before))];
        int mode=ime.mode;
        if(mode==0)mode=e.new Context(text).language<0?2:1;
        int first=0,second=0;
        for(int n=prior==0?3:4;n>=3;n--){
            long prefix=(n==4?((long)prior<<15)|current:current)<<30;
            long[] keys=p.keys[n];
            int best=0;
            for(int j=start(keys,prefix);j<keys.length&&keys[j]>>>30==prefix>>>30;j++){
                int score=p.counts[n][j]&255;
                if(score<(n==4?38:54)||score+COMPLETE_BONUS<=best)continue;
                int a=(int)(keys[j]>>>15)&MASK,b=(int)keys[j]&MASK;
                if(a==b||a==current||a>=p.common.length||b>=p.common.length)continue;
                int x=p.common[a],y=p.common[b];
                if(x==0||y==0||e.freq(x,mode)==0||e.freq(y,mode)==0||!eligible(ime,x)||!eligible(ime,y))continue;
                if(!open(e.word[y]))score+=COMPLETE_BONUS;
                if(score>best){best=score;first=x;second=y;}
            }
            if(first!=0)break;
        }
        if(first==0)return "";
        int[] sequence={current,e.embed[first],e.embed[second],0,0,0};
        String a=ime.format(e.word[first],ime.shift,text);
        String b=ime.format(e.word[second],0,text+" "+a);
        String result=a+" "+b;
        if(result.length()>22)return "";
        // Extend only for a strongly supported continuation of the last three words.
        for(int n=3;n<sequence.length;n++){
            long prefix=((long)sequence[n-3]<<30)|((long)sequence[n-2]<<15)|sequence[n-1];
            float base=p.count(3,prefix);
            int best=0,next=0;
            for(int j=start(p.keys[4],prefix<<15);j<p.keys[4].length&&p.keys[4][j]>>>15==prefix;j++){
                int score=p.counts[4][j]&255,id=(int)p.keys[4][j]&MASK;
                if(score<=best||id>=p.common.length||p.common[id]==0)continue;
                best=score;next=p.common[id];
            }
            if(next==0||p.log[best]<base-(open(b.toLowerCase(Locale.ROOT))?1.35f:.55f)||
                e.freq(next,mode)==0||!eligible(ime,next))break;
            int id=e.embed[next];
            if(id==sequence[n-1]||id==sequence[n-2]||id==sequence[n-3])break;
            b=ime.format(e.word[next],0,text+" "+result);
            if(result.length()+1+b.length()>22)break;
            sequence[n]=id;result+=" "+b;
        }
        return result;
    }
}
