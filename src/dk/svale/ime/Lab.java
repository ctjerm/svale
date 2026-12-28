package dk.svale.ime;

import android.content.*;
import android.text.InputType;
import android.view.inputmethod.EditorInfo;
import android.app.AlertDialog;
import android.graphics.*;
import android.os.*;
import android.view.*;
import android.widget.*;
import java.util.*;
import static java.lang.Math.*;

/** Same-gesture comparison with no editor or account required. The model
 * only receives motion and its own guesses. Targets are used after decoding. */
public class Lab extends Home {
    static final String[][] PROMPTS={
        {"do you know if it works","would it be more effective","can you see the difference",
         "please check the previous words","we should meet again tomorrow","their train leaves too early",
         "the weather looks good today","please send the final report","this keyboard feels much better",
         "can we change the time","he thought about the answer","let me know when you arrive"},
        {"jeg ved ikke om det virker","kan du se forskellen","det er meget bedre","hvordan går det med dig",
         "vi skal snart hjem igen","kan vi mødes efter arbejde","jeg tager toget til byen","hvad synes du om det",
         "jeg vil gerne have kaffe","der er ikke mere tid","det bliver godt vejr","skal vi gå en tur"}
    };
    LinearLayout root,body;
    TextView prompt,guide,progress,feedback,save,next,details,period;
    TextView[] guess=new TextView[2],score=new TextView[2];
    Pad pad;
    int lang=1,phrase,index,total,hits[]=new int[2],epoch;
    String[] words,history={"",""};
    String last="",key,custom;
    float[] example;
    final ArrayList<Long> samples=new ArrayList<>();
    boolean active,phraseTest,submitted,reviewFailed;
    TextView ownPrompt,again;
    PhraseScore testTotal,testResult;
    static final int MAX_LIFTS=20;
    Engine model;Engine.Layout layout;
    Joint joint;String reviewed="",meaning="";
    long reviewMs;
    String wide="";
    int extraHits=0,baseHits=0;
    LabSession session;
    final List<Sentence.Swipe> strokes=new ArrayList<>();
    @Override void status(){}
    @Override protected void onCreate(Bundle b){
        lang=Config.mode(Config.prefs(this))==2?2:1;
        super.onCreate(b);
    }
    @Override protected void onResume(){super.onResume();load();}
    @Override protected void onPause(){epoch++;active=false;example=null;if(pad!=null)pad.cancel();super.onPause();}
    void load(){
        active=false;int version=++epoch;
        pad.setAlpha(.38f);prompt.setText("Loading…");progress.setText("GETTING READY");
        save.setEnabled(false);save.setAlpha(.43f);next.setEnabled(false);
        feedback.setText("Preparing the two recognizers…");
        Config.warm(this,lang,()->{
            if(version!=epoch||isFinishing())return;
            if(Config.failed||Config.keyboard==null){feedback.setText("Could not load models. Reopen Swipe lab to retry.");return;}
            model=Config.data;layout=Config.keyboard;
            model.personalize=true;
            Config.loadChoices(this,prefs.getBoolean("learn",false));Config.loadShapes(this,prefs.getBoolean("shapes",false));
            active=true;pad.setAlpha(1);next.setEnabled(true);
            feedback.setText("Both recognizers see the same swipe.");update();
        });
    }
    TextView button(LinearLayout b,String str,int width,int h,float weight,int base,int text,View.OnClickListener call){
        TextView t=label(str,14,text,true);t.setGravity(Gravity.CENTER);add(b,t,width,h,0,weight);
        click(t,base,14,call);return t;
    }
    void reset(){
        custom=null;session=new LabSession();testTotal=new PhraseScore();
        phrase=index=total=0;Arrays.fill(hits,0);samples.clear();begin();
    }
    void begin(){
        submitted=reviewFailed=false;testResult=null;
        words=(custom==null?PROMPTS[lang-1][phrase]:custom).split(" ");index=0;example=null;last="";
        Arrays.fill(history,"");joint=new Joint();reviewed="";meaning="";wide="";extraHits=baseHits=0;strokes.clear();
        for(TextView v:guess)v.setText("–");
        feedback.setText("Both recognizers see the same swipe.");update();scroll.scrollTo(0,0);
    }
    void updateTest(){
        boolean finished=testResult!=null;
        boolean idle=index==0||finished;
        boolean canSubmit=active&&!submitted&&index>0;
        prompt.setText(active?android.text.TextUtils.join(" ",words):"Loading…");
        progress.setText(!active?"GETTING READY":submitted?"REVIEW":"ENGLISH  ·  PHRASE TEST");
        guide.setText(submitted?"Intended phrase":"Swipe one word at a time. Tap a single letter.");
        feedback.setText(!submitted?index+(index==1?" lift":" lifts")+" recorded":
            !finished?"Reading…":reviewFailed?"Reader unavailable. Scored Wide search.":"Reviewed in "+reviewMs+" ms"+
            (samples.size()<20?"":"  ·  Session p95 "+p95()+" ms"));
        period.setText(testTotal.phrases==0?"No completed phrases":"Session   "+testTotal.summary());
        save.setVisibility(submitted?View.GONE:View.VISIBLE);
        save.setEnabled(canSubmit);save.setAlpha(canSubmit?1:.43f);
        next.setText(custom!=null?"Use prompts":finished?"Next phrase":"Skip phrase");
        for(TextView v:new TextView[]{next,ownPrompt,again}){
            v.setEnabled(active&&idle);v.setAlpha(active&&idle?1:.43f);
        }
        if(finished){
            PhraseScore before=PhraseScore.compare(words,wide);
            android.text.SpannableStringBuilder out=new android.text.SpannableStringBuilder();
            resultLine(out,"Wide search",wide,before.matched);
            if(!reviewFailed)resultLine(out,"Sentence",meaning,testResult.matched);
            out.append("\nThis phrase   "+testResult.missed+" missing  ·  "+testResult.extra+" extra  ·  "+testResult.wrong+" wrong");
            details.setText(out);
        }else details.setText(submitted?"":"Choose Finish when you’re done. Missing and extra words count. Review starts automatically at "+MAX_LIFTS+" lifts.");
    }
    void update(){
        boolean finished=phraseTest?submitted:index==words.length;
        // A completed prompt cannot accept input. Free the space for the readings.
        pad.setVisibility(finished?View.GONE:View.VISIBLE);
        details.setBackground(finished?panel(card,16):null);
        int inset=finished?dp(15):0;
        details.setPadding(inset,inset,inset,inset);
        details.setTextSize(finished?14:12);
        details.setTextColor(finished?ink:muted);
        details.setLineSpacing(finished?dp(4):0,1.0f);
        if(phraseTest){updateTest();return;}
        prompt.setText(!active?"Loading…":finished?"Phrase complete":words[index]);
        guide.setText(android.text.TextUtils.join(" ",words));
        progress.setText(!active?"GETTING READY":finished?"REVIEW":"WORD "+(index+1)+" OF "+words.length);
        period.setText(total==0?"No attempts yet":total+" attempt"+(total==1?"":"s")+
                       (samples.isEmpty()?"":"   ·   Refined swipe p95  "+p95()+" ms"));
        for(int i=0;i<2;i++)score[i].setText(total==0?"0 / 0":hits[i]+" / "+total+"  ·  "+Math.round(hits[i]*100f/total)+"%");
        save.setEnabled(example!=null);save.setAlpha(example==null?.43f:1);
        next.setText(custom!=null?"Use prompts":finished?"Next phrase":"Skip phrase");
        if(finished){
            android.text.SpannableStringBuilder out=new android.text.SpannableStringBuilder();
            resultLine(out,"Refined",history[1]);
            resultLine(out,"Motion",history[0]);
            if(lang==1)resultLine(out,"Wide search",wide);
            resultLine(out,"Joint search",reviewed);
            if(lang==1){
                if(meaning.isEmpty())out.append("\nSentence   Reading…");
                else if(reviewFailed)out.append("\nSentence   Unavailable");
                else{
                    resultLine(out,"Sentence",meaning);
                    out.append("\n");
                    String[] before=wide.trim().split(" "),after=meaning.trim().split(" ");
                    boolean changed=false;
                    for(int i=0;i<words.length;i++)if(!before[i].equals(after[i])){
                        if(changed)out.append("   ·   ");
                        out.append(before[i]).append(" → ").append(after[i]);
                        out.append(words[i].equals(after[i])?" ✓":words[i].equals(before[i])?" ×":" ?");
                        changed=true;
                    }
                    if(!changed)out.append("No changes");
                    out.append("   ·   ").append(String.valueOf(reviewMs)).append(" ms");
                }
                if(!meaning.isEmpty()){
                    out.append("\n");
                    int start=out.length();
                    out.append("Session   ").append(session.score());
                    out.setSpan(new android.text.style.StyleSpan(android.graphics.Typeface.BOLD),start,out.length(),android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    out.append("\nvs Wide   ").append(String.valueOf(session.fixed)).append(" fixed   ·   ")
                        .append(String.valueOf(session.spoiled)).append(" made worse");
                    if(session.changedMisses>0)out.append("   ·   ").append(String.valueOf(session.changedMisses)).append(" still wrong");
                }
                out.append("\nTop 10 matches    ").append(String.valueOf(baseHits)).append(" → ")
                     .append(String.valueOf(extraHits)).append(" of ").append(String.valueOf(words.length));
            }
            details.setText(out);
        }else details.setText(lang==1?"Swipe each word or tap a single letter. Each lift counts as one attempt.":"Finish to see how joint search revises Refined’s swipes.");
        pad.invalidate();
    }
    void resultLine(android.text.SpannableStringBuilder text,String title,String value){
        String[] result=value.trim().split(" ");
        int correct=0;
        for(int i=0;i<words.length&&i<result.length;i++)if(words[i].equals(result[i]))correct++;
        resultLine(text,title,value,correct);
    }
    void resultLine(android.text.SpannableStringBuilder text,String title,String value,int correct){
        if(text.length()>0)text.append("\n");
        int start=text.length();
        text.append(title).append("   ").append(String.valueOf(correct)).append("/").append(String.valueOf(words.length));
        text.setSpan(new android.text.style.StyleSpan(android.graphics.Typeface.BOLD),start,text.length(),android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        if(title.equals("Sentence"))text.setSpan(new android.text.style.ForegroundColorSpan(accent),start,text.length(),android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        text.append("    ").append(value.trim());
    }
    long p95(){
        ArrayList<Long> times=new ArrayList<>(samples);Collections.sort(times);
        return max(1,Math.round(times.get((int)ceil(.95*times.size())-1)/1000000.));
    }
    void myPhrase(){
        if(!active)return;
        EditText text=new EditText(this);
        text.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        text.setImeOptions(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING|EditorInfo.IME_ACTION_DONE);
        text.setSingleLine(true);text.setSaveEnabled(false);
        text.setHint(lang==1?"if it works":"om det virker");
        if(custom!=null){text.setText(custom);text.selectAll();}
        FrameLayout wrap=new FrameLayout(this);wrap.setPadding(dp(20),0,dp(20),0);wrap.addView(text);
        AlertDialog dlg=new AlertDialog.Builder(this).setTitle("Try your own words")
            .setMessage("Enter up to ten words. "+(lang==1?"You can test unfamiliar names and tap single letters. ":"Use at least two different letters per word. ")+"Svale keeps this prompt only while you practice.")
            .setView(wrap).setNegativeButton("Cancel",null).setPositiveButton("Practice",null).show();
        dlg.setOnDismissListener(d->{if(!isFinishing())load();});
        dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
            String[] entries=text.getText().toString().toLowerCase(Locale.ROOT).replace('’',(char)39).trim().split("\\s+");
            if(entries.length>10){text.setError("Use up to ten words");return;}
            for(String w:entries){
                if(lang==1){
                    if(!w.matches("[a-z](?:[a-z'-]{0,21}[a-z])?")){
                        text.setError("Use 1–23 characters per word, including internal apostrophes or hyphens");return;
                    }
                    continue;
                }
                if(!w.matches("[a-zæøå][a-zæøå']{0,21}[a-zæøå]")||Motion.letters(w)<2){
                    text.setError("Each word needs 2–23 letters and at least two different keys");return;
                }
                int id=model.id(w);
                if(id==0||id<model.builtIn&&model.freq(id,lang)==0){
                    text.setError("Unknown word “"+w+"”. Add it in Personal words first.");return;
                }
            }
            custom=android.text.TextUtils.join(" ",entries);begin();dlg.dismiss();
        });
    }
    void save(){
        if(example==null)return;
        if(!prefs.getBoolean("shapes",false)){
            new android.app.AlertDialog.Builder(this).setTitle("Learn swipe shapes?")
              .setMessage("Save a compact shape for “"+last+"” and for words you explicitly choose in the keyboard bar. Stored only on this phone. You can turn this off or erase shapes in Svale.")
              .setNegativeButton("Cancel",null).setPositiveButton("Enable and save",(d,i)->{
                  prefs.edit().putBoolean("shapes",true).apply();Config.loadShapes(this,true);save();
              }).show();return;
        }
        if(Config.saveShape(this,key,example)){
            feedback.setText("Saved the shape for “"+last+"” on this phone.");
            example=null;update();
        }
    }
    @Override void render(){
        palette();
        root=new LinearLayout(this);root.setOrientation(1);root.setBackgroundColor(bg);
        root.setOnApplyWindowInsetsListener((v,in)->{
            v.setPadding(in.getSystemWindowInsetLeft(),in.getSystemWindowInsetTop(),in.getSystemWindowInsetRight(),in.getSystemWindowInsetBottom());return in;});
        LinearLayout bar=box(root,6,true);bar.setPadding(dp(10),0,dp(10),0);
        button(bar,"Back",dp(57),44,0,0,accent,v->finish());
        TextView name=label("Swipe lab",21,ink,true);name.setGravity(Gravity.CENTER);add(bar,name,0,44,0,1);
        button(bar,"Reset",dp(57),44,0,0,accent,v->reset());
        scroll=new ScrollView(this);add(root,scroll,-1,0,0,1);scroll.setFillViewport(true);
        page=body=new LinearLayout(this);page.setOrientation(1);
        int edge=max(dp(16),(getResources().getDisplayMetrics().widthPixels-dp(510))/2);
        page.setPadding(edge,dp(4),edge,dp(4));scroll.addView(page);
        LinearLayout switcher=box(body,0,true);switcher.setBackground(panel(tint,15));switcher.setPadding(dp(3),dp(3),dp(3),dp(3));
        for(int mode:new int[]{1,3,2}){
            boolean selected=phraseTest?mode==3:lang==mode;
            button(switcher,mode==1?"English":mode==2?"Dansk":"Phrase test",0,36,1,selected?card:0,selected?accent:muted,v->{
                if(selected)return;
                phraseTest=mode==3;lang=mode==2?2:1;
                render();load();
            });
        }
        LinearLayout q=group(11);q.setBackground(panel(0xff0a4542,20));q.setPadding(dp(18),dp(13),dp(18),dp(14));
        progress=label("",11,0xff91e8c6,true);progress.setLetterSpacing(.10f);add(q,progress,-1,-2,0,0);
        prompt=label("",phraseTest?23:29,0xffffffff,true);add(q,prompt,-1,-2,0,0);
        guide=label("",15,0xffd0e7e2,false);add(q,guide,-1,-2,3,0);
        LinearLayout cards=box(body,10,true);cards.setBaselineAligned(false);
        if(phraseTest)cards.setVisibility(View.GONE);
        for(int i:new int[]{1,0}){
            LinearLayout b=new LinearLayout(this);b.setOrientation(1);b.setPadding(dp(13),dp(10),dp(13),dp(11));
            b.setBackground(panel(card,16));add(cards,b,0,-2,0,1);
            add(b,label(i==1?"REFINED":"MOTION",11,i==1?accent:muted,true),-1,-2,0,0);
            guess[i]=label("–",20,ink,true);guess[i].setSingleLine(true);guess[i].setEllipsize(android.text.TextUtils.TruncateAt.END);
            add(b,guess[i],-1,31,1,0);
            score[i]=label("",13,muted,false);add(b,score[i],-1,-2,1,0);
            if(i==1)add(cards,new View(this),dp(9),1,0,0);
        }
        feedback=label("",14,ink,true);add(body,feedback,-1,-2,10,0);
        period=label("",13,muted,false);add(body,period,-1,-2,3,0);
        details=label("",12,muted,false);
        if(phraseTest)add(body,details,-1,-2,9,0);
        LinearLayout buttons=box(body,11,true);
        save=phraseTest?button(buttons,"Finish",0,43,1,accent,bg,v->finishTest()):
             button(buttons,"Save shape",0,43,1,tint,accent,v->save());
        add(buttons,new View(this),dp(9),1,0,0);
        next=button(buttons,"Next phrase",0,43,1,phraseTest?tint:accent,phraseTest?accent:bg,v->{if(custom!=null)custom=null;else phrase=(phrase+1)%PROMPTS[lang-1].length;begin();});
        LinearLayout tools=box(body,3,true);
        ownPrompt=button(tools,"My phrase",0,41,1,0,accent,v->myPhrase());
        again=button(tools,"Try again",0,41,1,0,accent,v->{if(active)begin();});
        if(!phraseTest)add(body,details,-1,-2,9,0);
        pad=new Pad();add(root,pad,-1,getResources().getConfiguration().orientation==2?126:171,6,0);
        setContentView(root);reset();
    }
    void stroke(float[] x,float[] y,long[] t,int n){
        if(!active||submitted||n==0||(!phraseTest&&index>=words.length))return;
        boolean swipe=false;
        for(int i=1;i<n;i++)if(Engine.sq(x[i]-x[0])+Engine.sq((y[i]-y[0])/1.32f)>.43f)swipe=true;
        if(!swipe&&lang!=1){feedback.setText("Drag through the letters, then lift.");return;}
        String tap=swipe?null:LabSession.tap(x[0],y[0]);
        if(phraseTest){
            addWide(x,y,t,n,tap);
            index++;
            if(index==MAX_LIFTS)finishTest();else update();
            return;
        }
        Engine.Picks[] p=new Engine.Picks[2];
        if(swipe){
            p[0]=layout.swipe(x,y,t,n,history[0],lang);
            long start=System.nanoTime();
            p[1]=layout.version(x,y,t,n,history[1],lang,true);
            samples.add(System.nanoTime()-start);
            reviewed=joint.append(model,p[1],history[1]).history;
        }else reviewed=joint.literal(tap).history;
        if(lang==1)addWide(x,y,t,n,tap);
        last=words[index++];total++;
        for(int j=0;j<2;j++){
            String value=swipe?(p[j].size==0?"?":model.word[p[j].ids[0]]):tap;
            history[j]+=value+" ";
            boolean ok=value.equals(last);
            if(ok)hits[j]++;
            guess[j].setText(value+(ok?"  ✓":""));guess[j].setTextColor(ok?accent:ink);
        }
        feedback.setText("Last target   “"+last+"”");
        key=Motion.profileKey(layout,last);
        example=!swipe||p[1].path==null||Motion.letters(last)<2||model.id(last)==0?null:p[1].path.outline();
        update();
        if(lang==1&&index==words.length)reviewEnglish();
    }
    void addWide(float[] x,float[] y,long[] t,int n,String tap){
        Engine.Picks alt=tap==null?model.motion.wide(layout,x,y,t,n,wide):new Engine.Picks(0);
        Sentence.Swipe evidence=tap==null?new Sentence.Swipe(model,layout,alt,wide):new Sentence.Swipe(layout,x,y,t,n);
        strokes.add(evidence);
        String prediction=tap!=null?tap:alt.size==0?"?":model.word[alt.ids[0]];
        wide+=prediction+" ";
        // The phrase test has no correspondence between a lift and a target position.
        if(phraseTest)return;
        session.attempt(words[index],prediction);
        int target=model.id(words[index]);
        int a=alt.rank(target),b=evidence.choices.rank(target);
        if(words[index].equals(tap)||a>=0&&a<10)baseHits++;
        if(words[index].equals(tap)||b>=0&&b<10)extraHits++;
    }
    void finishTest(){
        if(!active||submitted||index==0)return;
        submitted=true;update();reviewEnglish();
    }
    void reviewEnglish(){
        final List<Sentence.Swipe> saved=new ArrayList<>(strokes);
        final String decoded=wide;
        final String[] targets=words;
        final LabSession tally=session;
        final Joint owner=joint;final Engine e=model;
        final Context app=getApplicationContext();
        long submittedAt=System.nanoTime();
        Config.worker.execute(()->{
            Meaning lm=Config.meaning(app);
            Meaning companion=Config.companion(app);
            Sentence sentence=Config.sentence(app);
            String result=sentence==null||lm==null||companion==null?null:sentence.review(decoded,saved,e,lm,companion);
            Config.ui.post(()->{
                if(session!=tally||isFinishing()||isDestroyed())return;
                long elapsed=System.nanoTime()-submittedAt;
                if(joint==owner){
                    reviewFailed=result==null;
                    meaning=reviewFailed?"?":result;
                    reviewMs=Math.round(elapsed/1000000.);
                }
                if(phraseTest){
                    if(joint!=owner)return;
                    if(!reviewFailed)samples.add(elapsed);
                    testResult=PhraseScore.compare(targets,result==null?decoded:result);
                    testTotal.include(testResult);
                    update();return;
                }
                // Advancing changes the displayed prompt while the completed attempt still counts.
                if(result!=null)tally.review(targets,decoded.trim().split(" "),result.trim().split(" "));
                if(index==words.length)update();
            });
        });
    }
    final class Pad extends ViewGroup {
        final float[] x=new float[LabSession.MAX_POINTS],y=new float[LabSession.MAX_POINTS];
        final long[] t=new long[LabSession.MAX_POINTS];
        Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);int count;
        String[] rows=Engine.rows(lang);int cols=rows[0].length();
        Pad(){
            super(Lab.this);setBackgroundColor(tint);setWillNotDraw(false);
            for(String r:rows)for(char c:r.toCharArray()){
                TextView v=label(String.valueOf(c),19,ink,false);v.setGravity(Gravity.CENTER);v.setContentDescription("Key "+c);
                v.setBackground(panel(card,8));addView(v);
            }
        }
        int side(){return max(dp(3),(getWidth()-dp(710))/2);}
        float unit(){return (getWidth()-2*side())/(float)cols;}
        @Override protected void onSizeChanged(int w,int h,int oldw,int oldh){
            super.onSizeChanged(w,h,oldw,oldh);
            // Inward swipes from the outer keys otherwise trigger Back before lift.
            if(Build.VERSION.SDK_INT>=29)
                setSystemGestureExclusionRects(Collections.singletonList(new Rect(side(),0,w-side(),h)));
        }
        @Override public void onMeasure(int ws,int hs){
            int width=MeasureSpec.getSize(ws),height=MeasureSpec.getSize(hs);
            setMeasuredDimension(width,height);
            int w=max(1,(width-2*max(dp(3),(width-dp(710))/2))/cols-dp(4)),h=max(1,height/3-dp(6));
            for(int i=0;i<getChildCount();i++)getChildAt(i).measure(MeasureSpec.makeMeasureSpec(w,MeasureSpec.EXACTLY),MeasureSpec.makeMeasureSpec(h,MeasureSpec.EXACTLY));
        }
        @Override public void onLayout(boolean c,int l,int t,int r,int b){
            int k=0;
            for(int j=0;j<3;j++)for(int i=0;i<rows[j].length();i++){
                float a=i+(cols-rows[j].length())*.5f;
                getChildAt(k++).layout(side()+round(unit()*a)+dp(2),getHeight()*j/3+dp(3),
                    side()+round(unit()*(a+1))-dp(2),getHeight()*(j+1)/3-dp(3));
            }
        }
        @Override public boolean onInterceptTouchEvent(MotionEvent e){return true;}
        void sample(float a,float b,long time){
            float xx=Motion.clip((a-side())/unit(),0,cols),yy=Motion.clip(b*3.96f/getHeight(),0,3.96f);
            if(count>0&&Engine.sq(x[count-1]-xx)+Engine.sq(y[count-1]-yy)<.001f)return;
            if(count>=x.length)count--;
            x[count]=xx;y[count]=yy;t[count++]=time;
        }
        void cancel(){Arrays.fill(x,0);Arrays.fill(y,0);Arrays.fill(t,0);count=0;invalidate();}
        @Override public boolean onTouchEvent(MotionEvent event){
            int a=event.getActionMasked();
            if(!active||a==MotionEvent.ACTION_CANCEL||event.getPointerCount()>1){cancel();return true;}
            if(a==MotionEvent.ACTION_DOWN)cancel();else if(count==0)return true;
            for(int j=0;j<event.getHistorySize();j++)sample(event.getHistoricalX(j),event.getHistoricalY(j),event.getHistoricalEventTime(j));
            sample(event.getX(),event.getY(),event.getEventTime());invalidate();
            if(a==MotionEvent.ACTION_UP){
                // For explicit study prompts keep the lift time even on a stationary touch.
                long end=event.getEventTime();
                if(Lab.this instanceof Study && count>0&&t[count-1]!=end&&count<x.length){
                    x[count]=x[count-1];y[count]=y[count-1];t[count++]=end;
                }
                stroke(x,y,t,count);cancel();
            }
            return true;
        }
        @Override protected void dispatchDraw(Canvas canvas){
            super.dispatchDraw(canvas);
            paint.setColor(accent);paint.setAlpha(174);paint.setStrokeCap(Paint.Cap.ROUND);paint.setStrokeWidth(dp(4));
            for(int j=1;j<count;j++)canvas.drawLine(side()+x[j-1]*unit(),y[j-1]*getHeight()/3.96f,side()+x[j]*unit(),y[j]*getHeight()/3.96f,paint);
        }
    }
}
