package dk.svale.ime;

import android.graphics.*;
import android.view.inputmethod.EditorInfo;
import static java.lang.Math.*;

/** Key surfaces stay inside the existing hit rectangles, including on narrow layouts. */
final class KeyFaces {
    private final Board b;
    private final Keyboard ime;
    KeyFaces(Board b){this.b=b;ime=b.service;}

    private String action(){
        switch(ime.action){
            case EditorInfo.IME_ACTION_SEARCH:return "search";
            case EditorInfo.IME_ACTION_SEND:return "send";
            case EditorInfo.IME_ACTION_NEXT:return "next";
            case EditorInfo.IME_ACTION_PREVIOUS:return "prev";
            case EditorInfo.IME_ACTION_GO:return "go";
            case EditorInfo.IME_ACTION_DONE:return "done";
            default:return "return";
        }
    }

    void draw(Canvas c,Board.Key key){
        float w=key.getWidth(),h=key.getHeight(),cx=w/2,cy=h/2;
        String code=key.code;
        boolean gutter=key.r==5;
        boolean choice=code.startsWith("choice");
        boolean pressed=(key==b.down||key==b.slide.target)&&!b.swiping&&!(choice&&b.moved)&&!(gutter&&b.moved);
        if(gutter){
            Paint p=b.paint;
            p.setStyle(Paint.Style.FILL);
            p.setColor(pressed?b.pressedSurface:b.fun);
            float r=min(w,h)/2f;
            c.drawRoundRect(0,0,w,h,r,r,p);
            String icon=code.equals("dock_expand")?"expand":b.dock==1?"right":"left";
            b.glyph.draw(c,icon,cx,cy,b.dp(20),pressed?b.accent:b.muted);
            return;
        }
        boolean space=code.equals("space");
        boolean numpad=b.page==11;
        boolean numDigit=numpad&&code.length()==1&&Character.isDigit(code.charAt(0));
        boolean letter=code.length()==1,shift=code.equals("shift"),enter=code.equals("return");
        boolean raised=shift&&ime.shift>0;
        boolean ordinary=numpad?numDigit:(letter||space||choice);
        float gap=b.dp(choice?3:numpad?2.5f:w<b.dp(32)?1.5f:2);
        float inset=b.dp(b.landscape||key.r<0?2:3);
        float radius=min(h/2-inset,b.dp(enter||space?20:b.landscape?7:8.5f));
        float depth=b.density*.75f;
        boolean drawCard=b.borders||enter||space||raised||pressed||choice||numpad;
        int surface=pressed?(enter?b.ink:b.pressedSurface):enter?b.accent:raised?b.tint:ordinary?b.keyColor:b.fun;
        int color=pressed?(enter?b.keyColor:b.ink):enter?b.deep:raised?b.accent:b.ink;
        Paint p=b.paint;
        if(drawCard){
            p.setStyle(Paint.Style.FILL);
            if(pressed){inset+=depth;cy+=depth;}
            else if(b.shadow!=0){
                p.setColor(b.shadow);
                c.drawRoundRect(gap,inset+depth,w-gap,h-inset+depth,radius,radius,p);
            }
            p.setColor(surface);
            c.drawRoundRect(gap,inset,w-gap,h-inset,radius,radius,p);
            // Subtle crisp key edge on AMOLED pure-black theme.
            if(b.blackTheme&&!enter&&!pressed){
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(b.density*.75f);
                p.setColor(0x1fffffff);
                c.drawRoundRect(gap,inset,w-gap,h-inset,radius,radius,p);
                p.setStyle(Paint.Style.FILL);
            }
        }
        if(choice){
            String title=ime.extraWords[Integer.parseInt(code.substring(6))];
            if(title!=null)b.caption(c,title,cx,cy,16,color,w-b.dp(15),true);
            return;
        }
        switch(code){
            case "shift":code=ime.shift==0?"shift":ime.shift==1?"upper":"caps";break;
            case "return":code=action();break;
            case "del":case "mode":case "emoji":break;
            case "space":
                boolean moving=pressed&&b.moved;
                String name=moving?"Cursor":numpad?"Space":ime.mode==0?"EN · DA":ime.mode==1?"English":"Dansk";
                boolean arrows=!numpad&&(moving||w>=b.dp(120));
                if(arrows){
                    int arrowColor=moving?b.accent:(b.muted&0x4dffffff);
                    b.glyph.draw(c,"left",b.dp(13),cy,b.dp(12),arrowColor);
                    b.glyph.draw(c,"right",w-b.dp(13),cy,b.dp(12),arrowColor);
                }
                b.text(c,name,cx,cy,13,moving?b.accent:b.muted,w-b.dp(arrows?36:10),true);return;
            case "123":case "abc":case "sym":
                b.text(c,code.equals("sym")?"=\\<":code.equals("abc")?"ABC":"?123",cx,cy,14,color,w-b.dp(8),true);return;
            default:
                boolean showHint=!b.landscape&&!key.hint.isEmpty()&&(b.numbers==0||!key.alpha());
                if(showHint){
                    int hintColor=pressed?b.ink:(b.muted&0xb8ffffff);
                    b.hintText(c,key.hint,w-gap-b.dp(3.5f),inset+b.dp(7.5f),8.5f,hintColor);
                }
                String label=key.alpha()?Keyboard.upper(code,ime.shift):code;
                float size=numDigit?25:numpad?20:key.r<0||code.equals(".com")?16:b.landscape?19:key.alpha()&&ime.shift==0?23:21;
                b.text(c,label,cx,cy+(showHint&&key.alpha()?b.dp(2.5f):0),size,color,w-b.dp(7),numDigit);return;
        }
        b.glyph.draw(c,code,cx,cy,min(w-2*gap-b.dp(3),b.dp(enter?24:22)),color);
    }
}
