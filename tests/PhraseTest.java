package dk.svale.ime;
import java.io.*;
public class PhraseTest extends Sequence {
 static void expect(String in,String out){
  Phrases.Fix f=m.check(in,l,mode,null);
  String got=f!=null&&f.automatic?in.substring(0,f.offset)+f.text:in;
  if(!out.equals(got))throw new AssertionError(in+" expected "+out+" got "+got);
 }
 static void swipe(String in,String out){
  String got=demo(in);
  if(!got.equals(out))throw new AssertionError(in+" expected "+out+" got "+got);
 }
 public static void main(String[] args)throws Exception{
  e=new Engine(new FileInputStream("assets/words.bin"),new FileInputStream("assets/context.bin"));
  m=new Phrases(e,new FileInputStream("assets/phrases.bin"));
  for(int mo=0;mo<2;mo++){
   mode=mo;l=e.new Layout(mode==1);
   expect("I, don't","I don't");
   expect("I ding junior id it works","I don't know if it works");
   expect("You ding junior id it works","You don't know if it works");
   expect("I believe if update those values","I believe it updates those values");
   expect("when uf doesn't add up","when it doesn't add up");
   expect("I wonder id it works","I wonder if it works");
   expect("I got it form the store","I got it from the store");
   expect("To much","Too much");
   expect("their is","there is");
   expect("better then this","better than this");
   for(String s:new String[]{"I don't know if it works","I agree","we went to school","I took the train","the weather is nice","I like their house","we will see if it works","He went to work","they know if it works","I like this","go to work","your right hand","It doesn't add up","I looked up the word","we don't know","we need a better tool","we need more than that","I don't think it corrects previous words","this is a useful tool"})expect(s,s);
   swipe("as you can see I ding junior id it works","as you can see I don't know if it works");
   swipe("I don't think if correct previous words when uf doesn't add up with the next word","I don't think it corrects previous words when it doesn't add up with the next word");
   swipe("I don't know if it works","I don't know if it works");
   swipe("their is","there is");
   swipe("please make a better tool than this","please make a better tool than this");
   e.learned.put("their",1);expect("their is","their is");e.learned.clear();
  }
  mode=2;l=e.new Layout(false);
  for(String s:new String[]{"jeg vil gerne have en kop kaffe","hvordan går det med dig","jeg ved ikke om det virker","det er et meget godt spørgsmål","vi er på vej","to much"})expect(s,s);
  System.out.println("PASS: mixed context, phrase repair, gesture replay, intentional spellings and unchanged controls");
 }
}
