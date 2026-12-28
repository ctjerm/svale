package dk.svale.ime;

import java.util.*;
import java.util.regex.*;

/** The same spelling and grammar evidence as typing, plus explicit formatting suggestions. */
final class Proofreader {
    static final class Change {
        final int start,end;
        final String replacement,kind;
        boolean selected=true;
        Change(int start,int end,String replacement,String kind){
            this.start=start;this.end=end;this.replacement=replacement;this.kind=kind;
        }
    }
    private static final Pattern WORD=Pattern.compile("[a-zA-ZæøåÆØÅ]+(?:['’][a-zA-ZæøåÆØÅ]+)*");
    private static final Pattern SPACE=Pattern.compile(" {2,}(?=\\S)| +(?=[,!?;:])");
    private static final String REPEAT=" the a an to on for is my you and or en et er det og til ";
    private final Keyboard ime;
    private final Engine engine;
    private final String text;
    private final Matcher words;
    private final boolean sentenceStart;
    private final ArrayList<String> window=new ArrayList<>(5);
    private final ArrayList<Integer> positions=new ArrayList<>(5);
    private int end;
    final List<Change> changes=new ArrayList<>();

    Proofreader(Keyboard ime,Passage passage){
        this.ime=ime;engine=Config.data;text=passage.text;sentenceStart=passage.sentenceStart;
        words=WORD.matcher(text);
    }
    private void offer(int a,int b,String to,String kind){
        String from=text.substring(a,b);
        if(from.equals(to)||ime.rules.skip(from,to))return;
        for(int i=changes.size()-1;i>=0;i--){
            Change e=changes.get(i);
            if(a>=e.end||b<=e.start)continue;
            if(!e.kind.equals("Capital"))return;
            changes.remove(i);
        }
        changes.add(new Change(a,b,to,kind));
    }

    private boolean partOfToken(int a,int b){
        if(a>0&&(Character.isLetterOrDigit(text.charAt(a-1))||"@#/_-.".indexOf(text.charAt(a-1))>=0))return true;
        if(b>=text.length())return false;
        char c=text.charAt(b);
        return Character.isLetterOrDigit(c)||"@/_-".indexOf(c)>=0||
            c=='.'&&b+1<text.length()&&!Character.isWhitespace(text.charAt(b+1));
    }

    private void checkWord(){
        int a=words.start(),b=words.end();
        String raw=words.group(),lower=raw.toLowerCase(Locale.ROOT).replace('’','\'');
        boolean adjacent=a==end+1&&text.charAt(end)==' ';
        int previous=end;end=b;
        if(!adjacent){window.clear();positions.clear();}
        if(partOfToken(a,b)||raw.length()>22||engine.custom.containsKey(lower)||engine.learned.containsKey(lower)){
            window.clear();positions.clear();return;
        }
        if(!window.isEmpty()&&raw.equalsIgnoreCase(window.get(window.size()-1))&&REPEAT.contains(" "+lower+" ")){
            offer(previous,b,"","Repeated word");window.clear();positions.clear();return;
        }
        boolean start=sentenceStart&&Keyboard.sentence(text.substring(0,a));
        if(lower.length()>=3&&raw.substring(1).equals(raw.substring(1).toLowerCase(Locale.ROOT))){
            int answer=engine.autocorrect(lower,text.substring(0,a),ime.mode);
            if(answer!=0){
                String correction=engine.word[answer];
                if(start||Character.isUpperCase(raw.charAt(0)))correction=Keyboard.upper(correction,1);
                offer(a,b,correction,"Spelling");
            }
        }
        if(start||ime.mode==1&&raw.equals("i"))offer(a,b,Keyboard.upper(raw,1),"Capital");
        if(window.size()==5){window.remove(0);positions.remove(0);}
        window.add(raw);positions.add(a);
        if(window.size()<2||Config.phrases==null)return;
        int[] offsets=new int[positions.size()];
        for(int i=0;i<offsets.length;i++)offsets[i]=positions.get(i);
        Phrases.Fix fix=Config.phrases.grammar(text,offsets,window.toArray(new String[0]),ime.mode);
        if(fix!=null){
            boolean title=sentenceStart&&Keyboard.sentence(text.substring(0,fix.offset));
            offer(fix.offset,fix.offset+fix.oldLabel.length(),title?Keyboard.upper(fix.newLabel,1):fix.newLabel,"Grammar");
        }
    }

    // One word per message keeps the UI responsive and keeps mutable learned preferences
    // on the same thread as the live spelling engine.
    boolean step(){
        if(words.find()){checkWord();return true;}
        Matcher spaces=SPACE.matcher(text);
        while(spaces.find()){
            int a=spaces.start(),b=spaces.end();
            if(a==0||text.charAt(a-1)=='\n')continue;
            offer(a,b,",!?;:".indexOf(text.charAt(b))>=0?"":" ","Spacing");
        }
        changes.sort(Comparator.comparingInt(c->c.start));
        return false;
    }
}
