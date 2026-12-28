package dk.svale.ime;

import android.text.TextUtils;
import java.util.*;

/** Complete words only. Keep the two languages separate for ambiguous spellings. */
final class EmojiHints {
    static String symbol(String text,int mode){
        String word=Engine.prefix(text.trim()).toLowerCase(Locale.ROOT);
        if(mode!=2)switch(word){
            case "birthday":return "🎂";
            case "congrats":case "congratulations":case "party":return "🎉";
            case "thanks":case "thankful":return "🙏";
            case "smile":case "happy":return "😊";
            case "love":case "heart":return "❤️";
            case "kiss":return "😘";
            case "haha":case "lol":case "laughing":return "😂";
            case "sad":return "😢";
            case "hello":case "bye":return "👋";
            case "yes":case "great":return "👍";
            case "fire":return "🔥";
            case "coffee":return "☕";
            case "beer":case "cheers":return "🍻";
            case "cake":return "🍰";
            case "dog":return "🐶";
            case "cat":return "🐱";
            case "sun":case "sunny":return "☀️";
            case "rain":return "🌧️";
            case "christmas":return "🎄";
            case "goodnight":return "🌙";
            case "car":return "🚗";
            case "home":return "🏠";
            case "flight":return "✈️";
            case "football":case "soccer":return "⚽";
            case "money":return "💰";
            case "phone":return "📱";
        }
        if(mode!=1)switch(word){
            case "fødselsdag":case "fødselsdagen":return "🎂";
            case "tillykke":case "fest":return "🎉";
            case "tak":case "takker":return "🙏";
            case "glad":case "smil":return "😊";
            case "kærlighed":case "elsker":case "hjerte":return "❤️";
            case "kys":return "😘";
            case "haha":case "griner":return "😂";
            case "ked":return "😢";
            case "hej":case "farvel":return "👋";
            case "ja":case "fedt":return "👍";
            case "ild":return "🔥";
            case "kaffe":return "☕";
            case "øl":case "skål":return "🍻";
            case "kage":return "🍰";
            case "hund":return "🐶";
            case "kat":return "🐱";
            case "sol":case "solskin":return "☀️";
            case "regn":return "🌧️";
            case "jul":return "🎄";
            case "godnat":return "🌙";
            case "bil":return "🚗";
            case "hjem":return "🏠";
            case "fly":return "✈️";
            case "fodbold":return "⚽";
            case "penge":return "💰";
            case "telefon":return "📱";
        }
        return word.equals("pizza")?"🍕":"";
    }

    static void remember(Keyboard ime,List<String> recent,String symbol){
        if(!ime.allowsTools())return;
        if(recent==null){
            recent=new ArrayList<>();
            String saved=ime.prefs.getString("emojiRecent","");
            if(!saved.isEmpty())Collections.addAll(recent,saved.split(" "));
        }
        recent.remove(symbol);recent.add(0,symbol);
        if(recent.size()>32)recent.remove(32);
        ime.prefs.edit().putString("emojiRecent",TextUtils.join(" ",recent)).apply();
    }
}
