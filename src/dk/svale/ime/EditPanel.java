package dk.svale.ime;

import android.os.SystemClock;
import android.text.TextUtils;
import android.view.*;
import android.view.inputmethod.InputConnection;
import android.widget.*;
import java.util.Set;

final class EditPanel extends KeyPanel {
    private final LinearLayout list;
    private final TextView clear,selectToggle;
    private String expanded;
    private boolean selecting;

    EditPanel(Board b){
        super(b);
        LinearLayout top=header();
        fit(heading(top,"Clipboard"),16);
        tools(top);
        clear=button(top,"Clear",dp(54),ime.clipboard::clear);
        clear.setContentDescription("Clear Svale clipboard history");
        background(clear,b.panel,20);clear.setTextColor(b.accent);

        LinearLayout tools=row(b.header);
        TextView selectAll=button(tools,"Select all",0,()->action(android.R.id.selectAll));
        selectAll.setPadding(dp(4),0,dp(4),0);fit(selectAll,14);
        button(tools,"Cut",0,()->action(android.R.id.cut));
        button(tools,"Copy",0,()->action(android.R.id.copy));
        TextView paste=button(tools,"Paste",0,()->ime.clipboard.paste(false));
        paste.setTextColor(b.accent);background(paste,b.tint,11);

        LinearLayout arrows=row(b.header);
        selectToggle=button(arrows,"Select",0,this::toggleSelect);
        selectToggle.setContentDescription("Toggle text selection");
        fit(selectToggle,13);
        arrowIcon(arrows,"left",KeyEvent.KEYCODE_DPAD_LEFT,"Move left");
        arrowIcon(arrows,"up",KeyEvent.KEYCODE_DPAD_UP,"Move up");
        arrowIcon(arrows,"down",KeyEvent.KEYCODE_DPAD_DOWN,"Move down");
        arrowIcon(arrows,"right",KeyEvent.KEYCODE_DPAD_RIGHT,"Move right");
        arrowText(arrows,"Home",KeyEvent.KEYCODE_MOVE_HOME,"Line start");
        arrowText(arrows,"End",KeyEvent.KEYCODE_MOVE_END,"Line end");

        ScrollView scroll=new ScrollView(ime);
        addView(scroll,new LayoutParams(-1,0,1));
        list=new LinearLayout(ime);list.setOrientation(VERTICAL);
        list.setPadding(dp(2),0,dp(2),dp(4));
        scroll.addView(list);render();
    }
    void render(){
        list.removeAllViews();
        Set<String> pinned=ime.clipboard.pins();
        java.util.List<String> recent=ime.clipboard.history();
        clear.setEnabled(!recent.isEmpty());clear.setAlpha(clear.isEnabled()?1f:.45f);
        if(!pinned.isEmpty())section("Pinned");
        for(String value:pinned)clip(value,true);
        if(!pinned.containsAll(recent))section("Recent");
        for(String value:recent)if(!pinned.contains(value))clip(value,false);
        if(list.getChildCount()==0){
            TextView empty=label("No saved clips",15,board.ink);
            empty.setTypeface(board.medium);
            list.addView(empty,new LayoutParams(-1,dp(39)));
            TextView hint=label("Copy text to see it here. Pin a clip to keep it on this phone.",13,board.muted);
            hint.setSingleLine(false);hint.setPadding(dp(18),0,dp(18),dp(8));
            list.addView(hint);
        }
    }
    private void section(String text){
        TextView label=label(text,13,board.muted);
        label.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);label.setTypeface(board.medium);
        label.setPadding(dp(9),0,0,0);list.addView(label,new LayoutParams(-1,dp(28)));
    }
    private LinearLayout item(int heightDp){
        LinearLayout row=new LinearLayout(ime);row.setBaselineAligned(false);
        list.addView(row,new LayoutParams(-1,dp(heightDp)));
        return row;
    }
    private void clip(String value,boolean pinned){
        LinearLayout line=item(54);
        TextView t=button(line,value.replace('\n',' '),0,()->ime.clipboard.fromHistory(value));
        t.setSingleLine(false);t.setMaxLines(2);t.setEllipsize(TextUtils.TruncateAt.END);
        t.setTextSize(13.5f);t.setLineSpacing(0,1.08f);
        t.setGravity(Gravity.CENTER_VERTICAL|Gravity.START);
        t.setPadding(dp(10),dp(4),dp(8),dp(4));
        if(hasParts(value)){
            TextView partsBtn=button(line,"Parts",dp(48),()->{
                if(!ime.allowsTools())return;
                expanded=value.equals(expanded)?null:value;render();
            });
            fit(partsBtn,12);
        }
        TextView pin=button(line,pinned?"Unpin":"Pin",dp(48),()->ime.clipboard.pin(value,!pinned));
        pin.setContentDescription(pinned?"Remove saved pin":"Pin on this phone");
        fit(pin,12);style(pin,pinned);
        if(!pinned){
            ImageButton del=icon(line,"close","Delete clip",()->ime.clipboard.remove(value));
            background(del,board.fun,11);
            del.setImageDrawable(new Glyph("close",dp(15),board.muted));
            LayoutParams lp=(LayoutParams)del.getLayoutParams();
            lp.width=dp(34);
        }
        if(value.equals(expanded)){
            java.util.List<String> parts=ClipParts.from(value);
            if(parts.isEmpty())list.addView(label("No links, addresses or phone numbers",13,board.muted));
            for(String part:parts)button(item(42),part,0,()->ime.clipboard.part(value,part)).setTextColor(board.accent);
        }
    }
    // Keep extraction on demand. A link, contact or address needs at least one of these.
    private boolean hasParts(String text){
        for(int i=0;i<text.length();i++){
            char ch=text.charAt(i);
            if(ch=='.'||ch=='@'||ch==':'||Character.isDigit(ch))return true;
        }
        return false;
    }
    private void action(int id){
        InputConnection ic=ime.getCurrentInputConnection();
        if(ic==null||!ime.allowsTools())return;
        ime.clear();ime.resetSpan();
        ic.performContextMenuAction(id);
    }
    private void toggleSelect(){
        selecting=!selecting;
        style(selectToggle,selecting);
    }
    private void sendCursorKey(int code){
        if(!ime.allowsTools())return;
        ime.clear();ime.resetSpan();
        if(!selecting){ime.sendDownUpKeyEvents(code);return;}
        InputConnection ic=ime.getCurrentInputConnection();
        if(ic==null)return;
        long now=SystemClock.uptimeMillis();
        ic.sendKeyEvent(new KeyEvent(now,now,KeyEvent.ACTION_DOWN,code,0,KeyEvent.META_SHIFT_ON|KeyEvent.META_SHIFT_LEFT_ON));
        ic.sendKeyEvent(new KeyEvent(now,now,KeyEvent.ACTION_UP,code,0,KeyEvent.META_SHIFT_ON|KeyEvent.META_SHIFT_LEFT_ON));
    }
    private void arrowIcon(LinearLayout row,String glyphId,int code,String description){
        ImageButton btn=new ImageButton(ime);
        btn.setPadding(0,0,0,0);btn.setScaleType(ImageView.ScaleType.CENTER);
        background(btn,board.fun,11);
        btn.setImageDrawable(new Glyph(glyphId,dp(18),board.ink));
        btn.setContentDescription(description);
        btn.setFocusable(true);
        btn.setOnClickListener(v->{if(active()){board.tick();sendCursorKey(code);}});
        LayoutParams p=new LayoutParams(0,-1,1);
        p.setMargins(dp(2),dp(2),dp(2),dp(2));
        row.addView(btn,p);
    }
    private void arrowText(LinearLayout row,String label,int code,String description){
        TextView t=button(row,label,0,()->sendCursorKey(code));
        t.setContentDescription(description);
        background(t,board.fun,11);
        fit(t,12);
    }
}
