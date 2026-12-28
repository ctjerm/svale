package dk.svale.ime;

import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.widget.Toast;
import java.util.*;

/** Explicit exclusions. A hidden suggestion never prevents typing the word literally. */
final class SuggestionRules {
    private static final String KEY="suggestionRules";
    private final Keyboard ime;
    private Set<String> rules=Collections.emptySet();
    Offer offer;
    SuggestionRules(Keyboard ime){this.ime=ime;}
    void start(){
        rules=ime.personalField()?ime.prefs.getStringSet(KEY,Collections.emptySet()):Collections.emptySet();
    }
    void end(){rules=Collections.emptySet();offer=null;}
    private static String lower(String s){return s.toLowerCase(Locale.ROOT);}
    private static boolean word(String s){return s.matches("[a-zæøå]+(?:['-][a-zæøå]+)*")&&s.length()<=32;}
    boolean skip(String from,String to){
        if(rules.isEmpty())return false;
        String prefix=ime.mode+".",target=lower(to);
        return rules.contains(prefix+target)||!from.isEmpty()&&rules.contains(prefix+lower(from)+"."+target);
    }

    static final class Offer {
        final String source,target;
        final boolean undo;
        Offer(String from,String to,boolean undo){
            source=from;target=to;this.undo=undo;
        }
    }

    boolean open(String code){
        if(!ime.personalField())return false;
        String from="",to;
        boolean undo=code.equals("undo")||code.equals("pick0")&&ime.phraseUndo;
        if(undo){
            if(!ime.valid(ime.before())||ime.undoBefore.isEmpty())return false;
            from=ime.undoBefore.trim().split(" ",2)[0];
            to=ime.undoAfter.trim().split(" ",2)[0];
        }else if(code.startsWith("pick")){
            int slot=code.charAt(4)-'0';
            to=ime.captions[slot];
            if(slot==2&&!ime.earlier.isEmpty())from=ime.earlier;
            else if(ime.erase[slot]>0&&ime.valid(ime.before())){
                int start=ime.expected.length()-ime.erase[slot];
                if(start>=0)from=ime.expected.substring(start);
            }
        }else if(code.startsWith("choice")){
            to=ime.extraWords[Integer.parseInt(code.substring(6))];
            from=ime.lastWord;
        }else return false;
        if(to==null||!word(lower(to)))return false;
        if(!word(lower(from))||from.equalsIgnoreCase(to))from="";
        if(undo&&from.isEmpty())return false;
        offer=new Offer(lower(from),lower(to),undo);
        ime.cancelReview();ime.revision++;
        ime.board.buzz();ime.board.switchPage(6);
        return true;
    }

    void exclude(Offer item,boolean pair){
        if(item!=offer||!ime.personalField()||pair&&item.source.isEmpty())return;
        Set<String> next=new HashSet<>(rules);
        next.add(ime.mode+"."+(pair?item.source+".":"")+item.target);
        if(next.size()>256){
            Toast.makeText(ime,"Remove an exclusion in settings first",Toast.LENGTH_SHORT).show();return;
        }
        ime.prefs.edit().putStringSet(KEY,next).apply();
        rules=next;
        if(item.undo&&pair)ime.undo();
        close(item);
    }
    void forget(Offer item){
        if(item!=offer||!ime.personalField()||!ime.ready())return;
        String word=item.target;
        Config.choices(ime).edit().remove(word).apply();
        Config.shapes(ime).edit().remove(Motion.profileKey(Config.keyboard,word)).apply();
        Config.loadChoices(ime,ime.prefs.getBoolean("learn",false));
        Config.loadShapes(ime,ime.prefs.getBoolean("shapes",false));
        SharedPreferences store=CorrectionMemory.store(ime);
        SharedPreferences.Editor edit=store.edit();
        for(Map.Entry<String,?> entry:store.getAll().entrySet()){
            if(entry.getKey().startsWith(ime.mode+".")&&entry.getValue().toString().startsWith(word+" "))
                edit.remove(entry.getKey());
        }
        edit.apply();close(item);
    }
    private void close(Offer item){
        if(offer!=item)return;
        if(!item.undo){
            for(int j=0;j<3;j++)if(ime.captions[j].equalsIgnoreCase(item.target)){
                ime.option(j,"","",0,"");if(j==2)ime.earlier="";
            }
        }
        ime.board.switchPage(0);
    }

    private static String language(String key){
        return key.startsWith("1.")?"English":key.startsWith("2.")?"Danish":"Both";
    }

    static void manage(Home home){
        SharedPreferences prefs=home.prefs,memory=CorrectionMemory.store(home);
        Map<String,Runnable> items=new TreeMap<>();
        for(String key:prefs.getStringSet(KEY,Collections.emptySet())){
            String label=language(key)+"  ·  "+(key.lastIndexOf('.')>1?"Block ":"Hide ")+key.substring(2).replace("."," → ");
            items.put(label,()->{
                Set<String> kept=new HashSet<>(prefs.getStringSet(KEY,Collections.emptySet()));
                kept.remove(key);prefs.edit().putStringSet(KEY,kept).apply();
            });
        }
        for(Map.Entry<String,?> e:memory.getAll().entrySet()){
            String key=e.getKey(),value=e.getValue().toString().split(" ")[0];
            String label=language(key)+"  ·  Learned "+key.substring(2)+" → "+value;
            items.put(label,()->memory.edit().remove(key).apply());
        }
        AlertDialog.Builder d=new AlertDialog.Builder(home).setTitle("Corrections and exclusions").setNegativeButton("Close",null);
        if(items.isEmpty())d.setMessage("No saved corrections or exclusions.");
        else{
            String[] labels=items.keySet().toArray(new String[0]);
            d.setItems(labels,(dialog,n)->new AlertDialog.Builder(home).setTitle("Remove this rule?")
                .setMessage(labels[n]).setNegativeButton("Cancel",null)
                .setPositiveButton("Remove",(a,b)->items.get(labels[n]).run()).show());
        }
        d.show();
    }
}
