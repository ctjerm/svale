package dk.svale.ime;

import android.os.SystemClock;
import android.view.inputmethod.InputConnection;
import java.util.Locale;

/** Explicit tap shortcuts, independent of swipe ranking. */
final class TypingActions {
    private final Keyboard ime;
    private long spaceTime;
    private String afterSpace="";
    final WordDelete deletion;
    TypingActions(Keyboard ime){this.ime=ime;deletion=new WordDelete(ime);}

    void interruptSpace(){afterSpace="";}
    void reset(){interruptSpace();deletion.forget();}

    void space(){
        if(ime.privateField){ime.space();return;}
        boolean enabled=ime.prefs.getBoolean("doubleSpace",true);
        long now=SystemClock.uptimeMillis();
        if(enabled&&!afterSpace.isEmpty()&&now-spaceTime<=400&&afterSpace.equals(ime.before())){
            InputConnection ic=ime.getCurrentInputConnection();
            CharSequence next=ic.getTextAfterCursor(1,0),selected=ic.getSelectedText(0);
            if((selected==null||selected.length()==0)&&next!=null&&(next.length()==0||Character.isWhitespace(next.charAt(0)))){
                String left=afterSpace.substring(0,afterSpace.length()-1);
                ime.clear();ime.resetSpan();ime.renew();
                if(ime.replace(1,". "," ")){
                    ime.bar.history.forget();
                    ime.setUndo(left," ",". ");
                    ime.events.doubleSpacePeriod(now-spaceTime);
                    if(ime.shift!=2)ime.shift=ime.capital?1:0;
                }
                ime.board.invalidate();
                return;
            }
        }
        ime.space();
        String b=ime.before();
        ime.bar.predict(b);
        if(enabled&&b.length()>=2&&b.endsWith(" ")&&(Character.isLetterOrDigit(b.codePointBefore(b.length()-1))
            ||")]}’”\"".indexOf(b.charAt(b.length()-2))>=0)){
            spaceTime=now;afterSpace=b;
        }
    }

    boolean cycleSelection(){
        if(ime.privateField)return false;
        InputConnection ic=ime.getCurrentInputConnection();
        if(ic==null)return false;
        CharSequence selected=ic.getSelectedText(0);
        if(selected==null||selected.length()==0)return false;
        EditorRange range=EditorRange.read(ic,1);
        if(range==null||!range.selection.contentEquals(selected))return true;
        String original=range.selection;
        String lower=original.toLowerCase(Locale.ROOT),upper=original.toUpperCase(Locale.ROOT);
        StringBuilder title=new StringBuilder();
        boolean first=true;
        for(int i=0;i<lower.length();){
            int cp=lower.codePointAt(i);
            title.appendCodePoint(first?Character.toTitleCase(cp):cp);
            if(Character.isLetter(cp))first=false;
            else if(cp!='\''&&cp!='’')first=true;
            i+=Character.charCount(cp);
        }
        String changed=original.equals(upper)?lower:original.contentEquals(title)?upper:title.toString();
        if(!changed.equals(original)){
            ime.clear();ime.resetSpan();
            ic.beginBatchEdit();
            try{
                if(ic.commitText(changed,1))ic.setSelection(range.start,range.start+changed.length());
            }finally{ic.endBatchEdit();}
            ime.board.invalidate();
        }
        return true;
    }
}
