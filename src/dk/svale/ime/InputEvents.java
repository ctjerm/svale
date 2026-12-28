package dk.svale.ime;

import android.view.inputmethod.EditorInfo;

/** Optional observations of accepted input. The regular application uses NONE. */
class InputEvents {
    interface Factory {
        InputEvents open(Keyboard keyboard,EditorInfo info);
        void card(Home home);
        String privacy();
    }
    static final InputEvents NONE=new InputEvents();

    void finish(){}
    void expire(){}
    void discardDraft(){}
    void committed(long batchStart){}
    void tapTime(long down,long up){}
    void typed(String inserted,boolean adjoining){}
    void suggestions(String prefix,String[] captions){}
    void space(String original,String inserted){}
    interface Swipe {}
    static final class SwipeTiming {
        final long start=android.os.SystemClock.elapsedRealtimeNanos();
        final long dispatched=android.os.SystemClock.uptimeMillis();
        long read,recognized,ranked;
        Engine.Picks original,chosen;
        LiveReview.Idle idle;
        String nextPrior="none";
        String fastStroke="skip";
    }
    Swipe swipe(String word,float[] x,float[] y,long[] time,int count,long lift,SwipeTiming timing){return null;}
    void earlierSwap(Swipe swipe,String old,String chosen,int slot){}
    void wordSaved(String word){}
    void swipeBackspace(int words,int chars){}
    void doubleSpacePeriod(long intervalMs){}
    void numberRow(){}
    void pick(String original,String chosen,int slot,int extra,boolean earlier){}
    void undo(boolean backspace,int caretDelta){}
    void backspaceGrace(long delayMs){}
    void delete(){}
    void selectionStep(boolean oneBack){}
    void cursor(boolean slide,int caretDelta){}
    void mode(int before,int after){}
    void page(int before,int after){}
    void hold(String key,boolean triggered,String reason,long duration){}
    void phrase(Phrases.Fix edit,long start){}
    enum Trigger { NEXT_WORD, IDLE_350MS, FAST_IDLE }
    Review review(Trigger trigger,LiveReview.Request request,String old){return null;}

    /** Created only for observed requests. The worker publishes the timing with the decision. */
    static abstract class Review {
        long computeNanos;
        String offered;
        int offeredSlot=-1;
        abstract void finish(String word,String outcome);
    }
}
