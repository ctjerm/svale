package dk.svale.ime;

import java.io.*;
import java.util.*;
import static java.lang.Math.*;

/** Svale V2/V3 Native SIMD 64-frame Conformer gesture recognizer (SVC1 26-key & SVC2 29-key universal)
 *  with dual CTC heads, hidden-state + dist2 export for PathWordMatcher-Mini, LM-guided trie beam search,
 *  missing-start recovery, and extended spelling search across 10-col English and 11-col Danish layouts. */
final class ConformerStroke implements Closeable {
    static final int K = Motion.K; // 29 for trie compatibility
    static final int BEAM = 160;
    static final int CAP = BEAM * (K + 1);
    private static final float SPELL_FLOOR = 0.0002f;

    private static volatile boolean libLoaded;

    static synchronized void loadSystemLibrary() {
        if (libLoaded) return;
        System.loadLibrary("svale_conformer_v2");
        libLoaded = true;
    }

    static synchronized void loadLibrary(String dllPath) {
        if (libLoaded) return;
        System.load(dllPath);
        libLoaded = true;
    }

    private static native long nativeLoad(String modelPath);
    private static native long nativeLoadFd(int fd, long offset, long length);
    private static native void nativeFree(long handle);
    private static native int nativeSteps(long handle);
    private static native int nativeWidth(long handle);
    private static native int nativeLetters(long handle);
    private static native boolean nativeForward(long handle, float[] path, float[] gOut, float[] sOut);
    private static native boolean nativeForwardWithHidden(
        long handle, float[] path, float[] gOut, float[] sOut, float[] hiddenOut, float[] dist2Out);
    private static native boolean nativeForwardLayout(
        long handle, float[] path, float[] kx, float[] ky,
        float cols, float r1Off, float r2Off, int activeKeys,
        float[] gOut, float[] sOut, float[] hiddenOut, float[] dist2Out);

    private long handle;
    final int T;
    final int W;
    final int letters;
    private final float[] pathBuf;
    private final float[] gLogits;
    private final float[] sLogits;

    // Reusable trie beam scratch buffers
    private final float[] mass = new float[CAP];
    private final float[] letter = new float[CAP];
    private final float[] prio = new float[CAP];
    private final int[] node = new int[CAP];
    private final int[] order = new int[CAP];
    private final int[] front = new int[BEAM];
    private final float[] all = new float[BEAM];
    private final float[] active = new float[BEAM];

    ConformerStroke(String modelPath) throws IOException {
        if (!libLoaded) throw new IllegalStateException("Call loadLibrary() before constructing ConformerStroke");
        long h = nativeLoad(modelPath);
        if (h == 0) throw new IOException("Failed to load SVC model: " + modelPath);
        handle = h;
        T = nativeSteps(handle);
        W = nativeWidth(handle);
        int l = nativeLetters(handle);
        letters = l > 0 ? l : 26;
        if (T <= 0 || W <= 0 || letters > K) {
            nativeFree(handle);
            handle = 0;
            throw new IOException("Invalid SVC dims: T=" + T + " W=" + W + " L=" + letters);
        }
        pathBuf = new float[T * 4];
        gLogits = new float[T * letters];
        sLogits = new float[T * letters];
    }

    ConformerStroke(int fd, long offset, long length) throws IOException {
        loadSystemLibrary();
        long h = nativeLoadFd(fd, offset, length);
        if (h == 0) throw new IOException("Failed to load SVC model from asset fd");
        handle = h;
        T = nativeSteps(handle);
        W = nativeWidth(handle);
        int l = nativeLetters(handle);
        letters = l > 0 ? l : 26;
        if (T <= 0 || W <= 0 || letters > K) {
            nativeFree(handle);
            handle = 0;
            throw new IOException("Invalid SVC dims: T=" + T + " W=" + W + " L=" + letters);
        }
        pathBuf = new float[T * 4];
        gLogits = new float[T * letters];
        sLogits = new float[T * letters];
    }

    @Override
    public void close() {
        if (handle != 0) {
            nativeFree(handle);
            handle = 0;
        }
    }

    static final class Output {
        final int T, W, letters;
        final float[] gEmit;   // T * K (exp(z_g), blank = 1)
        final float[] sEmit;   // T * letters (exp(z_s), blank = 1)
        final float[] hidden;  // T * W (final LayerNorm output for PathWordMatcher-Mini)
        final float[] dist2;   // T * letters (squared distance to active layout keys)
        final float[] path64;  // T * 4 (x, y, elapsed, travel)
        final double gBlank;
        final double sBlank;
        final String greedyKey;
        final String greedySpell;
        final float[] px, py, elapsed, travel;
        final float length;

        Output(int T, int W, int letters, float[] gEmit, float[] sEmit, float[] hidden, float[] dist2, float[] path64,
               double gBlank, double sBlank, String greedyKey, String greedySpell,
               float[] px, float[] py, float[] elapsed, float[] travel, float length) {
            this.T = T;
            this.W = W;
            this.letters = letters;
            this.gEmit = gEmit;
            this.sEmit = sEmit;
            this.hidden = hidden;
            this.dist2 = dist2;
            this.path64 = path64;
            this.gBlank = gBlank;
            this.sBlank = sBlank;
            this.greedyKey = greedyKey;
            this.greedySpell = greedySpell;
            this.px = px;
            this.py = py;
            this.elapsed = elapsed;
            this.travel = travel;
            this.length = length;
        }

        double gestureScore(String w) {
            int[] chars = new int[w.length()];
            int n = 0;
            for (int i = 0; i < w.length(); i++) {
                int k = Engine.LETTERS.indexOf(w.charAt(i));
                if (k >= 0 && k < K && (n == 0 || chars[n - 1] != k)) chars[n++] = k;
            }
            if (n < 2 || n > T) return -1e6;
            double[] tot = new double[n + 1], act = new double[n + 1];
            tot[0] = 1.0;
            for (int t = 0; t < T; t++) {
                int off = t * K;
                for (int j = min(t + 1, n); j >= 1; j--) {
                    act[j] = (act[j] + tot[j - 1]) * gEmit[off + chars[j - 1]];
                    tot[j] += act[j];
                }
            }
            return log(max(1e-110, tot[n])) - gBlank;
        }

        double spellingScore(String w) {
            int[] chars = new int[w.length()];
            int n = 0;
            for (int i = 0; i < w.length(); i++) {
                int k = Engine.LETTERS.indexOf(w.charAt(i));
                if (k >= 0 && k < letters) chars[n++] = k;
            }
            if (n == 0 || n > T) return -1e6;
            double[] blank = new double[n + 1], ch = new double[n + 1];
            blank[0] = 1.0;
            for (int t = 0; t < T; t++) {
                int off = t * letters;
                for (int j = min(t + 1, n); j >= 1; j--) {
                    double prev = (j > 1 && chars[j - 1] == chars[j - 2]) ? blank[j - 1] : (blank[j - 1] + ch[j - 1]);
                    double emit = sEmit[off + chars[j - 1]];
                    double nextCh = (ch[j] + prev) * emit;
                    blank[j] = blank[j] + ch[j];
                    ch[j] = nextCh;
                }
            }
            return log(max(1e-110, blank[n] + ch[n])) - sBlank;
        }
    }

    Output read(float[] xs, float[] ys, long[] times, int n, boolean withHidden) {
        return read(null, xs, ys, times, n, withHidden);
    }

    Output read(Engine.Layout layout, float[] xs, float[] ys, long[] times, int n, boolean withHidden) {
        float[] dist = new float[n];
        float[] z = new float[n];
        for (int i = 1; i < n; i++) dist[i] = dist[i - 1] + Engine.dist(xs[i] - xs[i - 1], ys[i] - ys[i - 1]);
        float length = dist[n - 1];
        float dur = (times != null && n > 1) ? (times[n - 1] - times[0]) : 0f;
        float f = dur > 0 ? 0.32f : 0f;
        for (int i = 1; i < n; i++) {
            z[i] = max(z[i - 1], dist[i] * (1f - f) / max(0.0001f, length)
                + (f == 0f ? 0f : f * (times[i] - times[0]) / dur));
        }
        float[] px = new float[T], py = new float[T], elapsed = new float[T], travel = new float[T];
        int j = 1;
        for (int t = 0; t < T; t++) {
            float u = t / (T - 1f);
            while (j < n - 1 && z[j] < u) j++;
            int j0 = max(0, j - 1), j1 = min(n - 1, j);
            float a = n > 1 ? Motion.clip((u - z[j0]) / max(0.000001f, z[j1] - z[j0]), 0f, 1f) : 0f;
            px[t] = xs[j0] + a * (xs[j1] - xs[j0]);
            py[t] = ys[j0] + a * (ys[j1] - ys[j0]);
            travel[t] = dist[j0] + a * (dist[j1] - dist[j0]);
            elapsed[t] = dur > 0 ? ((times[j0] - times[0]) + a * (times[j1] - times[j0])) : 0f;
            int o = t * 4;
            pathBuf[o] = px[t];
            pathBuf[o + 1] = py[t];
            pathBuf[o + 2] = elapsed[t];
            pathBuf[o + 3] = travel[t];
        }
        float[] hidden = withHidden ? new float[T * W] : null;
        float[] dist2 = withHidden ? new float[T * letters] : null;
        float[] pathCopy = withHidden ? pathBuf.clone() : null;
        boolean ok;
        if (layout != null) {
            float cols = layout.english ? 10.0f : 11.0f;
            float r1Off = layout.english ? 0.5f : 0.0f;
            float r2Off = layout.english ? 1.5f : 2.0f;
            int activeKeys = layout.english ? 26 : min(letters, 29);
            ok = nativeForwardLayout(handle, pathBuf, layout.kx, layout.ky, cols, r1Off, r2Off, activeKeys,
                gLogits, sLogits, hidden, dist2);
        } else {
            ok = withHidden
                ? nativeForwardWithHidden(handle, pathBuf, gLogits, sLogits, hidden, dist2)
                : nativeForward(handle, pathBuf, gLogits, sLogits);
        }
        if (!ok) throw new IllegalStateException("ConformerStroke nativeForward failed");

        int actK = (layout != null && !layout.english) ? min(letters, K) : min(letters, 26);
        float[] gEmit = new float[T * K];
        float[] sEmit = new float[T * letters];
        double gBlank = 0.0, sBlank = 0.0;
        StringBuilder gk = new StringBuilder(), gs = new StringBuilder();
        int lastG = -1, lastS = -1;
        for (int t = 0; t < T; t++) {
            double ga = 1.0, sb = 1.0;
            int bestG = -1, bestS = -1;
            float topG = 1f, topS = 1f;
            int go = t * K, so = t * letters;
            for (int k = 0; k < actK; k++) {
                float gv = (float) exp(Motion.clip(gLogits[so + k], -45f, 15f));
                float sv = (float) exp(Motion.clip(sLogits[so + k], -45f, 15f));
                gEmit[go + k] = gv;
                sEmit[so + k] = sv;
                ga += gv;
                sb += sv;
                if (gv > topG) { topG = gv; bestG = k; }
                if (sv > topS) { topS = sv; bestS = k; }
            }
            if (bestG >= 0 && bestG != lastG) gk.append(Engine.LETTERS.charAt(bestG));
            if (bestS >= 0 && bestS != lastS) gs.append(Engine.LETTERS.charAt(bestS));
            lastG = bestG;
            lastS = bestS;
            gBlank += log(ga);
            sBlank += log(sb);
        }
        return new Output(T, W, letters, gEmit, sEmit, hidden, dist2, pathCopy, gBlank, sBlank,
            gk.toString(), gs.toString(), px, py, elapsed, travel, length);
    }

    private void select(float[] scores, int count) {
        int lo = 0, hi = count - 1;
        while (lo < hi) {
            int i = lo, j = hi;
            float piv = scores[order[(lo + hi) >>> 1]];
            while (i <= j) {
                while (scores[order[i]] > piv) i++;
                while (scores[order[j]] < piv) j--;
                if (i <= j) { int tmp = order[i]; order[i++] = order[j]; order[j--] = tmp; }
            }
            if (BEAM <= j) hi = j;
            else if (BEAM >= i) lo = i;
            else break;
        }
    }

    private int register(Motion.Trie trie, int id, int size) {
        trie.slot[id] = size + 1;
        node[size] = id;
        order[size] = size;
        mass[size] = letter[size] = 0f;
        return size;
    }

    Engine.Picks search(Engine e, Motion.Trie trie, Output out, float[] nodePriority,
                        float credit, int mode, boolean skipFirst) {
        float bonus = (float) exp(credit);
        int mask = mode == 0 ? 3 : mode;
        int used = 0;
        if (skipFirst) {
            for (int c = trie.first[0]; c != 0; c = trie.next[c]) {
                if ((trie.lang[c] & mask) == 0) continue;
                front[used] = c;
                all[used] = 1f;
                active[used] = 0f;
                used++;
            }
        } else {
            used = 1;
            front[0] = 0;
            all[0] = 1f;
            active[0] = 0f;
        }
        for (int t = 0; t < out.T; t++) {
            int count = 0, offset = t * K;
            for (int i = 0; i < used; i++) {
                int id = front[i];
                float total = all[i];
                int idx = trie.slot[id] - 1;
                if (idx < 0) idx = register(trie, id, count++);
                float repeat = active[i] * out.gEmit[offset + trie.key[id]];
                mass[idx] += total + repeat;
                letter[idx] += repeat;
                for (int c = trie.first[id]; c != 0; c = trie.next[c]) {
                    if ((trie.lang[c] & mask) == 0) continue;
                    float value = total * out.gEmit[offset + trie.key[c]] * bonus;
                    if (value < 1e-10f) continue;
                    idx = trie.slot[c] - 1;
                    if (idx < 0) idx = register(trie, c, count++);
                    mass[idx] += value;
                    letter[idx] += value;
                }
            }
            float high = 0f;
            for (int j = 0; j < count; j++) {
                trie.slot[node[j]] = 0;
                if (mass[j] > high) high = mass[j];
            }
            if (high <= 0f) break;
            if (count > BEAM) {
                float[] rankBy = mass;
                if (nodePriority != null) {
                    for (int j = 0; j < count; j++) {
                        float pr = nodePriority[node[j]];
                        prio[j] = pr > 1f ? mass[j] * pr : mass[j];
                    }
                    rankBy = prio;
                }
                select(rankBy, count);
            }
            used = min(BEAM, count);
            for (int j = 0; j < used; j++) {
                int q = order[j];
                front[j] = node[q];
                all[j] = mass[q] / high;
                active[j] = letter[q] / high;
            }
        }
        Engine.Picks result = new Engine.Picks(64);
        for (int i = 0; i < used; i++) {
            int id = trie.terminal[front[i]];
            if (id == 0) continue;
            float lp = (float) log(max(1e-18f, all[i]));
            for (; id != 0; id = trie.wordNext[id]) {
                if ((id < e.builtIn || e.personalize) && e.freq(id, mode) > 0) {
                    result.add(id, credit == 0f ? lp : lp - credit * Motion.letters(e.word[id]));
                }
            }
        }
        return result;
    }

    Engine.Picks recoverGuided(Engine e, Motion.Trie trie, Output out, float[] nodePriority, int limit) {
        return recoverGuided(e, trie, out, nodePriority, 1, limit);
    }

    Engine.Picks recoverGuided(Engine e, Motion.Trie trie, Output out, float[] nodePriority, int mode, int limit) {
        Engine.Picks raw = search(e, trie, out, nodePriority, 2.4f, mode, true);
        Engine.Picks result = new Engine.Picks(limit);
        for (int i = 0; i < raw.size; i++) {
            int id = raw.ids[i];
            String word = e.word[id];
            if (Motion.letters(word) < 2) continue;
            float evidence = raw.scores[i] + Motion.strength(Motion.letters(word));
            float score = evidence + 0.053f * (e.freq(id, mode) - 90);
            result.add(id, score);
        }
        return result;
    }

    private static final class SPath {
        final String text;
        final int last;
        double blank, active;
        SPath(String text) {
            this.text = text;
            last = text.isEmpty() ? -1 : Engine.LETTERS.indexOf(text.charAt(text.length() - 1));
        }
        double mass() { return blank + active; }
    }

    private static void collectSpell(float[] emissions, int T, int stride, int activeL, boolean repeat,
                                     WordIndex index, Set<String> out, int beamWidth) {
        SPath first = new SPath("");
        first.blank = 1.0;
        List<SPath> kept = Collections.singletonList(first);
        Map<String, SPath> next = new LinkedHashMap<>();
        for (int t = 0; t < T; t++) {
            int base = t * stride;
            float peak = 0f;
            for (int j = 0; j < activeL; j++) peak = max(peak, emissions[base + j]);
            if (peak < SPELL_FLOOR) {
                for (SPath p : kept) { p.blank = p.mass(); p.active = 0.0; }
                continue;
            }
            float cutoff = max(1f, peak) * SPELL_FLOOR;
            next.clear();
            for (SPath p : kept) {
                SPath here = next.computeIfAbsent(p.text, SPath::new);
                double total = p.mass();
                here.blank += total;
                if (p.last >= 0 && p.last < activeL) here.active += p.active * emissions[base + p.last];
                if (p.text.length() == 23) continue;
                for (int j = 0; j < activeL; j++) {
                    float a = emissions[base + j];
                    if (a < cutoff) continue;
                    if (j == p.last && (!repeat || p.blank == 0.0)) continue;
                    double from = (j == p.last) ? p.blank : total;
                    if (from * a < 1e-7) continue;
                    String word = p.text + Engine.LETTERS.charAt(j);
                    SPath ext = next.computeIfAbsent(word, SPath::new);
                    ext.active += from * a;
                }
            }
            List<SPath> sorted = new ArrayList<>(next.values());
            sorted.sort((a, b) -> Double.compare(b.mass(), a.mass()));
            kept = sorted.subList(0, min(sorted.size(), beamWidth));
            double best = kept.get(0).mass();
            for (SPath p : kept) { p.blank /= best; p.active /= best; }
        }
        for (SPath p : kept) index.matchKeys(p.text, out);
    }

    static void expandSpellings(Engine e, Set<String> names, Output out, WordIndex lexicon) {
        if (lexicon == null) return;
        Set<String> found = new LinkedHashSet<>(lexicon.alternatives(out.greedySpell));
        collectSpell(out.gEmit, out.T, K, 26, false, lexicon, found, 20);
        collectSpell(out.sEmit, out.T, out.letters, min(26, out.letters), true, lexicon, found, 16);
        found.removeAll(names);
        List<String> builtIn = new ArrayList<>(), extended = new ArrayList<>();
        for (String w : found) {
            if (!SpellingSearch.word(w) || w.length() > 23 || Motion.letters(w) < 2) continue;
            if (e.freq(e.id(w), 1) > 0) builtIn.add(w);
            else if (w.equals(out.greedySpell) || (lexicon.frequency(w) >= 2 && (w.indexOf('-') < 0
                    || (w.length() >= 5 && !(lexicon.frequency(w) < 8 && e.freq(e.id(w.replace("-", "")), 1) >= 70)))))
                extended.add(w);
        }
        Engine.Picks pickIn = new Engine.Picks(8);
        for (int i = 0; i < builtIn.size(); i++) {
            String w = builtIn.get(i);
            float sc = (float) (0.45 * out.gestureScore(w) + 0.55 * out.spellingScore(w)
                + 0.42 * lexicon.frequency(w));
            pickIn.add(i, sc);
        }
        for (int i = 0; i < pickIn.size; i++) names.add(builtIn.get(pickIn.ids[i]));
        Engine.Picks pickExt = new Engine.Picks(6);
        for (int i = 0; i < extended.size(); i++) {
            String w = extended.get(i);
            float sc = (float) (0.45 * out.gestureScore(w) + 0.55 * out.spellingScore(w)
                + 0.42 * lexicon.frequency(w));
            pickExt.add(i, sc);
        }
        for (int i = 0; i < pickExt.size; i++) names.add(extended.get(pickExt.ids[i]));
    }
}
