package dk.svale.ime;

import java.io.*;
import java.util.*;

/** Causal first-pass reranker combining Motion.wide + FastStroke + Engine.Context. Pure Java. */
final class FirstRanker {
    static final int FEATURES=20;
    private static final float SKIP_GAP=4.5f;
    private static final float HIGH_MARGIN=3.2f,GREEDY_MARGIN=2.2f,CTC_GAP=3.5f,PRIOR_VETO=-1.0f;
    final int inDim,hidden;
    private final float[] w1,b1,w2;
    private final float b2;
    private final byte[] counts;

    static final class Outcome {
        final Engine.Picks picks;
        final int[] barOrder;
        final boolean swapped;
        Outcome(Engine.Picks picks,int[] barOrder,boolean swapped){
            this.picks=picks;this.barOrder=barOrder;this.swapped=swapped;
        }
    }

    FirstRanker(InputStream model,InputStream shortlist,int builtIn)throws IOException{
        try(DataInputStream d=new DataInputStream(new BufferedInputStream(model))){
            if(d.readInt()!=0x53565231)throw new IOException("Unknown FirstRanker format");
            inDim=d.readInt();hidden=d.readInt();
            if(inDim!=FEATURES||hidden<=0||hidden>128)throw new IOException("Invalid FirstRanker dimensions");
            w1=Meaning.read(d,inDim*hidden);
            b1=Meaning.read(d,hidden);
            w2=Meaning.read(d,hidden);
            b2=d.readFloat();
            if(d.read()!=-1)throw new IOException("Unexpected trailing FirstRanker data");
        }
        counts=new byte[builtIn];
        try(DataInputStream d=new DataInputStream(new BufferedInputStream(shortlist,65536))){
            if(d.readInt()!=0x53564C32||d.readInt()!=builtIn)throw new IOException("Unexpected English shortlist header");
            d.readFully(counts);
        }
    }

    private static float hswish(float v){return v<=-3f?0f:v>=3f?v:v*(v+3f)*(1f/6f);}

    float score(float[] x){
        float out=b2;
        for(int j=0;j<hidden;j++){
            float s=b1[j];
            for(int i=0;i<inDim;i++)s+=x[i]*w1[i*hidden+j];
            out+=hswish(s)*w2[j];
        }
        return out;
    }

    /** Run FastStroke on ambiguous wide English swipes; returns null when early-skipped. */
    Outcome rank(Engine e,Engine.Layout layout,FastStroke fast,Engine.Picks wide,
                 String left,String priorSpan,NextContext.State priorState){
        if(fast==null||wide==null||wide.size==0||wide.path==null||wide.geometry==null||
                wide.path.elapsed==null||wide.path.travel==null)return null;
        float wGap=wide.size>1?wide.scores[0]-wide.scores[1]:99f;
        if(wGap>SKIP_GAP&&e.freq(wide.ids[0],1)>=80)return null;

        StrokeModel.Result s=fast.read(wide.path);
        Engine.Picks raw=e.motion.searchWide(s.gesture,1);

        int greedyId=e.id(s.word);
        if(greedyId>=e.builtIn||e.freq(greedyId,1)==0)greedyId=0;
        int[] candIds=new int[28];
        int nc=0;
        for(int j=0;j<Math.min(16,wide.size);j++)candIds[nc++]=wide.ids[j];
        if(greedyId>0&&wide.rank(greedyId)<0&&nc<candIds.length)candIds[nc++]=greedyId;
        for(int j=0;j<Math.min(12,raw.size)&&nc<candIds.length;j++){
            int id=raw.ids[j];
            if(id>=e.builtIn||e.freq(id,1)==0)continue;
            boolean dup=false;
            for(int k=0;k<nc;k++)if(candIds[k]==id){dup=true;break;}
            if(!dup)candIds[nc++]=id;
        }
        if(nc<2)return null;

        float[] gSc=new float[nc],spSc=new float[nc];
        float maxG=-1e9f,maxSp=-1e9f;
        for(int j=0;j<nc;j++){
            String w=e.word[candIds[j]];
            gSc[j]=(float)(s.gesture.score(w)-s.gestureBlank);
            spSc[j]=(float)s.score(w);
            if(gSc[j]>maxG)maxG=gSc[j];
            if(spSc[j]>maxSp)maxSp=spSc[j];
        }
        Engine.Context ctx=e.new Context(left);
        Motion.Path path=wide.path;
        float wide0=wide.scores[0],geom0=wide.geometry[0];
        String w0=e.word[wide.ids[0]];
        double widePath0=path.score(w0)+Motion.strength(Motion.letters(w0));
        float[] feat=new float[FEATURES];
        float[] sc=new float[nc];
        for(int j=0;j<nc;j++){
            int id=candIds[j];
            String w=e.word[id];
            int wr=wide.rank(id),sr=raw.rank(id);
            int len=Motion.letters(w);
            int c0=Engine.LETTERS.indexOf(w.charAt(0)),c1=Engine.LETTERS.indexOf(w.charAt(w.length()-1));
            feat[0]=gSc[j]-maxG;
            feat[1]=spSc[j]-maxSp;
            feat[2]=gSc[j];
            feat[3]=spSc[j];
            feat[4]=wr>=0?wide.scores[wr]-wide0:-12f;
            feat[5]=wr>=0?wide.geometry[wr]-geom0:-12f;
            feat[6]=(float)(.5*(path.score(w)+Motion.strength(len)-widePath0));
            feat[7]=e.motion.prior(ctx,id,1);
            feat[8]=ctx.fit(id);
            feat[9]=(e.freq(id,1)-80f)/40f;
            feat[10]=(id<counts.length?counts[id]&255:0)/50f;
            feat[11]=len/8f;
            feat[12]=w.length()-len;
            feat[13]=c0>=0?Engine.dist(path.x[0]-layout.kx[c0],path.y[0]-layout.ky[c0]):3f;
            feat[14]=c1>=0?Engine.dist(path.x[Motion.T-1]-layout.kx[c1],path.y[Motion.T-1]-layout.ky[c1]):3f;
            feat[15]=wr==0?1f:0f;
            feat[16]=wr<0?1f:0f;
            feat[17]=w.equals(s.word)?1f:0f;
            feat[18]=sr>=0&&sr<5?(5-sr)/5f:0f;
            feat[19]=j>0&&SwipeRank.favors(layout,path,w0,w)?1f:0f;
            sc[j]=score(feat);
        }

        boolean hasPrior=priorState!=null&&priorState.h12!=null&&priorState.small!=null&&
            priorSpan!=null&&!priorSpan.isEmpty()&&NextContext.anchor(priorSpan).equals(priorState.anchor);
        int tok0=hasPrior?priorState.small.id(w0):-1;

        int best=0;
        float bestSc=sc[0];
        if(!LiveReview.protectedWord(e,w0)){
            for(int j=1;j<nc;j++){
                String cw=e.word[candIds[j]];
                if(LiveReview.protectedWord(e,cw))continue;
                if(SwipeRank.favors(layout,path,w0,cw))continue;
                float gap=sc[j]-sc[0];
                boolean strong=gap>HIGH_MARGIN||
                    gap>GREEDY_MARGIN&&cw.equals(s.word)&&gSc[j]-gSc[0]>CTC_GAP&&spSc[j]-spSc[0]>CTC_GAP;
                if(!strong||sc[j]<=bestSc)continue;
                if(tok0>=0){
                    int tk=priorState.small.id(cw);
                    if(tk>=0&&priorState.delta(tk,tok0,false)<PRIOR_VETO)continue;
                }
                best=j;bestSc=sc[j];
            }
        }

        Engine.Picks picks=wide;
        if(best!=0){
            int bestId=candIds[best];
            String cw=e.word[bestId];
            int origRk=wide.rank(bestId);
            int newCap=origRk>=0?wide.size:wide.size+1;
            Engine.Picks res=new Engine.Picks(newCap);
            res.path=path;res.geometry=new float[newCap];
            float winGeom=origRk>=0?wide.geometry[origRk]:(float)(.5*(path.score(cw)+Motion.strength(Motion.letters(cw))));
            res.add(bestId,wide.scores[0]);res.geometry[0]=winGeom;
            for(int i=0;i<wide.size;i++)if(wide.ids[i]!=bestId){
                res.geometry[res.size]=wide.geometry[i];
                res.add(wide.ids[i],wide.scores[i]);
            }
            picks=res;
        }

        Engine.Picks barPicks=new Engine.Picks(nc);
        barPicks.add(candIds[best],Float.POSITIVE_INFINITY);
        for(int j=0;j<nc;j++)if(j!=best)barPicks.add(candIds[j],sc[j]);
        return new Outcome(picks,Arrays.copyOf(barPicks.ids,barPicks.size),best!=0);
    }
}
