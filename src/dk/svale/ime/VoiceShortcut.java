package dk.svale.ime;

import android.os.Build;
import android.view.inputmethod.*;

/** A hand-off to an enabled voice subtype. Svale never opens the microphone. */
final class VoiceShortcut {
    final String id;
    final InputMethodSubtype subtype;
    private VoiceShortcut(String id,InputMethodSubtype subtype){this.id=id;this.subtype=subtype;}

    static VoiceShortcut find(Keyboard ime){
        if(ime.privateField||!ime.prefs.getBoolean("voice",false))return null;
        InputMethodManager manager=ime.getSystemService(InputMethodManager.class);
        if(manager==null)return null;
        try{
            for(InputMethodInfo info:manager.getEnabledInputMethodList()){
                if(ime.getPackageName().equals(info.getPackageName()))continue;
                for(InputMethodSubtype sub:manager.getEnabledInputMethodSubtypeList(info,true))
                    if("voice".equalsIgnoreCase(sub.getMode())&&(Build.VERSION.SDK_INT>=28||info.getSubtypeCount()==1))
                        return new VoiceShortcut(info.getId(),sub);
            }
        }catch(SecurityException|IllegalArgumentException unavailable){return null;}
        return null;
    }
    void open(Keyboard ime){
        if(ime.privateField||!ime.started)return;
        try{
            if(Build.VERSION.SDK_INT>=28)ime.switchInputMethod(id,subtype);
            else ime.switchInputMethod(id);
        }catch(IllegalArgumentException|IllegalStateException|SecurityException changed){
            ime.voice=null;ime.board.refresh();
        }
    }
}
