package dk.svale.ime;
import java.util.*;
import static java.lang.Math.*;
class Scenarios {
    static Engine e;
    static Phrases m;
    static Engine.Layout layout;
    static int mode;
    static Engine.Picks perform(String word,String left,int samples,float offset){
        float[] x=new float[640],y=x.clone();long[] t=new long[x.length];int n=0,last=-1;
        for(char symbol:word.toCharArray()){
            int k=Engine.LETTERS.indexOf(symbol);
            if(k<0||k==last)continue;last=k;
            float a=layout.kx[k]+offset,b=layout.ky[k];
            if(n!=0){
                float xx=x[n-1],yy=y[n-1];int mid=Math.round(samples*Engine.dist(a-xx,b-yy));
                for(int j=1;j<mid;j++){
                    x[n]=xx+j*(a-xx)/mid;y[n]=yy+j*(b-yy)/mid;t[n]=n*15;n++;
                }
            }
            x[n]=a;y[n]=b;t[n]=n*15;n++;
        }
        return layout.swipe(x,y,t,n,left,mode);
    }
    static void run(String prompt,int samples){
        Map<Integer,Engine.Picks> traces=new HashMap<>();
        String live="";
        for(String word:prompt.split(" ")){
            if(!live.isEmpty())live+=" ";
            if(word.length()>1){
                Engine.Picks p=perform(word,live,samples,0);
                if(p.size==0) throw new AssertionError(word);
                traces.put(live.length(),p);
                live+=e.word[p.ids[0]];
            }else live+=word;
            Phrases.Fix f=m.check(live,layout,mode,traces);
            if(f!=null)System.out.println("  "+live+"  "+f);
        }
        System.out.println(mode+" "+samples+" "+prompt+" => "+live);
    }
    public static void main(String[] args)throws Exception{
        Bench.load();e=Bench.e;m=Bench.phrases;
        for(int lang:new int[]{0,1,2}){
            mode=lang;layout=e.new Layout(mode==1);
            for(String prompt:mode==2?new String[]{"jeg ved ikke om det virker","hvordan går det med dig","vi skal snart hjem igen","må jeg få en kop kaffe"}:new String[]{"to much","i don't know if it works","it would be more effective","i don't think it corrects previous words","i ding junior id it works","we went to school","the approximate swipe is also relevant to remember","what do you propose","their is","as you can see"}){
                run(prompt,0);run(prompt,4);
            }
        }
    }
}
