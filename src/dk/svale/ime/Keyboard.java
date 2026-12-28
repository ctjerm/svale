package dk.svale.ime;

import android.content.*;
import android.inputmethodservice.InputMethodService;
import android.view.*;
import android.view.inputmethod.*;
import android.text.InputType;
import java.util.*;
import dk.svale.ime.InputEvents.Trigger;

public final class Keyboard extends InputMethodService {
    Board board;
    VoiceShortcut voice;
    boolean uri,email,confidential,phoneField,dateTimeField;
    final TypingActions typing=new TypingActions(this);
    final SmartBar bar=new SmartBar(this);
    final CorrectionMemory memory=new CorrectionMemory(this);
    final SuggestionRules rules=new SuggestionRules(this);
    final LocalClipboard clipboard=new LocalClipboard(this);
    private static final int BACKSPACE_GRACE_MS=400;
    private long idleEditedAt;
    private boolean earlierAutoUndo;
    String idleUndoWord="";
    InputEvents events=InputEvents.NONE;
    private boolean replacing;
    SharedPreferences prefs;
    boolean raw,literal,secret,privateField,capital,auto,started,keepSpelling;
    int mode,shift,revision,action;
    static final class Pending {
        final float[] x,y; final long[] time;
        final long lift;
        Pending(float[] a,float[] b,long[] ts,int n,long lift){
            x=Arrays.copyOf(a,n);y=Arrays.copyOf(b,n);time=Arrays.copyOf(ts,n);this.lift=lift;
        }
    }
    final ArrayDeque<Pending> deferred=new ArrayDeque<>();
    private boolean classic,refined;
    private Motion.Path lastPath;
    private float[] calX,calY;
    private String pendingCalWord,pendingCalProfile;
    private float pendingCalSX,pendingCalSY,pendingCalEX,pendingCalEY;
    private boolean pendingCalConfident;
    private Engine.Layout pendingCalLayout;
    private String learnedKey,learnedPrevious,favoriteKey;
    private int favoritePrevious;
    private final Runnable expire=()->{events.expire();bar.history.forget();resetSpan();clear();if(board!=null)board.invalidate();};
    void renew(){if(board!=null){board.removeCallbacks(expire);if(started&&!raw)board.postDelayed(expire,45000);}}
    String deferredAt;
    long lastShift;
    String undoBefore="",undoAfter="",expected="",lastWord="";
    int phraseMode;
    String span="";
    final Map<Integer,Engine.Picks> traces=new HashMap<>();
    final Map<Integer,V2Engine.SwipeState> v2Traces=new HashMap<>();
    final Map<Integer,V2Engine.MotionState> daTraces=new HashMap<>();
    static final String PRACTICE="dk.svale.study.PRACTICE";
    boolean phraseUndo,preview,modelOffer;
    boolean practiceField(EditorInfo info){
        InputBinding binding=getCurrentInputBinding();
        return info!=null&&getPackageName().equals(info.packageName)&&PRACTICE.equals(info.privateImeOptions)&&
                binding!=null&&binding.getUid()==android.os.Process.myUid();
    }
    String earlier="";
    final Set<Integer> shown=new HashSet<>();
    private volatile long reviewRequest;
    private final Object nextLock=new Object();
    private volatile NextContext.State nextContext;
    private volatile long nextTicket;
    private String deepNextText="";
    private final Runnable deepNext=this::runDeepNext;
    private static final int DEEP_NEXT_MS=120;
    NextContext.State nextContextSnapshot(){return nextContext;}
    void publishNextContext(NextContext.State state){
        synchronized(nextLock){
            if(started&&!privateField&&!preview&&mode==1)nextContext=state;
        }
    }
    void cancelNextContext(){
        synchronized(nextLock){nextTicket++;nextContext=null;deepNextText="";}
        if(board!=null)board.removeCallbacks(deepNext);
    }
    void resetSpan(){
        cancelReview();cancelNextContext();span="";traces.clear();v2Traces.clear();daTraces.clear();shown.clear();
        V2Engine v2=Config.v2Snapshot(Config.data);
        if(v2!=null&&privateField)v2.resetPrivate();
    }
    final String[] captions={"","",""},replacements={"","",""},learning={"","",""};
    final int[] erase=new int[3];
    @Override public boolean onKeyDown(int code,KeyEvent event){
        if(code==KeyEvent.KEYCODE_BACK&&board!=null&&board.utility!=null){board.utility.navigateBack();return true;}
        if(code==KeyEvent.KEYCODE_BACK&&board!=null&&board.page==4){closeExtra();return true;}
        return super.onKeyDown(code,event);
    }
    @Override public boolean onEvaluateFullscreenMode(){return false;}
    @Override public View onCreateInputView(){
        prefs=Config.prefs(this);board=new Board(this);return board;
    }
    @Override public void onWindowShown(){
        super.onWindowShown();
        if(board!=null)styleWindow(board.panel,Config.dark(this));
    }
    @SuppressWarnings("deprecation")
    void styleWindow(int panelColor,boolean night){
        android.app.Dialog d=getWindow();
        if(d==null)return;
        Window w=d.getWindow();
        if(w==null)return;
        w.setNavigationBarColor(panelColor);
        if(android.os.Build.VERSION.SDK_INT>=29)w.setNavigationBarContrastEnforced(false);
        if(android.os.Build.VERSION.SDK_INT>=30){
            if(w.peekDecorView()==null)return;
            WindowInsetsController c=w.getInsetsController();
            if(c!=null){
                int flag=WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                c.setSystemBarsAppearance(night?0:flag,flag);
            }
        }
    }
    static boolean sensitive(int type){
        int kind=type&InputType.TYPE_MASK_CLASS,variant=type&InputType.TYPE_MASK_VARIATION;
        return kind==InputType.TYPE_CLASS_TEXT&&(variant==InputType.TYPE_TEXT_VARIATION_PASSWORD||
            variant==InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD||variant==InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD)
            ||kind==InputType.TYPE_CLASS_NUMBER&&variant==InputType.TYPE_NUMBER_VARIATION_PASSWORD;
    }
    @Override public void onStartInput(EditorInfo info,boolean restart){
        // A new connection can arrive before Android starts its keyboard view.
        events=InputEvents.NONE;
        ordinary=false;v2ReviewField=false;endField();
        super.onStartInput(info,restart);
    }
    @Override public void onStartInputView(EditorInfo info,boolean restart){
        events=InputEvents.NONE;
        super.onStartInputView(info,restart);
        if(board==null)return;
        if(started)endField();
        started=true;keepSpelling=false;bar.history.forget();clear();resetSpan();
        mode=Config.mode(prefs);int dec=Config.decoder(prefs);classic=dec==1;refined=dec==2;
        int t=info.inputType,c=t&InputType.TYPE_MASK_CLASS,v=t&InputType.TYPE_MASK_VARIATION;
        secret=sensitive(t);
        confidential=secret||EditorPrivacy.optedOut(info);
        uri=c==InputType.TYPE_CLASS_TEXT&&v==InputType.TYPE_TEXT_VARIATION_URI;
        email=c==InputType.TYPE_CLASS_TEXT&&(v==InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS||
            v==InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS);
        String pkg=info.packageName;
        boolean isChrome=pkg!=null&&(pkg.equals("com.android.chrome")||pkg.startsWith("com.chrome.")||pkg.equals("org.chromium.chrome"));
        boolean webEdit=c==InputType.TYPE_CLASS_TEXT&&v==InputType.TYPE_TEXT_VARIATION_WEB_EDIT_TEXT;
        boolean noSugg=(t&InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)!=0;
        // Chrome and WebViews map HTML autocomplete="off" and <input type="search"> to NO_SUGGESTIONS.
        // Keep non-confidential web text boxes fully suggestion- and clipboard-capable while keeping
        // address bars (URI) free of auto-corrupting URLs and personal learning.
        raw=secret||c!=InputType.TYPE_CLASS_TEXT||email;
        boolean webText=!raw&&!uri&&!confidential&&(webEdit||(isChrome&&v!=InputType.TYPE_TEXT_VARIATION_FILTER));
        literal=!raw&&(uri||v==InputType.TYPE_TEXT_VARIATION_FILTER||(noSugg&&!webText));
        privateField=raw||literal||confidential;
        voice=VoiceShortcut.find(this);
        capital=!raw&&!literal&&!confidential&&prefs.getBoolean("caps",true);
        auto=!raw&&!literal&&!confidential&&prefs.getBoolean("auto",true);
        phraseMode=raw||privateField?2:Config.review(prefs);
        ordinary=c==InputType.TYPE_CLASS_TEXT&&(v==InputType.TYPE_TEXT_VARIATION_NORMAL||
            v==InputType.TYPE_TEXT_VARIATION_SHORT_MESSAGE||v==InputType.TYPE_TEXT_VARIATION_LONG_MESSAGE)&&
            pkg!=null&&!isChrome;
        v2ReviewField=ordinary||(!privateField&&!raw&&!literal&&c==InputType.TYPE_CLASS_TEXT&&
            (v==InputType.TYPE_TEXT_VARIATION_NORMAL||v==InputType.TYPE_TEXT_VARIATION_SHORT_MESSAGE||
             v==InputType.TYPE_TEXT_VARIATION_LONG_MESSAGE||v==InputType.TYPE_TEXT_VARIATION_WEB_EDIT_TEXT));
        lastLift=0;
        preview=!privateField&&practiceField(info);
        if(preview){mode=1;classic=false;refined=true;phraseMode=1;}
        action=(info.imeOptions&EditorInfo.IME_FLAG_NO_ENTER_ACTION)!=0?0:info.imeOptions&EditorInfo.IME_MASK_ACTION;
        shift=capital&&sentence(before())?1:0;
        phoneField=c==InputType.TYPE_CLASS_PHONE;
        dateTimeField=c==InputType.TYPE_CLASS_DATETIME;
        board.page=c==InputType.TYPE_CLASS_NUMBER||phoneField||dateTimeField?11:0;
        rules.start();bar.shortcuts.start();board.refresh();
        if(!privateField&&getApplication() instanceof InputEvents.Factory)
            events=((InputEvents.Factory)getApplication()).open(this,info);
        clipboard.start();warm();
    }
    void warm(){
        if(Config.data!=null)Config.data.personalize=!privateField;
        Config.warm(this,mode,()->{
            if(started&&board!=null){
                if(Config.data!=null)Config.data.personalize=!privateField;
                Config.loadChoices(this,!privateField&&!raw&&prefs.getBoolean("learn",false));
                Config.loadShapes(this,!privateField&&!raw&&prefs.getBoolean("shapes",false));board.invalidate();
                if(ready()&&!raw&&!deferred.isEmpty()&&before().equals(deferredAt)){
                    ArrayDeque<Pending> queue=new ArrayDeque<>(deferred);
                    deferred.clear();
                    for(Pending path:queue)swipe(path.x,path.y,path.time,path.x.length,path.lift);
                }
                if(ready()){deferred.clear();deferredAt=null;}
                if(ready()&&!privateField){
                    Engine data=Config.data;
                    Context app=getApplicationContext();
                    boolean liveOn=liveMode();
                    boolean deep=phaseTwo();
                    final String initialBefore=before();
                    final int langMode=mode;
                    Config.worker.execute(()->{
                        V2Engine v2=Config.v2(app,data);
                        if(v2!=null){
                            if(!initialBefore.isEmpty())v2.prepare(initialBefore,langMode);
                        }else if(liveOn){
                            if(deep)Config.contextual(app,data);
                            else Config.live(app,data);
                        }
                    });
                }
            }
        });
    }
    private void endField(){
        commitPendingCal(null,false);
        Config.flushAllThumb(this);
        events.finish();events=InputEvents.NONE;
        started=false;rules.end();bar.shortcuts.end();clipboard.stop();
        Config.personal.clearRetry();
        if(board!=null)board.cancelTouches();
        clear();resetSpan();
        if(board!=null)board.invalidate();
    }
    @Override public void onFinishInputView(boolean finish){endField();super.onFinishInputView(finish);}
    @Override public void onFinishInput(){endField();super.onFinishInput();}
    @Override public void onDestroy(){endField();clipboard.clear();Config.personal.clearAll();super.onDestroy();}
    @Override public void onUpdateSelection(int os,int oe,int s,int e,int cs,int ce){
        super.onUpdateSelection(os,oe,s,e,cs,ce);
        if(!started||board==null||raw||typing.deletion.selecting())return;
        if(!replacing&&s!=os)events.selectionStep(os==oe&&s==e&&s==os-1);
        if(typing.deletion.canUndo()){
            if(typing.deletion.ownsUpdate(s,e))return;
            typing.deletion.forget();board.invalidate();
        }
        if(s!=e||s!=os&&Math.abs(s-os)>1)typing.interruptSpace();
        // A remote editor can acknowledge a deletion after the immediate text read.
        if(s==e&&s!=os&&memory.retry!=null){
            String actual=before();
            if(memory.matchesRetry(actual)){
                if(shift!=2&&memory.retry.typed.isEmpty())shift=capital&&sentence(actual)?1:0;
                board.invalidate();return;
            }
        }
        if(s!=e||(s!=os||e!=oe)&&(!span.isEmpty()||!expected.isEmpty()||bar.history.available())&&!matches(before())){
            if(!replacing)events.cursor(false,os==oe&&s==e?s-os:0);
            if(s!=e||!Config.personal.matchesAnchorOrErase(before(),V2Personal.nowMs()))Config.personal.clearRetry();
            clear();resetSpan();
            if(s==0&&e==0&&shift!=2)shift=capital?1:0;
            bar.history.show();
            // After an external paste (e.g., Chrome's Paste menu), offer relevant word suggestions.
            if(!replacing&&!privateField&&!raw&&!uri&&s==e&&s>os+1&&board.page==0&&board.down==null){
                suggestAfterPaste(before());
            }
            board.invalidate();
        }
    }
    void suggestAfterPaste(String text){
        if(!started||privateField||raw||uri||text.isEmpty()||text.contains("://"))return;
        if(captions[0].isEmpty()&&captions[1].isEmpty()&&captions[2].isEmpty()){
            if(Character.isWhitespace(text.charAt(text.length()-1)))bar.predict(text);
            else if(!Engine.prefix(text).isEmpty()){
                expected=tail(text);
                bar.predict(text);
            }
        }
    }
    boolean matches(String b){
        return valid(b)||!span.isEmpty()&&b.endsWith(span);
    }
    boolean personalField(){return (ordinary||v2ReviewField)&&!preview&&allowsTools();}
    boolean allowsTools(){
        if(!started||confidential||secret)return false;
        EditorInfo info=getCurrentInputEditorInfo();
        return info!=null&&!sensitive(info.inputType)&&!EditorPrivacy.optedOut(info);
    }
    boolean ready(){return Config.data!=null&&Config.keyboard!=null&&Config.keyboard.english==(mode==1);}
    String before(){
        InputConnection ic=getCurrentInputConnection();
        if(raw||confidential||ic==null)return "";
        CharSequence b=ic.getTextBeforeCursor(128,0);return b==null?"":b.toString().replace('\u00A0',' ');
    }
    static boolean endAfter(CharSequence after){
        if(after==null)return false;
        if(after.length()==0)return true;
        char c=after.charAt(0);
        return c=='\n'||c=='\r'||c=='\u200B'||c=='\uFEFF';
    }
    static boolean sentence(String s){
        int k=s.length()-1;
        while(k>=0&&" \t\"“”(".indexOf(s.charAt(k))>=0)k--;
        return k<0||".!?\n".indexOf(s.charAt(k))>=0;
    }
    static String tail(String s){return s.substring(Math.max(0,s.length()-128));}
    static String upper(String w,int caps){
        if(w.isEmpty())return w;
        if(caps==2)return w.toUpperCase(Locale.ROOT);
        if(caps==1)return w.substring(0,1).toUpperCase(Locale.ROOT)+w.substring(1);
        return w;
    }
    private boolean thumbCalAllowed(){
        return started&&ready()&&!privateField&&!raw&&!literal&&!preview&&prefs!=null&&
            prefs.getBoolean("thumbCal",true)&&!EditorPrivacy.optedOut(getCurrentInputEditorInfo());
    }
    private String thumbProfileKey(){
        boolean en=Config.keyboard!=null?Config.keyboard.english:(mode==1);
        boolean land=board!=null&&board.landscape;
        int dock=board!=null?board.dock:(prefs!=null?prefs.getInt("dock",0):0);
        return ThumbCalibration.profileKey(en,land,dock);
    }
    private void clearPendingCal(){
        pendingCalWord=null;pendingCalProfile=null;pendingCalLayout=null;pendingCalConfident=false;
    }
    private void savePendingCal(String prof,Engine.Layout layout,String word,float[] x,float[] y,int n,boolean confident){
        if(prof==null||layout==null||word==null||n<2){clearPendingCal();return;}
        pendingCalProfile=prof;pendingCalLayout=layout;pendingCalWord=word;
        pendingCalSX=x[0];pendingCalSY=y[0];pendingCalEX=x[n-1];pendingCalEY=y[n-1];
        pendingCalConfident=confident;
    }
    private void commitPendingCal(String overrideWord,boolean userConfirmed){
        String w=overrideWord!=null?overrideWord:pendingCalWord;
        if((userConfirmed||pendingCalConfident)&&w!=null&&pendingCalLayout!=null&&pendingCalProfile!=null&&thumbCalAllowed()){
            ThumbCalibration cal=Config.thumb(this,pendingCalProfile);
            if(cal.observeSwipeEndpoints(pendingCalLayout,w,pendingCalSX,pendingCalSY,pendingCalEX,pendingCalEY,userConfirmed)>0){
                Config.flushThumb(this,pendingCalProfile,false);
            }
        }
        clearPendingCal();
    }
    void observeAlphaTap(String key,float tx,float ty){
        if(!thumbCalAllowed()||key==null||key.length()!=1)return;
        if(pendingCalWord!=null)commitPendingCal(null,false);
        String prof=thumbProfileKey();
        ThumbCalibration cal=Config.thumb(this,prof);
        if(cal.observeTap(Config.keyboard,key.charAt(0),tx,ty))Config.flushThumb(this,prof,false);
    }
    private WordIndex v2Lexicon(){
        V2Engine v2=Config.v2Snapshot(Config.data);
        return v2==null?null:v2.lexicon();
    }
    String format(String w,int caps,String context){
        if(mode!=2&&(w.equals("i")||w.startsWith("i'")) && (mode==1||Config.data.new Context(context).language>=0))caps=Math.max(1,caps);
        if(!privateField&&Config.data!=null){
            String mapped=Config.data.custom.get(w);
            if(mapped!=null)w=mapped;
            else{
                String surf=Config.personal.preferredSurface(w,V2Personal.nowMs());
                if(surf!=null)w=surf;
            }
        }
        return upper(w,caps);
    }
    // The expanded list belongs only to the last explicit English swipe.
    private Engine.Picks pending;
    private String[] pendingV2Bar;
    private Engine pendingOwner;
    private String previous="";
    private int savedCase;
    final String[] extraWords=new String[12], extraKeys=new String[12];
    boolean hasMore(){
        boolean ok=pendingV2Bar!=null||(pending!=null&&mode==1&&refined);
        return started&&ok&&pendingOwner==Config.data&&ready()&&
            !privateField&&!literal&&!raw&&!phraseUndo&&board!=null&&(board.page==0||board.page==4);
    }
    void closeExtra(){
        if(board!=null&&board.page==4)board.switchPage(0);
    }
    boolean matchesSwipe(){
        if(!hasMore()||lastWord.isEmpty())return false;
        InputConnection ic=getCurrentInputConnection();if(ic==null)return false;
        CharSequence selected=ic.getSelectedText(0),after=ic.getTextAfterCursor(1,0);
        String b=before();
        return (selected==null||selected.length()==0)&&endAfter(after)&&
            valid(b)&&b.endsWith(lastWord);
    }
    void moreWords(){
        if(board.page==4){closeExtra();return;}
        if(!matchesSwipe()){clear();board.invalidate();return;}
        cancelReview();
        Arrays.fill(extraWords,null);Arrays.fill(extraKeys,null);
        int j=0;
        if(pendingV2Bar!=null){
            for(int i=1;i<pendingV2Bar.length&&j<extraWords.length;i++){
                String key=pendingV2Bar[i];
                if(key.equalsIgnoreCase(lastWord)||rules.skip(lastWord,key))continue;
                if(key.equalsIgnoreCase(captions[0])||key.equalsIgnoreCase(captions[1])||key.equalsIgnoreCase(captions[2]))continue;
                extraWords[j]=format(key,savedCase,previous);
                int id=pendingOwner.id(key);
                extraKeys[j++]=id>0&&id<pendingOwner.builtIn?key:"";
            }
        }
        if(mode==1&&pending!=null&&pendingOwner.recovery!=null&&j<extraWords.length){
            Engine.Picks results=pendingOwner.recovery.expand(Config.keyboard,pending,previous,mode);
            for(int i=1;i<results.size&&j<extraWords.length;i++){
                String key=pendingOwner.word[results.ids[i]];
                if(key.equalsIgnoreCase(lastWord)||rules.skip(lastWord,key))continue;
                if(pendingOwner.stretched(results.ids[0],results.ids[i],mode))continue;
                if(key.equals(learning[0])||key.equals(learning[1])||key.equals(learning[2]))continue;
                boolean dup=false;
                for(int k=0;k<j;k++)if(extraWords[k]!=null&&extraWords[k].equalsIgnoreCase(key)){dup=true;break;}
                if(dup)continue;
                extraWords[j]=format(key,savedCase,previous);extraKeys[j++]=key;
            }
        }
        if(j==0){
            android.widget.Toast.makeText(this,"No other matches for this swipe",0).show();return;
        }
        renew();board.switchPage(4);
    }
    void chooseExtra(int slot){
        if(!matchesSwipe()||board.page!=4){clear();board.invalidate();return;}
        if(slot<0||slot>=extraWords.length||extraWords[slot]==null)return;
        option(0,extraWords[slot],extraWords[slot],lastWord.length(),extraKeys[slot]);
        choose(0,slot);
    }
    void clear(){
        if(board!=null&&board.page==6)board.switchPage(0);
        memory.reset();
        typing.reset();
        bar.reset();pending=null;pendingV2Bar=null;pendingOwner=null;previous="";
        Arrays.fill(extraWords,null);Arrays.fill(extraKeys,null);closeExtra();
        deferred.clear();deferredAt=null;
        if(!started){
            bar.history.forget();
            if(board!=null){
                board.removeCallbacks(expire);
                if(board.utility!=null)board.switchPage(0);
            }
        }
        lastPath=null;learnedKey=learnedPrevious=favoriteKey=null;
        clearPendingCal();
        revision++;cancelReview();modelOffer=false;expected=lastWord=undoBefore=undoAfter=earlier=idleUndoWord="";phraseUndo=earlierAutoUndo=false;
        Arrays.fill(captions,"");Arrays.fill(replacements,"");Arrays.fill(learning,"");
    }
    boolean insertLiteral(String value){
        if(!started||value.isEmpty())return false;
        clear();resetSpan();renew();
        boolean ok=replace(0,value);
        if(ok)events.expire();
        if(ok&&shift!=2)shift=capital&&sentence(before())?1:0;
        board.invalidate();return ok;
    }
    boolean replace(int count,String replacement){return replace(count,replacement,null);}
    boolean replace(int count,String replacement,String restore){
        InputConnection ic=getCurrentInputConnection();if(ic==null)return false;
        long batchStart=events==InputEvents.NONE?0:android.os.SystemClock.elapsedRealtimeNanos();
        ic.beginBatchEdit();
        boolean accepted=false;
        replacing=true;
        try{
            if(count>0){
                CharSequence sel=ic.getSelectedText(0);
                if(sel!=null&&sel.length()>0)return false;
                if(!ic.deleteSurroundingText(count,0))return false;
            }
            accepted=replacement.isEmpty()||ic.commitText(replacement,1);
            if(accepted)return true;
            if(restore!=null)ic.commitText(restore,1);
            return false;
        }finally{
            try{ic.endBatchEdit();}finally{replacing=false;}
            if(accepted)events.committed(batchStart);
        }
    }
    void setUndo(String left,String old,String added){
        setUndo(left,old,added,false);
    }
    private void setUndo(String left,String old,String added,boolean earlierAuto){
        undoBefore=old;undoAfter=added;expected=tail(left+added);
        earlierAutoUndo=earlierAuto;
    }
    boolean valid(String context){
        return !expected.isEmpty()&&context.endsWith(expected);
    }
    boolean canUndo(){return !undoAfter.isEmpty()||typing.deletion.canUndo();}
    void undo(){undo(false);}
    private void undo(boolean backspace){
        if(typing.deletion.canUndo()){typing.deletion.undo();return;}
        Runnable rollback=null;
        resetSpan();
        String b=before();
        if(undoAfter.length()>128&&valid(b)){
            InputConnection ic=getCurrentInputConnection();
            CharSequence full=ic==null?null:ic.getTextBeforeCursor(undoAfter.length(),0);
            if(full!=null)b=full.toString();
        }
        if(!undoAfter.isEmpty()&&valid(b)&&b.endsWith(undoAfter)){
            // The editor can synchronously call onUpdateSelection and clear the undo buffer.
            String original=undoBefore;
            String undoKey=learnedKey,undoValue=learnedPrevious,undoFavorite=favoriteKey;
            int previous=favoritePrevious;
            int n=undoAfter.length();
            keepSpelling=!original.isEmpty();
            String removed=undoAfter;
            boolean wholeSwipe=original.isEmpty()&&!lastWord.isEmpty()&&removed.endsWith(lastWord);
            Runnable restore=memory.undo(b.substring(0,b.length()-n),original.isEmpty()?removed:"");
            if(replace(n,original)){
                events.undo(backspace,original.length()-n);
                String undoLeft=b.substring(0,b.length()-n);
                if(wholeSwipe){
                    board.swipeRemoved();
                    if(!privateField&&!raw){
                        Config.personal.recordDelete(undoLeft,removed.trim(),V2Personal.nowMs());
                        if(!undoLeft.isEmpty())prepareNext(undoLeft);
                    }
                }else if(!privateField&&!raw&&!original.isEmpty()){
                    String origTok=original.trim();int osp=origTok.indexOf(' ');if(osp>0)origTok=origTok.substring(0,osp);
                    String remTok=removed.trim();int rsp=remTok.indexOf(' ');if(rsp>0)remTok=remTok.substring(0,rsp);
                    Config.personal.recordWord(Config.data,v2Lexicon(),origTok,true,true,sentence(undoLeft),false,mode,V2Personal.nowMs());
                    Config.personal.forgetWord(remTok);
                }
                rollback=restore;
                bar.history.changed(undoLeft,removed,original);
                if(undoKey!=null){
                    Config.shapes(this).edit().putString(undoKey,undoValue).apply();
                    Config.loadShapes(this,prefs.getBoolean("shapes",false)&&!privateField);
                }
                if(undoFavorite!=null){
                    SharedPreferences.Editor ed=Config.choices(this).edit();
                    if(previous<1)ed.remove(undoFavorite);else ed.putInt(undoFavorite,previous);
                    ed.apply();Config.loadChoices(this,prefs.getBoolean("learn",false)&&!privateField);
                }
            }
            if(shift!=2)shift=capital&&sentence(b.substring(0,b.length()-n)+original)?1:0;
        }
        clear();board.invalidate();
        if(rollback!=null)rollback.run();
    }
    void option(int slot,String display,String insert,int del,String learn){
        captions[slot]=display;replacements[slot]=insert;erase[slot]=del;learning[slot]=learn;
    }
    void choose(int index){choose(index,-1);}
    private void choose(int index,int extra){
        if(bar.choose(index))return;
        if(phraseUndo&&index==0){undo();return;}
        Motion.Path selectedPath=lastPath;
        String calProf=pendingCalProfile;
        Engine.Layout calLayout=pendingCalLayout;
        float calSX=pendingCalSX,calSY=pendingCalSY,calEX=pendingCalEX,calEY=pendingCalEY;
        resetSpan();
        CorrectionMemory.Sample sample=memory.current;
        String b=before();
        if(index==2&&modelOffer&&(!preview||!practiceField(getCurrentInputEditorInfo()))){
            clear();board.invalidate();return;
        }
        if(index==2&&!earlier.isEmpty()){
            InputConnection ic=getCurrentInputConnection();
            CharSequence after=ic==null?null:ic.getTextAfterCursor(1,0);
            if(!endAfter(after)){clear();board.invalidate();return;}
            if((liveMode()||v2LiveMode())&&valid(b)&&b.endsWith(replacements[2])&&erase[2]==replacements[2].length())return;
        }
        if(!captions[index].isEmpty()&&valid(b)&&b.length()>=erase[index]){
            int k=b.length()-erase[index];
            String old=b.substring(k),add=replacements[index],fav=learning[index];
            boolean prior=index==2&&!earlier.isEmpty();
            String from=prior?earlier:old,to=prior?captions[index]:add;
            if(replace(erase[index],add)){
                events.pick(from,to,index,extra,prior);
                bar.history.changed(b.substring(0,k),old,add);
                clear();setUndo(b.substring(0,k),old,add);renew();
                if(!privateField&&!raw){
                    Config.personal.clearRetry();
                    if(!to.isEmpty()){
                        Config.personal.recordWord(Config.data,v2Lexicon(),to.trim(),true,true,sentence(b.substring(0,k)),false,mode,V2Personal.nowMs());
                    }
                    if(!prior&&calProf!=null&&calLayout!=null&&!to.isEmpty()&&thumbCalAllowed()){
                        ThumbCalibration cal=Config.thumb(this,calProf);
                        if(cal.observeSwipeEndpoints(calLayout,to.trim(),calSX,calSY,calEX,calEY,true)>0){
                            Config.flushThumb(this,calProf,false);
                        }
                    }
                }
                if(!privateField&&!raw&&!fav.isEmpty()){
                    memory.learn(sample,fav);
                    if(prefs.getBoolean("learn",false)){
                        favoriteKey=fav;favoritePrevious=Config.choices(this).getInt(fav,0);Config.choose(this,fav);
                    }
                    if(selectedPath!=null&&prefs.getBoolean("shapes",false)){
                        learnedKey=Motion.profileKey(Config.keyboard,fav);
                        learnedPrevious=Config.shapes(this).getString(learnedKey,null);
                        Config.saveShape(this,learnedKey,selectedPath.outline());
                    }
                }
                if(shift!=2)shift=0;
                if(!add.endsWith(" ")){
                    lastWord=add;
                    if(!privateField&&!expected.isEmpty())prepareNext(expected);
                    if(!fav.isEmpty())bar.predict(expected);
                }
            }else clear();
        }else clear();
        board.invalidate();
    }
    // Only the uninterrupted suffix composed in this field can be reconsidered.
    // The IME may receive selection callbacks during endBatchEdit, so keep the planned
    // change in local variables and publish its undo state after the transaction.
    boolean write(String b,int del,String value,boolean boundary,Engine.Picks picks){
        return write(b,del,value,boundary,picks,null,null);
    }
    boolean write(String b,int del,String value,boolean boundary,Engine.Picks picks,V2Engine.SwipeState v2State){
        return write(b,del,value,boundary,picks,v2State,null);
    }
    boolean write(String b,int del,String value,boolean boundary,Engine.Picks picks,V2Engine.SwipeState v2State,V2Engine.MotionState daState){
        renew();
        if(raw||phraseMode==2){resetSpan();return replace(del,value);}
        if(!b.endsWith(span)||del>span.length())resetSpan();
        String buffer=span.substring(0,Math.max(0,span.length()-del))+value;
        Map<Integer,Engine.Picks> t=new HashMap<>(traces);
        Map<Integer,V2Engine.SwipeState> vt=new HashMap<>(v2Traces);
        Map<Integer,V2Engine.MotionState> dt=new HashMap<>(daTraces);
        if(del>0){
            int removed=span.length()-del;
            t.keySet().removeIf(pos->pos>=removed);
            vt.keySet().removeIf(pos->pos>=removed);
            dt.keySet().removeIf(pos->pos>=removed);
            shown.removeIf(pos->pos>=removed);
        }
        int wordPos=buffer.lastIndexOf(' ')+1;
        if(picks!=null)t.put(wordPos,picks);
        if(v2State!=null)vt.put(wordPos,v2State);
        if(daState!=null)dt.put(wordPos,daState);
        if(buffer.length()>108){
            int skip=buffer.indexOf(' ',buffer.length()-82)+1;
            if(skip<=0)skip=buffer.length();
            buffer=buffer.substring(skip);
            Map<Integer,Engine.Picks> kept=new HashMap<>();
            for(Map.Entry<Integer,Engine.Picks> entry:t.entrySet())if(entry.getKey()>=skip)kept.put(entry.getKey()-skip,entry.getValue());
            t=kept;
            Map<Integer,V2Engine.SwipeState> keptV2=new HashMap<>();
            for(Map.Entry<Integer,V2Engine.SwipeState> entry:vt.entrySet())if(entry.getKey()>=skip)keptV2.put(entry.getKey()-skip,entry.getValue());
            vt=keptV2;
            Map<Integer,V2Engine.MotionState> keptDa=new HashMap<>();
            for(Map.Entry<Integer,V2Engine.MotionState> entry:dt.entrySet())if(entry.getKey()>=skip)keptDa.put(entry.getKey()-skip,entry.getValue());
            dt=keptDa;
            Set<Integer> moved=new HashSet<>();
            for(int point:shown)if(point>=skip)moved.add(point-skip);
            shown.clear();shown.addAll(moved);
        }
        String suffix="";
        if(boundary&&!buffer.isEmpty()&&!Engine.letter(buffer.charAt(buffer.length()-1))){
            suffix=buffer.substring(buffer.length()-1);buffer=buffer.substring(0,buffer.length()-1);
        }
        Phrases.Fix fix=null;
        long began=events==InputEvents.NONE?0:android.os.SystemClock.elapsedRealtimeNanos();
        // Skip legacy ngram Phrases.check when V2Engine is handling English or Danish Gemma-3 clause review
        if(boundary&&v2State==null&&daState==null&&ready()&&Config.phrases!=null&&buffer.contains(" ")){
            fix=classic?Config.phrases.sequence(buffer,Config.keyboard,mode,t):Config.phrases.check(buffer,Config.keyboard,mode,t);
        }
        boolean offerEarlier=false;
        if(fix!=null&&!rules.skip(fix.oldLabel,fix.newLabel)){
            String old=buffer.substring(fix.offset)+suffix,updated=fix.text+suffix;
            int n=old.length()-value.length()+del;
            InputConnection ic=getCurrentInputConnection();
            CharSequence after=ic==null?null:ic.getTextAfterCursor(1,0);
            if(n>0&&n<=b.length()&&n<=span.length()&&after!=null&&after.length()==0&&
               before().equals(b)&&(b.substring(b.length()-n,b.length()-del)+value).equals(old)){
                if(fix.automatic&&phraseMode==0){
                    if(!replace(n,updated))return false;
                    events.phrase(fix,began);
                    bar.history.changed(b.substring(0,b.length()-n),fix.oldLabel,fix.newLabel);
                    resetSpan();
                    int last=buffer.lastIndexOf(' ')+1;
                    if(last>=fix.offset+fix.oldLabel.length()&&t.containsKey(last)&&suffix.isEmpty()){
                        span=buffer.substring(last);traces.put(0,t.get(last));
                        if(vt.containsKey(last))v2Traces.put(0,vt.get(last));
                        if(dt.containsKey(last))daTraces.put(0,dt.get(last));
                    }
                    setUndo(b.substring(0,b.length()-n),old,updated,true);
                    phraseUndo=true;
                    option(0,"↶ "+fix.oldLabel,"",0,"");
                    return true;
                }
                offerEarlier=true;
            }
        }
        if(!replace(del,value))return false;
        span=buffer+suffix;traces.clear();traces.putAll(t);v2Traces.clear();v2Traces.putAll(vt);daTraces.clear();daTraces.putAll(dt);
        if(!suffix.isEmpty()&&!suffix.equals(" ")&&!suffix.equals(","))resetSpan();
        if(offerEarlier){
            earlier=fix.oldLabel;
            option(2,fix.newLabel,fix.text+suffix,buffer.length()-fix.offset+suffix.length(),"");
            expected=tail(b.substring(0,b.length()-del)+value);
        }
        return true;
    }
    void swipe(float[] x,float[] y,long[] time,int n){
        swipe(x,y,time,n,time[n-1]);
    }
    void swipe(float[] x,float[] y,long[] time,int n,long lift){
        if(raw||!started)return;
        keepSpelling=false;
        if(!ready()){
            if(deferred.isEmpty())deferredAt=before();
            if(deferred.size()<6)deferred.add(new Pending(x,y,time,n,lift));
            return;
        }
        boolean hasV2=Config.v2Snapshot(Config.data)!=null;
        if(liveMode()||v2LiveMode()||v2DanishLiveMode()){
            long pauseLimit=hasV2?V2_PAUSE_MS:LiveReview.PAUSE_MS;
            if(lastLift>0&&time[0]-lastLift>=pauseLimit)resetSpan();
            lastLift=lift;
        }
        InputEvents.SwipeTiming timing=events==InputEvents.NONE?null:new InputEvents.SwipeTiming();
        String b=before();char end=b.isEmpty()?0:b.charAt(b.length()-1);
        if(timing!=null)timing.read=android.os.SystemClock.elapsedRealtimeNanos();
        boolean space=Character.isLetterOrDigit(end)||".,?!;:)]".indexOf(end)>=0;
        String extra=space?" ":"",left=b+extra;
        String priorSpan=span;
        NextContext.State priorState=nextContext;
        Engine e=Config.data;
        if(pendingCalWord!=null)commitPendingCal(null,false);
        float[] ax=x,ay=y;
        String calProf=thumbCalAllowed()?thumbProfileKey():null;
        if(calProf!=null&&n>0){
            ThumbCalibration cal=Config.thumb(this,calProf);
            if(cal.isActive()){
                if(calX==null||calX.length<n){calX=new float[Math.max(n,128)];calY=new float[calX.length];}
                if(cal.adjustPath(Config.keyboard,x,y,n,calX,calY)){ax=calX;ay=calY;}
            }
        }
        boolean wide=refined&&mode==1&&!privateField&&!preview&&Config.wideSearch(prefs);
        V2Engine v2=(wide&&!literal)?Config.v2Snapshot(e):null;
        V2Engine.Result v2Result=null;
        boolean v2IsOpener=false;
        long v2Now=0L;
        if(v2!=null){
            v2IsOpener=sentence(b);
            v2Now=V2Personal.nowMs();
            v2Result=v2.recognize(Config.keyboard,ax,ay,time,n,b,left,v2IsOpener,priorState,Config.meaningSnapshot(),
                privateField?null:Config.personal,v2Now);
        }
        if(v2Result!=null){
            if(timing!=null){timing.original=v2Result.picks;timing.chosen=v2Result.picks;long now=android.os.SystemClock.elapsedRealtimeNanos();timing.recognized=now;timing.ranked=now;}
            int caps=shift;
            String first=v2Result.first;
            Motion.Path mPath=v2Result.picks!=null?v2Result.picks.path:null;
            CorrectionMemory.Retry retry=memory.continuing(b);
            CorrectionMemory.Sample sample=memory.recognize(first,mPath);
            boolean personal=sample!=null&&sample.apply;
            String chosenWord=personal?sample.alternative:first;
            String w=format(chosenWord,caps,left);
            boolean pronoun=auto&&capital&&!privateField&&mode!=2&&b.endsWith(" i")&&span.endsWith(" i")
                    &&(mode==1||e.new Context(b.substring(0,b.length()-1)).language>.25f);
            int remove=pronoun?1:0;
            String posted=(pronoun?"I":"")+extra+w;
            Phrases.Fix carried=waiting!=null&&remove==0&&safeToReviseV2(b)?waiting:null;
            InputEvents.Review joined=carried==null?null:waitingReview;
            if(carried!=null)waitingReview=null;
            clear();
            if(carried!=null&&applyReview(carried,b,posted,v2Result.picks,v2Result.state)){
                if(joined!=null)joined.finish(carried.newLabel,"pending_join");
                left=expected.substring(0,expected.length()-w.length());
                renew();
            }else{
                if(carried!=null){
                    if(joined!=null)joined.finish(carried.newLabel,"join_rejected");
                    if(!(liveMode()||v2LiveMode())||!atEnd(b)||!replace(0,posted))return;
                    resetSpan();renew();
                }else if(!write(b,remove,posted,true,v2Result.picks,v2Result.state))return;
                if(!phraseUndo)setUndo(b.substring(0,b.length()-remove),pronoun?"i":"",posted);
            }
            lastWord=w;
            if(!privateField&&!raw&&!literal&&!preview){
                Config.personal.clearEraseTrack();
                boolean retried=v2Result.state!=null&&v2Result.state.isRetried();
                if(!retried)Config.personal.clearRetry();
                boolean v2Conf=v2Result.state!=null&&!v2Result.state.uncertain&&v2Result.state.initialOdds>=3.5f
                        &&(v2IsOpener||v2Result.state.cands[v2Result.state.incumbent].lmLogP>=-10.5f);
                if(v2Conf){
                    Config.personal.recordWord(e,v2.lexicon(),w,false,false,v2IsOpener,true,v2Now);
                }
                savePendingCal(calProf,Config.keyboard,chosenWord,x,y,n,v2Conf&&v2Result.state.initialOdds>=4.0f);
            }
            memory.current=sample;
            if(retry!=null&&!phraseUndo)memory.learn(retry.sample,retry.typed.isEmpty()?w:retry.typed);
            if(!privateField&&prefs.getBoolean("shapes",false))lastPath=mPath;
            if(shift!=2)shift=0;
            String preferred=sample==null?null:personal?first:sample.alternative;
            String[] v2Bar=v2Result.bar;
            int j=1;
            for(int slot=0;slot<3;slot++){
                if(!captions[slot].isEmpty())continue;
                if(preferred!=null){
                    String display=format(preferred,caps,left);
                    int pid=e.id(preferred);
                    option(slot,display,display,w.length(),pid>0&&pid<e.builtIn?preferred:"");
                    preferred=null;
                    continue;
                }
                while(j<v2Bar.length&&(v2Bar[j].equalsIgnoreCase(chosenWord)||rules.skip(w,v2Bar[j])||
                        sample!=null&&v2Bar[j].equals(sample.alternative)))j++;
                if(j>=v2Bar.length)break;
                String alt=v2Bar[j++],display=format(alt,caps,left);
                int aid=e.id(alt);
                option(slot,display,display,w.length(),aid>0&&aid<e.builtIn?alt:"");
            }
            pending=v2Result.picks;pendingV2Bar=v2Bar;pendingOwner=e;previous=tail(left);savedCase=caps;
            bar.emoji(expected,2);
            InputEvents.Swipe recorded=events.swipe(w,x,y,time,n,lift,timing);
            String beforeWord=expected.endsWith(w)?expected.substring(0,expected.length()-w.length()):left;
            bar.history.remember(beforeWord,w,v2Result.picks,caps,recorded);
            board.invalidate();
            prepareNext(expected.isEmpty()?span:expected);
            if(v2LiveAllowed()&&(v2Result.state==null||!v2Result.state.uncertain)){
                scoreV2Previous(v2Result.first);
            }
            return;
        }
        // Danish & Bilingual V2 bridge: Motion (29 keys a-z + æøå) + V2.3 Personalization + Gemma-3 multi-word clause review!
        V2Engine v2Da=(!wide&&!classic&&!literal&&!privateField&&!preview&&Config.wideSearch(prefs))?Config.v2Snapshot(e):null;
        V2Engine.MotionResult daResult=null;
        long daNow=0L;
        boolean daIsOpener=false;
        if(v2Da!=null){
            daIsOpener=sentence(b);
            daNow=V2Personal.nowMs();
            daResult=v2Da.recognizeMotion(Config.keyboard,ax,ay,time,n,b,left,mode,refined,Config.personal,daNow);
        }
        if(daResult!=null){
            if(timing!=null){timing.original=daResult.picks;timing.chosen=daResult.picks;long now=android.os.SystemClock.elapsedRealtimeNanos();timing.recognized=now;timing.ranked=now;}
            int caps=shift;
            String first=daResult.first;
            Motion.Path mPath=daResult.picks!=null?daResult.picks.path:null;
            CorrectionMemory.Retry retry=memory.continuing(b);
            CorrectionMemory.Sample sample=memory.recognize(first,mPath);
            boolean personal=sample!=null&&sample.apply;
            String chosenWord=personal?sample.alternative:first;
            String w=format(chosenWord,caps,left);
            boolean pronoun=auto&&capital&&!privateField&&mode!=2&&b.endsWith(" i")&&span.endsWith(" i")
                    &&e.new Context(b.substring(0,b.length()-1)).language>.25f;
            int remove=pronoun?1:0;
            String posted=(pronoun?"I":"")+extra+w;
            Phrases.Fix carried=waiting!=null&&remove==0&&safeToReviseV2Da(b)?waiting:null;
            InputEvents.Review joined=carried==null?null:waitingReview;
            if(carried!=null)waitingReview=null;
            clear();
            if(carried!=null&&applyReview(carried,b,posted,daResult.picks,null,daResult.state)){
                if(joined!=null)joined.finish(carried.newLabel,"pending_join");
                left=expected.substring(0,expected.length()-w.length());
                renew();
            }else{
                if(carried!=null){
                    if(joined!=null)joined.finish(carried.newLabel,"join_rejected");
                    if(!v2DanishLiveMode()||!atEnd(b)||!replace(0,posted))return;
                    resetSpan();renew();
                }else if(!write(b,remove,posted,true,daResult.picks,null,daResult.state))return;
                if(!phraseUndo)setUndo(b.substring(0,b.length()-remove),pronoun?"i":"",posted);
            }
            lastWord=w;
            if(!privateField&&!raw&&!literal&&!preview){
                Config.personal.clearEraseTrack();
                boolean retried=daResult.state!=null&&daResult.state.isRetried();
                if(!retried)Config.personal.clearRetry();
                if(daResult.state!=null&&daResult.state.initialOdds>=3.5f){
                    Config.personal.recordWord(e,v2Da.lexicon(),w,false,false,daIsOpener,true,mode,daNow);
                }
                savePendingCal(calProf,Config.keyboard,chosenWord,x,y,n,daResult.state!=null&&daResult.state.initialOdds>=4.0f);
            }
            memory.current=sample;
            if(retry!=null&&!phraseUndo)memory.learn(retry.sample,retry.typed.isEmpty()?w:retry.typed);
            if(!privateField&&prefs.getBoolean("shapes",false))lastPath=mPath;
            if(shift!=2)shift=0;
            String preferred=sample==null?null:personal?first:sample.alternative;
            String[] daBar=daResult.bar;
            int j=1;
            for(int slot=0;slot<3;slot++){
                if(!captions[slot].isEmpty())continue;
                if(preferred!=null){
                    String display=format(preferred,caps,left);
                    int pid=e.id(preferred);
                    option(slot,display,display,w.length(),pid>0&&pid<e.builtIn?preferred:"");
                    preferred=null;
                    continue;
                }
                while(j<daBar.length&&(daBar[j].equalsIgnoreCase(chosenWord)||rules.skip(w,daBar[j])||
                        sample!=null&&daBar[j].equals(sample.alternative)))j++;
                if(j>=daBar.length)break;
                String alt=daBar[j++],display=format(alt,caps,left);
                int aid=e.id(alt);
                option(slot,display,display,w.length(),aid>0&&aid<e.builtIn?alt:"");
            }
            pending=daResult.picks;pendingV2Bar=daBar;pendingOwner=e;previous=tail(left);savedCase=caps;
            bar.emoji(expected,2);
            InputEvents.Swipe recorded=events.swipe(w,x,y,time,n,lift,timing);
            String beforeWord=expected.endsWith(w)?expected.substring(0,expected.length()-w.length()):left;
            bar.history.remember(beforeWord,w,daResult.picks,caps,recorded);
            board.invalidate();
            prepareNext(expected.isEmpty()?span:expected);
            if(v2DanishLiveAllowed()){
                scoreDanishPrevious();
            }
            return;
        }
        Engine.Picks p=wide?e.motion.wide(Config.keyboard,ax,ay,time,n,left):classic?Config.keyboard.classic(ax,ay,n,left,mode):Config.keyboard.version(ax,ay,time,n,left,mode,refined);
        if(timing!=null){timing.original=p;timing.recognized=android.os.SystemClock.elapsedRealtimeNanos();}
        if(p.size==0)return;
        if(literal){
            // Read-only swipe in address/filter fields: never learn or replace a highlighted URL suffix,
            // but use V3 recognition (when available) and surface alternatives in the suggestion bar.
            InputConnection ic=getCurrentInputConnection();
            if(ic==null)return;
            CharSequence prev=ic.getTextBeforeCursor(1,0);
            boolean gap=prev!=null&&prev.length()>0&&Character.isLetterOrDigit(prev.charAt(prev.length()-1));
            int caps=shift;
            String chosenWord=e.word[p.ids[0]];
            String[] alts=null;
            if(!confidential&&Config.wideSearch(prefs)){
                V2Engine litV2=Config.v2Snapshot(e);
                if(litV2!=null){
                    if(mode==1&&refined){
                        V2Engine.Result lr=litV2.recognize(Config.keyboard,ax,ay,time,n,"","",false,null,null,null,0L);
                        if(lr!=null){chosenWord=lr.first;alts=lr.bar;}
                    }else if(!classic){
                        V2Engine.MotionResult mr=litV2.recognizeMotion(Config.keyboard,ax,ay,time,n,"","",mode,refined,null,0L);
                        if(mr!=null){chosenWord=mr.first;alts=mr.bar;}
                    }
                }
            }
            String word=upper(chosenWord,caps);
            String posted=(gap?" ":"")+word;
            String beforeSwipe=confidential?"":before();
            clear();resetSpan();
            if(!replace(0,posted))return;
            lastWord=word;
            if(!confidential){
                setUndo(beforeSwipe,"",posted);
                int slot=0;
                if(alts!=null){
                    for(int i=1;i<alts.length&&slot<3;i++){
                        if(alts[i].equalsIgnoreCase(chosenWord))continue;
                        String disp=upper(alts[i],caps);
                        option(slot++,disp,disp,word.length(),"");
                    }
                }else{
                    for(int i=1;i<p.size&&slot<3;i++){
                        String alt=e.word[p.ids[i]];
                        if(alt.equalsIgnoreCase(chosenWord)||e.stretched(p.ids[0],p.ids[i],mode))continue;
                        String disp=upper(alt,caps);
                        option(slot++,disp,disp,word.length(),"");
                    }
                }
            }
            if(shift!=2)shift=0;
            board.invalidate();return;
        }
        int caps=shift;
        String first=e.word[p.ids[0]];
        CorrectionMemory.Retry retry=memory.continuing(b);
        CorrectionMemory.Sample sample=memory.recognize(first,p.path);
        SwipeRank rank=phaseTwo()&&e.recovery!=null&&p.path!=null&&p.geometry!=null&&n>=5&&time[n-1]>time[0]
            ?new SwipeRank(e,Config.keyboard,p.path):null;
        FirstRanker.Outcome fastOutcome=null;
        if(rank!=null&&(sample==null||sample.alternative==null)){
            Engine.Picks checked=rank.first(p);
            if(checked!=p&&!rules.skip(first,e.word[checked.ids[0]])){
                p=checked;first=e.word[p.ids[0]];
                sample=memory.recognize(first,p.path);
            }
            if((sample==null||sample.alternative==null)&&e.fastStroke!=null&&e.firstRanker!=null){
                fastOutcome=e.firstRanker.rank(e,Config.keyboard,e.fastStroke,p,left,priorSpan,priorState);
                if(fastOutcome!=null){
                    if(timing!=null)timing.fastStroke="ranked";
                    if(fastOutcome.swapped&&!rules.skip(first,e.word[fastOutcome.picks.ids[0]])){
                        p=fastOutcome.picks;first=e.word[p.ids[0]];
                        if(timing!=null)timing.fastStroke="swapped";
                        sample=memory.recognize(first,p.path);
                    }
                }
            }
            if((sample==null||sample.alternative==null)&&!priorSpan.isEmpty()){
                boolean matched=priorState!=null&&priorState.h12!=null&&NextContext.anchor(priorSpan).equals(priorState.anchor);
                if(timing!=null&&matched)timing.nextPrior=priorState.hc8!=null?"deep":"fast";
                Engine.Picks contextual=NextContext.first(e,Config.keyboard,p,priorSpan,priorState);
                if(contextual!=p&&!rules.skip(first,e.word[contextual.ids[0]])){
                    p=contextual;first=e.word[p.ids[0]];
                    if(timing!=null)timing.nextPrior="swapped";
                    sample=memory.recognize(first,p.path);
                }
            }
        }
        if(timing!=null){timing.chosen=p;timing.ranked=android.os.SystemClock.elapsedRealtimeNanos();}
        boolean personal=sample!=null&&sample.apply;
        String w=format(personal?sample.alternative:first,caps,left);
        // A tap on i followed immediately by a swipe never passes through the space key.
        boolean pronoun=auto&&capital&&!privateField&&mode!=2&&b.endsWith(" i")&&span.endsWith(" i")
                &&(mode==1||e.new Context(b.substring(0,b.length()-1)).language>.25f);
        int remove=pronoun?1:0;
        String posted=(pronoun?"I":"")+extra+w;
        Phrases.Fix carried=waiting!=null&&remove==0&&safeToRevise(b)?waiting:null;
        InputEvents.Review joined=carried==null?null:waitingReview;
        if(carried!=null)waitingReview=null;
        clear();
        if(carried!=null&&applyReview(carried,b,posted,p)){
            if(joined!=null)joined.finish(carried.newLabel,"pending_join");
            left=expected.substring(0,expected.length()-w.length());
            renew();
        }else{
            if(carried!=null){
                if(joined!=null)joined.finish(carried.newLabel,"join_rejected");
                // Some editors allow insertion but reject deletion. Retry only
                // the new swipe if the exact original text is still intact.
                if(!liveMode()||!atEnd(b)||!replace(0,posted))return;
                resetSpan();renew();
            }else if(!write(b,remove,posted,true,p))return;
            if(!phraseUndo)setUndo(b.substring(0,b.length()-remove),pronoun?"i":"",posted);
        }
        lastWord=w;
        savePendingCal(calProf,Config.keyboard,personal?sample.alternative:first,x,y,n,p.size==1||p.size>=2&&p.scores[0]-p.scores[1]>=1.5f);
        memory.current=sample;
        if(retry!=null&&!phraseUndo)memory.learn(retry.sample,retry.typed.isEmpty()?w:retry.typed);
        if(!privateField&&prefs.getBoolean("shapes",false))lastPath=p.path;
        if(shift!=2)shift=0;
        String preferred=sample==null?null:personal?first:sample.alternative;
        int[] order=rank==null?p.ids:fastOutcome!=null&&fastOutcome.barOrder!=null&&fastOutcome.barOrder[0]==p.ids[0]
            ?rank.withShort(p.ids[0],fastOutcome.barOrder):rank.alternatives(p);
        if(rank!=null&&!priorSpan.isEmpty())order=NextContext.alternatives(e,p,order,priorSpan,priorState);
        int count=rank==null?p.size:order.length;
        int j=1;
        for(int slot=0;slot<3;slot++){
            if(!captions[slot].isEmpty())continue;
            if(preferred!=null){
                String display=format(preferred,caps,left);
                option(slot,display,display,w.length(),preferred);preferred=null;
                continue;
            }
            while(j<count&&(rules.skip(w,e.word[order[j]])||e.stretched(p.ids[0],order[j],mode)||
                    sample!=null&&e.word[order[j]].equals(sample.alternative)))j++;
            if(j==count)break;
            String alt=e.word[order[j++]],display=format(alt,caps,left);
            option(slot,display,display,w.length(),alt);
        }
        if(refined&&mode==1&&!privateField&&!raw&&!literal&&!phraseUndo&&p.path!=null&&e.recovery!=null){
            pending=p;pendingOwner=e;previous=tail(left);savedCase=caps;
        }
        bar.emoji(expected,2);
        LiveReview.Idle idle=!liveAllowed()?LiveReview.Idle.DISABLED:
            phaseTwo()?LiveReview.idle(e,span,p):LiveReview.Idle.STANDARD;
        if(timing!=null)timing.idle=idle;
        InputEvents.Swipe recorded=events.swipe(w,x,y,time,n,lift,timing);
        String beforeWord=expected.endsWith(w)?expected.substring(0,expected.length()-w.length()):left;
        bar.history.remember(beforeWord,w,p,caps,recorded);
        board.invalidate();
        if(idle!=LiveReview.Idle.DISABLED){
            scoreSwipe(Trigger.NEXT_WORD);
            if(phaseTwo())prepareNext(span);
            int delay=idle.delay();
            idleTrigger=delay==0?Trigger.FAST_IDLE:Trigger.IDLE_350MS;
            board.postDelayed(idleReview,delay);
        }else reviewSentence();
    }
    private void prepareNext(String text){
        if(!ready()||board==null||privateField||raw||literal)return;
        final Engine data=Config.data;
        final V2Engine v2=Config.v2Snapshot(data);
        if(v2==null&&!phaseTwo())return;
        String anchor=NextContext.anchor(text);
        if(anchor.isEmpty()){cancelNextContext();return;}
        final long ticket;
        synchronized(nextLock){ticket=++nextTicket;deepNextText=text;}
        board.removeCallbacks(deepNext);
        final Context app=getApplicationContext();
        NextContext.State current=nextContext;
        if(v2!=null){
            final int langMode=mode;
            Config.worker.execute(()->{
                if(ticket!=nextTicket||Config.data!=data)return;
                v2.prepare(text,langMode);
                if(ticket!=nextTicket)return;
                Meaning m1=Config.meaning(app),m2=Config.companion(app);
                if(m1!=null){
                    NextContext.State fast=NextContext.fast(text,m1,m2);
                    if(fast!=null)synchronized(nextLock){if(ticket==nextTicket)nextContext=fast;}
                }
            });
            return;
        }
        if(current==null||!anchor.equals(current.anchor)){
            Config.worker.execute(()->{
                if(ticket!=nextTicket||Config.data!=data)return;
                Meaning m1=Config.meaning(app),m2=Config.companion(app);
                if(m1==null||ticket!=nextTicket)return;
                NextContext.State fast=NextContext.fast(text,m1,m2);
                if(fast!=null)synchronized(nextLock){if(ticket==nextTicket)nextContext=fast;}
            });
        }
        board.postDelayed(deepNext,DEEP_NEXT_MS);
    }
    private void runDeepNext(){
        if(!phaseTwo()||!ready()||board==null||board.down!=null||board.page!=0)return;
        final String text=deepNextText;
        String anchor=NextContext.anchor(text);
        if(anchor.isEmpty()||!anchor.equals(NextContext.anchor(span)))return;
        NextContext.State current=nextContext;
        if(current!=null&&anchor.equals(current.anchor)&&current.hc8!=null)return;
        final long ticket=nextTicket;
        final Engine data=Config.data;
        final Context app=getApplicationContext();
        Config.worker.execute(()->{
            if(ticket!=nextTicket||Config.data!=data)return;
            Meaning ctx=Config.contextualModel(app);
            if(ctx==null||ticket!=nextTicket)return;
            Config.nextPool(data,ctx);
            NextContext.State upgraded=NextContext.upgrade(nextContext,text,Config.meaning(app),Config.companion(app),ctx);
            if(upgraded!=null)synchronized(nextLock){if(ticket==nextTicket)nextContext=upgraded;}
        });
    }
    // Each request belongs to one editor state. Only the worker reads the models.
    private Trigger idleTrigger;
    private final Runnable idleReview=()->{
        if(!liveAllowed())return;
        if(board.down!=null)skipTarget(idleTrigger,"finger_down");
        else scoreSwipe(idleTrigger);
    };
    private static final long V2_PAUSE_MS=15000L;
    private Phrases.Fix waiting;
    private InputEvents.Review waitingReview;
    private long lastLift;
    private boolean ordinary,v2ReviewField;

    void discardCarry(){
        if(waitingReview!=null)waitingReview.finish(waiting.newLabel,"join_canceled");
        waitingReview=null;waiting=null;
    }
    void cancelReview(){
        reviewRequest++;
        discardCarry();
        if(board!=null)board.removeCallbacks(idleReview);
    }
    boolean liveMode(){
        return started&&ordinary&&refined&&mode==1&&phraseMode==0&&!preview&&!privateField&&!literal&&!raw;
    }
    boolean v2LiveMode(){
        return started&&v2ReviewField&&refined&&mode==1&&phraseMode==0&&!preview&&!privateField&&!literal&&!raw&&Config.wideSearch(prefs);
    }
    boolean v2DanishLiveMode(){
        return started&&v2ReviewField&&!classic&&mode!=1&&phraseMode==0&&!preview&&!privateField&&!literal&&!raw&&Config.wideSearch(prefs);
    }
    private boolean v2LiveAllowed(){
        return v2LiveMode()&&ready()&&board!=null&&board.page==0&&Config.phrases!=null&&
            !phraseUndo&&(!lastWord.isEmpty()||span.endsWith(" "))&&!expected.isEmpty();
    }
    private boolean v2DanishLiveAllowed(){
        return v2DanishLiveMode()&&ready()&&board!=null&&board.page==0&&Config.phrases!=null&&
            !phraseUndo&&(!lastWord.isEmpty()||span.endsWith(" "))&&!expected.isEmpty();
    }
    private boolean safeToReviseV2(String b){
        return v2LiveAllowed()&&valid(b)&&b.endsWith(span)&&atEnd(b);
    }
    private boolean safeToReviseV2Da(String b){
        return v2DanishLiveAllowed()&&valid(b)&&b.endsWith(span)&&atEnd(b);
    }
    boolean phaseTwo(){
        return liveMode()&&Config.wideSearch(prefs);
    }
    /** Run V2 1-word lookahead + multi-word Bayesian Gemma-3 clause review on Config.worker. */
    private void scoreV2Previous(String rightWord){
        final String text=span;
        String trimmed=text.endsWith(" ")?text.substring(0,text.length()-1):text;
        int last=trimmed.lastIndexOf(' ')+1;
        if(last<=1||last>=trimmed.length())return;
        final int end=last-1;
        final int offset=trimmed.lastIndexOf(' ',end-1)+1;
        final V2Engine.SwipeState prev=v2Traces.get(offset);
        final Engine data=Config.data;
        final Engine.Layout layout=Config.keyboard;
        final V2Engine v2=Config.v2Snapshot(data);
        if(v2==null)return;
        final String fullBefore=expected.isEmpty()?text:expected;
        final String spanPrefix=fullBefore.endsWith(text)?fullBefore.substring(0,fullBefore.length()-text.length()):"";
        // Snapshot word offsets and saved V2 traces across current span for multi-word clause review (up to 4 words back)
        final List<Integer> wOffs=new ArrayList<>(12), wEnds=new ArrayList<>(12);
        final List<String> wTexts=new ArrayList<>(12);
        final List<V2Engine.SwipeState> wStates=new ArrayList<>(12);
        int pos=0;
        while(pos<trimmed.length()){
            int sp=trimmed.indexOf(' ',pos);
            int we=sp<0?trimmed.length():sp;
            if(we>pos){
                wOffs.add(pos);wEnds.add(we);wTexts.add(trimmed.substring(pos,we));
                wStates.add(v2Traces.get(pos));
            }
            if(sp<0)break;
            pos=sp+1;
        }
        final int nWords=wTexts.size();
        if(nWords<2)return;
        final String oldText=trimmed.substring(offset,end);
        final boolean canRun1Word=prev!=null&&prev.cands!=null&&oldText.equalsIgnoreCase(prev.first)&&!LiveReview.protectedWord(data,prev.first);
        final long ticket=reviewRequest;
        final Context app=getApplicationContext();
        Config.worker.execute(()->{
            if(ticket!=reviewRequest||Config.data!=data)return;
            int targetOffset=offset, targetEnd=end;
            String targetOld=oldText;
            V2Engine.ReviewDecision dec=null;
            if(canRun1Word){
                Meaning m1=Config.meaning(app),m2=Config.companion(app);
                dec=v2.reviewPrevious(prev,rightWord,m1,m2);
            }
            // If 1-word lookahead didn't replace, run pure Bayesian multi-word Gemma-3 clause check (up to 4 words back)
            if(ticket!=reviewRequest||Config.data!=data)return;
            if(dec==null||dec.replacement==null){
                V2Engine.ReviewDecision suggBackup=dec;
                List<String> prefixWords=V2Engine.parseHistory(spanPrefix);
                // Surprisal trigger: if the latest swiped word was shocked by its left context (e.g. "works" after "see how will it"
                // vs after "see how well it"), wake up multi-word clause review even for high-odds earlier words!
                V2Engine.SwipeState newestSt=wStates.get(nWords-1);
                boolean rightSurprised=newestSt!=null&&newestSt.snapActive&&newestSt.cands!=null
                        &&newestSt.cands[newestSt.incumbent].lmLogP<-8.0f;
                int maxChecks=rightSurprised?3:2;
                int checked=0, outlierBonus=0;
                for(int wi=nWords-2;wi>=Math.max(0,nWords-5);wi--){
                    if(ticket!=reviewRequest||Config.data!=data)return;
                    V2Engine.SwipeState st=wStates.get(wi);
                    String curW=wTexts.get(wi);
                    if(st==null||st.cands==null||st.initScores==null||LiveReview.protectedWord(data,curW))continue;
                    float incLm=st.cands[st.incumbent].lmLogP;
                    boolean extremeOutlier=incLm<-12.0f;
                    if(checked>=maxChecks){
                        if(!extremeOutlier||outlierBonus>=1)continue;
                        outlierBonus++;
                    }else if(!rightSurprised&&st.initialOdds>=6.0f&&incLm>=-9.5f){
                        continue;
                    }
                    List<String> leftW=new ArrayList<>(prefixWords.size()+wi);
                    leftW.addAll(prefixWords);
                    for(int j=0;j<wi;j++)leftW.add(wTexts.get(j).toLowerCase(Locale.ROOT));
                    List<String> rightW=new ArrayList<>(4);
                    for(int j=wi+1;j<Math.min(nWords,wi+5);j++)rightW.add(wTexts.get(j).toLowerCase(Locale.ROOT));
                    checked++;
                    V2Engine.ReviewDecision cl=v2.reviewClause(st,curW,leftW,rightW);
                    if(cl!=null&&cl.replacement!=null){
                        dec=cl;targetOffset=wOffs.get(wi);targetEnd=wEnds.get(wi);targetOld=curW;
                        break;
                    }
                }
                if(dec==null)dec=suggBackup;
            }
            if(dec==null||ticket!=reviewRequest)return;
            final V2Engine.ReviewDecision finalDec=dec;
            final int fOff=targetOffset, fEnd=targetEnd;
            final String fOld=targetOld;
            Config.ui.post(()->{
                if(ticket!=reviewRequest||!v2LiveAllowed()||Config.data!=data||Config.keyboard!=layout||!span.equals(text))return;
                if(finalDec.replacement==null){
                    if(finalDec.suggestion!=null&&!V2Engine.blockedReplacement(data,fOld,finalDec.suggestion)){
                        String b=before();
                        if(safeToReviseV2(b)){
                            String left=b.substring(0,b.length()-text.length()+fOff);
                            int caps=fOld.equals(fOld.toUpperCase(Locale.ROOT))?2:Character.isUpperCase(fOld.charAt(0))?1:0;
                            if(!rules.skip(fOld,finalDec.suggestion)){
                                String disp=format(finalDec.suggestion,caps,left);
                                if(!disp.equalsIgnoreCase(fOld))bar.history.offer(left,fOld,disp);
                            }
                        }
                    }
                    return;
                }
                if(V2Engine.blockedReplacement(data,fOld,finalDec.replacement))return;
                Phrases.Fix fix=Config.phrases.rule(text,fOff,fEnd,finalDec.replacement,true);
                if(rules.skip(fix.oldLabel,fix.newLabel))return;
                if(board.down!=null){
                    if(board.down.alpha())waiting=fix;
                    return;
                }
                String b=before();
                if(!safeToReviseV2(b))return;
                if(applyReview(fix,b,"",null,null)){
                    idleEditedAt=android.os.SystemClock.uptimeMillis();
                    idleUndoWord=fix.oldLabel;
                    board.invalidate();
                }
            });
        });
    }
    /** Run exact multi-token Gemma-3 Bayesian clause review for Danish & Bilingual swipes on Config.worker. */
    private void scoreDanishPrevious(){
        final String text=span;
        String trimmed=text.endsWith(" ")?text.substring(0,text.length()-1):text;
        int last=trimmed.lastIndexOf(' ')+1;
        if(last<=1||last>=trimmed.length())return;
        final Engine data=Config.data;
        final Engine.Layout layout=Config.keyboard;
        final V2Engine v2=Config.v2Snapshot(data);
        if(v2==null)return;
        final String fullBefore=expected.isEmpty()?text:expected;
        final String spanPrefix=fullBefore.endsWith(text)?fullBefore.substring(0,fullBefore.length()-text.length()):"";
        final List<Integer> wOffs=new ArrayList<>(12), wEnds=new ArrayList<>(12);
        final List<String> wTexts=new ArrayList<>(12);
        final List<V2Engine.MotionState> wStates=new ArrayList<>(12);
        int pos=0;
        while(pos<trimmed.length()){
            int sp=trimmed.indexOf(' ',pos);
            int we=sp<0?trimmed.length():sp;
            if(we>pos){
                wOffs.add(pos);wEnds.add(we);wTexts.add(trimmed.substring(pos,we));
                wStates.add(daTraces.get(pos));
            }
            if(sp<0)break;
            pos=sp+1;
        }
        final int nWords=wTexts.size();
        if(nWords<2)return;
        final long ticket=reviewRequest;
        Config.worker.execute(()->{
            if(ticket!=reviewRequest||Config.data!=data)return;
            List<String> prefixWords=V2Engine.parseHistory(spanPrefix);
            int targetOffset=-1, targetEnd=-1;
            String targetOld=null;
            V2Engine.ReviewDecision dec=null;
            int checked=0;
            for(int wi=nWords-2;wi>=Math.max(0,nWords-4)&&checked<2;wi--){
                if(ticket!=reviewRequest||Config.data!=data)return;
                V2Engine.MotionState st=wStates.get(wi);
                String curW=wTexts.get(wi);
                if(st==null||st.words==null||st.words.length<2||LiveReview.protectedWord(data,curW))continue;
                List<String> leftW=new ArrayList<>(prefixWords.size()+wi);
                leftW.addAll(prefixWords);
                for(int j=0;j<wi;j++)leftW.add(wTexts.get(j).toLowerCase(Locale.ROOT));
                List<String> rightW=new ArrayList<>(4);
                for(int j=wi+1;j<Math.min(nWords,wi+5);j++)rightW.add(wTexts.get(j).toLowerCase(Locale.ROOT));
                checked++;
                V2Engine.ReviewDecision cl=v2.reviewMotionClause(st,curW,leftW,rightW);
                if(cl!=null){
                    dec=cl;targetOffset=wOffs.get(wi);targetEnd=wEnds.get(wi);targetOld=curW;
                    if(cl.replacement!=null)break;
                }
            }
            if(dec==null||targetOffset<0||ticket!=reviewRequest)return;
            final V2Engine.ReviewDecision finalDec=dec;
            final int fOff=targetOffset, fEnd=targetEnd;
            final String fOld=targetOld;
            Config.ui.post(()->{
                if(ticket!=reviewRequest||!v2DanishLiveAllowed()||Config.data!=data||Config.keyboard!=layout||!span.equals(text))return;
                if(finalDec.replacement==null){
                    if(finalDec.suggestion!=null&&!V2Engine.blockedReplacement(data,fOld,finalDec.suggestion)){
                        String b=before();
                        if(safeToReviseV2Da(b)){
                            String left=b.substring(0,b.length()-text.length()+fOff);
                            int caps=fOld.equals(fOld.toUpperCase(Locale.ROOT))?2:Character.isUpperCase(fOld.charAt(0))?1:0;
                            if(!rules.skip(fOld,finalDec.suggestion)){
                                String disp=format(finalDec.suggestion,caps,left);
                                if(!disp.equalsIgnoreCase(fOld))bar.history.offer(left,fOld,disp);
                            }
                        }
                    }
                    return;
                }
                if(V2Engine.blockedReplacement(data,fOld,finalDec.replacement))return;
                Phrases.Fix fix=Config.phrases.rule(text,fOff,fEnd,finalDec.replacement,true);
                if(rules.skip(fix.oldLabel,fix.newLabel))return;
                if(board.down!=null){
                    if(board.down.alpha())waiting=fix;
                    return;
                }
                String b=before();
                if(!safeToReviseV2Da(b))return;
                if(applyReview(fix,b,"",null,null,null)){
                    idleEditedAt=android.os.SystemClock.uptimeMillis();
                    idleUndoWord=fix.oldLabel;
                    board.invalidate();
                }
            });
        });
    }
    private boolean liveAllowed(){
        return liveMode()&&ready()&&board!=null&&board.page==0&&Config.phrases!=null&&
            !phraseUndo&&!lastWord.isEmpty()&&!expected.isEmpty();
    }
    private static void skipped(InputEvents.Review report,String reason){
        if(report!=null)Config.ui.post(()->report.finish(null,reason));
    }
    private void skipTarget(Trigger trigger,String reason){
        if(events==InputEvents.NONE)return;
        int end=trigger==Trigger.NEXT_WORD?span.lastIndexOf(' '):span.length();
        if(end<=0)return;
        String old=span.substring(span.lastIndexOf(' ',end-1)+1,end);
        InputEvents.Review report=events.review(trigger,null,old);
        if(report!=null)report.finish(null,reason);
    }
    private void scoreSwipe(Trigger trigger){
        boolean idle=trigger!=Trigger.NEXT_WORD;
        if(idle&&!earlier.isEmpty()){skipTarget(trigger,"bar_conflict");return;}
        final Engine data=Config.data;
        final Engine.Layout layout=Config.keyboard;
        final String text=span;
        final LiveReview.Request request=LiveReview.prepare(data,text,traces,idle);
        if(request==null){skipTarget(trigger,"ineligible");return;}
        final int end=request.offset+request.words[request.index].length();
        final InputEvents.Review report=events==InputEvents.NONE?null:
            events.review(trigger,request,text.substring(request.offset,end));
        final long ticket=reviewRequest;
        final Context app=getApplicationContext();
        final boolean deep=phaseTwo();
        request.liveBudget=deep;
        Config.worker.execute(()->{
            if(ticket!=reviewRequest){skipped(report,"superseded");return;}
            LiveReview reader=deep?Config.contextual(app,data):Config.live(app,data);
            if(reader==null||ticket!=reviewRequest){skipped(report,reader==null?"unavailable":"superseded");return;}
            long start=report==null?0:android.os.SystemClock.elapsedRealtimeNanos();
            String word=reader.decide(request,layout,deep);
            if(report!=null)report.computeNanos=android.os.SystemClock.elapsedRealtimeNanos()-start;
            String offered=word==null&&deep?request.suggestion:null;
            if(word==null&&offered==null||ticket!=reviewRequest){
                skipped(report,ticket!=reviewRequest?"superseded":"keep");
                return;
            }
            Config.ui.post(()->{
                if(ticket!=reviewRequest||!liveAllowed()||Config.data!=data||Config.keyboard!=layout||
                    !span.equals(text)){
                    if(report!=null)report.finish(word,ticket!=reviewRequest?"superseded":"protected_or_stale");
                    return;
                }
                if(word==null){
                    int slot=offerSuggestion(data,request,text,idle,offered);
                    if(report!=null){
                        if(slot>=0){report.offered=captions[slot];report.offeredSlot=slot;}
                        report.finish(null,"keep");
                    }
                    return;
                }
                if(LiveReview.protectedWord(data,word)){
                    if(report!=null)report.finish(word,"protected_or_stale");
                    return;
                }
                Phrases.Fix fix=Config.phrases.rule(text,request.offset,end,word,true);
                if(rules.skip(fix.oldLabel,fix.newLabel)){
                    if(report!=null)report.finish(fix.newLabel,"excluded");
                    return;
                }
                // A qualifying Wide Auto decision supersedes a tentative phrase offer.
                if(!deep&&!earlier.isEmpty()&&(!earlier.equals(fix.oldLabel)||!replacements[2].equals(fix.text)||
                    erase[2]!=text.length()-fix.offset)){
                    if(report!=null)report.finish(fix.newLabel,"bar_conflict");
                    return;
                }
                // Don't change a target under a finger. A new swipe can carry the
                // previous decision into its own commit. A tap always has priority.
                if(board.down!=null){
                    if(!idle&&board.down.alpha()){waiting=fix;waitingReview=report;}
                    else if(report!=null)report.finish(fix.newLabel,"finger_down");
                    return;
                }
                String b=before();
                if(!safeToRevise(b)){
                    if(report!=null)report.finish(fix.newLabel,"editor_changed");
                    return;
                }
                boolean applied=applyReview(fix,b,"",null);
                if(applied&&idle){
                    lastWord=fix.newLabel;
                    for(int j=0;j<3;j++)if(!captions[j].isEmpty())erase[j]=lastWord.length();
                    if(deep){
                        idleEditedAt=android.os.SystemClock.uptimeMillis();
                        idleUndoWord=fix.oldLabel;
                        board.invalidate();
                    }
                }
                if(report!=null)report.finish(fix.newLabel,applied?"immediate":"editor_rejected");
            });
        });
    }
    // Surface a strong non-applied background alternative into the rightmost bar slot
    // without moving the first two choices or touching the bar under a finger.
    private int offerSuggestion(Engine data,LiveReview.Request request,String text,boolean idle,String word){
        if(word==null||word.length()<2||LiveReview.protectedWord(data,word))return -1;
        String b=before();
        if(!safeToRevise(b))return -1;
        int end=request.offset+request.words[request.index].length();
        String old=text.substring(request.offset,end);
        String left=b.substring(0,b.length()-text.length()+request.offset);
        int caps=idle?savedCase:old.equals(old.toUpperCase(Locale.ROOT))?2:Character.isUpperCase(old.charAt(0))?1:0;
        if(rules.skip(old,word))return -1;
        String display=format(word,caps,left);
        if(display.equalsIgnoreCase(old))return -1;
        if(!idle){
            bar.history.offer(left,old,display);
            return -1;
        }
        if(board.down!=null||!earlier.isEmpty()||modelOffer||phraseUndo||!b.endsWith(lastWord)||
                !old.equals(lastWord))return -1;
        for(String caption:captions)if(caption.equalsIgnoreCase(display))return -1;
        int slot=2;
        for(int i=0;i<3;i++)if(captions[i].isEmpty()&&!bar.slotBusy(i)){slot=i;break;}
        if(bar.slotBusy(slot))return -1;
        String learn=data.id(word)>0&&data.id(word)<data.builtIn?word:"";
        option(slot,display,display,lastWord.length(),learn);
        bar.history.offer(left,lastWord,display);
        board.invalidate();
        return slot;
    }
    private boolean safeToRevise(String b){
        return liveAllowed()&&valid(b)&&b.endsWith(span)&&atEnd(b);
    }
    boolean atEnd(String b){
        InputConnection ic=getCurrentInputConnection();
        if(ic==null)return false;
        CharSequence selected=ic.getSelectedText(0),after=ic.getTextAfterCursor(1,0);
        return (selected==null||selected.length()==0)&&endAfter(after)&&before().equals(b);
    }
    private boolean applyReview(Phrases.Fix fix,String b,String posted,Engine.Picks incoming){
        return applyReview(fix,b,posted,incoming,null,null);
    }
    private boolean applyReview(Phrases.Fix fix,String b,String posted,Engine.Picks incoming,V2Engine.SwipeState incomingV2){
        return applyReview(fix,b,posted,incoming,incomingV2,null);
    }
    private boolean applyReview(Phrases.Fix fix,String b,String posted,Engine.Picks incoming,V2Engine.SwipeState incomingV2,V2Engine.MotionState incomingDa){
        String old=span.substring(fix.offset),changed=fix.text+posted;
        String left=b.substring(0,b.length()-old.length());
        int newestAt=fix.offset+fix.oldLabel.length()+1;
        Engine.Picks newest=traces.get(newestAt);
        V2Engine.SwipeState newestV2=v2Traces.get(newestAt);
        V2Engine.MotionState newestDa=daTraces.get(newestAt);
        // Keep the existing suggestion buttons in place. The dedicated undo key
        // restores the original spelling, including any swipe just appended.
        String next=span.substring(0,fix.offset)+changed;
        String current=expected;
        expected=tail(left+changed);
        if(!replace(old.length(),changed,old)){
            expected=current;
            return false;
        }
        bar.history.changed(left,fix.oldLabel,fix.newLabel);
        int delta=fix.newLabel.length()-fix.oldLabel.length();
        Map<Integer,V2Engine.SwipeState> keptV2=new HashMap<>();
        for(Map.Entry<Integer,V2Engine.SwipeState> entry:v2Traces.entrySet()){
            int p=entry.getKey();
            if(p<fix.offset)keptV2.put(p,entry.getValue());
            else if(p>fix.offset)keptV2.put(p+delta,entry.getValue());
        }
        Map<Integer,V2Engine.MotionState> keptDa=new HashMap<>();
        for(Map.Entry<Integer,V2Engine.MotionState> entry:daTraces.entrySet()){
            int p=entry.getKey();
            if(p<fix.offset)keptDa.put(p,entry.getValue());
            else if(p>fix.offset)keptDa.put(p+delta,entry.getValue());
        }
        span=next;
        traces.clear();
        v2Traces.clear();
        v2Traces.putAll(keptV2);
        daTraces.clear();
        daTraces.putAll(keptDa);
        int movedAt=fix.offset+fix.newLabel.length()+1;
        if(newest!=null)traces.put(movedAt,newest);
        if(newestV2!=null)v2Traces.put(movedAt,newestV2);
        if(newestDa!=null)daTraces.put(movedAt,newestDa);
        if(incoming!=null)traces.put(span.lastIndexOf(' ')+1,incoming);
        if(incomingV2!=null)v2Traces.put(span.lastIndexOf(' ')+1,incomingV2);
        if(incomingDa!=null)daTraces.put(span.lastIndexOf(' ')+1,incomingDa);
        if(incomingV2==null&&incomingDa==null&&newest!=null)previous=tail(left+fix.newLabel+" ");
        if(!earlier.isEmpty()){
            earlier="";option(2,"","",0,"");board.invalidate();
        }
        setUndo(left,old+posted,changed,old.length()>fix.oldLabel.length());
        bar.afterReview();
        if(phaseTwo()||Config.v2Snapshot(Config.data)!=null)prepareNext(expected.isEmpty()?span:expected);
        return true;
    }
    boolean reviewAllowed(){
        return started&&preview&&practiceField(getCurrentInputEditorInfo())&&ready()&&refined&&mode==1&&!raw&&!literal&&!privateField&&phraseMode!=2&&
                !phraseUndo&&earlier.isEmpty()&&Config.phrases!=null;
    }
    void reviewSentence(){
        if(!reviewAllowed())return;
        final String text=span;
        final Phrases phrases=Config.phrases;
        final SecondRead.ReviewInput input=SecondRead.ReviewInput.prepare(phrases,text,mode,traces);
        if(input==null)return;
        final long ticket=++reviewRequest;
        final Context app=getApplicationContext();
        Config.worker.execute(()->{
            if(ticket!=reviewRequest)return;
            Meaning lm=Config.meaning(app);
            if(ticket!=reviewRequest||lm==null)return;
            List<SecondRead.Choice> pool=SecondRead.rank(lm,input);
            if(pool.isEmpty()||ticket!=reviewRequest)return;
            Config.ui.post(()->{
                if(ticket!=reviewRequest||!reviewAllowed()||Config.phrases!=phrases||
                        board==null||board.down!=null||!span.equals(text))return;
                SecondRead.Choice c=SecondRead.select(pool,input,shown,SecondRead.MARGIN,SecondRead.RELATIVE);
                if(c==null)return;
                int at=input.offsets[c.position];
                String b=before();
                if(!valid(b)||!b.endsWith(text))return;
                InputConnection ic=getCurrentInputConnection();
                if(ic==null)return;
                CharSequence sel=ic.getSelectedText(0),after=ic.getTextAfterCursor(1,0);
                if((sel!=null&&sel.length()!=0)||after==null||after.length()!=0||ticket!=reviewRequest)return;
                Phrases.Fix f=phrases.rule(text,at,at+input.words[c.position].length(),c.word,false);
                // Offer one alternative only. The existing choose / undo path performs all edits.
                modelOffer=true;earlier=f.oldLabel;
                option(2,f.newLabel,f.text,text.length()-at,"");
                shown.add(at);
                board.invalidate();
            });
        });
    }
    void suggest(String b){
        if(!ready()||raw||confidential)return;
        String typed=Engine.prefix(b);
        if(typed.isEmpty()||typed.length()>23)return;
        // In URI/address bars, offer suggestions for plain search words while leaving URLs untouched.
        if(uri){
            int cut=b.length()-typed.length();
            if(cut>0){
                char prev=b.charAt(cut-1);
                if(!Character.isWhitespace(prev))return;
            }
        }
        final int ver=revision,language=mode;
        String stem=typed.toLowerCase(Locale.ROOT),left=b.substring(0,b.length()-typed.length());
        final Engine data=Config.data;
        int caps=Character.isUpperCase(typed.charAt(0))?1:0;
        expected=tail(b);
        if(!privateField){
            bar.offerSave(typed,stem);
            bar.emoji(b,2);
        }
        // All language scoring stays on the input thread to keep favorite updates consistent.
        board.postDelayed(()->{
            if(ver!=revision||!started||Config.data!=data||board.down!=null&&board.down.code.startsWith("pick"))return;
            Engine.Picks p=data.complete(stem,left,language);
            Engine.Picks typos=stem.length()>2&&data.plausibleTypo(stem,language)?data.corrections(stem,left,language):null;
            int k=0;
            if(typos!=null&&typos.size>0){
                String alt=data.word[typos.ids[0]],s=format(alt,caps,left);
                if(!rules.skip(stem,alt))option(k++,s,s,typed.length(),privateField?"":alt);
            }
            for(int j=0;j<p.size&&k<bar.completionSlots();j++){
                String alt=data.word[p.ids[j]],s=format(alt,caps,left);
                if(!s.equals(captions[0])&&!rules.skip(stem,alt))option(k++,s,s,typed.length(),privateField?"":alt);
            }
            events.suggestions(typed,captions);
            board.invalidate();
        },68);
    }
    void space(){
        if(raw||literal){clear();replace(0," ");board.invalidate();return;}
        String b=before(),typed=Engine.prefix(b);
        boolean done=keepSpelling||valid(b)&&(!lastWord.isEmpty()||bar.shortcuts.showing());
        CorrectionMemory.Retry retry=memory.continuing(b);
        keepSpelling=false;
        commitPendingCal(null,false);
        clear();
        if(!done&&auto&&ready()&&typed.equals("i")&&mode!=2){
            String left=b.substring(0,b.length()-1);
            if((left.isEmpty()||left.endsWith(" "))&&format("i",0,left).equals("I")&&write(b,1,"I ",true,null)){
                events.space(typed,"I");
                if(!phraseUndo)setUndo(left,typed,"I ");board.invalidate();return;
            }
        }
        if(!done&&auto&&ready()&&typed.length()>=3&&typed.length()<=19&&
                typed.substring(1).equals(typed.substring(1).toLowerCase(Locale.ROOT))){
            Engine e=Config.data;String stem=typed.toLowerCase(Locale.ROOT),left=b.substring(0,b.length()-typed.length());
            if(left.isEmpty()||Character.isWhitespace(left.charAt(left.length()-1))){
                int best=e.autocorrect(stem,left,mode);
                if(best!=0&&!rules.skip(stem,e.word[best])){
                    String alt=format(e.word[best],Character.isUpperCase(typed.charAt(0))?1:0,left)+" ";
                    if(write(b,typed.length(),alt,true,null)){
                        events.space(typed,alt.trim());
                        if(!phraseUndo)setUndo(left,typed,alt);board.invalidate();return;
                    }
                }
            }
        }
        if(write(b,0," ",!done,null)){
            if(retry!=null&&!phraseUndo&&typed.equals(retry.typed))memory.learn(retry.sample,typed);
            events.space(typed,typed);
            if(!privateField&&!raw&&!typed.isEmpty()){
                Config.personal.clearRetry();
                String leftTyped=b.substring(0,b.length()-typed.length());
                Config.personal.recordWord(Config.data,v2Lexicon(),typed,false,done,sentence(leftTyped),false,mode,V2Personal.nowMs());
            }
            if(!privateField&&!phraseUndo&&!b.isEmpty()&&!b.endsWith(" ")){
                String nextText=b+" ";
                expected=tail(nextText);
                prepareNext(nextText);
                bar.predict(nextText);
                if(!typed.isEmpty()&&Config.v2Snapshot(Config.data)!=null){
                    if(v2LiveAllowed())scoreV2Previous(typed);
                    else if(v2DanishLiveAllowed())scoreDanishPrevious();
                }
            }
        }
        if(shift!=2)shift=capital&&sentence(b+" ")?1:0;
        if(board.page>0)board.switchPage(0);
        board.invalidate();
    }
    void tap(String key){tap(key,false);}
    void tap(String key,boolean numberRow){
        if(!started)return;
        if(liveMode()||v2LiveMode()||v2DanishLiveMode())cancelReview();
        if(!key.equals("space")){keepSpelling=false;typing.interruptSpace();}
        switch(key){
            case "undo":undo();return;
            case "voice":if(voice!=null)voice.open(this);return;
            case "edit":if(allowsTools())board.switchPage(5);return;
            case "tools":if(allowsTools())board.switchPage(7);return;
            case "proof":if(personalField())board.switchPage(8);return;
            case "translate":if(personalField())board.switchPage(9);return;
            case "stickers":if(personalField())board.switchPage(10);return;
            case "gifs":if(personalField())board.switchPage(12);return;
            case "prefs":
                if(board.page==4||hasMore()){moreWords();return;}
                startActivity(new Intent(this,Home.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_CLEAR_TOP));return;
            case "switch":
                getSystemService(InputMethodManager.class).showInputMethodPicker();return;
            case "mode":
                if(preview){
                    android.widget.Toast.makeText(this,"Turn off Sentence preview to change language.",0).show();return;
                }
                int nextMode=prefs.getBoolean("includeBoth",false)?(mode+1)%3:(mode==2?1:2);
                events.mode(mode,nextMode);
                Config.personal.clearRetry();
                bar.history.forget();resetSpan();mode=nextMode;prefs.edit().putInt("mode",mode).apply();clear();board.refresh();warm();return;
            case "shift":
                if(typing.cycleSelection())return;
                long t=android.os.SystemClock.uptimeMillis();
                shift=shift==2?0:t-lastShift<360?2:shift==0?1:0;lastShift=t;board.invalidate();return;
            case "123":case "abc":case "sym":case "emoji":
                board.switchPage(key.equals("123")?1:key.equals("sym")?2:key.equals("emoji")?3:0);return;
            case "dock_expand":
                prefs.edit().putInt("dock",0).apply();board.refresh();return;
            case "dock_flip":
                prefs.edit().putInt("dock",board.dock==1?2:1).apply();board.refresh();return;
            case "dock_toggle":
                int nextDock=board.dock==0?2:board.dock==2?1:0;
                prefs.edit().putInt("dock",nextDock).apply();
                if(board.page==7)board.page=0;
                board.refresh();return;
            case "space":typing.space();return;
            case "del":
                // A correction behind the cursor belongs to the explicit undo button.
                if(!earlierAutoUndo&&!undoAfter.isEmpty()&&valid(before())){
                    if(idleUndoWord.isEmpty()){undo(true);return;}
                    // Absorb a delete already in flight once. Repeats delete normally.
                    long elapsed=android.os.SystemClock.uptimeMillis()-idleEditedAt;
                    if(idleEditedAt>=0&&elapsed>=0&&elapsed<BACKSPACE_GRACE_MS){
                        idleEditedAt=-1;
                        events.backspaceGrace(elapsed);
                        return;
                    }
                }
                events.delete();
                String beforeDel=privateField||raw?"":before();
                String erasedAnchor=beforeDel.isEmpty()?null:Config.personal.onCharDelete(beforeDel,lastWord,V2Personal.nowMs());
                CorrectionMemory.Retry deleting=memory.erasing();
                clear();resetSpan();sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL);
                memory.retry=deleting;
                if(erasedAnchor!=null&&!erasedAnchor.isEmpty())prepareNext(erasedAnchor);
                if(shift!=2)shift=capital&&sentence(before())?1:0;
                board.invalidate();return;
            case "return":
                commitPendingCal(null,false);
                events.expire();
                Config.personal.clearRetry();
                bar.history.forget();clear();resetSpan();
                InputConnection ic=getCurrentInputConnection();
                if(action>1&&ic!=null)ic.performEditorAction(action);
                else sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER);
                if(shift!=2)shift=capital?1:0;board.invalidate();return;
        }
        String b=before();boolean letters=Character.isLetter(key.charAt(0));
        Config.personal.clearEraseTrack();
        CorrectionMemory.Retry retry=letters?memory.continuing(b):null;
        boolean addSpace=!raw&&letters&&valid(b)&&!lastWord.isEmpty()||
            retry!=null&&retry.space&&retry.typed.isEmpty();
        String value=(addSpace?" ":"")+(letters?upper(key,shift):key);
        String shortcut=bar.shortcuts.next(b,value);
        int del=!raw&&".,?!;:".contains(key)&&b.length()>1&&b.endsWith(" ")&&
            Character.isLetterOrDigit(b.charAt(b.length()-2))?1:0;
        if(".,?!;:".contains(key))commitPendingCal(null,false);
        clear();
        if(!write(b,del,value,".,!?;:".contains(key),null))return;
        if(events!=InputEvents.NONE){
            events.typed(value,!addSpace&&letters&&!b.isEmpty()&&Engine.letter(b.charAt(b.length()-1)));
            if(numberRow)events.numberRow();
        }
        if(retry!=null&&retry.typed.length()<23){
            retry.typed+=addSpace?value.substring(1):value;memory.retry=retry;
        }
        if(shift!=2)shift=capital&&".!?".contains(key)?1:0;
        if(".!?".contains(key))bar.history.forget();
        bar.shortcuts.typed(shortcut,b+value);
        if(letters)suggest(b+value);
        board.invalidate();
    }
    void move(int direction){
        events.cursor(true,0);
        clear();resetSpan();sendDownUpKeyEvents(direction<0?KeyEvent.KEYCODE_DPAD_LEFT:KeyEvent.KEYCODE_DPAD_RIGHT);board.invalidate();
    }
}
