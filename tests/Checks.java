package dk.svale.ime;
import java.io.*;
public class Checks {
 static Engine e;
 static void expect(String a,String b){
  if(!a.equals(b))throw new AssertionError("Expected "+b+", got "+a);
 }
 static void typo(String left,String typed,String wanted){
  expect(e.word[e.autocorrect(typed,left,0)],wanted);
 }
 public static void main(String[] args)throws Exception{
  e=new Engine(new FileInputStream("assets/words.bin"),new FileInputStream("assets/context.bin"),"Svaletek, Android, Åbrinken");
  expect(e.custom.get("svaletek"),"Svaletek");
  if(e.id("svaletek")<e.builtIn)throw new AssertionError();
  if(e.id("android")>=e.builtIn)throw new AssertionError();
  Engine.Layout l=e.new Layout(false);
  for(String s:new String[]{"svaletek","åbrinken","android"}){
   float[] x=new float[s.length()],y=x.clone();
   for(int j=0;j<x.length;j++){int idx=Engine.LETTERS.indexOf(s.charAt(j));x[j]=l.kx[idx];y[j]=l.ky[idx];}
   expect(e.word[l.swipe(x,y,x.length,"",0).ids[0]],s);
   e.personalize=false;
   if(e.id(s)>=e.builtIn&&e.freq(e.id(s),0)!=0)throw new AssertionError();
   e.personalize=true;
  }
  typo("","teh","the");typo("can ","yuo","you");typo("i ","dont","don't");typo("we ","shoudl","should");
  typo("will ","recieve","receive");typo("this ","tool","");typo("i ","took","");typo("a ","site","");
  typo("jeg ","vil","");typo("på ","dansk","");typo("","svaletek","");

  e.learned.put("teh",2);typo("","teh","");
  System.out.println("PASS: vocabulary, privacy filter, tap corrections, preservation and favorites");
 }
}
