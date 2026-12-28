package dk.svale.ime;

import static java.lang.Math.*;

/** A one-letter word can move far enough to trigger the swipe decoder, whose CTC needs two keys. */
final class SingleLetter {
    // Regenerate from the development sessions with training/sentence/letters.py.
    private static final float[] WEIGHTS={
        1.58707941f,-2.98126745f,-1.2023772f,.476894259f,.836707354f,
        -.951969862f,-2.96638012f,.486397117f,1.1053586f,1.07546365f
    };
    final String word;
    final float[] inputs;

    private SingleLetter(String word,float[] inputs){this.word=word;this.inputs=inputs;}

    private static float distance(Motion.Path p,int i,Engine.Layout layout,int k){
        return (float)hypot(p.x[i]-layout.kx[k],(p.y[i]-layout.ky[k])/1.32);
    }

    private static float difference(Meaning reader,float[] state,int key,int original){
        float base=original<0?5:reader.logit(state,original);
        return Motion.clip(reader.logit(state,key)-base,-12,12)/4;
    }

    static SingleLetter candidate(Sentence.Swipe swipe,String[] phrase,int i,String current,
                                  Meaning reader,Meaning context,boolean training){
        if(phrase.length<2||current.length()<2||swipe==null||swipe.alternate==null)return null;
        Motion.Path p=swipe.choices.path;
        float da=distance(p,0,swipe.layout,0),di=distance(p,0,swipe.layout,'i'-'a');
        float start=min(da,di);
        if(start>1.2f)return null;
        String word=da<di?"a":"i";
        int key=word.charAt(0)-'a';
        int target=reader.id(word),old=reader.id(current);
        float[] h=reader.masked(phrase,i);
        if(h==null)return null;
        float small=difference(reader,h,target,old);
        // Call the larger reader only when the smaller one favors the single letter.
        if(!training&&small<=0)return null;
        float[] state=context.masked(phrase,i,true);
        if(state==null)return null;
        int last=Motion.T-1;
        float farthest=start;
        for(int j=1;j<=last;j++)farthest=max(farthest,distance(p,j,swipe.layout,key));
        float travel=(float)hypot(p.x[last]-p.x[0],p.y[last]-p.y[0]);
        return new SingleLetter(word,new float[]{1,start*start,min(4,farthest),min(2,p.elapsed[last]/400),
            min(3,(p.length-travel)/2),current.charAt(0)==word.charAt(0)?1:0,min(4,current.length())/2f,
            small,difference(context,state,target,old),Motion.clip(context.logit(state,target),0,30)/6});
    }

    Sentence.Decision compare(Sentence.Decision previous){
        float score=0;
        for(int j=0;j<inputs.length;j++)score+=WEIGHTS[j]*inputs[j];
        previous.choices.put(word,inputs);
        return score>.5f?new Sentence.Decision(word,score,previous.choices):previous;
    }
}
