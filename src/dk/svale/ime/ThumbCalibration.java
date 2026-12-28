package dk.svale.ime;

import java.util.Arrays;
import java.util.Locale;

/**
 * Universal on-device biomechanical thumb-offset calibration.
 *
 * <p>Pure Java (zero Android dependencies) shared between the Android IME and desktop
 * verification suites. Adapts automatically to ANY user's phone size, case edge, thumb
 * posture, grip, and layout (portrait/landscape, full/left/right dock, 10-col English
 * vs 11-col Danish) with zero setup:
 * <ul>
 *   <li>Measures each user's deviation relative to the <em>population-average human touch
 *       centroid</em> (so ordinary users whose touches already match the recognizer's human
 *       training manifold receive exact 0.000 adjustment and zero regression).</li>
 *   <li>Learns a low-variance 4-parameter ergonomic field (global shift + linear horizontal/
 *       vertical reach stretch) plus heavily regularized per-key residuals.</li>
 *   <li>Applies L1 soft-threshold deadzones so small sampling noise never perturbs clean
 *       swipes, while genuine systematic drift (thumb shift, tall/wide phone stretch,
 *       one-handed reach) is smoothly corrected.</li>
 *   <li>Strictly clamped to +/-0.28x, +/-0.24y key units; stores only anonymous geometric
 *       parameters (zero words, zero trajectories).</li>
 * </ul>
 */
public final class ThumbCalibration {
    static final int KEYS = 29;
    static final float MAX_DX = 0.28f;
    static final float MAX_DY = 0.24f;
    static final float STORE_CLAMP = 0.42f;
    static final float MAX_SLOPE_X = 0.045f;
    static final float MAX_SLOPE_Y = 0.065f;
    static final float TAP_GATE_X = 0.48f;
    static final float TAP_GATE_Y = 0.55f;
    static final float SWIPE_GATE_X = 0.72f;
    static final float SWIPE_GATE_Y = 0.72f;
    static final float HUBER_STEP = 0.50f;
    static final int WARMUP_MIN = 16;
    static final int WARMUP_SPAN = 40;

    // Population-average human touch centroid on phones (calibrated strictly on cal split):
    // real human thumbs naturally land ~0.089 keys below geometric key center and contract
    // slightly inward near keyboard edges. Modeling deviation from this human manifold keeps
    // zero-drift users completely untouched while isolating true individual ergonomic drift.
    static final float POP_SWIPE_DY = 0.089f;
    static final float POP_SWIPE_SLOPE_X = -0.0174f;
    static final float POP_SWIPE_SLOPE_Y = 0.0386f;
    static final float POP_TAP_DY = 0.040f;
    static final float Y_MID = 1.98f;

    // Soft-threshold deadzones: prevent sampling noise from moving already-aligned users
    static final float DEADZONE_GX = 0.045f;
    static final float DEADZONE_GY = 0.045f;
    static final float DEADZONE_SLOPE_X = 0.010f;
    static final float DEADZONE_SLOPE_Y = 0.015f;
    static final float DEADZONE_LOCAL = 0.085f;

    // Heavy shrinkage on per-key residuals so swipe coarticulation never injects wobble
    static final float KEY_FULL_HITS = 24.0f;
    static final float PRIOR_WEIGHT = 3.0f;
    static final float INV_2SIG2 = 1.0f / (2.0f * 1.55f * 1.55f);
    static final float MAX_D2 = 10.5f;
    static final int FLUSH_INTERVAL = 10;

    private final float[] dx = new float[KEYS];
    private final float[] dy = new float[KEYS];
    private final int[] hits = new int[KEYS];
    private float globalDx;
    private float globalDy;
    private float slopeX; // linear reach gradient in X around xMid
    private float slopeY; // linear reach gradient in Y around Y_MID
    private int totalHits;
    private int dirtyUpdates;

    public static String profileKey(boolean english, boolean landscape, int dock) {
        int d = dock < 0 || dock > 2 ? 0 : dock;
        return (english ? "en_" : "da_") + (landscape ? "l_" : "p_") + d;
    }

    private static float clamp(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    private static float softShrink(float v, float deadzone) {
        if (v > deadzone) return v - deadzone;
        if (v < -deadzone) return v + deadzone;
        return 0f;
    }

    private static float hypot(float a, float b) {
        return (float) Math.sqrt(a * a + b * b);
    }

    private static float xMid(Engine.Layout l) {
        return l.english ? 5.0f : 5.5f;
    }

    private static int keyIndex(char ch, boolean english) {
        int k = Engine.LETTERS.indexOf(Character.toLowerCase(ch));
        if (k < 0 || k >= KEYS) return -1;
        if (english && k >= 26) return -1;
        return k;
    }

    public synchronized boolean isActive() {
        return totalHits > WARMUP_MIN;
    }

    public synchronized int totalHits() {
        return totalHits;
    }

    public synchronized int keyHits(int keyIdx) {
        return keyIdx >= 0 && keyIdx < KEYS ? hits[keyIdx] : 0;
    }

    public synchronized float globalDx() {
        return globalDx;
    }

    public synchronized float globalDy() {
        return globalDy;
    }

    public synchronized float slopeX() {
        return slopeX;
    }

    public synchronized float slopeY() {
        return slopeY;
    }

    public synchronized void clear() {
        Arrays.fill(dx, 0f);
        Arrays.fill(dy, 0f);
        Arrays.fill(hits, 0);
        globalDx = 0f;
        globalDy = 0f;
        slopeX = 0f;
        slopeY = 0f;
        totalHits = 0;
        dirtyUpdates = 0;
    }

    public synchronized boolean consumeFlush(boolean force) {
        if (dirtyUpdates <= 0) return false;
        if (!force && dirtyUpdates < FLUSH_INTERVAL) return false;
        dirtyUpdates = 0;
        return true;
    }

    /** Record a clean single-key tap at layout coordinates (tx, ty). */
    public synchronized boolean observeTap(Engine.Layout l, char ch, float tx, float ty) {
        if (l == null || !Float.isFinite(tx) || !Float.isFinite(ty)) return false;
        int k = keyIndex(ch, l.english);
        if (k < 0) return false;
        float ex = tx - l.kx[k];
        float ey = ty - (l.ky[k] + POP_TAP_DY);
        if (Math.abs(ex) > TAP_GATE_X || Math.abs(ey) > TAP_GATE_Y) return false;
        recordSample(l, k, ex, ey, 0.06f, 0.025f, true);
        return true;
    }

    /**
     * Record start and end touch points of a confirmed swipe word in raw layout coordinates.
     * Deviations are measured against the population-average human touch manifold, and
     * missing-initial-contact / early-lift endpoints are strictly rejected.
     *
     * @return number of endpoints accepted (0, 1, or 2)
     */
    public synchronized int observeSwipeEndpoints(
            Engine.Layout l,
            String word,
            float startX, float startY,
            float endX, float endY,
            boolean userConfirmed) {
        if (l == null || word == null || word.length() < 2) return 0;
        if (!Float.isFinite(startX) || !Float.isFinite(startY)
                || !Float.isFinite(endX) || !Float.isFinite(endY)) return 0;

        int firstKey = -1, secondKey = -1, lastKey = -1, prevKey = -1;
        for (int i = 0; i < word.length(); i++) {
            int k = keyIndex(word.charAt(i), l.english);
            if (k < 0) continue;
            if (firstKey < 0) {
                firstKey = k;
            } else if (secondKey < 0 && k != firstKey) {
                secondKey = k;
            }
            if (k != lastKey) {
                prevKey = lastKey;
                lastKey = k;
            }
        }
        if (firstKey < 0 || lastKey < 0 || firstKey == lastKey) return 0;

        float xm = xMid(l);
        float minGlobalStart = userConfirmed ? 0.045f : 0.032f;
        float minGlobalEnd = userConfirmed ? 0.030f : 0.020f; // endpoints have more coarticulation variance
        float minKeyAlpha = userConfirmed ? 0.06f : 0.04f;
        int accepted = 0;

        // Start endpoint (higher geometric precision, missing-initial-contact guard)
        float expX0 = l.kx[firstKey] + POP_SWIPE_SLOPE_X * (l.kx[firstKey] - xm);
        float expY0 = l.ky[firstKey] + POP_SWIPE_DY + POP_SWIPE_SLOPE_Y * (l.ky[firstKey] - Y_MID);
        float ex0 = startX - expX0;
        float ey0 = startY - expY0;
        if (Math.abs(ex0) <= SWIPE_GATE_X && Math.abs(ey0) <= SWIPE_GATE_Y) {
            boolean dropStart = false;
            if (secondKey >= 0 && secondKey != firstKey) {
                float d0 = hypot(startX - l.kx[firstKey], startY - l.ky[firstKey]);
                float d1 = hypot(startX - l.kx[secondKey], startY - l.ky[secondKey]);
                if (d1 + 0.12f < d0) dropStart = true;
            }
            if (!dropStart) {
                recordSample(l, firstKey, ex0, ey0, minKeyAlpha, minGlobalStart, false);
                accepted++;
            }
        }

        // End endpoint (early-lift guard)
        float expX1 = l.kx[lastKey] + POP_SWIPE_SLOPE_X * (l.kx[lastKey] - xm);
        float expY1 = l.ky[lastKey] + POP_SWIPE_DY + POP_SWIPE_SLOPE_Y * (l.ky[lastKey] - Y_MID);
        float ex1 = endX - expX1;
        float ey1 = endY - expY1;
        if (Math.abs(ex1) <= SWIPE_GATE_X && Math.abs(ey1) <= SWIPE_GATE_Y) {
            boolean earlyLift = false;
            if (prevKey >= 0 && prevKey != lastKey) {
                float dLast = hypot(endX - l.kx[lastKey], endY - l.ky[lastKey]);
                float dPrev = hypot(endX - l.kx[prevKey], endY - l.ky[prevKey]);
                if (dPrev + 0.12f < dLast) earlyLift = true;
            }
            if (!earlyLift) {
                recordSample(l, lastKey, ex1, ey1, minKeyAlpha * 0.7f, minGlobalEnd, false);
                accepted++;
            }
        }
        return accepted;
    }

    private void recordSample(
            Engine.Layout l, int k, float ex, float ey,
            float minKeyAlpha, float minGlobalAlpha, boolean isTap) {
        float cx = clamp(ex, -HUBER_STEP, HUBER_STEP);
        float cy = clamp(ey, -HUBER_STEP, HUBER_STEP);
        totalHits++;

        // 1. Update global translation bias (Empirical Bayes warmup -> steady EWMA)
        float ag = Math.max(minGlobalAlpha, 1.0f / (totalHits + 5.0f));
        globalDx = clamp(globalDx + ag * (cx - globalDx), -STORE_CLAMP, STORE_CLAMP);
        globalDy = clamp(globalDy + ag * (cy - globalDy), -STORE_CLAMP, STORE_CLAMP);

        // 2. Update smooth linear reach slopes (normalized LMS step with shrinkage)
        float ux = l.kx[k] - xMid(l);
        float uy = l.ky[k] - Y_MID;
        float lrS = Math.max(0.012f, 0.35f / (totalHits + 18.0f));
        if (Math.abs(ux) >= 1.25f) {
            float predX = globalDx + slopeX * ux;
            float stepX = (cx - predX) * ux / (ux * ux + 4.0f);
            slopeX = clamp(slopeX * 0.996f + lrS * stepX, -MAX_SLOPE_X, MAX_SLOPE_X);
        }
        if (Math.abs(uy) >= 0.90f) {
            float predY = globalDy + slopeY * uy;
            float stepY = (cy - predY) * uy / (uy * uy + 2.0f);
            slopeY = clamp(slopeY * 0.996f + lrS * stepY, -MAX_SLOPE_Y, MAX_SLOPE_Y);
        }

        // 3. Update per-key residual relative to affine model (stronger on clean taps)
        float resX = cx - (globalDx + slopeX * ux);
        float resY = cy - (globalDy + slopeY * uy);
        hits[k]++;
        float ak = Math.max(minKeyAlpha, (isTap ? 0.65f : 0.35f) / (hits[k] + 4.0f));
        dx[k] = clamp(dx[k] + ak * (resX - dx[k]), -STORE_CLAMP, STORE_CLAMP);
        dy[k] = clamp(dy[k] + ak * (resY - dy[k]), -STORE_CLAMP, STORE_CLAMP);
        dirtyUpdates++;
    }

    /** Compute the smooth learned thumb offset (ox, oy) at layout coordinate (x, y). */
    public synchronized void offsetAt(Engine.Layout l, float x, float y, float[] outXY) {
        if (outXY == null || outXY.length < 2) return;
        if (l == null || totalHits <= WARMUP_MIN) {
            outXY[0] = 0f;
            outXY[1] = 0f;
            return;
        }
        float wGlobal = Math.min(1.0f, (totalHits - WARMUP_MIN) / (float) WARMUP_SPAN);
        float xm = xMid(l);
        float gx = softShrink(globalDx, DEADZONE_GX);
        float gy = softShrink(globalDy, DEADZONE_GY);
        float sx = softShrink(slopeX, DEADZONE_SLOPE_X);
        float sy = softShrink(slopeY, DEADZONE_SLOPE_Y);

        int maxKeys = l.english ? 26 : KEYS;
        float numX = 0f, numY = 0f, den = PRIOR_WEIGHT;
        for (int k = 0; k < maxKeys; k++) {
            int hk = hits[k];
            if (hk < 6) continue;
            float rx = softShrink(dx[k], DEADZONE_LOCAL);
            float ry = softShrink(dy[k], DEADZONE_LOCAL);
            if (rx == 0f && ry == 0f) continue;
            float ddx = x - l.kx[k];
            float ddy = y - l.ky[k];
            float d2 = ddx * ddx + ddy * ddy;
            if (d2 > MAX_D2) continue;
            float conf = Math.min(1.0f, hk / KEY_FULL_HITS);
            float w = conf * (float) Math.exp(-d2 * INV_2SIG2);
            numX += w * rx;
            numY += w * ry;
            den += w;
        }
        float ox = wGlobal * (gx + sx * (x - xm) + numX / den);
        float oy = wGlobal * (gy + sy * (y - Y_MID) + numY / den);
        outXY[0] = clamp(ox, -MAX_DX, MAX_DX);
        outXY[1] = clamp(oy, -MAX_DY, MAX_DY);
    }

    /**
     * Adjust a raw swipe path in layout coordinates by subtracting the smooth learned thumb
     * offset field. Returns {@code false} when calibration is inactive or all terms fall
     * inside the zero-drift deadzone (exact zero-overhead no-op).
     */
    public synchronized boolean adjustPath(
            Engine.Layout l,
            float[] rawX, float[] rawY, int n,
            float[] outX, float[] outY) {
        if (l == null || rawX == null || rawY == null || outX == null || outY == null
                || n <= 0 || totalHits <= WARMUP_MIN) {
            return false;
        }
        float wGlobal = Math.min(1.0f, (totalHits - WARMUP_MIN) / (float) WARMUP_SPAN);
        float gx = softShrink(globalDx, DEADZONE_GX);
        float gy = softShrink(globalDy, DEADZONE_GY);
        float sx = softShrink(slopeX, DEADZONE_SLOPE_X);
        float sy = softShrink(slopeY, DEADZONE_SLOPE_Y);

        int maxKeys = l.english ? 26 : KEYS;
        int activeCount = 0;
        float[] akx = new float[maxKeys];
        float[] aky = new float[maxKeys];
        float[] arx = new float[maxKeys];
        float[] ary = new float[maxKeys];
        float[] aconf = new float[maxKeys];
        for (int k = 0; k < maxKeys; k++) {
            int hk = hits[k];
            if (hk < 6) continue;
            float rx = softShrink(dx[k], DEADZONE_LOCAL);
            float ry = softShrink(dy[k], DEADZONE_LOCAL);
            if (rx == 0f && ry == 0f) continue;
            akx[activeCount] = l.kx[k];
            aky[activeCount] = l.ky[k];
            arx[activeCount] = rx;
            ary[activeCount] = ry;
            aconf[activeCount] = Math.min(1.0f, hk / KEY_FULL_HITS);
            activeCount++;
        }

        // Exact zero-drift fast exit: zero shift -> bit-for-bit identical raw path!
        if (gx == 0f && gy == 0f && sx == 0f && sy == 0f && activeCount == 0) {
            return false;
        }

        float xm = xMid(l);
        float maxX = l.english ? 10.0f : 11.0f;
        float maxY = 3.96f;
        for (int i = 0; i < n; i++) {
            float rx = rawX[i], ry = rawY[i];
            float numX = 0f, numY = 0f, den = PRIOR_WEIGHT;
            for (int a = 0; a < activeCount; a++) {
                float ddx = rx - akx[a];
                float ddy = ry - aky[a];
                float d2 = ddx * ddx + ddy * ddy;
                if (d2 > MAX_D2) continue;
                float w = aconf[a] * (float) Math.exp(-d2 * INV_2SIG2);
                numX += w * arx[a];
                numY += w * ary[a];
                den += w;
            }
            float ox = clamp(wGlobal * (gx + sx * (rx - xm) + numX / den), -MAX_DX, MAX_DX);
            float oy = clamp(wGlobal * (gy + sy * (ry - Y_MID) + numY / den), -MAX_DY, MAX_DY);
            outX[i] = clamp(rx - ox, 0f, maxX);
            outY[i] = clamp(ry - oy, 0f, maxY);
        }
        return true;
    }

    /** Compact serialization format: v2;totalHits;gDx;gDy;sX;sY;k:h:dx:dy,... */
    public synchronized String encode() {
        StringBuilder sb = new StringBuilder(280);
        sb.append("v2;").append(totalHits).append(';')
          .append(String.format(Locale.ROOT, "%.4f", globalDx)).append(';')
          .append(String.format(Locale.ROOT, "%.4f", globalDy)).append(';')
          .append(String.format(Locale.ROOT, "%.5f", slopeX)).append(';')
          .append(String.format(Locale.ROOT, "%.5f", slopeY)).append(';');
        boolean first = true;
        for (int k = 0; k < KEYS; k++) {
            if (hits[k] <= 0) continue;
            if (!first) sb.append(',');
            first = false;
            sb.append(k).append(':').append(hits[k]).append(':')
              .append(String.format(Locale.ROOT, "%.4f", dx[k])).append(':')
              .append(String.format(Locale.ROOT, "%.4f", dy[k]));
        }
        return sb.toString();
    }

    public synchronized boolean decode(String encoded) {
        clear();
        if (encoded == null || !encoded.startsWith("v2;")) return false;
        try {
            String[] parts = encoded.split(";", -1);
            if (parts.length < 7) { clear(); return false; }
            int th = Integer.parseInt(parts[1]);
            float gx = Float.parseFloat(parts[2]);
            float gy = Float.parseFloat(parts[3]);
            float sx = Float.parseFloat(parts[4]);
            float sy = Float.parseFloat(parts[5]);
            if (th < 0 || th > 10_000_000
                    || !Float.isFinite(gx) || !Float.isFinite(gy)
                    || !Float.isFinite(sx) || !Float.isFinite(sy)) {
                clear();
                return false;
            }
            totalHits = th;
            globalDx = clamp(gx, -STORE_CLAMP, STORE_CLAMP);
            globalDy = clamp(gy, -STORE_CLAMP, STORE_CLAMP);
            slopeX = clamp(sx, -MAX_SLOPE_X, MAX_SLOPE_X);
            slopeY = clamp(sy, -MAX_SLOPE_Y, MAX_SLOPE_Y);
            if (!parts[6].isEmpty()) {
                for (String item : parts[6].split(",")) {
                    String[] f = item.split(":");
                    if (f.length != 4) continue;
                    int k = Integer.parseInt(f[0]);
                    int h = Integer.parseInt(f[1]);
                    float x = Float.parseFloat(f[2]);
                    float y = Float.parseFloat(f[3]);
                    if (k < 0 || k >= KEYS || h <= 0 || h > 10_000_000
                            || !Float.isFinite(x) || !Float.isFinite(y)) continue;
                    hits[k] = h;
                    dx[k] = clamp(x, -STORE_CLAMP, STORE_CLAMP);
                    dy[k] = clamp(y, -STORE_CLAMP, STORE_CLAMP);
                }
            }
            return true;
        } catch (RuntimeException ignored) {
            clear();
            return false;
        }
    }
}
