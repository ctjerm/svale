package dk.svale.ime;

import android.view.inputmethod.InputConnection;
import java.util.*;

/** In-field spellings and optional learning samples. Nothing here survives field exit. */
final class SwipeHistory {
    private static final int LIMIT=16,CONTEXT=64;
    private static final class Word {
        String left,word;
        CorrectionMemory.Sample sample;
        final List<String> alternatives=new ArrayList<>(4);
        final InputEvents.Swipe recorded;
        Word(String left,String word,InputEvents.Swipe recorded){
            this.left=anchor(left);this.word=word;this.recorded=recorded;
        }
        boolean matches(String before,String value){return word.equals(value)&&left.equals(anchor(before));}
    }
    private final Keyboard ime;
    private final Deque<Word> recent=new ArrayDeque<>();
    private Word active;
    private int start;
    SwipeHistory(Keyboard ime){this.ime=ime;}
    private static String anchor(String s){return s.substring(Math.max(0,s.length()-CONTEXT));}
    boolean available(){return !recent.isEmpty();}
    void dismiss(){active=null;}
    void forget(){dismiss();recent.clear();}

    void remember(String left,String word,Engine.Picks picks,int caps,InputEvents.Swipe recorded){
        if(ime.privateField||ime.preview)return;
        Word item=new Word(left,word,recorded);
        item.sample=ime.memory.current;
        item.alternatives.add(word);
        // Keep the actual word buttons, including suggestions recovered outside the beam.
        for(int i=0;i<ime.learning.length;i++)
            if(!ime.learning[i].isEmpty()&&!item.alternatives.contains(ime.captions[i]))
                item.alternatives.add(ime.captions[i]);
        Engine data=Config.data;
        for(int j=0;j<picks.size&&item.alternatives.size()<4;j++){
            String alt=ime.format(data.word[picks.ids[j]],caps,left);
            if(!data.stretched(picks.ids[0],picks.ids[j],ime.mode)&&!item.alternatives.contains(alt))
                item.alternatives.add(alt);
        }
        recent.removeIf(other->other.left.equals(item.left));
        if(recent.size()>=LIMIT)recent.removeFirst();
        recent.addLast(item);
    }
    void changed(String before,String old,String replacement){
        if(recent.isEmpty()||old.isEmpty())return;
        int previous=old.indexOf(' '),next=replacement.indexOf(' ');
        if(previous>0&&next>0&&old.substring(previous).equals(replacement.substring(next))){
            old=old.substring(0,previous);replacement=replacement.substring(0,next);
        }
        for(Word item:recent){
            if(item.matches(before,old))item.word=replacement;
            else{
                // Rebase the following swipe's anchor after a length-changing review.
                String prior=before+old;
                int at=item.left.length();
                while(at>0){
                    at=item.left.lastIndexOf(' ',at-1);
                    if(at<old.length())break;
                    String suffix=item.left.substring(0,at);
                    if(prior.endsWith(suffix)&&(at==prior.length()||item.left.length()==CONTEXT)){
                        item.left=anchor(before+replacement+item.left.substring(at));
                        break;
                    }
                }
            }
        }
    }
    void offer(String left,String word,String alternative){
        if(recent.isEmpty()||alternative==null||alternative.isEmpty()||word.equalsIgnoreCase(alternative))return;
        for(Word item:recent){
            if(!item.matches(left,word))continue;
            for(String existing:item.alternatives)if(existing.equalsIgnoreCase(alternative))return;
            if(item.alternatives.size()<4)item.alternatives.add(alternative);
            else item.alternatives.set(3,alternative);
            return;
        }
    }

    private static boolean letter(char c){return Engine.letter(c)||c=='-';}

    private Word locate(EditorRange r){
        if(r==null||ime.privateField||!ime.started)return null;
        int a=r.left.length(),b=0;
        while(a>0&&letter(r.left.charAt(a-1)))a--;
        while(b<r.right.length()&&letter(r.right.charAt(b)))b++;
        if(!r.selection.isEmpty()&&(a<r.left.length()||b>0))return null;
        String word=r.left.substring(a)+r.selection+r.right.substring(0,b);
        if(word.isEmpty())return null;
        String before=r.left.substring(0,a);
        for(Word w:recent)if(w.matches(before,word))return w;
        return null;
    }
    void show(){
        if(!available()||ime.privateField||ime.board.down!=null||ime.board.page!=0)return;
        EditorRange r=EditorRange.read(ime.getCurrentInputConnection(),128);
        Word w=locate(r);
        if(w==null)return;
        int offset=r.left.length();
        while(offset>0&&letter(r.left.charAt(offset-1)))offset--;
        start=r.start-r.left.length()+offset;
        int i=0;
        for(String alt:w.alternatives){
            if(w.word.equals(alt)||ime.rules.skip(w.word,alt))continue;
            ime.option(i++,alt,alt,0,"");
            if(i==3)break;
        }
        if(i>0){active=w;ime.renew();}
    }
    boolean choose(int slot){
        if(active==null)return false;
        Word w=active;
        String add=ime.captions[slot],old=w.word;
        int pos=start;
        InputConnection ic=ime.getCurrentInputConnection();
        EditorRange r=ime.privateField?null:EditorRange.read(ic,128);
        ime.clear();ime.resetSpan();ime.board.invalidate();
        if(add.isEmpty()||locate(r)!=w||r.start<pos||r.end>pos+old.length())return true;
        int cut=r.left.length()-(r.start-pos);
        if(cut<0||!w.left.equals(anchor(r.left.substring(0,cut))))return true;
        String left=r.left.substring(0,cut);
        ic.beginBatchEdit();
        try{
            if(!ic.setSelection(pos,pos+old.length()))return true;
            CharSequence actual=ic.getSelectedText(0);
            if(actual==null||!old.contentEquals(actual)||!ic.commitText(add,1)){
                ic.setSelection(r.start,r.end);
                return true;
            }
        }finally{ic.endBatchEdit();}
        ime.clear();ime.setUndo(left,old,add);ime.renew();
        ime.memory.learn(w.sample,add);
        if(!ime.privateField&&!ime.raw){
            V2Engine v2=Config.v2Snapshot(Config.data);
            Config.personal.recordWord(Config.data,v2==null?null:v2.lexicon(),add,true,true,Keyboard.sentence(left),false,ime.mode,V2Personal.nowMs());
        }
        changed(left,old,add);
        ime.events.earlierSwap(w.recorded,old,add,slot);
        ime.board.invalidate();
        return true;
    }
}
