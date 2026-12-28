package dk.svale.ime;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.*;

/** SentencePiece unigram segmentation for the English and Danish OPUS-MT packs. */
final class TranslationVocabulary {
    static final int SIZE=58930,PAD=SIZE-1,END=0;
    private final String[] words=new String[SIZE];
    private final float[] scores=new float[SIZE];
    private final Map<String,Integer> ids=new HashMap<>(65536);
    private int longest;

    TranslationVocabulary(ByteBuffer data){
        for(int i=0;i<SIZE;i++){
            int length=data.getShort()&0xffff;
            scores[i]=data.getFloat();
            byte[] token=new byte[length];data.get(token);
            words[i]=new String(token,StandardCharsets.UTF_8);
            if(scores[i]<=0){
                ids.put(words[i],i);
                longest=Math.max(longest,words[i].length());
            }
        }
    }

    int[] encode(String text){
        String source=Normalizer.normalize(text,Normalizer.Form.NFKC).trim().replaceAll("\\s+"," ");
        if(source.isEmpty())throw new IllegalArgumentException("Select text to translate.");
        source="▁"+source.replace(' ','▁');
        int n=source.length();
        float[] best=new float[n+1];
        Arrays.fill(best,Float.NEGATIVE_INFINITY);best[0]=0;
        int[] last=new int[n+1];
        for(int i=0;i<n;i++){
            if(!Float.isFinite(best[i]))continue;
            for(int j=i+1;j<=Math.min(i+longest,n);j++){
                Integer id=ids.get(source.substring(i,j));
                if(id!=null&&best[i]+scores[id]>best[j]){
                    best[j]=best[i]+scores[id];last[j]=id;
                }
            }
        }
        if(!Float.isFinite(best[n]))throw new IllegalArgumentException("Select text without unsupported symbols.");
        int[] result=new int[64];
        int pos=result.length;result[--pos]=END;
        for(int i=n;i>0;){
            if(pos==0)throw new IllegalArgumentException("Select a shorter phrase to translate.");
            int id=last[i];result[--pos]=id;i-=words[id].length();
        }
        return Arrays.copyOfRange(result,pos,result.length);
    }

    String decode(int[] tokens,int n){
        StringBuilder text=new StringBuilder();
        for(int j=0;j<n;j++){
            if(tokens[j]==1)throw new IllegalArgumentException("Translation contains an unknown word.");
            text.append(words[tokens[j]]);
        }
        String result=text.toString().replace('▁',' ').trim();
        if(result.isEmpty())throw new IllegalArgumentException("No translation available for this phrase.");
        return result;
    }
}
