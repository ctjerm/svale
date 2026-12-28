package dk.svale.ime;

import android.view.inputmethod.InputConnection;

/** Dragging changes selection only. Release deletes the exact range we highlighted. */
final class WordDelete {
    private static final int LIMIT=256;
    private final Keyboard ime;
    private EditorRange initial;
    private InputConnection editor;
    private int count,selectedWords;
    private String deleted="",left,right;
    private int caret;

    WordDelete(Keyboard ime){this.ime=ime;}

    boolean selecting(){return initial!=null;}
    boolean highlighted(){return count>0;}
    int words(){return selectedWords;}
    boolean canUndo(){return !deleted.isEmpty();}
    void forget(){deleted="";left=right=null;}

    void start(){
        if(ime.privateField||!ime.started)return;
        InputConnection ic=ime.getCurrentInputConnection();
        EditorRange r=EditorRange.read(ic,LIMIT);
        if(r==null||r.start!=r.end||r.left.isEmpty())return;
        initial=r;editor=ic;count=selectedWords=0;
    }
    void select(int words){
        if(!selecting()||editor!=ime.getCurrentInputConnection())return;
        String s=initial.left;
        int pos=s.length(),tokens=0;
        for(int i=0;i<words&&pos>0;i++){
            int old=pos;
            while(pos>0&&Character.isWhitespace(s.charAt(pos-1)))pos--;
            int end=pos;
            while(pos>0&&!Character.isWhitespace(s.charAt(pos-1)))pos--;
            // Don't delete a partial word at the start of the editor's returned window.
            if(pos==0&&initial.start>s.length()){pos=old;break;}
            if(pos<end)tokens++;
        }
        int next=s.length()-pos;
        if(next!=count&&editor.setSelection(initial.start-next,initial.start)){
            if(tokens!=selectedWords)ime.board.tick();
            count=next;selectedWords=tokens;
            ime.board.invalidate();
        }
    }
    private boolean matches(){
        if(!selecting()||editor!=ime.getCurrentInputConnection()||count==0)return false;
        EditorRange r=EditorRange.read(editor,LIMIT);
        return r!=null&&r.end==initial.start&&r.start==initial.start-count
            &&initial.left.equals(tail(r.left+r.selection))&&r.right.equals(initial.right);
    }
    private static String tail(String s){return s.substring(Math.max(0,s.length()-LIMIT));}

    void finish(boolean commit){
        if(!selecting())return;
        boolean valid=matches();
        int n=count,words=selectedWords,at=initial.start;
        InputConnection ic=editor;
        EditorRange r=initial;
        initial=null;editor=null;count=0;
        if(!valid)return;
        CorrectionMemory.Retry retry=commit?ime.memory.dragged(r,n):null;
        if(!commit||!ic.commitText("",1)){
            ic.setSelection(at,at);
            return;
        }
        ime.clear();ime.resetSpan();ime.renew();
        ime.memory.retry=retry;
        caret=at-n;left=r.left.substring(0,r.left.length()-n);right=r.right;
        deleted=r.left.substring(left.length());
        if(!ime.privateField&&words==1){
            Config.personal.recordDelete(left,deleted.trim(),V2Personal.nowMs());
        }
        ime.events.swipeBackspace(words,n);
        if(ime.shift!=2)ime.shift=ime.capital&&Keyboard.sentence(left)?1:0;
        ime.board.invalidate();
    }

    private boolean unchanged(InputConnection ic){
        EditorRange r=EditorRange.read(ic,LIMIT);
        return r!=null&&r.start==caret&&r.end==caret&&r.left.endsWith(left)&&r.right.equals(right);
    }
    boolean ownsUpdate(int start,int end){
        // Android can report the drag highlight after committing the deletion.
        return start==caret&&end==caret||unchanged(ime.getCurrentInputConnection());
    }
    void undo(){
        InputConnection ic=ime.getCurrentInputConnection();
        if(unchanged(ic)&&ic.commitText(deleted,1)){
            Config.personal.clearRetry();
            ime.events.undo(false,deleted.length());
            if(ime.shift!=2)ime.shift=ime.capital&&Keyboard.sentence(ime.before())?1:0;
        }
        ime.clear();ime.resetSpan();ime.board.invalidate();
    }
}
