package dk.svale.ime;

import android.os.Build;
import android.view.*;
import android.widget.*;
import java.util.EnumMap;

/** One back step returns to the same position in the settings index. */
final class SettingsPages {
    enum Page {
        HOME("","",""),
        TYPING("Typing & corrections","Languages, swiping and suggestions","proof"),
        LAYOUT("Layout & feel","Colors, keys and touch feedback","keyboard"),
        TOOLS("Tools & shortcuts","Toolbar, text shortcuts and imports","tools"),
        PRIVACY("Privacy & learning","Correction memory and personal words","lock"),
        TIPS("Gesture guide","Swiping, editing and undo","gesture"),
        PRACTICE("Practice & tests","Try the keyboard and compare swipes","practice");
        final String title,hint,icon;
        Page(String title,String hint,String icon){this.title=title;this.hint=hint;this.icon=icon;}
    }

    private final Home h;
    private final LinearLayout root,stack;
    private final ImageButton up;
    private final ImageView mark;
    private final TextView title,local;
    private final EnumMap<Page,LinearLayout> pages=new EnumMap<>(Page.class);

    static int contentWidth(Home h){
        return Math.min(h.dp(520),h.getResources().getDisplayMetrics().widthPixels-2*h.dp(16));
    }

    SettingsPages(Home h){
        this.h=h;
        root=new LinearLayout(h);root.setOrientation(LinearLayout.VERTICAL);root.setBackgroundColor(h.bg);
        root.setOnApplyWindowInsetsListener((v,in)->{
            v.setPadding(in.getSystemWindowInsetLeft(),in.getSystemWindowInsetTop(),
                in.getSystemWindowInsetRight(),in.getSystemWindowInsetBottom());return in;
        });
        int edge=(h.getResources().getDisplayMetrics().widthPixels-contentWidth(h))/2;
        LinearLayout bar=h.box(root,0,true);bar.setPadding(edge-h.dp(4),h.dp(7),edge,h.dp(7));
        up=new ImageButton(h);up.setImageDrawable(new Glyph("back",h.dp(24),h.ink));
        up.setContentDescription("Back to settings");h.add(bar,up,h.dp(48),48,0,0);
        h.click(up,h.bg,24,v->show(Page.HOME));
        mark=new ImageView(h);mark.setImageResource(dk.svale.study.R.drawable.swallow);mark.setPadding(h.dp(4),0,0,0);
        h.add(bar,mark,h.dp(43),48,0,0);
        title=h.label("",23,h.ink,true);title.setLetterSpacing(-.025f);
        title.setPadding(h.dp(10),0,0,0);h.add(bar,title,0,-2,0,1);
        if(Build.VERSION.SDK_INT>=28)title.setAccessibilityHeading(true);
        local=h.label("On device",12,h.accent,true);local.setPadding(h.dp(12),h.dp(6),h.dp(12),h.dp(6));
        local.setBackground(h.panel(h.tint,18));h.add(bar,local,-2,-2,0,0);

        h.scroll=new ScrollView(h);h.scroll.setVerticalScrollBarEnabled(false);
        h.add(root,h.scroll,-1,0,0,1);
        stack=new LinearLayout(h);stack.setOrientation(LinearLayout.VERTICAL);
        stack.setPadding(edge,0,edge,h.dp(24));stack.setFocusableInTouchMode(true);
        h.scroll.addView(stack);
    }
    void begin(Page p){
        h.page=h.box(stack,0,false);h.page.setVisibility(View.GONE);
        pages.put(p,h.page);
    }
    void index(){
        h.section("Keyboard");
        LinearLayout keyboard=rows();
        link(keyboard,Page.TYPING);link(keyboard,Page.LAYOUT);
        link(keyboard,Page.TOOLS);link(keyboard,Page.PRIVACY);
        h.section("Explore");
        LinearLayout explore=rows();
        link(explore,Page.TIPS);link(explore,Page.PRACTICE);
    }
    private LinearLayout rows(){
        LinearLayout rows=h.group(8);rows.setPadding(h.dp(4),h.dp(4),h.dp(4),h.dp(4));return rows;
    }
    private void link(LinearLayout rows,Page page){
        if(rows.getChildCount()>0){
            View rule=new View(h);rule.setBackgroundColor(h.tint);
            h.add(rows,rule,-1,1,0,0);
            ((LinearLayout.LayoutParams)rule.getLayoutParams()).setMarginStart(h.dp(63));
        }
        LinearLayout link=h.box(rows,0,true);
        link.setPadding(h.dp(11),h.dp(10),h.dp(10),h.dp(10));link.setMinimumHeight(h.dp(70));
        ImageView icon=new ImageView(h);icon.setImageDrawable(new Glyph(page.icon,h.dp(22),h.accent));
        icon.setScaleType(ImageView.ScaleType.CENTER);icon.setBackground(h.panel(h.tint,14));
        h.add(link,icon,h.dp(39),39,0,0);
        LinearLayout copy=new LinearLayout(h);copy.setOrientation(LinearLayout.VERTICAL);
        copy.setPadding(h.dp(13),0,h.dp(6),0);h.add(link,copy,0,-2,0,1);
        h.add(copy,h.label(page.title,16,h.ink,true),-1,-2,0,0);
        h.add(copy,h.label(page.hint,13,h.muted,false),-1,-2,2,0);
        ImageView go=new ImageView(h);go.setImageDrawable(new Glyph("right",h.dp(18),h.muted));
        h.add(link,go,h.dp(19),20,0,0);
        h.click(link,0,16,v->show(page));
    }

    void show(Page next){
        if(next==h.current)return;
        if(h.current==Page.HOME)h.indexOffset=h.scroll.getScrollY();
        for(EditText field:new EditText[]{h.test,h.layoutTest}){
            if(field!=null&&field.hasFocus()){
                h.imm.hideSoftInputFromWindow(field.getWindowToken(),0);field.clearFocus();
            }
        }
        h.current=next;
        display(next,next==Page.HOME?h.indexOffset:0,true);
    }
    void attach(int offset){
        h.page=pages.get(Page.HOME);
        h.setContentView(root);display(h.current,offset,false);
    }
    private void display(Page next,int offset,boolean animate){
        boolean main=next==Page.HOME;
        for(Page item:Page.values())pages.get(item).setVisibility(item==next?View.VISIBLE:View.GONE);
        View active=pages.get(next);
        if(animate&&active!=null){
            active.animate().cancel();
            active.setAlpha(0f);
            active.animate().alpha(1f).setDuration(140).start();
        }else if(active!=null)active.setAlpha(1f);
        up.setVisibility(main?View.GONE:View.VISIBLE);
        mark.setVisibility(main?View.VISIBLE:View.GONE);
        boolean space=h.getResources().getConfiguration().screenWidthDp>=355&&
            h.getResources().getConfiguration().fontScale<=1.2f;
        local.setVisibility(main&&space?View.VISIBLE:View.GONE);
        title.setText(main?h.appName():next.title);
        title.setTextSize(main?23:20);
        stack.requestFocus();h.scroll.scrollTo(0,0);
        if(offset>0)h.scroll.post(()->{if(h.pages==this&&h.current==next)h.scroll.scrollTo(0,offset);});
        if(Build.VERSION.SDK_INT>=28)root.setAccessibilityPaneTitle(title.getText());
        h.updateBack();
    }
}
