package dk.svale.media;

import android.app.Activity;
import android.content.*;
import android.graphics.*;
import android.graphics.drawable.*;
import android.net.Uri;
import android.os.*;
import android.text.InputType;
import android.view.*;
import android.widget.*;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MainActivity extends Activity {
    private static final ExecutorService worker=Executors.newSingleThreadExecutor();
    private final Handler ui=new Handler(Looper.getMainLooper());
    private int bg,card,ink,muted,accent,tint;
    private String selectedProvider,selectedRating;
    private EditText keyField;
    private TextView statusBadge,testResult,cacheInfo,portalLink;
    private final TextView[] providerBtns=new TextView[2],ratingBtns=new TextView[3];

    private int dp(int v){return Math.round(v*getResources().getDisplayMetrics().density);}
    private GradientDrawable pill(int color,int r){
        GradientDrawable d=new GradientDrawable();d.setColor(color);d.setCornerRadius(dp(r));return d;
    }
    private TextView txt(String s,int sp,int color,boolean bold){
        TextView t=new TextView(this);
        t.setText(s);t.setTextSize(sp);t.setTextColor(color);
        t.setTypeface(Typeface.create(bold?"sans-serif-medium":"sans-serif",0));
        t.setLineSpacing(0,1.1f);
        return t;
    }
    private void clickable(View v,int color,int r,View.OnClickListener l){
        v.setClickable(true);v.setFocusable(true);
        v.setBackground(new RippleDrawable(android.content.res.ColorStateList.valueOf(0x2280aea4),pill(color,r),null));
        v.setOnClickListener(l);
    }

    @SuppressWarnings("deprecation")
    @Override protected void onCreate(Bundle saved){
        super.onCreate(saved);
        boolean dark=MediaConfig.dark(this);
        setTheme(dark?R.style.SvaleMediaNight:R.style.SvaleMedia);
        bg=dark?0xff141f24:0xfff1f6f5;
        card=dark?0xff202f36:0xffffffff;
        ink=dark?0xfff2fafb:0xff162d33;
        muted=dark?0xffb0c5cb:0xff51676a;
        accent=dark?0xff82e4c6:0xff006956;
        tint=dark?0xff1a4944:0xffe2f1ed;

        Window win=getWindow();
        win.setStatusBarColor(bg);win.setNavigationBarColor(bg);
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

        selectedProvider=MediaConfig.provider(this);
        selectedRating=MediaConfig.rating(this);

        LinearLayout root=new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);root.setBackgroundColor(bg);
        root.setOnApplyWindowInsetsListener((v,in)->{
            if(Build.VERSION.SDK_INT>=30){
                Insets b=in.getInsets(WindowInsets.Type.systemBars());
                v.setPadding(b.left,b.top,b.right,b.bottom);
            }else{
                v.setPadding(in.getSystemWindowInsetLeft(),in.getSystemWindowInsetTop(),
                    in.getSystemWindowInsetRight(),in.getSystemWindowInsetBottom());
            }
            return in;
        });

        ScrollView scroll=new ScrollView(this);
        root.addView(scroll,new LinearLayout.LayoutParams(-1,-1));
        LinearLayout body=new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(18),dp(16),dp(18),dp(28));
        scroll.addView(body);

        // Header
        TextView title=txt("Svale Media",26,ink,true);
        body.addView(title);
        TextView sub=txt("Optional online GIF & Sticker search plugin. Keeps Svale keyboard 100% offline with zero permissions.",14,muted,false);
        LinearLayout.LayoutParams subLp=new LinearLayout.LayoutParams(-1,-2);subLp.topMargin=dp(6);
        body.addView(sub,subLp);

        statusBadge=txt("",13,accent,true);
        statusBadge.setPadding(dp(14),dp(10),dp(14),dp(10));
        statusBadge.setBackground(pill(tint,14));
        LinearLayout.LayoutParams stLp=new LinearLayout.LayoutParams(-1,-2);stLp.topMargin=dp(14);
        body.addView(statusBadge,stLp);

        // Provider card
        LinearLayout provCard=group(body,16);
        provCard.addView(txt("GIF & Sticker provider",16,ink,true));
        LinearLayout provRow=new LinearLayout(this);
        provRow.setPadding(dp(4),dp(4),dp(4),dp(4));provRow.setBackground(pill(bg,14));
        LinearLayout.LayoutParams prLp=new LinearLayout.LayoutParams(-1,-2);prLp.topMargin=dp(10);
        provCard.addView(provRow,prLp);
        String[] provIds={MediaConfig.PROVIDER_KLIPY,MediaConfig.PROVIDER_GIPHY};
        String[] provNames={"KLIPY (Free)","GIPHY"};
        for(int i=0;i<2;i++){
            final int idx=i;
            TextView b=txt(provNames[i],14,ink,true);
            b.setGravity(Gravity.CENTER);b.setMinHeight(dp(44));
            providerBtns[i]=b;
            provRow.addView(b,new LinearLayout.LayoutParams(0,-2,1));
            clickable(b,0,11,v->{
                selectedProvider=provIds[idx];
                MediaConfig.prefs(this).edit().putString("provider",selectedProvider).apply();
                syncUi();
            });
        }

        // API Key input
        TextView keyLabel=txt("API key",15,ink,true);
        LinearLayout.LayoutParams klLp=new LinearLayout.LayoutParams(-1,-2);klLp.topMargin=dp(16);
        provCard.addView(keyLabel,klLp);

        keyField=new EditText(this);
        keyField.setHint("Paste your free API key");
        keyField.setHintTextColor(muted);keyField.setTextColor(ink);
        keyField.setBackground(pill(bg,12));
        keyField.setPadding(dp(12),dp(10),dp(12),dp(10));
        keyField.setSingleLine(true);
        keyField.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        LinearLayout.LayoutParams kfLp=new LinearLayout.LayoutParams(-1,-2);kfLp.topMargin=dp(8);
        provCard.addView(keyField,kfLp);

        portalLink=txt("",13,accent,true);
        portalLink.setPadding(dp(2),dp(10),dp(2),dp(6));
        clickable(portalLink,0,8,v->{
            String u=MediaConfig.PROVIDER_GIPHY.equals(selectedProvider)
                ?"https://developers.giphy.com/dashboard/"
                :"https://partner.klipy.com/";
            startActivity(new Intent(Intent.ACTION_VIEW,Uri.parse(u)));
        });
        provCard.addView(portalLink);

        TextView saveBtn=txt("Save & test connection",15,bg,true);
        saveBtn.setGravity(Gravity.CENTER);saveBtn.setMinHeight(dp(48));
        LinearLayout.LayoutParams sbLp=new LinearLayout.LayoutParams(-1,-2);sbLp.topMargin=dp(8);
        provCard.addView(saveBtn,sbLp);
        clickable(saveBtn,accent,14,v->saveAndTest());

        testResult=txt("",13,muted,false);
        LinearLayout.LayoutParams trLp=new LinearLayout.LayoutParams(-1,-2);trLp.topMargin=dp(8);
        provCard.addView(testResult,trLp);

        // Safety & Cache card
        LinearLayout safetyCard=group(body,14);
        safetyCard.addView(txt("Content filter",16,ink,true));
        LinearLayout rRow=new LinearLayout(this);
        rRow.setPadding(dp(4),dp(4),dp(4),dp(4));rRow.setBackground(pill(bg,14));
        LinearLayout.LayoutParams rrLp=new LinearLayout.LayoutParams(-1,-2);rrLp.topMargin=dp(10);
        safetyCard.addView(rRow,rrLp);
        String[] rIds={"g","pg","pg-13"};
        String[] rLabels={"G (Strict)","PG (Default)","PG-13"};
        for(int i=0;i<3;i++){
            final int idx=i;
            TextView b=txt(rLabels[i],13,ink,true);
            b.setGravity(Gravity.CENTER);b.setMinHeight(dp(42));
            ratingBtns[i]=b;
            rRow.addView(b,new LinearLayout.LayoutParams(0,-2,1));
            clickable(b,0,11,v->{
                selectedRating=rIds[idx];
                MediaConfig.prefs(this).edit().putString("rating",selectedRating).apply();
                syncUi();
            });
        }

        cacheInfo=txt("",13,muted,false);
        LinearLayout.LayoutParams ciLp=new LinearLayout.LayoutParams(-1,-2);ciLp.topMargin=dp(14);
        safetyCard.addView(cacheInfo,ciLp);

        TextView clearBtn=txt("Clear cached GIF previews",14,accent,true);
        clearBtn.setGravity(Gravity.CENTER);clearBtn.setMinHeight(dp(44));
        LinearLayout.LayoutParams cbLp=new LinearLayout.LayoutParams(-1,-2);cbLp.topMargin=dp(8);
        safetyCard.addView(clearBtn,cbLp);
        clickable(clearBtn,tint,12,v->{
            MediaCache.clear(this);
            updateCacheInfo();
            Toast.makeText(this,"Media cache cleared",Toast.LENGTH_SHORT).show();
        });

        // Privacy card
        LinearLayout privCard=group(body,14);
        privCard.addView(txt("Privacy boundary",15,ink,true));
        TextView privNote=txt("Svale Media only responds to requests signed by Svale’s key. Svale keyboard stays permission-free and only sends search terms you explicitly type in the GIF/Sticker bar — never your messages or private fields.",13,muted,false);
        LinearLayout.LayoutParams pnLp=new LinearLayout.LayoutParams(-1,-2);pnLp.topMargin=dp(6);
        privCard.addView(privNote,pnLp);

        setContentView(root);
        syncUi();
    }

    private LinearLayout group(LinearLayout parent,int topDp){
        LinearLayout g=new LinearLayout(this);
        g.setOrientation(LinearLayout.VERTICAL);
        g.setPadding(dp(18),dp(16),dp(18),dp(16));
        g.setBackground(pill(card,20));
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-1,-2);
        lp.topMargin=dp(topDp);
        parent.addView(g,lp);
        return g;
    }

    private void syncUi(){
        boolean isGiphy=MediaConfig.PROVIDER_GIPHY.equals(selectedProvider);
        for(int i=0;i<2;i++){
            boolean sel=(i==1)==isGiphy;
            providerBtns[i].setTextColor(sel?bg:ink);
            providerBtns[i].setBackground(pill(sel?accent:0,11));
        }
        String[] rIds={"g","pg","pg-13"};
        for(int i=0;i<3;i++){
            boolean sel=rIds[i].equals(selectedRating);
            ratingBtns[i].setTextColor(sel?bg:ink);
            ratingBtns[i].setBackground(pill(sel?accent:0,11));
        }
        String key=MediaConfig.apiKey(this,selectedProvider);
        keyField.setText(key);
        portalLink.setText(isGiphy
            ?"Get a free GIPHY API key → developers.giphy.com"
            :"Get a free KLIPY API key → partner.klipy.com");
        statusBadge.setText(key.isEmpty()
            ?"Not configured · Paste a free "+MediaConfig.providerLabel(selectedProvider)+" API key below"
            :"Ready · Svale can now search "+MediaConfig.providerLabel(selectedProvider)+" GIFs & Stickers");
        updateCacheInfo();
    }

    private void updateCacheInfo(){
        double mb=MediaCache.cacheSize(this)/(1024.0*1024.0);
        cacheInfo.setText(String.format(Locale.US,"Local preview cache: %.1f MiB / 40 MiB",mb));
    }

    private void saveAndTest(){
        String key=keyField.getText().toString().trim();
        MediaConfig.prefs(this).edit()
            .putString("provider",selectedProvider)
            .putString("key_"+selectedProvider,key)
            .apply();
        syncUi();
        if(key.isEmpty()){
            testResult.setText("Key cleared. Live GIF search is paused.");
            return;
        }
        testResult.setText("Testing connection to "+MediaConfig.providerLabel(selectedProvider)+"…");
        String prov=selectedProvider,rating=selectedRating;
        worker.execute(()->{
            MediaApi.Page p=MediaApi.fetchWith(prov,key,rating,"gif","","","en");
            ui.post(()->{
                if(!p.error.isEmpty())testResult.setText("Connection failed: "+p.error);
                else if(p.items.isEmpty())testResult.setText("Connected, but 0 results returned. Check your API key.");
                else testResult.setText("Connected! Loaded "+p.items.size()+" trending GIFs from "+MediaConfig.providerLabel(prov)+".");
            });
        });
    }
}
