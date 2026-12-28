package dk.svale.ime;
import java.io.*;
import java.util.*;
import static java.lang.Math.*;
public class MeaningChecks extends Bench {
    public static void main(String[] args)throws Exception{
        Meaning m=new Meaning(file("meaning"),new FileInputStream("assets/pieces.txt"));
        int n=0;float diff=0;
        try(BufferedReader br=new BufferedReader(new FileReader("tests/fixtures/meaning_float.txt"))){
            String line;while((line=br.readLine())!=null){
                String[] parts=line.split("[|]"),words=parts[0].split(" "),c=parts[1].split(" "),f=parts[2].split(" ");
                int i=Arrays.asList(words).indexOf("_");
                float[] z=m.masked(words,i);
                for(int j=0;j<c.length;j++){
                    float a=m.logit(z,m.id(c[j]));
                    float b=Float.parseFloat(f[j]);
                    diff=max(diff,abs(a-b));n++;
                }
            }
        }
        System.out.println("Masked logits compared "+n+", maximum absolute error "+diff);
        if(n!=20||!(diff<.28f))throw new AssertionError("Check quantized model export");
        load();
        Engine.Layout l=e.new Layout(true);
        Random rand=new Random(345678);
        int changed=0,comparisons=0;
        for(int mode=0;mode<3;mode++){
            l=e.new Layout(mode==1);
            for(int i=0;i<120;i++){
                int count=2+rand.nextInt(52);
                float[] x=new float[count],y=new float[count];long[] ts=new long[count];
                for(int j=0;j<count;j++){
                    x[j]=5+3*(float)sin(.13*j+i);y[j]=2+1.4f*(float)cos(.18*j+1.8*i);ts[j]=j*10;
                }
                Engine.Picks z=l.version(x,y,ts,count,"",mode,false),u=l.version(x,y,ts,count,"",mode,true);
                if(u.size!=z.size)throw new AssertionError("Hypotheses changed");
                for(int j=0;j<z.size;j++){
                    int old=z.rank(u.ids[j]);
                    if(old<0||!(abs(z.scores[old]-u.scores[j])<=3.50001f))throw new AssertionError("Adjustment bound");
                    if(z.geometry!=null&&u.geometry[j]!=z.geometry[old])throw new AssertionError("Evidence changed");
                    if(j>0&&u.scores[j]>u.scores[j-1])throw new AssertionError("Unsorted");
                    if(z.scores[old]!=u.scores[j])changed++;
                    comparisons++;
                }
            }
        }
        if(changed==0)throw new AssertionError("Refinement inactive");
        System.out.println("PASS: masked model, re-ranking on three layouts, evidence preservation, sorted bounded shifts. Scores changed "+changed+" / "+comparisons);
    }
}
