package dk.svale.ime;

import android.content.res.*;
import android.graphics.*;
import android.os.Build;
import android.os.SystemClock;
import android.view.*;
import android.text.TextPaint;
import android.text.TextUtils;
import android.widget.Button;
import java.util.*;
import static java.lang.Math.*;

final class Board extends ViewGroup {
    private static final long TRAIL_FADE_MS=140;
    private static final int TRAIL_WINDOW=38;
    final Keyboard service;
    final KeyPopup popup=new KeyPopup(this);
    final SlideKeys slide=new SlideKeys(this);
    final HeaderStrip strip=new HeaderStrip(this);
    int holdDelay;
    final float density;
    final TextPaint paint=new TextPaint(Paint.ANTI_ALIAS_FLAG|Paint.SUBPIXEL_TEXT_FLAG);
    final Glyph glyph=new Glyph("",0,0);
    final KeyFaces faces;
    final Path path=new Path();
    final Typeface face=Typeface.create("sans-serif",0),medium=Typeface.create("sans-serif-medium",0);
    int panel,keyColor,fun,ink,muted,accent,deep,line,shadow,tint,pressedSurface,popupBg,popupInk;
    int page,cols,row,header,numbers,bar,pad,side,area,dock,effect;
    float unit;
    boolean trails,landscape,borders,blackTheme,emojiKey;
    Key down;
    final float[] xs=new float[640],ys=new float[640];
    final long[] times=new long[640];
    int points,pointer;
    private final float[] fadeX=new float[TRAIL_WINDOW],fadeY=new float[TRAIL_WINDOW];
    private int fadeCount;
    private long fadeStart;
    float x0,y0,dragX;
    boolean swiping,held,moved,adaptiveTouch;
    private long contact;
    private boolean holdArmed;
    String[] options;
    int opt;
    float optWidth,optLeft;
    final String[] symbols1={"1234567890","@#€$%&-+()","*/\"':;!?"},symbols2={"~`|•√π÷×¶∆","£¥¢^_=\\{}","<>[]©®°…"};
    KeyPanel utility;
    private final Rect gutterRect=new Rect();
    private final android.content.SharedPreferences.OnSharedPreferenceChangeListener prefWatcher=(p,key)->onPrefChanged(key);
    private void onPrefChanged(String key){
        if(key==null||!isAttachedToWindow()||!service.started||swiping||down!=null)return;
        switch(key){
            case "theme":case "dynamic":case "height":case "dock":case "numbers":
            case "borders":case "emojiKey":case "keyPreview":case "trail":
            case "padding":case "strength":case "holdDelay":case "toolbar":
                refresh();
        }
    }

    @SuppressWarnings("deprecation")
    Board(Keyboard k){
        super(k);service=k;faces=new KeyFaces(this);density=getResources().getDisplayMetrics().density;
        // Android's keyboard switcher can extend above the gesture navigation bar.
        setOnApplyWindowInsetsListener((v,in)->{
            int left,right,bottom;
            if(Build.VERSION.SDK_INT>=30){
                Insets bars=in.getInsets(WindowInsets.Type.systemBars());
                left=bars.left;right=bars.right;bottom=bars.bottom;
            }else{
                left=in.getSystemWindowInsetLeft();right=in.getSystemWindowInsetRight();
                bottom=in.getSystemWindowInsetBottom();
            }
            boolean changed=bottom!=getPaddingBottom();
            v.setPadding(left,0,right,bottom);
            // During rotation the IME can finish the first layout at the old height
            // even after padding changes. Remeasure once after that pass if needed.
            if(changed)post(()->{if(getHeight()!=desiredHeight())requestLayout();});
            return in;
        });
        setClipChildren(false);setWillNotDraw(false);setMotionEventSplittingEnabled(false);refresh();
    }
    @Override protected void onAttachedToWindow(){
        super.onAttachedToWindow();
        service.prefs.registerOnSharedPreferenceChangeListener(prefWatcher);
    }
    @Override protected void onDetachedFromWindow(){
        service.prefs.unregisterOnSharedPreferenceChangeListener(prefWatcher);
        super.onDetachedFromWindow();
    }
    private int desiredHeight(){return row*4+bar+pad+getPaddingBottom();}
    int dp(float x){return round(x*density);}
    @SuppressWarnings("deprecation")
    void refresh(){
        cancelTouches();fadeCount=0;
        boolean night=Config.dark(service);
        blackTheme=Config.black(service);
        if(Build.VERSION.SDK_INT<30)setSystemUiVisibility(night?0:View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        if(blackTheme){
            panel=0xff000000;keyColor=0xff1a2024;fun=0xff111619;ink=0xfff2fafb;
            muted=0xff8fa5ac;accent=0xff82e4c6;deep=0xff063d34;line=0xff66eac6;
            shadow=0x00000000;tint=0xff133834;pressedSurface=0xff2c363c;
            popupBg=0xff273138;popupInk=0xfff2fafb;
        }else if(night){
            panel=0xff141f24;keyColor=0xff2b3941;fun=0xff1f2b32;ink=0xfff2fafb;
            muted=0xffa8bfc6;accent=0xff82e4c6;deep=0xff063d34;line=0xff66eac6;
            shadow=0x4a000000;tint=0xff1a4944;pressedSurface=0xff3d505b;
            popupBg=0xff394b55;popupInk=0xfff2fafb;
        }else{
            panel=0xffe6eeee;keyColor=0xffffffff;fun=0xffcfe0e2;ink=0xff162d33;
            muted=0xff4d666b;accent=0xff006956;deep=0xffffffff;line=0xff008871;
            shadow=0x22203b40;tint=0xffbfe9dd;pressedSurface=0xffc2d7da;
            popupBg=0xffffffff;popupInk=0xff162d33;
        }
        trails=service.prefs.getBoolean("trail",true);
        borders=service.prefs.getBoolean("borders",true);
        emojiKey=service.prefs.getBoolean("emojiKey",true);
        landscape=getResources().getConfiguration().orientation==Configuration.ORIENTATION_LANDSCAPE;
        int choice=service.prefs.getInt("height",0);
        row=dp(landscape?(choice==2?44:choice==1?34:39):(choice==2?64:choice==1?47:55));
        LayoutSettings.apply(this,night);
        setBackgroundColor(panel);
        service.styleWindow(panel,night);
        rebuild();
    }
    void rebuild(){
        String[] r=Engine.rows(service.mode);cols=r[0].length();
        removeAllViews();
        utility=Toolbar.panel(this);
        if(utility!=null){addView(utility);return;}
        strip.build();
        if(page==4){
            for(int i=0;i<12;i++){
                if(service.extraWords[i]==null)continue;
                Key k=addKey("choice"+i,i/3+1,i%3*cols/3f,cols/3f);
                k.setContentDescription("Choose "+service.extraWords[i]);
            }
            addDockControls();
            requestLayout();invalidate();return;
        }
        if(page==11){
            buildNumpad();
            addDockControls();
            requestLayout();invalidate();return;
        }
        if(numbers>0){
            String digits=page==1?symbols2[0]:symbols1[0];
            float width=cols/10f;
            for(int i=0;i<10;i++)addKey(String.valueOf(digits.charAt(i)),-1,i*width,width);
        }
        for(int j=0;j<3;j++){
            String keys=page==0?r[j]:page==1?symbols1[j]:symbols2[j];
            int len=keys.length();
            float size=page==0?1:cols/10f;
            float offset=(cols-len*size)/2;
            if(j==2&&page!=0){size=cols/10.8f;offset=(cols-len*size)/2;}
            if(j==2)addKey(page==0?"shift":page==1?"sym":page==2?"123":"abc",j+1,0,offset);
            for(int i=0;i<len;i++){
                Key k=addKey(String.valueOf(keys.charAt(i)),j+1,offset+size*i,size);
                if(page==0&&j==0&&i<10)k.hint=String.valueOf((i+1)%10);
            }
            if(j==2)addKey("del",3,cols-offset,offset);
        }
        float x=0;
        String[] bottom;
        float[] sizes;
        if(page==0&&!emojiKey&&!service.uri){
            bottom=new String[]{"123","mode","space",service.email?"@":",",".","return"};
            sizes=new float[]{1.30f,0.96f,cols-5.56f,0.90f,0.94f,1.46f};
        }else{
            bottom=new String[]{page==0?"123":"abc","mode",page==0?"emoji":",","space",page==0?",":"'",".","return"};
            sizes=new float[]{1.28f,0.94f,0.94f,cols-6.40f,0.88f,0.92f,1.44f};
            if(page==0&&service.uri){
                bottom[2]="/";bottom[4]=".com";sizes[3]-=.36f;sizes[4]+=.36f;
            }else if(page==0&&service.email)bottom[4]="@";
        }
        for(int i=0;i<bottom.length;i++){
            Key k=addKey(bottom[i],4,x,sizes[i]);
            if(page==0&&bottom[i].equals("."))k.hint="…";
            x+=sizes[i];
        }
        addDockControls();
        requestLayout();invalidate();
    }
    private void buildNumpad(){
        float scale=cols/5f;
        float[] w={0.85f*scale,1.10f*scale,1.10f*scale,1.10f*scale,0.85f*scale};
        String[][] grid=service.phoneField?new String[][]{
            {"(","1","2","3","del"},
            {")","4","5","6","+"},
            {"-","7","8","9","space"},
            {"abc","*","0","#","return"}
        }:new String[][]{
            {"-","1","2","3","del"},
            {"+","4","5","6",service.dateTimeField?":":"/"},
            {",","7","8","9","space"},
            {"abc",".","0","123","return"}
        };
        for(int r=0;r<4;r++){
            float x=0;
            for(int c=0;c<5;c++){
                Key k=addKey(grid[r][c],r+1,x,w[c]);
                if(grid[r][c].equals("0"))k.hint="+";
                x+=w[c];
            }
        }
    }
    private void addDockControls(){
        if(dock==0)return;
        Key expand=addKey("dock_expand",5,0,0);
        expand.setContentDescription("Full-width keyboard");
        Key flip=addKey("dock_flip",5,1,0);
        flip.setContentDescription(dock==1?"Move keyboard to right":"Move keyboard to left");
    }
    private void gutterBounds(Key k,int totalWidth,Rect out){
        int gl=dock==1?side+area+dp(4):getPaddingLeft()+dp(4);
        int gr=dock==1?totalWidth-getPaddingRight()-dp(4):side-dp(4);
        int gw=max(1,gr-gl);
        int bs=max(dp(34),min(gw,dp(46)));
        int cx=(gl+gr)/2;
        int cy=bar+2*row;
        int top=k.x==0?cy-bs-dp(8):cy+dp(8);
        out.set(cx-bs/2,top,cx+bs/2,top+bs);
    }
    void switchPage(int i){
        if(page!=i&&page<4&&i<4)service.events.page(page,i);
        boolean fromTools=page==7;
        page=i;refresh();
        if(utility!=null)utility.fromTools=fromTools;
    }
    Key addKey(String code,int r,float x,float w){Key k=new Key(code,r,x,w);addView(k);return k;}
    @Override protected void onMeasure(int ws,int hs){
        int width=MeasureSpec.getSize(ws),available=width-getPaddingLeft()-getPaddingRight();
        int margin=max(dp(3),(available-dp(710))/2);
        side=getPaddingLeft()+margin;area=max(1,available-margin*2);
        if(dock!=0){
            area=min(area,max(dp(260),round(area*.8f)));
            side=getPaddingLeft()+(dock==1?dp(3):available-area-dp(3));
        }
        // Layout, hit testing, ink and recognition all use the same letter origin and pitch.
        unit=area/(float)cols;
        setMeasuredDimension(width,resolveSize(desiredHeight(),hs));
        if(utility!=null){
            utility.measure(MeasureSpec.makeMeasureSpec(area,MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(row*4+bar,MeasureSpec.EXACTLY));return;
        }
        for(int i=0;i<getChildCount();i++){
            Key k=(Key)getChildAt(i);
            if(k.r==5){
                gutterBounds(k,width,gutterRect);
                k.measure(MeasureSpec.makeMeasureSpec(max(1,gutterRect.width()),MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(max(1,gutterRect.height()),MeasureSpec.EXACTLY));
                continue;
            }
            int kw=max(0,right(i)-left(i));
            k.measure(MeasureSpec.makeMeasureSpec(kw,MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(height(k),MeasureSpec.EXACTLY));
        }
    }
    private boolean fillsNumbers(){return page==11||page==4;}
    int rowTop(int r){
        if(r==0)return 0;
        if(r<0)return header;
        if(!fillsNumbers()||numbers==0)return bar+row*(r-1);
        int total=bar-header+row*4;
        return header+round(total*(r-1)/4f);
    }
    int height(Key k){
        if(k.r==0)return header;
        if(k.r<0)return numbers;
        if(!fillsNumbers()||numbers==0)return row;
        return rowTop(k.r+1)-rowTop(k.r);
    }
    int left(int i){
        if(((Key)getChildAt(i)).r==0)return strip.edge(i);
        return side+round(((Key)getChildAt(i)).x*unit);
    }
    int right(int i){
        if(((Key)getChildAt(i)).r==0)return strip.edge(i+1);
        Key k=(Key)getChildAt(i);return side+round((k.x+k.w)*unit);
    }
    @Override protected void onLayout(boolean change,int l,int t,int r,int b){positionKeys();}
    void positionKeys(){
        if(utility!=null){utility.layout(side,0,side+area,bar+4*row);return;}
        int width=getMeasuredWidth()>0?getMeasuredWidth():getWidth();
        for(int i=0;i<getChildCount();i++){
            Key k=(Key)getChildAt(i);
            if(k.r==5){
                gutterBounds(k,width,gutterRect);
                k.layout(gutterRect.left,gutterRect.top,gutterRect.right,gutterRect.bottom);
                continue;
            }
            int y=rowTop(k.r);
            k.layout(left(i),y,right(i),y+height(k));
        }
    }
    private void layoutStrip(){
        if(utility!=null||area<=0)return;
        for(int i=0;i<getChildCount();i++){
            View child=getChildAt(i);
            if(!(child instanceof Key))continue;
            Key k=(Key)child;
            if(k.r!=0)break;
            int l=strip.edge(i),r=strip.edge(i+1);
            k.measure(MeasureSpec.makeMeasureSpec(max(0,r-l),MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(header,MeasureSpec.EXACTLY));
            k.layout(l,0,r,header);
        }
    }
    void text(Canvas c,String s,float x,float y,float sp,int color,float width,boolean bold){
        paint.setStyle(Paint.Style.FILL);paint.setColor(color);paint.setTypeface(bold?medium:face);
        paint.setTextSize(sp*density);paint.setTextAlign(Paint.Align.CENTER);
        float len=paint.measureText(s);
        if(len>width&&width>0)paint.setTextSize(paint.getTextSize()*width/len);
        c.drawText(s,x,y-(paint.ascent()+paint.descent())*.5f,paint);
    }
    void hintText(Canvas c,String s,float rightX,float y,float sp,int color){
        paint.setStyle(Paint.Style.FILL);paint.setColor(color);paint.setTypeface(face);
        paint.setTextSize(sp*density);paint.setTextAlign(Paint.Align.RIGHT);
        c.drawText(s,rightX,y-(paint.ascent()+paint.descent())*.5f,paint);
    }
    // Never squeeze a long prediction into unreadable type. TalkBack still gets the full word.
    void caption(Canvas c,String s,float x,float y,float sp,int color,float width,boolean bold){
        if(width<=0||s.isEmpty())return;
        paint.setTypeface(bold?medium:face);
        paint.setTextSize(Math.min(sp,12f)*density);
        if(paint.measureText(s)>width)s=TextUtils.ellipsize(s,paint,width,TextUtils.TruncateAt.END).toString();
        text(c,s,x,y,sp,color,width,bold);
    }
    @Override public void invalidate(){
        if(utility==null&&strip.layoutDirty())layoutStrip();
        super.invalidate();
        for(int i=0;i<getChildCount();i++){
            View child=getChildAt(i);
            if(child instanceof Key&&((Key)child).r==0)strip.sync((Key)child);
            child.invalidate();
        }
    }
    void invalidateTouch(Key a,Key b){
        if(a!=null)a.invalidate();
        if(b!=null&&b!=a)b.invalidate();
        super.invalidate();
    }
    class Key extends View {
        String code,hint="";int r;float x,w;
        Key(String code,int r,float x,float w){
            super(service);this.code=code;this.r=r;this.x=x;this.w=w;
            setFocusable(true);setClickable(true);setContentDescription(code);
            setOnClickListener(v->press(this));
        }
        public CharSequence getAccessibilityClassName(){return Button.class.getName();}
        boolean alpha(){return r>=1&&r<=3&&page==0&&code.length()==1;}
        @Override protected void onDraw(Canvas c){
            if(r==0)strip.draw(c,this);
            else faces.draw(c,this);
        }
    }
    void press(Key k){
        if(k.r==0)strip.press(k);
        else if(k.code.startsWith("choice"))service.chooseExtra(Integer.parseInt(k.code.substring(6)));
        else{
            if(k.alpha()&&points>0)service.observeAlphaTap(k.code,xs[0],ys[0]);
            service.tap(k.code,k.r<0&&page==0);
        }
    }
    Key find(float x,float y){
        if(utility!=null)return null;
        if(x<getPaddingLeft()||x>=getWidth()-getPaddingRight()||y>=getHeight()-getPaddingBottom())return null;
        if(dock!=0){
            int slop=dp(6);
            for(int i=getChildCount()-1;i>=0;i--){
                Key k=(Key)getChildAt(i);
                if(k.r!=5)break;
                if(x>=k.getLeft()-slop&&x<k.getRight()+slop&&y>=k.getTop()-slop&&y<k.getBottom()+slop)return k;
            }
            if(x<side-dp(3)||x>=side+area+dp(3))return null;
        }
        if(y>=bar+4*row+dp(landscape?3:7))return null;
        x=max(side,min(side+area-1,x));y=max(0,min(bar+4*row-1,y));
        // The indented English home row has no controls beyond A and L.
        // Clamp the hit test only so outer edge taps work in all fields (Chrome, passwords, etc.).
        if(page==0&&service.mode==1&&y>=bar+row&&y<bar+2*row)
            x=max(side+unit,min(side+area-unit,x));
        for(int i=0;i<getChildCount();i++){
            Key k=(Key)getChildAt(i);
            if(k.r==5)continue;
            if(x>=k.getLeft()&&x<k.getRight()&&y>=k.getTop()&&y<k.getBottom())return k;
        }return null;
    }
    void buzz(){if(effect>=0)performHapticFeedback(effect);}
    void tick(){
        if(effect<0)return;
        int constant=Build.VERSION.SDK_INT>=34?HapticFeedbackConstants.SEGMENT_FREQUENT_TICK
            :HapticFeedbackConstants.TEXT_HANDLE_MOVE;
        performHapticFeedback(constant);
    }
    void buzzStrong(){if(effect>=0)performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);}
    void cancelTouches(){
        Key was=down;
        service.discardCarry();slide.cancel();strip.cancel();
        holdArmed=false;
        removeCallbacks(longPress);removeCallbacks(repeat);down=null;Arrays.fill(xs,0);Arrays.fill(ys,0);Arrays.fill(times,0);points=0;moved=swiping=held=false;options=null;
        invalidateTouch(was,null);
    }
    private static final int REPEAT_MS=65, AFTER_SWIPE_MS=260;
    private int repeatDelay;
    void swipeRemoved(){
        // Give the thumb time to lift after a whole word disappears in one step.
        if(held)repeatDelay=AFTER_SWIPE_MS;
    }
    final Runnable repeat=new Runnable(){public void run(){
        if(down!=null&&down.code.equals("del")){
            if(!held)hold(true,"repeat",SystemClock.uptimeMillis());
            held=true;repeatDelay=REPEAT_MS;
            service.tap("del");
            if(held)postDelayed(this,repeatDelay);
        }
    }};
    final Runnable longPress=this::showOptions;
    void hold(boolean triggered,String reason,long when){
        if(down!=null&&(triggered||holdArmed||options!=null))
            service.events.hold(down.code,triggered,reason,Math.max(0,when-contact));
        holdArmed=false;
    }
    private void moving(long stamp){
        removeCallbacks(longPress);
        if(holdArmed)hold(false,"movement",stamp);
    }
    void showOptions(){popup.show();}
    void trace(float x,float y,long stamp){
        float xx=(x-side)/unit,yy=(y-bar)*1.32f/row;
        if(points>0&&Engine.sq(xs[points-1]-xx)+Engine.sq(ys[points-1]-yy)<.001f)return;
        if(points>=xs.length)points--;
        times[points]=stamp;xs[points]=max(0,min(cols,xx));ys[points++]=max(0,min(3.96f,yy));
    }
    void sample(float x,float y,long stamp){
        if(options!=null){
            // A stationary start can open a single-symbol popup before the first
            // real movement arrives. Preserve slides within the accent chooser.
            if(adaptiveTouch){
                trace(x,y,stamp);
                boolean outside=x<optLeft-unit||x>optLeft+options.length*optWidth+unit;
                if(abs(y-y0)>1.5f*row||outside&&(options.length==1||abs(y-y0)>row)){
                    hold(false,"swipe_resumed",stamp);
                    options=null;held=false;swiping=true;invalidate();return;
                }
            }
            if(moved||abs(x-x0)>dp(5)){
                moved=true;
                int nextOpt=max(0,min(options.length-1,(int)((x-optLeft)/optWidth)));
                if(nextOpt!=opt){opt=nextOpt;tick();}
                super.invalidate();
            }
            return;
        }
        if(held||slide.sample(x,y))return;
        if(down.r==0||down.r==5||down.code.startsWith("choice")){
            if(!moved&&(x<down.getLeft()-dp(6)||x>down.getRight()+dp(6)||
                    y<down.getTop()-dp(6)||y>down.getBottom()+dp(6))){
                moved=true;removeCallbacks(longPress);down.invalidate();
            }
            return;
        }
        if(down.code.equals("space")){
            float step=dp(13);
            if(!moved&&abs(x-x0)>dp(16)){moved=true;moving(stamp);tick();down.invalidate();}
            if(moved)while(abs(x-dragX)>step){int d=x>dragX?1:-1;tick();service.move(d);dragX+=step*d;}
        }else if(down.alpha()&&!service.raw&&!Config.failed){
            trace(x,y,stamp);
            if(!swiping){
                float distance2=Engine.sq((x-x0)/unit)+Engine.sq((y-y0)/row);
                if(distance2>.43f){swiping=true;down.invalidate();super.invalidate();}
                if(swiping||adaptiveTouch&&distance2>.0625f)moving(stamp);
            }
            if(swiping&&trails)super.invalidate();
        }
    }
    private boolean canHold(Key k){
        return !k.hint.isEmpty()||k.code.equals("space")||k.code.equals("mode")||
            k.code.length()==1&&"aeoiusncyd.,-+€$()?!\"'0".contains(k.code);
    }
    @Override public boolean onInterceptTouchEvent(MotionEvent e){return utility==null;}
    @Override public boolean onTouchEvent(MotionEvent e){
        int a=e.getActionMasked();
        if(a==MotionEvent.ACTION_DOWN){
            cancelTouches();fadeCount=0;
            pointer=e.getPointerId(0);x0=dragX=e.getX();y0=e.getY();down=find(x0,y0);
            if(down==null)return true;
            contact=e.getEventTime();
            holdArmed=canHold(down);
            adaptiveTouch=down.alpha()&&service.phaseTwo();
            buzz();
            if(down.r==0)strip.begin(down);
            slide.start();
            if(down.alpha()&&!service.raw)trace(x0,y0,e.getEventTime());
            invalidateTouch(down,null);return true;
        }
        if(a==MotionEvent.ACTION_CANCEL){hold(false,"cancel",e.getEventTime());cancelTouches();return true;}
        if(down==null)return true;
        int idx=e.findPointerIndex(pointer);if(idx<0){cancelTouches();return true;}
        if(a==MotionEvent.ACTION_POINTER_DOWN&&!swiping&&!held&&!moved){
            if(!slide.release()){
                service.events.tapTime(contact,e.getEventTime());
                press(down);
            }
            cancelTouches();idx=e.getActionIndex();pointer=e.getPointerId(idx);x0=dragX=e.getX(idx);y0=e.getY(idx);
            contact=e.getEventTime();
            down=find(x0,y0);buzz();
            holdArmed=down!=null&&canHold(down);
            adaptiveTouch=down!=null&&down.alpha()&&service.phaseTwo();
            if(down!=null&&down.r==0)strip.begin(down);
            if(down!=null)slide.start();
            if(down!=null&&down.alpha()&&!service.raw)trace(x0,y0,e.getEventTime());
            invalidateTouch(down,null);return true;
        }
        boolean lift=a==MotionEvent.ACTION_UP||a==MotionEvent.ACTION_POINTER_UP&&e.getActionIndex()==idx;
        // Android 13 can reject just the lifting pointer without sending ACTION_CANCEL.
        if(lift&&(e.getFlags()&MotionEvent.FLAG_CANCELED)!=0){
            hold(false,"pointer_canceled",e.getEventTime());cancelTouches();return true;
        }
        if(a==MotionEvent.ACTION_MOVE||lift){
            for(int h=0;h<e.getHistorySize();h++)sample(e.getHistoricalX(idx,h),e.getHistoricalY(idx,h),e.getHistoricalEventTime(h));
            sample(e.getX(idx),e.getY(idx),e.getEventTime());
            if(a!=MotionEvent.ACTION_MOVE){
                if(!swiping)service.events.tapTime(contact,e.getEventTime());
                if(options!=null)service.tap(options[opt]);
                else if(swiping&&points>=2){
                    if(trails){
                        int start=max(0,points-TRAIL_WINDOW);
                        fadeCount=points-start;
                        System.arraycopy(xs,start,fadeX,0,fadeCount);
                        System.arraycopy(ys,start,fadeY,0,fadeCount);
                        fadeStart=SystemClock.uptimeMillis();
                    }
                    // A stationary lift starts the pause clock. It does not change
                    // the time at which the finger reached its final position.
                    service.swipe(xs,ys,times,points,e.getEventTime());
                }
                else if(!slide.release()&&!moved&&!held)press(down);
                cancelTouches();
                if(fadeCount>=2)postInvalidateOnAnimation();
            }
        }
        return true;
    }
    /** Smooth tapered ribbon display only. The recognizer receives original points and timestamps. */
    private void drawCurve(Canvas c,float[] tx,float[] ty,int start,int count,float fade){
        if(count-start<2)return;
        paint.setStyle(Paint.Style.STROKE);paint.setStrokeCap(Paint.Cap.ROUND);paint.setStrokeJoin(Paint.Join.ROUND);
        paint.setColor(line);
        int span=count-start-1;
        float pitch=row/1.32f;
        float prevX=side+tx[start]*unit,prevY=bar+ty[start]*pitch;
        float midPrevX=prevX,midPrevY=prevY;
        // Soft ambient glow underneath for OLED crispness.
        path.rewind();path.moveTo(prevX,prevY);
        for(int i=start+1;i<count;i++){
            float nx=side+tx[i]*unit,ny=bar+ty[i]*pitch;
            path.quadTo(prevX,prevY,(prevX+nx)*.5f,(prevY+ny)*.5f);
            prevX=nx;prevY=ny;
        }
        path.lineTo(prevX,prevY);
        paint.setAlpha(round(34*fade));paint.setStrokeWidth(density*9.5f);
        c.drawPath(path,paint);

        // Smooth per-segment tapered core.
        prevX=side+tx[start]*unit;prevY=bar+ty[start]*pitch;
        midPrevX=prevX;midPrevY=prevY;
        for(int i=start+1;i<count;i++){
            float nx=side+tx[i]*unit,ny=bar+ty[i]*pitch;
            float mx=(i==count-1)?nx:(prevX+nx)*.5f,my=(i==count-1)?ny:(prevY+ny)*.5f;
            float progress=(i-start)/(float)span;
            float smooth=progress*progress;
            path.rewind();path.moveTo(midPrevX,midPrevY);path.quadTo(prevX,prevY,mx,my);
            paint.setAlpha(round((22+smooth*205)*fade));
            paint.setStrokeWidth(density*(1.2f+progress*4.8f));
            c.drawPath(path,paint);
            midPrevX=mx;midPrevY=my;prevX=nx;prevY=ny;
        }
        paint.setAlpha(255);
    }

    @Override protected void dispatchDraw(Canvas c){
        super.dispatchDraw(c);
        if(utility==null)strip.overlay(c);
        if(swiping&&trails&&points>=2){
            drawCurve(c,xs,ys,max(0,points-TRAIL_WINDOW),points,1f);
        }else if(fadeCount>=2&&trails){
            float t=(SystemClock.uptimeMillis()-fadeStart)/(float)TRAIL_FADE_MS;
            if(t>=0f&&t<1f){
                float ease=(1f-t)*(1f-t);
                drawCurve(c,fadeX,fadeY,0,fadeCount,ease);
                postInvalidateOnAnimation();
            }else fadeCount=0;
        }
        if(service.typing.deletion.selecting())strip.deletion(c,service.typing.deletion);
        popup.draw(c);
    }
}
