package dk.svale.ime;

import android.graphics.*;

/** Keep the three word targets stationary during reviews and long-running touches. */
final class HeaderStrip {
    private final Board b;
    private int count;
    private boolean toolsShortcut;
    private Board.Key armed;
    private String action;
    private boolean paste,tools;
    private boolean lastWideUndo;
    private int lastArea,lastCount;

    HeaderStrip(Board board){b=board;}
    void build(){
        b.addKey("prefs",0,0,0);
        for(int i=0;i<3;i++)b.addKey("pick"+i,0,0,0);
        toolsShortcut=false;
        for(Toolbar item:Toolbar.buttons(b.service.prefs))if(item.available(b.service)){
            if(item==Toolbar.TOOLS)toolsShortcut=true;
            b.addKey(item.code,0,0,0).setContentDescription(item.label);
        }
        b.addKey("undo",0,0,0);
        count=b.getChildCount();
        snapshotLayout();
    }
    private boolean idle(){
        String[] captions=b.service.captions;
        return captions[0].isEmpty()&&captions[1].isEmpty()&&captions[2].isEmpty();
    }
    private boolean wideUndo(){return !b.service.idleUndoWord.isEmpty();}
    private void snapshotLayout(){
        lastWideUndo=wideUndo();lastArea=b.area;lastCount=count;
    }
    boolean layoutDirty(){
        boolean dirty=wideUndo()!=lastWideUndo||b.area!=lastArea||count!=lastCount;
        if(dirty)snapshotLayout();
        return dirty;
    }
    private boolean offerTools(){
        Keyboard ime=b.service;
        return b.page==0&&!toolsShortcut&&idle()&&ime.allowsTools()&&!ime.uri&&ime.ready()&&!ime.clipboard.showing();
    }
    private String label(Board.Key key){
        Keyboard ime=b.service;
        switch(key.code){
            case "prefs":return b.page==4?"Back to keys":ime.hasMore()?"More words":"Keyboard settings";
            case "undo":return ime.idleUndoWord.isEmpty()?"Undo":"Undo correction to restore "+ime.idleUndoWord;
            case "pick0":return ime.captions[0];
            case "pick1":return ime.clipboard.showing()?"Paste":offerTools()?"Keyboard tools":ime.captions[1];
            case "pick2":return ime.earlier.isEmpty()?ime.captions[2]:"Replace "+ime.earlier+" with "+ime.captions[2];
            default:return Toolbar.find(key.code).label;
        }
    }
    // A redraw alone leaves cached accessibility nodes pointing at old actions.
    void sync(Board.Key key){
        String label=label(key);
        if(!android.text.TextUtils.equals(key.getContentDescription(),label))key.setContentDescription(label);
        key.setImportantForAccessibility(label.isEmpty()?android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO:
            android.view.View.IMPORTANT_FOR_ACCESSIBILITY_YES);
    }

    // Clipboard offers and delayed suggestions can change between contact and lift.
    void begin(Board.Key key){
        armed=key;action=label(key);paste=b.service.clipboard.showing();tools=offerTools();
    }
    void cancel(){armed=null;action=null;}
    boolean stable(Board.Key key){
        return armed!=key||action.equals(label(key))&&(!key.code.startsWith("pick")||
            paste==b.service.clipboard.showing()&&tools==offerTools());
    }
    void press(Board.Key key){
        if(key.getParent()!=b||!stable(key))return;
        Keyboard ime=b.service;
        if(idle()&&ime.clipboard.showing()&&key.code.startsWith("pick")){ime.clipboard.paste(true);return;}
        if(label(key).isEmpty())return;
        if(key.code.equals("pick1")&&offerTools())ime.tap("tools");
        else if(key.code.startsWith("pick"))ime.choose(key.code.charAt(4)-48);
        else if(!key.code.equals("undo")||ime.canUndo())ime.tap(key.code);
    }
    int edge(int i){
        int toolCount=Math.max(0,count-5);
        int button=Math.min(Math.min(b.dp(36),b.header),Math.round(.42f*b.area/(count-3)));
        int undoW=wideUndo()?Math.min(b.dp(76),Math.round(b.area*.22f)):button;
        int rightTotal=undoW+toolCount*button;
        int centerLeft=b.side+button;
        int centerRight=Math.max(centerLeft,b.side+b.area-rightTotal);
        if(i<=0)return b.side;
        if(i==1)return centerLeft;
        if(i<4)return centerLeft+Math.round((centerRight-centerLeft)*(i-1)/3f);
        if(i>=count)return b.side+b.area;
        if(i==count-1)return b.side+b.area-undoW;
        return centerRight+(i-4)*button;
    }
    private void pill(Canvas c,float cx,float cy,float width,int color){
        float r=Math.min(cy-b.dp(3),b.dp(17));
        b.paint.setStyle(Paint.Style.FILL);b.paint.setColor(color);
        c.drawRoundRect(cx-width/2,cy-r,cx+width/2,cy+r,r,r,b.paint);
    }
    private void badge(Canvas c,String icon,String title,float cx,float cy,float maxW,boolean pressed,boolean tinted){
        int color=pressed?b.deep:b.accent;
        b.paint.setTypeface(b.medium);b.paint.setTextSize(14*b.density);
        float textW=b.paint.measureText(title);
        float width=Math.min(maxW,Math.max(b.dp(64),textW+b.dp(40)));
        pill(c,cx,cy,width,pressed?b.accent:tinted?b.tint:b.keyColor);
        if(width<b.dp(58)){b.glyph.draw(c,icon,cx,cy,b.dp(19),color);return;}
        float iconX=cx-width/2+b.dp(16);
        b.glyph.draw(c,icon,iconX,cy,b.dp(16),color);
        float textArea=width-b.dp(34);
        b.caption(c,title,iconX+b.dp(10)+textArea/2f,cy,13.5f,color,textArea,true);
    }
    void deletion(Canvas c,WordDelete drag){
        float cx=b.side+b.area/2f,cy=b.header/2f;
        b.paint.setStyle(Paint.Style.FILL);b.paint.setColor(b.panel);
        c.drawRect(b.side,0,b.side+b.area,b.header,b.paint);
        float width=Math.min(b.area,b.dp(305));
        pill(c,cx,cy,width,b.keyColor);
        int words=drag.words();
        String label=words==0?"Delete spaces":words==1?"Delete 1 word":"Delete "+words+" words";
        String message=drag.highlighted()?label+"   ·   Slide right to cancel":"Release to cancel";
        b.text(c,message,cx,cy,14,b.accent,width-b.dp(12),true);
    }
    void overlay(Canvas c){
        Keyboard ime=b.service;
        if(!idle()||!ime.clipboard.showing())return;
        int left=edge(1),right=edge(4);
        float maxSpan=Math.min(right-left-b.dp(6),b.dp(230));
        if(maxSpan<=b.dp(24))return;
        boolean anyPressed=b.down!=null&&b.down.r==0&&b.down.code.startsWith("pick")&&!b.moved&&stable(b.down);
        String snippet=ime.clipboard.preview();
        badge(c,"edit",snippet.isEmpty()?"Paste":snippet,(left+right)/2f,b.header/2f,maxSpan,anyPressed,true);
    }
    void draw(Canvas c,Board.Key key){
        float width=key.getWidth();
        if(width<=1)return;
        float cx=width/2,cy=key.getHeight()/2f;
        String code=key.code;
        Keyboard ime=b.service;
        boolean pressed=b.down==key&&!b.moved&&stable(key);
        if(code.startsWith("pick")){
            int slot=code.charAt(4)-48;
            if(idle()){
                if(slot!=1)return;
                if(ime.clipboard.showing())return;
                else if(offerTools())badge(c,"tools","Tools",cx,cy,Math.min(width-b.dp(2),b.dp(96)),pressed,false);
                else if(ime.confidential){
                    boolean room=width>b.dp(70);
                    b.glyph.draw(c,"lock",room?cx-b.dp(24):cx,cy,b.dp(16),b.muted);
                    if(room)b.text(c,"Private",cx+b.dp(9),cy,13,b.muted,width-b.dp(23),true);
                }else b.text(c,ime.uri?"Address":ime.email?"Email":Config.failed?"Tap only":
                    !ime.ready()?"Loading…":"Svale",cx,cy,14,b.muted,width-b.dp(2),true);
            }else suggestion(c,slot,width,cx,cy,pressed);
            return;
        }
        boolean undo=code.equals("undo"),enabled=!undo||ime.canUndo();
        if(undo&&!ime.idleUndoWord.isEmpty()){
            pill(c,cx,cy,width-b.dp(3),pressed?b.accent:b.tint);
            int color=pressed?b.deep:b.accent;
            if(width>=b.dp(58)){
                float iconX=b.dp(14);
                b.glyph.draw(c,"undo",iconX,cy,b.dp(14),color);
                float textW=width-b.dp(26);
                b.caption(c,ime.idleUndoWord,iconX+b.dp(8)+textW/2f,cy,12,color,textW,true);
            }else{
                b.glyph.draw(c,"undo",cx,cy-b.dp(7),b.dp(14),color);
                b.caption(c,ime.idleUndoWord,cx,cy+b.dp(7),11,color,width-b.dp(5),true);
            }
            return;
        }
        boolean more=code.equals("prefs")&&(b.page==4||ime.hasMore());
        if(more)code=b.page==4?"close":"more";
        if(pressed&&enabled||more)pill(c,cx,cy,Math.min(width-b.dp(2),b.dp(32)),pressed?b.accent:b.tint);
        int color=!enabled?b.muted&0x66ffffff:pressed?b.deep:more?b.accent:b.ink;
        b.glyph.draw(c,code,cx,cy,b.dp(20),color);
    }

    private void suggestion(Canvas c,int slot,float w,float cx,float cy,boolean pressed){
        Keyboard ime=b.service;
        String s=ime.captions[slot];
        boolean earlier=slot==2&&!ime.earlier.isEmpty();
        boolean save=s.startsWith("+ ");
        boolean shortcut=slot==2&&ime.bar.shortcuts.showing();
        boolean special=earlier||save||shortcut;
        boolean predicting=ime.bar.isPredicting()&&!special;
        boolean compose=predicting&&slot==2&&ime.erase[slot]==0&&s.indexOf(' ')>0;
        if(s.isEmpty())return;
        if(pressed){
            pill(c,cx,cy,w-b.dp(3),b.accent);
        }else if(special||compose){
            pill(c,cx,cy,w-b.dp(3),b.tint);
        }else if(!predicting){
            pill(c,cx,cy,w-b.dp(4),b.keyColor);
        }else if(slot>0&&!ime.captions[slot-1].isEmpty()){
            b.paint.setStyle(Paint.Style.FILL);b.paint.setColor(b.muted&0x38ffffff);
            c.drawRect(0,cy-b.dp(9),b.dp(1),cy+b.dp(9),b.paint);
        }
        int color=pressed?b.deep:(special||compose)?b.accent:b.ink;
        float textWidth=w-b.dp(special||!predicting?10:6);
        if(earlier){
            b.caption(c,(ime.modelOffer?"Preview · ":"Was “")+ime.earlier+(ime.modelOffer?"":"”"),
                cx,cy-b.dp(8),10,pressed?b.deep:b.muted,textWidth,false);
            b.caption(c,s,cx,cy+b.dp(6),14,color,textWidth,true);
        }else if(compose){
            int split=s.indexOf(' ');
            for(int i=s.indexOf(' ',split+1);i>=0;i=s.indexOf(' ',i+1))
                if(Math.abs(i*2-s.length())<Math.abs(split*2-s.length()))split=i;
            b.caption(c,s.substring(0,split),cx,cy-b.dp(8),13,color,textWidth,true);
            b.caption(c,s.substring(split+1),cx,cy+b.dp(8),13,color,textWidth,true);
        }else if(predicting){
            b.caption(c,s,cx,cy,15,pressed?b.deep:slot==0?b.ink:b.muted,textWidth,slot==0);
        }else{
            b.caption(c,s,cx,cy,15,color,textWidth,slot==0||special);
        }
    }
}
