package dk.svale.ime;

import java.util.Locale;
import static java.lang.Math.*;

/** Align only after recognition. Totals retain counts, never words or gestures. */
final class PhraseScore {
    int words,matched,missed,extra,wrong,phrases,perfect;

    static PhraseScore compare(String[] target,String output){
        String text=output.trim();
        String[] result=text.isEmpty()?new String[0]:text.split(" +");
        int n=target.length,m=result.length;
        int[][] edits=new int[n+1][m+1],matches=new int[n+1][m+1];
        for(int i=1;i<=n;i++)edits[i][0]=i;
        for(int j=1;j<=m;j++)edits[0][j]=j;
        for(int i=1;i<=n;i++)for(int j=1;j<=m;j++){
            boolean same=target[i-1].equals(result[j-1]);
            int diagonal=edits[i-1][j-1]+(same?0:1);
            int drop=edits[i-1][j]+1,insert=edits[i][j-1]+1;
            int best=min(diagonal,min(drop,insert));
            edits[i][j]=best;
            // Among minimum-edit alignments prefer the one matching more intended words.
            int hits=diagonal==best?matches[i-1][j-1]+(same?1:0):0;
            if(drop==best)hits=max(hits,matches[i-1][j]);
            if(insert==best)hits=max(hits,matches[i][j-1]);
            matches[i][j]=hits;
        }
        PhraseScore score=new PhraseScore();
        score.words=n;
        score.matched=matches[n][m];
        // Unmatched intended words account for every edit except insertions.
        score.extra=edits[n][m]-(n-score.matched);
        score.missed=n+score.extra-m;
        score.wrong=n-score.matched-score.missed;
        score.phrases=1;
        score.perfect=edits[n][m]==0?1:0;
        return score;
    }

    void include(PhraseScore next){
        words+=next.words;
        matched+=next.matched;
        missed+=next.missed;
        extra+=next.extra;
        wrong+=next.wrong;
        phrases+=next.phrases;
        perfect+=next.perfect;
    }

    String summary(){
        return String.format(Locale.ROOT,
            "%d/%d words matched  ·  %.2f%%\n%d missing  ·  %d extra  ·  %d wrong\n%.2f%% word error rate  ·  %d/%d exact phrases",
            matched,words,100.0*matched/words,missed,extra,wrong,100.0*(missed+extra+wrong)/words,perfect,phrases);
    }
}
