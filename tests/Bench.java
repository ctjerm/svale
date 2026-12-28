package dk.svale.ime;
import java.io.*;
import java.util.*;
import static java.lang.Math.*;

/** Same-gesture replay. Labels only enter comparison AFTER all paths are scored. */
public class Bench {
    static Engine e;
    static Phrases phrases;
    static InputStream file(String name)throws IOException{return new FileInputStream("assets/"+name+".bin");}
    static void load()throws IOException{
        e=new Engine(file("words"),file("context"),"",file("extended"));
        e.motion=new Motion(e,file("motion"));
        phrases=new Phrases(e,file("phrases"));
        phrases.review=new Review(phrases,Engine.read(file("review")));
    }
    static String norm(String x){return x.toLowerCase(Locale.ROOT).replace("'","");}
    static int rank(String w,Engine.Picks p){
        for(int i=0;i<p.size;i++)if(norm(e.word[p.ids[i]]).equals(norm(w)))return i+1;
        return 999;
    }
    static class Seq{
        String raw="",done="",live="";
        final Map<Integer,Engine.Picks> traces=new HashMap<>();
        int change,ask;
        void accept(Engine.Picks p,Engine.Layout layout,int mode){
            String word=p.size==0?"?":e.word[p.ids[0]];
            if(!raw.isEmpty())raw+=" ";raw+=word;
            if(!live.isEmpty())live+=" ";
            if(live.length()+word.length()>108){done+=live;live="";traces.clear();}
            traces.put(live.length(),p);
            live+=word;
            Phrases.Fix f=phrases.check(live,layout,mode,traces);
            if(f!=null){
                if(f.automatic){done+=live.substring(0,f.offset)+f.text+" ";live="";traces.clear();change++;}
                else ask++;
            }
        }
        String text(){return (done+live).trim();}
    }
    static class Item{
        String uid,target;int first,second,ten,classic10,elapsed;
    }
    static int fixed=0,broken=0,wrong=0,firsts=0,finals=0,runs=0,offers=0,eligible=0;
    static void report(List<Item> items,Seq s,PrintWriter out){
        if(items.isEmpty())return;
        String[] now=s.text().split(" "),was=s.raw.split(" ");
        if(now.length!=items.size())throw new AssertionError(s.text());
        runs+=s.change;offers+=s.ask;
        for(int i=0;i<items.size();i++){
            Item a=items.get(i);boolean from=norm(a.target).equals(norm(was[i])),to=norm(a.target).equals(norm(now[i]));
            if(from)firsts++;if(to)finals++;
            if(!from&&to)fixed++;else if(from&&!to)broken++;
            else if(!from&&!to&&!norm(was[i]).equals(norm(now[i])))wrong++;
            if(i+1<items.size())eligible++;
            out.println(a.uid+" "+a.first+" "+a.second+" "+(from?1:0)+" "+(to?1:0)+" "+a.elapsed);
        }
    }
    public static void main(String[] args)throws Exception{
        load();
        Engine.Layout layout=e.new Layout(true);
        List<Item> items=new ArrayList<>();
        int[] acc=new int[8];int count=0,taps=0;String last="";
        Seq s=new Seq();
        try(BufferedReader br=new BufferedReader(new FileReader(args[0]));PrintWriter out=new PrintWriter(args[1])){
            String line;
            while((line=br.readLine())!=null){
                String[] row=line.split("\t");String uid=row[0];
                if(!row[1].equals(last)){
                    report(items,s,out);items.clear();s=new Seq();last=row[1];
                }
                String[] fields=row[3].split(" ");int cap=fields.length/3,h=0;
                float[] xs=new float[cap],ys=new float[cap];long[] ts=new long[cap];
                boolean tap=true;
                for(int j=0;j<cap;j++){
                    float a=Float.parseFloat(fields[3*j]),b=Float.parseFloat(fields[3*j+1]);
                    if(h>0&&Engine.sq(xs[h-1]-a)+Engine.sq(ys[h-1]-b)<.001f)continue;
                    xs[h]=a;ys[h]=b;ts[h++]=Long.parseLong(fields[3*j+2]);
                    if(Engine.sq(a-xs[0])+Engine.sq((b-ys[0])/1.32f)>.43f)tap=false;
                }
                Item it=new Item();it.uid=uid;
                Engine.Picks old,fresh,withContext;
                if(tap){taps++;old=fresh=withContext=new Engine.Picks(1);}
                else{
                    old=layout.classic(xs,ys,h,"",1);
                    long start=System.nanoTime();
                    fresh=layout.swipe(xs,ys,ts,h,"",1);
                    it.elapsed=(int)((System.nanoTime()-start)/1000);
                    String left=s.text();
                    withContext=left.isEmpty()?fresh:layout.swipe(xs,ys,ts,h,left+" ",1);
                }
                s.accept(withContext,layout,1);
                it.target=row[2];
                it.first=rank(it.target,old);it.second=rank(it.target,fresh);
                if(it.first==1)acc[0]++;if(it.first<=3)acc[1]++;if(it.first<=10)acc[2]++;
                if(it.second==1)acc[3]++;if(it.second<=3)acc[4]++;if(it.second<=10)acc[5]++;
                if(it.second==1&&it.first!=1)acc[6]++;if(it.first==1&&it.second!=1)acc[7]++;
                items.add(it);count++;
            }
            report(items,s,out);
        }
        System.out.printf(Locale.ROOT,"%d targets, %d paths below tap threshold counted as misses%n",count,taps);
        System.out.println("Classic and new (top 1/3/10), wins, losses "+Arrays.toString(acc));
        for(int i=0;i<6;i++)System.out.printf(Locale.ROOT,"%.3f%% ",100.*acc[i]/count);
        System.out.printf(Locale.ROOT,"%nStreaming first pass %d (%.3f%%), after review %d (%.3f%%)%n",firsts,100.*firsts/count,finals,100.*finals/count);
        System.out.printf("Eligible %d proposals %d auto %d fixed %d spoiled %d wrong-to-wrong %d%n",eligible,offers,runs,fixed,broken,wrong);
    }
}
