package dk.svale.ime;

import android.graphics.*;
import static java.lang.Math.*;

/** Transient key overlays live inside the IME window and never take editor focus. */
final class KeyPopup {
    private final Board b;
    KeyPopup(Board board){b=board;}
    boolean preview(){
        return b.down!=null&&b.down.alpha()&&!b.swiping&&!b.moved&&!b.held
            &&!b.service.privateField&&b.service.prefs.getBoolean("keyPreview",true);
    }
    void show(){
        if(b.down==null||b.swiping||b.moved||!b.strip.stable(b.down))return;
        if(b.down.code.equals("prefs")&&b.service.allowsTools()){
            b.buzzStrong();b.service.tap("tools");return;
        }
        if(b.service.rules.open(b.down.code))return;
        String more=b.down.hint.equals("…")?"":b.down.hint;
        switch(b.down.code){
            case "space":case "mode":
                b.hold(true,"switch",android.os.SystemClock.uptimeMillis());
                b.held=true;b.buzzStrong();b.service.tap("switch");return;
            case "a":more+="åæáàäâ";break;case "e":more+="éèëê";break;
            case "o":more+="øöóòô";break;case "i":more+="íïî";break;case "u":more+="üúù";break;
            case "y":more+="ýÿ";break;case "d":more+="ð";break;
            case "s":more+="ß";break;case "n":more+="ñ";break;case "c":more+="ç";break;
            case ".":more="…();:-\"'?!,";break;case ",":more+="'\"-@";break;
            case "-":more="_–—";break;case "+":more="=±×÷";break;
            case "€":more="$£¥";break;case "$":more="€£¥";break;
            case "(":more="[<{";break;case ")":more="]>}";break;
            case "?":more="¿";break;case "!":more="¡";break;
            case "\"":more="“”«»";break;case "'":more="‘’";break;
            case "0":if(b.page==11)more="+";break;
        }
        if(more.isEmpty())return;
        b.hold(true,"popup",android.os.SystemClock.uptimeMillis());
        b.held=true;b.buzzStrong();b.options=new String[more.length()];
        b.optWidth=min(b.dp(41),b.area/(float)more.length());
        // The punctuation strip can span the whole keyboard. Keep ? above the period,
        // with two choices to its right, even when the strip hits the screen edge.
        boolean period=b.down.code.equals(".");
        boolean reverse=!period&&b.x0>b.side+b.area/2f;
        b.opt=period?more.indexOf('?'):reverse?more.length()-1:0;
        float anchor=period?(b.down.getLeft()+b.down.getRight())*.5f:b.x0;
        b.optLeft=max(b.side,min(b.side+b.area-more.length()*b.optWidth,anchor-(b.opt+.5f)*b.optWidth));
        for(int i=0;i<more.length();i++)b.options[reverse?more.length()-1-i:i]=String.valueOf(more.charAt(i));
        b.invalidate();
    }

    void draw(Canvas c){
        if(b.options!=null){
            float top=max(b.dp(2),b.down.getTop()-b.dp(48)),r=b.dp(12),gap=b.dp(2);
            float left=b.optLeft,right=left+b.optWidth*b.options.length;
            b.paint.setStyle(Paint.Style.FILL);
            b.paint.setColor(0x3a000000);
            c.drawRoundRect(left-gap,top+b.dp(2),right+gap,top+b.dp(46),r,r,b.paint);
            b.paint.setColor(b.popupBg);
            c.drawRoundRect(left-gap,top,right+gap,top+b.dp(44),r,r,b.paint);
            b.paint.setStyle(Paint.Style.STROKE);
            b.paint.setStrokeWidth(b.density*.8f);
            b.paint.setColor(b.muted&0x38ffffff);
            c.drawRoundRect(left-gap,top,right+gap,top+b.dp(44),r,r,b.paint);
            b.paint.setStyle(Paint.Style.FILL);
            for(int i=0;i<b.options.length;i++){
                float x=b.optLeft+i*b.optWidth;
                if(i==b.opt){
                    b.paint.setColor(b.accent);
                    c.drawRoundRect(x+b.dp(1),top+gap,x+b.optWidth-b.dp(1),top+b.dp(44)-gap,b.dp(10),b.dp(10),b.paint);
                }
                b.text(c,Keyboard.upper(b.options[i],b.service.shift),x+b.optWidth/2,top+b.dp(22),20,
                    i==b.opt?b.deep:b.popupInk,b.optWidth,i==b.opt);
            }
        }else if(preview()){
            float lift=b.dp(4);
            float w=max(b.dp(46),b.down.getWidth()+b.dp(6));
            float maxH=max(b.dp(30),b.down.getTop()-b.dp(2));
            float h=min(b.dp(48),maxH);
            float x=max(b.side,min(b.side+b.area-w,(b.down.getLeft()+b.down.getRight()-w)*.5f));
            float y=max(b.dp(2),b.down.getTop()-h-lift),r=b.dp(12);
            b.paint.setStyle(Paint.Style.FILL);
            b.paint.setColor(0x3a000000);
            c.drawRoundRect(x,y+b.dp(2.5f),x+w,y+h+b.dp(2.5f),r,r,b.paint);
            b.paint.setColor(b.popupBg);
            float mid=(b.down.getLeft()+b.down.getRight())/2f;
            b.path.rewind();b.path.moveTo(mid-b.dp(8),y+h-b.dp(4));
            b.path.lineTo(mid,y+h+b.dp(5));b.path.lineTo(mid+b.dp(8),y+h-b.dp(4));
            b.path.close();c.drawPath(b.path,b.paint);
            c.drawRoundRect(x,y,x+w,y+h,r,r,b.paint);
            b.paint.setStyle(Paint.Style.STROKE);
            b.paint.setStrokeWidth(b.density*.8f);
            b.paint.setColor(b.muted&0x33ffffff);
            c.drawRoundRect(x,y,x+w,y+h,r,r,b.paint);
            b.paint.setStyle(Paint.Style.FILL);
            float textSp=h<b.dp(40)?22:27;
            b.text(c,Keyboard.upper(b.down.code,b.service.shift),x+w/2,y+h/2,textSp,b.popupInk,w-b.dp(4),true);
        }
    }
}
