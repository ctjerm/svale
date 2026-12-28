package dk.svale.ime;

import java.io.*;
import java.util.*;
import java.util.function.ToIntFunction;

/** One English swipe in its immediate context. Used only on the model worker. */
final class LiveReview {
    static final int PAUSE_MS=1850;
    static final int IDLE_MS=350;

    // Only accelerate an opening word. A later swipe already starts a previous-word
    // review on the same worker, and needs to leave room for that decision.
    enum Idle {
        DISABLED, STANDARD, NOT_OPENER, PROTECTED, COMMON, CLEAR_LEAD, RARE, CLOSE;
        int delay(){return this==RARE||this==CLOSE?0:IDLE_MS;}
    }
    static int idleDelay(Engine e,String span,Engine.Picks picks){return idle(e,span,picks).delay();}
    static Idle idle(Engine e,String span,Engine.Picks picks){
        if(picks==null||picks.size==0)return Idle.DISABLED;
        if(span.trim().indexOf(' ')>=0)return Idle.NOT_OPENER;
        int id=picks.ids[0];
        if(id>=e.builtIn||protectedWord(e,e.word[id]))return Idle.PROTECTED;
        int frequency=e.freq(id,1);
        if(frequency<=50)return Idle.RARE;
        if(frequency>=80)return Idle.COMMON;
        return picks.size>1&&picks.scores[0]-picks.scores[1]<=.5f?Idle.CLOSE:Idle.CLEAR_LEAD;
    }
    static final float MIN_LEAD=2f,IDLE_LEAD=2.5f,CAUTIOUS_LEAD=3.5f;
    // Measured separately on development swipes. Expanded candidates have
    // more ways to win by chance, especially before a following swipe.
    private static final float DEEP_LEAD=2.5f,DEEP_IDLE_LEAD=3.5f;
    private static final float EXPANDED_LEAD=4.25f;
    private static final int MAX_WORDS=8;
    private final Engine engine;
    private final Meaning first,second;
    private final StrokeModel stroke;
    private final Sentence.Ranker ranker,finalPass;
    private Meaning context;
    private ToIntFunction<ReviewOptions> selector;
    private WordIndex spellings;
    private String[] vocabulary;
    private final Motion motion;
    private final byte[] counts,extras;
    private final int[] offsets=new int[26*26+1];

    LiveReview(Engine e,Meaning a,Meaning b,Sentence.Assets files)throws IOException{
        engine=e;first=a;second=b;
        motion=new Motion(e,files.open("recovery"),new Motion.Trie(e.motion.trie));
        stroke=Sentence.readStroke(files);
        try(DataInputStream d=Sentence.stream(files,"sentence")){
            ranker=Sentence.readInitial(d);
            finalPass=Sentence.readFinal(d);
        }
        counts=new byte[e.builtIn];
        try(DataInputStream d=Sentence.stream(files,"shortlist")){
            if(d.readInt()!=0x53564C32||d.readInt()!=counts.length)throw new IOException("Unexpected English dictionary");
            d.readFully(counts);
            for(int i=1;i<offsets.length;i++){
                offsets[i]=d.readInt();
                if(offsets[i]<offsets[i-1]||offsets[i]>2000000)throw new IOException("Invalid English prefix "+i);
            }
            extras=new byte[offsets[offsets.length-1]];
            d.readFully(extras);
            if(d.read()!=-1)throw new IOException("Unexpected English shortlist size");
        }
    }

    void loadContext(Sentence.Assets files)throws IOException{
        loadContext(files,(Meaning)null);
    }

    void loadContext(Sentence.Assets files,Meaning preloaded)throws IOException{
        if(context!=null)return;
        // The compact reviewer remains usable if the optional weights cannot be read.
        loadContext(files,preloaded,null);
        try(DataInputStream d=Sentence.stream(files,"student")){
            selector=new ContextRanker(d);
        }
    }

    void loadContext(Sentence.Assets files,ToIntFunction<ReviewOptions> selector)throws IOException{
        loadContext(files,null,selector);
    }

    void loadContext(Sentence.Assets files,Meaning preloaded,ToIntFunction<ReviewOptions> selector)throws IOException{
        if(context!=null)return;
        Meaning loaded=preloaded!=null?preloaded:new Meaning(first,files.open("contextual"));
        try(DataInputStream d=Sentence.stream(files,"spellings")){
            spellings=new WordIndex(d,true);
        }
        vocabulary=Sentence.contextVocabulary(loaded);
        this.selector=selector;
        context=loaded;
    }

    Meaning context(){return context;}

    private int frequency(String word){
        int id=engine.id(word);
        if(id==0){
            int extra=spellings.frequency(word);
            return extra==0?-1:extra;
        }
        return id<counts.length&&engine.en[id]!=0?counts[id]:-1;
    }

    // First pass only. Compare the stroke's exact spelling in its two-letter bucket.
    int extraCount(String word){
        if(word.length()<2||word.length()>23)return 0;
        int bucket=(word.charAt(0)-'a')*26+word.charAt(1)-'a';
        for(int p=offsets[bucket];p<offsets[bucket+1];p+=2+extras[p+1]){
            if(extras[p+1]!=word.length()-2)continue;
            int j=2;
            while(j<word.length()&&extras[p+j]==word.charAt(j))j++;
            if(j==word.length())return extras[p];
        }
        return 0;
    }

    static boolean protectedWord(Engine e,String word){
        if(word==null||word.isEmpty())return false;
        String w=word.toLowerCase(Locale.ROOT);
        return Review.protectedMeaning(w)||(e.personalize&&(e.custom.containsKey(w)||e.learned.containsKey(w)
            ||e.personalPaths.containsKey("e."+w)));
    }

    // Optional per-request measurements. Scores from different stages have different units.
    static final class Measure {
        String stage,proposal;
        boolean contextUsed,endpointVeto;
        double margin=Double.NaN,threshold=Double.NaN;
        void set(String source,String word,double score,double cutoff){
            stage=source;proposal=word;margin=score;threshold=cutoff;
        }
    }

    static final class Request {
        Measure measure;
        boolean liveBudget;
        String suggestion;
        final String[] words;
        final int index,offset;
        final Engine.Picks picks;
        Request(String[] words,int index,int offset,Engine.Picks picks){
            this.words=words;this.index=index;this.offset=offset;this.picks=picks;
        }
        boolean last(){return index==words.length-1;}
    }

    // Only the editor thread may inspect user preferences and saved spellings.
    static Request prepare(Engine e,String span,Map<Integer,Engine.Picks> traces,boolean idle){
        int last=span.lastIndexOf(' ')+1;
        if(last>=span.length()||!traces.containsKey(last)||!idle&&last==0)return null;
        int end=idle?span.length():last-1;
        int offset=span.lastIndexOf(' ',end-1)+1;
        Engine.Picks p=traces.get(offset);
        if(p==null||p.path==null||p.path.elapsed==null||p.path.travel==null||
            p.geometry==null||p.size==0||p.ids[0]>=e.builtIn)return null;
        String old=span.substring(offset,end),word=e.word[p.ids[0]];
        if(word.length()<2||protectedWord(e,word)||!old.equals(word)&&
            !(offset==0&&old.equals(Character.toUpperCase(word.charAt(0))+word.substring(1))))return null;
        String[] parts=span.trim().toLowerCase(Locale.ROOT).split(" +");
        if(parts.length>MAX_WORDS)parts=Arrays.copyOfRange(parts,parts.length-MAX_WORDS,parts.length);
        return new Request(parts,parts.length-(idle?1:2),offset,p);
    }

    String decide(Request input,Engine.Layout layout){
        return decide(input,layout,false);
    }

    void warm(){
        Motion.Path p=new Motion.Path();
        p.sample(new float[]{4.5f,5.5f},new float[]{1.98f,1.98f},new long[]{0,60},2);
        stroke.read(p);
    }

    private void noteSuggestion(Request input,Sentence.Decision result,Engine.Picks extra,String old){
        if(result.word!=null&&!result.word.equals(old)&&result.word.length()>=2&&!protectedWord(engine,result.word)){
            input.suggestion=result.word;
            return;
        }
        if(result.gap<2f&&extra!=null&&extra.size>0){
            int id=extra.ids[0];
            String w=engine.word[id];
            if(!w.equals(old)&&w.length()>=2&&engine.freq(id,1)>=80&&!protectedWord(engine,w)){
                input.suggestion=w;
                return;
            }
        }
        input.suggestion=null;
    }

    String decide(Request input,Engine.Layout layout,boolean deep){
        input.suggestion=null;
        String word=proposal(input,layout,deep);
        if(word!=null&&input.liveBudget&&input.last()&&engine.freq(input.picks.ids[0],1)>=80&&
                SwipeRank.favors(layout,input.picks.path,input.words[input.index],word)){
            if(input.measure!=null){input.measure.endpointVeto=true;input.measure.proposal=word;}
            input.suggestion=word;
            return null;
        }
        return word;
    }

    private String proposal(Request input,Engine.Layout layout,boolean deep){
        Motion.Path path=input.picks.path,alt=new Motion.Path();
        alt.length=path.length;
        System.arraycopy(path.x,0,alt.x,0,Motion.T);
        System.arraycopy(path.y,0,alt.y,0,Motion.T);
        StrokeModel.Result s=stroke.read(path);
        Engine.Picks extra;
        try{
            motion.encode(layout,alt);
            extra=motion.search(s.gesture,1,engine.builtIn);
        }finally{motion.clearWork();}
        Set<String> names=Sentence.candidates(engine,input.picks,extra);
        names.removeIf(w->engine.id(w)>=engine.builtIn);
        int spelled=engine.id(s.word);
        int count=spelled==0?extraCount(s.word):0;
        if(count>0||spelled>0&&spelled<engine.builtIn&&engine.en[spelled]!=0)names.add(s.word);
        if(names.size()<2)return null;
        boolean isolated=input.words.length==1;
        float[] h=isolated?null:first.masked(input.words,input.index);
        if(h==null&&!isolated)return null;
        float[] k=isolated?null:second.masked(input.words,input.index);
        Sentence.Swipe swipe=new Sentence.Swipe(layout,input.picks,alt);
        Sentence.Features features=new Sentence.Features(names,names.size(),swipe,engine,
            first,second,h,k,s,isolated,w->w.equals(s.word)&&count>0?count:counts[engine.id(w)]);
        Sentence.Decision result=ranker.choose(features.words);
        String old=input.words[input.index];
        if(input.measure!=null)input.measure.set("first_gap",result.word,result.gap,Double.NaN);
        noteSuggestion(input,result,extra,old);
        String trusted=confident(input,features,result,old);
        if(!deep||context==null)return trusted;
        // A confident first pass can miss a spelling outside its shortlist. Keep
        // its answer as the fallback when the larger review is inconclusive.
        if(result.gap>=Sentence.REVIEW_GAP&&s.word.equals(old))return trusted;
        int front=SpellingSearch.compact(names,features.words.keySet(),s,spellings);
        if(names.size()!=features.words.size()){
            features=new Sentence.Features(names,front,swipe,engine,first,second,h,k,s,isolated,this::frequency);
            result=ranker.choose(features.words);
            noteSuggestion(input,result,extra,old);
            if(result.gap>=Sentence.REVIEW_GAP||isolated){
                String base=result.gap<EXPANDED_LEAD||result.word.length()<2?trusted:
                    old.equals(result.word)?null:result.word;
                if(input.measure!=null&&(trusted==null||!trusted.equals(base)))
                    input.measure.set("expanded_gap",result.word,result.gap,EXPANDED_LEAD);
                return select(input,layout,features,result,ranker,trusted,base);
            }
        }else if(isolated||result.gap>=Sentence.REVIEW_GAP)
            return select(input,layout,features,result,ranker,trusted,trusted);
        // Keep the worker free for the next swipe. A pause can use the compact
        // decision, but only a following word justifies the eight-layer pass.
        if(input.liveBudget){
            if(input.last())return trusted;
            if(trusted==null&&result.word.equals(old)&&s.word.equals(old)
                &&features.top.supported&&features.top.frequency>=80&&result.gap>=3.5f){
                if(input.measure!=null)input.measure.set("early_keep",old,result.gap,3.5f);
                return null;
            }
        }
        if(input.measure!=null)input.measure.contextUsed=true;
        Sentence.Decision refined=Sentence.refine(input.words,input.index,swipe,engine,first,second,h,k,s,
            features,context,vocabulary,finalPass,this::frequency);
        input.suggestion=refined.word!=null&&!refined.word.equals(old)&&refined.word.length()>=2&&
            !protectedWord(engine,refined.word)?refined.word:null;
        return select(input,layout,features,refined,finalPass,trusted,fallback(input,refined,trusted));
    }

    private String select(Request input,Engine.Layout layout,Sentence.Features features,Sentence.Decision result,
                          Sentence.Ranker scorer,String trusted,String base){
        if(selector==null||scorer==ranker&&base==null)return base;
        ReviewOptions options=new ReviewOptions(input,layout,first,result,scorer,trusted,base);
        if(options.words.length<2)return base;
        options.language(first,second,context,features);
        int pick=selector.applyAsInt(options);
        return pick==0?null:options.words[pick];
    }

    private String fallback(Request input,Sentence.Decision refined,String trusted){
        if(input.measure!=null&&trusted==null)
            input.measure.set("context_gap",refined.word,refined.gap,Double.NaN);
        if(refined.word.length()<2||refined.gap<.25f)return trusted;
        String old=input.words[input.index];
        boolean keep=refined.word.equals(old);
        if(keep&&trusted==null)return null;
        float margin=finalPass.score(refined.choices.get(refined.word))-finalPass.score(refined.choices.get(keep?trusted:old));
        float lead=input.last()?DEEP_IDLE_LEAD:DEEP_LEAD;
        if(input.measure!=null&&(trusted==null||margin>lead))
            input.measure.set("context",refined.word,margin,lead);
        if(margin<=lead)return trusted;
        return keep?null:refined.word;
    }

    private String confident(Request input,Sentence.Features features,Sentence.Decision result,String old){
        if(result.word.equals(old)||result.word.length()<2||result.gap<.25f)return null;
        // The risk of spoiling the text depends on the lead over the current
        // spelling even when two other spellings are close to each other.
        float[] winner=features.words.get(result.word);
        float gain=ranker.score(winner)-ranker.score(features.words.get(old));
        float lead=input.last()?IDLE_LEAD:MIN_LEAD;
        // With no following word, require stronger evidence if either the
        // context readers or the stroke disagree. Be as strict for extra words.
        if(engine.id(result.word)==0||input.last()&&!Sentence.Candidate.agree(winner))
            lead=CAUTIOUS_LEAD;
        if(input.measure!=null)input.measure.set("first",result.word,gain,lead);
        return gain>lead?result.word:null;
    }
}
