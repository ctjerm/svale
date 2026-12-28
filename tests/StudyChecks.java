package dk.svale.ime;
import java.util.*;
public final class StudyChecks extends Bench {
    static void require(boolean x){if(!x)throw new AssertionError();}
    public static void main(String[] args)throws Exception{
        load();
        Engine.Layout layout=e.new Layout(true);
        StudyData s=new StudyData();
        require(!s.done());
        for(String alt:new String[]{"youu","yoou","youuuu"})require(e.stretched(e.id("you"),e.id(alt),0));
        for(String pair:new String[]{"to too","of off","lose loose","god good","you young"}){
            String[] w=pair.split(" ");require(!e.stretched(e.id(w[0]),e.id(w[1]),0));
        }
        e.learned.put("youu",1);require(!e.stretched(e.id("you"),e.id("youu"),1));e.learned.clear();
        try{s.csv();throw new AssertionError();}catch(IllegalStateException expected){}
        for(int i=0;i<32;i++){
            String w=StudyData.PROMPTS[i];
            int a=Engine.LETTERS.indexOf(w.charAt(0)),b=Engine.LETTERS.indexOf(w.charAt(w.length()-1));
            require(a>=0&&b>=0);
            float[] x={layout.kx[a],layout.kx[b]},y={layout.ky[a],layout.ky[b]};
            s.add(x,y,new long[]{555550,555649},2);
            if(i==2){s.back();require(s.attempts.size()==2);s.add(x,y,new long[]{555550,555649},2);}
            x[0]=-10;require(s.attempts.get(i).x[0]>=0);
        }
        require(s.done());s.score(e,layout);
        System.out.printf("center gestures Refined %d Wide %d personal %d%n",s.baseHits,s.wideHits,s.personalHits);
        require(s.falseTaps==0&&s.missed==0&&s.taps==8&&s.words==8&&s.examples.size()==8);
        require(s.threshold2==StudyData.BASE&&s.calHits==s.baseHits&&s.baseHits>=6);
        require(e.personalPaths.isEmpty()&&e.motion.credit==0);
        String csv=s.csv();
        require(csv.split("\n").length==65&&!csv.contains("555550")&&!csv.contains("555649"));
        require(csv.startsWith("round,trial,task,target,sample,x_milli,y_milli,elapsed_ms\n1,1,tap,i,0,"));
        if(args.length>0)try(java.io.PrintWriter p=new java.io.PrintWriter(args[0])){p.print(csv);}
        float threshold=s.threshold2;
        String old=s.examples.keySet().toString();
        for(int i=16;i<32;i++)s.attempts.set(i,new StudyData.Attempt(StudyData.PROMPTS[i],new float[]{1,1},new float[]{1,1},new long[]{0,99},2));
        s.score(e,layout);
        require(s.missed==8&&s.baseHits==0&&s.threshold2==threshold&&s.examples.keySet().toString().equals(old));
        StudyData.Attempt t=new StudyData.Attempt("a",new float[]{1,1.5f},new float[]{1,1},new long[]{0,70},2);
        require(!t.swipe(StudyData.BASE)&&t.swipe(.45f*.45f));
        require(s.attempts.get(0).dt[1]==99);
        System.out.println("PASS: tap and swipe separation, frozen round, exported paths and elapsed times, independent scores and repeated-letter filter");
    }
}
