package dk.svale.ime;

import java.util.Locale;

/** English practice scores. Never stores the prompt or feeds it to a recognizer. */
final class LabSession {
    static final int MAX_POINTS=640;
    int words,correct,sentences,perfect;
    int fixed,spoiled,changedMisses;

    // A skipped or unfinished phrase keeps its original Wide predictions.
    void attempt(String target,String wide){
        words++;
        if(target.equals(wide))correct++;
    }

    void review(String[] targets,String[] before,String[] after){
        boolean exact=true;
        for(int i=0;i<targets.length;i++){
            boolean right=targets[i].equals(after[i]);
            exact&=right;
            if(before[i].equals(after[i]))continue;
            if(right){fixed++;correct++;}
            else if(targets[i].equals(before[i])){spoiled++;correct--;}
            else changedMisses++;
        }
        if(targets.length>1){
            sentences++;
            if(exact)perfect++;
        }
    }

    String score(){
        String summary=String.format(Locale.ROOT,"%d/%d words  ·  %.2f%%",correct,words,100.0*correct/words);
        if(sentences>0)summary+="\n"+perfect+"/"+sentences+" complete sentences correct";
        return summary;
    }

    static String tap(float x,float y){
        int row=(int)Math.floor(y/1.32f);
        if(row<0||row>=Engine.EN.length)return "?";
        String letters=Engine.EN[row];
        int col=(int)Math.floor(x-(10-letters.length())*.5f);
        return col>=0&&col<letters.length()?letters.substring(col,col+1):"?";
    }
}
