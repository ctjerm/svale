package dk.svale.ime;

import android.os.Bundle;
import android.view.inputmethod.EditorInfo;
import java.util.regex.Pattern;

/** Additional opt-outs used by editors which signal private mode outside inputType. */
final class EditorPrivacy {
    private static final Pattern PRIVATE=Pattern.compile(
        "incognito|private|off[_. -]?the[_. -]?record|sensitive|confidential|password|passcode|"
        +"passphrase|credential|adgangskode|one.?time|verif(y|ication).?code|security.?code|"
        +"no[_. -]?(personal|learn|log|history|suggest)|(?<![a-z])(pin|otp|totp|2fa|cvv|cvc)(?![a-z])",
        Pattern.CASE_INSENSITIVE);
    private static boolean marked(CharSequence s){return s!=null&&PRIVATE.matcher(s).find();}
    @SuppressWarnings("deprecation")
    static boolean optedOut(EditorInfo info){
        if((info.imeOptions&EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING)!=0||marked(info.privateImeOptions)
                ||marked(info.fieldName)||marked(info.hintText)||marked(info.label))return true;
        Bundle b=info.extras;
        if(b==null)return false;
        try{
            for(String key:b.keySet()){
                if(marked(key))return true;
                Object value=b.get(key);
                if(value instanceof CharSequence&&marked((CharSequence)value))return true;
            }
        }catch(RuntimeException malformed){return true;}
        return false;
    }
}
