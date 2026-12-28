package dk.svale.ime;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Only applied to a safe, bounded history item. Never inspect URIs or fetch links. */
final class ClipParts {
    private static final String STREET="(?:street|st|avenue|ave|road|rd|drive|dr|lane|ln|way|square|place|pl|boulevard|blvd)";
    private static final Pattern PART=Pattern.compile(
        "(?:https?://|www\\.)[^\\s<>()\"\\[\\]]{2,512}"+
        "|[\\w.%+-]{1,64}@[\\w.-]{1,128}\\.[a-z]{2,24}\\b"+
        "|\\b\\d{1,5}[a-z]? (?:[\\p{L}.-]{1,32} ){1,5}"+STREET+"\\b"+
        "|\\b[\\p{L}.-]{1,32}(?:vej|gade|plads|allé|stræde|vænget|bakken) \\d{1,4}[a-z]?\\b"+
        "|(?<![\\p{L}\\d])\\+?(?:\\d[ .()-]{0,3}){7,14}\\d(?!\\d)",
        Pattern.CASE_INSENSITIVE|Pattern.UNICODE_CASE);
    static List<String> from(String clip){
        LinkedHashSet<String> parts=new LinkedHashSet<>();
        Matcher matcher=PART.matcher(clip);
        while(parts.size()<8&&matcher.find()){
            String value=matcher.group().replaceFirst("[.,;:!?]+$","");
            if(value.equals(clip.trim())||!LocalClipboard.safe(value))continue;
            parts.add(value);
        }
        return new ArrayList<>(parts);
    }
}
