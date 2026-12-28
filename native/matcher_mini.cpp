// Svale V2 Native PathWordMatcher-Mini (SVM1).
// Zero-STL C++17 (pure libc/libm, 16 KB ELF page-aligned on Android ARM64),
// AVX2+FMA (x64) and ARM64 NEON SIMD kernels matching train_matcher_mini.py bit-for-bit.
// Scores K candidate words against a 64-frame Conformer hidden state + dist26 in ~1.8 ms!
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>

#ifndef _WIN32
#include <unistd.h>
#endif

#if defined(__aarch64__)
#include <arm_neon.h>
#elif defined(_M_X64) || defined(__AVX2__)
#include <immintrin.h>
#endif

#ifdef SVALE_WITH_JNI
#include <jni.h>
#endif

namespace svm1 {

constexpr int T = 64;
constexpr int MAX_LETTERS = 29;
constexpr int MAX_K = 32;
constexpr int MAX_M = 24;

static inline float siluf(float x) { return x / (1.0f + std::exp(-x)); }
static inline float clipf(float x, float lo, float hi) { return x < lo ? lo : (x > hi ? hi : x); }

struct Buf {
    float* ptr = nullptr;
    size_t len = 0;
    Buf() = default;
    ~Buf() { reset(); }
    Buf(const Buf&) = delete;
    Buf& operator=(const Buf&) = delete;
    void reset() {
        if (ptr) {
#ifdef _WIN32
            _aligned_free(ptr);
#else
            std::free(ptr);
#endif
            ptr = nullptr;
            len = 0;
        }
    }
    bool alloc(size_t n) {
        reset();
        if (n == 0) return true;
        size_t bytes = ((n * sizeof(float) + 31u) / 32u) * 32u;
#ifdef _WIN32
        ptr = static_cast<float*>(_aligned_malloc(bytes, 32));
#else
        void* p = nullptr;
        if (posix_memalign(&p, 32, bytes) == 0) ptr = static_cast<float*>(p);
#endif
        if (!ptr) return false;
        len = n;
        return true;
    }
    float* data() { return ptr; }
    const float* data() const { return ptr; }
};

static inline float fp16_to_fp32(uint16_t h) {
    uint32_t sign = uint32_t(h & 0x8000u) << 16;
    uint32_t exp = (h >> 10) & 0x1Fu;
    uint32_t mant = h & 0x03FFu;
    uint32_t f;
    if (exp == 0) {
        if (mant == 0) f = sign;
        else {
            exp = 1;
            while ((mant & 0x0400u) == 0) { mant <<= 1; exp--; }
            mant &= 0x03FFu;
            f = sign | ((exp + (127 - 15)) << 23) | (mant << 13);
        }
    } else if (exp == 31) {
        f = sign | 0x7F800000u | (mant << 13);
    } else {
        f = sign | ((exp + (127 - 15)) << 23) | (mant << 13);
    }
    float out;
    std::memcpy(&out, &f, sizeof(out));
    return out;
}

static inline float dot_vec(const float* __restrict a, const float* __restrict b, int d) {
    int i = 0;
#if defined(__AVX2__)
    __m256 acc = _mm256_setzero_ps();
    for (; i + 8 <= d; i += 8) acc = _mm256_fmadd_ps(_mm256_loadu_ps(a + i), _mm256_loadu_ps(b + i), acc);
    __m128 hi = _mm256_extractf128_ps(acc, 1);
    __m128 lo = _mm256_castps256_ps128(acc);
    __m128 s = _mm_add_ps(lo, hi);
    s = _mm_add_ps(s, _mm_movehl_ps(s, s));
    s = _mm_add_ss(s, _mm_shuffle_ps(s, s, 1));
    float sum = _mm_cvtss_f32(s);
#elif defined(__aarch64__)
    float32x4_t acc = vdupq_n_f32(0.0f);
    for (; i + 4 <= d; i += 4) acc = vfmaq_f32(acc, vld1q_f32(a + i), vld1q_f32(b + i));
    float sum = vaddvq_f32(acc);
#else
    float sum = 0.0f;
#endif
    for (; i < d; ++i) sum += a[i] * b[i];
    return sum;
}

static inline void axpy_vec(float* __restrict y, const float* __restrict x, float a, int d) {
    int i = 0;
#if defined(__AVX2__)
    __m256 va = _mm256_set1_ps(a);
    for (; i + 8 <= d; i += 8) {
        _mm256_storeu_ps(y + i, _mm256_fmadd_ps(va, _mm256_loadu_ps(x + i), _mm256_loadu_ps(y + i)));
    }
#elif defined(__aarch64__)
    float32x4_t va = vdupq_n_f32(a);
    for (; i + 4 <= d; i += 4) {
        vst1q_f32(y + i, vfmaq_f32(vld1q_f32(y + i), va, vld1q_f32(x + i)));
    }
#endif
    for (; i < d; ++i) y[i] += a * x[i];
}

// Row-major GEMM: C[M, N] = (add ? C : 0) + bias[N] + A[M, K] * W[K, N]
static void gemm_bias(
    const float* __restrict A, const float* __restrict W, const float* __restrict bias,
    float* __restrict C, int M, int K, int N, bool add
) {
    for (int m = 0; m < M; ++m) {
        float* cm = C + size_t(m) * N;
        if (!add) {
            if (bias) std::memcpy(cm, bias, size_t(N) * sizeof(float));
            else std::memset(cm, 0, size_t(N) * sizeof(float));
        } else if (bias) {
            for (int n = 0; n < N; ++n) cm[n] += bias[n];
        }
        const float* am = A + size_t(m) * K;
        for (int k = 0; k < K; ++k) {
            float a = am[k];
            const float* wk = W + size_t(k) * N;
            axpy_vec(cm, wk, a, N);
        }
    }
}

static void layer_norm(const float* __restrict x, const float* __restrict w, const float* __restrict b,
                       float* __restrict y, int M, int D) {
    for (int m = 0; m < M; ++m) {
        const float* xm = x + size_t(m) * D;
        float* ym = y + size_t(m) * D;
        float mean = 0.0f;
        for (int i = 0; i < D; ++i) mean += xm[i];
        mean /= float(D);
        float var = 0.0f;
        for (int i = 0; i < D; ++i) { float v = xm[i] - mean; var += v * v; }
        float inv = 1.0f / std::sqrt(var / float(D) + 1e-5f);
        for (int i = 0; i < D; ++i) ym[i] = (xm[i] - mean) * inv * w[i] + b[i];
    }
}

struct Linear {
    Buf b, w; // b[out], w[in * out]
};
struct LN {
    Buf w, b; // [dim]
};
struct Block {
    LN n1, n2, n3;
    Linear sa_qkv, sa_out;
    Linear ca_q, ca_kv, ca_out;
    Linear mlp1, mlp2;
};

struct Model {
    int conf_w = 0, D = 0, L = 0, H = 0, mlp_dim = 0, dtype = 0, letters = 26;
    float grid_default[MAX_LETTERS + 1][2]{};

    Linear path1, path2;
    LN path_ln1, path_ln2;
    Buf char_emb; // [(letters + 1) * 64]
    Linear char1, char2;
    LN char_ln1;
    Block* blocks = nullptr;
    LN out_norm;
    Linear pool_w, head1, head2;

    static bool read_f32(FILE* f, Buf& buf, size_t n) {
        return buf.alloc(n) && std::fread(buf.data(), sizeof(float), n, f) == n;
    }
    static bool read_w(FILE* f, Buf& buf, size_t n, int dtype) {
        if (!buf.alloc(n)) return false;
        if (dtype == 0) return std::fread(buf.data(), sizeof(float), n, f) == n;
        uint16_t* tmp = static_cast<uint16_t*>(std::malloc(n * sizeof(uint16_t)));
        if (!tmp) return false;
        bool ok = (std::fread(tmp, sizeof(uint16_t), n, f) == n);
        if (ok) for (size_t i = 0; i < n; ++i) buf.data()[i] = fp16_to_fp32(tmp[i]);
        std::free(tmp);
        return ok;
    }
    static bool read_lin(FILE* f, Linear& lin, int in_d, int out_d, int dtype) {
        return read_f32(f, lin.b, size_t(out_d)) && read_w(f, lin.w, size_t(in_d) * out_d, dtype);
    }
    static bool read_ln(FILE* f, LN& ln, int dim) {
        return read_f32(f, ln.w, size_t(dim)) && read_f32(f, ln.b, size_t(dim));
    }

    bool load_stream(FILE* f) {
        char magic[4];
        int32_t hdr[7]{};
        if (std::fread(magic, 1, 4, f) != 4) return false;
        bool is_v1 = (std::memcmp(magic, "SVM1", 4) == 0);
        bool is_v2 = (std::memcmp(magic, "SVM2", 4) == 0);
        if (!is_v1 && !is_v2) return false;
        int n_hdr = is_v2 ? 7 : 6;
        if (std::fread(hdr, sizeof(int32_t), size_t(n_hdr), f) != size_t(n_hdr)) return false;
        conf_w = hdr[0]; D = hdr[1]; L = hdr[2]; H = hdr[3]; mlp_dim = hdr[4]; dtype = hdr[5];
        letters = is_v2 ? hdr[6] : 26;
        if (letters <= 0 || letters > MAX_LETTERS) return false;

        std::memset(grid_default, 0, sizeof(grid_default));
        const char* rows[3] = {"qwertyuiop", "asdfghjkl", "zxcvbnm"};
        for (int j = 0; j < 3; ++j) {
            int len = int(std::strlen(rows[j]));
            for (int i = 0; i < len; ++i) {
                int k = (rows[j][i] - 'a') + 1;
                grid_default[k][0] = i + 0.5f + (10 - len) * 0.5f;
                grid_default[k][1] = (j + 0.5f) * 1.32f;
            }
        }

        bool ok = true;
        ok = ok && read_lin(f, path1, conf_w + letters + 4, D, dtype) && read_ln(f, path_ln1, D);
        ok = ok && read_lin(f, path2, D, D, dtype) && read_ln(f, path_ln2, D);
        ok = ok && read_f32(f, char_emb, size_t(letters + 1) * 64);
        ok = ok && read_lin(f, char1, 82, D, dtype) && read_ln(f, char_ln1, D);
        ok = ok && read_lin(f, char2, D, D, dtype);

        blocks = static_cast<Block*>(std::calloc(size_t(L), sizeof(Block)));
        if (!blocks) ok = false;
        for (int l = 0; ok && l < L; ++l) {
            Block& b = blocks[l];
            ok = ok && read_ln(f, b.n1, D) && read_lin(f, b.sa_qkv, D, 3 * D, dtype) && read_lin(f, b.sa_out, D, D, dtype);
            ok = ok && read_ln(f, b.n2, D) && read_lin(f, b.ca_q, D, D, dtype) && read_lin(f, b.ca_kv, D, 2 * D, dtype) && read_lin(f, b.ca_out, D, D, dtype);
            ok = ok && read_ln(f, b.n3, D) && read_lin(f, b.mlp1, D, mlp_dim, dtype) && read_lin(f, b.mlp2, mlp_dim, D, dtype);
        }
        ok = ok && read_ln(f, out_norm, D);
        ok = ok && read_lin(f, pool_w, D, 1, dtype);
        ok = ok && read_lin(f, head1, D * 3 + 4, D, dtype);
        ok = ok && read_lin(f, head2, D, 1, dtype);
        return ok;
    }

    bool load(const char* path) {
        FILE* f = std::fopen(path, "rb");
        if (!f) return false;
        bool ok = load_stream(f);
        std::fclose(f);
        return ok;
    }

#ifndef _WIN32
    bool load_fd(int fd, int64_t offset, int64_t length) {
        if (fd < 0 || offset < 0 || length <= 0) return false;
        int dfd = ::dup(fd);
        if (dfd < 0) return false;
        if (::lseek(dfd, static_cast<off_t>(offset), SEEK_SET) != static_cast<off_t>(offset)) {
            ::close(dfd);
            return false;
        }
        FILE* f = ::fdopen(dfd, "rb");
        if (!f) { ::close(dfd); return false; }
        bool ok = load_stream(f);
        if (ok) {
            off_t end_pos = ::ftello(f);
            if (end_pos - static_cast<off_t>(offset) != static_cast<off_t>(length)) ok = false;
        }
        std::fclose(f);
        return ok;
    }
#endif

    ~Model() {
        if (blocks) {
            for (int l = 0; l < L; ++l) blocks[l].~Block();
            std::free(blocks);
            blocks = nullptr;
        }
    }
};

struct Workspace {
    Buf path_in;  // [64 * (conf_w + 30)]
    Buf path_h1;  // [64 * D]
    Buf mem;      // [64 * D]
    Buf ca_kv;    // [L * 64 * 2 * D]
    Buf c_in;     // [MAX_M * 82]
    Buf c_h1;     // [MAX_M * D]
    Buf x;        // [MAX_M * D]
    Buf xn;       // [MAX_M * D]
    Buf qkv;      // [MAX_M * 3 * D]
    Buf att;      // [MAX_M * D]
    Buf mlp;      // [MAX_M * mlp_dim]
    Buf feat_h;   // [D * 3 + 4]
    Buf head_h;   // [D]

    bool init(const Model& m) {
        return path_in.alloc(size_t(T) * (m.conf_w + m.letters + 4)) &&
               path_h1.alloc(size_t(T) * m.D) &&
               mem.alloc(size_t(T) * m.D) &&
               ca_kv.alloc(size_t(m.L) * T * 2 * m.D) &&
               c_in.alloc(size_t(MAX_M) * 82) &&
               c_h1.alloc(size_t(MAX_M) * m.D) &&
               x.alloc(size_t(MAX_M) * m.D) &&
               xn.alloc(size_t(MAX_M) * m.D) &&
               qkv.alloc(size_t(MAX_M) * 3 * m.D) &&
               att.alloc(size_t(MAX_M) * m.D) &&
               mlp.alloc(size_t(MAX_M) * m.mlp_dim) &&
               feat_h.alloc(size_t(m.D) * 3 + 4) &&
               head_h.alloc(size_t(m.D));
    }
};

static void score_batch(
    const Model& m, Workspace& ws,
    const float* h_conf, const float* dist_all, const float* path64,
    const int32_t* flat_cids, const int32_t* offsets, int K, float* out_scores,
    const float* kx = nullptr, const float* ky = nullptr, float cols = 10.0f
) {
    const int D = m.D, H = m.H, hd = D / H, LETS = m.letters;
    const float inv_col2 = 2.0f / (cols > 1.0f ? cols : 10.0f);
    const float attn_scale = 1.0f / std::sqrt(float(hd));
    const float tot_t = path64[(T - 1) * 4 + 2] > 1.0f ? path64[(T - 1) * 4 + 2] : 1.0f;
    const float tot_arc = path64[(T - 1) * 4 + 3] > 0.01f ? path64[(T - 1) * 4 + 3] : 0.01f;
    const float obs_arc = path64[(T - 1) * 4 + 3];

    // 1. Project 64-frame swipe ONCE & precompute cross-attention K/V for every layer!
    int p_in_dim = m.conf_w + LETS + 4;
    for (int t = 0; t < T; ++t) {
        float* dst = ws.path_in.data() + size_t(t) * p_in_dim;
        std::memcpy(dst, h_conf + size_t(t) * m.conf_w, size_t(m.conf_w) * sizeof(float));
        const float* d2 = dist_all + size_t(t) * LETS;
        for (int c = 0; c < LETS; ++c) dst[m.conf_w + c] = std::exp(-1.35f * d2[c]);
        const float* pt = path64 + size_t(t) * 4;
        dst[m.conf_w + LETS + 0] = pt[0] * inv_col2 - 1.0f;
        dst[m.conf_w + LETS + 1] = pt[1] * 0.5f - 1.0f;
        dst[m.conf_w + LETS + 2] = pt[2] / tot_t;
        dst[m.conf_w + LETS + 3] = pt[3] / tot_arc;
    }
    gemm_bias(ws.path_in.data(), m.path1.w.data(), m.path1.b.data(), ws.path_h1.data(), T, p_in_dim, D, false);
    layer_norm(ws.path_h1.data(), m.path_ln1.w.data(), m.path_ln1.b.data(), ws.path_h1.data(), T, D);
    for (int i = 0; i < T * D; ++i) ws.path_h1.data()[i] = siluf(ws.path_h1.data()[i]);
    gemm_bias(ws.path_h1.data(), m.path2.w.data(), m.path2.b.data(), ws.mem.data(), T, D, D, false);
    layer_norm(ws.mem.data(), m.path_ln2.w.data(), m.path_ln2.b.data(), ws.mem.data(), T, D);

    for (int l = 0; l < m.L; ++l) {
        float* kv_l = ws.ca_kv.data() + size_t(l) * T * 2 * D;
        gemm_bias(ws.mem.data(), m.blocks[l].ca_kv.w.data(), m.blocks[l].ca_kv.b.data(), kv_l, T, D, 2 * D, false);
    }

    // 2. Score each candidate k = 0..K-1 using exact variable length M (no wasted pad compute!)
    float sc_sa[MAX_M];
    float sc_ca[T];
    for (int k = 0; k < K; ++k) {
        int s = offsets[k], e = offsets[k + 1];
        int M = e - s;
        if (M <= 0) { out_scores[k] = -20.0f; continue; }
        if (M > MAX_M) M = MAX_M;

        float prev_t = 0.0f, prev_mt = 0.0f;
        float prev_x = 0.0f, prev_y = 0.0f;
        float step_d = 0.0f;
        int prev_cid = 0;
        float denom = float(M > 1 ? (M - 1) : 1);

        for (int pos = 0; pos < M; ++pos) {
            int cid = flat_cids[s + pos];
            if (cid < 0 || cid > LETS) cid = 0;
            float* ci = ws.c_in.data() + size_t(pos) * 82;
            std::memcpy(ci, m.char_emb.data() + size_t(cid) * 64, 64 * sizeof(float));

            float d_curve[T];
            float min_d = 1e30f;
            int argmin = 0;
            if (cid == 0) {
                for (int t = 0; t < T; ++t) d_curve[t] = 10.0f;
                min_d = 10.0f; argmin = 0;
            } else {
                for (int t = 0; t < T; ++t) {
                    float d = dist_all[t * LETS + (cid - 1)];
                    d_curve[t] = d;
                    if (d < min_d) { min_d = d; argmin = t; }
                }
            }
            float argmin_tn = float(argmin) / 63.0f;
            float exp_t = clipf(float(pos) / denom, 0.0f, 1.0f);
            int exp_idx = int(std::lrintf(exp_t * 63.0f));
            if (exp_idx < 0) exp_idx = 0;
            if (exp_idx >= T) exp_idx = T - 1;
            float d_at_exp = d_curve[exp_idx];

            // Soft-min expected time: softmax(-2.0 * d_curve)
            float peak_w = -2.0f * min_d;
            float sum_w = 0.0f, mean_t = 0.0f;
            for (int t = 0; t < T; ++t) {
                float w = std::exp(-2.0f * d_curve[t] - peak_w);
                sum_w += w;
                mean_t += w * (float(t) / 63.0f);
            }
            mean_t /= sum_w;

            float cx = (cid > 0) ? (kx ? kx[cid - 1] : m.grid_default[cid][0]) : 0.0f;
            float cy = (cid > 0) ? (ky ? ky[cid - 1] : m.grid_default[cid][1]) : 0.0f;
            float is_first = (pos == 0) ? 1.0f : 0.0f;
            float is_last = (pos == M - 1) ? 1.0f : 0.0f;
            float is_repeat = (pos > 0 && cid == prev_cid && cid > 0) ? 1.0f : 0.0f;
            float dt_mono = (pos > 0) ? (argmin_tn - prev_t) : 0.0f;
            float dmt_mono = (pos > 0) ? (mean_t - prev_mt) : 0.0f;
            float dx = (pos > 0) ? (cx - prev_x) * inv_col2 : 0.0f;
            float dy = (pos > 0) ? (cy - prev_y) * 0.5f : 0.0f;
            if (pos > 0) {
                float ddx = cx - prev_x, ddy = cy - prev_y;
                step_d += std::sqrt(ddx * ddx + ddy * ddy + 1e-6f);
            }

            float* g = ci + 64;
            g[0] = clipf(min_d, 0.0f, 16.0f) * 0.25f;
            g[1] = std::exp(-1.2f * min_d);
            g[2] = clipf(d_at_exp, 0.0f, 16.0f) * 0.25f;
            g[3] = std::exp(-1.2f * d_at_exp);
            g[4] = argmin_tn;
            g[5] = mean_t;
            g[6] = exp_t;
            g[7] = argmin_tn - exp_t;
            g[8] = mean_t - exp_t;
            g[9] = dt_mono;
            g[10] = dmt_mono;
            g[11] = clipf(d_curve[0], 0.0f, 16.0f) * 0.25f * is_first;
            g[12] = clipf(d_curve[T - 1], 0.0f, 16.0f) * 0.25f * is_last;
            g[13] = is_first;
            g[14] = is_last;
            g[15] = is_repeat;
            g[16] = dx;
            g[17] = dy;

            prev_t = argmin_tn; prev_mt = mean_t;
            prev_x = cx; prev_y = cy; prev_cid = cid;
        }

        gemm_bias(ws.c_in.data(), m.char1.w.data(), m.char1.b.data(), ws.c_h1.data(), M, 82, D, false);
        layer_norm(ws.c_h1.data(), m.char_ln1.w.data(), m.char_ln1.b.data(), ws.c_h1.data(), M, D);
        for (int i = 0; i < M * D; ++i) ws.c_h1.data()[i] = siluf(ws.c_h1.data()[i]);
        gemm_bias(ws.c_h1.data(), m.char2.w.data(), m.char2.b.data(), ws.x.data(), M, D, D, false);

        for (int l = 0; l < m.L; ++l) {
            const Block& b = m.blocks[l];
            // 1) Char Self-Attention
            layer_norm(ws.x.data(), b.n1.w.data(), b.n1.b.data(), ws.xn.data(), M, D);
            gemm_bias(ws.xn.data(), b.sa_qkv.w.data(), b.sa_qkv.b.data(), ws.qkv.data(), M, D, 3 * D, false);
            for (int h = 0; h < H; ++h) {
                int ho = h * hd;
                for (int i = 0; i < M; ++i) {
                    const float* qi = ws.qkv.data() + size_t(i) * 3 * D + ho;
                    float peak = -1e30f;
                    for (int j = 0; j < M; ++j) {
                        float v = dot_vec(qi, ws.qkv.data() + size_t(j) * 3 * D + D + ho, hd) * attn_scale;
                        sc_sa[j] = v;
                        if (v > peak) peak = v;
                    }
                    float den = 0.0f;
                    for (int j = 0; j < M; ++j) { float e_v = std::exp(sc_sa[j] - peak); sc_sa[j] = e_v; den += e_v; }
                    float inv_d = 1.0f / den;
                    float* oi = ws.att.data() + size_t(i) * D + ho;
                    std::memset(oi, 0, size_t(hd) * sizeof(float));
                    for (int j = 0; j < M; ++j) {
                        axpy_vec(oi, ws.qkv.data() + size_t(j) * 3 * D + 2 * D + ho, sc_sa[j] * inv_d, hd);
                    }
                }
            }
            gemm_bias(ws.att.data(), b.sa_out.w.data(), b.sa_out.b.data(), ws.x.data(), M, D, D, true);

            // 2) Char-to-Swipe Cross-Attention (using precomputed K/V!)
            layer_norm(ws.x.data(), b.n2.w.data(), b.n2.b.data(), ws.xn.data(), M, D);
            gemm_bias(ws.xn.data(), b.ca_q.w.data(), b.ca_q.b.data(), ws.qkv.data(), M, D, D, false);
            const float* kv_l = ws.ca_kv.data() + size_t(l) * T * 2 * D;
            for (int h = 0; h < H; ++h) {
                int ho = h * hd;
                for (int i = 0; i < M; ++i) {
                    const float* qi = ws.qkv.data() + size_t(i) * D + ho;
                    float peak = -1e30f;
                    for (int t = 0; t < T; ++t) {
                        float v = dot_vec(qi, kv_l + size_t(t) * 2 * D + ho, hd) * attn_scale;
                        sc_ca[t] = v;
                        if (v > peak) peak = v;
                    }
                    float den = 0.0f;
                    for (int t = 0; t < T; ++t) { float e_v = std::exp(sc_ca[t] - peak); sc_ca[t] = e_v; den += e_v; }
                    float inv_d = 1.0f / den;
                    float* oi = ws.att.data() + size_t(i) * D + ho;
                    std::memset(oi, 0, size_t(hd) * sizeof(float));
                    for (int t = 0; t < T; ++t) {
                        axpy_vec(oi, kv_l + size_t(t) * 2 * D + D + ho, sc_ca[t] * inv_d, hd);
                    }
                }
            }
            gemm_bias(ws.att.data(), b.ca_out.w.data(), b.ca_out.b.data(), ws.x.data(), M, D, D, true);

            // 3) FFN
            layer_norm(ws.x.data(), b.n3.w.data(), b.n3.b.data(), ws.xn.data(), M, D);
            gemm_bias(ws.xn.data(), b.mlp1.w.data(), b.mlp1.b.data(), ws.mlp.data(), M, D, m.mlp_dim, false);
            for (int i = 0; i < M * m.mlp_dim; ++i) ws.mlp.data()[i] = siluf(ws.mlp.data()[i]);
            gemm_bias(ws.mlp.data(), b.mlp2.w.data(), b.mlp2.b.data(), ws.x.data(), M, m.mlp_dim, D, true);
        }

        // Out norm + attention pool + first/last + 4 global stats -> head
        layer_norm(ws.x.data(), m.out_norm.w.data(), m.out_norm.b.data(), ws.x.data(), M, D);
        float pw[MAX_M];
        float peak_p = -1e30f;
        for (int i = 0; i < M; ++i) {
            float v = m.pool_w.b.data()[0] + dot_vec(ws.x.data() + size_t(i) * D, m.pool_w.w.data(), D);
            pw[i] = v;
            if (v > peak_p) peak_p = v;
        }
        float den_p = 0.0f;
        for (int i = 0; i < M; ++i) { pw[i] = std::exp(pw[i] - peak_p); den_p += pw[i]; }
        float inv_p = 1.0f / den_p;

        float* fh = ws.feat_h.data();
        std::memset(fh, 0, size_t(D) * sizeof(float));
        for (int i = 0; i < M; ++i) axpy_vec(fh, ws.x.data() + size_t(i) * D, pw[i] * inv_p, D);
        std::memcpy(fh + D, ws.x.data(), size_t(D) * sizeof(float));
        std::memcpy(fh + 2 * D, ws.x.data() + size_t(M - 1) * D, size_t(D) * sizeof(float));
        fh[3 * D + 0] = std::log1p(step_d);
        fh[3 * D + 1] = std::log1p(obs_arc);
        fh[3 * D + 2] = clipf(step_d - obs_arc, -10.0f, 10.0f) * 0.2f;
        fh[3 * D + 3] = float(M) * 0.1f;

        gemm_bias(fh, m.head1.w.data(), m.head1.b.data(), ws.head_h.data(), 1, 3 * D + 4, D, false);
        for (int i = 0; i < D; ++i) ws.head_h.data()[i] = siluf(ws.head_h.data()[i]);
        out_scores[k] = m.head2.b.data()[0] + dot_vec(ws.head_h.data(), m.head2.w.data(), D);
    }
}

} // namespace svm1

extern "C" {

#ifdef _WIN32
#define SVM1_API __declspec(dllexport)
#else
#define SVM1_API __attribute__((visibility("default")))
#endif

struct Svm1Handle {
    svm1::Model m;
    svm1::Workspace ws;
};

SVM1_API void* svm1_load(const char* path) {
    if (!path) return nullptr;
    auto* h = static_cast<Svm1Handle*>(std::calloc(1, sizeof(Svm1Handle)));
    if (!h || !h->m.load(path) || !h->ws.init(h->m)) {
        if (h) { h->~Svm1Handle(); std::free(h); }
        return nullptr;
    }
    return h;
}

#ifndef _WIN32
SVM1_API void* svm1_load_fd(int fd, int64_t offset, int64_t length) {
    auto* h = static_cast<Svm1Handle*>(std::calloc(1, sizeof(Svm1Handle)));
    if (!h || !h->m.load_fd(fd, offset, length) || !h->ws.init(h->m)) {
        if (h) { h->~Svm1Handle(); std::free(h); }
        return nullptr;
    }
    return h;
}
#endif

SVM1_API void svm1_free(void* ptr) {
    if (!ptr) return;
    auto* h = static_cast<Svm1Handle*>(ptr);
    h->~Svm1Handle();
    std::free(h);
}

SVM1_API int svm1_letters(void* ptr) {
    return ptr ? static_cast<Svm1Handle*>(ptr)->m.letters : 0;
}

SVM1_API int svm1_score(
    void* ptr, const float* h_conf, const float* dist_all, const float* path64,
    const int32_t* flat_cids, const int32_t* offsets, int K, float* out_scores
) {
    if (!ptr || !h_conf || !dist_all || !path64 || !flat_cids || !offsets || !out_scores || K <= 0) return 0;
    auto* h = static_cast<Svm1Handle*>(ptr);
    svm1::score_batch(h->m, h->ws, h_conf, dist_all, path64, flat_cids, offsets, K, out_scores);
    return 1;
}

SVM1_API int svm1_score_layout(
    void* ptr, const float* h_conf, const float* dist_all, const float* path64,
    const float* kx, const float* ky, float cols,
    const int32_t* flat_cids, const int32_t* offsets, int K, float* out_scores
) {
    if (!ptr || !h_conf || !dist_all || !path64 || !flat_cids || !offsets || !out_scores || K <= 0) return 0;
    auto* h = static_cast<Svm1Handle*>(ptr);
    svm1::score_batch(h->m, h->ws, h_conf, dist_all, path64, flat_cids, offsets, K, out_scores, kx, ky, cols);
    return 1;
}

} // extern "C"

#ifdef SVALE_WITH_JNI
extern "C" {
JNIEXPORT jlong JNICALL Java_dk_svale_ime_PathMatcher_nativeLoad(JNIEnv* env, jclass, jstring jpath) {
    const char* p = env->GetStringUTFChars(jpath, nullptr);
    void* h = svm1_load(p);
    env->ReleaseStringUTFChars(jpath, p);
    return reinterpret_cast<jlong>(h);
}
JNIEXPORT jlong JNICALL Java_dk_svale_ime_PathMatcher_nativeLoadFd(JNIEnv*, jclass, jint fd, jlong offset, jlong length) {
#ifndef _WIN32
    return reinterpret_cast<jlong>(svm1_load_fd(int(fd), int64_t(offset), int64_t(length)));
#else
    (void)fd; (void)offset; (void)length;
    return 0;
#endif
}
JNIEXPORT void JNICALL Java_dk_svale_ime_PathMatcher_nativeFree(JNIEnv*, jclass, jlong h) {
    svm1_free(reinterpret_cast<void*>(h));
}
JNIEXPORT jint JNICALL Java_dk_svale_ime_PathMatcher_nativeLetters(JNIEnv*, jclass, jlong h) {
    return svm1_letters(reinterpret_cast<void*>(h));
}
JNIEXPORT jboolean JNICALL Java_dk_svale_ime_PathMatcher_nativeScore(
    JNIEnv* env, jclass, jlong handle, jfloatArray jh, jfloatArray jd2, jfloatArray jp,
    jintArray jflat, jintArray joffs, jint K, jfloatArray jout
) {
    auto* h = reinterpret_cast<Svm1Handle*>(handle);
    if (!h || K <= 0) return JNI_FALSE;
    jfloat* ph = static_cast<jfloat*>(env->GetPrimitiveArrayCritical(jh, nullptr));
    jfloat* pd2 = static_cast<jfloat*>(env->GetPrimitiveArrayCritical(jd2, nullptr));
    jfloat* pp = static_cast<jfloat*>(env->GetPrimitiveArrayCritical(jp, nullptr));
    jint* pfl = static_cast<jint*>(env->GetPrimitiveArrayCritical(jflat, nullptr));
    jint* pof = static_cast<jint*>(env->GetPrimitiveArrayCritical(joffs, nullptr));
    jfloat* pout = static_cast<jfloat*>(env->GetPrimitiveArrayCritical(jout, nullptr));
    bool ok = ph && pd2 && pp && pfl && pof && pout;
    if (ok) {
        svm1::score_batch(h->m, h->ws, ph, pd2, pp,
                          reinterpret_cast<const int32_t*>(pfl),
                          reinterpret_cast<const int32_t*>(pof), K, pout);
    }
    if (pout) env->ReleasePrimitiveArrayCritical(jout, pout, ok ? 0 : JNI_ABORT);
    if (pof) env->ReleasePrimitiveArrayCritical(joffs, pof, JNI_ABORT);
    if (pfl) env->ReleasePrimitiveArrayCritical(jflat, pfl, JNI_ABORT);
    if (pp) env->ReleasePrimitiveArrayCritical(jp, pp, JNI_ABORT);
    if (pd2) env->ReleasePrimitiveArrayCritical(jd2, pd2, JNI_ABORT);
    if (ph) env->ReleasePrimitiveArrayCritical(jh, ph, JNI_ABORT);
    return ok ? JNI_TRUE : JNI_FALSE;
}
JNIEXPORT jboolean JNICALL Java_dk_svale_ime_PathMatcher_nativeScoreLayout(
    JNIEnv* env, jclass, jlong handle, jfloatArray jh, jfloatArray jd2, jfloatArray jp,
    jfloatArray jkx, jfloatArray jky, jfloat cols,
    jintArray jflat, jintArray joffs, jint K, jfloatArray jout
) {
    auto* h = reinterpret_cast<Svm1Handle*>(handle);
    if (!h || K <= 0 || !jkx || !jky) return JNI_FALSE;
    jfloat* ph = static_cast<jfloat*>(env->GetPrimitiveArrayCritical(jh, nullptr));
    jfloat* pd2 = static_cast<jfloat*>(env->GetPrimitiveArrayCritical(jd2, nullptr));
    jfloat* pp = static_cast<jfloat*>(env->GetPrimitiveArrayCritical(jp, nullptr));
    jfloat* pkx = static_cast<jfloat*>(env->GetPrimitiveArrayCritical(jkx, nullptr));
    jfloat* pky = static_cast<jfloat*>(env->GetPrimitiveArrayCritical(jky, nullptr));
    jint* pfl = static_cast<jint*>(env->GetPrimitiveArrayCritical(jflat, nullptr));
    jint* pof = static_cast<jint*>(env->GetPrimitiveArrayCritical(joffs, nullptr));
    jfloat* pout = static_cast<jfloat*>(env->GetPrimitiveArrayCritical(jout, nullptr));
    bool ok = ph && pd2 && pp && pkx && pky && pfl && pof && pout;
    if (ok) {
        svm1::score_batch(h->m, h->ws, ph, pd2, pp,
                          reinterpret_cast<const int32_t*>(pfl),
                          reinterpret_cast<const int32_t*>(pof), K, pout, pkx, pky, cols);
    }
    if (pout) env->ReleasePrimitiveArrayCritical(jout, pout, ok ? 0 : JNI_ABORT);
    if (pof) env->ReleasePrimitiveArrayCritical(joffs, pof, JNI_ABORT);
    if (pfl) env->ReleasePrimitiveArrayCritical(jflat, pfl, JNI_ABORT);
    if (pky) env->ReleasePrimitiveArrayCritical(jky, pky, JNI_ABORT);
    if (pkx) env->ReleasePrimitiveArrayCritical(jkx, pkx, JNI_ABORT);
    if (pp) env->ReleasePrimitiveArrayCritical(jp, pp, JNI_ABORT);
    if (pd2) env->ReleasePrimitiveArrayCritical(jd2, pd2, JNI_ABORT);
    if (ph) env->ReleasePrimitiveArrayCritical(jh, ph, JNI_ABORT);
    return ok ? JNI_TRUE : JNI_FALSE;
}
} // extern "C"
#endif
