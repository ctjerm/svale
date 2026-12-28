package dk.svale.ime;
import java.util.*;
import static java.lang.Math.*;

/** Sum the probability of different alignments that spell each key prefix. */
final class SpellingSearch {
    private static final float FLOOR=.0002f;
    private static final class Path {
        final String text;
        final int last;
        double blank,active;
        Path(String text){this.text=text;last=text.isEmpty()?-1:text.charAt(text.length()-1)-'a';}
        double mass(){return blank+active;}
    }
    private static void collect(float[] emissions,int stride,boolean repeat,WordIndex index,Set<String> out,int count){
        Path first=new Path("");
        first.blank=1;
        List<Path> kept=Collections.singletonList(first);
        Map<String,Path> next=new LinkedHashMap<>();
        for(int t=0;t<Motion.T;t++){
            int base=t*stride;
            float peak=0;
            for(int j=0;j<26;j++)peak=max(peak,emissions[base+j]);
            if(peak<FLOOR){
                for(Path p:kept){p.blank=p.mass();p.active=0;}
                continue;
            }
            float cutoff=max(1,peak)*FLOOR;
            next.clear();
            for(Path p:kept){
                Path here=next.computeIfAbsent(p.text,Path::new);
                double total=p.mass();
                here.blank+=total;
                // Repeated samples can belong to the same letter. A second copy in
                // the spelling must have a blank between the two runs.
                if(p.last>=0)here.active+=p.active*emissions[base+p.last];
                if(p.text.length()==23)continue;
                for(int j=0;j<26;j++){
                    float a=emissions[base+j];
                    if(a<cutoff)continue;
                    if(j==p.last&&(!repeat||p.blank==0))continue;
                    double from=j==p.last?p.blank:total;
                    if(from*a<1.e-7)continue;
                    String word=p.text+(char)('a'+j);
                    Path extended=next.computeIfAbsent(word,Path::new);
                    extended.active+=from*a;
                }
            }
            List<Path> sorted=new ArrayList<>(next.values());
            sorted.sort((a,b)->Double.compare(b.mass(),a.mass()));
            kept=sorted.subList(0,min(sorted.size(),count));
            double best=kept.get(0).mass();
            for(Path p:kept){p.blank/=best;p.active/=best;}
        }
        for(Path p:kept)index.matchKeys(p.text,out);
    }
    static void nearby(Set<String> names,StrokeModel.Result s,WordIndex lexicon){
        add(names,lexicon.alternatives(s.word),s,lexicon,8);
    }

    // The IME replaces exactly one word. Accept separators only between letters.
    static boolean word(String text){
        boolean letter=false;
        for(int i=0;i<text.length();i++){
            char c=text.charAt(i);
            if(c>='a'&&c<='z')letter=true;
            else if(letter&&(c=='-'||c=='\''))letter=false;
            else return false;
        }
        return letter;
    }

    static int compact(Set<String> names,Set<String> original,StrokeModel.Result s,WordIndex lexicon){
        nearby(names,s,lexicon);
        names.removeIf(w->!original.contains(w)&&!word(w));
        int front=names.size();
        Set<String> found=new LinkedHashSet<>();
        collect(s.gesture.emit,Motion.K,false,lexicon,found,16);
        collect(s.spelling,26,true,lexicon,found,12);
        found.removeIf(w->!word(w));
        add(names,found,s,lexicon,10);
        return front;
    }

    // Keep the original close spellings, then add dictionary matches from other paths.
    static int expand(Set<String> names,StrokeModel.Result s,WordIndex lexicon){
        nearby(names,s,lexicon);
        int original=names.size();
        Set<String> found=new LinkedHashSet<>();
        collect(s.gesture.emit,Motion.K,false,lexicon,found,96);
        collect(s.spelling,26,true,lexicon,found,64);
        add(names,found,s,lexicon,16);
        return original;
    }

    private static void add(Set<String> names,Set<String> found,StrokeModel.Result s,WordIndex lexicon,int limit){
        found.removeAll(names);
        List<String> more=new ArrayList<>(found);
        Engine.Picks likely=new Engine.Picks(limit);
        for(int i=0;i<more.size();i++){
            String word=more.get(i);
            float score=(float)(.45*(s.gesture.score(word)-s.gestureBlank)+.55*s.score(word));
            likely.add(i,score+.42f*lexicon.frequency(word));
        }
        for(int i=0;i<likely.size;i++)names.add(more.get(likely.ids[i]));
    }
}
