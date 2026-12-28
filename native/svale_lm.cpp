// Svale V2 Flagship On-Device Language Model Engine (SVLM v1).
// Zero-STL C++17 (pure libc/libm, 16 KB ELF page-aligned on Android ARM64),
// AVX2+FMA (x64) and ARM64 NEON + dotprod (Android) Q4_0 / Q8_0 kernels with
// Prefix KV-Cache, instant 0.01 ms single-token lookup, batched multi-token /
// 1-word-lookahead branch scoring, and built-in exact BPE tokenizer.
// Supports both Gemma-3 (arch=1) and Llama/SmolLM (arch=0).
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>

#if defined(__aarch64__)
#include <arm_neon.h>
#elif defined(_M_X64) || defined(__AVX2__)
#include <immintrin.h>
#endif

#ifdef _WIN32
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <process.h>
#else
#include <pthread.h>
#include <sys/mman.h>
#include <unistd.h>
#endif

#ifdef SVALE_WITH_JNI
#include <jni.h>
#endif

namespace svlm {

static inline void* aligned_alloc32(size_t bytes) {
    if (bytes == 0) return nullptr;
    size_t sz = ((bytes + 31u) / 32u) * 32u;
#ifdef _WIN32
    return _aligned_malloc(sz, 32);
#else
    void* p = nullptr;
    return posix_memalign(&p, 32, sz) == 0 ? p : nullptr;
#endif
}

static inline void aligned_free32(void* p) {
    if (!p) return;
#ifdef _WIN32
    _aligned_free(p);
#else
    std::free(p);
#endif
}

static inline float fp16_to_fp32(uint16_t h) {
    uint32_t sign = uint32_t(h & 0x8000u) << 16;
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

static inline float siluf(float x) {
    return x / (1.0f + std::exp(-x));
}

static inline float gelu_tanhf(float x) {
    // Exact PyTorch gelu(approximate='tanh')
    constexpr float kSqrt2OverPi = 0.7978845608028654f;
    float inner = kSqrt2OverPi * (x + 0.044715f * x * x * x);
    return 0.5f * x * (1.0f + std::tanh(inner));
}

// Q4_0 group-32 block: 2B fp16 scale + 16B packed nibbles (0..15 low, 16..31 high) = 18 bytes
struct BlockQ4 {
    uint16_t d_f16;
    uint8_t qs[16];
};
static_assert(sizeof(BlockQ4) == 18, "BlockQ4 size mismatch");

// Q8_0 group-32 block: 2B fp16 scale + 32B int8 = 34 bytes
struct BlockQ8 {
    uint16_t d_f16;
    int8_t qs[32];
};
static_assert(sizeof(BlockQ8) == 34, "BlockQ8 size mismatch");

// Runtime Q8 activation block (float scale + 32 int8)
struct alignas(32) ActQ8 {
    float d;
    int8_t qs[32];
};

static inline void quantize_act_q8(const float* __restrict x, ActQ8* __restrict out, int n) {
    int nb = n / 32;
    for (int b = 0; b < nb; ++b) {
        const float* xb = x + b * 32;
        float amax = 0.0f;
        for (int i = 0; i < 32; ++i) {
            float v = std::fabs(xb[i]);
            if (v > amax) amax = v;
        }
        float d = amax / 127.0f;
        float inv = d > 0.0f ? (127.0f / amax) : 0.0f;
        out[b].d = d;
        for (int i = 0; i < 32; ++i) {
            int q = int(std::lrintf(xb[i] * inv));
            if (q > 127) q = 127;
            if (q < -127) q = -127;
            out[b].qs[i] = int8_t(q);
        }
    }
}

// Fast horizontal sum of 8 int32 in __m256i -> int32
#if defined(__AVX2__)
static inline int32_t hsum_epi32(__m256i v) {
    __m128i lo = _mm256_castsi256_si128(v);
    __m128i hi = _mm256_extracti128_si256(v, 1);
    __m128i s = _mm_add_epi32(lo, hi);
    s = _mm_add_epi32(s, _mm_shuffle_epi32(s, _MM_SHUFFLE(1, 0, 3, 2)));
    s = _mm_add_epi32(s, _mm_shuffle_epi32(s, _MM_SHUFFLE(2, 3, 0, 1)));
    return _mm_cvtsi128_si32(s);
}
#endif

static inline float dot_q4_q8(const BlockQ4* __restrict w, const ActQ8* __restrict x, int nb) {
#if defined(__AVX2__)
    const __m256i mask_lo = _mm256_set1_epi8(0x0F);
    const __m256i eight = _mm256_set1_epi8(8);
    const __m256i ones16 = _mm256_set1_epi16(1);
    __m256 acc = _mm256_setzero_ps();
    for (int b = 0; b < nb; ++b) {
        __m128i raw = _mm_loadu_si128(reinterpret_cast<const __m128i*>(w[b].qs));
        __m256i lo_hi = _mm256_set_m128i(_mm_srli_epi16(raw, 4), raw);
        __m256i qw = _mm256_sub_epi8(_mm256_and_si256(lo_hi, mask_lo), eight);
        __m256i qx = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(x[b].qs));
        // Signed x Signed via sign trick: maddubs takes (unsigned, signed) -> use |qw| and sign(qx, qw)!
        __m256i aw = _mm256_abs_epi8(qw);
        __m256i sx = _mm256_sign_epi8(qx, qw);
        __m256i p16 = _mm256_maddubs_epi16(aw, sx);
        __m256i p32 = _mm256_madd_epi16(p16, ones16);
        __m256 d = _mm256_set1_ps(fp16_to_fp32(w[b].d_f16) * x[b].d);
        acc = _mm256_fmadd_ps(d, _mm256_cvtepi32_ps(p32), acc);
    }
    __m128 hi = _mm256_extractf128_ps(acc, 1);
    __m128 lo = _mm256_castps256_ps128(acc);
    __m128 s = _mm_add_ps(lo, hi);
    s = _mm_add_ps(s, _mm_movehl_ps(s, s));
    s = _mm_add_ss(s, _mm_shuffle_ps(s, s, 1));
    return _mm_cvtss_f32(s);
#elif defined(__aarch64__) && defined(__ARM_FEATURE_DOTPROD)
    const uint8x16_t mask_lo = vdupq_n_u8(0x0F);
    const int8x16_t eight = vdupq_n_s8(8);
    float sum = 0.0f;
    for (int b = 0; b < nb; ++b) {
        uint8x16_t raw = vld1q_u8(w[b].qs);
        int8x16_t w0 = vsubq_s8(vreinterpretq_s8_u8(vandq_u8(raw, mask_lo)), eight);
        int8x16_t w1 = vsubq_s8(vreinterpretq_s8_u8(vshrq_n_u8(raw, 4)), eight);
        int8x16_t x0 = vld1q_s8(x[b].qs);
        int8x16_t x1 = vld1q_s8(x[b].qs + 16);
        int32x4_t p = vdotq_s32(vdupq_n_s32(0), w0, x0);
        p = vdotq_s32(p, w1, x1);
        sum += (fp16_to_fp32(w[b].d_f16) * x[b].d) * float(vaddvq_s32(p));
    }
    return sum;
#elif defined(__aarch64__)
    const uint8x16_t mask_lo = vdupq_n_u8(0x0F);
    const int8x16_t eight = vdupq_n_s8(8);
    float sum = 0.0f;
    for (int b = 0; b < nb; ++b) {
        uint8x16_t raw = vld1q_u8(w[b].qs);
        int8x16_t w0 = vsubq_s8(vreinterpretq_s8_u8(vandq_u8(raw, mask_lo)), eight);
        int8x16_t w1 = vsubq_s8(vreinterpretq_s8_u8(vshrq_n_u8(raw, 4)), eight);
        int8x16_t x0 = vld1q_s8(x[b].qs);
        int8x16_t x1 = vld1q_s8(x[b].qs + 16);
        int16x8_t p0 = vmull_s8(vget_low_s8(w0), vget_low_s8(x0));
        p0 = vmlal_s8(p0, vget_high_s8(w0), vget_high_s8(x0));
        int16x8_t p1 = vmull_s8(vget_low_s8(w1), vget_low_s8(x1));
        p1 = vmlal_s8(p1, vget_high_s8(w1), vget_high_s8(x1));
        int32x4_t s32 = vaddq_s32(vpaddlq_s16(p0), vpaddlq_s16(p1));
        sum += (fp16_to_fp32(w[b].d_f16) * x[b].d) * float(vaddvq_s32(s32));
    }
    return sum;
#else
    float sum = 0.0f;
    for (int b = 0; b < nb; ++b) {
        int32_t isum = 0;
        const uint8_t* qs = w[b].qs;
        const int8_t* qx = x[b].qs;
        for (int i = 0; i < 16; ++i) {
            isum += int32_t(int(qs[i] & 0x0F) - 8) * int32_t(qx[i]);
            isum += int32_t(int(qs[i] >> 4) - 8) * int32_t(qx[i + 16]);
        }
        sum += (fp16_to_fp32(w[b].d_f16) * x[b].d) * float(isum);
    }
    return sum;
#endif
}

static inline float dot_q8_q8(const BlockQ8* __restrict w, const ActQ8* __restrict x, int nb) {
#if defined(__AVX2__)
    const __m256i ones16 = _mm256_set1_epi16(1);
    __m256 acc = _mm256_setzero_ps();
    for (int b = 0; b < nb; ++b) {
        __m256i qw = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(w[b].qs));
        __m256i qx = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(x[b].qs));
        __m256i aw = _mm256_abs_epi8(qw);
        __m256i sx = _mm256_sign_epi8(qx, qw);
        __m256i p16 = _mm256_maddubs_epi16(aw, sx);
        __m256i p32 = _mm256_madd_epi16(p16, ones16);
        __m256 d = _mm256_set1_ps(fp16_to_fp32(w[b].d_f16) * x[b].d);
        acc = _mm256_fmadd_ps(d, _mm256_cvtepi32_ps(p32), acc);
    }
    __m128 hi = _mm256_extractf128_ps(acc, 1);
    __m128 lo = _mm256_castps256_ps128(acc);
    __m128 s = _mm_add_ps(lo, hi);
    s = _mm_add_ps(s, _mm_movehl_ps(s, s));
    s = _mm_add_ss(s, _mm_shuffle_ps(s, s, 1));
    return _mm_cvtss_f32(s);
#elif defined(__aarch64__) && defined(__ARM_FEATURE_DOTPROD)
    float sum = 0.0f;
    for (int b = 0; b < nb; ++b) {
        int8x16_t w0 = vld1q_s8(w[b].qs);
        int8x16_t w1 = vld1q_s8(w[b].qs + 16);
        int8x16_t x0 = vld1q_s8(x[b].qs);
        int8x16_t x1 = vld1q_s8(x[b].qs + 16);
        int32x4_t p = vdotq_s32(vdupq_n_s32(0), w0, x0);
        p = vdotq_s32(p, w1, x1);
        sum += (fp16_to_fp32(w[b].d_f16) * x[b].d) * float(vaddvq_s32(p));
    }
    return sum;
#elif defined(__aarch64__)
    float sum = 0.0f;
    for (int b = 0; b < nb; ++b) {
        int8x16_t w0 = vld1q_s8(w[b].qs);
        int8x16_t w1 = vld1q_s8(w[b].qs + 16);
        int8x16_t x0 = vld1q_s8(x[b].qs);
        int8x16_t x1 = vld1q_s8(x[b].qs + 16);
        int16x8_t p0 = vmull_s8(vget_low_s8(w0), vget_low_s8(x0));
        p0 = vmlal_s8(p0, vget_high_s8(w0), vget_high_s8(x0));
        int16x8_t p1 = vmull_s8(vget_low_s8(w1), vget_low_s8(x1));
        p1 = vmlal_s8(p1, vget_high_s8(w1), vget_high_s8(x1));
        int32x4_t s32 = vaddq_s32(vpaddlq_s16(p0), vpaddlq_s16(p1));
        sum += (fp16_to_fp32(w[b].d_f16) * x[b].d) * float(vaddvq_s32(s32));
    }
    return sum;
#else
    float sum = 0.0f;
    for (int b = 0; b < nb; ++b) {
        int32_t isum = 0;
        for (int i = 0; i < 32; ++i) isum += int32_t(w[b].qs[i]) * int32_t(x[b].qs[i]);
        sum += (fp16_to_fp32(w[b].d_f16) * x[b].d) * float(isum);
    }
    return sum;
#endif
}

static inline void dot_q4_q8_batch(
    const BlockQ4* __restrict w,
    const ActQ8* __restrict x_base,
    int x_stride,
    int nb,
    int M,
    float* __restrict out,
    int out_stride
) {
#if defined(__AVX2__)
    const __m256i mask_lo = _mm256_set1_epi8(0x0F);
    const __m256i eight = _mm256_set1_epi8(8);
    const __m256i ones16 = _mm256_set1_epi16(1);
    __m256 acc[16];
    for (int m = 0; m < M; ++m) acc[m] = _mm256_setzero_ps();
    for (int b = 0; b < nb; ++b) {
        __m128i raw = _mm_loadu_si128(reinterpret_cast<const __m128i*>(w[b].qs));
        __m256i lo_hi = _mm256_set_m128i(_mm_srli_epi16(raw, 4), raw);
        __m256i qw = _mm256_sub_epi8(_mm256_and_si256(lo_hi, mask_lo), eight);
        __m256i aw = _mm256_abs_epi8(qw);
        float wd = fp16_to_fp32(w[b].d_f16);
        for (int m = 0; m < M; ++m) {
            const ActQ8& xb = x_base[size_t(m) * x_stride + b];
            __m256i qx = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(xb.qs));
            __m256i sx = _mm256_sign_epi8(qx, qw);
            __m256i p16 = _mm256_maddubs_epi16(aw, sx);
            __m256i p32 = _mm256_madd_epi16(p16, ones16);
            __m256 d = _mm256_set1_ps(wd * xb.d);
            acc[m] = _mm256_fmadd_ps(d, _mm256_cvtepi32_ps(p32), acc[m]);
        }
    }
    for (int m = 0; m < M; ++m) {
        __m128 hi = _mm256_extractf128_ps(acc[m], 1);
        __m128 lo = _mm256_castps256_ps128(acc[m]);
        __m128 s = _mm_add_ps(lo, hi);
        s = _mm_add_ps(s, _mm_movehl_ps(s, s));
        s = _mm_add_ss(s, _mm_shuffle_ps(s, s, 1));
        out[size_t(m) * out_stride] = _mm_cvtss_f32(s);
    }
#elif defined(__aarch64__) && defined(__ARM_FEATURE_DOTPROD)
    const uint8x16_t mask_lo = vdupq_n_u8(0x0F);
    const int8x16_t eight = vdupq_n_s8(8);
    float sum[16];
    for (int m = 0; m < M; ++m) sum[m] = 0.0f;
    for (int b = 0; b < nb; ++b) {
        uint8x16_t raw = vld1q_u8(w[b].qs);
        int8x16_t w0 = vsubq_s8(vreinterpretq_s8_u8(vandq_u8(raw, mask_lo)), eight);
        int8x16_t w1 = vsubq_s8(vreinterpretq_s8_u8(vshrq_n_u8(raw, 4)), eight);
        float wd = fp16_to_fp32(w[b].d_f16);
        for (int m = 0; m < M; ++m) {
            const ActQ8& xb = x_base[size_t(m) * x_stride + b];
            int8x16_t x0 = vld1q_s8(xb.qs);
            int8x16_t x1 = vld1q_s8(xb.qs + 16);
            int32x4_t p = vdotq_s32(vdupq_n_s32(0), w0, x0);
            p = vdotq_s32(p, w1, x1);
            sum[m] += (wd * xb.d) * float(vaddvq_s32(p));
        }
    }
    for (int m = 0; m < M; ++m) out[size_t(m) * out_stride] = sum[m];
#elif defined(__aarch64__)
    const uint8x16_t mask_lo = vdupq_n_u8(0x0F);
    const int8x16_t eight = vdupq_n_s8(8);
    float sum[16];
    for (int m = 0; m < M; ++m) sum[m] = 0.0f;
    for (int b = 0; b < nb; ++b) {
        uint8x16_t raw = vld1q_u8(w[b].qs);
        int8x16_t w0 = vsubq_s8(vreinterpretq_s8_u8(vandq_u8(raw, mask_lo)), eight);
        int8x16_t w1 = vsubq_s8(vreinterpretq_s8_u8(vshrq_n_u8(raw, 4)), eight);
        float wd = fp16_to_fp32(w[b].d_f16);
        for (int m = 0; m < M; ++m) {
            const ActQ8& xb = x_base[size_t(m) * x_stride + b];
            int8x16_t x0 = vld1q_s8(xb.qs);
            int8x16_t x1 = vld1q_s8(xb.qs + 16);
            int16x8_t p0 = vmull_s8(vget_low_s8(w0), vget_low_s8(x0));
            p0 = vmlal_s8(p0, vget_high_s8(w0), vget_high_s8(x0));
            int16x8_t p1 = vmull_s8(vget_low_s8(w1), vget_low_s8(x1));
            p1 = vmlal_s8(p1, vget_high_s8(w1), vget_high_s8(x1));
            int32x4_t s32 = vaddq_s32(vpaddlq_s16(p0), vpaddlq_s16(p1));
            sum[m] += (wd * xb.d) * float(vaddvq_s32(s32));
        }
    }
    for (int m = 0; m < M; ++m) out[size_t(m) * out_stride] = sum[m];
#else
    for (int m = 0; m < M; ++m) out[size_t(m) * out_stride] = dot_q4_q8(w, x_base + size_t(m) * x_stride, nb);
#endif
}

static inline void dot_q8_q8_batch(
    const BlockQ8* __restrict w,
    const ActQ8* __restrict x_base,
    int x_stride,
    int nb,
    int M,
    float* __restrict out,
    int out_stride
) {
#if defined(__AVX2__)
    const __m256i ones16 = _mm256_set1_epi16(1);
    __m256 acc[16];
    for (int m = 0; m < M; ++m) acc[m] = _mm256_setzero_ps();
    for (int b = 0; b < nb; ++b) {
        __m256i qw = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(w[b].qs));
        __m256i aw = _mm256_abs_epi8(qw);
        float wd = fp16_to_fp32(w[b].d_f16);
        for (int m = 0; m < M; ++m) {
            const ActQ8& xb = x_base[size_t(m) * x_stride + b];
            __m256i qx = _mm256_loadu_si256(reinterpret_cast<const __m256i*>(xb.qs));
            __m256i sx = _mm256_sign_epi8(qx, qw);
            __m256i p16 = _mm256_maddubs_epi16(aw, sx);
            __m256i p32 = _mm256_madd_epi16(p16, ones16);
            __m256 d = _mm256_set1_ps(wd * xb.d);
            acc[m] = _mm256_fmadd_ps(d, _mm256_cvtepi32_ps(p32), acc[m]);
        }
    }
    for (int m = 0; m < M; ++m) {
        __m128 hi = _mm256_extractf128_ps(acc[m], 1);
        __m128 lo = _mm256_castps256_ps128(acc[m]);
        __m128 s = _mm_add_ps(lo, hi);
        s = _mm_add_ps(s, _mm_movehl_ps(s, s));
        s = _mm_add_ss(s, _mm_shuffle_ps(s, s, 1));
        out[size_t(m) * out_stride] = _mm_cvtss_f32(s);
    }
#elif defined(__aarch64__) && defined(__ARM_FEATURE_DOTPROD)
    float sum[16];
    for (int m = 0; m < M; ++m) sum[m] = 0.0f;
    for (int b = 0; b < nb; ++b) {
        int8x16_t w0 = vld1q_s8(w[b].qs);
        int8x16_t w1 = vld1q_s8(w[b].qs + 16);
        float wd = fp16_to_fp32(w[b].d_f16);
        for (int m = 0; m < M; ++m) {
            const ActQ8& xb = x_base[size_t(m) * x_stride + b];
            int8x16_t x0 = vld1q_s8(xb.qs);
            int8x16_t x1 = vld1q_s8(xb.qs + 16);
            int32x4_t p = vdotq_s32(vdupq_n_s32(0), w0, x0);
            p = vdotq_s32(p, w1, x1);
            sum[m] += (wd * xb.d) * float(vaddvq_s32(p));
        }
    }
    for (int m = 0; m < M; ++m) out[size_t(m) * out_stride] = sum[m];
#else
    for (int m = 0; m < M; ++m) out[size_t(m) * out_stride] = dot_q8_q8(w, x_base + size_t(m) * x_stride, nb);
#endif
}

static inline void rms_norm(const float* __restrict x, const float* __restrict w, float* __restrict out, int d, float eps) {
    float ss = 0.0f;
    for (int i = 0; i < d; ++i) ss += x[i] * x[i];
    float inv = 1.0f / std::sqrt(ss / float(d) + eps);
    for (int i = 0; i < d; ++i) out[i] = x[i] * inv * w[i];
}

// Lightweight zero-STL thread pool for parallel row matvec & batched branch GEMM
struct MatvecJob {
    const void* W;
    const ActQ8* X;
    float* Y;
    int rows;
    int nb;
    int qcode;     // 4 or 8
    int batch;     // 1..16
    int x_stride;  // ActQ8 blocks per batch element
    int y_stride;  // float elements per batch element
};

struct ThreadPool {
    static constexpr int MAX_T = 16;
    int n_threads = 1;
    volatile int stop = 0;
    volatile int job_gen = 0;
    volatile int done_cnt = 0;
    MatvecJob cur_job{};

#ifdef _WIN32
    HANDLE threads[MAX_T]{};
    CRITICAL_SECTION cs;
    CONDITION_VARIABLE cv_start, cv_done;
#else
    pthread_t threads[MAX_T]{};
    pthread_mutex_t mu;
    pthread_cond_t cv_start, cv_done;
#endif

    void run_slice(int tid) {
        int rows = cur_job.rows;
        int r0 = (rows * tid) / n_threads;
        int r1 = (rows * (tid + 1)) / n_threads;
        int nb = cur_job.nb;
        int M = cur_job.batch;
        float* Y = cur_job.Y;
        const ActQ8* X = cur_job.X;
        if (M == 1) {
            if (cur_job.qcode == 4) {
                const BlockQ4* W = static_cast<const BlockQ4*>(cur_job.W);
                for (int r = r0; r < r1; ++r) Y[r] = dot_q4_q8(W + size_t(r) * nb, X, nb);
            } else {
                const BlockQ8* W = static_cast<const BlockQ8*>(cur_job.W);
                for (int r = r0; r < r1; ++r) Y[r] = dot_q8_q8(W + size_t(r) * nb, X, nb);
            }
        } else {
            int xs = cur_job.x_stride;
            int ys = cur_job.y_stride;
            if (cur_job.qcode == 4) {
                const BlockQ4* W = static_cast<const BlockQ4*>(cur_job.W);
                for (int r = r0; r < r1; ++r) dot_q4_q8_batch(W + size_t(r) * nb, X, xs, nb, M, Y + r, ys);
            } else {
                const BlockQ8* W = static_cast<const BlockQ8*>(cur_job.W);
                for (int r = r0; r < r1; ++r) dot_q8_q8_batch(W + size_t(r) * nb, X, xs, nb, M, Y + r, ys);
            }
        }
    }

    struct WorkerArg { ThreadPool* pool; int tid; };
    WorkerArg wargs[MAX_T]{};

#ifdef _WIN32
    static unsigned __stdcall worker_fn(void* p) {
        auto* a = static_cast<WorkerArg*>(p);
        ThreadPool* tp = a->pool;
        int tid = a->tid;
        int my_gen = 0;
        for (;;) {
            EnterCriticalSection(&tp->cs);
            while (!tp->stop && tp->job_gen == my_gen) SleepConditionVariableCS(&tp->cv_start, &tp->cs, INFINITE);
            if (tp->stop) { LeaveCriticalSection(&tp->cs); return 0; }
            my_gen = tp->job_gen;
            LeaveCriticalSection(&tp->cs);
            tp->run_slice(tid);
            EnterCriticalSection(&tp->cs);
            tp->done_cnt++;
            if (tp->done_cnt == tp->n_threads - 1) WakeConditionVariable(&tp->cv_done);
            LeaveCriticalSection(&tp->cs);
        }
    }
#else
    static void* worker_fn(void* p) {
        auto* a = static_cast<WorkerArg*>(p);
        ThreadPool* tp = a->pool;
        int tid = a->tid;
        int my_gen = 0;
        for (;;) {
            pthread_mutex_lock(&tp->mu);
            while (!tp->stop && tp->job_gen == my_gen) pthread_cond_wait(&tp->cv_start, &tp->mu);
            if (tp->stop) { pthread_mutex_unlock(&tp->mu); return nullptr; }
            my_gen = tp->job_gen;
            pthread_mutex_unlock(&tp->mu);
            tp->run_slice(tid);
            pthread_mutex_lock(&tp->mu);
            tp->done_cnt++;
            if (tp->done_cnt == tp->n_threads - 1) pthread_cond_signal(&tp->cv_done);
            pthread_mutex_unlock(&tp->mu);
        }
    }
#endif

    void init(int nt) {
        if (nt < 1) nt = 1;
        if (nt > MAX_T) nt = MAX_T;
        n_threads = nt;
        if (n_threads <= 1) return;
#ifdef _WIN32
        InitializeCriticalSection(&cs);
        InitializeConditionVariable(&cv_start);
        InitializeConditionVariable(&cv_done);
        for (int t = 1; t < n_threads; ++t) {
            wargs[t] = {this, t};
            threads[t] = reinterpret_cast<HANDLE>(_beginthreadex(nullptr, 0, worker_fn, &wargs[t], 0, nullptr));
        }
#else
        pthread_mutex_init(&mu, nullptr);
        pthread_cond_init(&cv_start, nullptr);
        pthread_cond_init(&cv_done, nullptr);
        for (int t = 1; t < n_threads; ++t) {
            wargs[t] = {this, t};
            pthread_create(&threads[t], nullptr, worker_fn, &wargs[t]);
        }
#endif
    }

    void destroy() {
        if (n_threads <= 1) return;
#ifdef _WIN32
        EnterCriticalSection(&cs);
        stop = 1;
        WakeAllConditionVariable(&cv_start);
        LeaveCriticalSection(&cs);
        for (int t = 1; t < n_threads; ++t) {
            if (threads[t]) { WaitForSingleObject(threads[t], INFINITE); CloseHandle(threads[t]); threads[t] = nullptr; }
        }
        DeleteCriticalSection(&cs);
#else
        pthread_mutex_lock(&mu);
        stop = 1;
        pthread_cond_broadcast(&cv_start);
        pthread_mutex_unlock(&mu);
        for (int t = 1; t < n_threads; ++t) pthread_join(threads[t], nullptr);
        pthread_cond_destroy(&cv_start);
        pthread_cond_destroy(&cv_done);
        pthread_mutex_destroy(&mu);
#endif
        n_threads = 1;
    }

    void matvec_batch(const void* W, const ActQ8* X, int x_stride, float* Y, int y_stride, int rows, int cols, int qcode, int batch) {
        int nb = cols / 32;
        cur_job = {W, X, Y, rows, nb, qcode, batch, x_stride, y_stride};
        if (n_threads <= 1 || (rows <= 256 && batch == 1)) {
            if (batch == 1) {
                if (qcode == 4) {
                    const BlockQ4* wb = static_cast<const BlockQ4*>(W);
                    for (int r = 0; r < rows; ++r) Y[r] = dot_q4_q8(wb + size_t(r) * nb, X, nb);
                } else {
                    const BlockQ8* wb = static_cast<const BlockQ8*>(W);
                    for (int r = 0; r < rows; ++r) Y[r] = dot_q8_q8(wb + size_t(r) * nb, X, nb);
                }
            } else {
                if (qcode == 4) {
                    const BlockQ4* wb = static_cast<const BlockQ4*>(W);
                    for (int r = 0; r < rows; ++r) dot_q4_q8_batch(wb + size_t(r) * nb, X, x_stride, nb, batch, Y + r, y_stride);
                } else {
                    const BlockQ8* wb = static_cast<const BlockQ8*>(W);
                    for (int r = 0; r < rows; ++r) dot_q8_q8_batch(wb + size_t(r) * nb, X, x_stride, nb, batch, Y + r, y_stride);
                }
            }
            return;
        }
#ifdef _WIN32
        EnterCriticalSection(&cs);
        done_cnt = 0;
        job_gen++;
        WakeAllConditionVariable(&cv_start);
        LeaveCriticalSection(&cs);
        run_slice(0);
        EnterCriticalSection(&cs);
        while (done_cnt < n_threads - 1) SleepConditionVariableCS(&cv_done, &cs, INFINITE);
        LeaveCriticalSection(&cs);
#else
        pthread_mutex_lock(&mu);
        done_cnt = 0;
        job_gen++;
        pthread_cond_broadcast(&cv_start);
        pthread_mutex_unlock(&mu);
        run_slice(0);
        pthread_mutex_lock(&mu);
        while (done_cnt < n_threads - 1) pthread_cond_wait(&cv_done, &mu);
        pthread_mutex_unlock(&mu);
#endif
    }

    void matvec(const void* W, const ActQ8* X, float* Y, int rows, int cols, int qcode) {
        matvec_batch(W, X, cols / 32, Y, rows, rows, cols, qcode, 1);
    }
};

// Simple open-addressed hash maps for built-in exact BPE tokenizer (zero STL!)
struct StrHashTable {
    struct Entry { const char* s; uint16_t len; int32_t id; };
    Entry* tbl = nullptr;
    uint32_t mask = 0;

    static uint32_t fnv(const char* s, uint16_t len) {
        uint32_t h = 2166136261u;
        for (uint16_t i = 0; i < len; ++i) { h ^= uint8_t(s[i]); h *= 16777619u; }
        return h;
    }
    void init(uint32_t cap_pow2) {
        tbl = static_cast<Entry*>(std::calloc(cap_pow2, sizeof(Entry)));
        mask = cap_pow2 - 1;
        for (uint32_t i = 0; i < cap_pow2; ++i) tbl[i].id = -1;
    }
    void free_mem() { std::free(tbl); tbl = nullptr; }
    void insert(const char* s, uint16_t len, int32_t id) {
        uint32_t h = fnv(s, len) & mask;
        while (tbl[h].id >= 0) h = (h + 1) & mask;
        tbl[h] = {s, len, id};
    }
    int32_t find(const char* s, uint16_t len) const {
        uint32_t h = fnv(s, len) & mask;
        while (tbl[h].id >= 0) {
            if (tbl[h].len == len && std::memcmp(tbl[h].s, s, len) == 0) return tbl[h].id;
            h = (h + 1) & mask;
        }
        return -1;
    }
};

struct MergeHashTable {
    struct Entry { uint32_t key; uint32_t rank; uint16_t ab; uint8_t used; };
    Entry* tbl = nullptr;
    uint32_t mask = 0;

    void init(uint32_t cap_pow2) {
        tbl = static_cast<Entry*>(std::calloc(cap_pow2, sizeof(Entry)));
        mask = cap_pow2 - 1;
    }
    void free_mem() { std::free(tbl); tbl = nullptr; }
    static uint32_t mix(uint32_t k) { k ^= k >> 16; k *= 0x7feb352du; k ^= k >> 15; return k; }
    void insert(uint16_t a, uint16_t b, uint32_t rank, uint16_t ab) {
        uint32_t key = (uint32_t(a) << 16) | uint32_t(b);
        uint32_t h = mix(key) & mask;
        while (tbl[h].used) {
            if (tbl[h].key == key) return;
            h = (h + 1) & mask;
        }
        tbl[h] = {key, rank, ab, 1};
    }
    bool find(uint16_t a, uint16_t b, uint32_t& rank, uint16_t& ab) const {
        uint32_t key = (uint32_t(a) << 16) | uint32_t(b);
        uint32_t h = mix(key) & mask;
        while (tbl[h].used) {
            if (tbl[h].key == key) { rank = tbl[h].rank; ab = tbl[h].ab; return true; }
            h = (h + 1) & mask;
        }
        return false;
    }
};

struct LayerWeights {
    const float* in_norm;
    const float* post_attn_norm;
    const float* pre_ffn_norm;
    const float* post_ffn_norm;
    const float* q_norm;
    const float* k_norm;
    const BlockQ4* wq;
    const BlockQ4* wk;
    const BlockQ4* wv;
    const BlockQ4* wo;
    const BlockQ4* wgate;
    const BlockQ4* wup;
    const BlockQ4* wdown;
};

struct Model {
    uint32_t version, arch_flag, emb_qcode;
    uint32_t V, D, L, H, KVH, HD, FFN;
    uint32_t bos_id, eos_id, sliding_mask, sliding_window, n_merges;
    float rms_eps, attn_scale, rope_local, rope_global, embed_scale;

    uint8_t* raw_buf = nullptr;
    size_t raw_size = 0;
    void* mmap_base = nullptr;
    size_t mmap_len = 0;

    // Vocab & BPE
    char* vocab_str_buf = nullptr;
    const char** vocab_ptrs = nullptr;
    uint16_t* vocab_lens = nullptr;
    StrHashTable tok_map;
    MergeHashTable merge_map;
    int32_t byte_tok_ids[256]{};

    // Weight pointers into raw_buf
    const void* embed_w = nullptr;
    const float* final_norm = nullptr;
    LayerWeights* layers = nullptr;

    // Precomputed RoPE cos/sin tables [2][MAX_SEQ][HD/2] (0=local, 1=global)
    static constexpr int MAX_SEQ = 128;
    float* rope_cos = nullptr;
    float* rope_sin = nullptr;

    ThreadPool pool;

    bool load(const char* path, int n_threads) {
        FILE* f = std::fopen(path, "rb");
        if (!f) return false;
        std::fseek(f, 0, SEEK_END);
        long fsz = std::ftell(f);
        std::fseek(f, 0, SEEK_SET);
        if (fsz < 84) { std::fclose(f); return false; }

        raw_size = size_t(fsz);
        raw_buf = static_cast<uint8_t*>(aligned_alloc32(raw_size));
        if (!raw_buf || std::fread(raw_buf, 1, raw_size, f) != raw_size) {
            std::fclose(f);
            return false;
        }
        std::fclose(f);
        return parse_buffer(n_threads);
    }

#ifndef _WIN32
    bool load_fd(int fd, int64_t offset, int64_t length, int n_threads) {
        if (fd < 0 || offset < 0 || length < 84) return false;
        long pg = ::sysconf(_SC_PAGESIZE);
        if (pg <= 0) pg = 4096;
        off_t page_off = (static_cast<off_t>(offset) / pg) * pg;
        size_t delta = size_t(static_cast<off_t>(offset) - page_off);
        size_t map_len = delta + size_t(length);
        void* base = ::mmap(nullptr, map_len, PROT_READ, MAP_PRIVATE, fd, page_off);
        if (base == MAP_FAILED) return false;
        ::madvise(base, map_len, MADV_RANDOM);
        mmap_base = base;
        mmap_len = map_len;
        raw_buf = static_cast<uint8_t*>(base) + delta;
        raw_size = size_t(length);
        return parse_buffer(n_threads);
    }
#endif

    bool parse_buffer(int n_threads) {
        if (!raw_buf || raw_size < 84) return false;
        if (std::memcmp(raw_buf, "SVLM", 4) != 0) return false;
        uint32_t hdr_u[15];
        float hdr_f[4];
        std::memcpy(hdr_u, raw_buf + 4, sizeof(hdr_u));
        std::memcpy(hdr_f, raw_buf + 4 + sizeof(hdr_u), sizeof(hdr_f));
        version = hdr_u[0]; arch_flag = hdr_u[1]; emb_qcode = hdr_u[2];
        V = hdr_u[3]; D = hdr_u[4]; L = hdr_u[5]; H = hdr_u[6]; KVH = hdr_u[7];
        HD = hdr_u[8]; FFN = hdr_u[9]; bos_id = hdr_u[10]; eos_id = hdr_u[11];
        sliding_mask = hdr_u[12]; sliding_window = hdr_u[13]; n_merges = hdr_u[14];
        rms_eps = hdr_f[0]; attn_scale = hdr_f[1]; rope_local = hdr_f[2]; rope_global = hdr_f[3];
        embed_scale = (arch_flag == 1) ? std::sqrt(float(D)) : 1.0f;

        size_t off = 4 + sizeof(hdr_u) + sizeof(hdr_f);

        // Parse vocab strings & build hash table
        vocab_ptrs = static_cast<const char**>(std::malloc(size_t(V) * sizeof(char*)));
        vocab_lens = static_cast<uint16_t*>(std::malloc(size_t(V) * sizeof(uint16_t)));
        uint32_t tcap = 1;
        while (tcap < V * 2) tcap <<= 1;
        tok_map.init(tcap);
        for (int i = 0; i < 256; ++i) byte_tok_ids[i] = -1;

        for (uint32_t i = 0; i < V; ++i) {
            uint16_t slen;
            std::memcpy(&slen, raw_buf + off, 2);
            off += 2;
            const char* sp = reinterpret_cast<const char*>(raw_buf + off);
            vocab_ptrs[i] = sp;
            vocab_lens[i] = slen;
            tok_map.insert(sp, slen, int32_t(i));
            if (slen == 6 && sp[0] == '<' && sp[1] == '0' && sp[2] == 'x' && sp[5] == '>') {
                auto hexv = [](char c) -> int {
                    if (c >= '0' && c <= '9') return c - '0';
                    if (c >= 'A' && c <= 'F') return c - 'A' + 10;
                    if (c >= 'a' && c <= 'f') return c - 'a' + 10;
                    return -1;
                };
                int hi = hexv(sp[3]), lo = hexv(sp[4]);
                if (hi >= 0 && lo >= 0) byte_tok_ids[(hi << 4) | lo] = int32_t(i);
            }
            off += slen;
        }

        // Parse merges
        uint32_t mcap = 1;
        while (mcap < n_merges * 2 + 16) mcap <<= 1;
        merge_map.init(mcap);
        for (uint32_t i = 0; i < n_merges; ++i) {
            uint16_t trip[3];
            std::memcpy(trip, raw_buf + off + size_t(i) * 6, 6);
            merge_map.insert(trip[0], trip[1], i, trip[2]);
        }
        off += size_t(n_merges) * 6;
        off = ((off + 31u) / 32u) * 32u;

        // Weight pointers
        size_t emb_row_bytes = (emb_qcode == 8) ? (size_t(D / 32) * sizeof(BlockQ8)) : (size_t(D / 32) * sizeof(BlockQ4));
        embed_w = raw_buf + off;
        off += size_t(V) * emb_row_bytes;

        final_norm = reinterpret_cast<const float*>(raw_buf + off);
        off += size_t(D) * sizeof(float);

        layers = static_cast<LayerWeights*>(std::calloc(L, sizeof(LayerWeights)));
        auto take_f32 = [&](size_t n) -> const float* {
            const float* p = reinterpret_cast<const float*>(raw_buf + off);
            off += n * sizeof(float);
            return p;
        };
        auto take_q4 = [&](size_t rows, size_t cols) -> const BlockQ4* {
            const BlockQ4* p = reinterpret_cast<const BlockQ4*>(raw_buf + off);
            off += rows * (cols / 32) * sizeof(BlockQ4);
            return p;
        };

        for (uint32_t l = 0; l < L; ++l) {
            LayerWeights& lw = layers[l];
            lw.in_norm = take_f32(D);
            lw.post_attn_norm = take_f32(D);
            if (arch_flag == 1) {
                lw.pre_ffn_norm = take_f32(D);
                lw.post_ffn_norm = take_f32(D);
                lw.q_norm = take_f32(HD);
                lw.k_norm = take_f32(HD);
            }
            lw.wq = take_q4(size_t(H) * HD, D);
            lw.wk = take_q4(size_t(KVH) * HD, D);
            lw.wv = take_q4(size_t(KVH) * HD, D);
            lw.wo = take_q4(D, size_t(H) * HD);
            lw.wgate = take_q4(FFN, D);
            lw.wup = take_q4(FFN, D);
            lw.wdown = take_q4(D, FFN);
        }
        if (off != raw_size) return false;

        // Precompute RoPE tables for local & global theta
        size_t half = HD / 2;
        rope_cos = static_cast<float*>(aligned_alloc32(2 * MAX_SEQ * half * sizeof(float)));
        rope_sin = static_cast<float*>(aligned_alloc32(2 * MAX_SEQ * half * sizeof(float)));
        for (int kind = 0; kind < 2; ++kind) {
            double theta = (kind == 0) ? double(rope_local) : double(rope_global);
            for (int pos = 0; pos < MAX_SEQ; ++pos) {
                for (size_t i = 0; i < half; ++i) {
                    double freq = 1.0 / std::pow(theta, (2.0 * double(i)) / double(HD));
                    double ang = double(pos) * freq;
                    rope_cos[(kind * MAX_SEQ + pos) * half + i] = float(std::cos(ang));
                    rope_sin[(kind * MAX_SEQ + pos) * half + i] = float(std::sin(ang));
                }
            }
        }
        pool.init(n_threads);
        return true;
    }

    ~Model() {
        pool.destroy();
        aligned_free32(rope_cos);
        aligned_free32(rope_sin);
        std::free(layers);
        tok_map.free_mem();
        merge_map.free_mem();
        std::free(vocab_ptrs);
        std::free(vocab_lens);
#ifndef _WIN32
        if (mmap_base) { ::munmap(mmap_base, mmap_len); mmap_base = nullptr; raw_buf = nullptr; }
        else
#endif
        aligned_free32(raw_buf);
    }

    int tokenize(const char* text, int32_t* out_ids, int max_out) const {
        if (!text || max_out <= 0) return 0;
        // Replace ASCII space with UTF-8 '▁' (0xE2 0x96 0x81) and split into initial UTF-8 chars
        int32_t ids[512];
        int n = 0;
        const uint8_t* p = reinterpret_cast<const uint8_t*>(text);
        while (*p && n < 508) {
            if (*p == ' ') {
                const char sp[3] = {char(0xE2), char(0x96), char(0x81)};
                int32_t id = tok_map.find(sp, 3);
                if (id >= 0) ids[n++] = id;
                p++;
            } else {
                int clen = 1;
                if ((*p & 0xE0) == 0xC0) clen = 2;
                else if ((*p & 0xF0) == 0xE0) clen = 3;
                else if ((*p & 0xF8) == 0xF0) clen = 4;
                int32_t id = tok_map.find(reinterpret_cast<const char*>(p), uint16_t(clen));
                if (id >= 0) {
                    ids[n++] = id;
                } else {
                    for (int k = 0; k < clen && n < 508; ++k) {
                        int32_t bid = byte_tok_ids[p[k]];
                        if (bid >= 0) ids[n++] = bid;
                    }
                }
                p += clen;
            }
        }
        // Exact BPE merge loop
        while (n >= 2) {
            uint32_t best_rank = 0xFFFFFFFFu;
            int best_i = -1;
            uint16_t best_ab = 0;
            for (int i = 0; i < n - 1; ++i) {
                uint32_t r; uint16_t ab;
                if (merge_map.find(uint16_t(ids[i]), uint16_t(ids[i + 1]), r, ab) && r < best_rank) {
                    best_rank = r; best_i = i; best_ab = ab;
                }
            }
            if (best_i < 0) break;
            ids[best_i] = int32_t(best_ab);
            std::memmove(ids + best_i + 1, ids + best_i + 2, size_t(n - best_i - 2) * sizeof(int32_t));
            n--;
        }
        int out_n = n < max_out ? n : max_out;
        std::memcpy(out_ids, ids, size_t(out_n) * sizeof(int32_t));
        return out_n;
    }

    void dequant_embed_row(int32_t tok_id, float* out) const {
        if (tok_id < 0 || uint32_t(tok_id) >= V) tok_id = 0;
        int nb = int(D / 32);
        if (emb_qcode == 8) {
            const BlockQ8* row = static_cast<const BlockQ8*>(embed_w) + size_t(tok_id) * nb;
            for (int b = 0; b < nb; ++b) {
                float d = fp16_to_fp32(row[b].d_f16) * embed_scale;
                for (int i = 0; i < 32; ++i) out[b * 32 + i] = float(row[b].qs[i]) * d;
            }
        } else {
            const BlockQ4* row = static_cast<const BlockQ4*>(embed_w) + size_t(tok_id) * nb;
            for (int b = 0; b < nb; ++b) {
                float d = fp16_to_fp32(row[b].d_f16) * embed_scale;
                for (int i = 0; i < 16; ++i) {
                    out[b * 32 + i] = float(int(row[b].qs[i] & 0x0F) - 8) * d;
                    out[b * 32 + i + 16] = float(int(row[b].qs[i] >> 4) - 8) * d;
                }
            }
        }
    }
};

struct Context {
    static constexpr int MAX_BATCH = 16;
    static constexpr int MAX_BDEPTH = 8;

    Model* m = nullptr;
    int pos = 0;
    int ckpt_pos = 0;

    // KV cache: [L][MAX_SEQ][KVH * HD]
    float* k_cache = nullptr;
    float* v_cache = nullptr;
    // Branch KV cache for batched multi-branch lookahead: [MAX_BATCH][L][MAX_BDEPTH][KVH * HD]
    float* bk_cache = nullptr;
    float* bv_cache = nullptr;

    // Scratch buffers (allocated for MAX_BATCH so score_branches does ZERO allocations!)
    float* x = nullptr;
    float* xn = nullptr;
    float* q = nullptr;
    float* k = nullptr;
    float* v = nullptr;
    float* att = nullptr;
    float* o = nullptr;
    float* gate = nullptr;
    float* up = nullptr;
    float* scores = nullptr;
    float* logits = nullptr;
    float* prefix_lps = nullptr;
    float* ckpt_lps = nullptr;
    ActQ8* act_q8 = nullptr;
    int max_in_nb = 0;

    bool init(Model* model) {
        m = model;
        size_t kv_sz = size_t(m->L) * Model::MAX_SEQ * m->KVH * m->HD;
        size_t bkv_sz = size_t(MAX_BATCH) * m->L * MAX_BDEPTH * m->KVH * m->HD;
        k_cache = static_cast<float*>(aligned_alloc32(kv_sz * sizeof(float)));
        v_cache = static_cast<float*>(aligned_alloc32(kv_sz * sizeof(float)));
        bk_cache = static_cast<float*>(aligned_alloc32(bkv_sz * sizeof(float)));
        bv_cache = static_cast<float*>(aligned_alloc32(bkv_sz * sizeof(float)));
        x = static_cast<float*>(aligned_alloc32(size_t(MAX_BATCH) * m->D * sizeof(float)));
        xn = static_cast<float*>(aligned_alloc32(size_t(MAX_BATCH) * m->D * sizeof(float)));
        q = static_cast<float*>(aligned_alloc32(size_t(MAX_BATCH) * m->H * m->HD * sizeof(float)));
        k = static_cast<float*>(aligned_alloc32(size_t(MAX_BATCH) * m->KVH * m->HD * sizeof(float)));
        v = static_cast<float*>(aligned_alloc32(size_t(MAX_BATCH) * m->KVH * m->HD * sizeof(float)));
        att = static_cast<float*>(aligned_alloc32(size_t(MAX_BATCH) * m->H * m->HD * sizeof(float)));
        o = static_cast<float*>(aligned_alloc32(size_t(MAX_BATCH) * m->D * sizeof(float)));
        gate = static_cast<float*>(aligned_alloc32(size_t(MAX_BATCH) * m->FFN * sizeof(float)));
        up = static_cast<float*>(aligned_alloc32(size_t(MAX_BATCH) * m->FFN * sizeof(float)));
        scores = static_cast<float*>(aligned_alloc32(Model::MAX_SEQ * sizeof(float)));
        logits = static_cast<float*>(aligned_alloc32(size_t(MAX_BATCH) * m->V * sizeof(float)));
        prefix_lps = static_cast<float*>(aligned_alloc32(m->V * sizeof(float)));
        ckpt_lps = static_cast<float*>(aligned_alloc32(m->V * sizeof(float)));
        size_t max_in = m->FFN > m->H * m->HD ? m->FFN : (m->H * m->HD > m->D ? m->H * m->HD : m->D);
        max_in_nb = int(max_in / 32);
        act_q8 = static_cast<ActQ8*>(aligned_alloc32(size_t(MAX_BATCH) * max_in_nb * sizeof(ActQ8)));
        reset();
        return k_cache && v_cache && bk_cache && bv_cache && prefix_lps && ckpt_lps && act_q8;
    }

    ~Context() {
        aligned_free32(k_cache); aligned_free32(v_cache);
        aligned_free32(bk_cache); aligned_free32(bv_cache);
        aligned_free32(x); aligned_free32(xn); aligned_free32(q); aligned_free32(k); aligned_free32(v);
        aligned_free32(att); aligned_free32(o); aligned_free32(gate); aligned_free32(up);
        aligned_free32(scores); aligned_free32(logits); aligned_free32(prefix_lps); aligned_free32(ckpt_lps); aligned_free32(act_q8);
    }

    void forward_one(int32_t tok_id, int p, bool compute_lps, float* out_lps) {
        if (p >= Model::MAX_SEQ) p = Model::MAX_SEQ - 1;
        const int D = int(m->D), H = int(m->H), KVH = int(m->KVH), HD = int(m->HD), FFN = int(m->FFN);
        const int half = HD / 2;
        const int kv_mul = H / KVH;
        const size_t kv_stride = size_t(KVH) * HD;

        m->dequant_embed_row(tok_id, x);

        for (uint32_t l = 0; l < m->L; ++l) {
            const LayerWeights& lw = m->layers[l];
            rms_norm(x, lw.in_norm, xn, D, m->rms_eps);
            quantize_act_q8(xn, act_q8, D);

            m->pool.matvec(lw.wq, act_q8, q, H * HD, D, 4);
            m->pool.matvec(lw.wk, act_q8, k, KVH * HD, D, 4);
            m->pool.matvec(lw.wv, act_q8, v, KVH * HD, D, 4);

            if (m->arch_flag == 1) {
                for (int h = 0; h < H; ++h) rms_norm(q + h * HD, lw.q_norm, q + h * HD, HD, m->rms_eps);
                for (int h = 0; h < KVH; ++h) rms_norm(k + h * HD, lw.k_norm, k + h * HD, HD, m->rms_eps);
            }

            // Apply NeoX half-split RoPE
            int rope_kind = ((m->sliding_mask >> l) & 1u) ? 0 : 1;
            const float* cs = m->rope_cos + (rope_kind * Model::MAX_SEQ + p) * half;
            const float* sn = m->rope_sin + (rope_kind * Model::MAX_SEQ + p) * half;
            for (int h = 0; h < H; ++h) {
                float* qh = q + h * HD;
                for (int i = 0; i < half; ++i) {
                    float a = qh[i], b = qh[i + half];
                    qh[i] = a * cs[i] - b * sn[i];
                    qh[i + half] = b * cs[i] + a * sn[i];
                }
            }
            for (int h = 0; h < KVH; ++h) {
                float* kh = k + h * HD;
                for (int i = 0; i < half; ++i) {
                    float a = kh[i], b = kh[i + half];
                    kh[i] = a * cs[i] - b * sn[i];
                    kh[i + half] = b * cs[i] + a * sn[i];
                }
            }

            // Store K, V in cache at position p
            float* kc_l = k_cache + size_t(l) * Model::MAX_SEQ * kv_stride;
            float* vc_l = v_cache + size_t(l) * Model::MAX_SEQ * kv_stride;
            std::memcpy(kc_l + size_t(p) * kv_stride, k, kv_stride * sizeof(float));
            std::memcpy(vc_l + size_t(p) * kv_stride, v, kv_stride * sizeof(float));

            // Causal GQA attention over t = t_lo..p
            int t_lo = 0;
            if (rope_kind == 0 && p >= int(m->sliding_window)) t_lo = p - int(m->sliding_window) + 1;
            for (int h = 0; h < H; ++h) {
                const float* qh = q + h * HD;
                int kvh = h / kv_mul;
                float peak = -1e30f;
                for (int t = t_lo; t <= p; ++t) {
                    const float* kt = kc_l + size_t(t) * kv_stride + kvh * HD;
                    float dot = 0.0f;
                    for (int i = 0; i < HD; ++i) dot += qh[i] * kt[i];
                    float sc = dot * m->attn_scale;
                    scores[t] = sc;
                    if (sc > peak) peak = sc;
                }
                float denom = 0.0f;
                for (int t = t_lo; t <= p; ++t) {
                    float e = std::exp(scores[t] - peak);
                    scores[t] = e;
                    denom += e;
                }
                float inv_d = 1.0f / denom;
                float* ah = att + h * HD;
                std::memset(ah, 0, size_t(HD) * sizeof(float));
                for (int t = t_lo; t <= p; ++t) {
                    float w_t = scores[t] * inv_d;
                    const float* vt = vc_l + size_t(t) * kv_stride + kvh * HD;
                    for (int i = 0; i < HD; ++i) ah[i] += w_t * vt[i];
                }
            }

            // Output projection + post-attn norm + residual
            quantize_act_q8(att, act_q8, H * HD);
            m->pool.matvec(lw.wo, act_q8, o, D, H * HD, 4);
            if (m->arch_flag == 1) {
                rms_norm(o, lw.post_attn_norm, o, D, m->rms_eps);
                for (int i = 0; i < D; ++i) x[i] += o[i];
                rms_norm(x, lw.pre_ffn_norm, xn, D, m->rms_eps);
            } else {
                for (int i = 0; i < D; ++i) x[i] += o[i];
                rms_norm(x, lw.post_attn_norm, xn, D, m->rms_eps);
            }

            // FFN (GeGLU for Gemma-3, SwiGLU for Llama)
            quantize_act_q8(xn, act_q8, D);
            m->pool.matvec(lw.wgate, act_q8, gate, FFN, D, 4);
            m->pool.matvec(lw.wup, act_q8, up, FFN, D, 4);
            if (m->arch_flag == 1) {
                for (int i = 0; i < FFN; ++i) gate[i] = gelu_tanhf(gate[i]) * up[i];
            } else {
                for (int i = 0; i < FFN; ++i) gate[i] = siluf(gate[i]) * up[i];
            }
            quantize_act_q8(gate, act_q8, FFN);
            m->pool.matvec(lw.wdown, act_q8, o, D, FFN, 4);
            if (m->arch_flag == 1) rms_norm(o, lw.post_ffn_norm, o, D, m->rms_eps);
            for (int i = 0; i < D; ++i) x[i] += o[i];
        }

        if (compute_lps && out_lps) {
            rms_norm(x, m->final_norm, xn, D, m->rms_eps);
            quantize_act_q8(xn, act_q8, D);
            m->pool.matvec(m->embed_w, act_q8, logits, int(m->V), D, int(m->emb_qcode));
            float peak = -1e30f;
            for (uint32_t i = 0; i < m->V; ++i) if (logits[i] > peak) peak = logits[i];
            double sum_e = 0.0;
            for (uint32_t i = 0; i < m->V; ++i) sum_e += std::exp(double(logits[i] - peak));
            float lse = peak + float(std::log(sum_e));
            for (uint32_t i = 0; i < m->V; ++i) out_lps[i] = logits[i] - lse;
        }
    }

    void reset() {
        pos = 0;
        ckpt_pos = 0;
        forward_one(int32_t(m->bos_id), 0, true, prefix_lps);
        pos = 1;
    }

    void save_checkpoint() {
        ckpt_pos = pos;
        std::memcpy(ckpt_lps, prefix_lps, size_t(m->V) * sizeof(float));
    }

    bool restore_checkpoint() {
        if (ckpt_pos <= 0 || ckpt_pos > pos) return false;
        pos = ckpt_pos;
        std::memcpy(prefix_lps, ckpt_lps, size_t(m->V) * sizeof(float));
        return true;
    }

    void advance(const int32_t* toks, int n_toks, bool compute_lps) {
        for (int i = 0; i < n_toks; ++i) {
            bool need = compute_lps && (i == n_toks - 1);
            forward_one(toks[i], pos, need, prefix_lps);
            if (pos < Model::MAX_SEQ - 1) pos++;
        }
    }

    // Batched step for M active branches at shared prefix `pos` + branch depth `d` (0..MAX_BDEPTH-1).
    // Reads every Q4/Q8 weight matrix ONCE across all M branches -> ~4x-6x faster & 1/M DRAM energy!
    // Stores log-probs of `next_toks[j]` into `out_step_lp[j]`.
    void forward_batch_step(
        const int32_t* cur_toks,
        const int32_t* slot_ids,
        const int32_t* next_toks,
        int M,
        int depth,
        float* out_step_lp
    ) {
        int p = pos + depth;
        if (p >= Model::MAX_SEQ) p = Model::MAX_SEQ - 1;
        const int D = int(m->D), H = int(m->H), KVH = int(m->KVH), HD = int(m->HD), FFN = int(m->FFN), V = int(m->V);
        const int half = HD / 2;
        const int kv_mul = H / KVH;
        const int q_dim = H * HD;
        const int kv_dim = KVH * HD;
        const size_t kv_stride = size_t(kv_dim);

        for (int j = 0; j < M; ++j) m->dequant_embed_row(cur_toks[j], x + size_t(j) * D);

        for (uint32_t l = 0; l < m->L; ++l) {
            const LayerWeights& lw = m->layers[l];
            for (int j = 0; j < M; ++j) {
                rms_norm(x + size_t(j) * D, lw.in_norm, xn + size_t(j) * D, D, m->rms_eps);
                quantize_act_q8(xn + size_t(j) * D, act_q8 + size_t(j) * max_in_nb, D);
            }
            m->pool.matvec_batch(lw.wq, act_q8, max_in_nb, q, q_dim, q_dim, D, 4, M);
            m->pool.matvec_batch(lw.wk, act_q8, max_in_nb, k, kv_dim, kv_dim, D, 4, M);
            m->pool.matvec_batch(lw.wv, act_q8, max_in_nb, v, kv_dim, kv_dim, D, 4, M);

            int rope_kind = ((m->sliding_mask >> l) & 1u) ? 0 : 1;
            const float* cs = m->rope_cos + (rope_kind * Model::MAX_SEQ + p) * half;
            const float* sn = m->rope_sin + (rope_kind * Model::MAX_SEQ + p) * half;
            const float* kc_pref = k_cache + size_t(l) * Model::MAX_SEQ * kv_stride;
            const float* vc_pref = v_cache + size_t(l) * Model::MAX_SEQ * kv_stride;
            int t_lo = 0;
            if (rope_kind == 0 && p >= int(m->sliding_window)) t_lo = p - int(m->sliding_window) + 1;

            for (int j = 0; j < M; ++j) {
                float* qj = q + size_t(j) * q_dim;
                float* kj = k + size_t(j) * kv_dim;
                float* vj = v + size_t(j) * kv_dim;
                float* attj = att + size_t(j) * q_dim;

                if (m->arch_flag == 1) {
                    for (int h = 0; h < H; ++h) rms_norm(qj + h * HD, lw.q_norm, qj + h * HD, HD, m->rms_eps);
                    for (int h = 0; h < KVH; ++h) rms_norm(kj + h * HD, lw.k_norm, kj + h * HD, HD, m->rms_eps);
                }
                for (int h = 0; h < H; ++h) {
                    float* qh = qj + h * HD;
                    for (int i = 0; i < half; ++i) {
                        float a = qh[i], b = qh[i + half];
                        qh[i] = a * cs[i] - b * sn[i];
                        qh[i + half] = b * cs[i] + a * sn[i];
                    }
                }
                for (int h = 0; h < KVH; ++h) {
                    float* kh = kj + h * HD;
                    for (int i = 0; i < half; ++i) {
                        float a = kh[i], b = kh[i + half];
                        kh[i] = a * cs[i] - b * sn[i];
                        kh[i + half] = b * cs[i] + a * sn[i];
                    }
                }

                // Store branch K/V at [slot][l][depth]
                int sl = slot_ids[j];
                float* bk_l = bk_cache + (size_t(sl) * m->L + l) * MAX_BDEPTH * kv_stride;
                float* bv_l = bv_cache + (size_t(sl) * m->L + l) * MAX_BDEPTH * kv_stride;
                std::memcpy(bk_l + size_t(depth) * kv_stride, kj, kv_stride * sizeof(float));
                std::memcpy(bv_l + size_t(depth) * kv_stride, vj, kv_stride * sizeof(float));

                // Causal GQA attention over shared prefix [t_lo..pos-1] + branch [0..depth]
                for (int h = 0; h < H; ++h) {
                    const float* qh = qj + h * HD;
                    int kvh = h / kv_mul;
                    float peak = -1e30f;
                    int idx = 0;
                    for (int t = t_lo; t < pos; ++t) {
                        const float* kt = kc_pref + size_t(t) * kv_stride + kvh * HD;
                        float dot = 0.0f;
                        for (int i = 0; i < HD; ++i) dot += qh[i] * kt[i];
                        float sc = dot * m->attn_scale;
                        scores[idx++] = sc;
                        if (sc > peak) peak = sc;
                    }
                    int d_lo = (t_lo > pos) ? (t_lo - pos) : 0;
                    for (int d = d_lo; d <= depth; ++d) {
                        const float* kt = bk_l + size_t(d) * kv_stride + kvh * HD;
                        float dot = 0.0f;
                        for (int i = 0; i < HD; ++i) dot += qh[i] * kt[i];
                        float sc = dot * m->attn_scale;
                        scores[idx++] = sc;
                        if (sc > peak) peak = sc;
                    }
                    float denom = 0.0f;
                    for (int u = 0; u < idx; ++u) {
                        float e = std::exp(scores[u] - peak);
                        scores[u] = e;
                        denom += e;
                    }
                    float inv_d = 1.0f / denom;
                    float* ah = attj + h * HD;
                    std::memset(ah, 0, size_t(HD) * sizeof(float));
                    int u = 0;
                    for (int t = t_lo; t < pos; ++t) {
                        float w_t = scores[u++] * inv_d;
                        const float* vt = vc_pref + size_t(t) * kv_stride + kvh * HD;
                        for (int i = 0; i < HD; ++i) ah[i] += w_t * vt[i];
                    }
                    for (int d = d_lo; d <= depth; ++d) {
                        float w_t = scores[u++] * inv_d;
                        const float* vt = bv_l + size_t(d) * kv_stride + kvh * HD;
                        for (int i = 0; i < HD; ++i) ah[i] += w_t * vt[i];
                    }
                }
                quantize_act_q8(attj, act_q8 + size_t(j) * max_in_nb, q_dim);
            }

            m->pool.matvec_batch(lw.wo, act_q8, max_in_nb, o, D, D, q_dim, 4, M);
            for (int j = 0; j < M; ++j) {
                float* xj = x + size_t(j) * D;
                float* oj = o + size_t(j) * D;
                float* xnj = xn + size_t(j) * D;
                if (m->arch_flag == 1) {
                    rms_norm(oj, lw.post_attn_norm, oj, D, m->rms_eps);
                    for (int i = 0; i < D; ++i) xj[i] += oj[i];
                    rms_norm(xj, lw.pre_ffn_norm, xnj, D, m->rms_eps);
                } else {
                    for (int i = 0; i < D; ++i) xj[i] += oj[i];
                    rms_norm(xj, lw.post_attn_norm, xnj, D, m->rms_eps);
                }
                quantize_act_q8(xnj, act_q8 + size_t(j) * max_in_nb, D);
            }

            m->pool.matvec_batch(lw.wgate, act_q8, max_in_nb, gate, FFN, FFN, D, 4, M);
            m->pool.matvec_batch(lw.wup, act_q8, max_in_nb, up, FFN, FFN, D, 4, M);
            for (int j = 0; j < M; ++j) {
                float* gj = gate + size_t(j) * FFN;
                float* uj = up + size_t(j) * FFN;
                if (m->arch_flag == 1) {
                    for (int i = 0; i < FFN; ++i) gj[i] = gelu_tanhf(gj[i]) * uj[i];
                } else {
                    for (int i = 0; i < FFN; ++i) gj[i] = siluf(gj[i]) * uj[i];
                }
                quantize_act_q8(gj, act_q8 + size_t(j) * max_in_nb, FFN);
            }
            m->pool.matvec_batch(lw.wdown, act_q8, max_in_nb, o, D, D, FFN, 4, M);
            for (int j = 0; j < M; ++j) {
                float* xj = x + size_t(j) * D;
                float* oj = o + size_t(j) * D;
                if (m->arch_flag == 1) rms_norm(oj, lw.post_ffn_norm, oj, D, m->rms_eps);
                for (int i = 0; i < D; ++i) xj[i] += oj[i];
            }
        }

        // Batched LM head (single pass over embed_w!) + log-softmax for target next_toks[j]
        for (int j = 0; j < M; ++j) {
            rms_norm(x + size_t(j) * D, m->final_norm, xn + size_t(j) * D, D, m->rms_eps);
            quantize_act_q8(xn + size_t(j) * D, act_q8 + size_t(j) * max_in_nb, D);
        }
        m->pool.matvec_batch(m->embed_w, act_q8, max_in_nb, logits, V, V, D, int(m->emb_qcode), M);
        for (int j = 0; j < M; ++j) {
            int32_t nxt = next_toks[j];
            if (nxt < 0 || nxt >= V) { out_step_lp[j] = -30.0f; continue; }
            const float* lj = logits + size_t(j) * V;
            float peak = -1e30f;
            for (int i = 0; i < V; ++i) if (lj[i] > peak) peak = lj[i];
            double sum_e = 0.0;
            for (int i = 0; i < V; ++i) sum_e += std::exp(double(lj[i] - peak));
            out_step_lp[j] = lj[nxt] - (peak + float(std::log(sum_e)));
        }
    }

    // Score n_branches candidate token sequences from cached prefix `pos` WITHOUT mutating prefix KV 0..pos-1!
    // Single-token branches take 0.0006 ms (pure lookup in `prefix_lps`)!
    // Multi-token & 1-word-lookahead branches run via batched GEMM in chunks of <= MAX_BATCH!
    void score_branches(const int32_t* flat_toks, const int32_t* offsets, int n_branches, float* out_lps) {
        // 1. Score first token of every branch from cached prefix_lps & collect multi-token branches
        int32_t multi_idx[128];
        int n_multi = 0;
        for (int b = 0; b < n_branches; ++b) {
            int s = offsets[b], e = offsets[b + 1];
            if (e <= s) { out_lps[b] = -100.0f; continue; }
            int32_t t0 = flat_toks[s];
            out_lps[b] = (t0 >= 0 && uint32_t(t0) < m->V) ? prefix_lps[t0] : -30.0f;
            if (e - s > 1 && n_multi < 128) multi_idx[n_multi++] = b;
        }
        if (n_multi == 0) return;

        // 2. Process multi-token branches in chunks of up to MAX_BATCH using batched GEMM
        for (int c0 = 0; c0 < n_multi; c0 += MAX_BATCH) {
            int c1 = (c0 + MAX_BATCH < n_multi) ? (c0 + MAX_BATCH) : n_multi;
            int chunk_n = c1 - c0;
            int max_steps = 0;
            for (int k = 0; k < chunk_n; ++k) {
                int b = multi_idx[c0 + k];
                int steps = offsets[b + 1] - offsets[b] - 1;
                if (steps > max_steps) max_steps = steps;
            }
            if (max_steps <= MAX_BDEPTH) {
                for (int d = 0; d < max_steps; ++d) {
                    int32_t cur_t[MAX_BATCH], sl_id[MAX_BATCH], nxt_t[MAX_BATCH], br_id[MAX_BATCH];
                    int M = 0;
                    for (int k = 0; k < chunk_n; ++k) {
                        int b = multi_idx[c0 + k];
                        int s = offsets[b], e = offsets[b + 1];
                        if (s + d + 1 < e) {
                            cur_t[M] = flat_toks[s + d];
                            sl_id[M] = k;
                            nxt_t[M] = flat_toks[s + d + 1];
                            br_id[M] = b;
                            M++;
                        }
                    }
                    if (M == 0) break;
                    float step_lp[MAX_BATCH];
                    forward_batch_step(cur_t, sl_id, nxt_t, M, d, step_lp);
                    for (int j = 0; j < M; ++j) out_lps[br_id[j]] += step_lp[j];
                }
            } else {
                // Rare fallback for branch > MAX_BDEPTH tokens: sequential via forward_one (slot 1 of logits is free scratch)
                float* tmp_lps = logits + m->V;
                for (int k = 0; k < chunk_n; ++k) {
                    int b = multi_idx[c0 + k];
                    int s = offsets[b], e = offsets[b + 1];
                    int p = pos;
                    for (int i = s; i + 1 < e; ++i) {
                        forward_one(flat_toks[i], p, true, tmp_lps);
                        int32_t nxt = flat_toks[i + 1];
                        out_lps[b] += (nxt >= 0 && uint32_t(nxt) < m->V) ? tmp_lps[nxt] : -30.0f;
                        if (p < Model::MAX_SEQ - 1) p++;
                    }
                }
            }
        }
    }
};

} // namespace svlm

extern "C" {

#ifdef _WIN32
#define SVLM_API __declspec(dllexport)
#else
#define SVLM_API __attribute__((visibility("default")))
#endif

SVLM_API void* svlm_load(const char* path, int n_threads) {
    if (!path) return nullptr;
    auto* m = static_cast<svlm::Model*>(std::calloc(1, sizeof(svlm::Model)));
    if (!m || !m->load(path, n_threads)) {
        if (m) { m->~Model(); std::free(m); }
        return nullptr;
    }
    return m;
}

#ifndef _WIN32
SVLM_API void* svlm_load_fd(int fd, int64_t offset, int64_t length, int n_threads) {
    auto* m = static_cast<svlm::Model*>(std::calloc(1, sizeof(svlm::Model)));
    if (!m || !m->load_fd(fd, offset, length, n_threads)) {
        if (m) { m->~Model(); std::free(m); }
        return nullptr;
    }
    return m;
}
#endif

SVLM_API void svlm_free(void* ptr) {
    if (!ptr) return;
    auto* m = static_cast<svlm::Model*>(ptr);
    m->~Model();
    std::free(m);
}

SVLM_API int svlm_vocab_size(void* ptr) { return ptr ? int(static_cast<svlm::Model*>(ptr)->V) : 0; }
SVLM_API int svlm_bos_id(void* ptr) { return ptr ? int(static_cast<svlm::Model*>(ptr)->bos_id) : 0; }

SVLM_API int svlm_tokenize(void* ptr, const char* utf8, int32_t* out_ids, int max_out) {
    return ptr ? static_cast<svlm::Model*>(ptr)->tokenize(utf8, out_ids, max_out) : 0;
}

SVLM_API void* svlm_ctx_create(void* mptr) {
    if (!mptr) return nullptr;
    auto* ctx = static_cast<svlm::Context*>(std::calloc(1, sizeof(svlm::Context)));
    if (!ctx || !ctx->init(static_cast<svlm::Model*>(mptr))) {
        if (ctx) { ctx->~Context(); std::free(ctx); }
        return nullptr;
    }
    return ctx;
}

SVLM_API void svlm_ctx_free(void* cptr) {
    if (!cptr) return;
    auto* ctx = static_cast<svlm::Context*>(cptr);
    ctx->~Context();
    std::free(ctx);
}

SVLM_API void svlm_reset(void* cptr) { if (cptr) static_cast<svlm::Context*>(cptr)->reset(); }
SVLM_API void svlm_save_checkpoint(void* cptr) { if (cptr) static_cast<svlm::Context*>(cptr)->save_checkpoint(); }
SVLM_API int svlm_restore_checkpoint(void* cptr) { return cptr ? (static_cast<svlm::Context*>(cptr)->restore_checkpoint() ? 1 : 0) : 0; }
SVLM_API int svlm_pos(void* cptr) { return cptr ? static_cast<svlm::Context*>(cptr)->pos : 0; }

SVLM_API void svlm_advance(void* cptr, const int32_t* toks, int n_toks, int compute_lps) {
    if (cptr) static_cast<svlm::Context*>(cptr)->advance(toks, n_toks, compute_lps != 0);
}

SVLM_API void svlm_get_logprobs(void* cptr, float* out_lps) {
    if (!cptr || !out_lps) return;
    auto* ctx = static_cast<svlm::Context*>(cptr);
    std::memcpy(out_lps, ctx->prefix_lps, size_t(ctx->m->V) * sizeof(float));
}

SVLM_API void svlm_score_branches(void* cptr, const int32_t* flat_toks, const int32_t* offsets, int n_branches, float* out_lps) {
    if (cptr) static_cast<svlm::Context*>(cptr)->score_branches(flat_toks, offsets, n_branches, out_lps);
}

} // extern "C"

#ifdef SVALE_WITH_JNI
extern "C" {
JNIEXPORT jlong JNICALL Java_dk_svale_ime_SvaleLM_nativeLoad(JNIEnv* env, jclass, jstring jpath, jint nt) {
    const char* p = env->GetStringUTFChars(jpath, nullptr);
    void* h = svlm_load(p, nt);
    env->ReleaseStringUTFChars(jpath, p);
    return reinterpret_cast<jlong>(h);
}
JNIEXPORT jlong JNICALL Java_dk_svale_ime_SvaleLM_nativeLoadFd(JNIEnv*, jclass, jint fd, jlong offset, jlong length, jint nt) {
#ifndef _WIN32
    return reinterpret_cast<jlong>(svlm_load_fd(int(fd), int64_t(offset), int64_t(length), int(nt)));
#else
    (void)fd; (void)offset; (void)length; (void)nt;
    return 0;
#endif
}
JNIEXPORT void JNICALL Java_dk_svale_ime_SvaleLM_nativeFree(JNIEnv*, jclass, jlong h) { svlm_free(reinterpret_cast<void*>(h)); }
JNIEXPORT jlong JNICALL Java_dk_svale_ime_SvaleLM_nativeCtxCreate(JNIEnv*, jclass, jlong mh) { return reinterpret_cast<jlong>(svlm_ctx_create(reinterpret_cast<void*>(mh))); }
JNIEXPORT void JNICALL Java_dk_svale_ime_SvaleLM_nativeCtxFree(JNIEnv*, jclass, jlong ch) { svlm_ctx_free(reinterpret_cast<void*>(ch)); }
JNIEXPORT void JNICALL Java_dk_svale_ime_SvaleLM_nativeReset(JNIEnv*, jclass, jlong ch) { svlm_reset(reinterpret_cast<void*>(ch)); }
JNIEXPORT void JNICALL Java_dk_svale_ime_SvaleLM_nativeSaveCheckpoint(JNIEnv*, jclass, jlong ch) { svlm_save_checkpoint(reinterpret_cast<void*>(ch)); }
JNIEXPORT jboolean JNICALL Java_dk_svale_ime_SvaleLM_nativeRestoreCheckpoint(JNIEnv*, jclass, jlong ch) { return svlm_restore_checkpoint(reinterpret_cast<void*>(ch)) != 0 ? JNI_TRUE : JNI_FALSE; }
JNIEXPORT jint JNICALL Java_dk_svale_ime_SvaleLM_nativeVocabSize(JNIEnv*, jclass, jlong mh) { return svlm_vocab_size(reinterpret_cast<void*>(mh)); }
JNIEXPORT jint JNICALL Java_dk_svale_ime_SvaleLM_nativeTokenize(JNIEnv* env, jclass, jlong mh, jstring jtxt, jintArray jout) {
    const char* s = env->GetStringUTFChars(jtxt, nullptr);
    jint max_n = env->GetArrayLength(jout);
    jint* out = static_cast<jint*>(env->GetPrimitiveArrayCritical(jout, nullptr));
    int n = out ? svlm_tokenize(reinterpret_cast<void*>(mh), s, reinterpret_cast<int32_t*>(out), max_n) : 0;
    if (out) env->ReleasePrimitiveArrayCritical(jout, out, 0);
    env->ReleaseStringUTFChars(jtxt, s);
    return n;
}
JNIEXPORT void JNICALL Java_dk_svale_ime_SvaleLM_nativeAdvance(JNIEnv* env, jclass, jlong ch, jintArray jtoks, jint n, jboolean lps) {
    jint* t = static_cast<jint*>(env->GetPrimitiveArrayCritical(jtoks, nullptr));
    if (t) { svlm_advance(reinterpret_cast<void*>(ch), reinterpret_cast<const int32_t*>(t), n, lps ? 1 : 0); env->ReleasePrimitiveArrayCritical(jtoks, t, JNI_ABORT); }
}
JNIEXPORT void JNICALL Java_dk_svale_ime_SvaleLM_nativeGetLogprobs(JNIEnv* env, jclass, jlong ch, jfloatArray jout) {
    jfloat* out = static_cast<jfloat*>(env->GetPrimitiveArrayCritical(jout, nullptr));
    if (out) { svlm_get_logprobs(reinterpret_cast<void*>(ch), out); env->ReleasePrimitiveArrayCritical(jout, out, 0); }
}
JNIEXPORT void JNICALL Java_dk_svale_ime_SvaleLM_nativeScoreBranches(JNIEnv* env, jclass, jlong ch, jintArray jflat, jintArray joffs, jint nb, jfloatArray jout) {
    jint* fl = static_cast<jint*>(env->GetPrimitiveArrayCritical(jflat, nullptr));
    jint* of = static_cast<jint*>(env->GetPrimitiveArrayCritical(joffs, nullptr));
    jfloat* out = static_cast<jfloat*>(env->GetPrimitiveArrayCritical(jout, nullptr));
    if (fl && of && out) svlm_score_branches(reinterpret_cast<void*>(ch), reinterpret_cast<const int32_t*>(fl), reinterpret_cast<const int32_t*>(of), nb, out);
    if (out) env->ReleasePrimitiveArrayCritical(jout, out, 0);
    if (of) env->ReleasePrimitiveArrayCritical(joffs, of, JNI_ABORT);
    if (fl) env->ReleasePrimitiveArrayCritical(jflat, fl, JNI_ABORT);
}
} // extern "C"
#endif
