package dk.svale.ime;
import android.app.*;
import android.content.*;
import android.graphics.*;
import android.graphics.drawable.*;
import android.os.*;
import android.provider.Settings;
import android.text.*;
import android.view.*;
import android.view.inputmethod.*;
import android.widget.*;
import java.util.*;

public class Home extends Activity {
    SharedPreferences prefs;
    LinearLayout page;
    ScrollView scroll;
    EditText test,layoutTest;
    TextView title,caption,action,step,thumbStatus;
    Switch shapeSwitch,preview;
    SettingsPages pages;
    SettingsPages.Page current=SettingsPages.Page.HOME;
    int indexOffset;
    private int contentOffset;
    private Runnable unregisterBack;
    final TextView[] languageLabels=new TextView[3],dockLabels=new TextView[3];
    final SharedPreferences.OnSharedPreferenceChangeListener changes=(p,k)->{
        if("mode".equals(k)||"shapes".equals(k)||"dock".equals(k))syncControls();
        if("mode".equals(k)||"decoder".equals(k)||"wideSearch".equals(k)||"phraseMode".equals(k))status();
        if("thumbCal".equals(k)&&thumbStatus!=null)thumbStatus.setText(Config.thumbSummary(this));
    };
    InputMethodManager imm;
    int bg,card,ink,muted,accent,tint;
    boolean enabled,selected;
    int dp(int a){return Math.round(a*getResources().getDisplayMetrics().density);}
    GradientDrawable panel(int color,int r){
        GradientDrawable d=new GradientDrawable();d.setColor(color);d.setCornerRadius(dp(r));return d;
    }
    void click(View v,int base,int r,View.OnClickListener listener){
        v.setClickable(true);v.setFocusable(true);
        v.setBackground(new RippleDrawable(android.content.res.ColorStateList.valueOf(0x2280aea4),panel(base,r),null));
        v.setOnClickListener(listener);
    }
    <T extends View> T add(LinearLayout box,T v,int width,int h,int top,float weight){
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(width,h>0?dp(h):h,weight);
        lp.topMargin=dp(top);box.addView(v,lp);return v;
    }
    TextView label(String t,int size,int color,boolean bold){
        TextView v=new TextView(this);v.setText(t);v.setTextSize(size);v.setTextColor(color);
        v.setTypeface(Typeface.create(bold?"sans-serif-medium":"sans-serif",0));
        v.setLineSpacing(0,1.08f);v.setGravity(Gravity.CENTER_VERTICAL);return v;
    }
    LinearLayout box(LinearLayout parent,int top,boolean horizontal){
        LinearLayout b=new LinearLayout(this);b.setOrientation(horizontal?0:1);b.setGravity(Gravity.CENTER_VERTICAL);
        return add(parent,b,-1,-2,top,0);
    }
    LinearLayout group(int top){
        LinearLayout b=box(page,top,false);b.setPadding(dp(18),dp(15),dp(18),dp(16));b.setBackground(panel(card,22));return b;
    }
    void section(String text){
        TextView t=label(text,14,accent,true);
        if(Build.VERSION.SDK_INT>=28)t.setAccessibilityHeading(true);
        add(page,t,-1,-2,18,0);
    }
    void divider(LinearLayout b){View line=new View(this);line.setBackgroundColor(tint);add(b,line,-1,1,7,0);}
    void tint(Switch sw){
        int[][] states={{android.R.attr.state_checked},{}};
        sw.setThumbTintList(new android.content.res.ColorStateList(states,new int[]{accent,muted}));
        sw.setTrackTintList(new android.content.res.ColorStateList(states,new int[]{accent&0x66ffffff,muted&0x44ffffff}));
    }
    TextView toggle(LinearLayout b,String key,String t,String sub,boolean def){
        LinearLayout row=box(b,7,true);row.setMinimumHeight(dp(52));row.setPadding(0,dp(4),0,dp(4));
        LinearLayout desc=new LinearLayout(this);desc.setOrientation(1);add(row,desc,0,-2,0,1);
        add(desc,label(t,16,ink,true),-1,-2,0,0);
        TextView subView=sub==null?null:add(desc,label(sub,13,muted,false),-1,-2,4,0);
        Switch sw=new Switch(this);tint(sw);sw.setContentDescription(t);sw.setChecked(prefs.getBoolean(key,def));
        if("shapes".equals(key))shapeSwitch=sw;
        sw.setPadding(dp(10),0,0,0);add(row,sw,-2,48,0,0);
        sw.setOnCheckedChangeListener((v,q)->{prefs.edit().putBoolean(key,q).apply();if(key.equals("learn"))Config.loadChoices(this,q);if(key.equals("shapes"))Config.loadShapes(this,q);if(key.equals("dynamic"))redraw();});
        click(row,0,12,v->sw.toggle());
        return subView;
    }
    // Both the globe on the keyboard and Save shape in Swipe lab can
    // change a preference while this activity still holds its old views.
    void syncControls(){
        if(shapeSwitch!=null)shapeSwitch.setChecked(prefs.getBoolean("shapes",false));
        syncSegment(languageLabels,Config.mode(prefs));
        syncSegment(dockLabels,prefs.getInt("dock",0));
    }
    void syncSegment(TextView[] labels,int mode){
        for(int i=0;i<labels.length;i++){
            TextView label=labels[i];
            boolean selected=mode==i;
            if(label==null||label.isSelected()==selected)continue;
            label.setSelected(selected);label.setTextColor(selected?bg:ink);
            label.setBackground(new RippleDrawable(android.content.res.ColorStateList.valueOf(0x2280aea4),
                    panel(selected?accent:0,13),null));
        }
    }
    void segment(LinearLayout b,String name,String key,String... items){
        add(b,label(name,16,ink,true),-1,-2,2,0);
        LinearLayout tray=box(b,11,false);tray.setPadding(dp(4),dp(4),dp(4),dp(4));tray.setBackground(panel(bg,16));
        TextView[] buttons=new TextView[items.length];
        int selected=key.equals("phraseMode")?Config.review(prefs)
            :key.equals("mode")?Config.mode(prefs)
            :key.equals("decoder")?Config.decoder(prefs)
            :key.equals("strength")?LayoutSettings.strength(prefs)
            :prefs.getInt(key,0);
        float minWidth=0;
        for(int i=0;i<items.length;i++){
            buttons[i]=label(items[i],14,selected==i?bg:ink,true);
            minWidth=Math.max(minWidth,buttons[i].getPaint().measureText(items[i])+dp(12));
        }
        // Keep the user's text size and make room for longer options on small screens.
        int available=SettingsPages.contentWidth(this)-b.getPaddingLeft()-b.getPaddingRight()-2*dp(4);
        int columns=minWidth*items.length<=available?items.length:items.length==4&&minWidth*2<=available?2:1;
        LinearLayout row=null;
        for(int i=0;i<items.length;i++){
            int idx=i;
            if(i%columns==0)row=box(tray,0,true);
            TextView t=buttons[i];t.setGravity(Gravity.CENTER);
            if("mode".equals(key))languageLabels[i]=t;
            if("dock".equals(key))dockLabels[i]=t;
            t.setSelected(selected==i);t.setMinHeight(dp(46));
            t.setPadding(dp(4),dp(5),dp(4),dp(5));add(row,t,0,-2,0,1);
            click(t,selected==i?accent:0,13,v->{
                if(key.equals("strength")&&idx>0)v.performHapticFeedback(LayoutSettings.effect(idx));
                if(t.isSelected())return;
                prefs.edit().putInt(key,idx).apply();
                if(key.equals("mode"))Config.warm(this,idx,()->{});
                if(key.equals("theme"))redraw();
                else syncSegment(buttons,idx);
            });
        }
    }
    private void engineSelector(LinearLayout b){
        add(b,label("Swipe engine",16,ink,true),-1,-2,2,0);
        LinearLayout tray=box(b,11,false);tray.setPadding(dp(4),dp(4),dp(4),dp(4));tray.setBackground(panel(bg,16));
        String[] items={"Flagship V3","Refined","Classic"};
        int dec=Config.decoder(prefs);
        boolean wide=Config.wideSearch(prefs);
        int selected=dec==1?2:(dec==2&&wide?0:1);
        TextView[] buttons=new TextView[items.length];
        LinearLayout row=box(tray,0,true);
        for(int i=0;i<items.length;i++){
            int idx=i;
            TextView t=label(items[i],14,selected==i?bg:ink,true);
            buttons[i]=t;t.setGravity(Gravity.CENTER);t.setSelected(selected==i);
            t.setMinHeight(dp(46));t.setPadding(dp(4),dp(5),dp(4),dp(5));
            add(row,t,0,-2,0,1);
            click(t,selected==i?accent:0,13,v->{
                if(t.isSelected())return;
                int nextDec=idx==2?1:2;
                boolean nextWide=idx==0;
                prefs.edit().putInt("decoder",nextDec).putBoolean("wideSearch",nextWide).apply();
                syncSegment(buttons,idx);
            });
        }
    }
    void redraw(){
        contentOffset=scroll.getScrollY();
        String draft=test.getText().toString();boolean previewOn=preview.isChecked();
        String layoutDraft=layoutTest!=null?layoutTest.getText().toString():"";
        render();
        test.setText(draft);test.setSelection(test.length());preview.setChecked(previewOn);
        if(layoutTest!=null&&!layoutDraft.isEmpty()){
            layoutTest.setText(layoutDraft);layoutTest.setSelection(layoutDraft.length());
        }
    }
    void editWords(){
        ArrayList<String> words=new ArrayList<>();
        String saved=prefs.getString("vocabulary","").trim();
        if(!saved.isEmpty())for(String w:saved.split("[,\\s]+"))if(!w.isEmpty()&&!words.contains(w))words.add(w);

        LinearLayout wrap=new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setPadding(dp(20),dp(8),dp(20),dp(4));

        LinearLayout addRow=new LinearLayout(this);
        addRow.setOrientation(LinearLayout.HORIZONTAL);
        addRow.setGravity(Gravity.CENTER_VERTICAL);
        EditText input=new EditText(this);
        input.setHint("Add a word…");
        input.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setImeOptions(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING|EditorInfo.IME_ACTION_DONE);
        input.setSingleLine(true);input.setSaveEnabled(false);
        addRow.addView(input,new LinearLayout.LayoutParams(0,-2,1));
        TextView addBtn=label("Add",14,bg,true);
        addBtn.setGravity(Gravity.CENTER);
        addBtn.setPadding(dp(14),dp(10),dp(14),dp(10));
        click(addBtn,accent,12,null);
        LinearLayout.LayoutParams addLp=new LinearLayout.LayoutParams(-2,-2);
        addLp.setMarginStart(dp(8));
        addRow.addView(addBtn,addLp);
        wrap.addView(addRow);

        TextView counter=label("",12,muted,false);
        counter.setPadding(0,dp(8),0,dp(6));
        wrap.addView(counter);

        ScrollView listScroll=new ScrollView(this);
        LinearLayout listBox=new LinearLayout(this);
        listBox.setOrientation(LinearLayout.VERTICAL);
        listScroll.addView(listBox);
        wrap.addView(listScroll,new LinearLayout.LayoutParams(-1,dp(220)));

        Runnable persist=()->{
            prefs.edit().putString("vocabulary",TextUtils.join(", ",words)).apply();
            Config.warm(this,Config.mode(prefs),()->{});
        };
        Runnable[] rebuild={null};
        rebuild[0]=()->{
            counter.setText(words.size()+" / 128 personal words  ·  Saved only on this phone");
            listBox.removeAllViews();
            if(words.isEmpty()){
                TextView none=label("No personal words saved yet.",14,muted,false);
                none.setPadding(dp(4),dp(14),dp(4),dp(14));
                listBox.addView(none);
                return;
            }
            for(int i=0;i<words.size();i++){
                String word=words.get(i);
                LinearLayout row=new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(dp(12),dp(6),dp(6),dp(6));
                row.setBackground(panel(bg,12));
                TextView wLabel=label(word,15,ink,true);
                row.addView(wLabel,new LinearLayout.LayoutParams(0,-2,1));
                ImageButton del=new ImageButton(this);
                del.setImageDrawable(new Glyph("close",dp(16),muted));
                del.setContentDescription("Remove "+word);
                del.setPadding(dp(8),dp(8),dp(8),dp(8));
                click(del,0,18,v->{words.remove(word);persist.run();rebuild[0].run();});
                row.addView(del,new LinearLayout.LayoutParams(dp(36),dp(36)));
                LinearLayout.LayoutParams rlp=new LinearLayout.LayoutParams(-1,-2);
                rlp.topMargin=dp(6);
                listBox.addView(row,rlp);
            }
        };
        Runnable submit=()->{
            String raw=input.getText().toString().trim();
            if(raw.isEmpty())return;
            String[] parts=raw.split("[,\\s]+");
            for(String w:parts){
                if(w.isEmpty())continue;
                if(!w.matches("[A-Za-zÆØÅæøå]{2,23}")){
                    input.setError("Use 2–23 English or Danish letters");return;
                }
                boolean dup=false;
                for(String ex:words)if(ex.equalsIgnoreCase(w)){dup=true;break;}
                if(dup){input.setError("Already saved");return;}
                if(words.size()>=128){input.setError("Limit of 128 words reached");return;}
                words.add(0,w);
            }
            input.setText("");input.setError(null);
            persist.run();rebuild[0].run();
        };
        addBtn.setOnClickListener(v->submit.run());
        input.setOnEditorActionListener((v,act,ev)->{submit.run();return true;});
        rebuild[0].run();

        new AlertDialog.Builder(this).setTitle("Personal words")
            .setView(wrap).setPositiveButton("Done",null).show();
    }
    String appName(){return getApplicationInfo().loadLabel(getPackageManager()).toString();}
    void status(){
        if(action==null)return;
        enabled=false;
        for(InputMethodInfo i:imm.getEnabledInputMethodList())if(getPackageName().equals(i.getPackageName()))enabled=true;
        String s=Settings.Secure.getString(getContentResolver(),Settings.Secure.DEFAULT_INPUT_METHOD);
        selected=s!=null&&s.startsWith(getPackageName()+"/");
        step.setText(selected?"ACTIVE KEYBOARD":enabled?"STEP 2 OF 2":"STEP 1 OF 2");
        if(selected){
            int mode=Config.mode(prefs),decoder=Config.decoder(prefs);
            title.setText(mode==1?"English":mode==2?"Dansk":"English + Dansk");
            int review=Config.review(prefs);
            String engine=decoder==1?"Classic":decoder==2?(Config.wideSearch(prefs)?"Flagship V3":"Refined"):"Motion";
            caption.setText(engine+" swipes · "+(review==0?"Auto review":review==1?"Suggest edits":"Review off"));
        }else{
            title.setText(enabled?"Choose "+appName():"Enable "+appName());
            caption.setText(enabled?"Choose this keyboard in the Android picker.":"Turn it on in Android settings, then come back to select it.");
        }
        action.setText(selected?"Try a swipe":enabled?"Choose keyboard":"Open keyboard settings");
    }
    @SuppressWarnings("deprecation")
    void palette(){
        boolean dark=Config.dark(this);
        boolean black=Config.black(this);
        setTheme(dark?dk.svale.study.R.style.SvaleNight:dk.svale.study.R.style.Svale);
        bg=black?0xff000000:dark?0xff141f24:0xfff1f6f5;
        card=black?0xff14191c:dark?0xff202f36:0xffffffff;
        ink=dark?0xfff2fafb:0xff162d33;
        muted=black?0xff8fa5ac:dark?0xffb0c5cb:0xff51676a;
        accent=dark?0xff82e4c6:0xff006956;
        tint=black?0xff163935:dark?0xff2e4548:0xffe2f1ed;
        LayoutSettings.colors(this,dark);
        Window win=getWindow();win.setStatusBarColor(bg);win.setNavigationBarColor(bg);
        if(Build.VERSION.SDK_INT>=29)win.setNavigationBarContrastEnforced(false);
        View decor=win.getDecorView();
        if(Build.VERSION.SDK_INT>=30){
            WindowInsetsController c=win.getInsetsController();
            if(c!=null){
                int flags=WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS|WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                c.setSystemBarsAppearance(dark?0:flags,flags);
            }
        }else if(decor!=null){
            decor.setSystemUiVisibility(dark?0:View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR|View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        }
    }
    private void setupCard(){
        boolean dynamic=LayoutSettings.dynamic(prefs);
        boolean dark=Config.dark(this);
        int heroBg=dynamic?getColor(dark?android.R.color.system_accent1_800:android.R.color.system_accent1_700):0xff0a4542;
        int stepColor=dynamic?getColor(android.R.color.system_accent1_100):0xff9bf1d1;
        int ctaBg=dynamic?getColor(android.R.color.system_accent1_100):0xffa4f3d4;
        int ctaInk=dynamic?getColor(android.R.color.system_accent1_900):0xff093c37;
        LinearLayout hero=group(9);hero.setBackground(panel(heroBg,24));
        hero.setPadding(dp(18),dp(15),dp(18),dp(16));
        LinearLayout head=box(hero,0,true),summary=new LinearLayout(this);
        summary.setOrientation(LinearLayout.VERTICAL);add(head,summary,0,-2,0,1);
        step=label("",11,stepColor,true);step.setLetterSpacing(.10f);add(summary,step,-1,-2,0,0);
        title=label("",25,0xffffffff,true);title.setLetterSpacing(-.026f);add(summary,title,-1,-2,4,0);
        caption=label("",14,0xdcf0f7f5,false);add(summary,caption,-1,-2,2,0);
        if(getResources().getConfiguration().screenWidthDp>=350&&getResources().getConfiguration().fontScale<=1.2f){
            ImageView mark=new ImageView(this);mark.setImageResource(dk.svale.study.R.drawable.glide);
            add(head,mark,dp(100),80,0,0);
        }
        action=label("",16,ctaInk,true);action.setGravity(Gravity.CENTER);
        action.setMinHeight(dp(48));action.setPadding(dp(8),dp(8),dp(8),dp(8));
        add(hero,action,-1,-2,13,0);click(action,ctaBg,16,v->{
            status();
            if(selected){
                pages.show(SettingsPages.Page.PRACTICE);
                test.requestFocus();test.post(()->{if(test.hasFocus())imm.showSoftInput(test,InputMethodManager.SHOW_IMPLICIT);});
            }else if(enabled)imm.showInputMethodPicker();
            else startActivity(new Intent(Settings.ACTION_INPUT_METHOD_SETTINGS));
        });
        status();
    }
    void render(){
        palette();pages=new SettingsPages(this);
        pages.begin(SettingsPages.Page.HOME);
        setupCard();
        if(getApplication() instanceof InputEvents.Factory)((InputEvents.Factory)getApplication()).card(this);
        pages.index();
        credits();
        pages.begin(SettingsPages.Page.TYPING);
        typing();
        pages.begin(SettingsPages.Page.LAYOUT);
        LayoutSettings.controls(this);
        pages.begin(SettingsPages.Page.TOOLS);
        tools();
        pages.begin(SettingsPages.Page.PRIVACY);
        privacy();
        pages.begin(SettingsPages.Page.TIPS);
        tips();
        pages.begin(SettingsPages.Page.PRACTICE);
        practice();
        pages.attach(contentOffset);
        contentOffset=0;
    }
    private void practice(){
        LinearLayout practice=group(13);
        LinearLayout ph=box(practice,0,true);
        add(ph,label("Practice",17,ink,true),0,-2,0,1);
        TextView clear=label("Clear",14,accent,true);clear.setGravity(Gravity.CENTER);add(ph,clear,dp(58),48,0,0);
        click(clear,0,10,v->test.setText(""));
        test=new EditText(this);test.setHint("Try “to much” or “their is”");test.setHintTextColor(muted);test.setTextColor(ink);
        test.setBackground(panel(bg,14));test.setPadding(dp(14),dp(12),dp(14),dp(12));test.setGravity(Gravity.TOP);
        test.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_MULTI_LINE|InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        test.setSaveEnabled(false);test.setTextSize(17);add(practice,test,-1,96,7,0);
        LinearLayout trialRow=box(practice,10,true);
        LinearLayout trialCopy=new LinearLayout(this);trialCopy.setOrientation(1);add(trialRow,trialCopy,0,-2,0,1);
        add(trialCopy,label("Sentence preview",15,ink,true),-1,-2,0,0);
        add(trialCopy,label("Try English suggestions here. Tap to apply a fix. Your settings stay the same.",13,muted,false),-1,-2,3,0);
        preview=new Switch(this);tint(preview);preview.setContentDescription("Sentence preview");
        preview.setSaveEnabled(false);preview.setPadding(dp(9),0,0,0);add(trialRow,preview,-2,48,0,0);
        preview.setOnCheckedChangeListener((v,enabled)->{
            test.setPrivateImeOptions(enabled?Keyboard.PRACTICE:null);
            test.setHint(enabled?"Swipe a few words in English":"Try “to much” or “their is”");
            if(test.hasFocus())imm.restartInput(test);
        });
        trialRow.setOnClickListener(v->preview.toggle());
        section("Swipe research");
        LinearLayout research=group(8);
        add(research,label("Compare predictions or record a set of practice swipes.",14,muted,false),-1,-2,0,0);
        LinearLayout experiments=box(research,10,true);experiments.setBaselineAligned(false);
        TextView lab=label("Compare swipes",14,accent,true);lab.setGravity(Gravity.CENTER);
        add(experiments,lab,0,52,0,1);
        add(experiments,new View(this),dp(8),1,0,0);
        TextView collect=label("Swipe study",14,bg,true);collect.setGravity(Gravity.CENTER);
        add(experiments,collect,0,52,0,1);
        click(collect,accent,15,v->startActivity(new Intent(this,Study.class)));
        click(lab,tint,15,v->startActivity(new Intent(this,Lab.class)));
    }
    void note(LinearLayout b,String text){
        add(b,label(text,14,muted,false),-1,-2,7,0);
    }
    void link(LinearLayout parent,String title,View.OnClickListener action){
        TextView t=label(title,15,accent,true);t.setMinimumHeight(dp(48));
        t.setCompoundDrawablesRelative(null,null,new Glyph("right",dp(17),muted),null);
        t.setCompoundDrawablePadding(dp(6));t.setPadding(0,dp(6),0,dp(6));
        add(parent,t,-1,-2,2,0);click(t,0,10,action);
    }
    private void typing(){
        LinearLayout lang=group(9);
        segment(lang,"Languages","mode","Both","English","Dansk");
        note(lang,"Both uses Danish keys with English and Danish predictions.");
        divider(lang);
        toggle(lang,"includeBoth","Include EN · DA in globe key","Off: tap the globe to switch directly between English and Dansk.",false);
        section("Corrections");
        LinearLayout fixes=group(8);
        segment(fixes,"Fix earlier words","phraseMode","Auto","Suggest","Off");
        note(fixes,"Auto applies confident fixes. Suggest shows them for review. Tap Undo to restore the previous text.");
        divider(fixes);
        toggle(fixes,"auto","Tap autocorrect","Fix typos on Space. Backspace undoes a fix.",true);
        divider(fixes);toggle(fixes,"caps","Auto-capitalization",null,true);
        divider(fixes);toggle(fixes,"doubleSpace","Double-space period","Tap Space twice to end a sentence.",true);
        section("Suggestions");
        LinearLayout offers=group(8);
        toggle(offers,"compose","Smart Compose","Offer short phrases after Space. Tap one to insert it.",false);
        divider(offers);
        toggle(offers,"emojiHints","Emoji suggestions","Match English and Danish words to emoji.",false);
        section("Swiping");
        LinearLayout swipe=group(8);
        engineSelector(swipe);
        note(swipe,"Flagship V3 uses universal 29-key neural swiping and on-device Gemma-3 context for English and Danish. Refined and Classic are compact legacy decoders.");
    }
    private void tools(){
        LinearLayout bar=group(9);
        Toolbar.settings(this,bar);
        divider(bar);
        toggle(bar,"voice","Voice shortcut","The button appears only when this is on and a voice keyboard is enabled. Its own privacy settings apply.",false);
        section("Writing");
        LinearLayout shortcuts=group(8);
        link(shortcuts,"Text shortcuts",v->TextShortcuts.manage(this));
        note(shortcuts,"Create an abbreviation like omw or @@. Type it and tap the arrow to expand it.");
        section("Offline tools");
        LinearLayout files=group(8);
        TranslationSettings.controls(this,files);
        StickerSettings.controls(this,files);
    }
    private void privacy(){
        LinearLayout privacy=group(9);
        String privacyText=getApplication() instanceof InputEvents.Factory?
            ((InputEvents.Factory)getApplication()).privacy():
            "No internet permission. Predictions run on your phone. Svale keeps no message history.";
        add(privacy,label(privacyText,15,ink,false),-1,-2,0,0);
        link(privacy,"Edit personal words",v->editWords());
        section("Personal corrections");
        LinearLayout memory=group(8);
        segment(memory,"Correction memory","memory","Off","Suggest","Auto");
        note(memory,"Suggest after two similar corrections. Auto can insert after three close matches if Fix earlier words is also Auto. Up to 128 word pairs and approximate swipe shapes stay on this phone.");
        note(memory,"Turning memory off pauses learning and use. Hold a suggestion to hide it, or hold Undo to block a fix.");
        link(memory,"Manage corrections and exclusions",v->SuggestionRules.manage(this));
        section("Learning");
        LinearLayout learning=group(8);
        toggle(learning,"learn","Learn my choices","Remember up to 512 dictionary words you pick, with a count.",false);
        divider(learning);
        toggle(learning,"shapes","Learn swipe shapes","Keep up to 256 approximate paths for words you choose. Turning this off pauses learning and use.",false);
        divider(learning);
        thumbStatus=toggle(learning,"thumbCal","Adaptive thumb calibration",Config.thumbSummary(this),true);
        divider(learning);
        link(learning,"Clear learned words and shapes",v->new AlertDialog.Builder(this).setTitle("Clear learned choices?")
            .setMessage("Remove learned words, swipe shapes, thumb calibration and correction memory. Your personal words and exclusions stay.")
            .setNegativeButton("Cancel",null).setPositiveButton("Forget",(d,i)->{
                Config.choices(this).edit().clear().apply();Config.loadChoices(this,false);
                Config.shapes(this).edit().clear().apply();Config.loadShapes(this,false);
                Config.clearThumb(this);
                if(thumbStatus!=null)thumbStatus.setText(Config.thumbSummary(this));
                CorrectionMemory.store(this).edit().clear().apply();
                Config.personal.clearAll();
                Toast.makeText(this,"Learning data cleared",Toast.LENGTH_SHORT).show();
            }).show());
        section("Clipboard & emoji");
        LinearLayout clips=group(8);
        add(clips,label("Up to 15 recent clips stay in memory. Private fields and Clear erase them. Pinned clips stay on this phone until you unpin them. Pins are hidden in private fields.",14,muted,false),-1,-2,0,0);
        note(clips,"Recent emoji are saved locally in ordinary fields.");
    }
    private void tip(LinearLayout group,String title,String description){
        if(group.getChildCount()>0)divider(group);
        add(group,label(title,16,ink,true),-1,-2,6,0);
        add(group,label(description,14,muted,false),-1,-2,4,0);
    }
    private void tips(){
        LinearLayout basics=group(9);
        tip(basics,"Swipe a word","Slide across the letters and lift. Tap a recent word to see its other matches.");
        tip(basics,"Find tools & one-handed mode","Tap Tools when the bar is empty, or hold the sliders / •••. In one-handed mode, tap the side buttons to flip hands or expand.");
        tip(basics,"Move the cursor","Slide left or right on Space. Hold Space to switch keyboards, or tap the globe to change language.");
        tip(basics,"Delete words","Slide left from Backspace to select words. Slide back to cancel, or lift to delete. Tap Undo to restore them.");
        LinearLayout shortcuts=group(12);
        tip(shortcuts,"Numbers and accents","Hold a top-row letter for a number, a vowel for accents, or symbols like - + € ( ) for alternates. Slide from ?123 for a single symbol.");
        tip(shortcuts,"Punctuation","Hold the period for quick punctuation. Double-tap Space for a period if enabled. Backspace restores the space.");
        tip(shortcuts,"Change case","Hold Shift and slide to a letter for a single capital, double-tap for caps lock, or select text and tap Shift to cycle cases.");
        tip(shortcuts,"Keep a word","Pause after typing an unfamiliar word, then tap + to save it. Hold a suggestion to hide it.");
    }
    private void credits(){
        TextView info=label("Language data and credits",14,accent,true);info.setGravity(Gravity.CENTER);
        info.setMinHeight(dp(54));add(page,info,-1,-2,10,0);
        click(info,0,16,v->{
            try{String text=new String(Engine.read(getAssets().open("credits.txt")),"UTF-8");
                text+="\n\nOptional translation packs use Helsinki-NLP OPUS-MT English ↔ Danish, adapted with 8-bit weights under Apache 2.0. The full license is included in each pack.";
                text+="\n\nEmoji names and groups from Unicode Emoji 16.0\n\n"
                    +new String(Engine.read(getAssets().open("emoji-license.txt")),"UTF-8");
                new AlertDialog.Builder(this).setTitle("Language data").setMessage(text).setPositiveButton("Close",null).show();
            }catch(Exception ignored){}
        });
    }
    private static final String OPEN_TOOLS="dk.svale.ime.TOOLS";
    static void openTools(Context context){
        context.startActivity(new Intent(context,Home.class).setAction(OPEN_TOOLS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_CLEAR_TOP));
    }
    private static SettingsPages.Page destination(Intent intent){
        return OPEN_TOOLS.equals(intent.getAction())?SettingsPages.Page.TOOLS:SettingsPages.Page.HOME;
    }
    @Override protected void onNewIntent(Intent intent){
        super.onNewIntent(intent);setIntent(intent);
        if(pages!=null)pages.show(destination(intent));
    }
    void updateBack(){
        if(Build.VERSION.SDK_INT<33)return;
        if(current==SettingsPages.Page.HOME){
            if(unregisterBack!=null){unregisterBack.run();unregisterBack=null;}
        }else if(unregisterBack==null){
            android.window.OnBackInvokedDispatcher dispatcher=getOnBackInvokedDispatcher();
            android.window.OnBackInvokedCallback callback=()->pages.show(SettingsPages.Page.HOME);
            dispatcher.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,callback);
            unregisterBack=()->dispatcher.unregisterOnBackInvokedCallback(callback);
        }
    }
    @Override public void onBackPressed(){
        if(pages!=null&&current!=SettingsPages.Page.HOME)pages.show(SettingsPages.Page.HOME);
        else super.onBackPressed();
    }
    @Override protected void onDestroy(){
        if(unregisterBack!=null)unregisterBack.run();
        super.onDestroy();
    }
    @Override protected void onSaveInstanceState(Bundle state){
        super.onSaveInstanceState(state);
        if(pages!=null){
            state.putString("settingsPage",current.name());
            state.putInt("settingsIndex",indexOffset);
            state.putInt("settingsScroll",scroll.getScrollY());
        }
    }
    @Override protected void onCreate(Bundle b){
        super.onCreate(b);prefs=Config.prefs(this);imm=getSystemService(InputMethodManager.class);
        if(!(this instanceof Lab)){
            Config.warm(this,Config.mode(prefs),()->{});
            current=destination(getIntent());
            if(b!=null){
                for(SettingsPages.Page choice:SettingsPages.Page.values())
                    if(choice.name().equals(b.getString("settingsPage")))current=choice;
                indexOffset=b.getInt("settingsIndex");contentOffset=b.getInt("settingsScroll");
            }
        }
        render();
    }
    @Override protected void onActivityResult(int request,int result,Intent data){
        super.onActivityResult(request,result,data);
        LocalFiles.result(this,request,result,data);
    }
    protected void onResume(){
        super.onResume();status();
        if(thumbStatus!=null)thumbStatus.setText(Config.thumbSummary(this));
        if(shapeSwitch!=null){prefs.registerOnSharedPreferenceChangeListener(changes);syncControls();}
    }
    protected void onPause(){
        if(shapeSwitch!=null)prefs.unregisterOnSharedPreferenceChangeListener(changes);
        super.onPause();
    }
    public void onWindowFocusChanged(boolean focus){super.onWindowFocusChanged(focus);if(focus)status();}
}
