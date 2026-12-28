package dk.svale.ime;
import java.io.*;
import java.util.*;
import static dk.svale.ime.SecondRead.*;
public class SecondChecks extends Bench {
    static Map<Integer,Engine.Picks> traces=new LinkedHashMap<>();
    static String line="Do you know of it works";
    static int offset=line.indexOf("of");
    static final Set<Integer> shown=new HashSet<>();
    static Meaning lm;
    static ReviewInput input(){return ReviewInput.prepare(phrases,line,1,traces);}
    static Choice offer(){
        ReviewInput r=input();
        return select(SecondRead.rank(lm,r),r,shown,MARGIN,RELATIVE);
    }
    static void block(String rule){if(offer()!=null)throw new AssertionError(rule);}
    static void yes(){
        Choice c=offer();
        if(c==null||!c.word.equals("if")||c.position!=3)throw new AssertionError("if");
        Phrases.Fix f=phrases.rule(line,offset,offset+2,c.word,false);
        if(f.automatic||!f.text.equals("if it works"))throw new AssertionError("Changed suffix");
    }
    public static void main(String[] args)throws Exception{
        load();
        lm=new Meaning(file("meaning"),new FileInputStream("assets/pieces.txt"));
        int k=0;
        for(String word:line.toLowerCase(Locale.ROOT).split(" ")){
            Engine.Picks z=new Engine.Picks(2);
            z.add(e.id(word),0);z.path=new Motion.Path();z.geometry=new float[]{0,-.8f};
            if(word.equals("of"))z.add(e.id("if"),-.5f);
            traces.put(k,z);k+=word.length()+1;
        }
        yes();shown.add(offset);block("duplicate");shown.clear();
        Engine.Picks z=traces.get(offset);
        z.geometry[1]=-5;block("physical veto");z.geometry[1]=-.8f;
        z.scores[1]=-5;block("rank veto");z.scores[1]=-.5f;
        z.path=null;block("path missing");z.path=new Motion.Path();
        e.learned.put("of",1);block("learned original");e.learned.clear();
        e.custom.put("if","If");block("custom alternative");e.custom.clear();
        e.personalPaths.put("e.if",new float[28]);block("chosen path");e.personalPaths.clear();
        line="Do you know Of it works";block("proper name");
        line="Do you know or it works";block("stale text");
        line="Do you know of it works";
        int id=z.ids[1];z.ids[1]=e.id("no");
        if(input()!=null)throw new AssertionError("negation");
        z.ids[1]=id;
        if(ReviewInput.prepare(phrases,line,0,traces)!=null||ReviewInput.prepare(phrases,line,2,traces)!=null)
            throw new AssertionError("wrong language");
        yes();
        System.out.println("PASS: synthetic of/if ambiguity, tap-only suffix, duplicate suppression, path and score vetoes, personalized words, case, negation, stale text and language.");
    }
}
