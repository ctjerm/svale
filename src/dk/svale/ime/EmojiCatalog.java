package dk.svale.ime;

import android.content.Context;
import java.io.*;
import java.util.*;

/** Loaded lazily on the model worker. Contains only public Unicode names and symbols. */
final class EmojiCatalog {
    private static volatile List<Entry> cached;
    static final class Entry {
        final String symbol,name,search;
        final int group;
        Entry(String line){
            String[] parts=line.split("\t",3);
            group=Integer.parseInt(parts[0]);
            symbol=parts[1];name=parts[2];
            search=name.toLowerCase(Locale.ROOT);
        }
    }
    static void open(Context app,java.util.function.Consumer<List<Entry>> callback){
        if(cached!=null){callback.accept(cached);return;}
        Config.worker.execute(()->{
            if(cached==null){
                ArrayList<Entry> list=new ArrayList<>(3800);
                try(BufferedReader in=new BufferedReader(new InputStreamReader(app.getAssets().open("emoji.tsv"),"UTF-8"))){
                    String row;
                    while((row=in.readLine())!=null)list.add(new Entry(row));
                    cached=Collections.unmodifiableList(list);
                }catch(IOException unavailable){Config.ui.post(()->callback.accept(Collections.emptyList()));return;}
            }
            Config.ui.post(()->callback.accept(cached));
        });
    }
}
