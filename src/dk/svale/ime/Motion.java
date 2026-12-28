package dk.svale.ime;

import java.io.*;
import java.util.*;
import static java.lang.Math.*;

/** CPU gesture model. The six temporal convolutions predict a location and
 * anisotropic uncertainty for each intent event, plus a blank-vs-letter logit.
 * CTC uses consecutive duplicate letters collapsed before decoding.
 * All coordinates are in keyboard key units. Keep this independent of Android.
 */
final class Motion {
    static final int T=40, K=29, BEAM=96;
    static final int[] DILATION={1,1,1,2,4,1}, STENCIL={-1,1,-3,3,-7,7};
    final float[][] filters=new float[7][],bias=new float[7][];
    final Engine e;
    final Trie trie;
    Motion(Engine e,InputStream input)throws IOException{this(e,input,null);}
    Motion(Engine e,InputStream input,Trie dictionary)throws IOException{
        this.e=e;
        try(DataInputStream d=new DataInputStream(new BufferedInputStream(input))){
            if(d.readInt()!=0x53564d31)throw new IOException("Motion weights");
            for(int i=0;i<7;i++){
                bias[i]=read(d,i==6?5:32);
                filters[i]=read(d,i==6?32*5:(i==0?21:32)*3*32);
            }
            if(d.read()!=-1)throw new IOException("Unexpected model data");
        }
        trie=dictionary==null?new Trie(e):dictionary;
    }
    static float[] read(DataInputStream d,int n)throws IOException{
        float[] a=new float[n];
        for(int i=0;i<n;i++)a[i]=d.readFloat();
        return a;
    }
    static float clip(float x,float low,float high){return min(max(x,low),high);}
    static final class Path {
        final float[] x=new float[T],y=new float[T],emit=new float[T*K];
        // Only sampled paths have a clock. Secondary search paths carry scores alone.
        float[] elapsed,travel;
        float length;
        // Exact CTC forward sum for a word that the first beam may have missed.
        double score(String w){
            int[] chars=new int[w.length()];int n=0;
            for(int i=0;i<w.length();i++){
                int k=Engine.LETTERS.indexOf(w.charAt(i));
                if(k>=0&&(n==0||chars[n-1]!=k))chars[n++]=k;
            }
            if(n<2||n>T)return -1e6;
            double[] tot=new double[n+1],active=new double[n+1];tot[0]=1;
            for(int t=0;t<T;t++)for(int j=min(t+1,n);j>=1;j--){
                active[j]=(active[j]+tot[j-1])*emit[t*K+chars[j-1]];
                tot[j]+=active[j];
            }
            return log(max(1e-110,tot[n]));
        }
        void sample(float[] xs,float[] ys,long[] times,int n){
            float[] distance=new float[n],z=new float[n];
            elapsed=new float[T];travel=new float[T];
            for(int i=1;i<n;i++)distance[i]=distance[i-1]+Engine.dist(xs[i]-xs[i-1],ys[i]-ys[i-1]);
            length=distance[n-1];
            float duration=times==null?0:times[n-1]-times[0];
            float f=duration>0?.32f:0;
            for(int i=1;i<n;i++)z[i]=max(z[i-1],distance[i]*(1-f)/max(.0001f,length)
                    +(f==0?0:f*(times[i]-times[0])/duration));
            int j=1;
            for(int t=0;t<T;t++){
                float u=t/(T-1f);
                while(j<n-1&&z[j]<u)j++;
                float a=clip((u-z[j-1])/max(.000001f,z[j]-z[j-1]),0,1);
                x[t]=xs[j-1]+a*(xs[j]-xs[j-1]);y[t]=ys[j-1]+a*(ys[j]-ys[j-1]);
                travel[t]=distance[j-1]+a*(distance[j]-distance[j-1]);
                if(duration>0)elapsed[t]=(times[j-1]-times[0])+a*(times[j]-times[j-1]);
            }
        }
        // Arc-normalized shape used only with explicit local personalization.
        float[] outline(){
            float[] u=new float[Engine.N],v=new float[Engine.N];
            Engine.resample(x,y,T,u,v);
            float[] out=new float[28];
            for(int i=0;i<14;i++){int j=round(i*27/13f);out[2*i]=u[j];out[2*i+1]=v[j];}
            return out;
        }
    }
    private final float[] in=new float[T*32],out=new float[T*32];
    void encode(Engine.Layout l,Path p){
        float[] a=in,b=out;
        float len=(float)log1p(p.length)-2.5f;
        for(int t=0;t<T;t++){
            int h=t*21;
            for(int d:STENCIL){
                int j=min(T-1,max(0,t+d));
                a[h++]=clip(p.x[j]-p.x[t],-4,4);
                a[h++]=clip(p.y[j]-p.y[t],-4,4);
            }
            int row=min(2,max(0,(int)(p.y[t]/1.32f)));
            float r=p.x[t]-(l.english&&row>0?.5f:0);
            a[h++]=r-(float)floor(r)-.5f;a[h++]=p.y[t]-(row+.5f)*1.32f;
            a[h++]=p.y[t]*.5f-1;a[h++]=len;
            a[h++]=t==0?1:0;a[h++]=t==T-1?1:0;
            a[h++]=max(0f,1-t*.2f);a[h++]=max(0f,1-(T-1-t)*.2f);a[h]=2*t/(T-1f)-1;
        }
        for(int layer=0;layer<6;layer++){
            int stride=layer==0?21:32,d=DILATION[layer];
            float[] w=filters[layer];
            for(int t=0;t<T;t++){
                int o=t*32;
                System.arraycopy(bias[layer],0,b,o,32);
                for(int k=-1;k<=1;k++){
                    int start=t+k*d;
                    if(start<0||start>=T)continue;
                    int v=start*stride,q=(k+1)*stride*32;
                    for(int i=0;i<stride;i++,q+=32){
                        float x=a[v+i];if(x==0)continue;
                        for(int j=0;j<32;j++)b[o+j]+=w[q+j]*x;
                    }
                }
                for(int j=o;j<o+32;j++)if(b[j]<0)b[j]=0;
            }
            float[] swap=a;a=b;b=swap;
        }
        float[] r=new float[5],w=filters[6];
        int keys=l.english?26:29;
        for(int t=0;t<T;t++){
            System.arraycopy(bias[6],0,r,0,5);
            for(int i=0;i<32;i++)for(int j=0;j<5;j++)r[j]+=w[5*i+j]*a[32*t+i];
            float x=p.x[t]+.75f*(float)tanh(r[0]),y=p.y[t]+.75f*(float)tanh(r[1]);
            float sx=(float)exp(clip(r[2]*.65f+1,-2,2.7f)),sy=(float)exp(clip(r[3]*.65f+1,-2,2.7f));
            for(int k=0;k<keys;k++){
                float z=r[4]-2-sx*Engine.sq(x-l.kx[k])-sy*Engine.sq(y-l.ky[k]);
                p.emit[t*K+k]=z< -24?0:(float)exp(min(18,z));
            }
        }
    }
    /** Compressed dictionary of unique paths. Terminal nodes can have multiple spellings. */
    static final class Trie {
        final int[] first,next,terminal,wordNext;
        final byte[] key,lang;
        final int[] slot;
        int n=1;
        // The worker shares the immutable dictionary, never the active beam's slots.
        Trie(Trie source){
            first=source.first;next=source.next;terminal=source.terminal;wordNext=source.wordNext;
            key=source.key;lang=source.lang;n=source.n;slot=new int[n];
        }
        Trie(Engine e){
            int cap=1;
            for(int i=1;i<e.count;i++)if(e.word[i]!=null)cap+=e.word[i].length();
            int[] child=new int[cap],other=new int[cap],last=new int[cap];
            byte[] letter=new byte[cap],flags=new byte[cap];
            wordNext=new int[e.count];
            for(int i=e.count-1;i>0;i--){
                String w=e.word[i];if(w==null)continue;
                int parent=0,len=0,previous=-1;
                byte languages=(byte)((e.en[i]!=0||e.isCustom(i)?1:0)|(e.da[i]!=0||e.isCustom(i)?2:0));
                for(int j=0;j<w.length();j++){
                    int k=Engine.LETTERS.indexOf(w.charAt(j));
                    if(k<0||k==previous)continue;
                    len++;previous=k;
                    int c=child[parent];
                    while(c!=0&&letter[c]!=k)c=other[c];
                    if(c==0){c=n++;other[c]=child[parent];child[parent]=c;letter[c]=(byte)k;}
                    flags[c]|=languages;
                    parent=c;
                }
                if(len>=2){wordNext[i]=last[parent];last[parent]=i;}
            }
            first=Arrays.copyOf(child,n);next=Arrays.copyOf(other,n);terminal=Arrays.copyOf(last,n);
            key=Arrays.copyOf(letter,n);lang=Arrays.copyOf(flags,n);slot=new int[n];
        }
    }
    static final int CAP=BEAM*(K+1);
    final float[] mass=new float[CAP],letter=new float[CAP];
    final int[] node=new int[CAP],order=new int[CAP];
    final int[] front=new int[BEAM];
    final float[] all=new float[BEAM],active=new float[BEAM];
    // Partition frame entries by probability without allocating or sorting the discarded tail.
    void select(int count){
        int lo=0,hi=count-1;
        while(lo<hi){
            int i=lo,j=hi;float piv=mass[order[(lo+hi)>>>1]];
            while(i<=j){
                while(mass[order[i]]>piv)i++;
                while(mass[order[j]]<piv)j--;
                if(i<=j){int k=order[i];order[i++]=order[j];order[j--]=k;}
            }
            if(BEAM<=j)hi=j;else if(BEAM>=i)lo=i;else break;
        }
    }
    int register(int id,int size){
        trie.slot[id]=size+1;node[size]=id;order[size]=size;
        mass[size]=letter[size]=0;return size;
    }
    // Controlled lab path. Reset before releasing the recognition lock.
    synchronized Engine.Picks wide(Engine.Layout layout,float[] x,float[] y,long[] t,int n,String left){
        float saved=credit;
        try{credit=2.4f;return predict(layout,x,y,t,n,left,1,true);}
        finally{credit=saved;}
    }
    synchronized Engine.Picks searchWide(Path path,int mode){
        float saved=credit;
        try{credit=2.4f;return search(path,mode,e.personalize?e.count:e.builtIn);}
        finally{credit=saved;clearWork();}
    }
    float credit;
    Engine.Picks search(Path path,int mode){return search(path,mode,e.count);}
    Engine.Picks search(Path path,int mode,int wordLimit){
        float bonus=(float)exp(credit);
        int used=1,mask=mode==0?3:mode;
        all[0]=1;active[0]=0;front[0]=0;
        for(int t=0;t<T;t++){
            int count=0,offset=t*K;
            for(int i=0;i<used;i++){
                int id=front[i];
                float total=all[i];
                int idx=trie.slot[id]-1;
                if(idx<0)idx=register(id,count++);
                float repeat=active[i]*path.emit[offset+trie.key[id]];
                mass[idx]+=total+repeat;letter[idx]+=repeat;
                for(int c=trie.first[id];c!=0;c=trie.next[c]){
                    if((trie.lang[c]&mask)==0)continue;
                    float value=total*path.emit[offset+trie.key[c]]*bonus;
                    if(value<1e-10f)continue;
                    idx=trie.slot[c]-1;
                    if(idx<0)idx=register(c,count++);
                    mass[idx]+=value;letter[idx]+=value;
                }
            }
            float high=0;
            for(int j=0;j<count;j++){trie.slot[node[j]]=0;if(mass[j]>high)high=mass[j];}
            if(count>BEAM)select(count);
            used=min(BEAM,count);
            for(int j=0;j<used;j++){
                int q=order[j];front[j]=node[q];all[j]=mass[q]/high;active[j]=letter[q]/high;
            }
        }
        Engine.Picks result=new Engine.Picks(64);
        for(int i=0;i<used;i++){
            int id=trie.terminal[front[i]];
            if(id==0)continue;
            float lp=(float)log(max(1e-18f,all[i]));
            for(;id!=0;id=trie.wordNext[id])if(id<wordLimit&&e.freq(id,mode)>0)
                result.add(id,credit==0?lp:lp-credit*letters(e.word[id]));
        }
        return result;
    }
    synchronized Engine.Picks readPath(Engine.Layout l,Path p,int mode){
        try{encode(l,p);return search(p,mode);}
        finally{clearWork();}
    }
    void clearWork(){
        Arrays.fill(in,0);Arrays.fill(out,0);Arrays.fill(front,0);Arrays.fill(all,0);Arrays.fill(active,0);
        Arrays.fill(node,0);Arrays.fill(mass,0);Arrays.fill(letter,0);Arrays.fill(order,0);
    }
    static int letters(String w){
        int n=0,last=-1;for(int j=0;j<w.length();j++){
            int c=Engine.LETTERS.indexOf(w.charAt(j));
            if(c>=0&&c!=last){last=c;n++;}
        }
        return n;
    }
    static String profileKey(Engine.Layout l,String w){return (l.english?"e.":"d.")+w;}
    static float similarity(float[] x,float[] sample){
        float d=0;
        for(int i=0;i<x.length;i+=2)d+=Engine.dist(x[i]-sample[i],x[i+1]-sample[i+1]);
        return (float)exp(-.5*Engine.sq(d/(14*.42f)));
    }
    static boolean nearKey(Engine.Layout l,float x,float y){
        for(int i=0;i<(l.english?26:29);i++)if(Engine.sq(l.kx[i]-x)+Engine.sq(l.ky[i]-y)<.018f)return true;
        return false;
    }
    static float strength(int len){return 2.4f*len;}
    float prior(Engine.Context ctx,int id,int mode){
        return ctx.prior(id,mode)+.005f*(e.freq(id,mode)-80);
    }
    Engine.Picks predict(Engine.Layout l,float[] xs,float[] ys,long[] times,int n,String left,int mode,boolean refine){
        Path p=new Path();p.sample(xs,ys,times,n);
        Engine.Picks raw=readPath(l,p,mode);
        if(raw.size==0)return l.classic(xs,ys,n,left,mode);
        Engine.Picks result=new Engine.Picks(32);
        Engine.Context ctx=e.new Context(left);
        float[] outline=e.personalize&&!e.personalPaths.isEmpty()?p.outline():null;
        // Very sparse paths and paths with no clock have unreliable velocity.
        // For those, give more weight to geometric alignment. A near-exact
        // template match can also preserve careful, deliberate spellings.
        boolean timed=times!=null&&times[n-1]>times[0]&&n>=5;
        float blend=timed?0:.72f;
        Engine.Picks classic=null;
        if(!timed||nearKey(l,xs[0],ys[0])&&nearKey(l,xs[n-1],ys[n-1])){
            classic=l.classic(xs,ys,n,left,mode);
            if(classic.size>0){
                int first=classic.ids[0];
                float cost=ctx.prior(first,mode)-classic.scores[0];
                if(cost<.18f)blend=max(blend,.94f);
            }
        }
        if(blend>0&&classic!=null&&classic.size>0){
            Engine.Picks mix=new Engine.Picks(32);
            double reference=p.score(e.word[raw.ids[0]]);
            for(int j=0;j<classic.size;j++){
                int id=classic.ids[j],r=raw.rank(id);
                float nn=r>=0?raw.scores[r]:(float)(p.score(e.word[id])-reference);
                float neural=.5f*(nn+strength(letters(e.word[id])))+prior(ctx,id,mode);
                mix.add(id,blend*classic.scores[j]+(1-blend)*neural);
            }
            for(int j=0;j<raw.size;j++){
                int id=raw.ids[j];
                if(classic.rank(id)>=0)continue;
                float neural=.5f*(raw.scores[j]+strength(letters(e.word[id])))+prior(ctx,id,mode);
                mix.add(id,blend*(classic.scores[0]-7f)+(1-blend)*neural);
            }
            result=mix;
        }else{
            for(int j=0;j<raw.size;j++){
                int id=raw.ids[j];
                String word=e.word[id];
                float evidence=.5f*(raw.scores[j]+strength(letters(word)));
                float score=evidence+prior(ctx,id,mode);
                if(outline!=null){
                    float[] sample=e.personalPaths.get(profileKey(l,word));
                    if(sample!=null)score+=1.55f*similarity(outline,sample);
                }
                result.add(id,score);
            }
        }
        result.path=p;result.geometry=new float[result.size];
        for(int j=0;j<result.size;j++){
            int id=result.ids[j];
            result.geometry[j]=result.scores[j]-prior(ctx,id,mode);
        }
        if(refine && blend==0 && result.size>1)
            return new Alignment(l,p).adjust(e,mode,result);
        return result;
    }
}
