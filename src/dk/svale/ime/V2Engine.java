package dk.svale.ime;

import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import static java.lang.Math.*;

/** Production Android runtime for Svale V3 Flagship Offline AI Engine:
 *  - Universal 29-key EN+DA ConformerStroke-192 (SVC2, native SIMD) + PathWordMatcher-Mini (SVM2, native SIMD)
 *  - KV-cached 18-layer 32k EN+DA Gemma-3-270M (SVLM, native SIMD, zero-copy mmap)
 *  - 2-layer Cross-Candidate Attention SetRanker (SVS2) + V2Orthography (forms.bin)
 *  - Lock-free HeadSnapshot on UI thread for fast insertion, with full 1-word lookahead,
 *    Bayesian multi-word clause review, and parameterless Shannon coherence gating on the background worker. */
final class V2Engine implements Closeable {
    static final int KEEP = 24, NOW_JAVA = 144, PRIOR_W = 16, NOW_TOTAL = NOW_JAVA + PRIOR_W, LATER = 32;
    static final int KBEAM = 8;
    // Frozen calibrated 1-word policy from model_v3/settings.json (V3 universal 29-key + 32k EN+DA Gemma-3 + phone-drift, zero-leakage verified).
    static final float TRUST = 3.0f, EDIT = 1.25f, OPENING_BOOST = 0.25f, PUNCTUATION = 1.0f;
    // Frozen calibrated multi-word Bayesian clause policy (calibrated strictly on cal + practice).
    static final float CLAUSE_BETA = 0.85f, CLAUSE_TAU_RIGHT = 2.5f, CLAUSE_TAU_CLAUSE = 3.0f;
    static final float CLAUSE_TAU_POST = 1.5f, CLAUSE_TAU_ODDS = 1.5f, CLAUSE_MIN_FWD_PT = -6.5f;
    // Calibrated Danish/Bilingual Gemma-3 exact multi-token clause policy (0/10 spoils on negative controls).
    static final float DA_CLAUSE_BETA = 0.85f, DA_TAU_CLAUSE = 3.0f, DA_TAU_POST = 1.8f, DA_TAU_ODDS = 1.5f;
    static final float DA_MAX_GEOM_LOSS = -3.5f, DA_MIN_FWD_PT = -6.5f;
    // Ungrammatical accidental repeat guard (Gemma-3 separates stutters <= -7.0 from legit "no no"/"had had" >= -6.4).
    static final float REPEAT_LM_MAX = -7.0f, REPEAT_PENALTY = 1.8f;
    // Calibrated personalization & retry log-odds adjustments (strictly gated; zero effect when unused).
    static final float RETRY_PENALTY = 14.0f;
    static final float CUSTOM_OOV_UNANIMOUS = 5.8f, CUSTOM_OOV_STRONG = 3.4f, CUSTOM_OOV_DECENT = 1.6f;
    static final float CUSTOM_KNOWN_STRONG = 1.4f, CUSTOM_KNOWN_DECENT = 0.7f;
    static final float SESSION_OOV_CONF_UNANIMOUS = 7.2f, SESSION_OOV_CONF_STRONG = 4.8f, SESSION_OOV_CONF_DECENT = 2.2f;
    static final float SESSION_OOV_TENT_STRONG = 2.6f, SESSION_OOV_TENT_DECENT = 1.1f;

    /** Immutable snapshot published atomically by Config.worker after advancing SvaleLM. */
    static final class HeadSnapshot {
        final String anchor;
        final int mode;
        final float[] prefixLps;
        final float[] priority; // null when boundary / not ready
        final boolean ready;
        final boolean boundary;
        final float peak;
        final int[] topEn;
        final int[] topDa;
        final int[] topBoth;

        HeadSnapshot(String anchor, int mode, float[] prefixLps, float[] priority, boolean ready,
                     boolean boundary, float peak, int[] topEn, int[] topDa, int[] topBoth) {
            this.anchor = anchor;
            this.mode = mode;
            this.prefixLps = prefixLps;
            this.priority = priority;
            this.ready = ready;
            this.boundary = boundary;
            this.peak = peak;
            this.topEn = topEn;
            this.topDa = topDa;
            this.topBoth = topBoth;
        }
    }

    static final class Cand {
        final String text;
        final int id, keys, freq, count, token, firstToken, lastToken, pieces;
        final int confRank, motionRank, fsRank, omittedRank;
        final float gScore, sScore, combScore, mScore, fsG, fsS;
        final float prior, fit, small, firstSmall, lastSmall, shape;
        float lmLogP, lmUnigram, lmOpening, pwmScore;
        int lmToks = 1, pwmRank = -1, lmRank = -1;
        float[] current; // length NOW_TOTAL (160) after initial ranking

        Cand(Engine e, Meaning fastFirst, WordIndex lexicon, String w,
             ConformerStroke.Output out, Engine.Picks confBeam, Engine.Picks mBeam,
             StrokeModel.Result fsRes, Engine.Picks fsBeam, Engine.Picks omitted,
             Motion.Path mPath, double mBlank, Engine.Context ctx,
             V2Engine v2, HeadSnapshot snap, boolean snapActive, boolean isOpener, float[] quick) {
            text = w;
            id = e.id(w);
            keys = Motion.letters(w);
            freq = e.freq(id, 1);
            count = lexicon != null ? lexicon.frequency(w) : 0;
            if (fastFirst != null) {
                token = fastFirst.id(w);
                if (token >= 0) {
                    firstToken = lastToken = token;
                    pieces = 1;
                } else {
                    List<Integer> ids = new ArrayList<>(4);
                    fastFirst.word(ids, w);
                    pieces = ids.size();
                    firstToken = pieces == 0 ? -1 : ids.get(0);
                    lastToken = pieces == 0 ? -1 : ids.get(pieces - 1);
                }
                small = (token < 0 || quick == null) ? 0f : fastFirst.logit(quick, token);
                firstSmall = (firstToken < 0 || quick == null) ? 0f : fastFirst.logit(quick, firstToken);
                lastSmall = (lastToken < 0 || quick == null) ? 0f : fastFirst.logit(quick, lastToken);
            } else {
                token = firstToken = lastToken = -1;
                pieces = 1;
                small = firstSmall = lastSmall = 0f;
            }
            prior = freq > 0 ? e.motion.prior(ctx, id, 1) : -4f;
            fit = id == 0 ? 0f : ctx.fit(id);
            confRank = confBeam.rank(id);
            motionRank = mBeam == null ? -1 : mBeam.rank(id);
            fsRank = fsBeam == null ? -1 : fsBeam.rank(id);
            omittedRank = omitted == null ? -1 : omitted.rank(id);
            gScore = (float) out.gestureScore(w);
            sScore = (float) out.spellingScore(w);
            combScore = 0.45f * gScore + 0.55f * sScore;
            mScore = mPath == null ? -20f : (float) (mPath.score(w) - mBlank);
            fsG = fsRes == null ? -20f : (float) (fsRes.gesture.score(w) - fsRes.gestureBlank);
            fsS = fsRes == null ? -20f : (float) fsRes.score(w);
            float qlp = v2.quickLogP(snap, snapActive, w, isOpener);
            lmUnigram = v2.quickUnigram(w);
            float qop = v2.quickOpeningLogP(w);
            lmOpening = Float.isFinite(qop) ? qop : -12f;
            lmLogP = Float.isFinite(qlp) ? qlp : -13f;
            float lmEv = (snapActive && snap.ready && Float.isFinite(qlp))
                ? max(-4f, min(5f, qlp - 0.55f * lmUnigram + 3.6f)) : 0f;
            float fsPart = fsRes == null ? 0f : 0.16f * (fsG + fsS);
            float mPart = mPath == null ? 0f : 0.12f * (mScore + Motion.strength(keys));
            shape = 0.72f * combScore + fsPart + mPart
                + 0.32f * min(10, count) + (freq > 0 ? 0.55f * prior + 0.015f * freq : -3.5f)
                + 0.90f * lmEv;
        }
    }

    /** Immutable per-swipe state stored for background 1-word lookahead review. */
    static final class SwipeState {
        final String beforeStr;
        final List<String> beforeList;
        final Cand[] cands;
        final V2Orthography.Choice[] forms;
        final String[] bar;
        final String first;
        final int incumbent;
        final int[] rankOrder;
        final float[] initScores;
        final float initialOdds;
        final boolean opener, trusted, uncertain, snapActive;
        final Set<String> retryRejected;
        final Motion.Path rescuePath;
        final float startX, startY, endX, endY;
        final float[] layoutKx, layoutKy;

        SwipeState(String beforeStr, List<String> beforeList, Cand[] cands, V2Orthography.Choice[] forms,
                   String[] bar, String first, int incumbent, int[] rankOrder, float[] initScores, float initialOdds,
                   boolean opener, boolean trusted, boolean uncertain, boolean snapActive, Set<String> retryRejected,
                   Motion.Path rescuePath, float startX, float startY, float endX, float endY,
                   float[] layoutKx, float[] layoutKy) {
            this.beforeStr = beforeStr;
            this.beforeList = beforeList;
            this.cands = cands;
            this.forms = forms;
            this.bar = bar;
            this.first = first;
            this.incumbent = incumbent;
            this.rankOrder = rankOrder;
            this.initScores = initScores;
            this.initialOdds = initialOdds;
            this.opener = opener;
            this.trusted = trusted;
            this.uncertain = uncertain;
            this.snapActive = snapActive;
            this.retryRejected = retryRejected;
            this.rescuePath = rescuePath;
            this.startX = startX;
            this.startY = startY;
            this.endX = endX;
            this.endY = endY;
            this.layoutKx = layoutKx;
            this.layoutKy = layoutKy;
        }

        boolean isRetried() {
            return retryRejected != null && !retryRejected.isEmpty();
        }

        boolean isRejected(String w) {
            if (retryRejected == null || retryRejected.isEmpty() || w == null) return false;
            String lw = w.toLowerCase(Locale.ROOT);
            return retryRejected.contains(lw) || retryRejected.contains(V2Orthography.fold(lw));
        }

        V2Orthography.Choice chosen() {
            return (forms != null && incumbent >= 0 && incumbent < forms.length) ? forms[incumbent] : null;
        }
    }

    /** Synchronous recognition result returned to Keyboard.swipe(). */
    static final class Result {
        final String first;
        final String[] bar;
        final Engine.Picks picks;
        final SwipeState state;

        Result(String first, String[] bar, Engine.Picks picks, SwipeState state) {
            this.first = first;
            this.bar = bar;
            this.picks = picks;
            this.state = state;
        }
    }

    /** Lightweight immutable state for Danish/Bilingual Motion + Gemma-3 clause review & retry protection. */
    static final class MotionState {
        final String[] words;
        final float[] geom;
        final float[] scores;
        final String first;
        final int mode;
        final float initialOdds;
        final Set<String> retryRejected;

        MotionState(String[] words, float[] geom, float[] scores, String first, int mode,
                    float initialOdds, Set<String> retryRejected) {
            this.words = words;
            this.geom = geom;
            this.scores = scores;
            this.first = first;
            this.mode = mode;
            this.initialOdds = initialOdds;
            this.retryRejected = retryRejected;
        }

        boolean isRetried() { return retryRejected != null && !retryRejected.isEmpty(); }
        boolean isRejected(String w) {
            if (retryRejected == null || retryRejected.isEmpty() || w == null) return false;
            String lw = w.toLowerCase(Locale.ROOT);
            return retryRejected.contains(lw) || retryRejected.contains(V2Orthography.fold(lw));
        }
    }

    static final class MotionResult {
        final String first;
        final String[] bar;
        final Engine.Picks picks;
        final MotionState state;

        MotionResult(String first, String[] bar, Engine.Picks picks, MotionState state) {
            this.first = first;
            this.bar = bar;
            this.picks = picks;
            this.state = state;
        }
    }

    /** Background 1-word lookahead decision returned to Keyboard UI thread. */
    static final class ReviewDecision {
        final String replacement; // non-null => apply automatic correction
        final String suggestion;  // optional strong runner-up for SwipeHistory
        final float confidence;
        final float lead;

        ReviewDecision(String replacement, String suggestion, float confidence, float lead) {
            this.replacement = replacement;
            this.suggestion = suggestion;
            this.confidence = confidence;
            this.lead = lead;
        }
    }

    private static final class Vec {
        final float[] values;
        int n;
        Vec(int cap) { values = new float[cap]; }
        void add(double v) { values[n++] = Double.isFinite(v) ? (float) max(-200.0, min(200.0, v)) : 0f; }
        void flag(boolean v) { add(v ? 1.0 : 0.0); }
        void check(int pos) { if (n != pos) throw new AssertionError("Feature offset expected " + pos + " got " + n); }
    }

    // Core models
    private final Engine engine;
    private final ConformerStroke conformer;
    private final PathMatcher matcher;
    private final SvaleLM svlm;
    private final SvaleLM.Session mainSess;
    private final SvaleLM.Session reviewSess;
    private final SetRanker initialRanker;
    private final SetRanker reviewRanker;
    private final V2Prior priorTable;
    private final V2Orthography orthography;
    private final WordIndex lexicon;
    private final Motion.Trie trie;

    // Pre-mapped single-token lookup tables (immutable after construction!)
    private final int[] tokToWordIdEn;
    private final int[] tokToWordIdDa;
    private final int[] tokToWordIdBoth;
    private final int[][] tokTriePaths;
    private final int[][] tokTriePathsDa;
    private final float[] tokLogPrior;
    private final float[] tokLogPriorDa;
    private final float[] openingLps;
    private final int apostropheTokId;
    private final Map<String, Integer> wordSingleSentTok = new HashMap<>(32768);
    private final Map<String, Integer> wordSingleOpenTok = new HashMap<>(32768);
    private final Map<String, Integer> wordSingleSentTokDa = new HashMap<>(16384);
    private final Map<String, Integer> wordSingleOpenTokDa = new HashMap<>(16384);
    private final ConcurrentHashMap<String, int[]> tokInSentCache = new ConcurrentHashMap<>(16384);
    private final ConcurrentHashMap<String, int[]> tokOpenCache = new ConcurrentHashMap<>(8192);

    // Worker-only incremental LM histories & scratch buffers (confined to Config.worker!)
    private final List<String> mainHist = new ArrayList<>(64);
    private final List<String> reviewHist = new ArrayList<>(64);
    private boolean mainHasCkpt = false;
    private boolean mainCapI = true;
    private final int[] brFlat = new int[256];
    private final int[] brOffs = new int[33];
    private final float[] brOut = new float[32];

    // Lock-free atomic snapshot read by UI thread
    private volatile HeadSnapshot snapshot;

    // Dedicated single daemon thread to run Motion.wide + FastStroke concurrently with ConformerStroke!
    private final ExecutorService auxPool = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "svale-v2-aux");
        t.setDaemon(true);
        return t;
    });

    V2Engine(Engine engine, ConformerStroke conformer, PathMatcher matcher, SvaleLM svlm,
             InputStream rankSvs2, InputStream formsBin, InputStream spellingsBin) throws IOException {
        this.engine = engine;
        this.conformer = conformer;
        this.matcher = matcher;
        this.svlm = svlm;
        this.mainSess = svlm.newSession();
        this.reviewSess = svlm.newSession();
        this.trie = new Motion.Trie(engine.motion.trie);

        try (DataInputStream d = new DataInputStream(new BufferedInputStream(rankSvs2, 65536))) {
            if (d.readInt() != 0x53565332) throw new IOException("Expected SVS2 SetRanker");
            this.initialRanker = new SetRanker(d, NOW_TOTAL);
            this.reviewRanker = new SetRanker(d, NOW_TOTAL + LATER);
            this.priorTable = new V2Prior(d);
            if (d.read() != -1) throw new IOException("Trailing bytes after SVS2 ranker");
        }
        this.orthography = formsBin != null ? new V2Orthography(formsBin) : null;
        if (spellingsBin != null) {
            try (DataInputStream d = new DataInputStream(new BufferedInputStream(spellingsBin, 65536))) {
                this.lexicon = new WordIndex(d, true);
            }
        } else {
            this.lexicon = null;
        }

        int V = svlm.vocabSize;
        this.openingLps = mainSess.prefixLps.clone();
        this.tokToWordIdEn = new int[V];
        this.tokToWordIdDa = new int[V];
        this.tokToWordIdBoth = new int[V];
        Arrays.fill(tokToWordIdEn, -1);
        Arrays.fill(tokToWordIdDa, -1);
        Arrays.fill(tokToWordIdBoth, -1);
        this.tokTriePaths = new int[V][];
        this.tokTriePathsDa = new int[V][];
        this.tokLogPrior = new float[V];
        this.tokLogPriorDa = new float[V];
        Arrays.fill(tokLogPrior, -11.5f);
        Arrays.fill(tokLogPriorDa, -11.5f);

        int[] tmp = new int[32];
        for (int id = 1; id < engine.count; id++) {
            String w = engine.word[id];
            if (w == null || w.isEmpty()) continue;
            boolean cust = engine.isCustom(id);
            int frEn = cust ? max(99, engine.en[id] & 255) : (engine.en[id] & 255);
            int frDa = cust ? max(99, engine.da[id] & 255) : (engine.da[id] & 255);
            if (frEn <= 0 && frDa <= 0) continue;
            int ns = svlm.tokenize(" " + lmSurface(w, false), tmp);
            if (ns == 1) {
                int tid = tmp[0];
                if (frEn > 0) {
                    wordSingleSentTok.put(w, tid);
                    int curId = tokToWordIdEn[tid];
                    int curFr = curId < 0 ? -1 : (engine.isCustom(curId) ? max(99, engine.en[curId] & 255) : (engine.en[curId] & 255));
                    if (curId < 0 || (!cust && frEn > curFr)) {
                        tokToWordIdEn[tid] = id;
                        tokLogPrior[tid] = -12.0f + 0.036f * frEn;
                        if (Motion.letters(w) >= 2 && w.indexOf('\'') < 0 && w.indexOf('-') < 0) {
                            tokTriePaths[tid] = trieNodes(trie, w);
                        }
                    }
                }
                if (frDa > 0) {
                    int tidDa = tid;
                    if (w.equals("i")) {
                        int nd = svlm.tokenize(" i", tmp);
                        tidDa = nd == 1 ? tmp[0] : -1;
                    }
                    if (tidDa >= 0) {
                        wordSingleSentTokDa.put(w, tidDa);
                        int curId = tokToWordIdDa[tidDa];
                        int curFr = curId < 0 ? -1 : (engine.isCustom(curId) ? max(99, engine.da[curId] & 255) : (engine.da[curId] & 255));
                        if (curId < 0 || (!cust && frDa > curFr)) {
                            tokToWordIdDa[tidDa] = id;
                            tokLogPriorDa[tidDa] = -12.0f + 0.036f * frDa;
                            if (Motion.letters(w) >= 2 && w.indexOf('\'') < 0 && w.indexOf('-') < 0) {
                                tokTriePathsDa[tidDa] = trieNodes(trie, w);
                            }
                        }
                    }
                }
                int frBoth = max(frEn, frDa);
                int curB = tokToWordIdBoth[tid];
                int curFrB = curB < 0 ? -1 : max(engine.en[curB] & 255, engine.da[curB] & 255);
                if (curB < 0 || (!cust && frBoth > curFrB)) {
                    tokToWordIdBoth[tid] = id;
                }
            }
            if (frEn > 0) {
                int no = svlm.tokenize(lmSurface(w, true), tmp);
                if (no == 1) wordSingleOpenTok.put(w, tmp[0]);
            }
            if (frDa > 0) {
                int noDa = svlm.tokenize(lmSurface(w, true, false), tmp);
                if (noDa == 1) wordSingleOpenTokDa.put(w, tmp[0]);
            }
        }
        int[] apTmp = svlm.tokenize("'");
        this.apostropheTokId = apTmp.length == 1 ? apTmp[0] : -1;
        // Automatically bind built-in *n't contractions whose stem is a single BPE token and whose
        // contraction frequency exceeds the standalone stem (zero hardcoded word lists).
        for (int id = 1; id < engine.builtIn; id++) {
            String cw = engine.word[id];
            if (cw == null || !cw.endsWith("n't") || cw.length() <= 3) continue;
            int frEn = engine.freq(id, 1);
            if (frEn <= 0) continue;
            String stem = cw.substring(0, cw.length() - 2);
            int stemId = engine.id(stem);
            if (stemId > 0 && stemId < engine.builtIn && engine.freq(stemId, 1) >= frEn) continue;
            int ns = svlm.tokenize(" " + stem, tmp);
            if (ns == 1) {
                int tid = tmp[0];
                wordSingleSentTok.put(cw, tid);
                tokToWordIdEn[tid] = id;
                tokToWordIdBoth[tid] = id;
                tokLogPrior[tid] = -12.0f + 0.036f * frEn;
                tokTriePaths[tid] = trieNodes(trie, cw);
            }
            int no = svlm.tokenize(lmSurface(stem, true), tmp);
            if (no == 1) wordSingleOpenTok.put(cw, tmp[0]);
        }
        this.snapshot = new HeadSnapshot("", 1, openingLps, null, false, true, 0f,
            new int[0], new int[0], new int[0]);
    }

    /** Exact Motion.Trie node path matching PrefixGuide.nodes(). */
    private static int[] trieNodes(Motion.Trie trie, String text) {
        int[] path = new int[text.length()];
        int parent = 0, last = -1, used = 0;
        for (int i = 0; i < text.length(); i++) {
            int k = Engine.LETTERS.indexOf(text.charAt(i));
            if (k < 0 || k == last) continue;
            int child = trie.first[parent];
            while (child != 0 && trie.key[child] != k) child = trie.next[child];
            if (child == 0) return new int[0];
            path[used++] = child;
            parent = child;
            last = k;
        }
        return used < 2 ? new int[0] : Arrays.copyOf(path, used);
    }

    /** Map lowercase swipe word to natural LM surface (capitalize sentence opener; capitalize pronoun I only in English). */
    static String lmSurface(String w, boolean isOpener) {
        return lmSurface(w, isOpener, true);
    }

    static String lmSurface(String w, boolean isOpener, boolean capPronounI) {
        if (w == null || w.isEmpty()) return "";
        if (capPronounI) {
            if (w.equals("i")) return "I";
            if (w.startsWith("i'") && w.length() >= 3) return "I" + w.substring(1);
        }
        if (isOpener) {
            char c0 = w.charAt(0);
            if (c0 >= 'a' && c0 <= 'z') return Character.toUpperCase(c0) + w.substring(1);
            if (c0 == 'æ') return "Æ" + w.substring(1);
            if (c0 == 'ø') return "Ø" + w.substring(1);
            if (c0 == 'å') return "Å" + w.substring(1);
        }
        return w;
    }

    private int[] tokensForWord(String w, boolean isOpener) {
        return tokensForWord(w, isOpener, true);
    }

    private int[] tokensForWord(String w, boolean isOpener, boolean capPronounI) {
        if (!capPronounI && w.equals("i")) {
            return svlm.tokenize(isOpener ? "I" : " i");
        }
        if (isOpener) {
            int[] hit = tokOpenCache.get(w);
            if (hit != null) return hit;
            int[] t = svlm.tokenize(lmSurface(w, true, capPronounI));
            if (tokOpenCache.size() < 40000) tokOpenCache.putIfAbsent(w, t);
            return t;
        } else {
            int[] hit = tokInSentCache.get(w);
            if (hit != null) return hit;
            int[] t = svlm.tokenize(" " + lmSurface(w, false, capPronounI));
            if (tokInSentCache.size() < 80000) tokInSentCache.putIfAbsent(w, t);
            return t;
        }
    }

    /** Extract clean lowercase word history from editor text (bounded to current sentence, max 32 words). */
    static List<String> parseHistory(String text) {
        if (text == null || text.isEmpty()) return Collections.emptyList();
        int start = 0;
        for (int i = text.length() - 1; i >= 0; i--) {
            char c = text.charAt(i);
            if (c == '.' || c == '!' || c == '?' || c == '\n' || c == '\r') {
                start = i + 1;
                break;
            }
        }
        // When hitting Android's 128-char text window with no punctuation, skip any half-cut leading fragment.
        if (start == 0 && text.length() >= 128) {
            int sp = text.indexOf(' ');
            if (sp >= 0 && sp + 1 < text.length()) start = sp + 1;
        }
        String tail = text.substring(start).trim();
        if (tail.isEmpty()) return Collections.emptyList();
        List<String> words = new ArrayList<>(16);
        StringBuilder cur = new StringBuilder();
        for (int i = 0; i < tail.length(); i++) {
            char c = tail.charAt(i);
            if (Character.isLetter(c) || c == '\'' || c == '’' || (c == '-' && cur.length() > 0)) {
                cur.append(c == '’' ? '\'' : Character.toLowerCase(c));
            } else if (cur.length() > 0) {
                words.add(cur.toString());
                cur.setLength(0);
            }
        }
        if (cur.length() > 0) words.add(cur.toString());
        if (words.size() > 32) return new ArrayList<>(words.subList(words.size() - 32, words.size()));
        return words;
    }

    static String joinHistory(List<String> words) {
        if (words == null || words.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < words.size(); i++) {
            if (i > 0) sb.append(' ');
            sb.append(words.get(i));
        }
        return sb.toString();
    }

    private void syncSession(SvaleLM.Session sess, List<String> curHist, List<String> target, boolean trackCkpt) {
        syncSession(sess, curHist, target, trackCkpt, true);
    }

    private void syncSession(SvaleLM.Session sess, List<String> curHist, List<String> target, boolean trackCkpt, boolean capPronounI) {
        int tn = target.size();
        int cn = curHist.size();
        if (tn == 0) {
            if (cn > 0) { sess.reset(); curHist.clear(); }
            if (trackCkpt) mainHasCkpt = false;
            return;
        }
        if (cn == tn && curHist.equals(target) && (!trackCkpt || mainCapI == capPronounI)) return;

        // Fast path: extended by 1 word (~3.4 ms)
        if (tn == cn + 1 && (!trackCkpt || mainCapI == capPronounI)) {
            boolean samePrefix = true;
            for (int i = 0; i < cn; i++) {
                if (!curHist.get(i).equals(target.get(i))) { samePrefix = false; break; }
            }
            if (samePrefix) {
                if (trackCkpt) { sess.saveCheckpoint(); mainHasCkpt = true; }
                String nw = target.get(cn);
                int[] toks = tokensForWord(nw, cn == 0, capPronounI);
                sess.advance(toks, toks.length, true);
                curHist.add(nw);
                return;
            }
        }

        // Fast path: last word revised by 1-word lookahead (~0.01 ms checkpoint rewind!)
        if (trackCkpt && mainHasCkpt && mainCapI == capPronounI && cn == tn && cn >= 1) {
            boolean sameBefore = true;
            for (int i = 0; i < cn - 1; i++) {
                if (!curHist.get(i).equals(target.get(i))) { sameBefore = false; break; }
            }
            if (sameBefore && sess.restoreCheckpoint()) {
                String nw = target.get(cn - 1);
                int[] toks = tokensForWord(nw, cn == 1, capPronounI);
                sess.advance(toks, toks.length, true);
                curHist.set(cn - 1, nw);
                return;
            }
        }

        // General path: reset & advance
        sess.reset();
        curHist.clear();
        if (trackCkpt) { mainHasCkpt = false; mainCapI = capPronounI; }
        for (int i = 0; i < tn; i++) {
            if (trackCkpt && i == tn - 1) { sess.saveCheckpoint(); mainHasCkpt = true; }
            String w = target.get(i);
            int[] toks = tokensForWord(w, i == 0, capPronounI);
            sess.advance(toks, toks.length, i == tn - 1);
            curHist.add(w);
        }
    }

    private int[] extractTopK(float[] lps, int[] tokToWord, int mode, int k) {
        int[] ids = new int[k];
        float[] vals = new float[k];
        Arrays.fill(ids, -1);
        Arrays.fill(vals, -1e9f);
        int V = lps.length;
        for (int tid = 0; tid < V; tid++) {
            int wid = tokToWord[tid];
            if (wid < 0 || engine.freq(wid, mode) <= 0) continue;
            float lp = lps[tid];
            if (lp <= vals[k - 1]) continue;
            // Avoid duplicate word IDs
            boolean dup = false;
            for (int j = 0; j < k; j++) if (ids[j] == wid) { dup = true; break; }
            if (dup) continue;
            int slot = k - 1;
            while (slot > 0 && lp > vals[slot - 1]) {
                vals[slot] = vals[slot - 1];
                ids[slot] = ids[slot - 1];
                slot--;
            }
            vals[slot] = lp;
            ids[slot] = wid;
        }
        int used = 0;
        while (used < k && ids[used] >= 0) used++;
        return Arrays.copyOf(ids, used);
    }

    /** Run on Config.worker between swipes/words. Publishes immutable HeadSnapshot atomically. */
    HeadSnapshot prepare(String text) {
        return prepare(text, 1);
    }

    HeadSnapshot prepare(String text, int mode) {
        List<String> history = parseHistory(text);
        String anchor = joinHistory(history);
        boolean capI = mode != 2;
        HeadSnapshot cur = snapshot;
        if (cur != null && cur.mode == mode && anchor.equals(cur.anchor) && mainCapI == capI) return cur;

        syncSession(mainSess, mainHist, history, true, capI);
        if (history.isEmpty()) {
            HeadSnapshot s = new HeadSnapshot("", mode, openingLps, null, false, true, 0f,
                new int[0], new int[0], new int[0]);
            snapshot = s;
            return s;
        }

        float[] lpsCopy = mainSess.prefixLps.clone();
        float[] prio = new float[trie.n];
        float peak = 0f;
        int V = svlm.vocabSize;
        int[] widMap = mode == 2 ? tokToWordIdDa : (mode == 0 ? tokToWordIdBoth : tokToWordIdEn);
        for (int tid = 0; tid < V; tid++) {
            int wid = widMap[tid];
            if (wid < 0 || engine.freq(wid, mode) <= 0) continue;
            float lp = lpsCopy[tid];
            if (lp < -8.8f) continue;
            float p = (float) exp(lp);
            if (p > peak) peak = p;
            int[] path = mode == 2 ? tokTriePathsDa[tid]
                : (mode == 0 ? (tokTriePaths[tid] != null ? tokTriePaths[tid] : tokTriePathsDa[tid]) : tokTriePaths[tid]);
            if (path == null) continue;
            float lpPrior = mode == 2 ? tokLogPriorDa[tid]
                : (mode == 0 ? max(tokLogPrior[tid], tokLogPriorDa[tid]) : tokLogPrior[tid]);
            double lift = max(0.0, lp - lpPrior);
            double bonus = 0.52 * log(1.0 + 900.0 * p) + 0.26 * lift;
            float factor = (float) exp(min(4.0, bonus));
            for (int nd : path) {
                if (factor > prio[nd]) prio[nd] = factor;
            }
        }
        int[] topEn = extractTopK(lpsCopy, tokToWordIdEn, 1, 6);
        int[] topDa = extractTopK(lpsCopy, tokToWordIdDa, 2, 6);
        int[] topBoth = extractTopK(lpsCopy, tokToWordIdBoth, 0, 6);
        HeadSnapshot s = new HeadSnapshot(anchor, mode, lpsCopy, prio, true, false, peak, topEn, topDa, topBoth);
        snapshot = s;
        return s;
    }

    /** Fast cached next-word IDs from SvaleLM if current text matches the published HeadSnapshot. */
    int[] cachedNextWords(String text, int mode) {
        HeadSnapshot s = snapshot;
        if (s == null || !s.ready) return null;
        String anchor = joinHistory(parseHistory(text));
        if (!anchor.equals(s.anchor)) return null;
        return mode == 1 ? s.topEn : mode == 2 ? s.topDa : s.topBoth;
    }

    /** Reset LM state (called on private/password fields or field change). */
    void resetPrivate() {
        snapshot = new HeadSnapshot("", 1, openingLps, null, false, true, 0f,
            new int[0], new int[0], new int[0]);
    }

    /** Warm up native kernels once off the UI thread. */
    void warm() {
        float[] wx = new float[]{4.5f, 5.5f, 6.2f};
        float[] wy = new float[]{1.98f, 1.98f, 1.98f};
        long[] wt = new long[]{0L, 40L, 80L};
        ConformerStroke.Output out = conformer.read(wx, wy, wt, 3, matcher != null);
        if (matcher != null) {
            float[] dummy = new float[2];
            matcher.score(out.hidden, out.dist2, out.path64, new String[]{"the", "and"}, 2, dummy);
        }
        prepare("the");
        resetPrivate();
    }

    // Lock-free helper lookups using snapshot arrays only (100% UI-thread safe!)
    float quickLogP(HeadSnapshot snap, boolean snapActive, String w, boolean isOpener) {
        float[] lps = (snapActive && snap != null) ? snap.prefixLps : openingLps;
        Integer tid = isOpener ? wordSingleOpenTok.get(w) : wordSingleSentTok.get(w);
        if (tid != null) return lps[tid];
        return Float.NaN;
    }

    float quickOpeningLogP(String w) {
        Integer tid = wordSingleOpenTok.get(w);
        return tid != null ? openingLps[tid] : Float.NaN;
    }

    float quickUnigram(String w) {
        Integer tid = wordSingleSentTok.get(w);
        return tid != null ? tokLogPrior[tid] : -12.0f;
    }

    private void scoreSelectedFast(HeadSnapshot snap, boolean snapActive, List<Cand> selected, boolean isOpener) {
        float[] lps = (snapActive && snap != null) ? snap.prefixLps : openingLps;
        for (int i = 0; i < selected.size(); i++) {
            Cand c = selected.get(i);
            Integer tid = isOpener ? wordSingleOpenTok.get(c.text) : wordSingleSentTok.get(c.text);
            if (tid != null) {
                c.lmLogP = lps[tid];
                c.lmToks = 1;
            } else {
                int[] toks = tokensForWord(c.text, isOpener);
                c.lmToks = max(1, toks.length);
                if (toks.length == 0) c.lmLogP = -14f;
                else if (toks.length == 1) c.lmLogP = lps[toks[0]];
                else {
                    int extraToks = 0;
                    for (int j = 1; j < toks.length; j++) if (toks[j] != apostropheTokId) extraToks++;
                    c.lmLogP = lps[toks[0]] - 2.2f * extraToks;
                }
            }
        }
    }

    private static String keySeq(String w) {
        StringBuilder sb = new StringBuilder(w.length());
        char prev = 0;
        for (int i = 0; i < w.length(); i++) {
            char c = w.charAt(i);
            if (c >= 'a' && c <= 'z' && c != prev) { sb.append(c); prev = c; }
        }
        return sb.toString();
    }

    private static double blank40(Motion.Path path) {
        double sum = 0;
        for (int t = 0; t < Motion.T; t++) {
            double mass = 1;
            for (int j = 0; j < Motion.K; j++) mass += path.emit[t * Motion.K + j];
            sum += log(mass);
        }
        return sum;
    }

    private float fastWordLm(HeadSnapshot snap, boolean snapActive, String w, boolean isOpener, boolean capI) {
        float[] lps = (snapActive && snap != null) ? snap.prefixLps : openingLps;
        Integer tid = capI
            ? (isOpener ? wordSingleOpenTok.get(w) : wordSingleSentTok.get(w))
            : (isOpener ? wordSingleOpenTokDa.get(w) : wordSingleSentTokDa.get(w));
        if (tid != null) return lps[tid];
        int[] toks = tokensForWord(w, isOpener, capI);
        if (toks.length == 0) return -14f;
        if (toks.length == 1) return lps[toks[0]];
        int extraToks = 0;
        for (int j = 1; j < toks.length; j++) if (toks[j] != apostropheTokId) extraToks++;
        return lps[toks[0]] - 2.0f * extraToks;
    }

    private static float dist64(Engine.Layout layout, ConformerStroke.Output out, int idx, char ch) {
        int k = Engine.LETTERS.indexOf(Character.toLowerCase(ch));
        return (k < 0 || k >= Motion.K) ? 4f : Engine.dist(out.px[idx] - layout.kx[k], out.py[idx] - layout.ky[k]);
    }

    private static void addEndpoint64(Vec f, Engine.Layout layout, ConformerStroke.Output out, int at, int step, char ch) {
        int k = Engine.LETTERS.indexOf(Character.toLowerCase(ch));
        f.add(dist64(layout, out, at, ch));
        f.add(dist64(layout, out, at + step * 4, ch));
        f.add(dist64(layout, out, at + step * 12, ch));
        f.add(k < 0 || k >= Motion.K ? 0f : out.px[at] - layout.kx[k]);
        f.add(k < 0 || k >= Motion.K ? 0f : out.py[at] - layout.ky[k]);
    }

    private static float orderInv(int i) { return i < 0 ? 0f : 1f / (i + 1); }

    private static float openingBonus(float[] x) {
        return x[40] == 0f ? 0f : (float) min(4.0, log1p(exp(x[42] + 11.37 - x[NOW_JAVA])));
    }

    private static int[] sortOrder(float[] scores) {
        int[] ids = new int[scores.length - 1];
        for (int i = 0; i < ids.length; i++) {
            int slot = i;
            while (slot > 0 && scores[ids[slot - 1]] < scores[i]) {
                ids[slot] = ids[slot - 1];
                slot--;
            }
            ids[slot] = i;
        }
        return ids;
    }

    private static float oddsOf(float[] scores, int best) {
        double other = 0.0;
        for (int j = 0; j < scores.length; j++) {
            if (j != best) other += exp(scores[j] - scores[best]);
        }
        return (float) -log(max(1e-30, other));
    }

    /** Strict cadence detector matching FastHead.RecoveryMode.strict. */
    private static boolean regularContact(long gap, long median) {
        return gap > 0 && median > 0 && abs(gap - median) <= max(4L, median / 2);
    }

    private static final class AuxResult {
        Engine.Picks mBeam;
        Motion.Path mPath;
        double mBlank;
        StrokeModel.Result fsRes;
        Engine.Picks fsBeam;
    }

    /** Expose lexicon for V2Personal OOV classification (read-only). */
    WordIndex lexicon() { return lexicon; }

    /** Synchronous English swipe recognition on UI thread (~7–12 ms on flagship ARM64).
     *  ZERO locks on SvaleLM — reads immutable HeadSnapshot + runs Motion/FastStroke in parallel! */
    Result recognize(Engine.Layout layout, float[] xs, float[] ys, long[] ts, int n,
                     String beforeText, String leftWord, boolean isOpener,
                     NextContext.State priorState, Meaning fastFirst) {
        return recognize(layout, xs, ys, ts, n, beforeText, leftWord, isOpener, priorState, fastFirst, null, 0L);
    }

    Result recognize(Engine.Layout layout, float[] xs, float[] ys, long[] ts, int n,
                     String beforeText, String leftWord, boolean isOpener,
                     NextContext.State priorState, Meaning fastFirst,
                     V2Personal personal, long nowMs) {
        if (n < 2) return null;
        final List<String> beforeList = isOpener ? Collections.emptyList() : parseHistory(beforeText);
        final String beforeAnchor = joinHistory(beforeList);
        final String prevWord = beforeList.isEmpty() ? "" : beforeList.get(beforeList.size() - 1);
        final HeadSnapshot snap = snapshot;
        final boolean snapActive = !isOpener && snap != null && snap.ready && beforeAnchor.equals(snap.anchor);
        final float[] rawPrio = (snapActive && snap.mode != 2) ? snap.priority : null;

        // 1. Kick off Motion.wide + FastStroke on dedicated aux thread while UI thread runs Conformer-192!
        final float[] xc = Arrays.copyOf(xs, n);
        final float[] yc = Arrays.copyOf(ys, n);
        final long[] tc = Arrays.copyOf(ts, n);
        Future<AuxResult> auxFut = auxPool.submit(() -> {
            AuxResult ar = new AuxResult();
            ar.mBeam = engine.motion.wide(layout, xc, yc, tc, n, leftWord);
            ar.mPath = (ar.mBeam != null && ar.mBeam.path != null) ? ar.mBeam.path : new Motion.Path();
            if (ar.mBeam == null || ar.mBeam.path == null) ar.mPath.sample(xc, yc, tc, n);
            ar.mBlank = blank40(ar.mPath);
            if (engine.fastStroke != null) {
                ar.fsRes = engine.fastStroke.read(ar.mPath);
                ar.fsBeam = engine.motion.searchWide(ar.fsRes.gesture, 1);
            }
            return ar;
        });

        // 2. Run native SIMD Conformer-192 + LM-guided trie beam search on current thread
        ConformerStroke.Output out = conformer.read(layout, xs, ys, ts, n, matcher != null);
        Engine.Picks confBeam = conformer.search(engine, trie, out, rawPrio, 2.4f, 1, false);

        // Wait for concurrent Motion.wide + FastStroke (usually already finished!)
        AuxResult aux;
        try {
            aux = auxFut.get();
        } catch (Exception ex) {
            aux = new AuxResult();
            aux.mPath = new Motion.Path();
            aux.mPath.sample(xs, ys, ts, n);
            aux.mBlank = blank40(aux.mPath);
        }

        // Single-letter 'i'/'a' shortcut guard matching V2Replay
        if (("i".equals(out.greedySpell) || "a".equals(out.greedySpell))
                && out.greedySpell.equals(out.greedyKey)
                && (aux.fsRes == null || out.greedySpell.equals(aux.fsRes.word))
                && dist64(layout, out, 0, out.greedySpell.charAt(0)) <= 1.1f) {
            LinkedHashSet<String> keepBar = new LinkedHashSet<>();
            keepBar.add(out.greedySpell);
            for (int i = 0; i < min(3, confBeam.size); i++) keepBar.add(engine.word[confBeam.ids[i]]);
            if (aux.mBeam != null) {
                for (int i = 0; i < min(3, aux.mBeam.size) && keepBar.size() < 4; i++)
                    keepBar.add(engine.word[aux.mBeam.ids[i]]);
            }
            String[] bar = keepBar.toArray(new String[0]);
            return new Result(bar[0], bar, buildPicks(bar, aux.mPath, aux.mBeam), null);
        }

        // 3. Collect unified candidate pool (Conformer + greedy + expanded spellings + Motion + FastStroke + missing-start)
        LinkedHashSet<String> names = new LinkedHashSet<>();
        for (int i = 0; i < confBeam.size; i++) names.add(engine.word[confBeam.ids[i]]);
        if (SpellingSearch.word(out.greedySpell) &&
                (engine.freq(engine.id(out.greedySpell), 1) > 0 || (lexicon != null && lexicon.frequency(out.greedySpell) >= 1))) {
            names.add(out.greedySpell);
        }
        if (SpellingSearch.word(out.greedyKey) && engine.freq(engine.id(out.greedyKey), 1) > 0) {
            names.add(out.greedyKey);
        }
        ConformerStroke.expandSpellings(engine, names, out, lexicon);
        if (aux.mBeam != null) {
            for (int i = 0; i < min(16, aux.mBeam.size); i++) names.add(engine.word[aux.mBeam.ids[i]]);
        }
        if (aux.fsBeam != null) {
            for (int i = 0; i < min(12, aux.fsBeam.size); i++) names.add(engine.word[aux.fsBeam.ids[i]]);
            if (aux.fsRes != null && SpellingSearch.word(aux.fsRes.word) &&
                    (engine.freq(engine.id(aux.fsRes.word), 1) > 0 || (lexicon != null && lexicon.frequency(aux.fsRes.word) >= 2))) {
                names.add(aux.fsRes.word);
            }
        }

        // Strict missing-start contact detector
        float stepDist = 0f, cadence = 0f;
        Engine.Picks omitted = null;
        if (n >= 5) {
            long a = ts[2] - ts[1], b = ts[3] - ts[2], c = ts[4] - ts[3];
            long median = a + b + c - min(a, min(b, c)) - max(a, max(b, c));
            stepDist = Engine.dist(xs[1] - xs[0], ys[1] - ys[0]);
            long gap = ts[1] - ts[0];
            cadence = min(100f, abs(gap - median));
            if (regularContact(gap, median)) {
                Engine.Picks rawOm = conformer.recoverGuided(engine, trie, out, rawPrio, 8);
                Engine.Picks reranked = new Engine.Picks(8);
                for (int i = 0; i < rawOm.size; i++) {
                    int id = rawOm.ids[i];
                    String w = engine.word[id];
                    float qlp = quickLogP(snap, snapActive, w, isOpener);
                    float lmEv = (snapActive && snap.ready && Float.isFinite(qlp))
                        ? max(-4f, min(5f, qlp - 0.55f * quickUnigram(w) + 3.6f)) : 0f;
                    reranked.add(id, rawOm.scores[i] + 0.85f * lmEv);
                }
                omitted = reranked;
                for (int i = 0; i < omitted.size; i++) names.add(engine.word[omitted.ids[i]]);
            }
        }

        // 3b. Inject matching explicit personal words & RAM-only session vocabulary (strictly gated by engine.personalize!)
        final boolean allowPersonal = engine.personalize;
        final Map<String, V2Personal.SessionWord> sessionSnap =
            (allowPersonal && personal != null) ? personal.snapshotSession(nowMs) : Collections.emptyMap();
        final Set<String> rejected =
            (allowPersonal && personal != null) ? personal.activeRejections(beforeText, nowMs) : Collections.emptySet();
        final boolean hasCustom = allowPersonal && !engine.custom.isEmpty();
        final Set<String> personalPool = (hasCustom || !sessionSnap.isEmpty()) ? new HashSet<>(8) : Collections.emptySet();
        final int END = out.T - 1;
        if (hasCustom) {
            for (String cw : engine.custom.keySet()) {
                if (cw.length() < 2 || cw.length() > 23 || Motion.letters(cw) < 2 || !SpellingSearch.word(cw)) continue;
                float sd = dist64(layout, out, 0, cw.charAt(0));
                float ed = dist64(layout, out, END, cw.charAt(cw.length() - 1));
                if (sd <= 1.45f && ed <= 1.45f) {
                    personalPool.add(cw);
                }
            }
        }
        if (!sessionSnap.isEmpty()) {
            for (V2Personal.SessionWord sw : sessionSnap.values()) {
                String w = sw.lower;
                if (w.length() < 2 || w.length() > 23 || Motion.letters(w) < 2 || !SpellingSearch.word(w)) continue;
                float sd = dist64(layout, out, 0, w.charAt(0));
                float ed = dist64(layout, out, END, w.charAt(w.length() - 1));
                if (sd <= 1.45f && ed <= 1.45f) {
                    personalPool.add(w);
                }
            }
        }
        // Only inject custom/OOV words into `names` if their Motion path score is genuinely competitive (avoids perturbing SetRanker self-attention on unrelated swipes!).
        final Set<String> forceShortlist = personalPool.isEmpty() ? Collections.emptySet() : new HashSet<>(4);
        if (!personalPool.isEmpty() && aux.mPath != null) {
            float refM = -1e9f;
            int lim = min(6, confBeam.size);
            for (int i = 0; i < lim; i++) {
                float ms = (float) (aux.mPath.score(engine.word[confBeam.ids[i]]) - aux.mBlank);
                if (ms > refM) refM = ms;
            }
            if (aux.mBeam != null && aux.mBeam.size > 0) {
                float ms = (float) (aux.mPath.score(engine.word[aux.mBeam.ids[0]]) - aux.mBlank);
                if (ms > refM) refM = ms;
            }
            for (String pw : personalPool) {
                boolean isCust = hasCustom && engine.custom.containsKey(pw);
                V2Personal.SessionWord sw = sessionSnap.get(pw);
                boolean needsInject = isCust || (sw != null && sw.oov);
                if (!needsInject) continue;
                float ms = (float) (aux.mPath.score(pw) - aux.mBlank);
                if (ms >= refM - 4.0f) {
                    names.add(pw);
                    forceShortlist.add(pw);
                }
            }
        }

        // 4. Deduplicate & shortlist top-24
        Engine.Context ctx = engine.new Context(leftWord);
        String ncAnchor = NextContext.anchor(beforeText);
        boolean validPrior = priorState != null && !ncAnchor.isEmpty() && ncAnchor.equals(priorState.anchor);
        float[] quick = validPrior ? priorState.h12 : null;
        int depth = beforeList.size();

        Map<String, Cand> byKey = new LinkedHashMap<>();
        for (String w : names) {
            if (w.length() > 23 || Motion.letters(w) < 2 || !SpellingSearch.word(w)) continue;
            boolean inPersonal = !personalPool.isEmpty() && personalPool.contains(w);
            if (!inPersonal && engine.freq(engine.id(w), 1) == 0 && (lexicon == null || lexicon.frequency(w) < 1)) continue;
            Cand c = new Cand(engine, fastFirst, lexicon, w, out, confBeam, aux.mBeam,
                aux.fsRes, aux.fsBeam, omitted, aux.mPath, aux.mBlank, ctx,
                this, snap, snapActive, isOpener, quick);
            String fk = V2Orthography.fold(w);
            Cand prevC = byKey.get(fk);
            if (prevC == null) {
                byKey.put(fk, c);
            } else {
                boolean wIn = c.freq > 0, pIn = prevC.freq > 0;
                boolean wPlain = w.indexOf('\'') < 0, pPlain = prevC.text.indexOf('\'') < 0;
                boolean better;
                if (wIn != pIn) better = wIn;
                else if (c.freq != prevC.freq) better = c.freq > prevC.freq;
                else if (c.count != prevC.count) better = c.count > prevC.count;
                else if (wPlain != pPlain) better = wPlain;
                else better = c.shape > prevC.shape;
                if (better) byKey.put(fk, c);
            }
        }
        if (byKey.isEmpty()) return null;

        List<Cand> allCands = new ArrayList<>(byKey.values());
        allCands.sort((a, b) -> Float.compare(b.shape, a.shape));

        List<Cand> selected = new ArrayList<>(KEEP);
        Cand lead = allCands.get(0);
        selected.add(lead);
        int extCount = lead.freq == 0 ? 1 : 0;
        // Reserve up to 3 top-24 slots ONLY for gesture-matched custom/OOV personal words so SetRanker evaluates them without perturbing unrelated swipes.
        if (!forceShortlist.isEmpty()) {
            int pAdded = 0;
            for (Cand c : allCands) {
                if (selected.size() >= KEEP || pAdded >= 3) break;
                if (c == lead) continue;
                if (forceShortlist.contains(c.text)) {
                    selected.add(c);
                    pAdded++;
                }
            }
        }
        for (Cand c : allCands) {
            if (c == lead || selected.size() >= KEEP || selected.contains(c)) continue;
            if ((c.confRank >= 0 && c.confRank < 6) || c.motionRank == 0 || c.fsRank == 0 || c.omittedRank == 0
                    || c.text.equals(out.greedySpell) || keySeq(c.text).equals(out.greedyKey)
                    || (aux.fsRes != null && c.text.equals(aux.fsRes.word))) {
                if (c.freq == 0) {
                    if (extCount >= 6) continue;
                    extCount++;
                }
                selected.add(c);
            }
        }
        for (Cand c : allCands) {
            if (selected.size() >= KEEP) break;
            if (selected.contains(c)) continue;
            if (c.freq == 0) {
                if (extCount >= 6) continue;
                extCount++;
            }
            selected.add(c);
        }
        for (Cand c : allCands) {
            if (selected.size() >= KEEP) break;
            if (!selected.contains(c)) selected.add(c);
        }

        // 5. Lock-free SvaleLM scoring + PathWordMatcher-Mini cross-attention on all selected (<= 24)
        scoreSelectedFast(snap, snapActive, selected, isOpener);
        int nSel = selected.size();
        if (matcher != null) {
            String[] wArr = new String[nSel];
            float[] pOut = new float[nSel];
            for (int i = 0; i < nSel; i++) wArr[i] = selected.get(i).text;
            matcher.score(layout, out.hidden, out.dist2, out.path64, wArr, nSel, pOut);
            for (int i = 0; i < nSel; i++) selected.get(i).pwmScore = pOut[i];
        }

        // 6. Build exact 160-dim feature matrix matching V2Replay bit-for-bit!
        float maxG = -1e9f, maxS = -1e9f, maxComb = -1e9f, maxM = -1e9f, maxFsG = -1e9f, maxFsS = -1e9f;
        float maxLm = -1e9f, secLm = -1e9f, maxFF = -1e9f, maxPwm = -1e9f, secPwm = -1e9f, maxOpen = -1e9f;
        for (Cand c : selected) {
            maxG = max(maxG, c.gScore); maxS = max(maxS, c.sScore); maxComb = max(maxComb, c.combScore);
            maxM = max(maxM, c.mScore); maxFsG = max(maxFsG, c.fsG); maxFsS = max(maxFsS, c.fsS);
            maxFF = max(maxFF, c.small); maxOpen = max(maxOpen, c.lmOpening);
            if (c.lmLogP > maxLm) { secLm = maxLm; maxLm = c.lmLogP; } else if (c.lmLogP > secLm) secLm = c.lmLogP;
            if (c.pwmScore > maxPwm) { secPwm = maxPwm; maxPwm = c.pwmScore; } else if (c.pwmScore > secPwm) secPwm = c.pwmScore;
        }
        Integer[] idxArr = new Integer[nSel];
        for (int i = 0; i < nSel; i++) idxArr[i] = i;
        Arrays.sort(idxArr, (a, b) -> Float.compare(selected.get(b).pwmScore, selected.get(a).pwmScore));
        for (int r = 0; r < nSel; r++) selected.get(idxArr[r]).pwmRank = r;
        Arrays.sort(idxArr, (a, b) -> Float.compare(selected.get(b).lmLogP, selected.get(a).lmLogP));
        for (int r = 0; r < nSel; r++) selected.get(idxArr[r]).lmRank = r;

        float leadGap = nSel > 1 ? selected.get(0).shape - selected.get(1).shape : 12f;
        float confBeam0 = confBeam.size > 0 ? confBeam.scores[0] : -20f;
        Alignment align = new Alignment(layout, aux.mPath);
        float leadPriorFreq = priorTable.frequency(lead.text);
        float[][] xInit = new float[nSel][];

        for (int i = 0; i < nSel; i++) {
            Cand c = selected.get(i);
            Vec f = new Vec(NOW_TOTAL);
            int wlen = c.text.length();
            // 0..15: Conformer-192 dual CTC
            f.add(c.gScore); f.add(c.gScore - maxG); f.add(c.gScore - lead.gScore); f.add(c.gScore / c.keys);
            f.add(c.sScore); f.add(c.sScore - maxS); f.add(c.sScore - lead.sScore); f.add(c.sScore / wlen);
            f.add(c.combScore); f.add(c.combScore - maxComb); f.add(c.combScore - lead.combScore);
            f.flag(c.text.equals(out.greedySpell));
            f.flag(keySeq(c.text).equals(out.greedyKey));
            f.add(orderInv(c.confRank));
            f.add(c.confRank < 0 ? -18f : confBeam.scores[c.confRank] - confBeam0);
            f.flag(c == lead);
            f.check(16);

            // 16..23: Lexicon & morphology
            f.add(c.freq); f.add(log1p(c.count)); f.add(min(10, c.count));
            f.add(c.keys); f.add(wlen - c.keys);
            f.flag(c.freq == 0); f.flag(c.text.indexOf('-') >= 0);
            f.add(c.keys - lead.keys);
            f.check(24);

            // 24..35: Motion + FastStroke + missing-start recovery
            f.add(c.mScore); f.add(c.mScore - maxM); f.add(c.mScore - lead.mScore);
            f.add(c.mScore + Motion.strength(c.keys));
            f.add(c.fsG); f.add(c.fsG - maxFsG);
            f.add(c.fsS); f.add(c.fsS - maxFsS);
            f.add(orderInv(c.omittedRank));
            f.add(c.omittedRank < 0 ? -14f : max(-14f, omitted.scores[c.omittedRank] - omitted.scores[0]));
            f.flag(omitted != null);
            f.flag(aux.fsRes != null && c.text.equals(aux.fsRes.word));
            f.check(36);

            // 36..49: SvaleLM features
            float lmLift = max(-5f, min(5f, c.lmLogP - c.lmUnigram));
            float lmEv = max(-4f, min(5f, c.lmLogP - 0.55f * c.lmUnigram + 3.6f));
            f.add(c.lmLogP - maxLm);
            f.add(c.lmLogP - lead.lmLogP);
            f.add(orderInv(c.motionRank));
            float mGeomDelta = (c.motionRank < 0 || aux.mBeam == null || aux.mBeam.geometry == null)
                ? -18f : aux.mBeam.geometry[c.motionRank] - aux.mBeam.geometry[0];
            f.add(mGeomDelta);
            f.flag(c.lmToks == 1);                   // [40]
            f.add(c.lmUnigram);                      // [41]
            f.add(c.lmOpening);                      // [42]
            f.add(c.lmOpening - c.lmUnigram);        // [43]
            f.add(c.lmLogP);                         // [44]
            f.add(lmLift);                           // [45]
            f.add(lmEv);                             // [46]
            f.add(snapActive ? snap.peak : 0f);      // [47]
            f.flag(snapActive && snap.ready);        // [48]
            f.flag(isOpener);                        // [49]
            f.check(50);

            // 50..63: Context + optional NextContext
            f.add(c.prior); f.add(c.fit); f.add(engine.lift(ctx.prev, c.id));
            f.add(ctx.prev == 0 ? 0 : engine.freq(ctx.prev, 1));
            f.flag(ctx.prev != 0 && c.id == ctx.prev);
            f.add(stepDist); f.add(cadence); f.add(depth);
            f.add(nSel); f.add(leadGap);
            f.flag(quick != null);
            f.add(c.small); f.add(c.small - maxFF);
            f.add(c.firstSmall);
            f.check(64);

            // 64..83: Path dynamics + exact 64-frame endpoints
            float dur = out.elapsed[END];
            f.add(out.length); f.add(log1p(dur));
            f.add(out.length / (1f + dur) * 100f);
            f.add(out.travel[6]); f.add(out.length - out.travel[END - 6]);
            f.add(out.elapsed[6] / max(1f, dur));
            f.add((dur - out.elapsed[END - 6]) / max(1f, dur));
            f.add(out.length / max(0.1f, Engine.dist(out.px[END] - out.px[0], out.py[END] - out.py[0])));
            f.add(c.keys / (0.1 + out.length));
            f.add(log1p(dur / c.keys));
            addEndpoint64(f, layout, out, 0, 1, c.text.charAt(0));
            addEndpoint64(f, layout, out, END, -1, c.text.charAt(wlen - 1));
            f.check(84);

            // 84..113: Alignment 30 DTW features
            float[] geom = align.features(c.text, c.freq, 0f);
            for (int j = 1; j < geom.length; j++) f.add(geom[j]);
            f.check(114);

            // 114..127: Contrast & deltas
            f.add(c.shape); f.add(c.shape - lead.shape);
            f.add(c.freq - lead.freq); f.add(c.count - lead.count);
            f.add(c.fsS - lead.fsS); f.add(c.fsG - lead.fsG);
            f.flag(SwipeRank.favors(layout, aux.mPath, lead.text, c.text));
            f.flag(SwipeRank.favors(layout, aux.mPath, c.text, lead.text));
            f.add(orderInv(c.fsRank));
            f.flag(snapActive && snap.ready);
            f.add(c.lastSmall);
            f.flag(c.text.charAt(0) == lead.text.charAt(0));
            f.flag(c.text.charAt(wlen - 1) == lead.text.charAt(lead.text.length() - 1));
            f.add(c.mScore - lead.mScore + Motion.strength(c.keys - lead.keys));
            f.check(128);

            // 128..135: PathWordMatcher-Mini cross-attention geometric features
            f.add(c.pwmScore);
            f.add(c.pwmScore - maxPwm);
            f.add(c.pwmScore - lead.pwmScore);
            f.add(orderInv(c.pwmRank));
            f.add(1.0 / (1.0 + exp(-max(-15.0, min(15.0, c.pwmScore)))));
            f.add(c.pwmScore - (c.pwmRank == 0 ? secPwm : maxPwm));
            f.add((c.pwmScore - maxPwm) - (c.combScore - maxComb));
            f.flag(c.pwmRank == 0);
            f.check(136);

            // 136..143: SvaleLM linguistic & joint acoustic-LM features
            f.add(c.lmToks);
            f.add(c.lmLogP / max(1, c.lmToks));
            f.add(c.lmLogP - (c.lmRank == 0 ? secLm : maxLm));
            f.add(exp(max(-20.0, c.lmLogP)));
            f.add(orderInv(c.lmRank));
            f.flag(c.lmRank == 0);
            f.add(c.lmOpening - maxOpen);
            f.add(c.combScore + 0.85f * c.lmLogP);
            f.check(NOW_JAVA);

            // 144..159: V2Prior features
            priorTable.appendAt(f.values, NOW_JAVA, c.text, lead.text, prevWord, leadPriorFreq);
            c.current = f.values;
            xInit[i] = f.values;
        }

        // 7. Run Cross-Candidate Attention SetRanker (0.94 ms!) + V2Orthography
        Cand[] candsArr = selected.toArray(new Cand[0]);
        if (nSel == 1) {
            V2Orthography.Choice ch = chooseFast(candsArr[0].text, prevWord, snap, snapActive, isOpener);
            String[] bar = ch.ambiguous() ? new String[]{ch.word, ch.other} : new String[]{ch.word};
            return new Result(bar[0], bar, buildPicks(bar, aux.mPath, aux.mBeam), null);
        }

        float[] scores = initialRanker.check(xInit);
        if (isOpener) {
            for (int i = 0; i < nSel; i++) scores[i] += OPENING_BOOST * openingBonus(xInit[i]);
        }

        // 7a. LLM-first accidental repeat guard (penalize ungrammatical consecutive identical swipes like "what what",
        //     never touching legitimate repeats like "had had" (-6.1), "that that" (-5.8), "very very" (-6.4), "no no" (-4.4)).
        if (!isOpener && snapActive && snap.ready && !prevWord.isEmpty() && nSel > 1) {
            for (int i = 0; i < nSel; i++) {
                Cand c = candsArr[i];
                if (c.text.equals(prevWord) && c.lmLogP <= REPEAT_LM_MAX
                        && !(hasCustom && engine.custom.containsKey(c.text))) {
                    scores[i] -= REPEAT_PENALTY;
                }
            }
        }

        // 7b. Apply strictly gated personalization & retry suppression (zero-cost no-op when inactive!).
        if (allowPersonal && (!rejected.isEmpty() || !personalPool.isEmpty())) {
            for (int i = 0; i < nSel; i++) {
                Cand c = candsArr[i];
                if (!rejected.isEmpty() && (rejected.contains(c.text) || rejected.contains(V2Orthography.fold(c.text)))) {
                    scores[i] -= RETRY_PENALTY;
                    continue;
                }
                if (personalPool.isEmpty() || !personalPool.contains(c.text)) continue;
                float sDist = dist64(layout, out, 0, c.text.charAt(0));
                float eDist = dist64(layout, out, END, c.text.charAt(c.text.length() - 1));
                boolean isCustom = hasCustom && engine.custom.containsKey(c.text);
                if (isCustom) {
                    if (sDist > 1.50f || eDist > 1.50f) continue;
                    boolean unanimousGeom = matcher != null && c.pwmRank == 0
                        && (c.motionRank == 0 || c.mScore >= maxM - 0.5f);
                    boolean strongGeom = unanimousGeom || c.motionRank == 0 || c.confRank == 0
                        || (matcher != null && c.pwmRank == 0) || c.mScore >= maxM - 0.5f;
                    boolean decentGeom = strongGeom
                        || (c.motionRank >= 0 && c.motionRank <= 2)
                        || (c.confRank >= 0 && c.confRank <= 2)
                        || (matcher != null && c.pwmScore >= maxPwm - 1.5f);
                    if (!decentGeom) continue;
                    boolean oovOrRare = priorTable.frequency(c.text) < 0.5f;
                    scores[i] += oovOrRare
                        ? (unanimousGeom ? CUSTOM_OOV_UNANIMOUS : (strongGeom ? CUSTOM_OOV_STRONG : CUSTOM_OOV_DECENT))
                        : (strongGeom ? CUSTOM_KNOWN_STRONG : CUSTOM_KNOWN_DECENT);
                } else {
                    V2Personal.SessionWord sw = sessionSnap.get(c.text);
                    if (sw == null) continue;
                    float decay = sw.decay(nowMs);
                    if (decay <= 0.05f || sDist > 1.45f || eDist > 1.45f) continue;
                    boolean unanimousGeom = matcher != null && c.pwmRank == 0
                        && (c.motionRank == 0 || c.mScore >= maxM - 0.5f);
                    boolean strongGeom = unanimousGeom || c.motionRank == 0 || c.confRank == 0
                        || (matcher != null && c.pwmRank == 0)
                        || c.mScore >= maxM - 0.5f || c.text.equals(out.greedySpell);
                    boolean decentGeom = strongGeom
                        || (c.motionRank >= 0 && c.motionRank <= 2)
                        || (c.confRank >= 0 && c.confRank <= 2)
                        || (matcher != null && c.pwmScore >= maxPwm - 1.2f)
                        || c.combScore >= maxComb - 3.5f;
                    if (!decentGeom) continue;
                    if (sw.oov) {
                        float base = sw.confirmed
                            ? (unanimousGeom ? SESSION_OOV_CONF_UNANIMOUS : (strongGeom ? SESSION_OOV_CONF_STRONG : SESSION_OOV_CONF_DECENT))
                            : (strongGeom ? SESSION_OOV_TENT_STRONG : SESSION_OOV_TENT_DECENT);
                        scores[i] += base * decay;
                    } else {
                        if (c.combScore < maxComb - 3.0f) continue;
                        float mag = min(1.1f, 0.60f + 0.25f * min(2, sw.uses - 1));
                        scores[i] += (strongGeom ? mag : 0.5f * mag) * decay;
                    }
                }
            }
        }

        int[] order = sortOrder(scores);
        int incumbent = order[0];
        float initialOdds = oddsOf(scores, incumbent);
        boolean uncertain = initialOdds < 0f;

        V2Orthography.Choice[] forms = new V2Orthography.Choice[nSel];
        for (int idx : order) {
            forms[idx] = chooseFast(candsArr[idx].text, prevWord, snap, snapActive, isOpener);
        }
        // Build clean suggestion bar: keep bar[0] (incumbent) 100% untouched, demote ultra-rare out-of-context
        // extended noise (e.g. 'mathe', 'marthe', 'matha' with freq<45 & lm<-14.5) behind plausible words!
        LinkedHashSet<String> barSet = new LinkedHashSet<>();
        V2Orthography.Choice incCh = forms[incumbent];
        barSet.add(incCh.word);
        if (incCh.ambiguous() && barSet.size() < KEEP) barSet.add(incCh.other);
        for (int pass = 0; pass < 2 && barSet.size() < KEEP; pass++) {
            for (int idx : order) {
                if (idx == incumbent || barSet.size() >= KEEP) continue;
                Cand c = candsArr[idx];
                boolean isPersonal = !personalPool.isEmpty() && personalPool.contains(c.text);
                boolean obscureNoise = !isPersonal && c.freq < 45 && (c.lmLogP < -12.5f || c.lmToks > 1);
                if ((pass == 0) == obscureNoise) continue;
                barSet.add(forms[idx].word);
            }
        }
        String[] bar = barSet.toArray(new String[0]);
        String first = bar[0];
        boolean missingContext = !isOpener && !snapActive;
        boolean contextWeird = snapActive && snap.ready && candsArr[incumbent].lmLogP < -12.0f;
        boolean trusted = (rejected.isEmpty() && !missingContext && !contextWeird && initialOdds >= TRUST)
            || LiveReview.protectedWord(engine, first);
        SwipeState state = new SwipeState(beforeAnchor, beforeList, candsArr, forms, bar, first,
            incumbent, order, scores, initialOdds, isOpener, trusted, uncertain, snapActive,
            rejected.isEmpty() ? null : rejected,
            aux.mPath, out.px[0], out.py[0], out.px[END], out.py[END], layout.kx, layout.ky);
        return new Result(first, bar, buildPicks(bar, aux.mPath, aux.mBeam), state);
    }

    private V2Orthography.Choice chooseFast(String text, String left, HeadSnapshot snap,
                                            boolean snapActive, boolean isOpener) {
        if (orthography == null) return new V2Orthography.Choice(text, null, 0f);
        // Fast lock-free contrast when both plain & marked are single-token in SvaleLM, else lexical (refined in review!)
        return orthography.choose(engine, text, left, Float.NaN);
    }

    /** Build Engine.Picks compatible with Keyboard traces, SwipeHistory, CorrectionMemory, and MoreWords. */
    private Engine.Picks buildPicks(String[] bar, Motion.Path mPath, Engine.Picks mBeam) {
        int cap = max(1, min(bar.length, 16));
        Engine.Picks picks = new Engine.Picks(cap);
        picks.path = mPath;
        picks.geometry = new float[cap];
        for (int i = 0; i < bar.length && picks.size < cap; i++) {
            int id = engine.id(bar[i]);
            if (id <= 0 || (id >= engine.builtIn && !engine.personalize)) {
                id = engine.id(V2Orthography.fold(bar[i]));
            }
            if (id > 0 && (id < engine.builtIn || engine.personalize) && picks.rank(id) < 0) {
                int mr = mBeam != null ? mBeam.rank(id) : -1;
                float g = (mr >= 0 && mBeam.geometry != null)
                    ? mBeam.geometry[mr]
                    : (float) (0.5 * (mPath.score(engine.word[id]) + Motion.strength(Motion.letters(engine.word[id]))));
                picks.geometry[picks.size] = g;
                picks.add(id, 100f - i);
            }
        }
        return picks;
    }

    /** Background 1-word lookahead review (runs ONLY on Config.worker!).
     *  Uses batched 8-branch SvaleLM lookahead + bidirectional meaning/reader Cloze +
     *  SetRanker.review + parameterless Shannon coherence gate (PMI >= 0 && fwdB > fwdF). */
    ReviewDecision reviewPrevious(SwipeState prev, String rightWord, Meaning fastFirst, Meaning fastSecond) {
        if (prev == null || prev.cands == null || rightWord == null || rightWord.isEmpty()) return null;
        String right = rightWord.toLowerCase(Locale.ROOT);
        boolean lexical = !prev.trusted;
        V2Orthography.Choice chosen = prev.chosen();
        boolean ambiguous = chosen != null && chosen.ambiguous();
        if (!lexical && !ambiguous) return null;

        String replacement = null;
        String suggestion = null;
        float confidence = 0f, lead = 0f;

        if (lexical) {
            Cand[] cands = prev.cands;
            int nC = cands.length;

            // 1. Optional bidirectional masked Cloze (meaning.bin + reader.bin)
            String[] parts = prev.beforeStr.isEmpty() ? new String[0] : prev.beforeStr.split(" ");
            int nLeft = min(6, parts.length);
            float[] a = null, b = null;
            if (fastFirst != null) {
                String[] query = new String[nLeft + 2];
                if (nLeft > 0) System.arraycopy(parts, parts.length - nLeft, query, 0, nLeft);
                query[nLeft] = "";
                query[nLeft + 1] = right;
                a = fastFirst.masked(query, nLeft);
                b = fastSecond != null ? fastSecond.masked(query, nLeft) : null;
            }
            int nextId = engine.id(right);

            // 2. Batched 8-branch 1-word lookahead through 18-layer SvaleLM!
            float[] jointLm2 = new float[nC];
            float[] fwdLogP = new float[nC];
            scoreFollowingBatch(prev.beforeList, cands, prev.rankOrder, prev.incumbent, prev.snapActive, right, jointLm2, fwdLogP);

            float maxFwd = -1e9f, secFwd = -1e9f, maxJ2 = -1e9f, secJ2 = -1e9f;
            boolean anyFwd = false;
            int bestFwdIdx = -1, bestJ2Idx = -1;
            for (int i = 0; i < nC; i++) {
                if (Float.isFinite(fwdLogP[i])) {
                    anyFwd = true;
                    if (fwdLogP[i] > maxFwd) { secFwd = maxFwd; maxFwd = fwdLogP[i]; bestFwdIdx = i; }
                    else if (fwdLogP[i] > secFwd) secFwd = fwdLogP[i];
                }
                if (Float.isFinite(jointLm2[i])) {
                    if (jointLm2[i] > maxJ2) { secJ2 = maxJ2; maxJ2 = jointLm2[i]; bestJ2Idx = i; }
                    else if (jointLm2[i] > secJ2) secJ2 = jointLm2[i];
                }
            }
            if (a != null || anyFwd) {
                float leadFwd = Float.isFinite(fwdLogP[0]) ? fwdLogP[0] : maxFwd;
                float leadJ2 = Float.isFinite(jointLm2[0]) ? jointLm2[0] : maxJ2;
                Cand leadC = cands[0];
                float maxLmNow = -1e9f;
                for (Cand item : cands) maxLmNow = max(maxLmNow, item.lmLogP);

                float[][] xRev = new float[nC][NOW_TOTAL + LATER];
                float topA = 0f, topB = 0f;
                for (int i = 0; i < nC; i++) {
                    Cand item = cands[i];
                    System.arraycopy(item.current, 0, xRev[i], 0, NOW_TOTAL);
                    Vec r = new Vec(LATER);
                    float la = (item.token < 0 || a == null) ? 0f : fastFirst.logit(a, item.token);
                    float lb = (item.token < 0 || b == null) ? 0f : fastSecond.logit(b, item.token);
                    if (i == 0) { topA = la; topB = lb; }
                    boolean okFwd = Float.isFinite(fwdLogP[i]);
                    float fwd = okFwd ? fwdLogP[i] : (anyFwd ? maxFwd - 6f : 0f);
                    float j2 = okFwd ? jointLm2[i] : (anyFwd ? maxJ2 - 6f : 0f);

                    r.flag(true);                                    // [0]
                    r.flag(false);                                   // [1] deep=false
                    r.add(fwd);                                      // [2]
                    r.add(la); r.add(lb); r.add(0f);                 // [3..5]
                    r.add(item.token >= 0 && leadC.token >= 0 ? la - topA : 0f); // [6]
                    r.add(item.token >= 0 && leadC.token >= 0 ? lb - topB : 0f); // [7]
                    r.add(0f);                                       // [8]
                    r.add(anyFwd ? fwd - maxFwd : 0f);               // [9]
                    r.add(anyFwd ? fwd - leadFwd : 0f);              // [10]
                    r.add(anyFwd ? j2 - leadJ2 : 0f);                // [11]
                    r.flag(okFwd);                                   // [12]
                    r.add(engine.lift(item.id, nextId));             // [13]
                    r.add(engine.freq(nextId, 1));                   // [14]
                    r.add(right.length());                           // [15]
                    r.flag(right.equals(item.text));                 // [16]
                    r.add(nLeft);                                    // [17]
                    r.add((la + lb) * 0.5f - item.small);            // [18]
                    r.add(item.combScore - leadC.combScore);         // [19]
                    r.add(engine.new Context(prev.beforeStr + " " + item.text).fit(nextId)); // [20]
                    r.add((item.firstToken < 0 || a == null) ? 0f : fastFirst.logit(a, item.firstToken)); // [21]
                    r.add((item.firstToken < 0 || b == null) ? 0f : fastSecond.logit(b, item.firstToken)); // [22]
                    r.flag(fastFirst != null && fastFirst.id(right) >= 0); // [23]
                    r.add(j2);                                       // [24]
                    r.add(anyFwd ? j2 - maxJ2 : 0f);                 // [25]
                    r.add(anyFwd ? j2 - (i == bestJ2Idx ? secJ2 : maxJ2) : 0f); // [26]
                    r.add(anyFwd ? fwd - (i == bestFwdIdx ? secFwd : maxFwd) : 0f); // [27]
                    r.flag(anyFwd && i == bestJ2Idx);                // [28]
                    r.flag(anyFwd && i == bestFwdIdx);               // [29]
                    r.add(anyFwd ? (fwd - maxFwd) - (item.lmLogP - maxLmNow) : 0f); // [30]
                    r.add(item.pwmScore + 0.8f * j2);                // [31]
                    r.check(LATER);
                    System.arraycopy(r.values, 0, xRev[i], NOW_TOTAL, LATER);
                }

                float[] scores = reviewRanker.check(xRev);
                if (prev.opener) {
                    for (int i = 0; i < nC; i++) scores[i] += OPENING_BOOST * openingBonus(xRev[i]);
                }
                if (prev.isRetried()) {
                    for (int i = 0; i < nC; i++) {
                        if (prev.isRejected(cands[i].text)) scores[i] -= RETRY_PENALTY;
                    }
                }
                int best = sortOrder(scores)[0];
                confidence = oddsOf(scores, best);
                lead = scores[best] - scores[prev.incumbent];
                String word = prev.forms[best].word;
                if (best != prev.incumbent && !word.equals(prev.first) && !prev.isRejected(word)
                        && !blockedReplacement(engine, prev.first, word)) {
                    float fwdB = xRev[best][NOW_TOTAL + 2];
                    float fwdF = xRev[prev.incumbent][NOW_TOTAL + 2];
                    float pmiB = fwdB - (-12.0f + 0.036f * xRev[best][NOW_TOTAL + 14]);
                    boolean coherent = xRev[best][NOW_TOTAL + 12] > 0.5f && pmiB >= 0.0f && fwdB > fwdF;
                    if (coherent && confidence >= EDIT && lead > 0f && Arrays.asList(prev.bar).contains(word)) {
                        replacement = word;
                    } else if (confidence >= 0.25f && lead > 0.5f) {
                        suggestion = word;
                    }
                }
            }
        }

        // 3. Exact Transformer contraction right-context check (e.g., "its" -> "it's" before "going")
        if (replacement == null && ambiguous && orthography != null && !LiveReview.protectedWord(engine, prev.first)) {
            float jointOdds = rightOdds(prev.beforeList, chosen, right);
            float revised = Float.isFinite(jointOdds) ? jointOdds : orthography.lexicalUpdated(chosen, right);
            String word = orthography.follow(chosen, revised, PUNCTUATION);
            if (!word.equals(prev.first) && abs(revised) > 0f && !LiveReview.protectedWord(engine, word)) {
                replacement = word;
                lead = abs(revised);
                confidence = abs(revised);
            }
        }

        if (replacement == null && suggestion == null) return null;
        return new ReviewDecision(replacement, suggestion, confidence, lead);
    }

    /** Structural polarity-flip guard (zero word lists): block editing an existing negation,
     *  block inserting personal words or bare negations (not/no/never), and block flipping
     *  an affirmative auxiliary into its negation (does->doesn't, can->can't, will->won't). */
    static boolean blockedReplacement(Engine engine, String from, String to) {
        String t = to == null ? "" : to.toLowerCase(Locale.ROOT);
        if (engine.personalize && (engine.custom.containsKey(t) || engine.learned.containsKey(t) || engine.personalPaths.containsKey("e." + t)))
            return true;
        String f = from == null ? "" : from.toLowerCase(Locale.ROOT);
        if (Review.protectedMeaning(f)) return true;
        if (!Review.protectedMeaning(t)) return false;
        if (!t.endsWith("n't")) return true;
        return f.length() >= 2 && (t.startsWith(f) || ("will".equals(f) && "won't".equals(t)));
    }

    /** Pure Bayesian multi-word Gemma-3 clause reconsideration (runs ONLY on Config.worker!).
     *  Re-evaluates an earlier word's saved gesture candidates using up to 4 following words (<= 7 tokens)
     *  with exact equal-length right-clause tokens and multi-word Shannon coherence gating. */
    ReviewDecision reviewClause(SwipeState st, String currentWord, List<String> leftWords, List<String> rightWords) {
        if (st == null || st.cands == null || st.cands.length < 2 || st.initScores == null
                || rightWords == null || rightWords.isEmpty() || currentWord == null || currentWord.isEmpty()) {
            return null;
        }
        if (LiveReview.protectedWord(engine, currentWord)) return null;

        // Build right-clause token sequence (up to 6 tokens across 1..4 following words)
        int[] rBuf = new int[8];
        int rLen = 0, rWords = 0;
        for (int i = 0; i < rightWords.size() && i < 4; i++) {
            String rw = rightWords.get(i);
            if (rw == null || rw.isEmpty()) break;
            int[] rt = tokensForWord(rw.toLowerCase(Locale.ROOT), false);
            if (rt.length == 0) break;
            if (rLen + rt.length > 6 && rWords >= 1) break;
            for (int t : rt) if (rLen < 6) rBuf[rLen++] = t;
            rWords++;
        }
        if (rLen == 0) return null;

        // Select current word + top 5 initialRanker rivals + up to 4 most context-plausible remaining candidates
        // so rare/obscure spellings in slots 1..5 never crowd out plausible words sitting at ranks 6..23!
        int nC = st.cands.length;
        int curIdx = st.incumbent;
        for (int i = 0; i < nC; i++) {
            String fw = st.forms[i] != null ? st.forms[i].word : st.cands[i].text;
            if (fw.equalsIgnoreCase(currentWord)) { curIdx = i; break; }
        }
        String[] candWords = new String[12];
        float[] candInit = new float[12];
        boolean[] picked = new boolean[nC];
        int m = 0;
        candWords[m] = st.forms[curIdx] != null ? st.forms[curIdx].word : st.cands[curIdx].text;
        candInit[m++] = st.initScores[curIdx];
        picked[curIdx] = true;

        if (st.rankOrder != null) {
            for (int idx : st.rankOrder) {
                if (m >= 6) break;
                if (idx >= 0 && idx < nC && !picked[idx]) {
                    picked[idx] = true;
                    candWords[m] = st.forms[idx] != null ? st.forms[idx].word : st.cands[idx].text;
                    candInit[m++] = st.initScores[idx];
                }
            }
        }
        // Add up to 4 remaining candidates with strongest left-context plausibility (lmLogP > -13.5)
        float minInit = st.initScores[curIdx] - 9.0f;
        for (int add = 0; add < 4 && m < 10; add++) {
            int bestLmIdx = -1;
            float bestLm = -13.5f;
            for (int idx = 0; idx < nC; idx++) {
                if (picked[idx] || st.initScores[idx] < minInit) continue;
                float lm = st.cands[idx].lmLogP;
                if (lm > bestLm) { bestLm = lm; bestLmIdx = idx; }
            }
            if (bestLmIdx < 0) break;
            picked[bestLmIdx] = true;
            candWords[m] = st.forms[bestLmIdx] != null ? st.forms[bestLmIdx].word : st.cands[bestLmIdx].text;
            candInit[m++] = st.initScores[bestLmIdx];
        }
        int nOrig = m;

        // Extreme-outlier surprisal rescue: when the inserted word is contextually impossible (lmLogP < -13.5,
        // e.g. "mary's" or "mats" inside "... looks cloudy today ___ we should bring coats") and >=2 right words exist,
        // check up to 2 high-frequency geometrically compatible built-in words even if dropped from the initial beam!
        List<String> left = leftWords == null ? Collections.emptyList() : leftWords;
        boolean isOpen = left.isEmpty();
        syncSession(reviewSess, reviewHist, left, false);
        if (st.cands[curIdx].lmLogP < -13.5f && rightWords.size() >= 2
                && st.rescuePath != null && st.layoutKx != null && st.layoutKy != null && m < 12) {
            Set<String> already = new HashSet<>(m * 2);
            for (int i = 0; i < m; i++) already.add(V2Orthography.fold(candWords[i].toLowerCase(Locale.ROOT)));
            double baseM = st.rescuePath.score(st.cands[curIdx].text);
            float[] prefixLps = reviewSess.prefixLps;
            String bestW1 = null, bestW2 = null;
            float bestSc1 = -1e9f, bestSc2 = -1e9f;
            float bestPd1 = 0f, bestPd2 = 0f;
            for (int a = 0; a < 26; a++) {
                float sdx = st.startX - st.layoutKx[a], sdy = st.startY - st.layoutKy[a];
                if (sdx * sdx + sdy * sdy > 1.25f * 1.25f) continue;
                for (int id = engine.first[a]; id != 0; id = engine.nextLetter[id]) {
                    if (id >= engine.classicCount) continue;
                    int fr = engine.freq(id, 1);
                    if (fr < 85) continue;
                    String w = engine.word[id];
                    int wl = w.length();
                    if (wl < 3 || wl > 14 || !SpellingSearch.word(w)) continue;
                    int ek = Engine.LETTERS.indexOf(w.charAt(wl - 1));
                    if (ek < 0 || ek >= 26) continue;
                    float edx = st.endX - st.layoutKx[ek], edy = st.endY - st.layoutKy[ek];
                    if (edx * edx + edy * edy > 1.80f * 1.80f) continue;
                    String fk = V2Orthography.fold(w);
                    if (already.contains(fk) || st.isRejected(w) || blockedReplacement(engine, currentWord, w)) continue;
                    float pd = (float) (st.rescuePath.score(w) - baseM);
                    if (pd < -8.5f) continue;
                    Integer tid = isOpen ? wordSingleOpenTok.get(w) : wordSingleSentTok.get(w);
                    float qlp = (tid != null && prefixLps != null) ? prefixLps[tid] : -11.5f;
                    float sc = 0.35f * pd + 0.04f * fr + 0.45f * qlp;
                    if (sc > bestSc1) {
                        bestSc2 = bestSc1; bestW2 = bestW1; bestPd2 = bestPd1;
                        bestSc1 = sc; bestW1 = w; bestPd1 = pd;
                    } else if (sc > bestSc2) {
                        bestSc2 = sc; bestW2 = w; bestPd2 = pd;
                    }
                }
            }
            if (bestW1 != null && m < 12) {
                candWords[m] = bestW1;
                candInit[m++] = st.initScores[curIdx] - max(2.5f, min(5.5f, 2.5f + 0.35f * max(0f, -bestPd1)));
            }
            if (bestW2 != null && m < 12) {
                candWords[m] = bestW2;
                candInit[m++] = st.initScores[curIdx] - max(2.5f, min(5.5f, 2.5f + 0.35f * max(0f, -bestPd2)));
            }
        }
        if (m < 2) return null;

        int[][] cToksArr = new int[m][];
        int maxCt = 1;
        for (int i = 0; i < m; i++) {
            int[] ct = tokensForWord(candWords[i], isOpen);
            cToksArr[i] = ct;
            if (ct.length > 0 && ct.length <= 4 && ct.length > maxCt) maxCt = ct.length;
        }
        if (cToksArr[0].length == 0 || cToksArr[0].length > 4) return null;

        // Equal right-clause length across ALL candidates eliminates multi-token truncation bias!
        int commonR = min(rLen, max(1, 8 - maxCt));

        int p = 0;
        brOffs[0] = 0;
        for (int i = 0; i < m; i++) {
            int[] ct = cToksArr[i];
            if (ct.length == 0 || ct.length > 4) brFlat[p++] = 0;
            else for (int t : ct) brFlat[p++] = t;
            brOffs[i + 1] = p;
        }
        for (int i = 0; i < m; i++) {
            int[] ct = cToksArr[i];
            if (ct.length == 0 || ct.length > 4) brFlat[p++] = 0;
            else for (int t : ct) brFlat[p++] = t;
            for (int j = 0; j < commonR; j++) brFlat[p++] = rBuf[j];
            brOffs[m + i + 1] = p;
        }
        reviewSess.scoreBranches(brFlat, brOffs, 2 * m, brOut);

        float[] post = new float[m];
        float[] leftLp = new float[m];
        float[] fwdLp = new float[m];
        int bestI = 0;
        for (int i = 0; i < m; i++) {
            if (cToksArr[i].length == 0 || cToksArr[i].length > 4) {
                leftLp[i] = -99f; fwdLp[i] = -199f; post[i] = -1e9f;
            } else {
                leftLp[i] = brOut[i];
                fwdLp[i] = brOut[m + i] - brOut[i];
                float leftRescueBonus = (i >= nOrig && i > 0) ? max(0f, min(3.5f, 0.35f * (leftLp[i] - leftLp[0]))) : 0f;
                post[i] = candInit[i] + leftRescueBonus + CLAUSE_BETA * fwdLp[i];
                if (post[i] > post[bestI]) bestI = i;
            }
        }
        if (bestI == 0) return null;

        String bestWord = candWords[bestI];
        if (bestWord.equalsIgnoreCase(currentWord) || st.isRejected(bestWord) || blockedReplacement(engine, currentWord, bestWord)) return null;

        float dRight = fwdLp[bestI] - fwdLp[0];
        float dClause = (leftLp[bestI] + fwdLp[bestI]) - (leftLp[0] + fwdLp[0]);
        float dPost = post[bestI] - post[0];
        float fwdPerTok = fwdLp[bestI] / commonR;
        double other = 0.0;
        for (int i = 0; i < m; i++) {
            if (i != bestI && post[i] > -1e8f) other += exp(max(-30.0, min(30.0, post[i] - post[bestI])));
        }
        float postOdds = (float) -log(max(1e-30, other));

        if (bestI >= nOrig) {
            // Ultra-strict Bayesian rescue gate (>8,000x clause likelihood gain) so genuine rare/proper nouns never spoil!
            if (dRight >= 4.0f && dClause >= 9.0f && dPost >= 2.0f && postOdds >= 1.8f && fwdPerTok >= -4.8f) {
                return new ReviewDecision(bestWord, null, postOdds, dPost);
            }
            return null;
        }
        float minFwdPt = dRight >= 4.5f ? -7.2f : CLAUSE_MIN_FWD_PT;
        boolean strongRightShortLeft = left.size() == 1 && dRight >= 4.0f && fwdPerTok >= -3.5f && dClause >= 1.2f;
        float bestClause = leftLp[bestI] + fwdLp[bestI];
        float secondClause = -1e9f;
        for (int i = 0; i < m; i++) {
            if (i != bestI && post[i] > -1e8f) {
                float cl = leftLp[i] + fwdLp[i];
                if (cl > secondClause) secondClause = cl;
            }
        }
        float clauseGap = bestClause - secondClause;
        boolean extremeOutlierFix = leftLp[0] < -14.0f && dClause >= 10.0f && dRight >= 3.0f
                && dPost >= 0.5f && clauseGap >= 3.0f && fwdPerTok >= -4.8f;
        if ((dRight >= CLAUSE_TAU_RIGHT && (dClause >= CLAUSE_TAU_CLAUSE || strongRightShortLeft)
                && dPost >= CLAUSE_TAU_POST && postOdds >= CLAUSE_TAU_ODDS && fwdPerTok >= minFwdPt)
                || extremeOutlierFix) {
            return new ReviewDecision(bestWord, null, postOdds, dPost);
        }
        return null;
    }

    private static float dist40(Engine.Layout layout, Motion.Path path, int idx, char ch) {
        int k = Engine.LETTERS.indexOf(ch);
        return k < 0 ? 4f : Engine.dist(path.x[idx] - layout.kx[k], path.y[idx] - layout.ky[k]);
    }

    /** Danish & Bilingual (mode=2 / mode=0) swipe recognizer.
     *  When Universal 29-key Conformer-192 (SVC2) + PathMatcher (SVM2) are loaded, runs the full
     *  V3 neural acoustic + cross-attention geometric + Gemma-3 32k pipeline on Danish & Bilingual!
     *  Gracefully falls back to legacy Motion when running 26-key V2 models. */
    MotionResult recognizeMotion(Engine.Layout layout, float[] xs, float[] ys, long[] ts, int n,
                                 String beforeText, String leftWord, int mode, boolean refined,
                                 V2Personal personal, long nowMs) {
        if (n < 2) return null;
        if (conformer.letters >= 29) {
            return recognizeUniversal(layout, xs, ys, ts, n, beforeText, leftWord, mode, refined, personal, nowMs);
        }
        Engine.Picks p = engine.motion.predict(layout, xs, ys, ts, n, leftWord, mode, refined);
        if (p == null || p.size == 0) return null;

        int cap = min(p.size, 20);
        List<String> words = new ArrayList<>(cap + 4);
        List<Float> geoms = new ArrayList<>(cap + 4);
        List<Float> scores = new ArrayList<>(cap + 4);
        Set<String> seen = new HashSet<>(cap * 2);
        for (int i = 0; i < cap; i++) {
            String w = engine.word[p.ids[i]];
            if (w == null || w.isEmpty() || !seen.add(w)) continue;
            words.add(w);
            geoms.add(p.geometry != null ? p.geometry[i] : p.scores[i]);
            scores.add(p.scores[i]);
        }
        if (words.isEmpty()) return null;

        final boolean allowPersonal = engine.personalize;
        final Map<String, V2Personal.SessionWord> sessionSnap =
            (allowPersonal && personal != null) ? personal.snapshotSession(mode, nowMs) : Collections.emptyMap();
        final Set<String> rejected =
            (allowPersonal && personal != null) ? personal.activeRejections(beforeText, nowMs) : Collections.emptySet();
        final boolean hasCustom = allowPersonal && !engine.custom.isEmpty();

        // Inject endpoint-matched & path-competitive OOV session words (and any custom words missed by Motion beam)
        if (allowPersonal && p.path != null && (!sessionSnap.isEmpty() || hasCustom)) {
            double blank = blank40(p.path);
            float refG = geoms.get(0);
            float refM = (float) (p.path.score(words.get(0)) - blank);
            int endIdx = Motion.T - 1;
            List<String> extra = new ArrayList<>(4);
            if (hasCustom) {
                for (String cw : engine.custom.keySet()) {
                    if (!seen.contains(cw) && cw.length() >= 2 && cw.length() <= 23 && Motion.letters(cw) >= 2) extra.add(cw);
                }
            }
            for (V2Personal.SessionWord sw : sessionSnap.values()) {
                if (sw.oov && !seen.contains(sw.lower) && sw.lower.length() >= 2 && sw.lower.length() <= 23
                        && Motion.letters(sw.lower) >= 2) {
                    extra.add(sw.lower);
                }
            }
            int added = 0;
            for (String w : extra) {
                if (added >= 3) break;
                float sd = dist40(layout, p.path, 0, w.charAt(0));
                float ed = dist40(layout, p.path, endIdx, w.charAt(w.length() - 1));
                if (sd > 1.45f || ed > 1.45f) continue;
                float ms = (float) (p.path.score(w) - blank);
                if (ms < refM - 4.0f) continue;
                float g = (float) (0.5 * (p.path.score(w) + Motion.strength(Motion.letters(w))));
                seen.add(w);
                words.add(w);
                geoms.add(g);
                scores.add(g - (refG - scores.get(0)) - 1.5f);
                added++;
            }
        }

        int m = words.size();
        float[] gArr = new float[m];
        float[] sArr = new float[m];
        float maxG = -1e9f;
        for (int i = 0; i < m; i++) {
            gArr[i] = geoms.get(i);
            sArr[i] = scores.get(i);
            if (gArr[i] > maxG) maxG = gArr[i];
        }

        // Apply retry suppression & strictly gesture-gated personal/session boosts
        if (allowPersonal && (!rejected.isEmpty() || hasCustom || !sessionSnap.isEmpty())) {
            int endIdx = Motion.T - 1;
            for (int i = 0; i < m; i++) {
                String w = words.get(i);
                if (!rejected.isEmpty() && (rejected.contains(w) || rejected.contains(V2Orthography.fold(w)))) {
                    sArr[i] -= RETRY_PENALTY;
                    continue;
                }
                if (p.path == null) continue;
                float sd = dist40(layout, p.path, 0, w.charAt(0));
                float ed = dist40(layout, p.path, endIdx, w.charAt(w.length() - 1));
                if (sd > 1.45f || ed > 1.45f) continue;
                boolean strongG = gArr[i] >= maxG - 0.5f;
                boolean decentG = gArr[i] >= maxG - 2.0f;
                if (!decentG) continue;
                if (hasCustom && engine.custom.containsKey(w)) {
                    sArr[i] += strongG ? 2.4f : 1.0f;
                } else {
                    V2Personal.SessionWord sw = sessionSnap.get(w);
                    if (sw != null) {
                        float decay = sw.decay(nowMs);
                        if (decay > 0.05f) {
                            if (sw.oov) {
                                sArr[i] += (sw.confirmed ? (strongG ? 3.2f : 1.5f) : (strongG ? 1.8f : 0.8f)) * decay;
                            } else {
                                float mag = min(1.0f, 0.55f + 0.22f * min(2, sw.uses - 1));
                                sArr[i] += (strongG ? mag : 0.5f * mag) * decay;
                            }
                        }
                    }
                }
            }
        }

        // Sort candidates by adjusted scores
        Integer[] order = new Integer[m];
        for (int i = 0; i < m; i++) order[i] = i;
        Arrays.sort(order, (a, b) -> Float.compare(sArr[b], sArr[a]));
        String[] sortedW = new String[m];
        float[] sortedG = new float[m];
        float[] sortedS = new float[m];
        for (int i = 0; i < m; i++) {
            int idx = order[i];
            sortedW[i] = words.get(idx);
            sortedG[i] = gArr[idx];
            sortedS[i] = sArr[idx];
        }
        float odds = m > 1 ? sortedS[0] - sortedS[1] : 6.0f;
        MotionState state = new MotionState(sortedW, sortedG, sortedS, sortedW[0], mode, odds,
            rejected.isEmpty() ? null : rejected);
        return new MotionResult(sortedW[0], sortedW, buildPicks(sortedW, p.path, p), state);
    }

    /** V3 Universal 29-key Conformer-192 + PathWordMatcher-Mini + Gemma-3 32k recognizer for Danish & Bilingual. */
    private MotionResult recognizeUniversal(Engine.Layout layout, float[] xs, float[] ys, long[] ts, int n,
                                            String beforeText, String leftWord, int mode, boolean refined,
                                            V2Personal personal, long nowMs) {
        final List<String> beforeList = parseHistory(beforeText);
        final boolean isOpener = beforeList.isEmpty();
        final String beforeAnchor = joinHistory(beforeList);
        final HeadSnapshot snap = snapshot;
        final boolean snapActive = !isOpener && snap != null && snap.ready && beforeAnchor.equals(snap.anchor);
        final float[] rawPrio = (snapActive && snap.mode == mode) ? snap.priority : null;
        final boolean capI = mode != 2;

        // 1. Run legacy Motion in parallel on aux thread for tie-breaking & Motion.Path history
        final float[] xc = Arrays.copyOf(xs, n);
        final float[] yc = Arrays.copyOf(ys, n);
        final long[] tc = Arrays.copyOf(ts, n);
        Future<Engine.Picks> motFut = auxPool.submit(() -> engine.motion.predict(layout, xc, yc, tc, n, leftWord, mode, refined));

        // 2. Run native SIMD 29-key Universal Conformer-192 + LM-guided trie beam search
        ConformerStroke.Output out = conformer.read(layout, xs, ys, ts, n, matcher != null);
        Engine.Picks confBeam = conformer.search(engine, trie, out, rawPrio, 2.4f, mode, false);

        Engine.Picks mBeam = null;
        try { mBeam = motFut.get(); } catch (Exception ignored) {}
        Motion.Path mPath = (mBeam != null && mBeam.path != null) ? mBeam.path : new Motion.Path();
        if (mBeam == null || mBeam.path == null) mPath.sample(xs, ys, ts, n);
        double mBlank = blank40(mPath);

        // 3. Unified candidate pool: 29-key Conformer beam + greedy + missing-start recovery + Motion beam
        LinkedHashSet<String> pool = new LinkedHashSet<>(48);
        for (int i = 0; i < min(24, confBeam.size); i++) pool.add(engine.word[confBeam.ids[i]]);
        if (out.greedySpell.length() >= 2 && engine.freq(engine.id(out.greedySpell), mode) > 0) pool.add(out.greedySpell);
        if (out.greedyKey.length() >= 2 && engine.freq(engine.id(out.greedyKey), mode) > 0) pool.add(out.greedyKey);
        if (n >= 5) {
            long a = ts[2] - ts[1], b = ts[3] - ts[2], c = ts[4] - ts[3];
            long median = a + b + c - min(a, min(b, c)) - max(a, max(b, c));
            long gap = ts[1] - ts[0];
            if (regularContact(gap, median)) {
                Engine.Picks om = conformer.recoverGuided(engine, trie, out, rawPrio, mode, 8);
                for (int i = 0; i < om.size; i++) pool.add(engine.word[om.ids[i]]);
            }
        }
        if (mBeam != null) {
            for (int i = 0; i < min(12, mBeam.size); i++) pool.add(engine.word[mBeam.ids[i]]);
        }

        // 3b. Personal words & RAM-only session vocabulary (strictly gesture-gated & privacy-isolated!)
        final boolean allowPersonal = engine.personalize;
        final Map<String, V2Personal.SessionWord> sessionSnap =
            (allowPersonal && personal != null) ? personal.snapshotSession(mode, nowMs) : Collections.emptyMap();
        final Set<String> rejected =
            (allowPersonal && personal != null) ? personal.activeRejections(beforeText, nowMs) : Collections.emptySet();
        final boolean hasCustom = allowPersonal && !engine.custom.isEmpty();
        final int END = out.T - 1;
        if (allowPersonal && (hasCustom || !sessionSnap.isEmpty())) {
            float refM = -1e9f;
            int lim = min(4, confBeam.size);
            for (int i = 0; i < lim; i++) {
                float ms = (float) (mPath.score(engine.word[confBeam.ids[i]]) - mBlank);
                if (ms > refM) refM = ms;
            }
            List<String> extra = new ArrayList<>(4);
            if (hasCustom) {
                for (String cw : engine.custom.keySet()) {
                    if (!pool.contains(cw) && cw.length() >= 2 && cw.length() <= 23 && Motion.letters(cw) >= 2) extra.add(cw);
                }
            }
            for (V2Personal.SessionWord sw : sessionSnap.values()) {
                if (sw.oov && !pool.contains(sw.lower) && sw.lower.length() >= 2 && sw.lower.length() <= 23
                        && Motion.letters(sw.lower) >= 2) {
                    extra.add(sw.lower);
                }
            }
            int added = 0;
            for (String w : extra) {
                if (added >= 3) break;
                float sd = dist64(layout, out, 0, w.charAt(0));
                float ed = dist64(layout, out, END, w.charAt(w.length() - 1));
                if (sd > 1.45f || ed > 1.45f) continue;
                float ms = (float) (mPath.score(w) - mBlank);
                if (ms < refM - 4.0f) continue;
                pool.add(w);
                added++;
            }
        }

        if (pool.isEmpty()) return null;

        // 4. Pre-rank to top 20 by Conformer acoustic + prior so PathWordMatcher scores the best rivals
        Engine.Context ctx = engine.new Context(leftWord);
        List<String> allWords = new ArrayList<>(pool);
        float[] preSc = new float[allWords.size()];
        float[] gSc = new float[allWords.size()];
        float[] sSc = new float[allWords.size()];
        float[] mSc = new float[allWords.size()];
        float[] prSc = new float[allWords.size()];
        for (int i = 0; i < allWords.size(); i++) {
            String w = allWords.get(i);
            int wid = engine.id(w);
            int fr = engine.freq(wid, mode);
            gSc[i] = (float) out.gestureScore(w);
            sSc[i] = (float) out.spellingScore(w);
            mSc[i] = (float) (mPath.score(w) - mBlank);
            prSc[i] = fr > 0 ? engine.motion.prior(ctx, wid, mode) : -3.5f;
            float comb = 0.45f * gSc[i] + 0.55f * sSc[i];
            boolean isPers = allowPersonal && ((hasCustom && engine.custom.containsKey(w)) || sessionSnap.containsKey(w));
            preSc[i] = comb + 0.35f * prSc[i] + (isPers ? 2.5f : 0f);
        }
        Integer[] preOrd = new Integer[allWords.size()];
        for (int i = 0; i < preOrd.length; i++) preOrd[i] = i;
        Arrays.sort(preOrd, (a, b) -> Float.compare(preSc[b], preSc[a]));

        int m = min(20, allWords.size());
        String[] cWords = new String[m];
        float[] cG = new float[m], cS = new float[m], cM = new float[m], cPr = new float[m];
        for (int i = 0; i < m; i++) {
            int idx = preOrd[i];
            cWords[i] = allWords.get(idx);
            cG[i] = gSc[idx];
            cS[i] = sSc[idx];
            cM[i] = mSc[idx];
            cPr[i] = prSc[idx];
        }

        // 5. Score all m <= 20 candidates with Universal 29-key PathWordMatcher-Mini (zero freq bias!)
        float[] pwm = new float[m];
        if (matcher != null && matcher.letters >= 29) {
            matcher.score(layout, out.hidden, out.dist2, out.path64, cWords, m, pwm);
        }

        // 6. Fuse pure neural geometry + Gemma-3 V3 32k left context + Engine prior + personalization
        float[] gArr = new float[m];
        float[] sArr = new float[m];
        float maxG = -1e9f;
        for (int i = 0; i < m; i++) {
            float comb = 0.45f * cG[i] + 0.55f * cS[i];
            int keys = Motion.letters(cWords[i]);
            gArr[i] = 0.55f * comb + 0.85f * pwm[i] + 0.08f * (cM[i] + Motion.strength(keys));
            if (gArr[i] > maxG) maxG = gArr[i];
            float lmLp = fastWordLm(snap, snapActive, cWords[i], isOpener, capI);
            float lmTerm = (snapActive && snap.ready) ? (0.48f * lmLp) : (0.14f * lmLp);
            sArr[i] = gArr[i] + 0.52f * cPr[i] + lmTerm;
        }

        // 6b. Apply retry suppression & strictly gesture-gated personal/session boosts
        if (allowPersonal && (!rejected.isEmpty() || hasCustom || !sessionSnap.isEmpty())) {
            for (int i = 0; i < m; i++) {
                String w = cWords[i];
                if (!rejected.isEmpty() && (rejected.contains(w) || rejected.contains(V2Orthography.fold(w)))) {
                    sArr[i] -= RETRY_PENALTY;
                    continue;
                }
                float sd = dist64(layout, out, 0, w.charAt(0));
                float ed = dist64(layout, out, END, w.charAt(w.length() - 1));
                if (sd > 1.45f || ed > 1.45f) continue;
                boolean strongG = gArr[i] >= maxG - 1.2f;
                boolean decentG = gArr[i] >= maxG - 3.5f;
                if (!decentG) continue;
                if (hasCustom && engine.custom.containsKey(w)) {
                    sArr[i] += strongG ? 2.8f : 1.2f;
                } else {
                    V2Personal.SessionWord sw = sessionSnap.get(w);
                    if (sw != null) {
                        float decay = sw.decay(nowMs);
                        if (decay > 0.05f) {
                            if (sw.oov) {
                                sArr[i] += (sw.confirmed ? (strongG ? 3.8f : 1.8f) : (strongG ? 2.2f : 1.0f)) * decay;
                            } else {
                                float mag = min(1.2f, 0.60f + 0.25f * min(2, sw.uses - 1));
                                sArr[i] += (strongG ? mag : 0.5f * mag) * decay;
                            }
                        }
                    }
                }
            }
        }

        Integer[] ord = new Integer[m];
        for (int i = 0; i < m; i++) ord[i] = i;
        Arrays.sort(ord, (a, b) -> Float.compare(sArr[b], sArr[a]));
        String[] sortedW = new String[m];
        float[] sortedG = new float[m];
        float[] sortedS = new float[m];
        for (int i = 0; i < m; i++) {
            int idx = ord[i];
            sortedW[i] = cWords[idx];
            sortedG[i] = gArr[idx];
            sortedS[i] = sArr[idx];
        }
        float odds = m > 1 ? sortedS[0] - sortedS[1] : 6.0f;
        MotionState state = new MotionState(sortedW, sortedG, sortedS, sortedW[0], mode, odds,
            rejected.isEmpty() ? null : rejected);
        return new MotionResult(sortedW[0], sortedW, buildPicks(sortedW, mPath, mBeam), state);
    }

    /** Exact multi-token Gemma-3 Bayesian clause review for Danish & Bilingual swipes (runs ONLY on Config.worker!).
     *  Scores top Motion candidates using full multi-token left + equal-length right tokens (zero multi-token bias). */
    ReviewDecision reviewMotionClause(MotionState st, String currentWord, List<String> leftWords, List<String> rightWords) {
        if (st == null || st.words == null || st.words.length < 2 || rightWords == null || rightWords.isEmpty()
                || currentWord == null || currentWord.isEmpty()) {
            return null;
        }
        if (LiveReview.protectedWord(engine, currentWord)) return null;

        boolean capI = st.mode != 2;
        int[] rBuf = new int[8];
        int rLen = 0, rWords = 0;
        for (int i = 0; i < rightWords.size() && i < 4; i++) {
            String rw = rightWords.get(i);
            if (rw == null || rw.isEmpty()) break;
            int[] rt = tokensForWord(rw.toLowerCase(Locale.ROOT), false, capI);
            if (rt.length == 0) break;
            if (rLen + rt.length > 6 && rWords >= 1) break;
            for (int t : rt) if (rLen < 6) rBuf[rLen++] = t;
            rWords++;
        }
        if (rLen == 0) return null;

        int curIdx = 0;
        for (int i = 0; i < st.words.length; i++) {
            if (st.words[i].equalsIgnoreCase(currentWord)) { curIdx = i; break; }
        }
        int m = min(8, st.words.length);
        int[] pick = new int[m];
        int k = 0;
        pick[k++] = curIdx;
        for (int i = 0; i < st.words.length && k < m; i++) {
            if (i != curIdx) pick[k++] = i;
        }
        if (k < 2) return null;

        List<String> left = leftWords == null ? Collections.emptyList() : leftWords;
        boolean isOpen = left.isEmpty();
        int[][] cToksArr = new int[k][];
        int maxCt = 1;
        for (int i = 0; i < k; i++) {
            int[] ct = tokensForWord(st.words[pick[i]], isOpen, capI);
            cToksArr[i] = ct;
            if (ct.length > 0 && ct.length <= 6 && ct.length > maxCt) maxCt = ct.length;
        }
        if (cToksArr[0].length == 0 || cToksArr[0].length > 6) return null;

        int commonR = min(rLen, max(1, 10 - maxCt));
        // Always reset reviewSess when capI could differ from English review sessions
        reviewSess.reset();
        reviewHist.clear();
        syncSession(reviewSess, reviewHist, left, false, capI);

        int p = 0;
        brOffs[0] = 0;
        for (int i = 0; i < k; i++) {
            int[] ct = cToksArr[i];
            if (ct.length == 0 || ct.length > 6) brFlat[p++] = 0;
            else for (int t : ct) brFlat[p++] = t;
            brOffs[i + 1] = p;
        }
        for (int i = 0; i < k; i++) {
            int[] ct = cToksArr[i];
            if (ct.length == 0 || ct.length > 6) brFlat[p++] = 0;
            else for (int t : ct) brFlat[p++] = t;
            for (int j = 0; j < commonR; j++) brFlat[p++] = rBuf[j];
            brOffs[k + i + 1] = p;
        }
        reviewSess.scoreBranches(brFlat, brOffs, 2 * k, brOut);

        float[] leftLp = new float[k];
        float[] fwdLp = new float[k];
        float[] post = new float[k];
        float baseGeom = st.geom[pick[0]];
        float gScale = (conformer.letters >= 29) ? 0.50f : 1.0f;
        float maxGeomLoss = (conformer.letters >= 29) ? -4.2f : DA_MAX_GEOM_LOSS;
        int bestI = 0;
        for (int i = 0; i < k; i++) {
            float gDiff = (st.geom[pick[i]] - baseGeom) * gScale;
            if (cToksArr[i].length == 0 || cToksArr[i].length > 6 || (i > 0 && gDiff < maxGeomLoss)
                    || (i > 0 && st.isRejected(st.words[pick[i]]))) {
                leftLp[i] = -99f; fwdLp[i] = -199f; post[i] = -1e9f;
            } else {
                leftLp[i] = brOut[i];
                fwdLp[i] = brOut[k + i] - brOut[i];
                post[i] = gDiff + DA_CLAUSE_BETA * (leftLp[i] + fwdLp[i]);
                if (post[i] > post[bestI]) bestI = i;
            }
        }
        if (bestI == 0) return null;

        String bestWord = st.words[pick[bestI]];
        if (bestWord.equalsIgnoreCase(currentWord) || st.isRejected(bestWord)
                || blockedReplacement(engine, currentWord, bestWord)) {
            return null;
        }
        float dRight = fwdLp[bestI] - fwdLp[0];
        float dClause = (leftLp[bestI] + fwdLp[bestI]) - (leftLp[0] + fwdLp[0]);
        float dPost = post[bestI] - post[0];
        float fwdPerTok = fwdLp[bestI] / commonR;
        double other = 0.0;
        for (int i = 0; i < k; i++) {
            if (i != bestI && post[i] > -1e8f) other += exp(max(-30.0, min(30.0, post[i] - post[bestI])));
        }
        float postOdds = (float) -log(max(1e-30, other));
        if (dRight >= 0.0f && dClause >= DA_TAU_CLAUSE && dPost >= DA_TAU_POST
                && postOdds >= DA_TAU_ODDS && fwdPerTok >= DA_MIN_FWD_PT) {
            return new ReviewDecision(bestWord, null, postOdds, dPost);
        }
        if (dClause >= 2.0f && dPost >= 0.8f && fwdPerTok >= -6.5f) {
            return new ReviewDecision(null, bestWord, postOdds, dPost);
        }
        return null;
    }

    private void scoreFollowingBatch(List<String> beforeList, Cand[] cands, int[] rankOrder, int incumbent,
                                     boolean snapActive, String right,
                                     float[] outJoint, float[] outFwd) {
        Arrays.fill(outJoint, Float.NaN);
        Arrays.fill(outFwd, Float.NaN);
        int k = min(KBEAM, min(cands.length, 16));
        if (k <= 0) return;

        syncSession(reviewSess, reviewHist, beforeList, false);
        boolean isOpen = beforeList.isEmpty();
        int[] rToks = tokensForWord(right, false);
        if (rToks.length == 0) return;
        int rTok0 = rToks[0];

        float maxComb = -1e9f;
        for (int i = 0; i < cands.length; i++) if (cands[i].combScore > maxComb) maxComb = cands[i].combScore;

        // Visit top initialRanker candidates (bar order) first, then fill up to KBEAM from shape order.
        int[] visit = new int[min(cands.length, 16)];
        int vn = 0;
        boolean[] seen = new boolean[cands.length];
        if (rankOrder != null) {
            for (int r = 0; r < rankOrder.length && vn < k; r++) {
                int idx = rankOrder[r];
                if (idx >= 0 && idx < cands.length && !seen[idx]) { seen[idx] = true; visit[vn++] = idx; }
            }
        }
        for (int i = 0; i < cands.length && vn < k; i++) {
            if (!seen[i]) { seen[i] = true; visit[vn++] = i; }
        }
        if (incumbent >= 0 && incumbent < cands.length && !seen[incumbent] && vn < visit.length) {
            visit[vn++] = incumbent;
        }

        int flatPos = 0;
        brOffs[0] = 0;
        int validK = 0;
        int[] mapIdx = new int[16];
        int[] cTok0 = new int[16];
        int[] cTokLen = new int[16];
        for (int vi = 0; vi < vn; vi++) {
            int i = visit[vi];
            if (vi >= 4 && i != incumbent && cands[i].combScore < maxComb - 8.5f) continue;
            int[] cToks = tokensForWord(cands[i].text, isOpen);
            if (cToks.length == 0 || cToks.length > 3) continue;
            if (flatPos + cToks.length + 1 > brFlat.length) break;
            for (int t : cToks) brFlat[flatPos++] = t;
            brFlat[flatPos++] = rTok0;
            brOffs[validK + 1] = flatPos;
            cTok0[validK] = cToks[0];
            cTokLen[validK] = cToks.length;
            mapIdx[validK++] = i;
        }
        if (validK == 0) return;
        reviewSess.scoreBranches(brFlat, brOffs, validK, brOut);
        for (int j = 0; j < validK; j++) {
            int ci = mapIdx[j];
            outJoint[ci] = brOut[j];
            float baseLp = cands[ci].lmLogP;
            if (!snapActive) {
                baseLp = cTokLen[j] == 1 ? reviewSess.prefixLps[cTok0[j]]
                    : (reviewSess.prefixLps[cTok0[j]] - 2.2f * (cTokLen[j] - 1));
            }
            outFwd[ci] = brOut[j] - baseLp;
        }
    }

    private float rightOdds(List<String> beforeList, V2Orthography.Choice choice, String next) {
        if (!choice.ambiguous()) return Float.NaN;
        syncSession(reviewSess, reviewHist, beforeList, false);
        boolean isOpen = beforeList.isEmpty();
        int[] tw = tokensForWord(choice.word, isOpen);
        int[] to = tokensForWord(choice.other, isOpen);
        int[] tn = tokensForWord(next, false);
        if (tw.length == 0 || to.length == 0 || tn.length == 0) return Float.NaN;
        if (tw.length + to.length + 2 * tn.length > brFlat.length) return Float.NaN;
        int p = 0;
        brOffs[0] = 0;
        for (int t : tw) brFlat[p++] = t;
        for (int t : tn) brFlat[p++] = t;
        brOffs[1] = p;
        for (int t : to) brFlat[p++] = t;
        for (int t : tn) brFlat[p++] = t;
        brOffs[2] = p;
        reviewSess.scoreBranches(brFlat, brOffs, 2, brOut);
        float delta = brOut[0] - brOut[1];
        return choice.odds > 0f ? delta : -delta;
    }

    @Override
    public void close() {
        auxPool.shutdownNow();
        reviewSess.close();
        mainSess.close();
        svlm.close();
        if (matcher != null) matcher.close();
        conformer.close();
    }
}
