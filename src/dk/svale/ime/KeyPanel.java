package dk.svale.ime;

import android.content.res.ColorStateList;
import android.util.TypedValue;
import android.graphics.drawable.*;
import android.text.TextUtils;
import android.view.*;
import android.widget.*;

/** A keyboard-sized tool view. Its controls never open a nested text editor. */
abstract class KeyPanel extends LinearLayout {
    final Board board;
    final Keyboard ime;
    boolean fromTools;
    KeyPanel(Board b){
        super(b.service);board=b;ime=b.service;
        setOrientation(VERTICAL);setSaveFromParentEnabled(false);
        setImportantForAutofill(IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
    }

    boolean active(){return ime.started&&ime.board==board&&board.utility==this;}
    int dp(int v){return board.dp(v);}
    TextView label(String name,int size,int color){
        TextView t=new TextView(ime){
            @Override public CharSequence getAccessibilityClassName(){
                return isClickable()?Button.class.getName():super.getAccessibilityClassName();
            }
        };
        t.setGravity(Gravity.CENTER);t.setSingleLine();t.setEllipsize(TextUtils.TruncateAt.END);
        t.setTextSize(size);t.setTextColor(color);t.setText(name);t.setSaveEnabled(false);
        t.setIncludeFontPadding(false);
        return t;
    }
    LinearLayout row(int height){
        LinearLayout row=new LinearLayout(ime);row.setBaselineAligned(false);
        addView(row,new LayoutParams(-1,height));return row;
    }
    LinearLayout header(){
        LinearLayout row=row(board.header);backKey(row);return row;
    }
    TextView heading(LinearLayout row,String text){
        TextView t=label(text,16,board.ink);
        t.setTypeface(board.medium);t.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);
        t.setPaddingRelative(dp(10),0,dp(3),0);
        row.addView(t,new LayoutParams(0,-1,1));return t;
    }
    GradientDrawable surface(int color,int radius){
        GradientDrawable bg=new GradientDrawable();
        bg.setColor(color);bg.setCornerRadius(dp(radius));return bg;
    }
    void background(View v,int color,int radius){
        v.setBackground(new RippleDrawable(ColorStateList.valueOf(board.shadow),surface(color,radius),null));
    }
    void style(TextView t,boolean active){
        t.setTextColor(active?board.deep:board.ink);
        background(t,active?board.accent:board.keyColor,active?21:11);
    }
    void tab(TextView t,boolean selected){
        t.setSelected(selected);t.setTextColor(selected?board.accent:board.muted);
        background(t,selected?board.tint:board.panel,20);
    }
    private void attach(View v,LinearLayout parent,int width,Runnable action){
        v.setFocusable(true);
        v.setOnClickListener(clicked->{if(active()){board.buzz();action.run();}});
        LayoutParams p=new LayoutParams(width,-1,width==0?1:0);
        p.setMargins(dp(2),dp(2),dp(2),dp(2));parent.addView(v,p);
    }
    TextView button(LinearLayout parent,String text,int width,Runnable action){
        TextView t=label(text,14,board.ink);
        t.setTypeface(board.medium);style(t,false);
        attach(t,parent,width,action);return t;
    }
    void fit(TextView t,int max){
        t.setHorizontallyScrolling(false);
        t.setAutoSizeTextTypeUniformWithConfiguration(11,max,1,TypedValue.COMPLEX_UNIT_SP);
    }
    ImageButton icon(LinearLayout row,String id,String label,Runnable action){
        ImageButton button=new ImageButton(ime);
        button.setPadding(0,0,0,0);button.setScaleType(ImageView.ScaleType.CENTER);
        background(button,board.panel,24);
        button.setImageDrawable(new Glyph(id,dp(21),board.ink));
        button.setContentDescription(label);
        attach(button,row,dp(board.landscape?36:40),action);return button;
    }
    void searchIcon(ImageButton button,boolean searching){
        button.setImageDrawable(new Glyph(searching?"done":"search",dp(21),searching?board.accent:board.ink));
        button.setContentDescription(searching?"Done":"Search");
        background(button,searching?board.tint:board.panel,24);
    }
    void tools(LinearLayout row){
        if(!ime.privateField)icon(row,"tools","Tools",()->ime.tap("tools"));
    }
    void previewText(TextView text){
        text.setSingleLine(false);text.setEllipsize(null);
        text.setGravity(Gravity.START);text.setLineSpacing(0,1.12f);
        text.setPadding(dp(14),dp(12),dp(14),dp(12));
        text.setBackground(surface(board.keyColor,14));
    }
    LinearLayout searchKeys(java.util.function.Consumer<String> input){
        LinearLayout letters=new LinearLayout(ime);letters.setOrientation(VERTICAL);
        letters.setPadding(0,dp(4),0,0);
        addView(letters,new LayoutParams(-1,-2));letters.setVisibility(GONE);
        String[] rows=Engine.rows(ime.mode);
        for(int n=0;n<rows.length;n++){
            String keys=rows[n];
            LinearLayout row=new LinearLayout(ime);row.setBaselineAligned(false);
            letters.addView(row,new LayoutParams(-1,Math.min(dp(40),Math.round(board.row*.78f))));
            for(int i=0;i<keys.length();i++){
                String key=keys.substring(i,i+1);
                fit(button(row,key,0,()->input.accept(key)),16);
            }
            if(n==rows.length-1){
                button(row,"␣",0,()->input.accept(" ")).setContentDescription("Space in search");
                button(row,"⌫",dp(38),()->input.accept("")).setContentDescription("Delete search letter");
            }
        }
        return letters;
    }
    void back(){ime.tap("abc");}
    void navigateBack(){
        if(fromTools&&ime.allowsTools())ime.tap("tools");
        else back();
    }
    void backKey(LinearLayout row){
        TextView t=button(row,"ABC",dp(47),this::back);
        t.setContentDescription("Back to letters");t.setTextColor(board.accent);fit(t,14);
        background(t,board.tint,22);
    }
}
