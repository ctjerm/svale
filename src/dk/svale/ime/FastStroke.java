package dk.svale.ime;

import java.io.*;
import static java.lang.Math.*;

/** Compact first-pass English gesture student (SVS1: DW-Conv + BiGRU + HardSwish, int8 on disk). */
final class FastStroke {
    private static final int T=Motion.T, INPUTS=56, LETTERS=26;
    private static final int[] DILS={1,2,4,1,2};
    final int width, blocks, hidden, gruLayers;
    private final float[] stemW, stemB;
    private final float[][] dwW, dwB, pwW, pwB;
    private final Direction[] directions;
    private final float[] projW, projB, lnW, lnB;
    private final float[] headW, headB;
    private final float[] keyX=new float[LETTERS], keyY=new float[LETTERS];

    private static float[] readQ8(DataInputStream d,int rows,int cols)throws IOException{
        float[] scales=Meaning.read(d,cols);
        byte[] q=new byte[rows*cols];
        d.readFully(q);
        float[] w=new float[rows*cols];
        int k=0;
        for(int r=0;r<rows;r++)for(int c=0;c<cols;c++,k++)w[k]=q[k]*scales[c];
        return w;
    }

    FastStroke(InputStream in)throws IOException{
        try(DataInputStream d=new DataInputStream(new BufferedInputStream(in,65536))){
            if(d.readInt()!=0x53565331)throw new IOException("Unknown FastStroke format");
            width=d.readInt();blocks=d.readInt();hidden=d.readInt();gruLayers=d.readInt();
            if(width<=0||blocks<=0||blocks>DILS.length||hidden<=0||gruLayers<1||gruLayers>2)
                throw new IOException("Invalid FastStroke dimensions");
            stemB=Meaning.read(d,width);
            stemW=readQ8(d,3*INPUTS,width);
            dwW=new float[blocks][];dwB=new float[blocks][];
            pwW=new float[blocks][];pwB=new float[blocks][];
            for(int i=0;i<blocks;i++){
                dwB[i]=Meaning.read(d,width);
                dwW[i]=readQ8(d,5,width);
                pwB[i]=Meaning.read(d,width);
                pwW[i]=readQ8(d,width,width);
            }
            directions=new Direction[2*gruLayers];
            for(int l=0;l<gruLayers;l++){
                int inC=l==0?width:2*hidden;
                directions[2*l]=new Direction(d,inC,hidden);
                directions[2*l+1]=new Direction(d,inC,hidden);
            }
            projW=readQ8(d,2*hidden,width);
            projB=Meaning.read(d,width);
            lnW=Meaning.read(d,width);
            lnB=Meaning.read(d,width);
            headB=Meaning.read(d,2*LETTERS);
            headW=readQ8(d,width,2*LETTERS);
            if(d.read()!=-1)throw new IOException("Unexpected trailing FastStroke data");
        }
        for(int j=0;j<Engine.EN.length;j++){
            String row=Engine.EN[j];
            for(int i=0;i<row.length();i++){
                int k=row.charAt(i)-'a';
                keyX[k]=i+.5f+(10-row.length())*.5f;
                keyY[k]=(j+.5f)*1.32f;
            }
        }
    }

    private static float hswish(float v){return v<=-3f?0f:v>=3f?v:v*(v+3f)*(1f/6f);}
    private static float sigmoid(float v){return (float)(1./(1.+exp(-v)));}

    private static void linear(float[] x,int start,int inC,float[] w,float[] bias,float[] out){
        int outC=out.length;
        System.arraycopy(bias,0,out,0,outC);
        for(int i=0;i<inC;i++){
            float v=x[start+i];
            if(v==0f)continue;
            int k=i*outC;
            for(int j=0;j<outC;j++)out[j]+=v*w[k+j];
        }
    }

    private static final class Direction {
        final int inputs,h;
        final float[] wi,wh,bi,bh;
        Direction(DataInputStream d,int inputs,int h)throws IOException{
            this.inputs=inputs;this.h=h;
            wi=readQ8(d,inputs,3*h);
            wh=readQ8(d,h,3*h);
            bi=Meaning.read(d,3*h);
            bh=Meaning.read(d,3*h);
        }
        void run(float[] x,float[] output,boolean reverse){
            int h2=2*h,h3=3*h;
            float[] a=new float[h3],b=new float[h3],st=new float[h];
            for(int step=0;step<T;step++){
                int t=reverse?T-1-step:step;
                linear(x,t*inputs,inputs,wi,bi,a);
                linear(st,0,h,wh,bh,b);
                for(int j=0;j<h;j++){
                    float r=sigmoid(a[j]+b[j]);
                    float u=sigmoid(a[j+h]+b[j+h]);
                    float n=(float)tanh(a[j+h2]+r*b[j+h2]);
                    st[j]=n+u*(st[j]-n);
                }
                System.arraycopy(st,0,output,(2*t+(reverse?1:0))*h,h);
            }
        }
    }

    private float distance(Motion.Path p,int t,int i){
        return Engine.sq(p.x[t]-keyX[i])+Engine.sq(p.y[t]-keyY[i]);
    }

    private void features(Motion.Path p,float[] x){
        float len=max(.01f,p.length);
        float logLen=(float)log1p(len)-2.5f;
        float millis=Motion.clip(p.elapsed[T-1],1f,15000f);
        float logMs=(float)log(millis)-6.5f;
        float speed=min(6f,len*50f/millis);
        int n=0;
        for(int t=0;t<T;t++){
            for(int d:Motion.STENCIL){
                int j=min(T-1,max(0,t+d));
                x[n++]=Motion.clip(p.x[j]-p.x[t],-4f,4f);
                x[n++]=Motion.clip(p.y[j]-p.y[t],-4f,4f);
            }
            int row=min(2,max(0,(int)floor(p.y[t]/1.32f)));
            float r=p.x[t]-(row>0?.5f:0f);
            x[n++]=r-(float)floor(r)-.5f;
            x[n++]=p.y[t]-(row+.5f)*1.32f;
            x[n++]=p.x[t]*.2f-1f;
            x[n++]=p.y[t]*.5f-1f;
            int prev=max(0,t-1),next=min(T-1,t+1);
            float now=Motion.clip(p.elapsed[t],0f,15000f);
            x[n++]=now/millis;
            x[n++]=p.travel[t]/len;
            x[n++]=logLen;
            x[n++]=logMs;
            x[n++]=(float)log1p(max(0f,now-Motion.clip(p.elapsed[prev],0f,15000f)))-3f;
            x[n++]=(float)log1p(max(0f,Motion.clip(p.elapsed[next],0f,15000f)-now))-3f;
            x[n++]=p.travel[t]-p.travel[prev];
            x[n++]=p.travel[next]-p.travel[t];
            x[n++]=t==0?1f:0f;
            x[n++]=t==T-1?1f:0f;
            x[n++]=max(0f,1f-t*.2f);
            x[n++]=max(0f,1f-(T-1-t)*.2f);
            x[n++]=2f*t/(T-1f)-1f;
            for(int k=0;k<LETTERS;k++)x[n++]=(float)exp(-1.35f*distance(p,t,k));
            x[n++]=speed;
        }
    }

    StrokeModel.Result read(Motion.Path p){
        int c=width,h=hidden;
        float[] inp=new float[T*INPUTS];
        features(p,inp);
        float[] a=new float[T*c],b=new float[T*c];
        for(int t=0;t<T;t++){
            int o=t*c;
            System.arraycopy(stemB,0,a,o,c);
            for(int tap=-1;tap<=1;tap++){
                int time=t+tap;
                if(time<0||time>=T)continue;
                int from=time*INPUTS,wBase=(tap+1)*INPUTS*c;
                for(int i=0;i<INPUTS;i++){
                    float v=inp[from+i];
                    if(v==0f)continue;
                    int wk=wBase+i*c;
                    for(int j=0;j<c;j++)a[o+j]+=v*stemW[wk+j];
                }
            }
            for(int j=o;j<o+c;j++)a[j]=hswish(a[j]);
        }
        for(int l=0;l<blocks;l++){
            int dil=DILS[l];
            float[] dw=dwW[l],db=dwB[l],pw=pwW[l],pb=pwB[l];
            for(int t=0;t<T;t++){
                int o=t*c;
                System.arraycopy(db,0,b,o,c);
                for(int tap=-2;tap<=2;tap++){
                    int time=t+tap*dil;
                    if(time<0||time>=T)continue;
                    int from=time*c,wk=(tap+2)*c;
                    for(int j=0;j<c;j++)b[o+j]+=a[from+j]*dw[wk+j];
                }
                for(int j=o;j<o+c;j++)b[j]=hswish(b[j]);
            }
            for(int t=0;t<T;t++){
                int from=t*c;
                for(int j=0;j<c;j++)a[from+j]+=pb[j];
                for(int i=0;i<c;i++){
                    float v=b[from+i];
                    if(v==0f)continue;
                    int wk=i*c;
                    for(int j=0;j<c;j++)a[from+j]+=v*pw[wk+j];
                }
            }
        }
        float[] g1=new float[T*2*h];
        directions[0].run(a,g1,false);
        directions[1].run(a,g1,true);
        float[] gruOut=g1;
        if(gruLayers==2){
            float[] g2=new float[T*2*h];
            directions[2].run(g1,g2,false);
            directions[3].run(g1,g2,true);
            gruOut=g2;
        }
        float[] row=new float[c];
        for(int t=0;t<T;t++){
            linear(gruOut,t*2*h,2*h,projW,projB,row);
            float mean=0f,var=0f;
            for(int i=0;i<c;i++)mean+=row[i];
            mean/=c;
            for(int i=0;i<c;i++)var+=Engine.sq(row[i]-mean);
            float inv=(float)(1./sqrt(var/c+1e-5));
            int o=t*c;
            for(int i=0;i<c;i++)a[o+i]=hswish(a[o+i]+(row[i]-mean)*inv*lnW[i]+lnB[i]);
        }
        StrokeModel.Result result=new StrokeModel.Result();
        float[] z=new float[2*LETTERS];
        StringBuilder text=new StringBuilder();
        int last=-1;
        for(int t=0;t<T;t++){
            linear(a,t*c,c,headW,headB,z);
            double ga=1,sb=1;
            int choice=-1;
            float best=1;
            for(int j=0;j<LETTERS;j++){
                float dist=distance(p,t,j);
                float gv=(float)exp(Motion.clip(z[j]-2f-1.6f*dist,-45f,15f));
                float sv=(float)exp(Motion.clip(z[j+LETTERS]-1f-1.4f*dist,-45f,15f));
                result.gesture.emit[t*Motion.K+j]=gv;
                result.spelling[t*LETTERS+j]=sv;
                if(sv>best){best=sv;choice=j;}
                ga+=gv;sb+=sv;
            }
            if(choice>=0&&choice!=last)text.append((char)('a'+choice));
            last=choice;
            result.gestureBlank+=log(ga);
            result.spellingBlank+=log(sb);
        }
        result.word=text.toString();
        return result;
    }
}
