package dk.svale.ime;

import java.io.DataInputStream;
import java.io.IOException;
import static java.lang.Math.*;

/** Compact 2-layer Cross-Candidate Attention SetRanker (SVS2) for competing swipe spellings.
 *  Replaces independent MLP ranking so all K <= 24 candidates compare acoustics, PathMatcher
 *  geometry, and Gemma-3-270M LM evidence directly (~0.9 ms pure Java, zero allocations). */
final class SetRanker {
    private static final int MAX_K = 24;

    private static float[] readF32(DataInputStream d, int n) throws IOException {
        float[] a = new float[n];
        for (int i = 0; i < n; i++) {
            float v = d.readFloat();
            if (!Float.isFinite(v)) throw new IOException("Nonfinite SetRanker weight at " + i);
            a[i] = v;
        }
        return a;
    }

    private static final class Lin {
        final int in, out;
        final float[] w, b;
        Lin(DataInputStream d, int in, int out) throws IOException {
            this.in = in; this.out = out;
            this.w = readF32(d, out * in);
            this.b = readF32(d, out);
        }
        void applyRow(float[] x, float[] y, boolean add) {
            int k = 0;
            for (int o = 0; o < out; o++) {
                float s = b[o];
                for (int i = 0; i < in; i++) s += w[k++] * x[i];
                y[o] = add ? (y[o] + s) : s;
            }
        }
    }

    private static final class LN {
        final int dim;
        final float[] w, b;
        LN(DataInputStream d, int dim) throws IOException {
            this.dim = dim;
            this.w = readF32(d, dim);
            this.b = readF32(d, dim);
        }
        void applyRow(float[] x, float[] y) {
            float m = 0f;
            for (int i = 0; i < dim; i++) m += x[i];
            m /= dim;
            float v = 0f;
            for (int i = 0; i < dim; i++) { float t = x[i] - m; v += t * t; }
            float inv = 1f / (float) sqrt(v / dim + 1e-5f);
            for (int i = 0; i < dim; i++) y[i] = (x[i] - m) * inv * w[i] + b[i];
        }
    }

    private static final class Block {
        final LN n1, n2;
        final Lin qkv, proj, mlp1, mlp2;
        Block(DataInputStream d, int dim, int mlp) throws IOException {
            n1 = new LN(d, dim);
            qkv = new Lin(d, dim, 3 * dim);
            proj = new Lin(d, dim, dim);
            n2 = new LN(d, dim);
            mlp1 = new Lin(d, dim, mlp);
            mlp2 = new Lin(d, mlp, dim);
        }
    }

    final int inputs, dim, heads, layers, mlpDim;
    private final float[] mean, scale;
    private final Lin in1, in2, scoreHead, absentHead;
    private final LN inLn, outLn;
    private final Block[] blocks;

    private final float[] xBuf, tmp1, tmp2, mlpBuf, absIn, one = new float[1];
    private final float[][] h, xn, qkv, att;
    private final float[] sc = new float[MAX_K];

    SetRanker(DataInputStream d, int expectedInputs) throws IOException {
        inputs = d.readInt();
        dim = d.readInt();
        heads = d.readInt();
        layers = d.readInt();
        mlpDim = d.readInt();
        if (inputs != expectedInputs || dim < 16 || dim > 256 || dim % heads != 0 || layers < 1 || layers > 6) {
            throw new IOException("Bad SetRanker header: " + inputs + "/" + dim + "/" + heads + "/" + layers);
        }
        mean = readF32(d, inputs);
        scale = readF32(d, inputs);
        in1 = new Lin(d, inputs, dim);
        inLn = new LN(d, dim);
        in2 = new Lin(d, dim, dim);
        blocks = new Block[layers];
        for (int l = 0; l < layers; l++) blocks[l] = new Block(d, dim, mlpDim);
        outLn = new LN(d, dim);
        scoreHead = new Lin(d, dim, 1);
        absentHead = new Lin(d, 3 * dim, 1);

        xBuf = new float[inputs];
        tmp1 = new float[dim];
        tmp2 = new float[dim];
        mlpBuf = new float[mlpDim];
        absIn = new float[3 * dim];
        h = new float[MAX_K][dim];
        xn = new float[MAX_K][dim];
        qkv = new float[MAX_K][3 * dim];
        att = new float[MAX_K][dim];
    }

    private static float silu(float x) {
        return x / (1f + (float) exp(-x));
    }

    float[] check(float[][] features) {
        int n = min(features.length, MAX_K);
        for (int r = 0; r < n; r++) {
            float[] fr = features[r];
            for (int j = 0; j < inputs; j++) {
                float v = (fr[j] - mean[j]) * scale[j];
                xBuf[j] = v < -8f ? -8f : (v > 8f ? 8f : v);
            }
            in1.applyRow(xBuf, tmp1, false);
            inLn.applyRow(tmp1, tmp2);
            for (int j = 0; j < dim; j++) tmp2[j] = silu(tmp2[j]);
            in2.applyRow(tmp2, h[r], false);
        }

        int hd = dim / heads;
        float attnScale = 1f / (float) sqrt(hd);
        for (int l = 0; l < layers; l++) {
            Block b = blocks[l];
            for (int r = 0; r < n; r++) {
                b.n1.applyRow(h[r], xn[r]);
                b.qkv.applyRow(xn[r], qkv[r], false);
            }
            for (int r = 0; r < n; r++) {
                float[] qr = qkv[r];
                float[] ar = att[r];
                for (int head = 0; head < heads; head++) {
                    int ho = head * hd;
                    float peak = -1e30f;
                    for (int j = 0; j < n; j++) {
                        float[] kj = qkv[j];
                        float dot = 0f;
                        for (int k = 0; k < hd; k++) dot += qr[ho + k] * kj[dim + ho + k];
                        float s = dot * attnScale;
                        sc[j] = s;
                        if (s > peak) peak = s;
                    }
                    float den = 0f;
                    for (int j = 0; j < n; j++) {
                        float e = (float) exp(sc[j] - peak);
                        sc[j] = e;
                        den += e;
                    }
                    float inv = 1f / den;
                    for (int k = 0; k < hd; k++) ar[ho + k] = 0f;
                    for (int j = 0; j < n; j++) {
                        float wj = sc[j] * inv;
                        float[] vj = qkv[j];
                        for (int k = 0; k < hd; k++) ar[ho + k] += wj * vj[2 * dim + ho + k];
                    }
                }
                b.proj.applyRow(ar, h[r], true);
            }
            for (int r = 0; r < n; r++) {
                b.n2.applyRow(h[r], xn[r]);
                b.mlp1.applyRow(xn[r], mlpBuf, false);
                for (int j = 0; j < mlpDim; j++) mlpBuf[j] = silu(mlpBuf[j]);
                b.mlp2.applyRow(mlpBuf, h[r], true);
            }
        }

        float[] logits = new float[n + 1];
        for (int r = 0; r < n; r++) {
            outLn.applyRow(h[r], xn[r]);
            scoreHead.applyRow(xn[r], one, false);
            logits[r] = one[0];
        }
        float invN = 1f / max(1, n);
        for (int j = 0; j < dim; j++) {
            absIn[j] = xn[0][j];
            float sum = 0f, mx = -1e30f;
            for (int r = 0; r < n; r++) {
                float v = xn[r][j];
                sum += v;
                if (v > mx) mx = v;
            }
            absIn[dim + j] = sum * invN;
            absIn[2 * dim + j] = mx;
        }
        absentHead.applyRow(absIn, one, false);
        logits[n] = one[0];
        return logits;
    }
}
