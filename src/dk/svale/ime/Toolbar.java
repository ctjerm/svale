package dk.svale.ime;

import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.view.Gravity;
import android.widget.*;

/** Two optional shortcuts. Settings, suggestions and Undo always retain their own targets. */
enum Toolbar {
    NONE("","None"),
    TOOLS("tools","Keyboard tools"),
    EDIT("edit","Clipboard and editing"),
    PROOF("proof","Proofread"),
    TRANSLATE("translate","Translate"),
    STICKERS("stickers","GIFs and stickers"),
    EMOJI("emoji","Emoji"),
    VOICE("voice","Switch to voice input");

    final String code,label;
    Toolbar(String code,String label){this.code=code;this.label=label;}
    static Toolbar find(String code){
        for(Toolbar item:values())if(item.code.equals(code))return item;
        return NONE;
    }
    boolean available(Keyboard ime){
        return this!=NONE&&ime.allowsTools()&&(this!=VOICE||ime.voice!=null)&&
            (this!=PROOF&&this!=TRANSLATE&&this!=STICKERS||ime.personalField());
    }
    static Toolbar[] buttons(SharedPreferences prefs){
        String[] parts=prefs.getString("toolbar","edit,voice").split(",",-1);
        return new Toolbar[]{find(parts[0]),parts.length==2?find(parts[1]):NONE};
    }
    static void select(SharedPreferences prefs,int slot,Toolbar item){
        Toolbar[] current=buttons(prefs);
        if(item!=NONE&&current[1-slot]==item)current[1-slot]=current[slot];
        current[slot]=item;
        prefs.edit().putString("toolbar",current[0].code+","+current[1].code).apply();
    }
    static void settings(Home home,LinearLayout tools){
        home.add(tools,home.label("Toolbar shortcuts",16,home.ink,true),-1,-2,4,0);
        home.note(tools,"Tap Tools on the empty bar, or hold the sliders or •••. Choose up to two shortcuts beside the suggestions.");
        Toolbar[] selected=buttons(home.prefs);
        String[] labels=new String[values().length];
        for(Toolbar tool:values())labels[tool.ordinal()]=tool.label;
        for(int i=0;i<2;i++){
            int slot=i;
            String name=i==0?"First":"Second";
            home.link(tools,name+"   ·   "+selected[i].label,v->new AlertDialog.Builder(home).setTitle(name+" toolbar shortcut")
                .setSingleChoiceItems(labels,selected[slot].ordinal(),(dialog,index)->{
                    select(home.prefs,slot,values()[index]);dialog.dismiss();home.redraw();
                }).setNegativeButton("Cancel",null).show());
        }
    }

    static KeyPanel panel(Board b){
        Keyboard ime=b.service;
        if(b.page!=6)ime.rules.offer=null;
        if(b.page==3)return new EmojiPanel(b);
        if(!ime.allowsTools())return null;
        switch(b.page){
            case 5:return new EditPanel(b);
            case 6:return ime.rules.offer==null?null:new SuggestionPanel(b,ime.rules.offer);
            case 7:return new Tools(b);
            case 8:return new ProofreadPanel(b);
            case 9:return new TranslationPanel(b);
            case 10:return new StickerPanel(b,false);
            case 12:return new StickerPanel(b,true);
            default:return null;
        }
    }

    private static final class Tools extends KeyPanel {
        Tools(Board b){
            super(b);
            LinearLayout top=header();
            heading(top,"Keyboard tools");
            ImageButton oneHand=icon(top,"onehand","One-handed mode",()->ime.tap("dock_toggle"));
            if(b.dock!=0){
                oneHand.setImageDrawable(new Glyph("onehand",dp(21),b.accent));
                background(oneHand,b.tint,24);
            }
            if(VOICE.available(ime))icon(top,"voice",VOICE.label,()->ime.tap("voice"));
            LinearLayout first=weightedRow();
            tile(first,EDIT.code,"Clipboard",EDIT.label);
            LinearLayout last=first;
            if(ime.personalField()){
                tile(first,PROOF.code,PROOF.label,PROOF.label);
                tile(first,TRANSLATE.code,TRANSLATE.label,TRANSLATE.label);
                last=weightedRow();
            }
            tile(last,EMOJI.code,EMOJI.label,EMOJI.label);
            if(last!=first)tile(last,STICKERS.code,"GIFs & stickers",STICKERS.label);
            tile(last,"prefs","Settings","Settings");
        }
        private LinearLayout weightedRow(){
            LinearLayout r=new LinearLayout(ime);r.setBaselineAligned(false);
            addView(r,new LayoutParams(-1,0,1));return r;
        }
        private void tile(LinearLayout line,String code,String name,String description){
            TextView t=button(line,name,0,()->{if(ime.allowsTools())ime.tap(code);});
            t.setContentDescription(description);
            background(t,board.keyColor,16);
            int size=dp(board.landscape?24:28),gap=dp(board.landscape?4:7);
            t.setCompoundDrawables(null,new Glyph(code,size,board.accent),null,null);
            t.setCompoundDrawablePadding(gap);
            t.setPadding(dp(4),dp(board.landscape?6:12),dp(4),dp(board.landscape?6:12));
            t.setSingleLine(false);t.setMaxLines(2);t.setGravity(Gravity.CENTER);fit(t,15);
        }
    }
}
