package dk.svale.ime;

import static java.lang.Math.*;

/** Independent estimates of how closely a word fits the measured trace.
 * Coordinates are in key units. Scratch arrays live only for this gesture.
 */
final class Alignment {
    static final int N=20;
    final float[] u=new float[N],v=new float[N],x=new float[25],y=new float[25],arc=new float[25];
    final float[] a=new float[N+1],b=new float[N+1];
    final Engine.Layout layout;
    final Motion.Path p;
    Alignment(Engine.Layout layout,Motion.Path p){
        this.layout=layout;this.p=p;
        float[] d=new float[Motion.T];
        for(int i=1;i<d.length;i++)d[i]=d[i-1]+Engine.dist(p.x[i]-p.x[i-1],p.y[i]-p.y[i-1]);
        resample(p.x,p.y,d,d.length,u,v);
    }
    static void resample(float[] px,float[] py,float[] d,int n,float[] xx,float[] yy){
        int next=1;
        for(int j=0;j<N;j++){
            float z=d[n-1]*j/(N-1);
            while(next<n-1&&d[next]<z)next++;
            float t=(z-d[next-1])/max(.0001f,d[next]-d[next-1]);
            xx[j]=px[next-1]+t*(px[next]-px[next-1]);
            yy[j]=py[next-1]+t*(py[next]-py[next-1]);
        }
    }
    final float[] q=new float[N],r=new float[N];
    static float square(float x,float y){return x*x+y*y;}
    float[] features(String w,int freq,float base){
        int n=0,prev=-1;
        for(int j=0;j<w.length();j++){
            int k=Engine.LETTERS.indexOf(w.charAt(j));
            if(k<0||k==prev)continue;
            x[n]=layout.kx[k];y[n]=layout.ky[k];
            if(n!=0)arc[n]=arc[n-1]+Engine.dist(x[n]-x[n-1],y[n]-y[n-1]);
            n++;prev=k;
        }
        if(n<2)throw new IllegalArgumentException("Need two distinct keys");
        float length=arc[n-1];
        resample(x,y,arc,n,q,r);
        float sx=x[0]-u[0],sy=y[0]-v[0],ex=x[n-1]-u[N-1],ey=y[n-1]-v[N-1];
        float start=square(sx,sy),end=square(ex,ey),shape=0,warp=0,maxMiss=0,sum=0;
        float[] old=a,now=b;java.util.Arrays.fill(a,1e4f);a[0]=0;
        for(int j=0;j<N;j++){
            int lo=max(0,j-4),hi=min(N-1,j+4);
            now[lo]=1e4f;if(hi+2<=N)now[hi+2]=1e4f;
            for(int i=lo;i<=hi;i++){
                float cost=square(u[j]-q[i],v[j]-r[i]);
                if(i==j)shape+=cost;
                now[i+1]=cost+min(old[i],min(now[i],old[i+1])+.025f);
            }
            float[] z=old;old=now;now=z;
        }
        warp=old[N]/N;shape/=N;
        for(int i=0;i<n;i++){
            int from=i==0?0:i==n-1?Motion.T-1:0;
            int to=i==0?1:Motion.T;
            float best=1e4f;
            for(int k=from;k<to;k++)
                best=min(best,square(x[i]-p.x[k],y[i]-p.y[k]));
            sum+=best;maxMiss=max(maxMiss,best);
        }
        float delta=(p.length-length)/(1+.12f*length);
        float f=(freq-80)/20f;
        float startDir=Engine.dist((q[3]-q[0])-(u[3]-u[0]),(r[3]-r[0])-(v[3]-v[0]));
        float endDir=Engine.dist((q[N-4]-q[N-1])-(u[N-4]-u[N-1]),(r[N-4]-r[N-1])-(v[N-4]-v[N-1]));
        return new float[]{base,f,n,sx,sy,ex,ey,min(4,start),min(4,end),min(2,shape),min(2,warp),
            min(3,maxMiss),min(3,sum/n),max(-3,min(3,delta)),min(4,delta*delta),min(2,startDir),min(2,endDir),
            min(2,abs(sx)),min(2,abs(sy)),min(2,abs(ex)),min(2,abs(ey)),
            (float)sqrt(warp), (float)sqrt(shape), min(4,sum),max(0,f-1.6f),min(3,abs(delta)), n==2?1:0, (float)log(n),
            f/max(2,n), max(0,1.3f-start*4), max(0,1.3f-end*4)};
    }
    final float[] input=new float[30],h1=new float[24],h2=new float[12];
    static int layer(float[] w,int k,float[] x,float[] out){
        int bias=k+x.length*out.length;
        for(int i=0;i<out.length;i++){
            float z=w[bias+i];
            for(float v:x)z+=w[k++]*v;
            out[i]=max(0f,z);
        }
        return bias+out.length;
    }
    float residual(float[] w,float[] f){
        for(int i=0;i<30;i++)input[i]=min(4f,max(-4f,(f[i+1]-w[i])*w[30+i]));
        int k=layer(w,layer(w,61,input,h1),h1,h2);
        float s=w[k+h2.length];
        for(float v:h2)s+=w[k++]*v;
        return s/w[60];
    }
    // Shift odds relative to the leading word, where the base decoder is uncertain.
    // Keep the unadjusted geometry for later physical vetoes and phrase review.
    Engine.Picks adjust(Engine e,int mode,Engine.Picks source){
        Engine.Picks dest=new Engine.Picks(source.ids.length);
        float reference=0;
        for(int i=0;i<source.size;i++){
            int id=source.ids[i];
            float delta=0,base=source.scores[i];
            if(i<12 && Motion.letters(e.word[id])>=2 && e.word[id].length()<=23){
                float[] f=features(e.word[id],e.freq(id,mode),base-source.scores[0]);
                float s=.5f*(residual(Coefficients.W0,f)+residual(Coefficients.W1,f));
                if(i==0)reference=s;
                delta=min(3.5f,max(-3.5f,s-reference));
            }
            dest.add(id,base+delta);
        }
        dest.path=source.path;dest.geometry=new float[dest.size];
        for(int i=0;i<dest.size;i++)dest.geometry[i]=source.geometry[source.rank(dest.ids[i])];
        return dest;
    }
}
