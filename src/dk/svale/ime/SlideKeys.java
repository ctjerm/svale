package dk.svale.ime;

import static java.lang.Math.*;

/** Keys that can provisionally switch layout, case, or editor selection during a drag. */
final class SlideKeys {
    private final Board b;
    private boolean symbols,shifting;
    private int prevShift;
    Board.Key target;

    SlideKeys(Board board){b=board;}

    void start(){
        if(b.down.code.equals("del")){
            b.postDelayed(b.repeat,b.holdDelay);
        }else if(b.page==0&&b.down.code.equals("123")){
            symbols=true;
            b.page=1;b.rebuild();
            // The first move and lift can precede Android's next layout pass.
            b.positionKeys();
        }else if(b.page==0&&b.down.code.equals("shift")){
            shifting=true;
            prevShift=b.service.shift;
            if(prevShift==0){b.service.shift=1;b.invalidate();}
        }else b.postDelayed(b.longPress,b.holdDelay);
    }

    boolean sample(float x,float y){
        if(symbols){
            if(abs(x-b.x0)>b.dp(14)||abs(y-b.y0)>b.dp(14))b.moved=true;
            Board.Key hit=b.find(x,y);
            Board.Key next=hit!=null&&hit.code.length()==1&&hit.r!=0&&hit.r!=5?hit:null;
            if(next!=target){
                Board.Key prev=target;target=next;
                if(next!=null)b.tick();
                b.invalidateTouch(prev,next);
            }
            return true;
        }
        if(shifting){
            if(abs(x-b.x0)>b.dp(14)||abs(y-b.y0)>b.dp(14))b.moved=true;
            Board.Key hit=b.find(x,y);
            Board.Key next=hit!=null&&hit.alpha()?hit:null;
            if(next!=target){
                Board.Key prev=target;target=next;
                if(next!=null)b.tick();
                b.invalidateTouch(prev,next);
            }
            return true;
        }
        if(!b.down.code.equals("del"))return false;
        int words=max(0,round((b.x0-x)/b.dp(28)));
        if(!b.moved&&words>0){
            b.removeCallbacks(b.repeat);
            b.moved=true;
            b.service.typing.deletion.start();
            b.invalidate();
        }
        if(b.moved)b.service.typing.deletion.select(words);
        return true;
    }
    boolean release(){
        if(symbols){
            String key=target==null?null:target.code;
            symbols=false;target=null;
            if(b.moved){
                b.page=0;b.rebuild();
                if(key!=null)b.service.tap(key);
            }else b.service.events.page(0,1);
            return true;
        }
        if(shifting){
            String key=target==null?null:target.code;
            shifting=false;target=null;
            if(b.moved){
                if(key!=null){
                    b.service.shift=Math.max(1,prevShift);
                    b.service.tap(key);
                }else{
                    b.service.shift=prevShift;
                    b.invalidate();
                }
                return true;
            }
            // Normal tap: restore pre-down shift state so tap("shift") handles toggle/double-tap/selection.
            b.service.shift=prevShift;
            return false;
        }
        if(!b.moved||!b.down.code.equals("del"))return false;
        b.service.typing.deletion.finish(true);
        return true;
    }
    void cancel(){
        b.service.typing.deletion.finish(false);
        if(symbols){
            symbols=false;target=null;
            b.page=0;b.rebuild();
        }
        if(shifting){
            shifting=false;target=null;
            b.service.shift=prevShift;
        }
    }
}
