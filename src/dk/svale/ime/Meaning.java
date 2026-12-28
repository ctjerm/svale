package dk.svale.ime;

import java.io.*;
import java.util.*;
import static java.lang.Math.*;

/** CPU inference for masked language models. We only need logits for
 * physically plausible candidates, so never materialize a vocabulary softmax.
 * All activations are per call and are never attached to the shared model. */
final class Meaning {
    static final int V=30522,MAX=48;
    final int width;
    final byte[] embedding;
    final float[] scale,bias,position;
    final Map<String,Integer> ids;
    final LN input,output;
    final Linear predict;
    final Block[] blocks;
    static float[] read(DataInputStream d,int n)throws IOException{
        float[] a=new float[n];
        byte[] bytes=new byte[n*4];d.readFully(bytes);
        java.nio.ByteBuffer.wrap(bytes).asFloatBuffer().get(a);
        return a;
    }
    Meaning(Meaning shared,InputStream tail)throws IOException{
        ids=shared.ids;
        try(DataInputStream d=new DataInputStream(new BufferedInputStream(tail,65536))){
            int format=d.readInt();
            boolean packed=format==0x53565232;
            if(packed){
                width=d.readInt();
                int layers=d.readInt();
                if(width!=256||layers!=8)throw new IOException("Expected an 8-layer, 256-wide context model");
                blocks=new Block[layers];
                embedding=new byte[V*width];
                d.readFully(embedding);scale=read(d,V);bias=read(d,V);
            }else{
                if(format!=0x53565231)throw new IOException("Unknown second reader");
                width=shared.width;
                blocks=new Block[2];
                embedding=shared.embedding;scale=shared.scale;bias=shared.bias;
            }
            position=read(d,MAX*width);
            input=new LN(d,width);
            for(int i=0;i<blocks.length;i++)blocks[i]=new Block(d,width,packed);
            predict=new Linear(d,width,width,packed);output=new LN(d,width);
            if(d.read()!=-1)throw new IOException("Incompatible reader");
        }
    }
    Meaning(InputStream model,InputStream dict)throws IOException{
        width=128;blocks=new Block[2];
        embedding=new byte[V*width];ids=new HashMap<>(42000);
        try(DataInputStream d=new DataInputStream(new BufferedInputStream(model,65536));
            BufferedReader r=new BufferedReader(new InputStreamReader(dict,"UTF-8"))){
            if(d.readInt()!=0x53564231)throw new IOException("Unknown meaning model");
            d.readFully(embedding);scale=read(d,V);bias=read(d,V);position=read(d,MAX*width);
            input=new LN(d,width);
            for(int i=0;i<blocks.length;i++)blocks[i]=new Block(d,width,false);
            predict=new Linear(d,width,width);output=new LN(d,width);
            for(int i=0;i<V;i++){
                String word=r.readLine();
                if(word==null)throw new IOException("Truncated vocabulary");
                ids.put(word,i);
            }
            if(id("[MASK]")!=103||d.read()!=-1)throw new IOException("Incompatible model");
        }
    }
    static final class LN {
        final float[] w,b;
        LN(DataInputStream d,int width)throws IOException{w=read(d,width);b=read(d,width);}
        void run(float[] a,float[] skip){
            int width=a.length;
            float mean=0,var=0;
            for(int j=0;j<width;j++){if(skip!=null)a[j]+=skip[j];mean+=a[j];}
            mean/=width;
            for(int j=0;j<width;j++){a[j]-=mean;var+=a[j]*a[j];}
            float inv=(float)(1./sqrt(var/width+1e-12));
            for(int j=0;j<width;j++)a[j]=a[j]*inv*w[j]+b[j];
        }
    }
    static class Linear {
        final float[] w,b;
        final byte[] quantized;
        final float[] scales;
        Linear(DataInputStream d,int in,int out)throws IOException{this(d,in,out,false);}
        Linear(DataInputStream d,int in,int out,boolean packed)throws IOException{
            if(packed){
                // Keep the larger reader packed. Decoding the entire model here costs 18 MiB.
                quantized=new byte[in*out];
                d.readFully(quantized);
                scales=read(d,out);
                w=null;
            }else{
                w=read(d,in*out);
                quantized=null;scales=null;
            }
            b=read(d,out);
        }
        float[] apply(float[] a){
            float[] z=new float[b.length];
            apply(a,z);
            return z;
        }
        // Project up to four tokens at once. Each packed weight is read and
        // converted just once for four independent accumulators. The order of
        // additions for each token is identical to the single-token operation.
        void project(float[][] input,float[][] result,int only){
            if(only>=0){
                apply(input[only],result[only]);
                return;
            }
            int t=0;
            if(quantized!=null){
                for(;t+2<input.length;t+=4){
                    int last=min(t+3,input.length-1);
                    float[] a=input[t],c=input[t+1],d=input[t+2],e=input[last];
                    int k=0;
                    for(int j=0;j<b.length;j++){
                        float s0=0,s1=0,s2=0,s3=0;
                        for(int i=0;i<a.length;i++){
                            float weight=quantized[k++];
                            s0+=weight*a[i];s1+=weight*c[i];
                            s2+=weight*d[i];s3+=weight*e[i];
                        }
                        float scale=scales[j],bias=b[j];
                        result[t][j]=bias+s0*scale;
                        result[t+1][j]=bias+s1*scale;
                        result[t+2][j]=bias+s2*scale;
                        result[last][j]=bias+s3*scale;
                    }
                }
            }
            for(;t<input.length;t++)apply(input[t],result[t]);
        }
        void apply(float[] a,float[] z){
            int k=0;
            for(int j=0;j<z.length;j++){
                float s=b[j];
                if(quantized==null){
                    for(int i=0;i<a.length;i++)s+=w[k++]*a[i];
                }else{
                    float dot=0;
                    for(int i=0;i<a.length;i++)dot+=quantized[k++]*a[i];
                    s+=dot*scales[j];
                }
                z[j]=s;
            }
        }
    }
    // Standard tanh approximation of GELU.
    static float[] gelu(float[] a){
        for(int j=0;j<a.length;j++){
            float x=a[j];
            a[j]=(float)(.5*x*(1+tanh(.7978845608028654*x*(1+.044715*x*x))));
        }
        return a;
    }
    // Each masked prediction owns its scratch space. No editor data survives the call.
    private static final class Scratch {
        final float[][] keys,values,queries,attention,expanded;
        final float[] prob;
        Scratch(int n,int width){
            keys=new float[n][width];values=new float[n][width];prob=new float[n];
            queries=new float[n][width];attention=new float[n][width];expanded=new float[n][4*width];
        }
    }

    static class Block {
        final Linear query,key,value,proj,up,down;
        final LN attention,post;
        Block(DataInputStream d,int width,boolean packed)throws IOException{
            query=new Linear(d,width,width,packed);key=new Linear(d,width,width,packed);
            value=new Linear(d,width,width,packed);proj=new Linear(d,width,width,packed);
            attention=new LN(d,width);
            up=new Linear(d,width,4*width,packed);down=new Linear(d,4*width,width,packed);
            post=new LN(d,width);
        }
        void run(float[][] x,int only,Scratch work){
            int width=x[0].length;
            int n=x.length;
            float[][] k=work.keys,v=work.values;
            key.project(x,k,-1);value.project(x,v,-1);
            query.project(x,work.queries,only);
            float[] prob=work.prob;
            // Last layer only needs to compute the masked output.
            int start=only<0?0:only,end=only<0?n:only+1;
            for(int i=start;i<end;i++){
                float[] q=work.queries[i],a=work.attention[i];
                Arrays.fill(a,0);
                for(int h=0;h<width;h+=64){
                    float mx=-Float.MAX_VALUE,sum=0;
                    for(int t=0;t<n;t++){
                        float s=0;for(int j=h;j<h+64;j++)s+=q[j]*k[t][j];
                        prob[t]=s*.125f;mx=max(mx,prob[t]);
                    }
                    for(int t=0;t<n;t++){prob[t]=(float)exp(prob[t]-mx);sum+=prob[t];}
                    for(int t=0;t<n;t++){
                        float f=prob[t]/sum;
                        for(int j=h;j<h+64;j++)a[j]+=f*v[t][j];
                    }
                }
            }
            // Query storage is free once attention has been computed.
            float[][] z=work.queries;
            proj.project(work.attention,z,only);
            for(int i=start;i<end;i++)attention.run(z[i],x[i]);
            up.project(z,work.expanded,only);
            for(int i=start;i<end;i++)gelu(work.expanded[i]);
            down.project(work.expanded,x,only);
            for(int i=start;i<end;i++)post.run(x[i],z[i]);
        }
    }
    int id(String w){Integer i=ids.get(w);return i==null?-1:i;}
    void word(List<Integer> out,String word){
        int size=out.size();
        for(int i=0;i<word.length();){
            int j=word.length(),p=-1;
            for(;j>i;j--){p=id((i==0?"":"##")+word.substring(i,j));if(p>=0)break;}
            if(p<0){
                while(out.size()>size)out.remove(out.size()-1);
                out.add(100);return;
            }
            out.add(p);i=j;
        }
    }
    float[] masked(String[] words,int which){return masked(words,which,false);}
    float[] masked(String[] words,int which,boolean period){
        ArrayList<Integer> seq=new ArrayList<>();seq.add(101);
        int mask=-1;
        for(int i=0;i<words.length;i++){
            if(i==which){mask=seq.size();seq.add(103);continue;}
            String[] parts=words[i].split("'",-1);
            for(int j=0;j<parts.length;j++){
                if(j>0)seq.add(id("'"));
                word(seq,parts[j]);
            }
        }
        if(period)seq.add(id("."));
        seq.add(102);if(seq.size()>MAX||mask<0)return null;
        float[][] a=new float[seq.size()][width];
        for(int i=0;i<a.length;i++){
            int t=seq.get(i);
            for(int j=0;j<width;j++)a[i][j]=scale[t]*embedding[t*width+j]+position[i*width+j];
            input.run(a[i],null);
        }
        Scratch work=new Scratch(a.length,width);
        for(int i=0;i<blocks.length;i++)blocks[i].run(a,i==blocks.length-1?mask:-1,work);
        float[] z=gelu(predict.apply(a[mask]));output.run(z,null);return z;
    }
    float logit(float[] z,int t){
        float s=0;
        for(int j=0;j<width;j++)s+=z[j]*embedding[t*width+j];
        return bias[t]+s*scale[t];
    }
    static final float GAIN=.55f;
    // Controlled lab experiment. This deliberately uses no target information.
    String readPhrase(String history,List<Engine.Picks> traces,Engine engine){
        return readPhrase(history,traces,engine,GAIN);
    }
    String readPhrase(String history,List<Engine.Picks> traces,Engine engine,float weight){
        return readPhrase(history,traces,engine,weight,99,99);
    }
    // Reduced windows are for the controlled context ablations in Trial22.
    String readPhrase(String history,List<Engine.Picks> traces,Engine engine,float weight,int left,int right){
        return readPhrase(history,traces,engine,weight,left,right,null);
    }
    String combine(String history,List<Engine.Picks> traces,Engine engine,Meaning partner){
        return readPhrase(history,traces,engine,GAIN,99,99,partner);
    }
    private String readPhrase(String history,List<Engine.Picks> traces,Engine engine,float weight,int left,int right,Meaning partner){
        String[] words=history.trim().split(" ");
        if(words.length!=traces.size()||words.length<2)return history;
        String[] result=words.clone();
        for(int i=0;i<words.length;i++){
            int old=id(words[i]);
            Engine.Picks z=traces.get(i);
            if(old<0||z.path==null||z.geometry==null||z.size<2)continue;
            float best=0,base=0,second=0;float[] state=null,paired=null;
            for(int j=1;j<min(10,z.size);j++){
                float gap=z.scores[j]-z.scores[0];
                if(gap< -4.2f||z.geometry[j]-z.geometry[0]< -4.2f)continue;
                String word=engine.word[z.ids[j]];
                int idx=id(word);if(idx<0)continue;
                if(state==null){
                    int lo=max(0,i-left),hi=min(words.length,i+right+1);
                    state=masked(lo==0&&hi==words.length?words:Arrays.copyOfRange(words,lo,hi),i-lo);
                    if(state==null)return history;
                    base=logit(state,old);
                    if(partner!=null){
                        paired=partner.masked(words,i);
                        if(paired!=null)second=partner.logit(paired,old);
                    }
                }
                float gain=gap+weight*max(-10,min(10,logit(state,idx)-base));
                if(paired!=null)gain=.5f*(gain+gap+.33f*max(-10,min(10,partner.logit(paired,idx)-second)));
                if(gain>best){result[i]=word;best=gain;}
            }
        }
        StringBuilder text=new StringBuilder();for(String w:result)text.append(w).append(' ');
        return text.toString();
    }
}
