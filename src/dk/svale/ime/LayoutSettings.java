package dk.svale.ime;

import android.content.SharedPreferences;
import android.graphics.Color;
import android.os.Build;
import android.text.InputType;
import android.view.*;
import android.view.inputmethod.EditorInfo;
import android.widget.*;
import static android.R.color.*;

/** Controls shared by the settings screen and the keyboard. */
final class LayoutSettings {
    static boolean dynamic(SharedPreferences p){
        return Build.VERSION.SDK_INT>=31&&p.getBoolean("dynamic",false);
    }
    static int strength(SharedPreferences p){
        return p.getInt("strength",p.getBoolean("haptic",true)?2:0);
    }
    static int effect(int strength){
        switch(strength){
            case 1:return Build.VERSION.SDK_INT>=34?HapticFeedbackConstants.SEGMENT_FREQUENT_TICK:HapticFeedbackConstants.CLOCK_TICK;
            case 2:return HapticFeedbackConstants.KEYBOARD_TAP;
            case 3:return HapticFeedbackConstants.LONG_PRESS;
            default:return -1;
        }
    }
    static int mix(int a,int b,float t){
        int r=Math.round(Color.red(a)+(Color.red(b)-Color.red(a))*t);
        int g=Math.round(Color.green(a)+(Color.green(b)-Color.green(a))*t);
        int bl=Math.round(Color.blue(a)+(Color.blue(b)-Color.blue(a))*t);
        return Color.rgb(r,g,bl);
    }

    static void apply(Board b,boolean night){
        SharedPreferences p=b.service.prefs;
        b.effect=effect(strength(p));b.dock=p.getInt("dock",0);
        b.holdDelay=p.getInt("holdDelay",410);
        // Keep extra bottom chin padding portrait-only so landscape keeps maximum screen height.
        b.pad=b.dp(b.landscape?3:7+p.getInt("padding",0));
        b.header=b.dp(b.landscape?37:46);
        b.numbers=p.getBoolean("numbers",false)?Math.round(b.row*.8f):0;
        b.bar=b.header+b.numbers;
        if(!dynamic(p))return;
        if(night){
            int n900=b.service.getColor(system_neutral1_900);
            int n800=b.service.getColor(system_neutral1_800);
            int n700=b.service.getColor(system_neutral1_700);
            int m900=b.service.getColor(system_neutral2_900);
            int m800=b.service.getColor(system_neutral2_800);
            b.panel=b.blackTheme?0xff000000:mix(n900,0xff000000,.42f);
            b.keyColor=b.blackTheme?mix(n800,0xff000000,.42f):n800;
            b.fun=b.blackTheme?mix(m900,0xff000000,.45f):mix(m900,m800,.25f);
            b.pressedSurface=b.blackTheme?mix(n700,0xff000000,.28f):n700;
            b.popupBg=b.pressedSurface;
            b.popupInk=b.service.getColor(system_neutral1_10);
            b.ink=b.popupInk;
            b.muted=b.service.getColor(system_neutral1_200);
            b.accent=b.service.getColor(system_accent1_200);
            b.deep=b.service.getColor(system_accent1_900);
            b.tint=b.service.getColor(system_accent1_800);
            b.line=b.service.getColor(system_accent1_300);
        }else{
            b.panel=b.service.getColor(system_neutral1_50);
            b.keyColor=b.service.getColor(system_neutral1_0);
            b.fun=b.service.getColor(system_neutral2_100);
            b.pressedSurface=b.service.getColor(system_neutral2_200);
            b.popupBg=b.keyColor;
            b.popupInk=b.service.getColor(system_neutral1_900);
            b.ink=b.popupInk;
            b.muted=b.service.getColor(system_neutral1_700);
            b.accent=b.service.getColor(system_accent1_700);
            b.deep=b.service.getColor(system_accent1_0);
            b.tint=b.service.getColor(system_accent1_100);
            b.line=b.service.getColor(system_accent1_600);
        }
    }
    static void colors(Home h,boolean dark){
        if(!dynamic(h.prefs))return;
        boolean black=Config.black(h);
        h.accent=h.getColor(dark?system_accent1_200:system_accent1_700);
        h.tint=h.getColor(dark?system_accent1_800:system_accent1_100);
        h.bg=black?0xff000000:h.getColor(dark?system_neutral1_900:system_neutral1_50);
        h.card=black?0xff14191c:h.getColor(dark?system_neutral1_800:system_neutral1_0);
        h.ink=h.getColor(dark?system_neutral1_10:system_neutral1_900);
        h.muted=h.getColor(dark?system_neutral1_200:system_neutral1_700);
    }
    static void controls(Home h){
        LinearLayout liveBox=h.group(9);
        LinearLayout liveRow=h.box(liveBox,0,true);
        EditText live=new EditText(h);
        live.setHint("Tap here to preview changes live…");
        live.setHintTextColor(h.muted);live.setTextColor(h.ink);
        live.setBackground(h.panel(h.bg,14));
        live.setPadding(h.dp(13),h.dp(10),h.dp(13),h.dp(10));
        live.setSingleLine(true);live.setTextSize(15);live.setSaveEnabled(false);
        live.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        live.setImeOptions(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING|EditorInfo.IME_ACTION_DONE);
        h.layoutTest=live;
        h.add(liveRow,live,0,-2,0,1);
        TextView clear=h.label("Clear",13,h.accent,true);
        clear.setGravity(Gravity.CENTER);clear.setPadding(h.dp(10),0,h.dp(6),0);
        h.add(liveRow,clear,-2,44,0,0);
        h.click(clear,0,10,v->live.setText(""));

        h.section("Theme");
        LinearLayout colors=h.group(8);
        h.segment(colors,"Appearance","theme","System","Light","Dark","Black");
        if(Build.VERSION.SDK_INT>=31){
            h.divider(colors);
            h.toggle(colors,"dynamic","Material You colors","Use the color palette from your phone.",false);
        }
        h.section("Keys");
        LinearLayout look=h.group(8);
        h.segment(look,"Key height","height","Regular","Compact","Tall");
        h.divider(look);
        h.segment(look,"One-handed mode","dock","Full","Left","Right");
        h.divider(look);
        h.toggle(look,"borders","Key borders","Show rounded keycaps around letters. Off gives a borderless look.",true);
        h.divider(look);
        h.toggle(look,"numbers","Number row","Keep digits above the letters.",false);
        h.divider(look);
        h.toggle(look,"emojiKey","Emoji key on bottom row","Turn off for a wider Spacebar. Emoji stays in Tools and the toolbar.",true);
        h.divider(look);
        h.toggle(look,"keyPreview","Key preview","Show the letter above your finger in ordinary fields.",true);
        h.divider(look);
        h.toggle(look,"trail","Show swipe trail",null,true);
        range(h,look,"Bottom padding (portrait)","padding",0,48,2,0,"dp");
        h.section("Touch feedback");
        LinearLayout touch=h.group(8);
        h.segment(touch,"Haptic strength","strength","Off","Light","Medium","Strong");
        h.note(touch,"Tap a strength to try it. Android controls the effect on your phone.");
        range(h,touch,"Long-press delay","holdDelay",250,500,10,410,"ms");
    }
    private static void range(Home h,LinearLayout parent,String name,String key,int from,int to,int step,int def,String units){
        h.divider(parent);
        int value=h.prefs.getInt(key,def);
        String label=name+"   ·   ";String suffix="\u00a0"+units;
        TextView title=h.label(label+value+suffix,16,h.ink,true);
        h.add(parent,title,-1,-2,6,0);
        SeekBar slider=new SeekBar(h);
        slider.setContentDescription(name);slider.setMax((to-from)/step);slider.setProgress((value-from)/step);
        slider.setProgressTintList(android.content.res.ColorStateList.valueOf(h.accent));
        slider.setThumbTintList(android.content.res.ColorStateList.valueOf(h.accent));
        h.add(parent,slider,-1,48,3,0);
        slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
            public void onStartTrackingTouch(SeekBar s){}
            public void onStopTrackingTouch(SeekBar s){}
            public void onProgressChanged(SeekBar s,int progress,boolean user){
                int v=from+step*progress;
                title.setText(label+v+suffix);
                if(user)h.prefs.edit().putInt(key,v).apply();
            }
        });
    }
}
