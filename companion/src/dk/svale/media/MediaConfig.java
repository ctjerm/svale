package dk.svale.media;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;

final class MediaConfig {
    static final String PROVIDER_KLIPY="klipy";
    static final String PROVIDER_GIPHY="giphy";

    static SharedPreferences prefs(Context c){
        return c.getSharedPreferences("media_prefs",Context.MODE_PRIVATE);
    }
    static boolean dark(Context c){
        return (c.getResources().getConfiguration().uiMode&Configuration.UI_MODE_NIGHT_MASK)==Configuration.UI_MODE_NIGHT_YES;
    }
    static String provider(Context c){
        String p=prefs(c).getString("provider",PROVIDER_KLIPY);
        return PROVIDER_GIPHY.equals(p)?PROVIDER_GIPHY:PROVIDER_KLIPY;
    }
    static String providerLabel(String provider){
        return PROVIDER_GIPHY.equals(provider)?"GIPHY":"KLIPY";
    }
    static String apiKey(Context c,String provider){
        return prefs(c).getString("key_"+provider,"").trim();
    }
    static String activeKey(Context c){
        return apiKey(c,provider(c));
    }
    static String rating(Context c){
        String r=prefs(c).getString("rating","pg");
        return "g".equals(r)||"pg-13".equals(r)?r:"pg";
    }
    static boolean ready(Context c){
        return !activeKey(c).isEmpty();
    }
}
