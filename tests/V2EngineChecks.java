package dk.svale.ime;

import java.io.*;
import java.util.*;

/** End-to-end verification of production V2Engine (native Conformer-192 + PathMatcher +
 *  Gemma-3-270M SvaleLM + SetRanker + V2Prior + V2Orthography + 1-word lookahead). */
public final class V2EngineChecks {
    private static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError(msg);
    }

    private static float[][] synthSwipe(Engine.Layout l, String word) {
        int rawN = word.length();
        float[] rx = new float[rawN], ry = new float[rawN];
        int m = 0;
        for (int i = 0; i < rawN; i++) {
            char c = word.charAt(i);
            if (i > 0 && c == word.charAt(i - 1)) continue;
            int k = Engine.LETTERS.indexOf(c);
            if (k < 0) continue;
            rx[m] = l.kx[k];
            ry[m] = l.ky[k];
            m++;
        }
        int steps = Math.max(2, (m - 1) * 6 + 1);
        float[] xs = new float[steps], ys = new float[steps];
        for (int s = 0; s < steps; s++) {
            float pos = (m == 1) ? 0f : (s * (m - 1f)) / (steps - 1f);
            int i0 = Math.min(m - 1, (int) pos);
            int i1 = Math.min(m - 1, i0 + 1);
            float a = pos - i0;
            xs[s] = rx[i0] + a * (rx[i1] - rx[i0]);
            ys[s] = ry[i0] + a * (ry[i1] - ry[i0]);
        }
        return new float[][]{xs, ys};
    }

    private static long[] synthTimes(int n, long startMs) {
        long[] ts = new long[n];
        for (int i = 0; i < n; i++) ts[i] = startMs + i * 16L;
        return ts;
    }

    public static void main(String[] args) throws Exception {
        // 1. parseHistory unit checks (including Android 128-char window truncation)
        check(V2Engine.parseHistory("").isEmpty(), "empty history");
        check(V2Engine.parseHistory("Hello world.   ").isEmpty(), "after sentence period");
        check(V2Engine.parseHistory("Why doesn\u2019t it work").equals(
            Arrays.asList("why", "doesn't", "it", "work")), "smart apostrophe + lowercase");
        check(V2Engine.parseHistory("First sentence! Second part here").equals(
            Arrays.asList("second", "part", "here")), "split on exclamation");

        StringBuilder longNoPunct = new StringBuilder("ragment");
        while (longNoPunct.length() < 128) longNoPunct.append(" word");
        String win128 = longNoPunct.substring(0, 128);
        List<String> parsed128 = V2Engine.parseHistory(win128);
        check(!parsed128.isEmpty() && !parsed128.get(0).equals("ragment"),
            "128-char window must drop partial leading fragment, got " + parsed128.get(0));
        check(parsed128.get(0).equals("word"), "expected 'word' after dropped fragment, got " + parsed128.get(0));

        // 1b. Pure-Java polarity guard & Universal Adaptive ThumbCalibration unit checks
        Engine baseEngine = new Engine(
            new FileInputStream("assets/words.bin"),
            new FileInputStream("assets/context.bin"),
            "",
            new FileInputStream("assets/extended.bin"));
        Engine.Layout baseLayout = baseEngine.new Layout(true);
        Engine.Layout baseDaLayout = baseEngine.new Layout(false);
        check(V2Engine.blockedReplacement(baseEngine, "does", "doesn't"), "does -> doesn't must stay blocked");
        check(V2Engine.blockedReplacement(baseEngine, "can", "can't"), "can -> can't must stay blocked");
        check(V2Engine.blockedReplacement(baseEngine, "will", "won't"), "will -> won't must stay blocked");
        check(V2Engine.blockedReplacement(baseEngine, "doesn't", "does"), "doesn't -> does must stay blocked");
        check(V2Engine.blockedReplacement(baseEngine, "direct", "not"), "direct -> not must stay blocked");
        check(!V2Engine.blockedReplacement(baseEngine, "direct", "doesn't"), "direct -> doesn't must be allowed");
        runThumbCalibrationChecks(baseLayout, baseDaLayout);

        // 2. Load production V2Engine with desktop native libraries & V3 models (optional)
        String work = args.length > 0 ? args[0] : System.getenv("SVALE_MODELS_DIR");
        if (work == null || work.trim().isEmpty()) {
            System.out.println("PASS: V2EngineChecks pure-Java unit checks (pass --models-dir for full native V3 end-to-end checks)");
            return;
        }
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String libPre = os.contains("win") ? "" : "lib";
        String libExt = os.contains("win") ? ".dll" : (os.contains("mac") ? ".dylib" : ".so");
        ConformerStroke.loadLibrary(work + "/" + libPre + "svale_conformer_v2" + libExt);
        PathMatcher.loadLibrary(work + "/" + libPre + "svale_matcher_mini" + libExt);
        SvaleLM.loadLibrary(work + "/" + libPre + "svale_lm" + libExt);
        String rankPath = new File(work + "/rank.svs2").isFile()
            ? work + "/rank.svs2" : work + "/model_v3/rank.svs2";

        Engine e = baseEngine;
        e.motion = new Motion(e, new FileInputStream("assets/motion.bin"));
        e.recovery = new Recovery(e, new FileInputStream("assets/recovery.bin"));
        e.fastStroke = new FastStroke(new FileInputStream("assets/faststroke.bin"));
        Engine.Layout layout = baseLayout;
        Meaning m1 = new Meaning(new FileInputStream("assets/meaning.bin"), new FileInputStream("assets/pieces.txt"));
        Meaning m2 = new Meaning(m1, new FileInputStream("assets/reader.bin"));

        try (ConformerStroke conf = new ConformerStroke(work + "/conformer192_v3.svc2");
             PathMatcher match = new PathMatcher(work + "/matcher_mini_v3.svm2");
             SvaleLM lm = new SvaleLM(work + "/gemma3_270m_v3_enda32k_q4q8.svlm", 4);
             InputStream rankIn = new FileInputStream(rankPath);
             InputStream formsIn = new FileInputStream("assets/forms.bin");
             InputStream spellIn = new FileInputStream("assets/spellings.bin");
             V2Engine v2 = new V2Engine(e, conf, match, lm, rankIn, formsIn, spellIn)) {

            v2.warm();
            check(conf.letters == 29 && match.letters == 29, "Expected V3 universal 29-key models");

            // 3. Verify English & Danish next-word predictions (and zero foreign accents in Danish)
            V2Engine.HeadSnapshot enSnap = v2.prepare("the milk was going bad so i checked the");
            check(enSnap != null && enSnap.ready && enSnap.topEn.length >= 3, "English snapshot ready");
            int[] cachedEn = v2.cachedNextWords("the milk was going bad so i checked the ", 1);
            check(cachedEn != null && cachedEn.length >= 3, "trailing space must match cached snapshot");

            V2Engine.HeadSnapshot daSnap = v2.prepare("jeg vil gerne have en");
            check(daSnap != null && daSnap.ready && daSnap.topDa.length >= 3, "Danish snapshot ready");
            String badChars = "\u00e9\u00e8\u00ea\u00eb\u00fc\u00f6\u00e4\u00df\u00f1";
            for (int wid : daSnap.topDa) {
                String w = e.word[wid];
                for (int i = 0; i < w.length(); i++) {
                    check(badChars.indexOf(w.charAt(i)) < 0, "Unexpected non-Danish char in " + w);
                }
            }

            // 4. Verify prevWord disambiguates contractions with full-sentence leftWord passed from Keyboard
            String fullSent = "Please tell me if we ";
            v2.prepare("Please tell me if we");
            float[][] wereXy = synthSwipe(layout, "were");
            V2Engine.Result wereRes = v2.recognize(layout, wereXy[0], wereXy[1],
                synthTimes(wereXy[0].length, 2000L), wereXy[0].length,
                "Please tell me if we", fullSent, false, null, m1);
            check(wereRes != null && wereRes.state != null && wereRes.state.snapActive,
                "snapActive must be true after prepare(before)");
            check("were".equals(wereRes.first) || "we're".equals(wereRes.first),
                "unexpected were/we're result: " + wereRes.first);

            // 5. Verify missing-context guard: mid-sentence swipe with stale snapshot MUST NOT set trusted=true
            //    and reviewPrevious MUST still produce finite lookahead and fix ambiguous 'of'/'if' before 'course'!
            v2.resetPrivate();
            float[] ox = new float[]{layout.kx['o' - 'a'] - 1.05f, layout.kx['f' - 'a']};
            float[] oy = new float[]{layout.ky['o' - 'a'], layout.ky['f' - 'a']};
            long[] ot = new long[]{5000L, 5060L};
            V2Engine.Result staleRes = v2.recognize(layout, ox, oy, ot, 2,
                "the answer is", "the answer is ", false, null, m1);
            check(staleRes != null && staleRes.state != null, "staleRes state");
            check(!staleRes.state.snapActive, "expected snapActive=false after resetPrivate");
            check(!staleRes.state.trusted, "mid-sentence swipe with missing snapshot must NOT skip lookahead");
            V2Engine.ReviewDecision staleRev = v2.reviewPrevious(staleRes.state, "course", m1, m2);
            String finalWord = (staleRev != null && staleRev.replacement != null) ? staleRev.replacement : staleRes.first;
            check("of".equals(finalWord), "expected 'of' before 'course' even with stale snapshot, got " + finalWord);

            // 6. Verify prepared contraction context & out-of-context lookahead guard
            String ctxText = "The machine doesn't accept";
            v2.prepare(ctxText);
            float[][] thisXy = synthSwipe(layout, "this");
            V2Engine.Result thisRes = v2.recognize(layout, thisXy[0], thisXy[1],
                synthTimes(thisXy[0].length, 7000L), thisXy[0].length,
                ctxText, ctxText + " ", false, null, m1);
            check(thisRes != null && thisRes.state != null && thisRes.state.snapActive,
                "snapActive must match on prepared contraction prefix");
            check("this".equals(thisRes.first), "expected 'this', got " + thisRes.first);

            // Out-of-context word ('ruths' / 'ruth's') must NEVER skip lookahead via trusted=true!
            float[][] ruthXy = synthSwipe(layout, "ruths");
            V2Engine.Result ruthRes = v2.recognize(layout, ruthXy[0], ruthXy[1],
                synthTimes(ruthXy[0].length, 7500L), ruthXy[0].length,
                ctxText, ctxText + " ", false, null, m1);
            check(ruthRes != null && ruthRes.state != null, "ruthRes state");
            if (ruthRes.first.startsWith("ruth")) {
                check(!ruthRes.state.trusted,
                    "out-of-context '" + ruthRes.first + "' must not set trusted=true");
            }

            // 7. Verify contraction stem mapping, sloppy doesn't swipe, OCR hyphen cleanup & polarity guard
            String contrCtx = "I wonder why it";
            V2Engine.HeadSnapshot hcSnap = v2.prepare(contrCtx);
            check(hcSnap != null && hcSnap.ready, "Contraction prefix snapshot ready");
            boolean sawDoesnt = false;
            for (int wid : hcSnap.topEn) {
                String w = e.word[wid];
                check(!w.equals("doesn"), "Broken fragment 'doesn' must not appear in next-word predictions");
                if (w.equals("doesn't")) sawDoesnt = true;
            }
            check(sawDoesnt, "Expected 'doesn't' in topEn after '" + contrCtx + "'");

            // Sloppy swipe blended 55% from 'doesnt' toward 'direct' must still resolve to 'doesn't'
            float[][] pDoesnt = synthSwipe(layout, "doesnt"), pDirect = synthSwipe(layout, "direct");
            int bn = 36;
            float[] bx = new float[bn], by = new float[bn];
            for (int i = 0; i < bn; i++) {
                float t = i / (float) (bn - 1);
                int ia = Math.min(pDoesnt[0].length - 1, Math.round(t * (pDoesnt[0].length - 1)));
                int ib = Math.min(pDirect[0].length - 1, Math.round(t * (pDirect[0].length - 1)));
                bx[i] = 0.45f * pDoesnt[0][ia] + 0.55f * pDirect[0][ib];
                by[i] = 0.45f * pDoesnt[1][ia] + 0.55f * pDirect[1][ib];
            }
            V2Engine.Result sloppyDoesnt = v2.recognize(layout, bx, by, synthTimes(bn, 8200L), bn,
                contrCtx, contrCtx + " ", false, null, m1);
            check(sloppyDoesnt != null && "doesn't".equals(sloppyDoesnt.first),
                "Expected sloppy 'doesnt'->'direct' blend to predict 'doesn't', got "
                    + (sloppyDoesnt == null ? "null" : sloppyDoesnt.first));

            // OCR hyphen junk ('di-rect', 'direc-t') must not pollute suggestion bar on 'direct'
            V2Engine.Result directRes = v2.recognize(layout, pDirect[0], pDirect[1],
                synthTimes(pDirect[0].length, 8600L), pDirect[0].length,
                contrCtx, contrCtx + " ", false, null, m1);
            check(directRes != null, "directRes");
            for (String bw : directRes.bar) {
                check(!bw.equals("di-rect") && !bw.equals("direc-t"),
                    "OCR hyphen junk leaked into suggestion bar: " + Arrays.toString(directRes.bar));
            }

            // Polarity flips must stay blocked while non-verb garble repairs into *n't are allowed
            check(V2Engine.blockedReplacement(e, "does", "doesn't"), "does -> doesn't must stay blocked");
            check(V2Engine.blockedReplacement(e, "can", "can't"), "can -> can't must stay blocked");
            check(V2Engine.blockedReplacement(e, "will", "won't"), "will -> won't must stay blocked");
            check(V2Engine.blockedReplacement(e, "doesn't", "does"), "doesn't -> does must stay blocked");
            check(V2Engine.blockedReplacement(e, "direct", "not"), "direct -> not must stay blocked");
            check(!V2Engine.blockedReplacement(e, "direct", "doesn't"), "direct -> doesn't must be allowed");

            // 8. Phone-drift SetRanker + Bayesian multi-word Gemma-3 clause reconsideration:
            //    Positive 1: "We had to walk slowly [through/though 0.60] the old park"
            String p2 = "We had to walk slowly";
            v2.prepare(p2);
            float[][] pThr = synthSwipe(layout, "through"), pTho = synthSwipe(layout, "though");
            float[] tx = new float[bn], ty = new float[bn];
            for (int i = 0; i < bn; i++) {
                float t = i / (float) (bn - 1);
                int ia = Math.min(pThr[0].length - 1, Math.round(t * (pThr[0].length - 1)));
                int ib = Math.min(pTho[0].length - 1, Math.round(t * (pTho[0].length - 1)));
                tx[i] = 0.40f * pThr[0][ia] + 0.60f * pTho[0][ib];
                ty[i] = 0.40f * pThr[1][ia] + 0.60f * pTho[1][ib];
            }
            V2Engine.Result thoRes = v2.recognize(layout, tx, ty, synthTimes(bn, 8800L), bn,
                p2, p2 + " ", false, null, m1);
            check(thoRes != null && thoRes.state != null, "thoRes state");
            String finalThr = thoRes.first;
            if (!"through".equals(finalThr)) {
                V2Engine.ReviewDecision clDec = v2.reviewClause(thoRes.state, thoRes.first,
                    V2Engine.parseHistory(p2), Arrays.asList("the", "old", "park"));
                if (clDec != null && clDec.replacement != null) finalThr = clDec.replacement;
            }
            check("through".equals(finalThr),
                "Expected 'through' on first pass or clause review before 'the old park', got " + finalThr);

            //    Positive 2: "Please add that [word/weird 0.80] to the list now"
            String pW = "Please add that";
            v2.prepare(pW);
            float[][] pWord = synthSwipe(layout, "word"), pWeird = synthSwipe(layout, "weird");
            float[] wx = new float[bn], wy = new float[bn];
            for (int i = 0; i < bn; i++) {
                float t = i / (float) (bn - 1);
                int ia = Math.min(pWord[0].length - 1, Math.round(t * (pWord[0].length - 1)));
                int ib = Math.min(pWeird[0].length - 1, Math.round(t * (pWeird[0].length - 1)));
                wx[i] = 0.20f * pWord[0][ia] + 0.80f * pWeird[0][ib];
                wy[i] = 0.20f * pWord[1][ia] + 0.80f * pWeird[1][ib];
            }
            V2Engine.Result wRes = v2.recognize(layout, wx, wy, synthTimes(bn, 8850L), bn,
                pW, pW + " ", false, null, m1);
            check(wRes != null && wRes.state != null, "wRes state");
            String finalWord2 = wRes.first;
            if (!"word".equals(finalWord2)) {
                V2Engine.ReviewDecision wDec = v2.reviewClause(wRes.state, wRes.first,
                    V2Engine.parseHistory(pW), Arrays.asList("to", "the", "list", "now"));
                if (wDec != null && wDec.replacement != null) finalWord2 = wDec.replacement;
            }
            check("word".equals(finalWord2), "Expected 'word' on sloppy word/weird blend, got " + finalWord2);
            //    Negative controls: real 'though' and real 'diving' in Bali MUST NOT be spoiled!
            String negThoCtx = "I know it is hard";
            v2.prepare(negThoCtx);
            V2Engine.Result realTho = v2.recognize(layout, pTho[0], pTho[1],
                synthTimes(pTho[0].length, 8900L), pTho[0].length,
                negThoCtx, negThoCtx + " ", false, null, m1);
            if (realTho != null && realTho.state != null) {
                V2Engine.ReviewDecision negDec = v2.reviewClause(realTho.state, realTho.first,
                    V2Engine.parseHistory(negThoCtx), Arrays.asList("the", "result", "is", "good"));
                check(negDec == null || negDec.replacement == null,
                    "Clause review must NOT spoil true 'though', got " + (negDec == null ? "null" : negDec.replacement));
            }
            String negDivCtx = "Are you";
            v2.prepare(negDivCtx);
            float[][] pDiv = synthSwipe(layout, "diving");
            V2Engine.Result realDiv = v2.recognize(layout, pDiv[0], pDiv[1],
                synthTimes(pDiv[0].length, 8950L), pDiv[0].length,
                negDivCtx, negDivCtx + " ", false, null, m1);
            if (realDiv != null && realDiv.state != null) {
                V2Engine.ReviewDecision negDivDec = v2.reviewClause(realDiv.state, realDiv.first,
                    V2Engine.parseHistory(negDivCtx), Arrays.asList("in", "bali", "this", "summer"));
                check(negDivDec == null || negDivDec.replacement == null,
                    "Clause review must NOT spoil true 'diving in bali', got " + (negDivDec == null ? "null" : negDivDec.replacement));
            }

            // 9. Verify Shannon coherence gate protects unrelated words ('horse' before 'airbus')
            v2.prepare("lucas");
            float[][] hxy = synthSwipe(layout, "horse");
            V2Engine.Result hRes = v2.recognize(layout, hxy[0], hxy[1],
                synthTimes(hxy[0].length, 9000L), hxy[0].length,
                "lucas", "lucas ", false, null, m1);
            V2Engine.ReviewDecision hRev = (hRes != null && hRes.state != null)
                ? v2.reviewPrevious(hRes.state, "airbus", m1, m2) : null;
            check(hRev == null || hRev.replacement == null,
                "Shannon gate must not spoil 'horse' before 'airbus'");
            V2Engine.ReviewDecision hClause = (hRes != null && hRes.state != null)
                ? v2.reviewClause(hRes.state, hRes.first, Collections.singletonList("lucas"), Collections.singletonList("airbus")) : null;
            check(hClause == null || hClause.replacement == null,
                "Clause review must not spoil 'horse' before 'airbus'");

            // 10. Privacy reset
            v2.resetPrivate();
            check(v2.cachedNextWords("jeg vil gerne have en", 2) == null, "resetPrivate clears cache");

            // 11. V2Personal unit & RAM-only session vocabulary checks (zero engine.custom!)
            V2Personal personal = new V2Personal();
            long t0 = 1_000_000L;
            // Typo filter & casing rules
            personal.recordWord(e, v2.lexicon(), "teh", false, false, false, t0);
            personal.recordWord(e, v2.lexicon(), "ideational", false, false, false, true, t0); // automatic swipe hallucination must be blocked!
            personal.recordWord(e, v2.lexicon(), "airfryer", false, false, false, true, t0);   // OOV from automatic swipe must be blocked!
            personal.recordWord(e, v2.lexicon(), "xz", false, false, false, t0);
            personal.recordWord(e, v2.lexicon(), "AI", false, false, false, t0);
            personal.recordWord(e, v2.lexicon(), "After", false, false, true, t0); // sentenceStart=true must NOT lock capital
            personal.recordWord(e, v2.lexicon(), "airfryer", false, false, false, t0);
            personal.recordWord(e, v2.lexicon(), "airfryer", false, false, false, t0 + 5_000L);
            personal.recordWord(e, v2.lexicon(), "Mikkel", false, false, false, t0);
            personal.recordWord(e, v2.lexicon(), "Mikkel", false, false, false, t0 + 5_000L);
            personal.recordWord(e, v2.lexicon(), "LLM", false, false, false, t0);
            personal.recordWord(e, v2.lexicon(), "LLM", false, false, false, t0 + 5_000L);
            personal.recordWord(e, v2.lexicon(), "conformer", false, false, false, t0);
            Map<String, V2Personal.SessionWord> snap1 = personal.snapshotSession(t0 + 10_000L);
            check(!snap1.containsKey("teh"), "typo 'teh' must be rejected from session memory");
            check(!snap1.containsKey("ideational"), "ultra-rare swipe hallucination 'ideational' must be blocked when fromSwipe=true");
            check(!snap1.containsKey("xz"), "2-letter lowercase OOV 'xz' must be rejected");
            check(snap1.containsKey("ai"), "all-caps 2-letter acronym 'AI' should be accepted");
            check(snap1.containsKey("airfryer") && snap1.get("airfryer").confirmed, "airfryer confirmed after 2 uses");
            check("Mikkel".equals(personal.preferredSurface("mikkel", t0 + 10_000L)), "mid-sentence 'Mikkel' preserves surface casing");
            check("LLM".equals(personal.preferredSurface("llm", t0 + 10_000L)), "all-caps 'LLM' preserves surface casing");
            check(personal.preferredSurface("after", t0 + 10_000L) == null, "sentence-start 'After' must not force capitalization");

            // End-to-end RAM-only session recognition (no engine.custom!)
            String[][] sessPos = {
                {"put it in the", "airfryer"},
                {"talk to", "mikkel"},
                {"using the", "llm"},
                {"we trained a", "conformer"},
            };
            for (String[] tc : sessPos) {
                v2.prepare(tc[0]);
                float[][] xy = synthSwipe(layout, tc[1]);
                long[] ts = new long[xy[0].length];
                ts[0] = 2000L;
                for (int i = 1; i < ts.length; i++) ts[i] = ts[i - 1] + (i == 1 ? 45L : 14L);
                V2Engine.Result sRes = v2.recognize(layout, xy[0], xy[1], ts, xy[0].length,
                    tc[0], tc[0] + " ", false, null, m1, personal, t0 + 15_000L);
                check(sRes != null && tc[1].equals(sRes.first),
                    "Session word '" + tc[1] + "' expected first, got " + (sRes == null ? "null" : sRes.first));
            }
            // Negative controls with session words active
            String[][] sessNeg = {{"see you", "after", "after"}, {"in the", "middle", "middle"}, {"I think", "im", "i'm"}};
            for (String[] tc : sessNeg) {
                v2.prepare(tc[0]);
                float[][] xy = synthSwipe(layout, tc[1]);
                long[] ts = new long[xy[0].length];
                ts[0] = 2000L;
                for (int i = 1; i < ts.length; i++) ts[i] = ts[i - 1] + (i == 1 ? 45L : 14L);
                V2Engine.Result nRes = v2.recognize(layout, xy[0], xy[1], ts, xy[0].length,
                    tc[0], tc[0] + " ", false, null, m1, personal, t0 + 15_000L);
                check(nRes != null && tc[2].equals(nRes.first),
                    "Negative control '" + tc[2] + "' spoiled by session memory, got " + (nRes == null ? "null" : nRes.first));
            }
            // Private-field isolation for session memory
            e.personalize = false;
            v2.prepare("put it in the");
            float[][] afXy = synthSwipe(layout, "airfryer");
            long[] afTs = new long[afXy[0].length];
            afTs[0] = 2000L;
            for (int i = 1; i < afTs.length; i++) afTs[i] = afTs[i - 1] + (i == 1 ? 45L : 14L);
            V2Engine.Result privSess = v2.recognize(layout, afXy[0], afXy[1], afTs, afXy[0].length,
                "put it in the", "put it in the ", false, null, m1, personal, t0 + 15_000L);
            check(privSess != null && !"airfryer".equals(privSess.first), "Private field must ignore session OOV words");
            personal.recordWord(e, v2.lexicon(), "secretword", true, true, false, t0 + 15_000L);
            check(!personal.snapshotSession(t0 + 15_000L).containsKey("secretword"), "Private field must never record session words");
            e.personalize = true;

            // Session TTL expiry
            check(!personal.hasActive(t0 + V2Personal.SESSION_TTL_MS + 10_000L), "Session memory must expire after 15 minutes");

            // 12. Delete-and-reswipe retry suppression + anti-ping-pong + char-by-char erase + lookahead protection
            personal.clearAll();
            String rCtx = "I feel";
            v2.prepare(rCtx);
            float[][] pSick = synthSwipe(layout, "sick"), pSuch = synthSwipe(layout, "such");
            float[] rx = new float[bn], ry = new float[bn];
            for (int i = 0; i < bn; i++) {
                float t = i / (float) (bn - 1);
                int ia = Math.min(pSick[0].length - 1, Math.round(t * (pSick[0].length - 1)));
                int ib = Math.min(pSuch[0].length - 1, Math.round(t * (pSuch[0].length - 1)));
                rx[i] = 0.45f * pSick[0][ia] + 0.55f * pSuch[0][ib];
                ry[i] = 0.45f * pSick[1][ia] + 0.55f * pSuch[1][ib];
            }
            long[] rts = new long[bn];
            rts[0] = 3000L;
            for (int i = 1; i < bn; i++) rts[i] = rts[i - 1] + (i == 1 ? 45L : 14L);
            V2Engine.Result r1 = v2.recognize(layout, rx, ry, rts, bn, rCtx, rCtx + " ", false, null, m1, personal, t0);
            check(r1 != null && "such".equals(r1.first), "Baseline blend expected 'such', got " + (r1 == null ? "null" : r1.first));
            // Simulate char-by-char Backspace erasing "such"
            check(personal.onCharDelete("I feel such", "such", t0 + 100L) == null, "erase char 1");
            check(personal.matchesAnchorOrErase("I feel suc", t0 + 150L), "matchesAnchorOrErase during erase");
            check(personal.onCharDelete("I feel suc", "", t0 + 200L) == null, "erase char 2");
            check(personal.onCharDelete("I feel su", "", t0 + 300L) == null, "erase char 3");
            String doneAnchor = personal.onCharDelete("I feel s", "", t0 + 400L);
            check("I feel ".equals(doneAnchor), "erase completion anchor expected 'I feel ', got " + doneAnchor);
            check(personal.matchesAnchorOrErase("I feel ", t0 + 450L), "matchesAnchorOrErase after erase completion");
            // Retry at same anchor suppresses 'such' -> picks 'sick'
            V2Engine.Result r2 = v2.recognize(layout, rx, ry, rts, bn, rCtx, rCtx + " ", false, null, m1, personal, t0 + 800L);
            check(r2 != null && "sick".equals(r2.first) && r2.state != null && r2.state.isRetried(),
                "Retry expected 'sick', got " + (r2 == null ? "null" : r2.first));
            // Lookahead & clause review must NOT revert retried 'sick' back to rejected 'such'
            V2Engine.ReviewDecision rRev = v2.reviewPrevious(r2.state, "today", m1, m2);
            check(rRev == null || !"such".equals(rRev.replacement), "Lookahead must not revert retry back to 'such'");
            V2Engine.ReviewDecision rCl = v2.reviewClause(r2.state, r2.first, Arrays.asList("i", "feel"), Arrays.asList("a", "thing"));
            check(rCl == null || !"such".equals(rCl.replacement), "Clause review must not revert retry back to 'such'");
            // Anti-ping-pong: deleting 'sick' too suppresses BOTH 'such' and 'sick'
            personal.recordDelete(rCtx + " ", "sick", t0 + 1200L);
            V2Engine.Result r3 = v2.recognize(layout, rx, ry, rts, bn, rCtx, rCtx + " ", false, null, m1, personal, t0 + 1500L);
            check(r3 != null && !"such".equals(r3.first) && !"sick".equals(r3.first),
                "Anti-ping-pong expected neither 'such' nor 'sick', got " + (r3 == null ? "null" : r3.first));
            // Anchor mismatch & TTL expiry
            check(personal.activeRejections("Different anchor", t0 + 1600L).isEmpty(), "Different anchor must not match retry");
            check(personal.activeRejections(rCtx, t0 + 1200L + V2Personal.RETRY_TTL_MS + 100L).isEmpty(), "Retry must expire after 10 s");
        }

        // 13. Explicit personal words end-to-end in V2Engine (including Danish-only built-in words + private-field guard)
        Engine eCustom = new Engine(
            new FileInputStream("assets/words.bin"),
            new FileInputStream("assets/context.bin"),
            "LLM, airfryer, Svale, Astrid, Mikkel, Antigravity, Conformer, cykel",
            new FileInputStream("assets/extended.bin"));
        eCustom.motion = new Motion(eCustom, new FileInputStream("assets/motion.bin"));
        eCustom.recovery = new Recovery(eCustom, new FileInputStream("assets/recovery.bin"));
        eCustom.fastStroke = new FastStroke(new FileInputStream("assets/faststroke.bin"));
        Engine.Layout layoutC = eCustom.new Layout(true);
        try (ConformerStroke conf = new ConformerStroke(work + "/conformer192_v3.svc2");
             PathMatcher match = new PathMatcher(work + "/matcher_mini_v3.svm2");
             SvaleLM lm = new SvaleLM(work + "/gemma3_270m_v3_enda32k_q4q8.svlm", 4);
             InputStream rankIn = new FileInputStream(rankPath);
             InputStream formsIn = new FileInputStream("assets/forms.bin");
             InputStream spellIn = new FileInputStream("assets/spellings.bin");
             V2Engine v2c = new V2Engine(eCustom, conf, match, lm, rankIn, formsIn, spellIn)) {

            v2c.warm();
            String[][] custPos = {
                {"using the", "llm"},
                {"we tested a new", "llm"},
                {"put it in the", "airfryer"},
                {"hi my name is", "astrid"},
                {"talk to", "mikkel"},
                {"we trained a", "conformer"},
                {"building", "antigravity"},
            };
            for (String[] tc : custPos) {
                v2c.prepare(tc[0]);
                float[][] xy = synthSwipe(layoutC, tc[1]);
                long[] ts = new long[xy[0].length];
                ts[0] = 4000L;
                for (int i = 1; i < ts.length; i++) ts[i] = ts[i - 1] + (i == 1 ? 45L : 14L);
                V2Engine.Result res = v2c.recognize(layoutC, xy[0], xy[1], ts, xy[0].length,
                    tc[0], tc[0] + " ", false, null, m1);
                check(res != null && tc[1].equals(res.first),
                    "Personal word '" + tc[1] + "' expected first, got " + (res == null ? "null" : res.first));
            }
            // Danish-only built-in word 'svale' added to personal words must appear in top-2 bar and win on retry!
            v2c.prepare("testing");
            float[][] svXy = synthSwipe(layoutC, "svale");
            long[] svTs = new long[svXy[0].length];
            svTs[0] = 4000L;
            for (int i = 1; i < svTs.length; i++) svTs[i] = svTs[i - 1] + (i == 1 ? 45L : 14L);
            V2Engine.Result svRes = v2c.recognize(layoutC, svXy[0], svXy[1], svTs, svXy[0].length,
                "testing", "testing ", false, null, m1);
            check(svRes != null && Arrays.asList(Arrays.copyOf(svRes.bar, Math.min(2, svRes.bar.length))).contains("svale"),
                "Personal word 'svale' must appear in top-2 bar, got " + (svRes == null ? "null" : Arrays.toString(svRes.bar)));
            // Negative controls must NEVER be hijacked by personal words
            String[][] custNeg = {
                {"I", "am", "am"}, {"I think", "im", "i'm"}, {"put it", "in", "in"},
                {"see you", "after", "after"}, {"on a", "scale", "scale"}, {"it is for", "sale", "sale"},
                {"a piece of", "copper", "copper"}, {"in the", "middle", "middle"}, {"can you", "confirm", "confirm"}
            };
            for (String[] tc : custNeg) {
                v2c.prepare(tc[0]);
                float[][] xy = synthSwipe(layoutC, tc[1]);
                long[] ts = new long[xy[0].length];
                ts[0] = 4000L;
                for (int i = 1; i < ts.length; i++) ts[i] = ts[i - 1] + (i == 1 ? 45L : 14L);
                V2Engine.Result res = v2c.recognize(layoutC, xy[0], xy[1], ts, xy[0].length,
                    tc[0], tc[0] + " ", false, null, m1);
                check(res != null && tc[2].equals(res.first),
                    "Negative control '" + tc[2] + "' spoiled by personal words, got " + (res == null ? "null" : res.first));
            }
            // Private-field isolation for explicit personal words (including Danish-only 'cykel' (lexFreq=0), 'svale' & OOV 'airfryer')
            eCustom.personalize = false;
            v2c.prepare("testing");
            V2Engine.Result privSv = v2c.recognize(layoutC, svXy[0], svXy[1], svTs, svXy[0].length,
                "testing", "testing ", false, null, m1);
            check(privSv != null && !Arrays.asList(Arrays.copyOf(privSv.bar, Math.min(2, privSv.bar.length))).contains("svale"),
                "Private field must remove personal boost on 'svale', got " + Arrays.toString(privSv.bar));
            float[][] cyXy = synthSwipe(layoutC, "cykel");
            long[] cyTs = new long[cyXy[0].length];
            cyTs[0] = 4000L;
            for (int i = 1; i < cyTs.length; i++) cyTs[i] = cyTs[i - 1] + (i == 1 ? 45L : 14L);
            V2Engine.Result privCy = v2c.recognize(layoutC, cyXy[0], cyXy[1], cyTs, cyXy[0].length,
                "testing", "testing ", false, null, m1);
            check(privCy != null && !Arrays.asList(privCy.bar).contains("cykel"),
                "Private field must completely hide Danish-only personal word 'cykel', got " + Arrays.toString(privCy.bar));
            v2c.prepare("put it in the");
            float[][] af2 = synthSwipe(layoutC, "airfryer");
            long[] af2Ts = new long[af2[0].length];
            af2Ts[0] = 4000L;
            for (int i = 1; i < af2Ts.length; i++) af2Ts[i] = af2Ts[i - 1] + (i == 1 ? 45L : 14L);
            V2Engine.Result privAf = v2c.recognize(layoutC, af2[0], af2[1], af2Ts, af2[0].length,
                "put it in the", "put it in the ", false, null, m1);
            check(privAf != null && !Arrays.asList(privAf.bar).contains("airfryer"),
                "Private field must hide custom OOV word 'airfryer', got " + Arrays.toString(privAf.bar));
            // Case-insensitive protectedWord guard
            eCustom.personalize = true;
            check(LiveReview.protectedWord(eCustom, "LLM"), "protectedWord must protect uppercase 'LLM'");
            check(LiveReview.protectedWord(eCustom, "Astrid"), "protectedWord must protect titlecase 'Astrid'");
            check(LiveReview.protectedWord(eCustom, "ikke"), "protectedWord must protect Danish negation 'ikke'");

            // 14. English surprisal-triggered clause review ("see how will it works" -> "see how well it works") & repeat guard
            String hwCtx = "We want to see how";
            v2c.prepare(hwCtx);
            float[][] pWell = synthSwipe(layoutC, "well"), pWill = synthSwipe(layoutC, "will");
            int bn2 = 36;
            float[] hwx = new float[bn2], hwy = new float[bn2];
            for (int i = 0; i < bn2; i++) {
                float t = i / (float) (bn2 - 1);
                int ia = Math.min(pWell[0].length - 1, Math.round(t * (pWell[0].length - 1)));
                int ib = Math.min(pWill[0].length - 1, Math.round(t * (pWill[0].length - 1)));
                hwx[i] = 0.22f * pWell[0][ia] + 0.78f * pWill[0][ib];
                hwy[i] = 0.22f * pWell[1][ia] + 0.78f * pWill[1][ib];
            }
            long[] hwTs = new long[bn2];
            hwTs[0] = 5000L;
            for (int i = 1; i < bn2; i++) hwTs[i] = hwTs[i - 1] + (i == 1 ? 45L : 14L);
            V2Engine.Result hwRes = v2c.recognize(layoutC, hwx, hwy, hwTs, bn2, hwCtx, hwCtx + " ", false, null, m1);
            check(hwRes != null && hwRes.state != null, "hwRes state");
            String hwFinal = hwRes.first;
            if (!"well".equals(hwFinal)) {
                V2Engine.ReviewDecision hwDec = v2c.reviewClause(hwRes.state, hwRes.first,
                    V2Engine.parseHistory(hwCtx), Arrays.asList("it", "works"));
                if (hwDec != null && hwDec.replacement != null) hwFinal = hwDec.replacement;
            }
            check("well".equals(hwFinal), "Expected 'well' before 'it works', got " + hwFinal);
            // Legitimate repeat "he had" + "had" MUST stay "had"
            v2c.prepare("he had");
            float[][] hadXy = synthSwipe(layoutC, "had");
            long[] hadTs = new long[hadXy[0].length];
            hadTs[0] = 5500L;
            for (int i = 1; i < hadTs.length; i++) hadTs[i] = hadTs[i - 1] + (i == 1 ? 45L : 14L);
            V2Engine.Result hadRes = v2c.recognize(layoutC, hadXy[0], hadXy[1], hadTs, hadXy[0].length,
                "he had", "he had ", false, null, m1);
            check(hadRes != null && "had".equals(hadRes.first), "Legitimate repeat 'he had had' must not be spoiled, got " + (hadRes == null ? "null" : hadRes.first));

            // 14b. V3 dropped-start 'training' vs 'reasoning' ("We should gather more [r->a->i->n->i->n->g] data")
            String trCtx = "We should gather more";
            v2c.prepare(trCtx, 1);
            float[][] pTrain = synthSwipe(layoutC, "training");
            // Drop the leading 't' segment (simulating missing initial contact starting on 'r')
            int trDrop = Math.max(1, pTrain[0].length / 7);
            int trLen = pTrain[0].length - trDrop;
            float[] trx = Arrays.copyOfRange(pTrain[0], trDrop, pTrain[0].length);
            float[] try_ = Arrays.copyOfRange(pTrain[1], trDrop, pTrain[1].length);
            long[] trTs = new long[trLen];
            trTs[0] = 5600L;
            for (int i = 1; i < trLen; i++) trTs[i] = trTs[i - 1] + 14L; // uniform 14ms gap triggers omitted-start recovery
            V2Engine.Result trRes = v2c.recognize(layoutC, trx, try_, trTs, trLen, trCtx, trCtx + " ", false, null, m1);
            check(trRes != null && trRes.state != null, "trRes state");
            String trFinal = trRes.first;
            if (!"training".equals(trFinal)) {
                V2Engine.ReviewDecision trRev = v2c.reviewPrevious(trRes.state, "data", m1, m2);
                if (trRev != null && trRev.replacement != null) trFinal = trRev.replacement;
            }
            if (!"training".equals(trFinal)) {
                V2Engine.ReviewDecision trCl = v2c.reviewClause(trRes.state, trFinal,
                    V2Engine.parseHistory(trCtx), Collections.singletonList("data"));
                if (trCl != null && trCl.replacement != null) trFinal = trCl.replacement;
            }
            check("training".equals(trFinal),
                "Expected dropped-start 'training' before 'data' to resolve to 'training', got " + trFinal
                    + " (bar=" + Arrays.toString(trRes.bar) + ")");

            // 14c. LM-aware clause review & extreme-outlier rescue ("The weather looks cloudy today [marge/maybe] we should bring coats")
            //      plus clean suggestion-bar demotion of obscure extended noise & proper-noun possessive negative control!
            String mbCtx = "The weather looks cloudy today";
            v2c.prepare(mbCtx, 1);
            float[] mbCx = {layoutC.kx['m'-'a'], layoutC.kx['a'-'a']+0.4f, layoutC.kx['y'-'a']-0.5f, layoutC.kx['b'-'a']-0.8f, layoutC.kx['e'-'a']-0.4f};
            float[] mbCy = {layoutC.ky['m'-'a'], layoutC.ky['a'-'a'],      layoutC.ky['y'-'a']+0.3f, layoutC.ky['b'-'a']-0.9f, layoutC.ky['e'-'a']+0.9f};
            float[] mbX = new float[36], mbY = new float[36];
            long[] mbTs = new long[36]; mbTs[0] = 5700L;
            for (int i = 0; i < 36; i++) {
                float pos = i * 4f / 35f; int i0 = Math.min(4, (int)pos), i1 = Math.min(4, i0 + 1); float a = pos - i0;
                mbX[i] = mbCx[i0] + a * (mbCx[i1] - mbCx[i0]);
                mbY[i] = mbCy[i0] + a * (mbCy[i1] - mbCy[i0]);
                if (i > 0) mbTs[i] = mbTs[i - 1] + (i == 1 ? 45L : 14L);
            }
            V2Engine.Result mbRes = v2c.recognize(layoutC, mbX, mbY, mbTs, 36, mbCtx, mbCtx + " ", false, null, m1);
            check(mbRes != null && mbRes.state != null, "mbRes state");
            // Obscure extended noise ('matha', 'mathe', 'marthe') must be demoted out of top-4 suggestion chips!
            List<String> mbTop4 = Arrays.asList(Arrays.copyOf(mbRes.bar, Math.min(4, mbRes.bar.length)));
            check(!mbTop4.contains("matha") && !mbTop4.contains("mathe") && !mbTop4.contains("marthe"),
                "Obscure extended noise should be demoted out of top-4 bar, got " + mbTop4);
            String mbFinal = mbRes.first;
            if (!"maybe".equals(mbFinal)) {
                V2Engine.ReviewDecision mbCl = v2c.reviewClause(mbRes.state, mbRes.first,
                    V2Engine.parseHistory(mbCtx), Arrays.asList("we", "should", "bring", "coats"));
                if (mbCl != null && mbCl.replacement != null) mbFinal = mbCl.replacement;
            }
            check("maybe".equals(mbFinal),
                "Expected LM-aware extreme-outlier clause review to recover 'maybe', got " + mbFinal);
            // Negative control: genuine "I went over to mary's house yesterday evening" MUST stay "mary's"!
            v2c.prepare("I went over to", 1);
            float[][] pMarysNeg = synthSwipe(layoutC, "marys");
            long[] maryTs = new long[pMarysNeg[0].length]; maryTs[0] = 5750L;
            for (int i = 1; i < maryTs.length; i++) maryTs[i] = maryTs[i - 1] + (i == 1 ? 45L : 14L);
            V2Engine.Result maryNeg = v2c.recognize(layoutC, pMarysNeg[0], pMarysNeg[1], maryTs, pMarysNeg[0].length,
                "I went over to", "I went over to ", false, null, m1);
            check(maryNeg != null && "mary's".equals(maryNeg.first), "Expected genuine mary's, got " + (maryNeg == null ? "null" : maryNeg.first));
            V2Engine.ReviewDecision maryCl = v2c.reviewClause(maryNeg.state, maryNeg.first,
                V2Engine.parseHistory("I went over to"), Arrays.asList("house", "yesterday", "evening"));
            check(maryCl == null || maryCl.replacement == null,
                "Clause review must NOT spoil genuine mary's, got " + (maryCl == null ? "null" : maryCl.replacement));

            // 15. V3 Universal 29-key Danish neural swiping + 32k EN+DA Gemma-3 trie guidance + clause review + retry + RAM session memory
            Engine.Layout daLayout = eCustom.new Layout(false);
            V2Personal daPers = new V2Personal();
            long dt0 = 2_000_000L;
            // Verify HeadSnapshot mode isolation (1 -> 0 -> 2 updates mode cleanly)
            V2Engine.HeadSnapshot snapEn = v2c.prepare("det ved jeg", 1);
            V2Engine.HeadSnapshot snapBoth = v2c.prepare("det ved jeg", 0);
            V2Engine.HeadSnapshot snapDa = v2c.prepare("det ved jeg", 2);
            check(snapEn.mode == 1 && snapBoth.mode == 0 && snapDa.mode == 2,
                "HeadSnapshot mode switch failed: " + snapEn.mode + "/" + snapBoth.mode + "/" + snapDa.mode);
            check(snapDa.topDa.length >= 3 && "ikke".equals(eCustom.word[snapDa.topDa[0]]),
                "32k Gemma-3 expected 'ikke' #1 after 'det ved jeg', got "
                    + (snapDa.topDa.length > 0 ? eCustom.word[snapDa.topDa[0]] : "none"));

            // Universal 29-key Danish æ/ø/å native recognition check
            String[][] daUniversalPos = {
                {"vi skal ud og", "k\u00f8be"},
                {"jeg har et", "sp\u00f8rgsm\u00e5l"},
                {"vi ses i", "morgen"},
                {"det g\u00e5r rigtig", "godt"},
                {"kan du ikke", "sende"},
                {"hvad skal vi", "spise"},
            };
            for (String[] du : daUniversalPos) {
                v2c.prepare(du[0], 2);
                float[][] xy = synthSwipe(daLayout, du[1]);
                long[] ts = new long[xy[0].length];
                ts[0] = 5800L;
                for (int i = 1; i < ts.length; i++) ts[i] = ts[i - 1] + (i == 1 ? 45L : 14L);
                V2Engine.MotionResult ur = v2c.recognizeMotion(daLayout, xy[0], xy[1], ts, xy[0].length,
                    du[0], du[0] + " ", 2, true, daPers, dt0);
                check(ur != null && du[1].equals(ur.first),
                    "Universal 29-key Danish expected '" + du[1] + "' after '" + du[0] + "', got "
                        + (ur == null ? "null" : ur.first));
            }

            // Danish positive 1: "hvornår kommer du" [sloppy 'hjem' touching near j & ending midway m/n] + "i aften" -> resolves to "hjem"
            v2c.prepare("hvorn\u00e5r kommer du", 2);
            float[] hjCtrlX = new float[]{daLayout.kx['h'-'a'], daLayout.kx['j'-'a'], daLayout.kx['e'-'a'], 0.55f * daLayout.kx['m'-'a'] + 0.45f * daLayout.kx['n'-'a']};
            float[] hjCtrlY = new float[]{daLayout.ky['h'-'a'], daLayout.ky['j'-'a'], daLayout.ky['e'-'a'], daLayout.ky['m'-'a']};
            float[] hjx = new float[bn2], hjy = new float[bn2];
            for (int i = 0; i < bn2; i++) {
                float pos = i * 3f / (bn2 - 1f);
                int i0 = Math.min(3, (int) pos), i1 = Math.min(3, i0 + 1);
                float a = pos - i0;
                hjx[i] = hjCtrlX[i0] + a * (hjCtrlX[i1] - hjCtrlX[i0]);
                hjy[i] = hjCtrlY[i0] + a * (hjCtrlY[i1] - hjCtrlY[i0]);
            }
            V2Engine.MotionResult da1 = v2c.recognizeMotion(daLayout, hjx, hjy, hwTs, bn2,
                "hvorn\u00e5r kommer du", "hvorn\u00e5r kommer du ", 2, true, daPers, dt0);
            check(da1 != null && da1.state != null, "da1 state");
            String da1Fin = da1.first;
            if (!"hjem".equals(da1Fin)) {
                V2Engine.ReviewDecision daCl1 = v2c.reviewMotionClause(da1.state, da1.first,
                    V2Engine.parseHistory("hvorn\u00e5r kommer du"), Arrays.asList("i", "aften"));
                if (daCl1 != null && daCl1.replacement != null) da1Fin = daCl1.replacement;
            }
            check("hjem".equals(da1Fin), "Danish universal/clause expected 'hjem', got " + da1Fin);

            // Danish retry suppression: deleting da1.first -> immediate retry picks alternative (not da1.first!)
            String daRejected = da1.first;
            daPers.recordDelete("hvorn\u00e5r kommer du ", daRejected, dt0 + 500L);
            V2Engine.MotionResult daRetry = v2c.recognizeMotion(daLayout, hjx, hjy, hwTs, bn2,
                "hvorn\u00e5r kommer du", "hvorn\u00e5r kommer du ", 2, true, daPers, dt0 + 900L);
            check(daRetry != null && !daRejected.equals(daRetry.first) && daRetry.state.isRetried(),
                "Danish retry must suppress '" + daRejected + "', got " + (daRetry == null ? "null" : daRetry.first));

            // Danish positive 2: "vi skal lige" [adjacent k/l blend: købe/løbe] + "ind" -> resolves to "købe" (first pass or clause review)
            daPers.clearRetry();
            v2c.prepare("vi skal lige", 2);
            float[][] pKobe = synthSwipe(daLayout, "k\u00f8be"), pLobe = synthSwipe(daLayout, "l\u00f8be");
            float[] tlx = new float[bn2], tly = new float[bn2];
            for (int i = 0; i < bn2; i++) {
                float t = i / (float) (bn2 - 1);
                int ia = Math.min(pKobe[0].length - 1, Math.round(t * (pKobe[0].length - 1)));
                int ib = Math.min(pLobe[0].length - 1, Math.round(t * (pLobe[0].length - 1)));
                tlx[i] = 0.45f * pKobe[0][ia] + 0.55f * pLobe[0][ib];
                tly[i] = 0.45f * pKobe[1][ia] + 0.55f * pLobe[1][ib];
            }
            V2Engine.MotionResult da2 = v2c.recognizeMotion(daLayout, tlx, tly, hwTs, bn2,
                "vi skal lige", "vi skal lige ", 2, true, daPers, dt0 + 2000L);
            check(da2 != null && da2.state != null, "da2 state");
            String da2Fin = da2.first;
            if (!"k\u00f8be".equals(da2Fin)) {
                V2Engine.ReviewDecision daCl2 = v2c.reviewMotionClause(da2.state, da2.first,
                    V2Engine.parseHistory("vi skal lige"), Arrays.asList("ind", "til", "aftensmad"));
                if (daCl2 != null && daCl2.replacement != null) da2Fin = daCl2.replacement;
            }
            check("k\u00f8be".equals(da2Fin), "Danish clause review expected 'k\u00f8be' before 'ind til aftensmad', got " + da2Fin);

            // Danish negative controls MUST NOT spoil
            String[][] daNeg = {
                {"jeg skal ud og", "k\u00f8re", "en tur"},
                {"vi skal lige", "k\u00f8be", "ind"},
                {"han g\u00e5r", "hen", "til bilen"},
                {"jeg er", "ikke", "sikker"},
                {"det er", "snart", "jul"},
            };
            for (String[] dn : daNeg) {
                v2c.prepare(dn[0], 2);
                float[][] xy = synthSwipe(daLayout, dn[1]);
                long[] ts = new long[xy[0].length];
                ts[0] = 6000L;
                for (int i = 1; i < ts.length; i++) ts[i] = ts[i - 1] + (i == 1 ? 45L : 14L);
                V2Engine.MotionResult mr = v2c.recognizeMotion(daLayout, xy[0], xy[1], ts, xy[0].length,
                    dn[0], dn[0] + " ", 2, true, daPers, dt0 + 3000L);
                check(mr != null && dn[1].equals(mr.first), "Danish negative first-pass '" + dn[1] + "', got " + (mr == null ? "null" : mr.first));
                V2Engine.ReviewDecision nd = v2c.reviewMotionClause(mr.state, mr.first,
                    V2Engine.parseHistory(dn[0]), V2Engine.parseHistory(dn[2]));
                check(nd == null || nd.replacement == null,
                    "Danish clause review must NOT spoil '" + dn[1] + "', got " + (nd == null ? "null" : nd.replacement));
            }

            // Danish RAM-only OOV session word ("punktsky") works in Danish mode, scoped out of English mode, and hidden in private fields
            daPers.recordWord(eCustom, v2c.lexicon(), "punktsky", false, false, false, false, 2, dt0 + 4000L);
            daPers.recordWord(eCustom, v2c.lexicon(), "punktsky", false, false, false, false, 2, dt0 + 5000L);
            check(!daPers.snapshotSession(1, dt0 + 6000L).containsKey("punktsky"), "Danish-only session word must stay out of English snapshot");
            check(daPers.snapshotSession(2, dt0 + 6000L).containsKey("punktsky"), "Danish session word active in Danish snapshot");
            float[][] pkXy = synthSwipe(daLayout, "punktsky");
            long[] pkTs = new long[pkXy[0].length];
            pkTs[0] = 7000L;
            for (int i = 1; i < pkTs.length; i++) pkTs[i] = pkTs[i - 1] + (i == 1 ? 45L : 14L);
            V2Engine.MotionResult pkRes = v2c.recognizeMotion(daLayout, pkXy[0], pkXy[1], pkTs, pkXy[0].length,
                "vi bruger", "vi bruger ", 2, true, daPers, dt0 + 6000L);
            check(pkRes != null && "punktsky".equals(pkRes.first),
                "Danish OOV session word 'punktsky' expected first, got " + (pkRes == null ? "null" : pkRes.first));
            eCustom.personalize = false;
            V2Engine.MotionResult pkPriv = v2c.recognizeMotion(daLayout, pkXy[0], pkXy[1], pkTs, pkXy[0].length,
                "vi bruger", "vi bruger ", 2, true, daPers, dt0 + 6000L);
            check(pkPriv != null && !"punktsky".equals(pkPriv.first), "Private field must hide Danish session word 'punktsky'");
            eCustom.personalize = true;

        }
        System.out.println("PASS: V2EngineChecks (all V3 Flagship checks: Universal 29-key EN+DA neural swiping, 32k Gemma-3, dropped-start training/reasoning, EN+DA clause review, surprisal trigger, repeat guard, personal words, RAM session memory, retry suppression, privacy, universal ThumbCalibration)");
    }

    private static void runThumbCalibrationChecks(Engine.Layout layout, Engine.Layout daLayout) {
        ThumbCalibration cal = new ThumbCalibration();
        check(!cal.isActive(), "Cold-start ThumbCalibration must be inactive (zero-cost no-op)");
        float[] rawX = new float[]{layout.kx['t' - 'a'], layout.kx['h' - 'a'], layout.kx['e' - 'a']};
        float[] rawY = new float[]{layout.ky['t' - 'a'], layout.ky['h' - 'a'], layout.ky['e' - 'a']};
        float[] adjX = new float[3], adjY = new float[3];
        check(!cal.adjustPath(layout, rawX, rawY, 3, adjX, adjY), "adjustPath must return false during warmup");
        check("en_p_0".equals(ThumbCalibration.profileKey(true, false, 0)), "en portrait full key");
        check("da_l_2".equals(ThumbCalibration.profileKey(false, true, 2)), "da landscape right key");

        ThumbCalibration zeroCal = new ThumbCalibration();
        String[] calibWords = {"hello", "tomorrow", "people", "morning", "because", "please", "bridge", "fridge", "market", "garden"};
        for (int r = 0; r < 5; r++) {
            for (String cw : calibWords) {
                int k0 = cw.charAt(0) - 'a', k1 = cw.charAt(cw.length() - 1) - 'a';
                float x0 = layout.kx[k0] + ThumbCalibration.POP_SWIPE_SLOPE_X * (layout.kx[k0] - 5.0f);
                float y0 = layout.ky[k0] + ThumbCalibration.POP_SWIPE_DY + ThumbCalibration.POP_SWIPE_SLOPE_Y * (layout.ky[k0] - 1.98f);
                float x1 = layout.kx[k1] + ThumbCalibration.POP_SWIPE_SLOPE_X * (layout.kx[k1] - 5.0f);
                float y1 = layout.ky[k1] + ThumbCalibration.POP_SWIPE_DY + ThumbCalibration.POP_SWIPE_SLOPE_Y * (layout.ky[k1] - 1.98f);
                zeroCal.observeSwipeEndpoints(layout, cw, x0, y0, x1, y1, false);
            }
        }
        check(zeroCal.isActive(), "Zero-drift calibration should activate after warmup");
        float[] off = new float[2];
        zeroCal.offsetAt(layout, layout.kx['g' - 'a'], layout.ky['g' - 'a'], off);
        check(off[0] == 0f && off[1] == 0f, "Population-aligned zero-drift offset must be exact 0, got " + off[0] + "," + off[1]);
        check(!zeroCal.adjustPath(layout, rawX, rawY, 3, adjX, adjY), "Zero-drift adjustPath must fast-exit false");

        ThumbCalibration guardCal = new ThumbCalibration();
        int dropAccepted = guardCal.observeSwipeEndpoints(layout, "training",
            layout.kx['r' - 'a'], layout.ky['r' - 'a'],
            layout.kx['g' - 'a'] + 2.5f, layout.ky['g' - 'a'], false);
        check(dropAccepted == 0, "Missing-initial-contact start + huge outlier end must both be rejected, got " + dropAccepted);
        check(!guardCal.observeTap(layout, 'a', layout.kx['a' - 'a'] + 0.60f, layout.ky['a' - 'a']), "Far tap outlier rejected");

        ThumbCalibration rightThumb = new ThumbCalibration();
        for (int r = 0; r < 5; r++) {
            for (String cw : calibWords) {
                int k0 = cw.charAt(0) - 'a', k1 = cw.charAt(cw.length() - 1) - 'a';
                float x0 = layout.kx[k0] + ThumbCalibration.POP_SWIPE_SLOPE_X * (layout.kx[k0] - 5.0f) - 0.24f;
                float y0 = layout.ky[k0] + ThumbCalibration.POP_SWIPE_DY + ThumbCalibration.POP_SWIPE_SLOPE_Y * (layout.ky[k0] - 1.98f) - 0.20f;
                float x1 = layout.kx[k1] + ThumbCalibration.POP_SWIPE_SLOPE_X * (layout.kx[k1] - 5.0f) - 0.24f;
                float y1 = layout.ky[k1] + ThumbCalibration.POP_SWIPE_DY + ThumbCalibration.POP_SWIPE_SLOPE_Y * (layout.ky[k1] - 1.98f) - 0.20f;
                rightThumb.observeSwipeEndpoints(layout, cw, x0, y0, x1, y1, false);
            }
        }
        rightThumb.offsetAt(layout, layout.kx['h' - 'a'], layout.ky['h' - 'a'], off);
        check(off[0] < -0.14f && off[0] > -0.26f, "Right-thumb dx should converge cleanly, got " + off[0]);
        check(off[1] < -0.10f && off[1] > -0.22f, "High-reach dy should converge cleanly, got " + off[1]);

        ThumbCalibration extremeCal = new ThumbCalibration();
        for (int r = 0; r < 60; r++) {
            extremeCal.observeSwipeEndpoints(layout, "people",
                layout.kx['p' - 'a'] + 0.55f, layout.ky['p' - 'a'] - 0.55f,
                layout.kx['e' - 'a'] + 0.55f, layout.ky['e' - 'a'] - 0.55f, true);
        }
        extremeCal.offsetAt(layout, layout.kx['p' - 'a'], layout.ky['p' - 'a'], off);
        check(off[0] <= 0.2801f && off[0] >= 0.24f, "X offset must clamp at <=+0.28, got " + off[0]);
        check(off[1] >= -0.2401f && off[1] <= -0.20f, "Y offset must clamp at >=-0.24, got " + off[1]);

        ThumbCalibration daCal = new ThumbCalibration();
        for (int r = 0; r < 35; r++) {
            daCal.observeTap(daLayout, 'å', daLayout.kx[28] + 0.20f, daLayout.ky[28] + ThumbCalibration.POP_TAP_DY - 0.16f);
            daCal.observeTap(daLayout, 'æ', daLayout.kx[26] + 0.20f, daLayout.ky[26] + ThumbCalibration.POP_TAP_DY - 0.16f);
        }
        String enc = daCal.encode();
        ThumbCalibration daDec = new ThumbCalibration();
        check(daDec.decode(enc), "ThumbCalibration decode must succeed");
        float[] offOrig = new float[2], offDec = new float[2];
        daCal.offsetAt(daLayout, daLayout.kx[28], daLayout.ky[28], offOrig);
        daDec.offsetAt(daLayout, daLayout.kx[28], daLayout.ky[28], offDec);
        check(Math.abs(offOrig[0] - offDec[0]) < 1e-3f && Math.abs(offOrig[1] - offDec[1]) < 1e-3f,
            "Danish encode/decode mismatch: " + Arrays.toString(offOrig) + " vs " + Arrays.toString(offDec));
        check(offOrig[0] > 0.08f && offOrig[1] < -0.05f, "Danish offset should be active, got " + Arrays.toString(offOrig));
        check(!daDec.decode("corrupt_data"), "Corrupt string must cleanly fail decode");
        check(!daDec.isActive() && daDec.totalHits() == 0, "Failed decode must leave clean empty state");
    }
}
