package dk.svale.ime;

import java.io.*;
import static java.lang.Math.*;

/** English spelling and key-path scores from the recognizer's sampled path. */
final class StrokeModel {
    private static final int T=Motion.T, WIDTH=128, INPUTS=56, LETTERS=26, HIDDEN=96;
    private static final int[] DILATION={1,1,1,2,1,4,1};
    private final float[][] filters=new float[DILATION.length][],bias=new float[DILATION.length][];
    private final Direction[] directions=new Direction[4];
    private final float[] project,biasOut,scale,shift;
    private final float[] weights,offset;
    private final float[] keyX=new float[LETTERS],keyY=new float[LETTERS];

    StrokeModel(DataInputStream d)throws IOException{
        if(d.readInt()!=0x53565033)throw new IOException("Unknown English path model");
        for(int i=0;i<filters.length;i++){
            bias[i]=Meaning.read(d,WIDTH);
            filters[i]=Meaning.read(d,3*(i==0?INPUTS:WIDTH)*WIDTH);
        }
        for(int i=0;i<directions.length;i++)directions[i]=new Direction(d,i<2?WIDTH:2*HIDDEN);
        project=Meaning.read(d,WIDTH*2*HIDDEN);
        biasOut=Meaning.read(d,WIDTH);
        scale=Meaning.read(d,WIDTH);
        shift=Meaning.read(d,WIDTH);
        offset=Meaning.read(d,2*LETTERS);
        weights=Meaning.read(d,2*LETTERS*WIDTH);
        for(int j=0;j<Engine.EN.length;j++){
            String row=Engine.EN[j];
            for(int i=0;i<row.length();i++){
                int k=row.charAt(i)-'a';
                keyX[k]=i+.5f+(10-row.length())*.5f;
                keyY[k]=(j+.5f)*1.32f;
            }
        }
    }

    private float distance(Motion.Path p,int t,int i){
        return Engine.sq(p.x[t]-keyX[i])+Engine.sq(p.y[t]-keyY[i]);
    }

    private void features(Motion.Path p,float[] x){
        float length=(float)log1p(max(.01f,p.length))-2.5f;
        int n=0;
        // The training clock is in milliseconds. Cap long holds in the same way.
        float millis=Motion.clip(p.elapsed[T-1],1,15000);
        for(int t=0;t<T;t++){
            for(int d:Motion.STENCIL){
                int j=min(T-1,max(0,t+d));
                x[n++]=Motion.clip(p.x[j]-p.x[t],-4,4);
                x[n++]=Motion.clip(p.y[j]-p.y[t],-4,4);
            }
            int row=min(2,max(0,(int)(p.y[t]/1.32f)));
            float r=p.x[t]-(row>0?.5f:0);
            x[n++]=r-(float)floor(r)-.5f;
            x[n++]=p.y[t]-(row+.5f)*1.32f;
            x[n++]=p.x[t]*.2f-1;x[n++]=p.y[t]*.5f-1;
            int prev=max(0,t-1),next=min(T-1,t+1);
            float now=Motion.clip(p.elapsed[t],0,15000);
            x[n++]=now/millis;
            x[n++]=p.travel[t]/max(.01f,p.length);
            x[n++]=length;
            x[n++]=(float)log(millis)-6.5f;
            x[n++]=(float)log1p(max(0,now-Motion.clip(p.elapsed[prev],0,15000)))-3;
            x[n++]=(float)log1p(max(0,Motion.clip(p.elapsed[next],0,15000)-now))-3;
            x[n++]=p.travel[t]-p.travel[prev];
            x[n++]=p.travel[next]-p.travel[t];
            x[n++]=t==0?1:0;x[n++]=t==T-1?1:0;
            x[n++]=max(0f,1-t*.2f);x[n++]=max(0f,1-(T-1-t)*.2f);x[n++]=2*t/(T-1f)-1;
            for(int k=0;k<LETTERS;k++)x[n++]=(float)exp(-1.35f*distance(p,t,k));
            x[n++]=min(6,max(.01f,p.length)*50/millis);
        }
    }

    static final class Result {
        final Motion.Path gesture=new Motion.Path();
        final float[] spelling=new float[T*LETTERS];
        double gestureBlank,spellingBlank;
        String word;

        // A repeated character must be separated by a blank in full-spelling CTC.
        double score(String w){
            int[] chars=new int[w.length()];
            int n=0;
            for(int i=0;i<w.length();i++){
                int k=w.charAt(i)-'a';
                if(k>=0&&k<LETTERS)chars[n++]=k;
            }
            if(n<2||n>T)return -1e6;
            double[] blank=new double[n+1],active=new double[n+1];
            blank[0]=1;
            for(int t=0;t<T;t++)for(int j=min(t+1,n);j>=1;j--){
                double source=blank[j-1];
                if(j>1&&chars[j-2]!=chars[j-1])source+=active[j-1];
                blank[j]+=active[j];
                active[j]=(active[j]+source)*spelling[t*LETTERS+chars[j-1]];
            }
            return log(max(1e-110,blank[n]+active[n]))-spellingBlank;
        }
    }

    private static float sigmoid(float v){return (float)(1./(1.+exp(-v)));}

    private static void linear(float[] x,int start,int width,float[] weights,float[] bias,float[] out){
        System.arraycopy(bias,0,out,0,out.length);
        for(int i=0;i<width;i++){
            int k=i*out.length;
            float v=x[start+i];
            for(int j=0;j<out.length;j++)out[j]+=v*weights[k+j];
        }
    }

    // PyTorch GRU gate order is reset, update, new. One direction starts at the lift.
    private static final class Direction {
        final int inputs;
        final float[] input,recurrent,bias,hiddenBias;
        Direction(DataInputStream d,int inputs)throws IOException{
            this.inputs=inputs;
            input=Meaning.read(d,3*HIDDEN*inputs);
            recurrent=Meaning.read(d,3*HIDDEN*HIDDEN);
            bias=Meaning.read(d,3*HIDDEN);
            hiddenBias=Meaning.read(d,3*HIDDEN);
        }
        void run(float[] x,float[] output,boolean reverse){
            float[] a=new float[3*HIDDEN],b=new float[3*HIDDEN],state=new float[HIDDEN];
            for(int step=0;step<T;step++){
                int t=reverse?T-1-step:step;
                linear(x,t*inputs,inputs,input,bias,a);
                linear(state,0,HIDDEN,recurrent,hiddenBias,b);
                for(int j=0;j<HIDDEN;j++){
                    float reset=sigmoid(a[j]+b[j]);
                    float mix=sigmoid(a[j+HIDDEN]+b[j+HIDDEN]);
                    float proposed=(float)tanh(a[j+2*HIDDEN]+reset*b[j+2*HIDDEN]);
                    state[j]=proposed+mix*(state[j]-proposed);
                }
                System.arraycopy(state,0,output,(2*t+(reverse?1:0))*HIDDEN,HIDDEN);
            }
        }
    }

    private void context(float[] x){
        float[] h=new float[2*HIDDEN*T],g=new float[h.length];
        directions[0].run(x,h,false);
        directions[1].run(x,h,true);
        directions[2].run(h,g,false);
        directions[3].run(h,g,true);
        float[] row=new float[WIDTH];
        for(int t=0;t<T;t++){
            linear(g,t*2*HIDDEN,2*HIDDEN,project,biasOut,row);
            float mean=0,variance=0;
            for(float v:row)mean+=v;
            mean/=WIDTH;
            for(float v:row)variance+=Engine.sq(v-mean);
            float inv=(float)(1./sqrt(variance/WIDTH+1e-5));
            for(int i=0;i<WIDTH;i++){
                float value=x[t*WIDTH+i]+(row[i]-mean)*inv*scale[i]+shift[i];
                x[t*WIDTH+i]=value*sigmoid(value);
            }
        }
    }

    Result read(Motion.Path p){
        float[] x=new float[T*WIDTH],y=new float[x.length],skip=new float[x.length];
        features(p,x);
        for(int layer=0;layer<filters.length;layer++){
            int stride=layer==0?INPUTS:WIDTH;
            float[] w=filters[layer];
            if(layer%2==1)System.arraycopy(x,0,skip,0,x.length);
            for(int t=0;t<T;t++){
                int o=t*WIDTH;
                System.arraycopy(bias[layer],0,y,o,WIDTH);
                for(int d=-1;d<=1;d++){
                    int time=t+d*DILATION[layer];
                    if(time<0||time>=T)continue;
                    int from=time*stride;
                    for(int i=0;i<stride;i++){
                        float value=x[from+i];
                        if(value==0)continue;
                        int k=((d+1)*stride+i)*WIDTH;
                        for(int j=0;j<WIDTH;j++)y[o+j]+=value*w[k+j];
                    }
                }
                if(layer!=0&&layer%2==0)for(int j=o;j<o+WIDTH;j++)y[j]+=skip[j];
                else for(int j=o;j<o+WIDTH;j++)y[j]*=sigmoid(y[j]);
            }
            float[] tmp=x;x=y;y=tmp;
        }
        context(x);
        Result result=new Result();
        float[] z=new float[offset.length];
        StringBuilder text=new StringBuilder();
        int last=-1;
        for(int t=0;t<T;t++){
            linear(x,t*WIDTH,WIDTH,weights,offset,z);
            double a=1,b=1;
            int choice=-1;
            float best=1;
            for(int j=0;j<LETTERS;j++){
                float distance=distance(p,t,j);
                float g=(float)exp(Motion.clip(z[j]-2-1.6f*distance,-45,15));
                float s=(float)exp(Motion.clip(z[j+LETTERS]-1-1.4f*distance,-45,15));
                result.gesture.emit[t*Motion.K+j]=g;
                result.spelling[t*LETTERS+j]=s;
                if(s>best){best=s;choice=j;}
                a+=g;b+=s;
            }
            if(choice>=0&&choice!=last)text.append((char)('a'+choice));
            last=choice;
            result.gestureBlank+=log(a);
            result.spellingBlank+=log(b);
        }
        result.word=text.toString();
        return result;
    }
}
