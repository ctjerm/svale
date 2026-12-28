package dk.svale.ime;

import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.text.InputFilter;
import android.text.InputType;
import android.view.inputmethod.EditorInfo;
import android.widget.*;
import java.util.*;

/** Only a freshly typed, complete trigger can offer an expansion. */
final class TextShortcuts {
    private static final int LIMIT=64,MAX=96;
    private final Keyboard ime;
    private Set<String> triggers=Collections.emptySet();
    private String run="";
    private boolean offered;
    TextShortcuts(Keyboard ime){this.ime=ime;}
    static SharedPreferences store(Context context){
        return context.getSharedPreferences("textShortcuts",Context.MODE_PRIVATE);
    }
    void start(){triggers=ime.personalField()?store(ime).getAll().keySet():Collections.emptySet();}
    void end(){triggers=Collections.emptySet();reset();}
    void reset(){run="";offered=false;}
    boolean showing(){return offered;}
    String next(String b,String value){
        if(triggers.isEmpty()||!ime.personalField())return "";
        String candidate=value.startsWith(" ")?value.substring(1):run+value;
        if(!value.startsWith(" ")){
            if(!b.endsWith(run))return "";
            int start=b.length()-run.length();
            if(start>0&&!Character.isWhitespace(b.charAt(start-1)))return "";
        }
        String key=candidate.toLowerCase(Locale.ROOT);
        for(String t:triggers)if(t.startsWith(key))return candidate;
        return "";
    }
    void typed(String candidate,String b){
        run=candidate;
        if(run.isEmpty()||!triggers.contains(run.toLowerCase(Locale.ROOT))||
            !ime.captions[2].isEmpty()||!ime.atEnd(Keyboard.tail(b)))return;
        offered=true;ime.expected=Keyboard.tail(b);
        ime.option(2,"↗ "+run,"",0,"");
    }
    void expand(){
        String b=ime.before(),typed=run;
        if(!offered||!ime.personalField()||!ime.valid(b)||!b.endsWith(typed)||!ime.atEnd(b))return;
        String value=store(ime).getString(typed.toLowerCase(Locale.ROOT),"");
        if(value.isEmpty()||value.length()>MAX)return;
        String left=b.substring(0,b.length()-typed.length());
        ime.clear();ime.resetSpan();ime.bar.history.forget();
        if(ime.replace(typed.length(),value,typed)){
            ime.events.discardDraft();
            ime.setUndo(left,typed,value);ime.renew();
            ime.lastWord=Engine.prefix(value);
            if(ime.shift!=2)ime.shift=ime.capital&&Keyboard.sentence(value)?1:0;
        }
        if(ime.board.page!=0)ime.board.switchPage(0);
        ime.board.invalidate();
    }

    static void manage(Home home){
        List<String> names=new ArrayList<>(store(home).getAll().keySet());
        Collections.sort(names);names.add(0,"+ Add shortcut");
        new AlertDialog.Builder(home).setTitle("Text shortcuts")
            .setItems(names.toArray(new String[0]),(d,n)->edit(home,n==0?"":names.get(n)))
            .setNegativeButton("Close",null).show();
    }
    private static EditText field(Home home,String hint,String value,int limit){
        EditText text=new EditText(home);
        text.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        text.setImeOptions(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING|EditorInfo.IME_ACTION_DONE);
        text.setSaveEnabled(false);text.setImportantForAutofill(android.view.View.IMPORTANT_FOR_AUTOFILL_NO);
        text.setSingleLine();text.setHint(hint);text.setFilters(new InputFilter[]{new InputFilter.LengthFilter(limit)});
        text.setText(value);return text;
    }
    private static void edit(Home home,String old){
        SharedPreferences prefs=store(home);
        LinearLayout form=new LinearLayout(home);form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(home.dp(20),0,home.dp(20),0);
        EditText trigger=field(home,"Shortcut, e.g. omw or @@",old,16);
        EditText phrase=field(home,"Phrase, e.g. On my way!",prefs.getString(old,""),MAX);
        form.addView(trigger);form.addView(phrase);
        AlertDialog.Builder d=new AlertDialog.Builder(home).setTitle("Text shortcut")
            .setMessage("Type the shortcut and tap ↗ to insert your phrase. Saved on this phone. Avoid passwords and codes.")
            .setView(form).setNegativeButton("Cancel",null).setPositiveButton("Save",null);
        if(!old.isEmpty())d.setNeutralButton("Delete",(x,i)->new AlertDialog.Builder(home)
            .setTitle("Delete shortcut “"+old+"”?").setNegativeButton("Cancel",null)
            .setPositiveButton("Delete",(a,b)->prefs.edit().remove(old).apply()).show());
        AlertDialog dialog=d.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
            String key=trigger.getText().toString().trim().toLowerCase(Locale.ROOT);
            String value=phrase.getText().toString().trim();
            if(!key.matches("[a-zæøå@#][a-zæøå0-9@#]{1,15}")){
                trigger.setError("Use 2–16 letters, digits, @ or #. Start with a letter, @ or #.");return;
            }
            if(value.isEmpty()){phrase.setError("Enter a phrase");return;}
            if(!old.equals(key)&&prefs.contains(key)){trigger.setError("Shortcut already used");return;}
            if(old.isEmpty()&&prefs.getAll().size()>=LIMIT){trigger.setError("Remove a shortcut first");return;}
            SharedPreferences.Editor change=prefs.edit();
            if(!old.isEmpty())change.remove(old);
            change.putString(key,value).apply();dialog.dismiss();
        });
    }
}
