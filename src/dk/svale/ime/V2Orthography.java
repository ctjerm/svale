package dk.svale.ime;

import java.io.*;
import java.util.*;

/** English surface spelling / contraction disambiguator powered by forms.bin + SvaleLM. */
final class V2Orthography {
    private static final Map<String, String> fixed = new HashMap<>();
    static {
        String common = "i'm i've you're you've you'll you'd we've they're they've they'll they'd "
            + "don't doesn't didn't can't won't isn't aren't wasn't weren't hasn't haven't hadn't "
            + "couldn't wouldn't shouldn't mustn't needn't mightn't couldn't've shouldn't've wouldn't've "
            + "could've would've should've must've might've that's that'll what's where's when's why's "
            + "how's it'll she's o'clock";
        for (String word : common.split(" ")) fixed.put(fold(word), word);
    }

    static final class Choice {
        final String word, other;
        final float odds;
        Choice(String word, String other, float odds) {
            this.word = word; this.other = other; this.odds = odds;
        }
        boolean ambiguous() { return other != null; }
    }

    private final Map<String, String> variants = new HashMap<>();
    private final Map<String, Float> weights = new HashMap<>();

    V2Orthography(InputStream in) throws IOException {
        try (DataInputStream d = new DataInputStream(new BufferedInputStream(in))) {
            if (d.readInt() != 0x53564634) throw new IOException("Unknown spelling format");
            int count = d.readInt(), entries = d.readInt();
            if (count < 1 || count > 256 || entries < count || entries > 100000)
                throw new IOException("Bad spelling table size");
            for (int i = 0; i < count; i++) {
                String key = d.readUTF(), value = d.readUTF();
                variants.put(key, value);
            }
            for (int i = 0; i < entries; i++) {
                weights.put(d.readUTF(), d.readFloat());
            }
        }
    }

    static String fold(String name) {
        return name.indexOf('\'') < 0 ? name : name.replace("'", "");
    }

    private static boolean personal(Engine engine, String word) {
        return engine != null && (engine.custom.containsKey(word) || engine.learned.containsKey(word)
            || engine.personalPaths.containsKey("e." + word));
    }

    /** Fast UI-thread contraction choice using lexical bigrams + lock-free 1-token snapshot contrast when available. */
    Choice choose(Engine engine, String name, String left, float neuralContrast) {
        String key = fold(name), marked = variants.get(key);
        if (personal(engine, name) || personal(engine, key)) return new Choice(name, null, 0f);
        if (marked == null) return new Choice(fixed.getOrDefault(key, name), null, 0f);
        if (personal(engine, marked)) return new Choice(name, null, 0f);
        float lexical = weights.get(key) + weights.getOrDefault(key + "<" + (left.isEmpty() ? "^" : left), 0f);
        float odds = Float.isNaN(neuralContrast) ? lexical : (0.85f * neuralContrast + 0.15f * lexical);
        return odds > 0f ? new Choice(marked, key, odds) : new Choice(key, marked, odds);
    }

    float lexicalUpdated(Choice choice, String next) {
        if (!choice.ambiguous()) return choice.odds;
        float delta = weights.getOrDefault(fold(choice.word) + ">" + next, 0f);
        return choice.odds + 1.5f * delta;
    }

    String follow(Choice choice, float revised, float margin) {
        if (!choice.ambiguous() || Math.abs(revised) < margin || (revised > 0f) == (choice.odds > 0f))
            return choice.word;
        return choice.other;
    }
}
