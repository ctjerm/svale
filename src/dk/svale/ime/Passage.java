package dk.svale.ime;

import android.view.inputmethod.InputConnection;

/** A user-requested selection or last sentence. Recheck the whole snapshot before writing. */
final class Passage {
    static final int LIMIT=512;
    private final EditorRange range;
    private final InputConnection connection;
    private final boolean selected;
    final String text;
    final boolean sentenceStart;

    private Passage(InputConnection ic,EditorRange r,String value,boolean atStart){
        connection=ic;range=r;selected=!r.selection.isEmpty();text=value;sentenceStart=atStart;
    }

    static Passage read(Keyboard ime){
        if(!ime.personalField())return null;
        InputConnection ic=ime.getCurrentInputConnection();
        EditorRange r=EditorRange.read(ic,LIMIT+1);
        if(r==null||r.selection.length()>LIMIT)return null;
        if(!r.selection.isEmpty()){
            if(r.selection.trim().isEmpty())return null;
            return new Passage(ic,r,r.selection,Keyboard.sentence(r.left));
        }
        if(!r.right.isEmpty()&&!Character.isWhitespace(r.right.charAt(0)))return null;
        String s=r.left;
        int i=s.length();
        while(i>0&&Character.isWhitespace(s.charAt(i-1)))i--;
        while(i>0&&".!?…\"”')".indexOf(s.charAt(i-1))>=0)i--;
        while(i>0){
            char c=s.charAt(i-1);
            if(c=='\n'||".!?…".indexOf(c)>=0&&i<s.length()&&Character.isWhitespace(s.charAt(i)))break;
            i--;
        }
        if(i==0&&s.length()<r.start)return null;
        while(i<s.length()&&Character.isWhitespace(s.charAt(i)))i++;
        if(s.length()-i>LIMIT||i==s.length())return null;
        return new Passage(ic,r,s.substring(i),true);
    }

    boolean matches(Keyboard ime){
        if(!ime.personalField()||connection!=ime.getCurrentInputConnection())return false;
        EditorRange r=EditorRange.read(connection,LIMIT+1);
        return r!=null&&range.start==r.start&&range.end==r.end&&range.left.equals(r.left)&&
            range.selection.equals(r.selection)&&range.right.equals(r.right);
    }

    boolean apply(Keyboard ime,String changed){
        if(changed.isEmpty()||changed.equals(text)||changed.length()>2*LIMIT||!matches(ime))return false;
        int n=selected?0:text.length();
        String left=range.left.substring(0,range.left.length()-n);
        ime.clear();ime.resetSpan();ime.bar.history.forget();
        if(!ime.replace(n,changed,selected?null:text))return false;
        ime.events.discardDraft();
        ime.setUndo(left,text,changed);
        ime.renew();
        if(ime.shift!=2)ime.shift=ime.capital&&Keyboard.sentence(changed)?1:0;
        ime.board.switchPage(0);
        return true;
    }
}
