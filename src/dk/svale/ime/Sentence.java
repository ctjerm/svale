package dk.svale.ime;

import java.io.*;
import java.util.*;
import static java.lang.Math.*;

/** Ranks the English lab's swipe alternatives against the same frozen sentence. */
final class Sentence {
    private static final int INPUTS=40;
    static final int CONTEXT_INPUTS=47;
    private final String[] vocabulary;
    // On the development holdout, re-reading about one word in five preserved every net gain.
    static final float REVIEW_GAP=5;
    private final Ranker initial,finalPass;
    private final float[] shortWeights;
    private final Meaning context;
    private final StrokeModel model;
    private final WordIndex lexicon;

    interface Assets { InputStream open(String name)throws IOException; }

    Sentence(Assets assets,Meaning first)throws IOException{
        context=new Meaning(first,assets.open("contextual"));
        vocabulary=contextVocabulary(context);
        model=readStroke(assets);
        try(DataInputStream d=stream(assets,"spellings")){
            lexicon=new WordIndex(d);
            if(d.read()!=-1)throw new IOException("Unexpected spelling data");
        }
        try(DataInputStream d=stream(assets,"sentence")){
            initial=readInitial(d);
            finalPass=readFinal(d);
            shortWeights=Meaning.read(d,ShortGesture.INPUTS);
            if(d.read()!=-1)throw new IOException("Unexpected sentence weights");
        }
    }

    static Ranker readFinal(DataInputStream d)throws IOException{
        return new Ranker(d,CONTEXT_INPUTS);
    }

    static String[] contextVocabulary(Meaning context){
        String[] vocabulary=new String[Meaning.V];
        // Subword fragments cannot serve as complete swipe alternatives.
        for(Map.Entry<String,Integer> entry:context.ids.entrySet()){
            String word=entry.getKey();
            if(word.length()>=2&&word.length()<=23&&lettersOnly(word))vocabulary[entry.getValue()]=word;
        }
        return vocabulary;
    }

    static boolean lettersOnly(String word){
        for(int i=0;i<word.length();i++)if(word.charAt(i)<'a'||word.charAt(i)>'z')return false;
        return true;
    }

    static Ranker readInitial(DataInputStream d)throws IOException{
        if(d.readInt()!=0x53565334)throw new IOException("Unknown sentence model");
        return new Ranker(d,INPUTS);
    }

    static StrokeModel readStroke(Assets assets)throws IOException{
        try(DataInputStream d=stream(assets,"stroke")){
            StrokeModel model=new StrokeModel(d);
            if(d.read()!=-1)throw new IOException("Unexpected stroke weights");
            return model;
        }
    }

    static DataInputStream stream(Assets assets,String name)throws IOException{
        return new DataInputStream(new BufferedInputStream(assets.open(name)));
    }

    static final class Swipe {
        final Engine.Picks choices;
        final Motion.Path alternate;
        final ShortGesture touch;
        final Engine.Layout layout;
        Swipe(Engine.Layout layout,Engine.Picks choices,Motion.Path alternate){
            this.layout=layout;
            this.choices=choices;
            this.alternate=alternate;
            touch=null;
        }
        Swipe(Engine.Layout layout,float[] x,float[] y,long[] time,int n){
            this.layout=layout;
            choices=new Engine.Picks(0);
            alternate=null;
            touch=new ShortGesture(layout,x,y,time,n);
        }
        Swipe(Engine e,Engine.Layout layout,Engine.Picks wide,String left){
            this.layout=layout;
            Recovery.Pool pool=e.recovery.pool(layout,wide,left,1,Recovery.CREDIT);
            choices=pool.top(Recovery.WEIGHT,e.personalize);
            alternate=pool.alternate;
            touch=null;
        }
    }

    static final class Candidate {
        final String word;
        final float first,second,shape,full,meaning,reader;
        final int frequency,length,rank,count;
        final boolean supported;

        Candidate(String text,Swipe swipe,Engine e,Meaning a,Meaning b,
                 float[] h,float[] k,StrokeModel.Result s,int count){
            word=text;
            this.count=count;
            int id=e.id(text);
            rank=swipe.choices.rank(id);
            frequency=id>0?e.freq(id,1):0;
            length=Motion.letters(text);
            first=(float)swipe.choices.path.score(text);
            second=(float)swipe.alternate.score(text);
            shape=(float)(s.gesture.score(text)-s.gestureBlank);
            full=(float)s.score(text);
            int token=a.id(text);
            supported=token>=0&&h!=null;
            meaning=supported?a.logit(h,token):0;
            reader=supported?b.logit(k,token):0;
        }

        // The small language readers, together, and the gesture must both
        // favor the proposed word over the current spelling.
        static boolean agree(float[] inputs){return inputs[6]+inputs[7]>0&&inputs[21]>0;}

        float[] inputs(Candidate top,Engine.Picks z,StrokeModel.Result s,float peak,float peakFull,boolean original,boolean isolated){
            int extra=length-top.length;
            float credit=Motion.strength(extra);
            boolean both=supported&&top.supported;
            float score=rank<0?-12:z.scores[rank]-z.scores[0];
            float geometry=rank<0?-12:z.geometry[rank]-z.geometry[0];
            float[] x={score/3,geometry/3,(first-top.first+credit)/6,(second-top.second+credit)/6,
                (frequency-top.frequency)/20f,extra,
                both?Motion.clip(meaning-top.meaning,-10,10)/4:0,
                both?Motion.clip(reader-top.reader,-10,10)/4:0,
                (frequency-80)/30f,length/6f,supported?1:0,rank==0?1:0,rank>=4?1:0,both?1:0,
                supported?(meaning-10)/5:0,supported?(reader-10)/5:0,
                (top.frequency-80)/30f,top.length/6f,top.supported?1:0,
                top.supported?(top.meaning-10)/5:0,top.supported?(top.reader-10)/5:0,
                (shape-top.shape)/5,(full-top.full)/5,shape/5,full/5,
                (shape-peak)/5,(full-peakFull)/5,peak/5,peakFull/5,
                word.equals(s.word)?1:0,rank<0?1:0,frequency==0?1:0,
                word.length()-length,word.contains("'")?1:0,length/(1+z.path.length),
                count/6f,(count-top.count)/6f,top.count/6f,original?1:0,isolated?1:0};
            for(int j=0;j<x.length;j++)x[j]=Motion.clip(x[j],-5,5);
            return x;
        }
    }

    Decision decide(String[] phrase,int which,Swipe swipe,Engine e,Meaning a,Meaning b){
        return evaluate(phrase,which,swipe,e,a,b,false);
    }

    // Training exports the full list and fits each stage using only its own inputs.
    Decision evaluate(String[] phrase,int which,Swipe swipe,Engine e,Meaning a,Meaning b,boolean training){
        if(swipe.touch!=null)return swipe.touch.decide(phrase,which,e,a,b,context,shortWeights);
        Engine.Picks z=swipe.choices;
        if(swipe.alternate==null||z.size==0)return new Decision(phrase[which],0,Collections.emptyMap());
        StrokeModel.Result s=model.read(z.path);
        Engine.Picks extra;
        synchronized(e.motion){
            try{extra=e.motion.search(s.gesture,1);}
            finally{e.motion.clearWork();}
        }
        Set<String> names=candidates(e,z,extra);
        int original=SpellingSearch.expand(names,s,lexicon);
        if(names.size()<2)return new Decision(phrase[which],0,Collections.emptyMap());
        boolean isolated=phrase.length==1;
        float[] h=isolated?null:a.masked(phrase,which);
        float[] k=h==null?null:b.masked(phrase,which);
        Features features=new Features(names,original,swipe,e,a,b,h,k,s,isolated,lexicon::frequency);
        Map<String,float[]> words=features.words;
        if(!training){
            Decision before=initial.choose(words);
            if(before.gap>=REVIEW_GAP)return before;
        }

        return refine(phrase,which,swipe,e,a,b,h,k,s,features,context,vocabulary,finalPass,lexicon::frequency);
    }

    static Decision refine(String[] phrase,int which,Swipe swipe,Engine e,Meaning a,Meaning b,
                           float[] h,float[] k,StrokeModel.Result s,Features features,Meaning context,
                           String[] vocabulary,Ranker finalPass,java.util.function.ToIntFunction<String> count){
        Map<String,float[]> words=features.words;
        boolean isolated=phrase.length==1;
        // A context suggestion must compete on the same recorded path as every other word.
        float[] state=isolated?null:context.masked(phrase,which,true);
        features.contextState=state;
        Engine.Picks leaders=new Engine.Picks(12);
        if(state!=null){
            for(int i=0;i<vocabulary.length;i++)
                if(vocabulary[i]!=null)leaders.add(i,context.logit(state,i));
        }
        int physical=words.size();
        for(int j=0;j<leaders.size;j++){
            String word=vocabulary[leaders.ids[j]];
            if(words.containsKey(word))continue;
            int frequency=count.applyAsInt(word);
            if(frequency<0)continue;
            Candidate row=new Candidate(word,swipe,e,a,b,h,k,s,frequency);
            words.put(word,row.inputs(features.top,swipe.choices,s,features.peak,features.peakFull,false,false));
        }
        addContext(context,words,phrase[which],state,leaders,physical);
        return finalPass.choose(words);
    }

    static Set<String> candidates(Engine e,Engine.Picks z,Engine.Picks extra){
        Set<String> names=new LinkedHashSet<>();
        for(int i=0;i<z.size;i++)if(z.scores[i]-z.scores[0]>=-9&&z.geometry[i]-z.geometry[0]>=-9)
            names.add(e.word[z.ids[i]]);
        for(int i=0;i<min(12,extra.size);i++)names.add(e.word[extra.ids[i]]);
        return names;
    }

    static final class Features {
        final Map<String,float[]> words=new LinkedHashMap<>();
        final Candidate top;
        final float[] firstState,secondState;
        float[] contextState;
        float peak=-Float.MAX_VALUE,peakFull=peak;
        Features(Set<String> names,int original,Swipe swipe,Engine e,Meaning a,Meaning b,
                 float[] h,float[] k,StrokeModel.Result s,boolean isolated,java.util.function.ToIntFunction<String> count){
            firstState=h;secondState=k;
            List<Candidate> options=new ArrayList<>(names.size());
            for(String name:names){
                Candidate row=new Candidate(name,swipe,e,a,b,h,k,s,count.applyAsInt(name));
                options.add(row);
                peak=max(peak,row.shape);
                peakFull=max(peakFull,row.full);
            }
            top=options.get(0);
            for(Candidate row:options)
                words.put(row.word,row.inputs(top,swipe.choices,s,peak,peakFull,words.size()<original,isolated));
        }
    }

    private static void addContext(Meaning context,Map<String,float[]> choices,String original,float[] state,Engine.Picks leaders,int physical){
        int first=context.id(original);
        boolean known=first>=0&&state!=null;
        float top=known?context.logit(state,first):0;
        int n=0;
        for(Map.Entry<String,float[]> entry:choices.entrySet()){
            float[] x=Arrays.copyOf(entry.getValue(),CONTEXT_INPUTS);
            int token=context.id(entry.getKey());
            int rank=leaders.rank(token);
            x[45]=-5;
            if(state!=null&&token>=0){
                float v=context.logit(state,token);
                x[40]=known?Motion.clip(v-top,-10,10)/4:0;
                x[41]=Motion.clip((v-10)/5,-5,5);
                x[45]=Motion.clip(v-leaders.scores[0],-16,0)/4;
            }
            x[42]=known?Motion.clip((top-10)/5,-5,5):0;
            x[43]=n++<physical?1:0;
            x[44]=rank>=0?1:0;
            x[46]=rank>=0?1f/(rank+1):0;
            entry.setValue(x);
        }
    }

    static final class Decision {
        final String word;
        final float gap;
        final Map<String,float[]> choices;
        Decision(String word,float gap,Map<String,float[]> choices){
            this.word=word;this.gap=gap;this.choices=choices;
        }
    }

    static final class Ranker {
        final Meaning.Linear hidden,output;
        final float[] weights;
        Ranker(DataInputStream d,int inputs)throws IOException{
            hidden=new Meaning.Linear(d,inputs,32);
            output=new Meaning.Linear(d,32,16);
            weights=Meaning.read(d,16);
        }
        float score(float[] x){
            float[] h=hidden.apply(x);
            for(int i=0;i<h.length;i++)h[i]=max(0,h[i]);
            float[] y=output.apply(h);
            float s=0;
            for(int i=0;i<y.length;i++)s+=weights[i]*max(0,y[i]);
            return s;
        }
        Decision choose(Map<String,float[]> choices){
            String word=null;
            float best=-Float.MAX_VALUE,runner=best;
            for(Map.Entry<String,float[]> choice:choices.entrySet()){
                float s=score(choice.getValue());
                if(s>best){runner=best;best=s;word=choice.getKey();}
                else runner=max(runner,s);
            }
            return new Decision(word,best-runner,choices);
        }
    }

    SingleLetter letter(Swipe swipe,String[] phrase,int which,String current,Meaning reader,boolean training){
        return SingleLetter.candidate(swipe,phrase,which,current,reader,context,training);
    }

    Decision[] review(String[] words,List<Swipe> swipes,Engine e,Meaning a,Meaning b){
        Decision[] results=new Decision[words.length];
        String[] neighbors=words.clone();
        int changed=0;
        for(int i=0;i<words.length;i++){
            Swipe swipe=swipes.get(i);
            Decision d=swipe==null?new Decision(words[i],0,Collections.emptyMap()):decide(words,i,swipe,e,a,b);
            results[i]=d;
            neighbors[i]=d.word;
            if(!d.word.equals(words[i]))changed++;
        }
        // Revisit only close calls with a changed neighbor. Keep the original anchor
        // and a fixed snapshot of the other predictions so decisions cannot cascade.
        for(int i=0;changed>0&&i<words.length;i++){
            Decision d=results[i];
            if(d.gap>=REVIEW_GAP||d.choices.isEmpty()||changed==1&&!d.word.equals(words[i]))continue;
            neighbors[i]=words[i];
            results[i]=decide(neighbors,i,swipes.get(i),e,a,b);
            neighbors[i]=d.word;
        }
        // The gesture decoder has no one-key paths. Compare its winner with a nearby
        // single letter using the original word context used to train this decision.
        for(int i=0;i<words.length;i++){
            Decision d=results[i];
            if(d.choices.isEmpty())continue;
            SingleLetter option=letter(swipes.get(i),words,i,d.word,b,false);
            if(option!=null)results[i]=option.compare(d);
        }
        return results;
    }

    String review(String history,List<Swipe> swipes,Engine e,Meaning a,Meaning b){
        String[] words=history.trim().split(" ");
        if(words.length!=swipes.size())return history;
        Decision[] result=review(words,swipes,e,a,b);
        for(int i=0;i<words.length;i++)words[i]=result[i].word;
        return String.join(" ",words)+" ";
    }
}
