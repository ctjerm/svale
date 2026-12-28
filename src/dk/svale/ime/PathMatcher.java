package dk.svale.ime;

import java.io.Closeable;
import java.io.IOException;
import java.util.Locale;

/** Native zero-STL C++17 PathWordMatcher-Mini (SVM1 26-key & SVM2 29-key universal) cross-attention
 *  geometric verifier. Reuses SvaleConformer-192's (64, W) hidden embeddings + (64, L) key distances directly. */
final class PathMatcher implements Closeable {
    private static volatile boolean libLoaded;

    static synchronized void loadSystemLibrary() {
        if (libLoaded) return;
        System.loadLibrary("svale_matcher_mini");
        libLoaded = true;
    }

    static synchronized void loadLibrary(String dllPath) {
        if (libLoaded) return;
        System.load(dllPath);
        libLoaded = true;
    }

    private static native long nativeLoad(String path);
    private static native long nativeLoadFd(int fd, long offset, long length);
    private static native void nativeFree(long handle);
    private static native int nativeLetters(long handle);
    private static native boolean nativeScore(
        long handle, float[] hConf, float[] dist26, float[] path64,
        int[] flatCids, int[] offsets, int k, float[] outScores);
    private static native boolean nativeScoreLayout(
        long handle, float[] hConf, float[] dist, float[] path64,
        float[] kx, float[] ky, float cols,
        int[] flatCids, int[] offsets, int k, float[] outScores);

    private long handle;
    final int letters;
    private final int[] flatBuf = new int[32 * 24];
    private final int[] offBuf = new int[33];

    PathMatcher(String svmPath) throws IOException {
        if (!libLoaded) throw new IllegalStateException("Call PathMatcher.loadLibrary() first");
        handle = nativeLoad(svmPath);
        if (handle == 0) throw new IOException("Failed to load SVM model: " + svmPath);
        int l = nativeLetters(handle);
        letters = l > 0 ? l : 26;
    }

    PathMatcher(int fd, long offset, long length) throws IOException {
        loadSystemLibrary();
        handle = nativeLoadFd(fd, offset, length);
        if (handle == 0) throw new IOException("Failed to load SVM model from asset fd");
        int l = nativeLetters(handle);
        letters = l > 0 ? l : 26;
    }

    void score(float[] hConf, float[] dist, float[] path64, String[] words, int k, float[] outScores) {
        score(null, hConf, dist, path64, words, k, outScores);
    }

    void score(Engine.Layout layout, float[] hConf, float[] dist, float[] path64, String[] words, int k, float[] outScores) {
        if (k <= 0) return;
        int pos = 0;
        offBuf[0] = 0;
        for (int i = 0; i < k; i++) {
            String w = words[i].toLowerCase(Locale.ROOT);
            int added = 0;
            for (int j = 0; j < w.length() && added < 24; j++) {
                int idx = Engine.LETTERS.indexOf(w.charAt(j));
                if (idx >= 0 && idx < letters) {
                    flatBuf[pos++] = idx + 1;
                    added++;
                }
            }
            offBuf[i + 1] = pos;
        }
        boolean ok;
        if (layout != null) {
            float cols = layout.english ? 10.0f : 11.0f;
            ok = nativeScoreLayout(handle, hConf, dist, path64, layout.kx, layout.ky, cols, flatBuf, offBuf, k, outScores);
        } else {
            ok = nativeScore(handle, hConf, dist, path64, flatBuf, offBuf, k, outScores);
        }
        if (!ok) {
            throw new IllegalStateException("PathMatcher nativeScore failed");
        }
    }

    @Override
    public void close() {
        if (handle != 0) {
            nativeFree(handle);
            handle = 0;
        }
    }
}
