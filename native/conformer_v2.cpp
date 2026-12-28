// Svale vNext Native Conformer Gesture Encoder (SVC1).
// Self-contained C++17, zero C++ STL runtime dependency (pure C allocation + libc/libm),
// AVX2+FMA (x64) and ARM64 NEON SIMD micro-kernels for GEMM, DWConv, LayerNorm, and SDPA.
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

namespace svale {

constexpr int MAX_LETTERS = 29;
constexpr int BASE_CH = 38; // 12 motion + 4 local + 8 timing + 5 pos + 1 speed + 8 angular

static inline float clipf(float x, float lo, float hi) {
    return x < lo ? lo : (x > hi ? hi : x);
}

static inline float siluf(float x) {
    return x / (1.0f + std::exp(-x));
}

// 32-byte aligned buffer with zero STL dependency
struct Buf {
    float* ptr = nullptr;
    size_t len = 0;

    Buf() = default;
    ~Buf() { reset(); }
    Buf(const Buf&) = delete;
    Buf& operator=(const Buf&) = delete;
    Buf(Buf&& o) noexcept : ptr(o.ptr), len(o.len) { o.ptr = nullptr; o.len = 0; }
    Buf& operator=(Buf&& o) noexcept {
        if (this != &o) { reset(); ptr = o.ptr; len = o.len; o.ptr = nullptr; o.len = 0; }
        return *this;
    }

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
    float& operator[](size_t i) { return ptr[i]; }
    float operator[](size_t i) const { return ptr[i]; }
};

static inline float fp16_to_fp32(uint16_t h) {
    uint32_t sign = (uint32_t(h & 0x8000u)) << 16;
    uint32_t exp = (h >> 10) & 0x1Fu;
    uint32_t mant = h & 0x03FFu;
    uint32_t f;
    if (exp == 0) {
        if (mant == 0) {
            f = sign;
        } else {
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

// Fast horizontal dot product of length d (multiple of 8 on AVX2, 4 on NEON)
static inline float dot_vec(const float* __restrict a, const float* __restrict b, int d) {
    int i = 0;
#if defined(__AVX2__)
    __m256 acc = _mm256_setzero_ps();
    for (; i + 8 <= d; i += 8) {
        acc = _mm256_fmadd_ps(_mm256_loadu_ps(a + i), _mm256_loadu_ps(b + i), acc);
    }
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
    __m256 av = _mm256_set1_ps(a);
    for (; i + 8 <= d; i += 8) {
        _mm256_storeu_ps(y + i, _mm256_fmadd_ps(av, _mm256_loadu_ps(x + i), _mm256_loadu_ps(y + i)));
    }
#elif defined(__aarch64__)
    for (; i + 4 <= d; i += 4) {
        vst1q_f32(y + i, vfmaq_n_f32(vld1q_f32(y + i), vld1q_f32(x + i), a));
    }
#endif
    for (; i < d; ++i) y[i] += a * x[i];
}

// High-speed small GEMM: Y[M, N] = X[M, K] * W[K, N] + bias[N]
static void gemm_bias(const float* __restrict X, const float* __restrict W,
                      const float* __restrict bias, float* __restrict Y,
                      int M, int K, int N, bool accumulate = false) {
    if (!accumulate) {
        if (bias) {
            for (int m = 0; m < M; ++m) std::memcpy(Y + m * N, bias, size_t(N) * sizeof(float));
        } else {
            std::memset(Y, 0, size_t(M) * size_t(N) * sizeof(float));
        }
    } else if (bias) {
        for (int m = 0; m < M; ++m) {
            float* ym = Y + m * N;
            int n = 0;
#if defined(__AVX2__)
            for (; n + 8 <= N; n += 8) _mm256_storeu_ps(ym + n, _mm256_add_ps(_mm256_loadu_ps(ym + n), _mm256_loadu_ps(bias + n)));
#elif defined(__aarch64__)
            for (; n + 4 <= N; n += 4) vst1q_f32(ym + n, vaddq_f32(vld1q_f32(ym + n), vld1q_f32(bias + n)));
#endif
            for (; n < N; ++n) ym[n] += bias[n];
        }
    }

#if defined(__AVX2__)
    // 4-row x 24-col (12 YMM accumulators) or 4-row x 16-col AVX2+FMA micro-kernel
    int m = 0;
    for (; m + 4 <= M; m += 4) {
        const float* x0 = X + (m + 0) * K;
        const float* x1 = X + (m + 1) * K;
        const float* x2 = X + (m + 2) * K;
        const float* x3 = X + (m + 3) * K;
        float* y0 = Y + (m + 0) * N;
        float* y1 = Y + (m + 1) * N;
        float* y2 = Y + (m + 2) * N;
        float* y3 = Y + (m + 3) * N;
        int n = 0;
        for (; n + 16 <= N; n += 16) {
            __m256 c00 = _mm256_loadu_ps(y0 + n), c01 = _mm256_loadu_ps(y0 + n + 8);
            __m256 c10 = _mm256_loadu_ps(y1 + n), c11 = _mm256_loadu_ps(y1 + n + 8);
            __m256 c20 = _mm256_loadu_ps(y2 + n), c21 = _mm256_loadu_ps(y2 + n + 8);
            __m256 c30 = _mm256_loadu_ps(y3 + n), c31 = _mm256_loadu_ps(y3 + n + 8);
            const float* wk = W + n;
            for (int k = 0; k < K; ++k, wk += N) {
                __m256 w0 = _mm256_loadu_ps(wk);
                __m256 w1 = _mm256_loadu_ps(wk + 8);
                __m256 a0 = _mm256_set1_ps(x0[k]);
                __m256 a1 = _mm256_set1_ps(x1[k]);
                __m256 a2 = _mm256_set1_ps(x2[k]);
                __m256 a3 = _mm256_set1_ps(x3[k]);
                c00 = _mm256_fmadd_ps(a0, w0, c00); c01 = _mm256_fmadd_ps(a0, w1, c01);
                c10 = _mm256_fmadd_ps(a1, w0, c10); c11 = _mm256_fmadd_ps(a1, w1, c11);
                c20 = _mm256_fmadd_ps(a2, w0, c20); c21 = _mm256_fmadd_ps(a2, w1, c21);
                c30 = _mm256_fmadd_ps(a3, w0, c30); c31 = _mm256_fmadd_ps(a3, w1, c31);
            }
            _mm256_storeu_ps(y0 + n, c00); _mm256_storeu_ps(y0 + n + 8, c01);
            _mm256_storeu_ps(y1 + n, c10); _mm256_storeu_ps(y1 + n + 8, c11);
            _mm256_storeu_ps(y2 + n, c20); _mm256_storeu_ps(y2 + n + 8, c21);
            _mm256_storeu_ps(y3 + n, c30); _mm256_storeu_ps(y3 + n + 8, c31);
        }
        for (; n + 8 <= N; n += 8) {
            __m256 c0 = _mm256_loadu_ps(y0 + n);
            __m256 c1 = _mm256_loadu_ps(y1 + n);
            __m256 c2 = _mm256_loadu_ps(y2 + n);
            __m256 c3 = _mm256_loadu_ps(y3 + n);
            const float* wk = W + n;
            for (int k = 0; k < K; ++k, wk += N) {
                __m256 w0 = _mm256_loadu_ps(wk);
                c0 = _mm256_fmadd_ps(_mm256_set1_ps(x0[k]), w0, c0);
                c1 = _mm256_fmadd_ps(_mm256_set1_ps(x1[k]), w0, c1);
                c2 = _mm256_fmadd_ps(_mm256_set1_ps(x2[k]), w0, c2);
                c3 = _mm256_fmadd_ps(_mm256_set1_ps(x3[k]), w0, c3);
            }
            _mm256_storeu_ps(y0 + n, c0); _mm256_storeu_ps(y1 + n, c1);
            _mm256_storeu_ps(y2 + n, c2); _mm256_storeu_ps(y3 + n, c3);
        }
        for (; n < N; ++n) {
            float c0 = y0[n], c1 = y1[n], c2 = y2[n], c3 = y3[n];
            const float* wk = W + n;
            for (int k = 0; k < K; ++k, wk += N) {
                float wv = *wk;
                c0 += x0[k] * wv; c1 += x1[k] * wv; c2 += x2[k] * wv; c3 += x3[k] * wv;
            }
            y0[n] = c0; y1[n] = c1; y2[n] = c2; y3[n] = c3;
        }
    }
    for (; m < M; ++m) {
        const float* xm = X + m * K;
        float* ym = Y + m * N;
        for (int k = 0; k < K; ++k) axpy_vec(ym, W + k * N, xm[k], N);
    }
#elif defined(__aarch64__)
    // 4-row x 16-col ARM64 NEON micro-kernel (16 Q-registers)
    int m = 0;
    for (; m + 4 <= M; m += 4) {
        const float* x0 = X + (m + 0) * K;
        const float* x1 = X + (m + 1) * K;
        const float* x2 = X + (m + 2) * K;
        const float* x3 = X + (m + 3) * K;
        float* y0 = Y + (m + 0) * N;
        float* y1 = Y + (m + 1) * N;
        float* y2 = Y + (m + 2) * N;
        float* y3 = Y + (m + 3) * N;
        int n = 0;
        for (; n + 16 <= N; n += 16) {
            float32x4_t c00 = vld1q_f32(y0 + n), c01 = vld1q_f32(y0 + n + 4), c02 = vld1q_f32(y0 + n + 8), c03 = vld1q_f32(y0 + n + 12);
            float32x4_t c10 = vld1q_f32(y1 + n), c11 = vld1q_f32(y1 + n + 4), c12 = vld1q_f32(y1 + n + 8), c13 = vld1q_f32(y1 + n + 12);
            float32x4_t c20 = vld1q_f32(y2 + n), c21 = vld1q_f32(y2 + n + 4), c22 = vld1q_f32(y2 + n + 8), c23 = vld1q_f32(y2 + n + 12);
            float32x4_t c30 = vld1q_f32(y3 + n), c31 = vld1q_f32(y3 + n + 4), c32 = vld1q_f32(y3 + n + 8), c33 = vld1q_f32(y3 + n + 12);
            const float* wk = W + n;
            for (int k = 0; k < K; ++k, wk += N) {
                float32x4_t w0 = vld1q_f32(wk), w1 = vld1q_f32(wk + 4), w2 = vld1q_f32(wk + 8), w3 = vld1q_f32(wk + 12);
                c00 = vfmaq_n_f32(c00, w0, x0[k]); c01 = vfmaq_n_f32(c01, w1, x0[k]); c02 = vfmaq_n_f32(c02, w2, x0[k]); c03 = vfmaq_n_f32(c03, w3, x0[k]);
                c10 = vfmaq_n_f32(c10, w0, x1[k]); c11 = vfmaq_n_f32(c11, w1, x1[k]); c12 = vfmaq_n_f32(c12, w2, x1[k]); c13 = vfmaq_n_f32(c13, w3, x1[k]);
                c20 = vfmaq_n_f32(c20, w0, x2[k]); c21 = vfmaq_n_f32(c21, w1, x2[k]); c22 = vfmaq_n_f32(c22, w2, x2[k]); c23 = vfmaq_n_f32(c23, w3, x2[k]);
                c30 = vfmaq_n_f32(c30, w0, x3[k]); c31 = vfmaq_n_f32(c31, w1, x3[k]); c32 = vfmaq_n_f32(c32, w2, x3[k]); c33 = vfmaq_n_f32(c33, w3, x3[k]);
            }
            vst1q_f32(y0 + n, c00); vst1q_f32(y0 + n + 4, c01); vst1q_f32(y0 + n + 8, c02); vst1q_f32(y0 + n + 12, c03);
            vst1q_f32(y1 + n, c10); vst1q_f32(y1 + n + 4, c11); vst1q_f32(y1 + n + 8, c12); vst1q_f32(y1 + n + 12, c13);
            vst1q_f32(y2 + n, c20); vst1q_f32(y2 + n + 4, c21); vst1q_f32(y2 + n + 8, c22); vst1q_f32(y2 + n + 12, c23);
            vst1q_f32(y3 + n, c30); vst1q_f32(y3 + n + 4, c31); vst1q_f32(y3 + n + 8, c32); vst1q_f32(y3 + n + 12, c33);
        }
        for (; n + 4 <= N; n += 4) {
            float32x4_t c0 = vld1q_f32(y0 + n), c1 = vld1q_f32(y1 + n), c2 = vld1q_f32(y2 + n), c3 = vld1q_f32(y3 + n);
            const float* wk = W + n;
            for (int k = 0; k < K; ++k, wk += N) {
                float32x4_t w0 = vld1q_f32(wk);
                c0 = vfmaq_n_f32(c0, w0, x0[k]); c1 = vfmaq_n_f32(c1, w0, x1[k]);
                c2 = vfmaq_n_f32(c2, w0, x2[k]); c3 = vfmaq_n_f32(c3, w0, x3[k]);
            }
            vst1q_f32(y0 + n, c0); vst1q_f32(y1 + n, c1); vst1q_f32(y2 + n, c2); vst1q_f32(y3 + n, c3);
        }
        for (; n < N; ++n) {
            float c0 = y0[n], c1 = y1[n], c2 = y2[n], c3 = y3[n];
            const float* wk = W + n;
            for (int k = 0; k < K; ++k, wk += N) {
                float wv = *wk;
                c0 += x0[k] * wv; c1 += x1[k] * wv; c2 += x2[k] * wv; c3 += x3[k] * wv;
            }
            y0[n] = c0; y1[n] = c1; y2[n] = c2; y3[n] = c3;
        }
    }
    for (; m < M; ++m) {
        const float* xm = X + m * K;
        float* ym = Y + m * N;
        for (int k = 0; k < K; ++k) axpy_vec(ym, W + k * N, xm[k], N);
    }
#else
    for (int m = 0; m < M; ++m) {
        const float* xm = X + m * K;
        float* ym = Y + m * N;
        for (int k = 0; k < K; ++k) axpy_vec(ym, W + k * N, xm[k], N);
    }
#endif
}

static void layer_norm(const float* __restrict x, const float* __restrict gamma,
                       const float* __restrict beta, float* __restrict out, int T, int W) {
    const float invW = 1.0f / float(W);
    for (int t = 0; t < T; ++t) {
        const float* xt = x + t * W;
        float* yt = out + t * W;
        float sum = 0.0f;
        for (int j = 0; j < W; ++j) sum += xt[j];
        float mean = sum * invW;
        float var = 0.0f;
        for (int j = 0; j < W; ++j) { float d = xt[j] - mean; var += d * d; }
        float inv = 1.0f / std::sqrt(var * invW + 1e-5f);
        int j = 0;
#if defined(__AVX2__)
        __m256 mv = _mm256_set1_ps(mean);
        __m256 iv = _mm256_set1_ps(inv);
        for (; j + 8 <= W; j += 8) {
            __m256 v = _mm256_mul_ps(_mm256_sub_ps(_mm256_loadu_ps(xt + j), mv), iv);
            _mm256_storeu_ps(yt + j, _mm256_fmadd_ps(v, _mm256_loadu_ps(gamma + j), _mm256_loadu_ps(beta + j)));
        }
#elif defined(__aarch64__)
        float32x4_t mv = vdupq_n_f32(mean);
        float32x4_t iv = vdupq_n_f32(inv);
        for (; j + 4 <= W; j += 4) {
            float32x4_t v = vmulq_f32(vsubq_f32(vld1q_f32(xt + j), mv), iv);
            vst1q_f32(yt + j, vfmaq_f32(vld1q_f32(beta + j), v, vld1q_f32(gamma + j)));
        }
#endif
        for (; j < W; ++j) yt[j] = (xt[j] - mean) * inv * gamma[j] + beta[j];
    }
}

struct BlockWeights {
    Buf norm_w, norm_b;
    Buf dw_w, dw_b;
    Buf mix_w, mix_b;
    Buf attn_w, attn_b;
    Buf qkv_w, qkv_b;
    Buf proj_w, proj_b;
    Buf mlp_ln_w, mlp_ln_b;
    Buf mlp1_w, mlp1_b;
    Buf mlp2_w, mlp2_b;
};

struct ConformerModel {
    int T = 64, W = 160, blocks = 5, heads = 4, mlp_dim = 480;
    int stem_k = 5, dw_k = 7, in_ch = 64, dtype = 1, letters = 26;
    float key_x[MAX_LETTERS]{}, key_y[MAX_LETTERS]{};
    float g_bias[MAX_LETTERS]{}, g_scale[MAX_LETTERS]{};
    float s_bias[MAX_LETTERS]{}, s_scale[MAX_LETTERS]{};
    Buf stem_w, stem_b;
    BlockWeights* layers = nullptr;
    Buf out_ln_w, out_ln_b;
    Buf head_w, head_b;

    ConformerModel() {
        const char* rows[3] = {"qwertyuiop", "asdfghjkl", "zxcvbnm"};
        for (int j = 0; j < 3; ++j) {
            int len = int(std::strlen(rows[j]));
            for (int i = 0; i < len; ++i) {
                int k = rows[j][i] - 'a';
                key_x[k] = i + 0.5f + (10 - len) * 0.5f;
                key_y[k] = (j + 0.5f) * 1.32f;
            }
        }
    }

    ~ConformerModel() {
        if (layers) {
            for (int b = 0; b < blocks; ++b) layers[b].~BlockWeights();
            std::free(layers);
        }
    }

    static bool read_exact(std::FILE* f, void* dst, size_t bytes) {
        return std::fread(dst, 1, bytes, f) == bytes;
    }
    static bool read_i32(std::FILE* f, int32_t& v) { return read_exact(f, &v, 4); }
    static bool read_f32(std::FILE* f, size_t n, Buf& v) {
        return v.alloc(n) && read_exact(f, v.data(), n * 4);
    }

    bool read_weights(std::FILE* f, size_t n, Buf& v) const {
        if (dtype == 0) return read_f32(f, n, v);
        if (dtype == 1) {
            uint16_t* raw = static_cast<uint16_t*>(std::malloc(n * 2));
            if (!raw) return false;
            bool ok = read_exact(f, raw, n * 2) && v.alloc(n);
            if (ok) {
                for (size_t i = 0; i < n; ++i) v[i] = fp16_to_fp32(raw[i]);
            }
            std::free(raw);
            return ok;
        }
        return false;
    }

    bool load_stream(std::FILE* in, bool check_eof) {
        bool ok = false;
        do {
            char magic[4];
            if (!read_exact(in, magic, 4)) break;
            bool is_v1 = (std::memcmp(magic, "SVC1", 4) == 0);
            bool is_v2 = (std::memcmp(magic, "SVC2", 4) == 0);
            if (!is_v1 && !is_v2) break;
            if (!read_i32(in, T) || !read_i32(in, W) || !read_i32(in, blocks) || !read_i32(in, heads) ||
                !read_i32(in, mlp_dim) || !read_i32(in, stem_k) || !read_i32(in, dw_k) ||
                !read_i32(in, in_ch) || !read_i32(in, dtype)) break;
            letters = 26;
            if (is_v2 && !read_i32(in, letters)) break;
            if (T <= 0 || W <= 0 || blocks <= 0 || heads <= 0 || W % heads != 0 ||
                letters <= 0 || letters > MAX_LETTERS || in_ch != BASE_CH + letters) break;

            Buf sp;
            if (!read_f32(in, size_t(4) * letters, sp)) break;
            std::memcpy(g_bias,  sp.data() + 0 * letters, size_t(letters) * sizeof(float));
            std::memcpy(g_scale, sp.data() + 1 * letters, size_t(letters) * sizeof(float));
            std::memcpy(s_bias,  sp.data() + 2 * letters, size_t(letters) * sizeof(float));
            std::memcpy(s_scale, sp.data() + 3 * letters, size_t(letters) * sizeof(float));

            if (!read_f32(in, W, stem_b) || !read_weights(in, size_t(stem_k) * in_ch * W, stem_w)) break;

            if (layers) {
                for (int b = 0; b < blocks; ++b) layers[b].~BlockWeights();
                std::free(layers);
                layers = nullptr;
            }
            layers = static_cast<BlockWeights*>(std::calloc(size_t(blocks), sizeof(BlockWeights)));
            if (!layers) break;
            bool blk_ok = true;
            for (int b = 0; b < blocks; ++b) {
                auto& L = layers[b];
                if (!read_f32(in, W, L.norm_w) || !read_f32(in, W, L.norm_b) ||
                    !read_f32(in, W, L.dw_b)   || !read_weights(in, size_t(dw_k) * W, L.dw_w) ||
                    !read_f32(in, W, L.mix_b)  || !read_weights(in, size_t(W) * W, L.mix_w) ||
                    !read_f32(in, W, L.attn_w) || !read_f32(in, W, L.attn_b) ||
                    !read_f32(in, 3 * W, L.qkv_b) || !read_weights(in, size_t(W) * 3 * W, L.qkv_w) ||
                    !read_f32(in, W, L.proj_b) || !read_weights(in, size_t(W) * W, L.proj_w) ||
                    !read_f32(in, W, L.mlp_ln_w) || !read_f32(in, W, L.mlp_ln_b) ||
                    !read_f32(in, mlp_dim, L.mlp1_b) || !read_weights(in, size_t(W) * mlp_dim, L.mlp1_w) ||
                    !read_f32(in, W, L.mlp2_b) || !read_weights(in, size_t(mlp_dim) * W, L.mlp2_w)) {
                    blk_ok = false;
                    break;
                }
            }
            if (!blk_ok) break;
            if (!read_f32(in, W, out_ln_w) || !read_f32(in, W, out_ln_b) ||
                !read_f32(in, size_t(2) * letters, head_b) || !read_weights(in, size_t(W) * 2 * letters, head_w))
                break;
            if (check_eof) {
                char extra;
                if (std::fread(&extra, 1, 1, in) != 0) break;
            }
            ok = true;
        } while (false);
        return ok;
    }

    bool load(const char* path) {
        std::FILE* in = std::fopen(path, "rb");
        if (!in) return false;
        bool ok = load_stream(in, true);
        std::fclose(in);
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
        std::FILE* in = ::fdopen(dfd, "rb");
        if (!in) { ::close(dfd); return false; }
        bool ok = load_stream(in, false);
        if (ok) {
            off_t end_pos = ::ftello(in);
            if (end_pos - static_cast<off_t>(offset) != static_cast<off_t>(length)) ok = false;
        }
        std::fclose(in);
        return ok;
    }
#endif

    struct Workspace {
        Buf feat, dist2, im2col, x, norm, dw, qkv, att_out, scores, mlp, logits;
        bool alloc(const ConformerModel& m) {
            return feat.alloc(size_t(m.T) * m.in_ch) &&
                   dist2.alloc(size_t(m.T) * m.letters) &&
                   im2col.alloc(size_t(m.T) * m.stem_k * m.in_ch) &&
                   x.alloc(size_t(m.T) * m.W) &&
                   norm.alloc(size_t(m.T) * m.W) &&
                   dw.alloc(size_t(m.T) * m.W) &&
                   qkv.alloc(size_t(m.T) * 3 * m.W) &&
                   att_out.alloc(size_t(m.T) * m.W) &&
                   scores.alloc(size_t(m.T) * m.T) &&
                   mlp.alloc(size_t(m.T) * m.mlp_dim) &&
                   logits.alloc(size_t(m.T) * 2 * m.letters);
        }
    };

    void forward(
        const float* p, float* g_out, float* s_out, Workspace& ws,
        const float* kx = nullptr, const float* ky = nullptr,
        float cols = 10.0f, float row1_off = 0.5f, float row2_off = 1.5f, int active_keys = 26
    ) const {
        const float* use_kx = kx ? kx : key_x;
        const float* use_ky = ky ? ky : key_y;
        const float inv_col2 = 2.0f / (cols > 1.0f ? cols : 10.0f);
        const int act_k = (active_keys > 0 && active_keys <= letters) ? active_keys : letters;
        const int half_stem = stem_k / 2;
        const int half_dw = dw_k / 2;
        const int d_head = W / heads;
        const float attn_scale = 1.0f / std::sqrt(float(d_head));

        const float seconds = std::fmax(1.0f, clipf(p[(T - 1) * 4 + 2], 0.0f, 15000.0f));
        const float length  = std::fmax(0.01f, p[(T - 1) * 4 + 3]);
        const float logLen  = std::log1p(length) - 2.5f;
        const float logSec  = std::log(seconds) - 6.5f;
        const float speed   = std::fmin(6.0f, (length / seconds) * 50.0f);
        static constexpr int STENCIL[6] = {-1, 1, -3, 3, -7, 7};

        for (int t = 0; t < T; ++t) {
            const float px = p[t * 4 + 0];
            const float py = p[t * 4 + 1];
            const float pt = clipf(p[t * 4 + 2], 0.0f, 15000.0f);
            const float pa = p[t * 4 + 3];
            float* f = ws.feat.data() + t * in_ch;
            int c = 0;
            for (int s = 0; s < 6; ++s) {
                int j = t + STENCIL[s];
                if (j < 0) j = 0; else if (j >= T) j = T - 1;
                f[c++] = clipf(p[j * 4 + 0] - px, -4.0f, 4.0f);
                f[c++] = clipf(p[j * 4 + 1] - py, -4.0f, 4.0f);
            }
            float row = clipf(std::floor(py / 1.32f), 0.0f, 2.0f);
            float r_off = (row < 0.5f) ? 0.0f : ((row < 1.5f) ? row1_off : row2_off);
            float unit = px - r_off;
            f[c++] = unit - std::floor(unit) - 0.5f;
            f[c++] = py - (row + 0.5f) * 1.32f;
            f[c++] = px * inv_col2 - 1.0f;
            f[c++] = py * 0.5f - 1.0f;

            int prev_i = t > 0 ? t - 1 : 0;
            int next_i = t + 1 < T ? t + 1 : T - 1;
            float pt_prev = clipf(p[prev_i * 4 + 2], 0.0f, 15000.0f);
            float pt_next = clipf(p[next_i * 4 + 2], 0.0f, 15000.0f);
            f[c++] = pt / seconds;
            f[c++] = pa / length;
            f[c++] = logLen;
            f[c++] = logSec;
            f[c++] = std::log1p(std::fmax(0.0f, pt - pt_prev)) - 3.0f;
            f[c++] = std::log1p(std::fmax(0.0f, pt_next - pt)) - 3.0f;
            f[c++] = pa - p[prev_i * 4 + 3];
            f[c++] = p[next_i * 4 + 3] - pa;

            f[c++] = (t == 0) ? 1.0f : 0.0f;
            f[c++] = (t == T - 1) ? 1.0f : 0.0f;
            f[c++] = std::fmax(0.0f, 1.0f - t / 5.0f);
            f[c++] = std::fmax(0.0f, 1.0f - (T - 1 - t) / 5.0f);
            f[c++] = 2.0f * t / float(T > 1 ? T - 1 : 1) - 1.0f;

            float* d2 = ws.dist2.data() + t * letters;
            for (int k = 0; k < letters; ++k) {
                if (k < act_k) {
                    float dx = px - use_kx[k], dy = py - use_ky[k];
                    float sq = dx * dx + dy * dy;
                    d2[k] = sq;
                    f[c++] = std::exp(-1.35f * sq);
                } else {
                    d2[k] = 100.0f;
                    f[c++] = 0.0f;
                }
            }
            f[c++] = speed;

            int li = t >= 2 ? t - 2 : 0;
            int ri = t + 2 < T ? t + 2 : T - 1;
            float dx1 = px - p[li * 4 + 0], dy1 = py - p[li * 4 + 1];
            float n1 = std::fmax(0.04f, std::hypot(dx1, dy1));
            float ux1 = dx1 / n1, uy1 = dy1 / n1;
            float dx2 = p[ri * 4 + 0] - px, dy2 = p[ri * 4 + 1] - py;
            float n2 = std::fmax(0.04f, std::hypot(dx2, dy2));
            float ux2 = dx2 / n2, uy2 = dy2 / n2;
            f[c++] = ux1; f[c++] = uy1;
            f[c++] = ux2; f[c++] = uy2;
            f[c++] = ux1 * ux2 + uy1 * uy2;
            f[c++] = ux1 * uy2 - uy1 * ux2;
            f[c++] = clipf(p[ri * 4 + 3] - p[li * 4 + 3], 0.0f, 6.0f);
            f[c++] = std::log1p(std::fmax(0.0f, p[ri * 4 + 2] - p[li * 4 + 2])) - 3.0f;
        }

        const int stem_in = stem_k * in_ch;
        for (int t = 0; t < T; ++t) {
            float* dst = ws.im2col.data() + t * stem_in;
            for (int tap = 0; tap < stem_k; ++tap) {
                int src_t = t + tap - half_stem;
                if (src_t < 0 || src_t >= T) {
                    std::memset(dst + tap * in_ch, 0, size_t(in_ch) * sizeof(float));
                } else {
                    std::memcpy(dst + tap * in_ch, ws.feat.data() + src_t * in_ch, size_t(in_ch) * sizeof(float));
                }
            }
        }
        gemm_bias(ws.im2col.data(), stem_w.data(), stem_b.data(), ws.x.data(), T, stem_in, W, false);
        for (int i = 0; i < T * W; ++i) ws.x[i] = siluf(ws.x[i]);

        for (int b = 0; b < blocks; ++b) {
            const auto& L = layers[b];

            // 3a. Vectorized DWConv7 + SiLU + mix GEMM
            layer_norm(ws.x.data(), L.norm_w.data(), L.norm_b.data(), ws.norm.data(), T, W);
            for (int t = 0; t < T; ++t) {
                float* out = ws.dw.data() + t * W;
                std::memcpy(out, L.dw_b.data(), size_t(W) * sizeof(float));
                for (int tap = 0; tap < dw_k; ++tap) {
                    int st = t + tap - half_dw;
                    if (st < 0 || st >= T) continue;
                    const float* xn = ws.norm.data() + st * W;
                    const float* wk = L.dw_w.data() + tap * W;
                    int j = 0;
#if defined(__AVX2__)
                    for (; j + 8 <= W; j += 8) {
                        _mm256_storeu_ps(out + j, _mm256_fmadd_ps(_mm256_loadu_ps(xn + j), _mm256_loadu_ps(wk + j), _mm256_loadu_ps(out + j)));
                    }
#elif defined(__aarch64__)
                    for (; j + 4 <= W; j += 4) {
                        vst1q_f32(out + j, vfmaq_f32(vld1q_f32(out + j), vld1q_f32(xn + j), vld1q_f32(wk + j)));
                    }
#endif
                    for (; j < W; ++j) out[j] += xn[j] * wk[j];
                }
                for (int j = 0; j < W; ++j) out[j] = siluf(out[j]);
            }
            gemm_bias(ws.dw.data(), L.mix_w.data(), L.mix_b.data(), ws.x.data(), T, W, W, true);

            // 3b. Vectorized Multi-Head Self-Attention
            layer_norm(ws.x.data(), L.attn_w.data(), L.attn_b.data(), ws.norm.data(), T, W);
            gemm_bias(ws.norm.data(), L.qkv_w.data(), L.qkv_b.data(), ws.qkv.data(), T, W, 3 * W, false);

            for (int h = 0; h < heads; ++h) {
                const int h_off = h * d_head;
                for (int i = 0; i < T; ++i) {
                    const float* qi = ws.qkv.data() + i * 3 * W + h_off;
                    float* si = ws.scores.data() + i * T;
                    float peak = -1e30f;
                    for (int j = 0; j < T; ++j) {
                        const float* kj = ws.qkv.data() + j * 3 * W + W + h_off;
                        float v = dot_vec(qi, kj, d_head) * attn_scale;
                        si[j] = v;
                        if (v > peak) peak = v;
                    }
                    float denom = 0.0f;
                    for (int j = 0; j < T; ++j) {
                        float e = std::exp(si[j] - peak);
                        si[j] = e;
                        denom += e;
                    }
                    float inv_d = 1.0f / denom;
                    float* oi = ws.att_out.data() + i * W + h_off;
                    std::memset(oi, 0, size_t(d_head) * sizeof(float));
                    for (int j = 0; j < T; ++j) {
                        axpy_vec(oi, ws.qkv.data() + j * 3 * W + 2 * W + h_off, si[j] * inv_d, d_head);
                    }
                }
            }
            gemm_bias(ws.att_out.data(), L.proj_w.data(), L.proj_b.data(), ws.x.data(), T, W, W, true);

            // 3c. Feed-forward MLP
            layer_norm(ws.x.data(), L.mlp_ln_w.data(), L.mlp_ln_b.data(), ws.norm.data(), T, W);
            gemm_bias(ws.norm.data(), L.mlp1_w.data(), L.mlp1_b.data(), ws.mlp.data(), T, W, mlp_dim, false);
            for (int i = 0; i < T * mlp_dim; ++i) ws.mlp[i] = siluf(ws.mlp[i]);
            gemm_bias(ws.mlp.data(), L.mlp2_w.data(), L.mlp2_b.data(), ws.x.data(), T, mlp_dim, W, true);
        }

        layer_norm(ws.x.data(), out_ln_w.data(), out_ln_b.data(), ws.norm.data(), T, W);
        gemm_bias(ws.norm.data(), head_w.data(), head_b.data(), ws.logits.data(), T, W, 2 * letters, false);

        for (int t = 0; t < T; ++t) {
            const float* z = ws.logits.data() + t * 2 * letters;
            const float* d2 = ws.dist2.data() + t * letters;
            float* go = g_out + t * letters;
            float* so = s_out + t * letters;
            for (int k = 0; k < letters; ++k) {
                if (k < act_k) {
                    go[k] = z[k] + g_bias[k] - g_scale[k] * d2[k];
                    so[k] = z[letters + k] + s_bias[k] - s_scale[k] * d2[k];
                } else {
                    go[k] = -100.0f;
                    so[k] = -100.0f;
                }
            }
        }
    }
};

} // namespace svale

extern "C" {

#ifdef _WIN32
#define SVALE_API __declspec(dllexport)
#else
#define SVALE_API __attribute__((visibility("default")))
#endif

struct SvaleConformerHandle {
    svale::ConformerModel model;
    svale::ConformerModel::Workspace ws;
};

SVALE_API void* svale_conformer_load(const char* path) {
    if (!path) return nullptr;
    auto* h = static_cast<SvaleConformerHandle*>(std::calloc(1, sizeof(SvaleConformerHandle)));
    if (!h) return nullptr;
    const char* rows[3] = {"qwertyuiop", "asdfghjkl", "zxcvbnm"};
    for (int j = 0; j < 3; ++j) {
        int len = int(std::strlen(rows[j]));
        for (int i = 0; i < len; ++i) {
            int k = rows[j][i] - 'a';
            h->model.key_x[k] = i + 0.5f + (10 - len) * 0.5f;
            h->model.key_y[k] = (j + 0.5f) * 1.32f;
        }
    }
    if (!h->model.load(path) || !h->ws.alloc(h->model)) {
        h->~SvaleConformerHandle();
        std::free(h);
        return nullptr;
    }
    return h;
}

#ifndef _WIN32
SVALE_API void* svale_conformer_load_fd(int fd, int64_t offset, int64_t length) {
    auto* h = static_cast<SvaleConformerHandle*>(std::calloc(1, sizeof(SvaleConformerHandle)));
    if (!h) return nullptr;
    const char* rows[3] = {"qwertyuiop", "asdfghjkl", "zxcvbnm"};
    for (int j = 0; j < 3; ++j) {
        int len = int(std::strlen(rows[j]));
        for (int i = 0; i < len; ++i) {
            int k = rows[j][i] - 'a';
            h->model.key_x[k] = i + 0.5f + (10 - len) * 0.5f;
            h->model.key_y[k] = (j + 0.5f) * 1.32f;
        }
    }
    if (!h->model.load_fd(fd, offset, length) || !h->ws.alloc(h->model)) {
        h->~SvaleConformerHandle();
        std::free(h);
        return nullptr;
    }
    return h;
}
#endif

SVALE_API void svale_conformer_free(void* ptr) {
    if (!ptr) return;
    auto* h = static_cast<SvaleConformerHandle*>(ptr);
    h->~SvaleConformerHandle();
    std::free(h);
}

SVALE_API int svale_conformer_steps(void* ptr) {
    return ptr ? static_cast<SvaleConformerHandle*>(ptr)->model.T : 0;
}

SVALE_API int svale_conformer_width(void* ptr) {
    return ptr ? static_cast<SvaleConformerHandle*>(ptr)->model.W : 0;
}

SVALE_API int svale_conformer_letters(void* ptr) {
    return ptr ? static_cast<SvaleConformerHandle*>(ptr)->model.letters : 0;
}

SVALE_API int svale_conformer_run(void* ptr, const float* path_t4, float* g_out, float* s_out) {
    if (!ptr || !path_t4 || !g_out || !s_out) return 0;
    auto* h = static_cast<SvaleConformerHandle*>(ptr);
    h->model.forward(path_t4, g_out, s_out, h->ws);
    return 1;
}

SVALE_API int svale_conformer_run_with_hidden(
    void* ptr, const float* path_t4, float* g_out, float* s_out, float* hidden_out, float* dist2_out) {
    if (!ptr || !path_t4 || !g_out || !s_out) return 0;
    auto* h = static_cast<SvaleConformerHandle*>(ptr);
    h->model.forward(path_t4, g_out, s_out, h->ws);
    if (hidden_out) {
        std::memcpy(hidden_out, h->ws.norm.data(), size_t(h->model.T) * h->model.W * sizeof(float));
    }
    if (dist2_out) {
        std::memcpy(dist2_out, h->ws.dist2.data(), size_t(h->model.T) * h->model.letters * sizeof(float));
    }
    return 1;
}

SVALE_API int svale_conformer_run_layout(
    void* ptr, const float* path_t4, const float* kx, const float* ky,
    float cols, float r1_off, float r2_off, int active_keys,
    float* g_out, float* s_out, float* hidden_out, float* dist2_out) {
    if (!ptr || !path_t4 || !g_out || !s_out) return 0;
    auto* h = static_cast<SvaleConformerHandle*>(ptr);
    h->model.forward(path_t4, g_out, s_out, h->ws, kx, ky, cols, r1_off, r2_off, active_keys);
    if (hidden_out) {
        std::memcpy(hidden_out, h->ws.norm.data(), size_t(h->model.T) * h->model.W * sizeof(float));
    }
    if (dist2_out) {
        std::memcpy(dist2_out, h->ws.dist2.data(), size_t(h->model.T) * h->model.letters * sizeof(float));
    }
    return 1;
}

} // extern "C"

#ifdef SVALE_WITH_JNI
extern "C" {

JNIEXPORT jlong JNICALL Java_dk_svale_ime_ConformerStroke_nativeLoad(JNIEnv* env, jclass, jstring jpath) {
    if (!jpath) return 0;
    const char* path = env->GetStringUTFChars(jpath, nullptr);
    void* handle = svale_conformer_load(path);
    env->ReleaseStringUTFChars(jpath, path);
    return reinterpret_cast<jlong>(handle);
}

JNIEXPORT jlong JNICALL Java_dk_svale_ime_ConformerStroke_nativeLoadFd(JNIEnv*, jclass, jint fd, jlong offset, jlong length) {
#ifndef _WIN32
    return reinterpret_cast<jlong>(svale_conformer_load_fd(int(fd), int64_t(offset), int64_t(length)));
#else
    (void)fd; (void)offset; (void)length;
    return 0;
#endif
}

JNIEXPORT void JNICALL Java_dk_svale_ime_ConformerStroke_nativeFree(JNIEnv*, jclass, jlong handle) {
    svale_conformer_free(reinterpret_cast<void*>(handle));
}

JNIEXPORT jint JNICALL Java_dk_svale_ime_ConformerStroke_nativeSteps(JNIEnv*, jclass, jlong handle) {
    return svale_conformer_steps(reinterpret_cast<void*>(handle));
}

JNIEXPORT jint JNICALL Java_dk_svale_ime_ConformerStroke_nativeWidth(JNIEnv*, jclass, jlong handle) {
    return svale_conformer_width(reinterpret_cast<void*>(handle));
}

JNIEXPORT jint JNICALL Java_dk_svale_ime_ConformerStroke_nativeLetters(JNIEnv*, jclass, jlong handle) {
    return svale_conformer_letters(reinterpret_cast<void*>(handle));
}

JNIEXPORT jboolean JNICALL Java_dk_svale_ime_ConformerStroke_nativeForward(
    JNIEnv* env, jclass, jlong handle, jfloatArray jpath, jfloatArray jg, jfloatArray js) {
    auto* h = reinterpret_cast<SvaleConformerHandle*>(handle);
    if (!h || !jpath || !jg || !js) return JNI_FALSE;
    int T = h->model.T, L = h->model.letters;
    if (env->GetArrayLength(jpath) != T * 4 ||
        env->GetArrayLength(jg) != T * L ||
        env->GetArrayLength(js) != T * L) return JNI_FALSE;
    jfloat* p = static_cast<jfloat*>(env->GetPrimitiveArrayCritical(jpath, nullptr));
    jfloat* g = static_cast<jfloat*>(env->GetPrimitiveArrayCritical(jg, nullptr));
    jfloat* s = static_cast<jfloat*>(env->GetPrimitiveArrayCritical(js, nullptr));
    bool ok = p && g && s;
    if (ok) h->model.forward(p, g, s, h->ws);
    if (s) env->ReleasePrimitiveArrayCritical(js, s, ok ? 0 : JNI_ABORT);
    if (g) env->ReleasePrimitiveArrayCritical(jg, g, ok ? 0 : JNI_ABORT);
    if (p) env->ReleasePrimitiveArrayCritical(jpath, p, JNI_ABORT);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_dk_svale_ime_ConformerStroke_nativeForwardWithHidden(
    JNIEnv* env, jclass, jlong handle, jfloatArray jpath, jfloatArray jg, jfloatArray js,
    jfloatArray jhidden, jfloatArray jdist2) {
    auto* h = reinterpret_cast<SvaleConformerHandle*>(handle);
    if (!h || !jpath || !jg || !js || !jhidden || !jdist2) return JNI_FALSE;
    int T = h->model.T, W = h->model.W, L = h->model.letters;
    if (env->GetArrayLength(jpath) != T * 4 ||
        env->GetArrayLength(jg) != T * L ||
        env->GetArrayLength(js) != T * L ||
        env->GetArrayLength(jhidden) != T * W ||
        env->GetArrayLength(jdist2) != T * L) return JNI_FALSE;
    jfloat* p = static_cast<jfloat*>(env->GetPrimitiveArrayCritical(jpath, nullptr));
    jfloat* g = static_cast<jfloat*>(env->GetPrimitiveArrayCritical(jg, nullptr));
    jfloat* s = static_cast<jfloat*>(env->GetPrimitiveArrayCritical(js, nullptr));
    jfloat* hd = static_cast<jfloat*>(env->GetPrimitiveArrayCritical(jhidden, nullptr));
    jfloat* d2 = static_cast<jfloat*>(env->GetPrimitiveArrayCritical(jdist2, nullptr));
    bool ok = p && g && s && hd && d2;
    if (ok) svale_conformer_run_with_hidden(h, p, g, s, hd, d2);
    if (d2) env->ReleasePrimitiveArrayCritical(jdist2, d2, ok ? 0 : JNI_ABORT);
    if (hd) env->ReleasePrimitiveArrayCritical(jhidden, hd, ok ? 0 : JNI_ABORT);
    if (s) env->ReleasePrimitiveArrayCritical(js, s, ok ? 0 : JNI_ABORT);
    if (g) env->ReleasePrimitiveArrayCritical(jg, g, ok ? 0 : JNI_ABORT);
    if (p) env->ReleasePrimitiveArrayCritical(jpath, p, JNI_ABORT);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_dk_svale_ime_ConformerStroke_nativeForwardLayout(
    JNIEnv* env, jclass, jlong handle, jfloatArray jpath, jfloatArray jkx, jfloatArray jky,
    jfloat cols, jfloat r1Off, jfloat r2Off, jint activeKeys,
    jfloatArray jg, jfloatArray js, jfloatArray jhidden, jfloatArray jdist2) {
    auto* h = reinterpret_cast<SvaleConformerHandle*>(handle);
    if (!h || !jpath || !jkx || !jky || !jg || !js) return JNI_FALSE;
    int T = h->model.T, W = h->model.W, L = h->model.letters;
    if (env->GetArrayLength(jpath) != T * 4 ||
        env->GetArrayLength(jkx) < L ||
        env->GetArrayLength(jky) < L ||
        env->GetArrayLength(jg) != T * L ||
        env->GetArrayLength(js) != T * L) return JNI_FALSE;
    if (jhidden && env->GetArrayLength(jhidden) != T * W) return JNI_FALSE;
    if (jdist2 && env->GetArrayLength(jdist2) != T * L) return JNI_FALSE;
    jfloat* p  = static_cast<jfloat*>(env->GetPrimitiveArrayCritical(jpath, nullptr));
    jfloat* kx = static_cast<jfloat*>(env->GetPrimitiveArrayCritical(jkx, nullptr));
    jfloat* ky = static_cast<jfloat*>(env->GetPrimitiveArrayCritical(jky, nullptr));
    jfloat* g  = static_cast<jfloat*>(env->GetPrimitiveArrayCritical(jg, nullptr));
    jfloat* s  = static_cast<jfloat*>(env->GetPrimitiveArrayCritical(js, nullptr));
    jfloat* hd = jhidden ? static_cast<jfloat*>(env->GetPrimitiveArrayCritical(jhidden, nullptr)) : nullptr;
    jfloat* d2 = jdist2 ? static_cast<jfloat*>(env->GetPrimitiveArrayCritical(jdist2, nullptr)) : nullptr;
    bool ok = p && kx && ky && g && s && (!jhidden || hd) && (!jdist2 || d2);
    if (ok) svale_conformer_run_layout(h, p, kx, ky, cols, r1Off, r2Off, int(activeKeys), g, s, hd, d2);
    if (d2) env->ReleasePrimitiveArrayCritical(jdist2, d2, ok ? 0 : JNI_ABORT);
    if (hd) env->ReleasePrimitiveArrayCritical(jhidden, hd, ok ? 0 : JNI_ABORT);
    if (s)  env->ReleasePrimitiveArrayCritical(js, s, ok ? 0 : JNI_ABORT);
    if (g)  env->ReleasePrimitiveArrayCritical(jg, g, ok ? 0 : JNI_ABORT);
    if (ky) env->ReleasePrimitiveArrayCritical(jky, ky, JNI_ABORT);
    if (kx) env->ReleasePrimitiveArrayCritical(jkx, kx, JNI_ABORT);
    if (p)  env->ReleasePrimitiveArrayCritical(jpath, p, JNI_ABORT);
    return ok ? JNI_TRUE : JNI_FALSE;
}

} // extern "C"
#endif
