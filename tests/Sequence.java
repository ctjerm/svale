package dk.svale.ime;
import java.io.*;
import java.util.*;
public class Sequence{
 static Engine e;
 static Engine.Layout l;
 static Phrases m;
 static int mode;
 static String demo(String s){
  String b="";Map<Integer,Engine.Picks> traces=new HashMap<>();
  for(String raw:s.split(" ")){
   if(!b.isEmpty())b+=" ";
   String w=raw.toLowerCase(Locale.ROOT).replace("'","");
   if(w.length()>1){
    float[] x=new float[w.length()],y=x.clone();int n=0;
    for(char a:w.toCharArray()){
      int pos=e.LETTERS.indexOf(a);if(pos<0)continue;
      x[n]=l.kx[pos];y[n++]=l.ky[pos];
    }
    Engine.Picks p=l.swipe(x,y,n,b,mode);traces.put(b.length(),p);
    b+=e.word[p.ids[0]];
   }else b+=raw;
   Phrases.Fix f=m.check(b,l,mode,traces);
   if(f!=null){
    System.out.println("  "+b+"  |  "+f);
    if(f.automatic){b=b.substring(0,f.offset)+f.text;traces.clear();}
   }
  }
  System.out.println(s+" => "+b);return b;
 }
 public static void main(String[] args)throws Exception{
  e=new Engine(new FileInputStream("assets/words.bin"),new FileInputStream("assets/context.bin"));
  m=new Phrases(e,new FileInputStream("assets/phrases.bin"));
  for(int mo=0;mo<2;mo++){
   mode=mo;l=e.new Layout(mode==1);
   for(String line:args)demo(line);
  }
 }
}
