package dk.svale.ime;

import java.io.*;
import java.nio.*;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CancellationException;

/** Greedy OPUS-MT encoder/decoder. A single background job owns this read-only mapping. */
final class Marian {
    private static final int WIDTH=512,HIDDEN=2048,LAYERS=6,HEAD=64,STEPS=96;
    private static final float SCALE=(float)Math.sqrt(WIDTH);
    private final ByteBuffer data;
    private final byte[] tile=new byte[32768];
    private final Matrix embedding;
    private final float[] positions;
    private final Layer[] encoder=new Layer[LAYERS],decoder=new Layer[LAYERS];
    final TranslationVocabulary vocabulary;

    Marian(File pack,String direction)throws IOException{
        try(FileInputStream in=new FileInputStream(pack)){
            FileChannel channel=in.getChannel();
            data=channel.map(FileChannel.MapMode.READ_ONLY,0,channel.size());
        }
        byte[] tag=new byte[13];data.get(tag);
        if(!new String(tag,StandardCharsets.US_ASCII).equals("SVMT0001"+direction))
            throw new IOException("Incorrect translation pack header");
        int notice=data.getInt();data.position(data.position()+notice);
        vocabulary=new TranslationVocabulary(data);
        positions=read(STEPS*WIDTH);
        embedding=new Matrix(WIDTH,TranslationVocabulary.SIZE);
        for(int i=0;i<LAYERS;i++)encoder[i]=new Layer(false);
        for(int i=0;i<LAYERS;i++)decoder[i]=new Layer(true);
        if(data.hasRemaining())throw new IOException("Unexpected translation pack length");
    }

    private float[] read(int length){
        float[] values=new float[length];
        data.asFloatBuffer().get(values);data.position(data.position()+4*length);
        return values;
    }
    private static void check(){
        if(Thread.currentThread().isInterrupted())throw new CancellationException();
    }

    private final class Matrix {
        final int width,rows,start;
        final float[] scale,bias;
        Matrix(int width,int rows){
            this.width=width;this.rows=rows;
            scale=read(rows);start=data.position();data.position(start+width*rows);bias=read(rows);
        }
        // Copy a cache-sized tile from the mapping once for all input tokens.
        // Keep weights as signed bytes and apply their row scale after the dot product.
        float[][] project(float[][] input){
            float[][] output=new float[input.length][rows];
            data.position(start);
            for(int first=0;first<rows;){
                check();
                int count=Math.min(rows-first,tile.length/width);
                data.get(tile,0,count*width);
                for(int t=0;t<input.length;t++){
                    float[] x=input[t],y=output[t];
                    int p=0;
                    for(int i=first;i<first+count;i++){
                        float a=0,b=0,c=0,d=0;
                        for(int j=0;j<width;j+=4){
                            a+=tile[p++]*x[j];b+=tile[p++]*x[j+1];
                            c+=tile[p++]*x[j+2];d+=tile[p++]*x[j+3];
                        }
                        y[i]=(a+b+c+d)*scale[i]+bias[i];
                    }
                }
                first+=count;
            }
            return output;
        }
    }

    private float[] token(int id,int position){
        float[] out=new float[WIDTH];
        data.position(embedding.start+id*WIDTH);data.get(tile,0,WIDTH);
        float factor=embedding.scale[id]*SCALE;
        for(int i=0;i<WIDTH;i++)out[i]=tile[i]*factor+positions[position*WIDTH+i];
        return out;
    }

    private final class Norm {
        final float[] weight=read(WIDTH),bias=read(WIDTH);
        float[][] residual(float[][] input,float[][] result){
            for(int t=0;t<result.length;t++){
                float[] row=result[t];
                float mean=0,variance=0;
                for(int i=0;i<WIDTH;i++){row[i]+=input[t][i];mean+=row[i];}
                mean/=WIDTH;
                for(int i=0;i<WIDTH;i++){float d=row[i]-mean;variance+=d*d;}
                float factor=(float)(1/Math.sqrt(variance/WIDTH+1e-5));
                for(int i=0;i<WIDTH;i++)row[i]=(row[i]-mean)*factor*weight[i]+bias[i];
            }
            return result;
        }
    }

    private final class Attention {
        final Matrix key=new Matrix(WIDTH,WIDTH),value=new Matrix(WIDTH,WIDTH);
        final Matrix query=new Matrix(WIDTH,WIDTH),out=new Matrix(WIDTH,WIDTH);
        final Norm norm=new Norm();
        float[][] keys,values;
        void index(float[][] input){keys=key.project(input);values=value.project(input);}
        void append(float[][] input,int step){
            if(step==0){keys=new float[STEPS][];values=new float[STEPS][];}
            keys[step]=key.project(input)[0];values[step]=value.project(input)[0];
        }
        float[][] apply(float[][] input,int length){
            float[][] q=query.project(input),result=new float[input.length][WIDTH];
            float[] logits=new float[length];
            for(int t=0;t<input.length;t++){
                for(int head=0;head<WIDTH;head+=HEAD){
                    float max=Float.NEGATIVE_INFINITY;
                    for(int s=0;s<length;s++){
                        float dot=0;
                        for(int j=head;j<head+HEAD;j++)dot+=q[t][j]*keys[s][j];
                        logits[s]=dot*.125f;max=Math.max(max,logits[s]);
                    }
                    float sum=0;
                    for(int s=0;s<length;s++)sum+=logits[s]=(float)Math.exp(logits[s]-max);
                    for(int s=0;s<length;s++){
                        float mass=logits[s]/sum;
                        for(int j=head;j<head+HEAD;j++)result[t][j]+=mass*values[s][j];
                    }
                }
            }
            return norm.residual(input,out.project(result));
        }
    }

    private final class Layer {
        final Attention self=new Attention(),cross;
        final Matrix expand,reduce;
        final Norm norm;
        Layer(boolean decode){
            cross=decode?new Attention():null;
            expand=new Matrix(WIDTH,HIDDEN);reduce=new Matrix(HIDDEN,WIDTH);norm=new Norm();
        }
        float[][] feed(float[][] state){
            float[][] hidden=expand.project(state);
            for(float[] row:hidden)for(int j=0;j<HIDDEN;j++)row[j]/=1f+(float)Math.exp(-row[j]);
            return norm.residual(state,reduce.project(hidden));
        }
        float[][] encode(float[][] input){
            self.index(input);
            return feed(self.apply(input,input.length));
        }
        float[][] decode(float[][] input,int step){
            self.append(input,step);
            float[][] state=self.apply(input,step+1);
            return feed(cross.apply(state,cross.keys.length));
        }
    }

    String translate(String source){
        int[] tokens=vocabulary.encode(source);
        float[][] state=new float[tokens.length][];
        for(int i=0;i<tokens.length;i++)state[i]=token(tokens[i],i);
        for(Layer layer:encoder)state=layer.encode(state);
        for(Layer layer:decoder)layer.cross.index(state);
        int[] result=new int[STEPS];
        int prev=TranslationVocabulary.PAD;
        for(int t=0;t<STEPS;t++){
            state=new float[][]{token(prev,t)};
            for(Layer layer:decoder)state=layer.decode(state,t);
            float[] scores=embedding.project(state)[0];
            int best=0;
            for(int i=1;i<TranslationVocabulary.PAD;i++)if(scores[i]>scores[best])best=i;
            if(best==TranslationVocabulary.END)return vocabulary.decode(result,t);
            result[t]=prev=best;
        }
        throw new IllegalArgumentException("Translation too long. Select a shorter phrase.");
    }
}
