package dk.svale.ime;

import java.io.*;
import java.util.*;
import static java.lang.Math.*;

/** Pure Java for training diagnostics and replay. Key units are relative to the current layout. */
public final class Engine {
    static final int N=28,D=32;
    static final String[] EN={"qwertyuiop","asdfghjkl","zxcvbnm"}, DA={"qwertyuiopå","asdfghjklæø","zxcvbnm"};
    static String[] rows(int mode){return mode==1?EN:DA;}
    static final String LETTERS="abcdefghijklmnopqrstuvwxyzæøå";
    final int count,hidden,builtIn,classicCount;
    Motion motion;
    Recovery recovery;
    FastStroke fastStroke;
    FirstRanker firstRanker;
    final Map<String,float[]> personalPaths=new HashMap<>();
    final Map<String,String> custom=new LinkedHashMap<>();
    final boolean[] isCustom;
    final boolean hasCustom;
    boolean personalize=true;
    final String[] word;
    final byte[] en,da,weights,pairVal;
    final int[] embed,hash,pairStart,pairTo;
    final int[] first=new int[29],sizes=new int[24];
    final int[] nextLetter,nextLength;
    final HashMap<String,Integer> learned=new HashMap<>();
    static final float[] SCALE={1,.68f,.4f,.30f,.22f};
    static byte[] read(InputStream is) throws IOException {
        try(InputStream s=is;ByteArrayOutputStream o=new ByteArrayOutputStream()){
            byte[] buf=new byte[32768]; int len;
            while((len=s.read(buf))!=-1)o.write(buf,0,len);
            return o.toByteArray();
        }
    }
    public Engine(InputStream list,InputStream model) throws IOException {this(list,model,"");}
    public Engine(InputStream list,InputStream model,String extras) throws IOException {this(list,model,extras,null);}
    public Engine(InputStream list,InputStream model,String extras,InputStream extended) throws IOException {
        for(String s:extras.split("[,\\s]+")){
            String w=s.toLowerCase(Locale.ROOT);
            if(w.matches("[a-zæøå]{2,23}")&&custom.size()<128)custom.put(w,s);
        }
        weights=read(model); hidden=weights.length/(D*4);
        DataInputStream in=new DataInputStream(new ByteArrayInputStream(read(list)));
        DataInputStream more=extended==null?null:new DataInputStream(new ByteArrayInputStream(read(extended)));
        classicCount=in.readInt()+1;
        builtIn=classicCount+(more==null?0:more.readInt());count=builtIn+custom.size();
        word=new String[count];word[0]="";
        en=new byte[count];da=new byte[count];embed=new int[count];hash=new int[count>115000?1<<19:1<<18];
        isCustom=new boolean[count];
        hasCustom=!custom.isEmpty();
        Iterator<String> extra=custom.keySet().iterator();
        for(int i=1;i<count;i++){
            if(i<classicCount){
                word[i]=in.readUTF();en[i]=in.readByte();da[i]=in.readByte();embed[i]=in.readUnsignedShort();
            }else if(i<builtIn){
                word[i]=more.readUTF();en[i]=more.readByte();da[i]=more.readByte();
            }else{
                String cw=extra.next();
                int existing=id(cw);
                if(existing!=0){isCustom[existing]=true;continue;}
                word[i]=cw;
                en[i]=da[i]=99;
                isCustom[i]=true;
            }
            int h=word[i].hashCode()&(hash.length-1);
            while(hash[h]!=0)h=(h+1)&(hash.length-1);
            hash[h]=i;
        }
        nextLetter=new int[count];nextLength=new int[count];
        for(int i=count-1;i>0;i--){
            if(word[i]==null||i>=classicCount&&i<builtIn)continue;
            int a=LETTERS.indexOf(word[i].charAt(0)),length=word[i].length();
            nextLetter[i]=first[a];first[a]=i;
            nextLength[i]=sizes[length];sizes[length]=i;
        }
        int p=in.readInt();pairStart=new int[count+1];pairTo=new int[p];pairVal=new byte[p];
        for(int i=0;i<p;i++){
            pairStart[in.readInt()+1]++;pairTo[i]=in.readInt();pairVal[i]=in.readByte();
        }
        for(int i=1;i<=count;i++)pairStart[i]+=pairStart[i-1];
    }
    int id(String w){
        int h=w.hashCode()&(hash.length-1);
        while(hash[h]!=0){if(word[hash[h]].equals(w))return hash[h];h=(h+1)&(hash.length-1);}
        return 0;
    }
    boolean isCustom(int i){return hasCustom&&i>0&&i<count&&isCustom[i];}
    int freq(int i,int mode){
        if(i<=0||i>=count||word[i]==null)return 0;
        if(i>=builtIn)return personalize?(mode==1?en[i]&255:mode==2?da[i]&255:max(en[i]&255,da[i]&255)):0;
        int base=mode==1?en[i]&255:mode==2?da[i]&255:max(en[i]&255,da[i]&255);
        if(hasCustom&&personalize&&isCustom[i]&&base<99)return 99;
        return base;
    }
    // Only the visible alternatives change. Preserve legitimate frequent doubles
    // and words taught or chosen by the user, even if they look expressive.
    boolean stretched(int top,int alt,int mode){
        if(top<=0||alt<=0||alt>=builtIn||freq(alt,mode)>50||freq(top,mode)<80)return false;
        String s=word[top],w=word[alt];
        if(w.length()<=s.length()||personalize&&(custom.containsKey(w)||learned.containsKey(w)
            ||personalPaths.containsKey((mode==1?"e.":"d.")+w)))return false;
        int i=0;
        for(int k=0;k<w.length();k++){
            char c=w.charAt(k);
            if(i<s.length()&&s.charAt(i)==c)i++;
            else if(k==0||w.charAt(k-1)!=c)return false;
        }
        return i==s.length();
    }
    float lift(int a,int b){
        if(a==0||b==0)return 0;
        int i=Arrays.binarySearch(pairTo,pairStart[a],pairStart[a+1],b);
        return i<0?0:pairVal[i]/22f;
    }
    final class Context {
        final float[] state=new float[D];
        int prev;float language;
        Context(String left){
            left=left.toLowerCase(Locale.ROOT).replace('’','\'');
            int pos=left.length();
            for(int j=0;j<5;j++){
                while(pos>0 && " \t,;:\"()".indexOf(left.charAt(pos-1))>=0)pos--;
                int end=pos;
                while(pos>0 && letter(left.charAt(pos-1)))pos--;
                if(end==pos)break;
                int a=id(left.substring(pos,end));
                if(j==0)prev=a;
                if(a==0)break;
                language+=max(-1,min(1,(freq(a,1)-freq(a,2))/28f))*SCALE[j];
                if(embed[a]==0)break;
                int off=(min(2,j)*hidden+embed[a])*D;
                for(int k=0;k<D;k++)state[k]+=weights[off+k]*SCALE[j]/3969f;
            }
        }
        float neural(int b){
            if(prev==0||embed[b]==0)return 0;
            int off=(3*hidden+embed[b])*D;
            float v=0;
            for(int k=0;k<D;k++)v+=state[k]*weights[off+k];
            return max(-4f,min(4f,v));
        }
        float fit(int b){return neural(b)*.50f*Math.min(1f,Math.max(.25f,(freq(b,0)-70)/28f))+lift(prev,b)*.54f;}
        float prior(int i,int mode){
            int f=freq(i,mode);
            if(f==0)return -100;
            float correction=0;
            if(mode==0){
                float lang=max(-1f,min(1f,language+.18f));
                if(lang>0 && freq(i,1)<f)correction=-min(1.75f,(f-freq(i,1))*.08f)*lang;
                if(lang<0 && freq(i,2)<f)correction=min(1.75f,(f-freq(i,2))*.08f)*lang;
            }
            Integer boost=personalize?learned.get(word[i]):null;
            if(personalize&&custom.containsKey(word[i]))correction+=2.0f;
            return (f-80)*.054f+correction+fit(i)+(boost==null?0:min(2.0f,.65f*boost));
        }
    }
    static boolean letter(char c){return Character.isLetter(c)||c=='\''||c=='’';}
    static String prefix(String text){
        int i=text.length();while(i>0&&letter(text.charAt(i-1)))i--;
        return text.substring(i);
    }
    static final class Picks {
        Motion.Path path;
        float[] geometry;
        int rank(int id){for(int i=0;i<size;i++)if(ids[i]==id)return i;return -1;}
        int size;final int[] ids;final float[] scores;
        Picks(int n){ids=new int[n];scores=new float[n];}
        void add(int i,float s){
            if(size==ids.length && s<=scores[size-1])return;
            int pos=min(size,ids.length-1);
            while(pos>0&&scores[pos-1]<s){
                scores[pos]=scores[pos-1];ids[pos]=ids[pos-1];pos--;
            }
            ids[pos]=i;scores[pos]=s;if(size<ids.length)size++;
        }
    }
    // Linear resampling by distance makes the trace insensitive to finger speed.
    static float resample(float[] x,float[] y,int n,float[] u,float[] v){
        float len=0;
        for(int i=1;i<n;i++)len+=dist(x[i]-x[i-1],y[i]-y[i-1]);
        u[0]=x[0];v[0]=y[0];u[N-1]=x[n-1];v[N-1]=y[n-1];
        float offset=0;int t=1;
        for(int i=1;i<n;i++){
            float dx=x[i]-x[i-1],dy=y[i]-y[i-1],d=dist(dx,dy);
            while(d>0 && t<N-1 && len*t/(N-1)<=offset+d){
                float q=(len*t/(N-1)-offset)/d;
                u[t]=x[i-1]+dx*q;v[t++]=y[i-1]+dy*q;
            }
            offset+=d;
        }
        while(t<N-1){u[t]=x[n-1];v[t++]=y[n-1];}
        return len;
    }
    static float dist(float x,float y){return (float)sqrt(x*x+y*y);}
    static float sq(float x){return x*x;}
    final class Layout {
        final boolean english;
        final float[] kx=new float[29],ky=new float[29],length=new float[count];
        final byte[] curve=new byte[(classicCount+custom.size())*N*2];
        int offset(int id){return (id>=builtIn?id-builtIn+classicCount:id)*N*2;}
        final int[] head=new int[29*29],next=new int[count];
        Layout(boolean english){
            this.english=english;
            String[] r=english?EN:DA;
            for(int j=0;j<3;j++)for(int k=0;k<r[j].length();k++){
                int a=LETTERS.indexOf(r[j].charAt(k));
                kx[a]=k+.5f+(r[0].length()-r[j].length())*.5f;ky[a]=(j+.5f)*1.32f;
            }
            float[] x=new float[32],y=new float[32],u=new float[N],v=new float[N];
            for(int i=count-1;i>0;i--){
                if(word[i]==null||i>=classicCount&&i<builtIn||english && en[i]==0)continue;
                int start=-1,end=-1,n=0;
                String w=word[i];
                for(int j=0;j<w.length();j++){
                    int a=LETTERS.indexOf(w.charAt(j));
                    if(a<0||a==end)continue;
                    if(english&&a>=26){n=0;break;}
                    if(start<0)start=a;
                    x[n]=kx[a];y[n++]=ky[a];end=a;
                }
                if(n<2)continue;
                int b=start*29+end;
                next[i]=head[b];head[b]=i;
                length[i]=resample(x,y,n,u,v);
                for(int j=0;j<N;j++){
                    int off=offset(i)+j*2;
                    curve[off]=(byte)round(u[j]*12);curve[off+1]=(byte)round(v[j]*12);
                }
            }
        }
        // Filter by endpoint buckets, then coarse template distance, then banded dynamic time warping.
        Picks swipe(float[] x,float[] y,int n,String left,int mode){
            return swipe(x,y,null,n,left,mode);
        }
        Picks swipe(float[] x,float[] y,long[] t,int n,String left,int mode){
            return version(x,y,t,n,left,mode,false);
        }
        Picks version(float[] x,float[] y,long[] t,int n,String left,int mode,boolean refine){
            if(motion!=null&&n>=2)return motion.predict(this,x,y,t,n,left,mode,refine);
            return classic(x,y,n,left,mode);
        }
        Picks classic(float[] x,float[] y,int n,String left,int mode){
            float[] u=new float[N],v=new float[N];
            float len=resample(x,y,n,u,v);
            Context ctx=new Context(left);
            Picks shortList=new Picks(112),result=new Picks(10);
            float[] start=new float[29],end=new float[29];
            for(int k=0;k<29;k++){
                start[k]=sq(kx[k]-x[0])+sq(ky[k]-y[0]);
                end[k]=sq(kx[k]-x[n-1])+sq(ky[k]-y[n-1]);
            }
            for(int j=0;j<N;j++){u[j]*=12;v[j]*=12;}
            for(int a=0;a<29;a++)if(start[a]<2.25f)
                for(int b=0;b<29;b++)if(end[b]<2.56f)
                    for(int i=head[a*29+b];i!=0;i=next[i]){
                        int f=freq(i,mode);
                        if(f==0||length[i]>len*2.2f+3||len>length[i]*1.65f+3)continue;
                        float error=0;int off=offset(i);
                        for(int j=2;j<N;j+=3)
                            error+=sq(u[j]-curve[off+j*2])+sq(v[j]-curve[off+j*2+1]);
                        float cost=error/1296f+.24f*(start[a]+end[b])+.4f*sq((len-length[i])/(3+len*.24f));
                        shortList.add(i,.002f*(f-80)-cost);
                    }
            float[] old=new float[N+1],now=new float[N+1];
            for(int p=0;p<shortList.size;p++){
                int i=shortList.ids[p],offset=offset(i);
                float se=sq(u[0]-curve[offset])+sq(v[0]-curve[offset+1]);
                float ee=sq(u[N-1]-curve[offset+N*2-2])+sq(v[N-1]-curve[offset+N*2-1]);
                Arrays.fill(old,1e8f);old[0]=0;
                for(int j=1;j<=N;j++){
                    int lo=max(1,j-5),hi=min(N,j+5);
                    now[lo-1]=1e8f;
                    if(hi<N)now[hi+1]=1e8f;
                    for(int k=lo;k<=hi;k++){
                        int o=offset+k*2-2;
                        float d=sq(u[j-1]-curve[o])+sq(v[j-1]-curve[o+1]);
                        now[k]=min(old[k-1],min(old[k],now[k-1])+5f)+min(430f,d);
                    }
                    float[] t=now;now=old;old=t;
                }
                float shape=old[N]/(144f*N);
                float diff=(len-length[i])/(1.3f+.135f*length[i]);
                float cost=(se*2.65f+ee*2.1f)/144f+shape*15.0f+1.55f*diff*diff;
                result.add(i,ctx.prior(i,mode)-cost);
            }
            return result;
        }
    }
    Picks complete(String stem,String left,int mode){
        Context c=new Context(left);
        Picks p=new Picks(6);
        if(stem.isEmpty())return p;
        int letter=LETTERS.indexOf(stem.charAt(0));if(letter<0)return p;
        for(int i=first[letter];i>0;i=nextLetter[i]){
            String w=word[i];
            if(w.length()>stem.length()&&w.startsWith(stem)&&freq(i,mode)>0)
                p.add(i,c.prior(i,mode)-.1f*(w.length()-stem.length()));
        }
        return p;
    }
    Picks corrections(String s,String left,int mode){
        Context c=new Context(left);
        Picks p=new Picks(5);
        if(s.length()<2||s.length()>22)return p;
        for(int len=s.length()-1;len<=s.length()+1;len++)for(int i=sizes[len];i>0;i=nextLength[i]){
            if(freq(i,mode)==0)continue;
            String w=word[i];
            if(abs(w.length()-s.length())>1 || w.equals(s))continue;
            int j=0,k=min(s.length(),w.length());
            while(j<k&&w.charAt(j)==s.charAt(j))j++;
            float penalty=0;
            if(w.length()==s.length()){
                if(!w.regionMatches(j+1,s,j+1,k-j-1)){
                    if(j+1>=k||w.charAt(j)!=s.charAt(j+1)||w.charAt(j+1)!=s.charAt(j)||!w.regionMatches(j+2,s,j+2,k-j-2))continue;
                    penalty=-1;
                }else penalty=1;
            }else{
                String a=w.length()>s.length()?w:s,b=w.length()>s.length()?s:w;
                if(!a.regionMatches(j+1,b,j,k-j))continue;
                penalty=a.charAt(j)=='\''?-1.5f:.25f;
            }
            p.add(i,c.prior(i,mode)-penalty);
        }
        return p;
    }
    boolean plausibleTypo(String s,int mode){
        return freq(id(s),mode)<67 || " dont doesnt isnt arent didnt havent couldnt wouldnt shouldnt wont cant im ive youre theyre thats ".contains(" "+s+" ");
    }
    int autocorrect(String s,String left,int mode){
        if(!plausibleTypo(s,mode)||personalize&&(learned.containsKey(s)||custom.containsKey(s)))return 0;
        Picks p=corrections(s,left,mode);
        if(p.size==0||p.scores[0]<=1.35f||p.size>1&&p.scores[0]-p.scores[1]<=1.25f)return 0;
        int known=id(s),answer=p.ids[0];
        if(known!=0){
            String alt=word[answer];
            boolean apostrophe=alt.contains("'")&&alt.replace("'","").equals(s);
            boolean transposed=false;
            if(alt.length()==s.length()){
                int i=0;while(i<s.length()&&alt.charAt(i)==s.charAt(i))i++;
                transposed=i+1<s.length()&&alt.charAt(i+1)==s.charAt(i)&&alt.charAt(i)==s.charAt(i+1);
            }
            if(!apostrophe&&(!transposed||freq(answer,mode)<freq(known,mode)+22))return 0;
            if(p.scores[0]-new Context(left).prior(known,mode)<2.4f)return 0;
        }
        return answer;
    }
}
