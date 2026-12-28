package dk.svale.ime;
import java.util.*;

/** Experimental phrase comparison for the lab. Only receives candidate
 * scores, plus the preceding guesses that contributed to those scores.
 * This class has no access to the target phrase or to an Android editor.
 */
final class Joint {
    static final int WIDTH=32;
    static final class Path implements Comparable<Path>{
        final Path parent;
        final String word,history;
        final double score;
        Path(Path p,String w,double s){
            parent=p; word=w;
            score=p==null?0:p.score+s;
            history=p==null?"":p.history+w+" ";
        }
        public int compareTo(Path other){return Double.compare(other.score,score);}
        String ago(int h){Path p=this;while(h-->0)p=p.parent;return p.word;}
    }
    private List<Path> beam=Collections.singletonList(new Path(null,"",0));
    Path literal(String word){
        ArrayList<Path> next=new ArrayList<>(beam.size());
        for(Path h:beam)next.add(new Path(h,word,0));
        beam=next;
        return beam.get(0);
    }

    Path append(Engine e,Engine.Picks p,String previous){
        // Remove the first-pass language contribution before considering
        // alternative histories. The lab uses single-language layouts.
        int n=Math.min(10,p.size);
        float[] base=new float[n];
        Engine.Context old=previous.isEmpty()?null:e.new Context(previous);
        for(int j=0;j<n;j++)
            base[j]=p.scores[j]-(old==null?0:old.fit(p.ids[j]));
        ArrayList<Path> next=new ArrayList<>(beam.size()*Math.max(n,1));
        for(Path h:beam){
            Engine.Context ctx=e.new Context(h.history);
            if(n==0)next.add(new Path(h,"?",0));
            for(int j=0;j<n;j++)
                next.add(new Path(h,e.word[p.ids[j]],base[j]+ctx.fit(p.ids[j])));
        }
        Collections.sort(next);
        beam=new ArrayList<>(next.subList(0,Math.min(WIDTH,next.size())));
        return beam.get(0);
    }
}
