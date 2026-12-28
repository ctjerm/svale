package dk.svale.ime;

import java.util.*;
import static java.lang.Math.*;

/** The English lab receives one word per lift, including movements below the swipe threshold. */
final class ShortGesture {
    static final int INPUTS=26;
    // Keep the literal key on close calls. A tap can be a deliberate initial.
    private static final float MIN_LEAD=1.5f, RADIUS=1.2f;
    private final Engine.Layout layout;
    private final float x,y,u,v,duration;
    private final boolean moving;

    ShortGesture(Engine.Layout layout,float[] xs,float[] ys,long[] times,int n){
        this.layout=layout;
        x=xs[0];y=ys[0];u=xs[n-1];v=ys[n-1];
        duration=min(2,(times[n-1]-times[0])*.01f);
        moving=n>1;
    }

    private float distance(float px,float py,char key){
        int i=key-'a';
        return (float)hypot(px-layout.kx[i],(py-layout.ky[i])/1.32);
    }

    private Set<String> nearby(String original,Engine e,Meaning a){
        Set<String> words=new LinkedHashSet<>();
        words.add(original);
        if(distance(x,y,'a')<=RADIUS)words.add("a");
        if(distance(x,y,'i')<=RADIUS)words.add("i");
        for(String row:Engine.EN)for(int j=0;j<row.length();j++){
            char start=row.charAt(j);
            if(distance(x,y,start)>RADIUS)continue;
            for(String other:Engine.EN)for(int k=0;k<other.length();k++){
                String word=""+start+other.charAt(k);
                if(e.id(word)>0&&a.id(word)>=0)words.add(word);
            }
        }
        return words;
    }

    private static float language(float logit){
        return Motion.clip(logit/4,-4,6);
    }

    // These are also the exact inputs exported for the conditional logit fit.
    private float[] inputs(String word,String original,int which,int length,Engine e,float a,float b,float c){
        char first=word.charAt(0),last=word.charAt(word.length()-1);
        boolean valid=first!='?',literal=word.equals(original),single=word.length()==1;
        boolean commonSingle=word.equals("a")||word.equals("i");
        float start=valid?distance(x,y,first):RADIUS;
        float end=valid?distance(u,v,last):RADIUS;
        float shift=valid?min(3,distance(x,y,last)-end):0;
        end=min(3,end);
        float travel=min(1,(float)hypot(u-x,v-y));
        int id=e.id(word);
        float frequency=id>0?e.freq(id,1)/100f:0;
        float deviation=Motion.clip(frequency-.8f,-.8f,.8f);
        return new float[]{literal?1:0,first==original.charAt(0)?1:0,valid?1:0,single?1:0,commonSingle?1:0,
            start,start*start,end,shift,frequency,deviation*deviation,language(a),language(b),language(c),
            single&&moving?1:0,single?travel:0,single?duration:0,literal&&!valid?1:0,
            which==0&&commonSingle?1:0,which==length-1&&single?1:0,moving?end:0,shift*travel,
            single?c/6:0,single?start:0,valid&&start>.65f?1:0,single&&start>.65f?1:0};
    }

    Sentence.Decision decide(String[] phrase,int which,Engine e,Meaning a,Meaning b,Meaning context,float[] weights){
        String original=phrase[which];
        Sentence.Decision keep=new Sentence.Decision(original,0,Collections.emptyMap());
        if(phrase.length<2)return keep;
        Set<String> choices=nearby(original,e,a);
        if(choices.size()<2)return keep;
        float[] state=context.masked(phrase,which,true);
        if(state==null)return keep;
        float[] h=a.masked(phrase,which),k=b.masked(phrase,which);
        Map<String,float[]> rows=new LinkedHashMap<>();
        float best=-Float.MAX_VALUE,runner=best;
        String picked=original;
        for(String word:choices){
            int id=a.id(word);
            float[] features=inputs(word,original,which,phrase.length,e,
                id<0?0:a.logit(h,id),id<0?0:b.logit(k,id),id<0?0:context.logit(state,id));
            rows.put(word,features);
            float score=0;
            for(int j=0;j<INPUTS;j++)score+=weights[j]*features[j];
            if(score>best){runner=best;best=score;picked=word;}
            else runner=max(runner,score);
        }
        float lead=best-runner;
        return new Sentence.Decision(lead>MIN_LEAD?picked:original,lead,rows);
    }
}
