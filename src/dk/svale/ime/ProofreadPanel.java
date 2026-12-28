package dk.svale.ime;

import android.graphics.Typeface;
import android.text.*;
import android.text.style.*;
import android.content.res.ColorStateList;
import android.widget.*;

/** Optional edits always preview the complete resulting text before Apply. */
final class ProofreadPanel extends KeyPanel {
    private final Passage passage;
    private final Proofreader reader;
    private final TextView message,apply;
    private final LinearLayout list;
    private String result;

    ProofreadPanel(Board b){
        super(b);
        LinearLayout header=header();
        fit(heading(header,"Proofread"),16);tools(header);
        apply=button(header,"Apply",dp(64),this::apply);
        apply.setEnabled(false);apply.setAlpha(.5f);
        ScrollView scroll=new ScrollView(ime);addView(scroll,new LayoutParams(-1,0,1));
        list=new LinearLayout(ime);list.setOrientation(VERTICAL);scroll.addView(list);
        list.setPadding(dp(4),dp(4),dp(4),dp(5));
        message=label("",16,b.ink);previewText(message);list.addView(message);
        passage=Passage.read(ime);
        if(passage==null||!ime.ready()){
            reader=null;message.setText(passage==null?"Select up to 512 characters or place the cursor after a sentence.":"The dictionary is loading. Try again shortly.");
        }else{
            reader=new Proofreader(ime,passage);
            message.setText("Checking spelling and grammar…");
            Config.ui.post(this::check);
        }
    }

    private void check(){
        if(!active()||!ime.personalField())return;
        if(reader.step()){Config.ui.post(this::check);return;}
        if(!passage.matches(ime)){stale();return;}
        if(reader.changes.isEmpty()){
            message.setText("No changes suggested.");return;
        }
        for(Proofreader.Change change:reader.changes){
            String old=passage.text.substring(change.start,change.end).trim();
            String summary=change.kind;
            if(!old.isEmpty())summary+="   ·   "+old;
            if(!change.replacement.isEmpty()&&!change.replacement.equals(" "))summary+=" → "+change.replacement;
            CheckBox box=new CheckBox(ime);box.setText(summary);box.setTextColor(board.ink);
            box.setButtonTintList(ColorStateList.valueOf(board.accent));box.setTextSize(15);
            box.setPadding(dp(6),dp(5),dp(4),dp(5));box.setMinHeight(dp(48));
            box.setChecked(true);box.setSaveEnabled(false);
            box.setOnCheckedChangeListener((v,checked)->{
                if(!active())return;
                change.selected=checked;preview();
            });
            list.addView(box,new LayoutParams(-1,-2));
        }
        preview();
    }

    private void preview(){
        SpannableStringBuilder out=new SpannableStringBuilder();
        int at=0;
        for(Proofreader.Change change:reader.changes){
            if(!change.selected)continue;
            out.append(passage.text,at,change.start);
            int start=out.length();
            out.append(change.replacement);
            if(start<out.length()){
                out.setSpan(new ForegroundColorSpan(board.accent),start,out.length(),Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                out.setSpan(new StyleSpan(Typeface.BOLD),start,out.length(),Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            at=change.end;
        }
        out.append(passage.text,at,passage.text.length());
        message.setText(out);result=out.toString();
        boolean changed=!result.equals(passage.text);
        apply.setEnabled(changed);apply.setAlpha(changed?1f:.5f);
        style(apply,changed);
    }
    private void apply(){
        if(result!=null&&!passage.apply(ime,result))stale();
    }
    private void stale(){
        list.removeViews(1,list.getChildCount()-1);
        result=null;apply.setEnabled(false);apply.setAlpha(.5f);style(apply,false);
        message.setText("The editor changed. Open Proofread again.");
    }
}
