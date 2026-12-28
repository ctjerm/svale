package dk.svale.ime;
import java.io.*;
import java.util.*;
import static java.lang.Math.*;
public class Replay {
 static Random rand = new Random(1901);
 static Engine e;
 static Engine.Layout l;
 static double noise;
 static int n,hit,top3;static long elapsed;
 static int test(String word,String left,int mode,boolean verbose) {
  float[] x=new float[64],y=new float[64];int count=0,last=-1;
  for(char a:word.toCharArray()){
   int j=e.LETTERS.indexOf(a);
   if(j<0||j==last)continue;last=j;
   x[count]=(float)(l.kx[j]+noise*rand.nextGaussian());
   y[count++]=(float)(l.ky[j]+noise*rand.nextGaussian());
  }
  if(count<2)return 0;
  float[] xs=new float[1024],ys=new float[1024];int k=0;
  for(int i=1;i<count;i++){
   int m=1+(int)(e.dist(x[i]-x[i-1],y[i]-y[i-1])*4);
   for(int a=0;a<m;a++){
    float q=a/(float)m;
    xs[k]=x[i-1]+q*(x[i]-x[i-1]);ys[k++]=y[i-1]+q*(y[i]-y[i-1]);
   }
  }
  xs[k]=x[count-1];ys[k++]=y[count-1];
  if(noise>0)for(int j=1;j<k-1;j++){
    xs[j]=(xs[j-1]+xs[j]+xs[j+1])/3;ys[j]=(ys[j-1]+ys[j]+ys[j+1])/3;
  }
  long start=System.nanoTime();
  Engine.Picks p=l.swipe(xs,ys,k,left,mode);
  elapsed+=System.nanoTime()-start;
  int r=100;
  for(int i=0;i<p.size;i++)if(e.word[p.ids[i]].equals(word))r=i;
  if(verbose || (r>0&&n<60)){
   System.out.print(left+">"+word+": ");
   for(int i=0;i<min(4,p.size);i++)System.out.printf("%s %.2f  ",e.word[p.ids[i]],p.scores[i]);
   System.out.println();
  }
  n++;if(r==0)hit++;if(r<3)top3++;
  return r;
 }
 public static void main(String[] args)throws Exception{
  e=new Engine(new FileInputStream("assets/words.bin"),new FileInputStream("assets/context.bin"));
  if(args.length>0){
   Bench.load();e=Bench.e;
  }
  for(int mode:new int[]{0,1,2}){
   l=e.new Layout(mode==1);noise=0;
   if(mode==0)for(String line:new String[]{"as you can see","please make a better tool than this","this is a useful tool","i took the train","would it be possible to make","jeg vil gerne have en kop kaffe","hvordan går det med dig","i stedet for","swipe keyboard android autocorrect"}){
     String left="";
     for(String w:line.split(" ")){test(w,left,mode,true);left+=w+" ";}
   }
   for(double jitter:new double[]{0,.25,.40}){
    noise=jitter;n=hit=top3=0;elapsed=0;
    for(int i=0;i<1000;){
     int id=1+rand.nextInt(12000);
     if(e.freq(id,mode)==0||e.word[id].length()<2)continue;
     test(e.word[id],"",mode,false);i++;
    }
    System.out.printf("mode %d noise %.2f n %d top1 %.1f%% top3 %.1f%% ms/trace %.2f%n",mode,noise,n,100.*hit/n,100.*top3/n,elapsed/1e6/n);
   }
  }
 }
}
