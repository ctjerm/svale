package dk.svale.ime;

import java.io.*;
import java.util.*;
import static java.nio.charset.StandardCharsets.US_ASCII;

/** Static word counts indexed by the keys a swipe visits, including alternate spellings. */
final class WordIndex {
    private static final int BUCKETS=1<<19;
    private final int[] offsets=new int[BUCKETS+1];
    private final byte[] data;

    WordIndex(DataInputStream d)throws IOException{this(d,false);}

    // On the IME worker filter one bucket at a time. Never allocate the full lab list.
    WordIndex(DataInputStream d,boolean compact)throws IOException{
        if(d.readInt()!=0x53564C31||d.readInt()!=BUCKETS)throw new IOException("Unknown English word list");
        byte[] index=new byte[BUCKETS*4];
        d.readFully(index);
        java.nio.ByteBuffer.wrap(index).asIntBuffer().get(offsets,1,BUCKETS);
        int size=offsets[BUCKETS];
        if(size<0||size>32000000)throw new IOException("Invalid English word list size "+size);
        data=new byte[compact?Math.min(size,13*1024*1024):size];
        if(!compact)d.readFully(data);
        int start=0,kept=0;
        for(int i=1;i<=BUCKETS;i++){
            int end=offsets[i],length=end-start;
            if(end<start||end>size||length>data.length-kept)throw new IOException("Invalid English word bucket "+i);
            if(compact)d.readFully(data,kept,length);
            start=end;
            int p=kept;
            end=kept+length;
            while(p<end){
                if(p+2>end||data[p+1]<2||data[p+1]>23)throw new IOException("Invalid English word at "+p);
                int bytes=2+data[p+1];
                if(p+bytes>end)throw new IOException("Truncated English word at "+end);
                if(!compact||data[p]>=4){
                    if(p!=kept)System.arraycopy(data,p,data,kept,bytes);
                    kept+=bytes;
                }
                p+=bytes;
            }
            offsets[i]=kept;
        }
    }

    // A held key cannot tell us whether the writer intended a repeated letter.
    private static String keys(String word){
        StringBuilder text=new StringBuilder();
        char last=0;
        for(int i=0;i<word.length();i++){
            char c=word.charAt(i);
            if(c<'a'||c>'z'||c==last)continue;
            text.append(c);last=c;
        }
        return text.toString();
    }

    int frequency(String word){
        int bucket=keys(word).hashCode()&(BUCKETS-1);
        for(int i=offsets[bucket];i<offsets[bucket+1];i+=data[i+1]+2){
            if(data[i+1]!=word.length())continue;
            int k=0;
            while(k<word.length()&&data[i+2+k]==word.charAt(k))k++;
            if(k==word.length())return data[i];
        }
        return 0;
    }

    // The test-side exporter builds a much smaller exact-match list for the IME.
    void forEach(java.util.function.BiConsumer<String,Integer> accept){
        for(int p=0;p<offsets[BUCKETS];p+=2+data[p+1])
            accept.accept(new String(data,p+2,data[p+1],US_ASCII),(int)data[p]);
    }

    private void find(char[] text,int n,Set<String> out){
        int hash=0;
        for(int i=0;i<n;i++)hash=31*hash+text[i];
        int bucket=hash&(BUCKETS-1);
        outer: for(int i=offsets[bucket];i<offsets[bucket+1];i+=data[i+1]+2){
            int length=data[i+1];
            if(length<n)continue;
            int k=0,last=0;
            for(int j=0;j<length;j++){
                int c=data[i+2+j];
                if(c<'a'||c>'z'||c==last)continue;
                if(k>=n||text[k++]!=c)continue outer;
                last=c;
            }
            if(k==n)out.add(new String(data,i+2,length,US_ASCII));
        }
    }

    void matchKeys(String word,Set<String> out){
        char[] chars=keys(word).toCharArray();
        if(chars.length>=2&&chars.length<=23)find(chars,chars.length,out);
    }

    Set<String> alternatives(String word){
        Set<String> result=new LinkedHashSet<>();
        char[] keys=keys(word).toCharArray();
        int n=keys.length;
        if(n<2||n>23)return result;
        find(keys,n,result);
        // A one-key edit produces too many unrelated options for short swipes.
        if(n<5)return result;
        char[] work=new char[n+1];
        for(int i=0;i<=n;i++){
            System.arraycopy(keys,0,work,0,i);
            if(i<n){
                System.arraycopy(keys,i+1,work,i,n-i-1);
                find(work,n-1,result);
                System.arraycopy(keys,i+1,work,i+1,n-i-1);
                for(char c='a';c<='z';c++){
                    work[i]=c;
                    if(c!=keys[i])find(work,n,result);
                }
            }
            System.arraycopy(keys,i,work,i+1,n-i);
            for(char c='a';c<='z';c++){
                work[i]=c;
                find(work,n+1,result);
            }
        }
        return result;
    }
}
