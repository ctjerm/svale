package dk.svale.ime;

import java.util.*;

public class MotionChecks extends Scenarios {
    static void require(boolean ok,String label){if(!ok)throw new AssertionError(label);}
    static String first(String w,String left){
        Engine.Picks p=perform(w,left,4,.03f);
        require(p.path!=null&&p.geometry.length==p.size,"lost geometry "+w);
        return e.word[p.ids[0]];
    }
    static void phrase(String prompt){
        String left="";
        for(String w:prompt.split(" ")){
            String hit=w.length()==1?w:first(w,left);
            require(w.equals(hit),mode+" / "+prompt+" / "+w+" -> "+hit);
            left+=hit+" ";
        }
    }
    public static void main(String[] args)throws Exception{
        Bench.load();e=Bench.e;m=Bench.phrases;
        for(int lang:new int[]{0,1,2}){
            mode=lang;layout=e.new Layout(mode==1);
            if(mode!=2){
                phrase("i don't know if it works");phrase("it would be more effective");
                phrase("the approximate swipe is also relevant to remember");
                Engine.Picks to=perform("to","",5,.02f),much=perform("much","to ",4,0f);
                Map<Integer,Engine.Picks> traces=new HashMap<>();traces.put(0,to);traces.put(3,much);
                Phrases.Fix fix=m.check("to much",layout,mode,traces);
                require(fix!=null&&fix.text.equals("too much"),"missing earlier-word revision");
                require(Math.abs(to.path.score("to")-to.path.score("too"))<1e-6,"double letter collapse");
                require(to.path.score("to")>to.path.score("elephant"),"shape separation");
                // Force the on-demand alignment path by taking the alternative off the list.
                Engine.Picks limited=new Engine.Picks(1);limited.add(to.ids[0],to.scores[0]);
                limited.path=to.path;limited.geometry=new float[]{to.geometry[0]};
                Review.Evidence ev=new Review.Evidence(e,limited,"",mode);
                require(Math.abs(ev.physical(e.id("too")))<1e-6,"out-of-beam alignment");
                require(ev.physical(e.id("elephant"))< -8,"rejected conflicting path");
                traces.put(0,perform("keyboard","",3,0));
                require(m.check("to much",layout,mode,traces)==null,"stale path mismatch");
                require(Review.protectedMeaning("never")&&Review.protectedMeaning("wouldn't"),"protected meaning");
                float[] poly=to.path.outline();require(poly.length==28&&Math.abs(Motion.similarity(poly,poly)-1)<1e-6,"shape compactness");
                Arrays.fill(poly,10f);require(Motion.similarity(to.path.outline(),poly)<.0001f,"unrelated profile");
                // Match a quantized example from a confirmed timed gesture.
                Engine.Picks baseline=perform("more","would it be ",5,.24f);
                int top=baseline.ids[0];
                String shapeKey=Motion.profileKey(layout,e.word[top]);
                float[] quantized=baseline.path.outline();
                for(int q=0;q<quantized.length;q++)quantized[q]=Math.round(quantized[q]*20)/20f;
                e.personalPaths.put(shapeKey,quantized);
                Engine.Picks repeat=perform("more","would it be ",5,.24f);
                require(repeat.scores[repeat.rank(top)]>baseline.scores[0]+1.4f,"profile not applied");
                if(baseline.size>1)require(Math.abs(repeat.scores[repeat.rank(baseline.ids[1])]-baseline.scores[1])<.0001f,"unrelated candidate changed");
                e.personalize=false;
                Engine.Picks privateResult=perform("more","would it be ",5,.24f);
                require(privateResult.ids[0]==top&&privateResult.scores[0]==baseline.scores[0],"personal boost in private mode");
                e.personalize=true;e.personalPaths.clear();
                require(perform("more","would it be ",5,.24f).scores[0]==baseline.scores[0],"profile reset");
                if(mode==1){
                    Joint trial=new Joint(); String left="",prompt="do you know if it works";
                    Joint.Path leader=null;
                    for(String w:prompt.split(" ")){
                        Engine.Picks motion=perform(w,left,4,0f);
                        leader=trial.append(e,motion,left);
                        left+=e.word[motion.ids[0]]+" ";
                    }
                    require(leader.history.trim().equals(prompt),"lab joint phrase");
                    Engine.Picks missing=new Engine.Picks(1);
                    require(trial.append(e,missing,left).word.equals("?"),"missing word in lab");
                }
            }else{
                phrase("jeg ved ikke om det virker");phrase("må jeg få en kop kaffe");
            }
        }
        Random rng=new Random(145);
        for(int i=0;i<150;i++){
            int n=2+rng.nextInt(160);
            float[] x=new float[n],y=x.clone();long[] t=new long[n];
            for(int j=0;j<n;j++){
                if(i%4!=0){x[j]=rng.nextFloat()*11;y[j]=rng.nextFloat()*3.96f;}
                t[j]=i%3==0?0:12*j;
            }
            Engine.Picks q=layout.swipe(x,y,t,n,"",mode);
            for(int j=0;j<q.size;j++)require(Float.isFinite(q.scores[j]),"non-finite scores");
        }
        System.out.println("PASS: timed English, Danish and combined paths, context, shortlist recovery, physical veto, joint search, profile boost, private-mode isolation, reset and 150 degenerate or noisy gestures.");
    }
}
