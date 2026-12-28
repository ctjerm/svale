package dk.svale.ime;

import java.io.*;
import java.util.Arrays;

/** Portable training-only frequency & morphology feature table bundled inside rank.svs2. */
final class V2Prior {
    private final long[] keys;
    private final float[] values;

    V2Prior(DataInputStream d) throws IOException {
        int n = d.readInt();
        if (n < 1 || n > 250000) throw new IOException("Unexpected prior size " + n);
        keys = new long[n];
        values = new float[n];
        for (int i = 0; i < n; i++) {
            keys[i] = d.readLong();
            values[i] = d.readFloat();
            if ((i > 0 && keys[i] <= keys[i - 1]) || !Float.isFinite(values[i]) || values[i] <= 0f) {
                throw new IOException("Invalid frequency table entry at " + i);
            }
        }
    }

    float frequency(String word) {
        long key = 0;
        for (int i = 0; i < word.length(); i++) {
            char ch = word.charAt(i);
            if (ch != '\'') key = key * 1000003L + ch;
        }
        int index = Arrays.binarySearch(keys, key);
        return index < 0 ? 0f : values[index];
    }

    /** Writes the 16 Prior features into f[offset .. offset + 15]. */
    void appendAt(float[] f, int offset, String word, String lead, String previous, float leadFreq) {
        float u = frequency(word);
        int n = word.length(), repeat = 0;
        for (int i = 1; i < n; i++) if (word.charAt(i) == word.charAt(i - 1)) repeat++;
        f[offset] = u;
        f[offset + 1] = Math.min(2f, u);
        f[offset + 2] = u > 1f ? 1f : 0f;
        f[offset + 3] = word.endsWith("s") ? 1f : 0f;
        f[offset + 4] = word.endsWith("ed") ? 1f : 0f;
        f[offset + 5] = word.endsWith("ing") ? 1f : 0f;
        f[offset + 6] = word.endsWith("ly") ? 1f : 0f;
        f[offset + 7] = repeat;
        f[offset + 8] = u - leadFreq;
        f[offset + 9] = word.regionMatches(0, lead, 0, 2) ? 1f : 0f;
        f[offset + 10] = (n >= 2 && lead.length() >= 2 && word.regionMatches(n - 2, lead, lead.length() - 2, 2)) ? 1f : 0f;
        f[offset + 11] = word.equals(previous) ? 1f : 0f;
        f[offset + 12] = (previous.length() > 0 && n > 0 && word.charAt(0) == previous.charAt(0)) ? 1f : 0f;
        f[offset + 13] = (previous.length() > 0 && n > 0 && word.charAt(n - 1) == previous.charAt(previous.length() - 1)) ? 1f : 0f;
        f[offset + 14] = n;
        f[offset + 15] = n - lead.length();
    }
}
