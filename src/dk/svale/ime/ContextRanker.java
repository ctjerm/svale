package dk.svale.ime;

import java.io.*;
import java.util.Arrays;
import java.util.function.ToIntFunction;
import static java.lang.Math.*;

/** Listwise reranker. The IME's single model worker owns the scratch arrays. */
final class ContextRanker implements ToIntFunction<ReviewOptions> {
    private static final int E=32,D=ReviewOptions.FEATURES-2;
    private final float previous,idle,bonus,mix;
    private final float[] center,scale,mean,inverse,unit;
    private final byte[] vectors=new byte[Meaning.V*E];
    private final Meaning.Linear sentence,project,encode,compare,output;
    private final float[] context=new float[ReviewOptions.STATE],latent=new float[E];
    private final float[] input=new float[D+7*E],hidden=new float[128],pair=new float[192],compared=new float[64];
    private final float[][] state=new float[ReviewOptions.LIMIT][64],result=new float[ReviewOptions.LIMIT][3];

    ContextRanker(DataInputStream d)throws IOException{
        if(d.readInt()!=0x53565233||d.readInt()!=ReviewOptions.FEATURES||
           d.readInt()!=ReviewOptions.LIMIT||d.readInt()!=E)throw new IOException("Unexpected English reviewer format");
        previous=d.readFloat();idle=d.readFloat();bonus=d.readFloat();mix=d.readFloat();
        if(!(previous>0&&idle>=previous&&bonus>=0&&mix>=0&&mix<=1))
            throw new IOException("Invalid English review thresholds");
        center=Meaning.read(d,D);
        scale=Meaning.read(d,D);
        mean=Meaning.read(d,ReviewOptions.STATE);
        inverse=Meaning.read(d,ReviewOptions.STATE);
        d.readFully(vectors);
        unit=Meaning.read(d,Meaning.V);
        sentence=new Meaning.Linear(d,context.length,E);
        project=new Meaning.Linear(d,input.length,128);
        encode=new Meaning.Linear(d,128,64);
        compare=new Meaning.Linear(d,pair.length,64);
        output=new Meaning.Linear(d,64,3);
        if(d.read()!=-1)throw new IOException("Unexpected English reviewer size");
    }

    private void token(int offset,int id){
        float s=unit[id];
        for(int j=0;j<E;j++)input[offset+j]=vectors[id*E+j]*s;
    }
    private static void relu(float[] x){
        for(int j=0;j<x.length;j++)x[j]=max(0,x[j]);
    }

    // Returns a candidate index. Slot zero leaves the current spelling intact.
    public int applyAsInt(ReviewOptions options){
        return choose(options.data,options.state,options.left,options.right,options.request.last(),options.fallback,options);
    }

    int choose(float[][] choices,float[] readings,int left,int right,boolean last,int fallback){
        return choose(choices,readings,left,right,last,fallback,null);
    }

    private int choose(float[][] choices,float[] readings,int left,int right,boolean last,int fallback,ReviewOptions options){
        // The training references omit apostrophes. Leave these decisions to
        // the compact reviewer instead of teaching the keyboard to strip them.
        if(choices[0][33]>0||choices[fallback][33]>0)return fallback;
        for(int j=0;j<context.length;j++)context[j]=Motion.clip((readings[j]-mean[j])*inverse[j],-5,5);
        sentence.apply(context,latent);
        for(int j=0;j<E;j++)input[D+5*E+j]=Motion.clip(latent[j],-4,4);
        token(D+E,left);
        token(D+2*E,right);
        Arrays.fill(pair,128,192,0);
        for(int i=0;i<choices.length;i++){
            float[] x=choices[i];
            for(int j=0;j<D;j++)input[j]=Motion.clip((x[j]-center[j])*scale[j],-5,5);
            int first=(int)x[D],lastPiece=(int)x[D+1];
            for(int j=0;j<E;j++){
                float word=(vectors[first*E+j]*unit[first]+vectors[lastPiece*E+j]*unit[lastPiece])*.5f;
                input[D+j]=word;
                input[D+3*E+j]=word*input[D+E+j];
                input[D+4*E+j]=word*input[D+2*E+j];
                input[D+6*E+j]=word*input[D+5*E+j];
            }
            project.apply(input,hidden);
            relu(hidden);
            encode.apply(hidden,state[i]);
            relu(state[i]);
            for(int j=0;j<64;j++)pair[128+j]=max(pair[128+j],state[i][j]);
        }
        // Compare each option with both KEEP and the strongest competing features.
        System.arraycopy(state[0],0,pair,64,64);
        int pick=1;
        for(int i=0;i<choices.length;i++){
            System.arraycopy(state[i],0,pair,0,64);
            compare.apply(pair,compared);
            relu(compared);
            output.apply(compared,result[i]);
            result[i][0]+=.9f*(4*choices[i][47]);
            if(i>1&&result[i][0]>result[pick][0])pick=i;
        }
        if(choices[pick][33]>0)return fallback;
        double best=result[pick][0],keep=result[0][0],other=result[0][1];
        double peak=max(other,max(keep,best));
        double sum=exp(other-peak);
        for(int i=0;i<choices.length;i++)sum+=exp(result[i][0]-peak);
        double harm=result[0][2];
        double logKeep=min(harm,0)-log1p(exp(-abs(harm)));
        double margin=mix*(best-keep)+(1-mix)*(best-peak-log(sum)-logKeep);
        double threshold=(last?idle:previous)-(pick==fallback?bonus:0);
        if(options!=null&&options.request.measure!=null)
            options.request.measure.set("student",options.words[pick],margin,threshold);
        if(options!=null&&margin<=threshold)
            options.request.suggestion=margin>0&&options.words[pick].length()>=2?options.words[pick]:null;
        return margin>threshold?pick:0;
    }
}
