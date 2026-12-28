package dk.svale.ime;

import android.content.*;
import android.os.PersistableBundle;
import java.util.*;
import java.util.regex.Pattern;
import java.util.function.LongSupplier;

/** Only observe the system clipboard while the active editor allows it. */
final class LocalClipboard implements ClipboardManager.OnPrimaryClipChangedListener {
    private static final long CHIP_MS=30000;
    private static final int LIMIT=15,MAX_CHARS=4096;
    private static final Pattern CODE=Pattern.compile(
        "(?:[0-9][ -]?){4,8}|(?is).*(?:\\botp\\b|one[ -]?time|verification code|security code|"
            +"login code|passcode|password|adgangskode|engangskode|bekræftelseskode|\\b(?:2fa|totp|pin)\\b|"
            +"\\b(?:code|kode)\\b.{0,12}\\d{4,8}\\b|\\b\\d{4,8}\\b.{0,16}\\b(?:code|kode)\\b).*");
    static boolean safe(String value){
        return !value.trim().isEmpty()&&!CODE.matcher(value.trim()).matches();
    }
    private final Keyboard ime;
    // Use the time base of ClipDescription.getTimestamp(), including for dismissals.
    LongSupplier clock=System::currentTimeMillis;
    private ClipboardManager manager;
    private final Deque<String> clips=new ArrayDeque<>();
    private String offer;
    private long dismissed,privateUntil;
    private boolean blocked;
    private final Runnable expire=this::dismiss;
    LocalClipboard(Keyboard ime){this.ime=ime;}

    void start(){
        if(ime.confidential||ime.secret){blocked=true;clear();return;}
        manager=ime.getSystemService(ClipboardManager.class);
        if(manager==null)return;
        try{
            manager.addPrimaryClipChangedListener(this);
            update();
        }catch(SecurityException unavailable){stop();}
    }
    void stop(){
        if(blocked){privateUntil=clock.getAsLong();blocked=false;}
        if(manager!=null){
            manager.removePrimaryClipChangedListener(this);
            manager=null;
        }
        dismiss();
    }
    private boolean eligible(){return manager!=null&&ime.allowsTools();}
    boolean showing(){
        if(offer==null||ime.board.page!=0||!eligible())return false;
        for(String label:ime.captions)if(!label.isEmpty())return false;
        return true;
    }
    String preview(){
        if(!showing()||offer==null)return "";
        String flat=offer.replace('\n',' ').replace('\r',' ').replaceAll("\\s+"," ").trim();
        return flat.length()>48?flat.substring(0,48)+"…":flat;
    }
    void remove(String value){
        if(!eligible())return;
        clips.remove(value);
        if(value.equals(offer)){dismissed=clock.getAsLong();dismiss();}
        refresh();
    }
    private void dismiss(){
        Config.ui.removeCallbacks(expire);
        if(offer!=null){offer=null;ime.board.invalidate();}
    }
    List<String> history(){return eligible()?new ArrayList<>(clips):Collections.emptyList();}
    private SharedPreferences saved(){return ime.getSharedPreferences("clipboardPins",Context.MODE_PRIVATE);}
    Set<String> pins(){
        return eligible()?new TreeSet<>(saved().getStringSet("pinned",Collections.emptySet())):Collections.emptySet();
    }
    void pin(String text,boolean add){
        if(!eligible()||!safe(text))return;
        Set<String> pinned=pins();
        if(add){
            if(!clips.contains(text))return;
            if(pinned.size()>=12){
                android.widget.Toast.makeText(ime,"Unpin an item first",0).show();return;
            }
            pinned.add(text);
        }else pinned.remove(text);
        saved().edit().putStringSet("pinned",pinned).apply();
        refresh();
    }
    void clear(){
        clips.clear();dismissed=clock.getAsLong();dismiss();refresh();
    }
    private void refresh(){
        if(ime.board!=null&&ime.board.utility instanceof EditPanel)((EditPanel)ime.board.utility).render();
    }
    @SuppressWarnings("deprecation")
    private static boolean allowed(ClipDescription description){
        if(description==null||!description.hasMimeType("text/*"))return false;
        PersistableBundle extras=description.getExtras();
        // The literal key also works on older releases when set by the source app.
        String key=ClipDescription.EXTRA_IS_SENSITIVE;
        return extras==null||!extras.containsKey(key)||Boolean.FALSE.equals(extras.get(key));
    }

    private static final class Clip {
        final String text;
        final long time;
        Clip(String text,long time){this.text=text;this.time=time;}
    }
    private boolean readable(ClipDescription description,boolean automatic){
        if(!allowed(description))return false;
        long stamp=description.getTimestamp();
        if(privateUntil!=0&&stamp<=privateUntil)return false;
        if(!automatic)return true;
        // Android may notify us again when classification finishes, even after Clear.
        long age=clock.getAsLong()-stamp;
        return stamp>dismissed&&age>=0&&age<CHIP_MS;
    }
    private Clip read(boolean automatic){
        if(!eligible())return null;
        try{
            // The clipboard may change between the metadata and payload calls.
            if(!readable(manager.getPrimaryClipDescription(),automatic))return null;
            ClipData data=manager.getPrimaryClip();
            if(data==null||!readable(data.getDescription(),automatic)||data.getItemCount()!=1)return null;
            long stamp=data.getDescription().getTimestamp();
            ClipData.Item item=data.getItemAt(0);
            if(item.getUri()!=null||item.getIntent()!=null||item.getText()==null)return null;
            if(automatic&&item.getText().length()>MAX_CHARS)return null;
            String value=item.getText().toString();
            if(!safe(value))return null;
            return new Clip(value,stamp);
        }catch(RuntimeException malformed){return null;}
    }
    @Override public void onPrimaryClipChanged(){if(eligible())update();}
    private void update(){
        dismiss();
        Clip clip=read(true);
        if(clip==null)return;
        long age=Math.max(0,clock.getAsLong()-clip.time);
        clips.remove(clip.text);clips.addFirst(clip.text);
        while(clips.size()>LIMIT)clips.removeLast();
        if(ime.board.down==null||!ime.board.down.code.startsWith("pick")){
            offer=clip.text;
            Config.ui.postDelayed(expire,CHIP_MS-age);
        }
        refresh();ime.board.invalidate();
    }

    void paste(boolean chip){
        if(chip&&!showing())return;
        Clip current=read(false);
        if(current!=null&&(!chip||current.text.equals(offer)))insert(current.text);
        else dismiss();
    }
    void fromHistory(String value){
        if(eligible()&&(clips.contains(value)||pins().contains(value)))insert(value);
    }
    void part(String clip,String value){
        if(eligible()&&(clips.contains(clip)||pins().contains(clip))&&ClipParts.from(clip).contains(value))insert(value);
    }
    private void insert(String value){
        if(ime.insertLiteral(value)){
            dismissed=clock.getAsLong();dismiss();
            ime.bar.history.forget();
            ime.suggestAfterPaste(ime.before());
        }
    }
}
