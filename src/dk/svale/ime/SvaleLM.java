package dk.svale.ime;

import java.io.Closeable;
import java.io.IOException;
import java.util.Arrays;

/** Native zero-STL C++17 KV-cached Transformer LM (SVLM v1: Gemma-3-270M trimmed 24k BPE).
 *  Supports zero-copy POSIX mmap from Android APK assets, instant 0.0005 ms single-token lookup,
 *  3 ms prefix advance, zero-cost 1-word checkpoint rewind, and batched multi-branch lookahead. */
final class SvaleLM implements Closeable {
    private static volatile boolean libLoaded;

    static synchronized void loadSystemLibrary() {
        if (libLoaded) return;
        System.loadLibrary("svale_lm");
        libLoaded = true;
    }

    static synchronized void loadLibrary(String dllPath) {
        if (libLoaded) return;
        System.load(dllPath);
        libLoaded = true;
    }

    private static native long nativeLoad(String path, int nThreads);
    private static native long nativeLoadFd(int fd, long offset, long length, int nThreads);
    private static native void nativeFree(long modelHandle);
    private static native long nativeCtxCreate(long modelHandle);
    private static native void nativeCtxFree(long ctxHandle);
    private static native void nativeReset(long ctxHandle);
    private static native void nativeSaveCheckpoint(long ctxHandle);
    private static native boolean nativeRestoreCheckpoint(long ctxHandle);
    private static native int nativeVocabSize(long modelHandle);
    private static native int nativeTokenize(long modelHandle, String utf8, int[] outIds);
    private static native void nativeAdvance(long ctxHandle, int[] toks, int n, boolean computeLps);
    private static native void nativeGetLogprobs(long ctxHandle, float[] outLps);
    private static native void nativeScoreBranches(
        long ctxHandle, int[] flatToks, int[] offsets, int nBranches, float[] outLps);

    private long modelHandle;
    final int vocabSize;

    SvaleLM(String svlmPath, int nThreads) throws IOException {
        if (!libLoaded) throw new IllegalStateException("Call SvaleLM.loadLibrary() first");
        modelHandle = nativeLoad(svlmPath, nThreads);
        if (modelHandle == 0) throw new IOException("Failed to load SVLM: " + svlmPath);
        vocabSize = nativeVocabSize(modelHandle);
    }

    SvaleLM(int fd, long offset, long length, int nThreads) throws IOException {
        loadSystemLibrary();
        modelHandle = nativeLoadFd(fd, offset, length, nThreads);
        if (modelHandle == 0) throw new IOException("Failed to mmap SVLM from asset fd");
        vocabSize = nativeVocabSize(modelHandle);
    }

    int tokenize(String text, int[] buf) {
        return nativeTokenize(modelHandle, text, buf);
    }

    int[] tokenize(String text) {
        int[] buf = new int[256];
        int n = nativeTokenize(modelHandle, text, buf);
        return Arrays.copyOf(buf, n);
    }

    Session newSession() throws IOException {
        long ch = nativeCtxCreate(modelHandle);
        if (ch == 0) throw new IOException("Failed to create SVLM context");
        return new Session(ch);
    }

    @Override
    public void close() {
        if (modelHandle != 0) {
            nativeFree(modelHandle);
            modelHandle = 0;
        }
    }

    final class Session implements Closeable {
        private long ctxHandle;
        final float[] prefixLps;

        Session(long ch) {
            this.ctxHandle = ch;
            this.prefixLps = new float[vocabSize];
            refreshLogprobs();
        }

        void reset() {
            nativeReset(ctxHandle);
            refreshLogprobs();
        }

        void saveCheckpoint() {
            nativeSaveCheckpoint(ctxHandle);
        }

        boolean restoreCheckpoint() {
            boolean ok = nativeRestoreCheckpoint(ctxHandle);
            if (ok) refreshLogprobs();
            return ok;
        }

        void advance(int[] toks, int n, boolean computeLps) {
            if (n > 0) nativeAdvance(ctxHandle, toks, n, computeLps);
            if (computeLps) refreshLogprobs();
        }

        void refreshLogprobs() {
            nativeGetLogprobs(ctxHandle, prefixLps);
        }

        void scoreBranches(int[] flatToks, int[] offsets, int nBranches, float[] outLps) {
            if (nBranches <= 0) return;
            nativeScoreBranches(ctxHandle, flatToks, offsets, nBranches, outLps);
        }

        @Override
        public void close() {
            if (ctxHandle != 0) {
                nativeCtxFree(ctxHandle);
                ctxHandle = 0;
            }
        }
    }
}
