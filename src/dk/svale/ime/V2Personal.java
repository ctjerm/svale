package dk.svale.ime;

import java.util.*;
import static java.lang.Math.*;

/** RAM-only, privacy-bounded personalization state for Svale V2:
 *  1) Delete-and-reswipe retry suppression (10 s TTL, anchor-scoped, anti-ping-pong up to 4 rejected words).
 *  2) Short-term conversation/session vocabulary (64-word LRU, 15 min TTL, tentative vs confirmed OOV tiers).
 *  Never writes to disk and is bypassed whenever Engine.personalize is false (private/password/incognito fields). */
final class V2Personal {
    static final long RETRY_TTL_MS = 10_000L;
    static final long SESSION_TTL_MS = 15L * 60L * 1000L; // 15 minutes
    static final double SESSION_HALF_LIFE_SEC = 420.0;    // 7 minutes
    static final int MAX_SESSION_WORDS = 64;
    static final int MAX_RETRY_WORDS = 4;
    static final int COMMON_FREQ_CUTOFF = 105;

    static long nowMs() {
        return System.nanoTime() / 1_000_000L;
    }

    /** Immutable snapshot of an active session word passed lock-free into V2Engine.recognize(). */
    static final class SessionWord {
        final String lower;
        final String surface;
        final int uses;
        final boolean confirmed;
        final boolean oov;
        final int langMask;
        final long lastUsedMs;

        SessionWord(String lower, String surface, int uses, boolean confirmed, boolean oov, int langMask, long lastUsedMs) {
            this.lower = lower;
            this.surface = surface;
            this.uses = uses;
            this.confirmed = confirmed;
            this.oov = oov;
            this.langMask = langMask;
            this.lastUsedMs = lastUsedMs;
        }

        boolean matchesMode(int mode) {
            int mask = mode == 0 ? 3 : mode;
            return (langMask & mask) != 0;
        }

        float decay(long nowMs) {
            long ageMs = max(0L, nowMs - lastUsedMs);
            if (ageMs >= SESSION_TTL_MS) return 0f;
            double ageSec = ageMs / 1000.0;
            return (float) pow(0.5, ageSec / SESSION_HALF_LIFE_SEC);
        }
    }

    private static final class MutableEntry {
        final String lower;
        String surface;
        int uses;
        boolean confirmed;
        final boolean oov;
        int langMask;
        long lastUsedMs;

        MutableEntry(String lower, String surface, int uses, boolean confirmed, boolean oov, int langMask, long lastUsedMs) {
            this.lower = lower;
            this.surface = surface;
            this.uses = uses;
            this.confirmed = confirmed;
            this.oov = oov;
            this.langMask = langMask;
            this.lastUsedMs = lastUsedMs;
        }

        SessionWord freeze() {
            return new SessionWord(lower, surface, uses, confirmed, oov, langMask, lastUsedMs);
        }
    }

    /** Tracks incremental character-by-character Backspace erasing of lastWord independently of CorrectionMemory. */
    private static final class EraseTrack {
        final String anchor;
        final String word;
        String remaining;
        final long startedMs;

        EraseTrack(String anchor, String word, long startedMs) {
            this.anchor = anchor;
            this.word = word;
            this.remaining = word;
            this.startedMs = startedMs;
        }
    }

    private final Object lock = new Object();
    private final LinkedHashMap<String, MutableEntry> session = new LinkedHashMap<>(64, 0.75f, true);
    private String retryAnchor = null;
    private final LinkedHashSet<String> retryRejected = new LinkedHashSet<>(8);
    private long retryExpiresMs = 0L;
    private EraseTrack eraseTrack = null;

    static String anchorKey(String before) {
        if (before == null || before.isEmpty()) return "";
        int end = before.length();
        while (end > 0 && Character.isWhitespace(before.charAt(end - 1))) end--;
        int start = max(0, end - 64);
        return before.substring(start, end);
    }

    private static boolean allCaps(String s) {
        boolean hasLetter = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isLetter(c)) {
                hasLetter = true;
                if (!Character.isUpperCase(c)) return false;
            }
        }
        return hasLetter;
    }

    private static boolean hasIntentionalCase(String raw, boolean sentenceStart) {
        if (raw.length() < 2) return false;
        if (allCaps(raw)) return true;
        // Mixed-case (camelCase / McDonald) always intentional
        for (int i = 1; i < raw.length(); i++) {
            if (Character.isUpperCase(raw.charAt(i))) return true;
        }
        // Leading capital mid-sentence (e.g. "talk to Mikkel") is intentional
        return !sentenceStart && Character.isUpperCase(raw.charAt(0));
    }

    private static boolean validSessionToken(String lower, boolean oov) {
        if (lower.length() < 2 || lower.length() > 23) return false;
        if (Motion.letters(lower) < 2) return false;
        if (oov) {
            for (int i = 0; i < lower.length(); i++) {
                if (Engine.LETTERS.indexOf(lower.charAt(i)) < 0) return false;
            }
            return true;
        }
        return SpellingSearch.word(lower);
    }

    /** Record a word deleted right at cursor anchor `beforeDeleted` so an immediate re-swipe avoids repeating it. */
    void recordDelete(String beforeDeleted, String deletedWord, long nowMs) {
        if (deletedWord == null) return;
        String w = deletedWord.trim().toLowerCase(Locale.ROOT);
        // Strip leading/trailing punctuation if any
        int a = 0, b = w.length();
        while (a < b && !Engine.letter(w.charAt(a))) a++;
        while (b > a && !Engine.letter(w.charAt(b - 1))) b--;
        if (b - a < 2 || b - a > 23) return;
        w = w.substring(a, b);
        String anchor = anchorKey(beforeDeleted);
        String folded = V2Orthography.fold(w);
        synchronized (lock) {
            if (retryAnchor != null && nowMs <= retryExpiresMs && retryAnchor.equals(anchor)) {
                if (retryRejected.size() < MAX_RETRY_WORDS * 2) {
                    retryRejected.add(w);
                    if (!folded.equals(w)) retryRejected.add(folded);
                }
            } else {
                retryAnchor = anchor;
                retryRejected.clear();
                retryRejected.add(w);
                if (!folded.equals(w)) retryRejected.add(folded);
            }
            retryExpiresMs = nowMs + RETRY_TTL_MS;
        }
    }

    /** Called on character-by-character Backspace before deleting one char from `before`.
     *  Returns the anchor left behind when the full tracked word finishes erasing, else null. */
    String onCharDelete(String before, String lastWord, long nowMs) {
        if (before == null || before.isEmpty()) {
            clearEraseTrack();
            return null;
        }
        synchronized (lock) {
            if (eraseTrack != null) {
                if (nowMs - eraseTrack.startedMs > RETRY_TTL_MS || eraseTrack.remaining.isEmpty()) {
                    eraseTrack = null;
                } else {
                    String expected = eraseTrack.anchor + eraseTrack.remaining;
                    boolean match = before.endsWith(expected) || (eraseTrack.anchor.length() >= 64 && before.endsWith(eraseTrack.remaining));
                    if (!match) {
                        eraseTrack = null;
                    }
                }
            }
            if (eraseTrack == null && lastWord != null && lastWord.length() >= 2 && before.endsWith(lastWord)) {
                String anchor = before.substring(0, before.length() - lastWord.length());
                eraseTrack = new EraseTrack(anchor, lastWord, nowMs);
            }
            if (eraseTrack == null) return null;
            eraseTrack.remaining = eraseTrack.remaining.substring(0, eraseTrack.remaining.length() - 1);
            if (eraseTrack.remaining.isEmpty()) {
                String finishedWord = eraseTrack.word;
                String finishedAnchor = eraseTrack.anchor;
                eraseTrack = null;
                recordDelete(finishedAnchor, finishedWord, nowMs);
                return finishedAnchor;
            }
            return null;
        }
    }

    void clearEraseTrack() {
        synchronized (lock) {
            eraseTrack = null;
        }
    }

    /** Return active retry rejections if the current cursor anchor matches and TTL hasn't expired. */
    Set<String> activeRejections(String beforeText, long nowMs) {
        synchronized (lock) {
            if (retryAnchor == null || retryRejected.isEmpty()) return Collections.emptySet();
            if (nowMs > retryExpiresMs) {
                retryAnchor = null;
                retryRejected.clear();
                return Collections.emptySet();
            }
            if (!retryAnchor.equals(anchorKey(beforeText))) return Collections.emptySet();
            return Collections.unmodifiableSet(new LinkedHashSet<>(retryRejected));
        }
    }

    /** True if `before` still sits at the active retry anchor or mid-word erase track (so delayed selection callbacks don't clear it). */
    boolean matchesAnchorOrErase(String before, long nowMs) {
        if (before == null) return false;
        synchronized (lock) {
            if (eraseTrack != null && nowMs - eraseTrack.startedMs <= RETRY_TTL_MS && !eraseTrack.remaining.isEmpty()) {
                String expected = eraseTrack.anchor + eraseTrack.remaining;
                if (before.endsWith(expected) || (eraseTrack.anchor.length() >= 64 && before.endsWith(eraseTrack.remaining))) {
                    return true;
                }
            }
            return retryAnchor != null && nowMs <= retryExpiresMs && !retryRejected.isEmpty()
                && retryAnchor.equals(anchorKey(before));
        }
    }

    void clearRetry() {
        synchronized (lock) {
            retryAnchor = null;
            retryRejected.clear();
            retryExpiresMs = 0L;
            eraseTrack = null;
        }
    }

    /** Record a word used/confirmed in a non-private field into RAM-only session memory. */
    void recordWord(Engine e, WordIndex lexicon, String rawWord, boolean explicitConfirm,
                    boolean keepSpelling, boolean sentenceStart, long nowMs) {
        recordWord(e, lexicon, rawWord, explicitConfirm, keepSpelling, sentenceStart, false, 1, nowMs);
    }

    void recordWord(Engine e, WordIndex lexicon, String rawWord, boolean explicitConfirm,
                    boolean keepSpelling, boolean sentenceStart, boolean fromSwipe, long nowMs) {
        recordWord(e, lexicon, rawWord, explicitConfirm, keepSpelling, sentenceStart, fromSwipe, 1, nowMs);
    }

    void recordWord(Engine e, WordIndex lexicon, String rawWord, boolean explicitConfirm,
                    boolean keepSpelling, boolean sentenceStart, boolean fromSwipe, int mode, long nowMs) {
        if (e == null || !e.personalize || rawWord == null) return;
        String raw = rawWord.trim();
        if (raw.length() < 2 || raw.length() > 23) return;
        String lower = raw.toLowerCase(Locale.ROOT);
        int id = e.id(lower);
        int freq = id > 0 ? e.freq(id, mode) : 0;
        boolean isCustom = e.custom.containsKey(lower);
        boolean oov = !isCustom && freq == 0;
        int mask = mode == 0 ? 3 : mode;

        if (!validSessionToken(lower, oov)) return;
        // Never self-reinforce OOV or ultra-rare hallucinations from automatic swipes; OOV words enter only via explicit user input.
        if (fromSwipe && !isCustom && freq < 40) return;
        // Skip ultra-common words so the 64-slot session cache stays dedicated to names, jargon, and topic words.
        if (!isCustom && !explicitConfirm && freq >= COMMON_FREQ_CUTOFF) return;
        // Reject obvious 1-edit typos of common words (like "teh" -> "the") unless explicitly kept or capitalized.
        if (!isCustom && !explicitConfirm && !keepSpelling && !hasIntentionalCase(raw, sentenceStart)
                && e.autocorrect(lower, "", mode) != 0) {
            return;
        }
        if (oov) {
            // 2-letter OOV requires explicit confirm, keepSpelling, or all-caps acronym (e.g., AI, UI, PC)
            if (lower.length() < 3 && !explicitConfirm && !keepSpelling && !allCaps(raw)) return;
        }

        boolean intentional = hasIntentionalCase(raw, sentenceStart);
        synchronized (lock) {
            pruneLocked(nowMs);
            MutableEntry cur = session.get(lower);
            if (cur == null) {
                if (session.size() >= MAX_SESSION_WORDS) {
                    Iterator<Map.Entry<String, MutableEntry>> it = session.entrySet().iterator();
                    if (it.hasNext()) { it.next(); it.remove(); }
                }
                boolean conf = !oov || explicitConfirm || keepSpelling;
                String surf = intentional ? raw : lower;
                session.put(lower, new MutableEntry(lower, surf, 1, conf, oov, mask, nowMs));
            } else {
                cur.uses = min(16, cur.uses + 1);
                cur.langMask |= mask;
                cur.lastUsedMs = nowMs;
                if (explicitConfirm || keepSpelling || cur.uses >= 2) cur.confirmed = true;
                if (intentional) cur.surface = raw;
            }
        }
    }

    /** Remove a word from session memory (e.g. if the user explicitly deletes/undoes it). */
    void forgetWord(String rawWord) {
        if (rawWord == null) return;
        String lower = rawWord.trim().toLowerCase(Locale.ROOT);
        synchronized (lock) {
            session.remove(lower);
        }
    }

    /** Optional intentional casing remembered in this session (e.g., "LLM", "Mikkel"). */
    String preferredSurface(String lower, long nowMs) {
        if (lower == null || lower.isEmpty()) return null;
        synchronized (lock) {
            MutableEntry cur = session.get(lower);
            if (cur == null) return null;
            if (nowMs - cur.lastUsedMs >= SESSION_TTL_MS) {
                session.remove(lower);
                return null;
            }
            return cur.surface.equals(cur.lower) ? null : cur.surface;
        }
    }

    boolean hasActive(long nowMs) {
        synchronized (lock) {
            if (retryAnchor != null && nowMs <= retryExpiresMs && !retryRejected.isEmpty()) return true;
            pruneLocked(nowMs);
            return !session.isEmpty();
        }
    }

    /** Snapshot active session words for lock-free UI-thread recognition. */
    Map<String, SessionWord> snapshotSession(long nowMs) {
        return snapshotSession(1, nowMs);
    }

    Map<String, SessionWord> snapshotSession(int mode, long nowMs) {
        synchronized (lock) {
            pruneLocked(nowMs);
            if (session.isEmpty()) return Collections.emptyMap();
            int mask = mode == 0 ? 3 : mode;
            Map<String, SessionWord> copy = new LinkedHashMap<>(session.size() * 2);
            for (MutableEntry e : session.values()) {
                if ((e.langMask & mask) != 0) copy.put(e.lower, e.freeze());
            }
            return copy;
        }
    }

    private void pruneLocked(long nowMs) {
        Iterator<Map.Entry<String, MutableEntry>> it = session.entrySet().iterator();
        while (it.hasNext()) {
            MutableEntry e = it.next().getValue();
            if (nowMs - e.lastUsedMs >= SESSION_TTL_MS) it.remove();
        }
    }

    void clearAll() {
        synchronized (lock) {
            session.clear();
            retryAnchor = null;
            retryRejected.clear();
            retryExpiresMs = 0L;
            eraseTrack = null;
        }
    }
}
