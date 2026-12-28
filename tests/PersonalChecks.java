package dk.svale.ime;
public class PersonalChecks extends Bench {
    public static void main(String[] args)throws Exception {
        e=new Engine(file("words"),file("context"),"Svaletek, Android, Åbrinken",file("extended"));
        e.motion=new Motion(e,file("motion"));
        for(int mode=0;mode<3;mode++){
            Engine.Layout l=e.new Layout(mode==1);
            for(String w:new String[]{"svaletek",mode==1?"android":"åbrinken"}){
                int n=w.length();float[] x=new float[n],y=x.clone();long[] t=new long[n];
                for(int i=0;i<n;i++){int j=Engine.LETTERS.indexOf(w.charAt(i));x[i]=l.kx[j];y[i]=l.ky[j];t[i]=i*40;}
                int id=e.id(w);
                for(boolean allow:new boolean[]{true,false}){
                    e.personalize=allow;
                    for(Engine.Picks p:new Engine.Picks[]{l.classic(x,y,n,"",mode),l.version(x,y,t,n,"",mode,true),l.swipe(x,y,t,n,"",mode),l.swipe(x,y,n,"",mode)}){
                        if(allow && p.rank(id)!=0)throw new AssertionError(w+" expected first, mode "+mode);
                        if(!allow&&id>=e.builtIn&&p.rank(id)>=0)throw new AssertionError("Private session returned personal vocabulary");
                    }
                }
            }
        }
        System.out.println("PASS: expanded dictionary, custom words across layouts, private fields, timed and sparse paths");
    }
}
