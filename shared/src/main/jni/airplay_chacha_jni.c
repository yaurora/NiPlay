#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#if defined(__ARM_NEON)
#include <arm_neon.h>
#endif

static void secure_zero(void *ptr, size_t len) {
    volatile uint8_t *p = (volatile uint8_t *)ptr;
    while (len--) {
        *p++ = 0;
    }
}

static inline uint32_t load32_le(const uint8_t *p) {
    uint32_t v;
    memcpy(&v, p, sizeof(v));
#if defined(__BYTE_ORDER__) && __BYTE_ORDER__ == __ORDER_BIG_ENDIAN__
    return __builtin_bswap32(v);
#else
    return v;
#endif
}

static inline void store32_le(uint8_t *p, uint32_t v) {
#if defined(__BYTE_ORDER__) && __BYTE_ORDER__ == __ORDER_BIG_ENDIAN__
    v = __builtin_bswap32(v);
#endif
    memcpy(p, &v, sizeof(v));
}

static inline void store64_le(uint8_t *p, uint64_t v) {
#if defined(__BYTE_ORDER__) && __BYTE_ORDER__ == __ORDER_BIG_ENDIAN__
    v = __builtin_bswap64(v);
#endif
    memcpy(p, &v, sizeof(v));
}

static inline uint32_t rotl32(uint32_t x, int n) {
    return (x << n) | (x >> (32 - n));
}

#define QUARTERROUND(a, b, c, d) \
    a += b; d = rotl32(d ^ a, 16); \
    c += d; b = rotl32(b ^ c, 12); \
    a += b; d = rotl32(d ^ a, 8);  \
    c += d; b = rotl32(b ^ c, 7);

static void chacha20_block(const uint32_t state[16], uint8_t out[64]) {
    uint32_t x0 = state[0], x1 = state[1], x2 = state[2], x3 = state[3];
    uint32_t x4 = state[4], x5 = state[5], x6 = state[6], x7 = state[7];
    uint32_t x8 = state[8], x9 = state[9], x10 = state[10], x11 = state[11];
    uint32_t x12 = state[12], x13 = state[13], x14 = state[14], x15 = state[15];

    for (int i = 0; i < 10; i++) {
        QUARTERROUND(x0, x4, x8, x12)
        QUARTERROUND(x1, x5, x9, x13)
        QUARTERROUND(x2, x6, x10, x14)
        QUARTERROUND(x3, x7, x11, x15)
        QUARTERROUND(x0, x5, x10, x15)
        QUARTERROUND(x1, x6, x11, x12)
        QUARTERROUND(x2, x7, x8, x13)
        QUARTERROUND(x3, x4, x9, x14)
    }

    store32_le(out + 0, x0 + state[0]);
    store32_le(out + 4, x1 + state[1]);
    store32_le(out + 8, x2 + state[2]);
    store32_le(out + 12, x3 + state[3]);
    store32_le(out + 16, x4 + state[4]);
    store32_le(out + 20, x5 + state[5]);
    store32_le(out + 24, x6 + state[6]);
    store32_le(out + 28, x7 + state[7]);
    store32_le(out + 32, x8 + state[8]);
    store32_le(out + 36, x9 + state[9]);
    store32_le(out + 40, x10 + state[10]);
    store32_le(out + 44, x11 + state[11]);
    store32_le(out + 48, x12 + state[12]);
    store32_le(out + 52, x13 + state[13]);
    store32_le(out + 56, x14 + state[14]);
    store32_le(out + 60, x15 + state[15]);
}

#if defined(__ARM_NEON) && (!defined(__BYTE_ORDER__) || __BYTE_ORDER__ == __ORDER_LITTLE_ENDIAN__)
#define CHACHA_USE_NEON 1
#define NEON_ROTL16(v) vreinterpretq_u32_u16(vrev32q_u16(vreinterpretq_u16_u32(v)))
#define NEON_ROTL(v, n) vsriq_n_u32(vshlq_n_u32((v), (n)), (v), 32 - (n))

#define NEON_QUARTERROUND(a, b, c, d) \
    a = vaddq_u32(a, b); d = NEON_ROTL16(veorq_u32(d, a)); \
    c = vaddq_u32(c, d); b = NEON_ROTL(veorq_u32(b, c), 12); \
    a = vaddq_u32(a, b); d = NEON_ROTL(veorq_u32(d, a), 8); \
    c = vaddq_u32(c, d); b = NEON_ROTL(veorq_u32(b, c), 7);

#define NEON_TRANSPOSE_XOR_GROUP(a, b, c, d, off) do { \
    uint32x4x2_t t01 = vtrnq_u32((a), (b)); \
    uint32x4x2_t t23 = vtrnq_u32((c), (d)); \
    uint8x16_t k0 = vreinterpretq_u8_u32(vcombine_u32(vget_low_u32(t01.val[0]), vget_low_u32(t23.val[0]))); \
    uint8x16_t k1 = vreinterpretq_u8_u32(vcombine_u32(vget_low_u32(t01.val[1]), vget_low_u32(t23.val[1]))); \
    uint8x16_t k2 = vreinterpretq_u8_u32(vcombine_u32(vget_high_u32(t01.val[0]), vget_high_u32(t23.val[0]))); \
    uint8x16_t k3 = vreinterpretq_u8_u32(vcombine_u32(vget_high_u32(t01.val[1]), vget_high_u32(t23.val[1]))); \
    vst1q_u8(out + 0 * 64 + (off), veorq_u8(vld1q_u8(in + 0 * 64 + (off)), k0)); \
    vst1q_u8(out + 1 * 64 + (off), veorq_u8(vld1q_u8(in + 1 * 64 + (off)), k1)); \
    vst1q_u8(out + 2 * 64 + (off), veorq_u8(vld1q_u8(in + 2 * 64 + (off)), k2)); \
    vst1q_u8(out + 3 * 64 + (off), veorq_u8(vld1q_u8(in + 3 * 64 + (off)), k3)); \
} while (0)

static void chacha20_xor_4blocks_neon(uint32_t state[16], const uint8_t *in, uint8_t *out) {
    uint32x4_t s0 = vdupq_n_u32(state[0]);
    uint32x4_t s1 = vdupq_n_u32(state[1]);
    uint32x4_t s2 = vdupq_n_u32(state[2]);
    uint32x4_t s3 = vdupq_n_u32(state[3]);
    uint32x4_t s4 = vdupq_n_u32(state[4]);
    uint32x4_t s5 = vdupq_n_u32(state[5]);
    uint32x4_t s6 = vdupq_n_u32(state[6]);
    uint32x4_t s7 = vdupq_n_u32(state[7]);
    uint32x4_t s8 = vdupq_n_u32(state[8]);
    uint32x4_t s9 = vdupq_n_u32(state[9]);
    uint32x4_t s10 = vdupq_n_u32(state[10]);
    uint32x4_t s11 = vdupq_n_u32(state[11]);
    uint32_t ctrs[4] = {state[12], state[12] + 1u, state[12] + 2u, state[12] + 3u};
    uint32x4_t s12 = vld1q_u32(ctrs);
    uint32x4_t s13 = vdupq_n_u32(state[13]);
    uint32x4_t s14 = vdupq_n_u32(state[14]);
    uint32x4_t s15 = vdupq_n_u32(state[15]);

    uint32x4_t x0 = s0, x1 = s1, x2 = s2, x3 = s3;
    uint32x4_t x4 = s4, x5 = s5, x6 = s6, x7 = s7;
    uint32x4_t x8 = s8, x9 = s9, x10 = s10, x11 = s11;
    uint32x4_t x12 = s12, x13 = s13, x14 = s14, x15 = s15;

    for (int i = 0; i < 10; i++) {
        NEON_QUARTERROUND(x0, x4, x8, x12)
        NEON_QUARTERROUND(x1, x5, x9, x13)
        NEON_QUARTERROUND(x2, x6, x10, x14)
        NEON_QUARTERROUND(x3, x7, x11, x15)
        NEON_QUARTERROUND(x0, x5, x10, x15)
        NEON_QUARTERROUND(x1, x6, x11, x12)
        NEON_QUARTERROUND(x2, x7, x8, x13)
        NEON_QUARTERROUND(x3, x4, x9, x14)
    }

    x0 = vaddq_u32(x0, s0);
    x1 = vaddq_u32(x1, s1);
    x2 = vaddq_u32(x2, s2);
    x3 = vaddq_u32(x3, s3);
    x4 = vaddq_u32(x4, s4);
    x5 = vaddq_u32(x5, s5);
    x6 = vaddq_u32(x6, s6);
    x7 = vaddq_u32(x7, s7);
    x8 = vaddq_u32(x8, s8);
    x9 = vaddq_u32(x9, s9);
    x10 = vaddq_u32(x10, s10);
    x11 = vaddq_u32(x11, s11);
    x12 = vaddq_u32(x12, s12);
    x13 = vaddq_u32(x13, s13);
    x14 = vaddq_u32(x14, s14);
    x15 = vaddq_u32(x15, s15);

    NEON_TRANSPOSE_XOR_GROUP(x0, x1, x2, x3, 0);
    NEON_TRANSPOSE_XOR_GROUP(x4, x5, x6, x7, 16);
    NEON_TRANSPOSE_XOR_GROUP(x8, x9, x10, x11, 32);
    NEON_TRANSPOSE_XOR_GROUP(x12, x13, x14, x15, 48);

    state[12] += 4u;
}
#else
#define CHACHA_USE_NEON 0
#endif

static void chacha20_init_state(
    uint32_t state[16],
    const uint8_t key[32],
    const uint8_t nonce[12],
    uint32_t counter
) {
    state[0] = 0x61707865u;
    state[1] = 0x3320646eu;
    state[2] = 0x79622d32u;
    state[3] = 0x6b206574u;
    for (int i = 0; i < 8; i++) state[4 + i] = load32_le(key + i * 4);
    state[12] = counter;
    for (int i = 0; i < 3; i++) state[13 + i] = load32_le(nonce + i * 4);
}

static void chacha20_xor_with_state(
    uint32_t state[16],
    const uint8_t *in,
    uint8_t *out,
    size_t len
) {
    uint8_t block[64];
    int used_block = 0;
    size_t off = 0;
#if CHACHA_USE_NEON
    while (len - off >= 256) {
        chacha20_xor_4blocks_neon(state, in + off, out + off);
        off += 256;
    }
#endif
    while (len - off >= 64) {
        chacha20_block(state, block);
        used_block = 1;
        state[12]++;
        for (size_t i = 0; i < 64; i += 4) {
            store32_le(out + off + i, load32_le(in + off + i) ^ load32_le(block + i));
        }
        off += 64;
    }
    if (off < len) {
        chacha20_block(state, block);
        used_block = 1;
        for (size_t i = 0; i < len - off; i++) {
            out[off + i] = in[off + i] ^ block[i];
        }
    }
    if (used_block) secure_zero(block, sizeof(block));
}

typedef struct {
    uint32_t r[5];
    uint32_t h[5];
    uint32_t pad[4];
    uint8_t buf[16];
    size_t leftover;
} poly1305_ctx;

static void poly1305_init(poly1305_ctx *ctx, const uint8_t key[32]) {
    ctx->r[0] = (load32_le(&key[0])) & 0x3ffffffu;
    ctx->r[1] = (load32_le(&key[3]) >> 2) & 0x3ffff03u;
    ctx->r[2] = (load32_le(&key[6]) >> 4) & 0x3ffc0ffu;
    ctx->r[3] = (load32_le(&key[9]) >> 6) & 0x3f03fffu;
    ctx->r[4] = (load32_le(&key[12]) >> 8) & 0x00fffffu;
    ctx->h[0] = ctx->h[1] = ctx->h[2] = ctx->h[3] = ctx->h[4] = 0;
    ctx->pad[0] = load32_le(&key[16]);
    ctx->pad[1] = load32_le(&key[20]);
    ctx->pad[2] = load32_le(&key[24]);
    ctx->pad[3] = load32_le(&key[28]);
    ctx->leftover = 0;
}

static void poly1305_blocks(poly1305_ctx *ctx, const uint8_t *m, size_t bytes, int is_final_partial) {
    const uint32_t hibit = is_final_partial ? 0u : (1u << 24);
    uint32_t r0 = ctx->r[0], r1 = ctx->r[1], r2 = ctx->r[2], r3 = ctx->r[3], r4 = ctx->r[4];
    uint32_t s1 = r1 * 5u, s2 = r2 * 5u, s3 = r3 * 5u, s4 = r4 * 5u;
    uint32_t h0 = ctx->h[0], h1 = ctx->h[1], h2 = ctx->h[2], h3 = ctx->h[3], h4 = ctx->h[4];

    while (bytes >= 16) {
        h0 += (load32_le(m + 0)) & 0x3ffffffu;
        h1 += (load32_le(m + 3) >> 2) & 0x3ffffffu;
        h2 += (load32_le(m + 6) >> 4) & 0x3ffffffu;
        h3 += (load32_le(m + 9) >> 6) & 0x3ffffffu;
        h4 += (load32_le(m + 12) >> 8) | hibit;

        uint64_t d0 = (uint64_t)h0 * r0 + (uint64_t)h1 * s4 + (uint64_t)h2 * s3 + (uint64_t)h3 * s2 + (uint64_t)h4 * s1;
        uint64_t d1 = (uint64_t)h0 * r1 + (uint64_t)h1 * r0 + (uint64_t)h2 * s4 + (uint64_t)h3 * s3 + (uint64_t)h4 * s2;
        uint64_t d2 = (uint64_t)h0 * r2 + (uint64_t)h1 * r1 + (uint64_t)h2 * r0 + (uint64_t)h3 * s4 + (uint64_t)h4 * s3;
        uint64_t d3 = (uint64_t)h0 * r3 + (uint64_t)h1 * r2 + (uint64_t)h2 * r1 + (uint64_t)h3 * r0 + (uint64_t)h4 * s4;
        uint64_t d4 = (uint64_t)h0 * r4 + (uint64_t)h1 * r3 + (uint64_t)h2 * r2 + (uint64_t)h3 * r1 + (uint64_t)h4 * r0;

        uint32_t c;
        c = (uint32_t)(d0 >> 26); h0 = (uint32_t)d0 & 0x3ffffffu; d1 += c;
        c = (uint32_t)(d1 >> 26); h1 = (uint32_t)d1 & 0x3ffffffu; d2 += c;
        c = (uint32_t)(d2 >> 26); h2 = (uint32_t)d2 & 0x3ffffffu; d3 += c;
        c = (uint32_t)(d3 >> 26); h3 = (uint32_t)d3 & 0x3ffffffu; d4 += c;
        c = (uint32_t)(d4 >> 26); h4 = (uint32_t)d4 & 0x3ffffffu; h0 += c * 5u;
        c = (h0 >> 26); h0 &= 0x3ffffffu; h1 += c;

        m += 16;
        bytes -= 16;
    }

    ctx->h[0] = h0; ctx->h[1] = h1; ctx->h[2] = h2; ctx->h[3] = h3; ctx->h[4] = h4;
}

static void poly1305_update(poly1305_ctx *ctx, const uint8_t *m, size_t bytes) {
    if (ctx->leftover) {
        size_t want = 16 - ctx->leftover;
        if (want > bytes) want = bytes;
        memcpy(ctx->buf + ctx->leftover, m, want);
        bytes -= want;
        m += want;
        ctx->leftover += want;
        if (ctx->leftover < 16) return;
        poly1305_blocks(ctx, ctx->buf, 16, 0);
        ctx->leftover = 0;
    }
    if (bytes >= 16) {
        size_t want = bytes & ~((size_t)15);
        poly1305_blocks(ctx, m, want, 0);
        m += want;
        bytes -= want;
    }
    if (bytes) {
        memcpy(ctx->buf, m, bytes);
        ctx->leftover = bytes;
    }
}

static void poly1305_pad16(poly1305_ctx *ctx, size_t len) {
    static const uint8_t zeros[16] = {0};
    size_t rem = len & 15u;
    if (rem) poly1305_update(ctx, zeros, 16u - rem);
}

static void poly1305_finish(poly1305_ctx *ctx, uint8_t mac[16]) {
    if (ctx->leftover) {
        size_t i = ctx->leftover;
        ctx->buf[i++] = 1;
        while (i < 16) ctx->buf[i++] = 0;
        poly1305_blocks(ctx, ctx->buf, 16, 1);
    }

    uint32_t h0 = ctx->h[0], h1 = ctx->h[1], h2 = ctx->h[2], h3 = ctx->h[3], h4 = ctx->h[4];
    uint32_t c;
    c = h1 >> 26; h1 &= 0x3ffffffu;
    h2 += c; c = h2 >> 26; h2 &= 0x3ffffffu;
    h3 += c; c = h3 >> 26; h3 &= 0x3ffffffu;
    h4 += c; c = h4 >> 26; h4 &= 0x3ffffffu;
    h0 += c * 5u; c = h0 >> 26; h0 &= 0x3ffffffu;
    h1 += c;

    uint32_t g0 = h0 + 5u; c = g0 >> 26; g0 &= 0x3ffffffu;
    uint32_t g1 = h1 + c; c = g1 >> 26; g1 &= 0x3ffffffu;
    uint32_t g2 = h2 + c; c = g2 >> 26; g2 &= 0x3ffffffu;
    uint32_t g3 = h3 + c; c = g3 >> 26; g3 &= 0x3ffffffu;
    uint32_t g4 = h4 + c - (1u << 26);

    uint32_t mask = (g4 >> 31) - 1u;
    g0 &= mask; g1 &= mask; g2 &= mask; g3 &= mask; g4 &= mask;
    mask = ~mask;
    h0 = (h0 & mask) | g0;
    h1 = (h1 & mask) | g1;
    h2 = (h2 & mask) | g2;
    h3 = (h3 & mask) | g3;
    h4 = (h4 & mask) | g4;

    h0 = (h0) | (h1 << 26);
    h1 = (h1 >> 6) | (h2 << 20);
    h2 = (h2 >> 12) | (h3 << 14);
    h3 = (h3 >> 18) | (h4 << 8);

    uint64_t f;
    f = (uint64_t)h0 + ctx->pad[0]; h0 = (uint32_t)f;
    f = (uint64_t)h1 + ctx->pad[1] + (f >> 32); h1 = (uint32_t)f;
    f = (uint64_t)h2 + ctx->pad[2] + (f >> 32); h2 = (uint32_t)f;
    f = (uint64_t)h3 + ctx->pad[3] + (f >> 32); h3 = (uint32_t)f;

    store32_le(mac + 0, h0);
    store32_le(mac + 4, h1);
    store32_le(mac + 8, h2);
    store32_le(mac + 12, h3);
    secure_zero(ctx, sizeof(*ctx));
}

#define CHACHA_FUSE_CHUNK 2048u

int airplay_chacha20_poly1305_seal(
    const uint8_t key[32],
    const uint8_t nonce[12],
    const uint8_t *aad,
    size_t aad_len,
    const uint8_t *pt,
    size_t pt_len,
    uint8_t *out_ct_and_tag
) {
    uint32_t state[16];
    uint8_t otk[64];
    chacha20_init_state(state, key, nonce, 0u);
    chacha20_block(state, otk);
    state[12] = 1u;

    poly1305_ctx pctx;
    poly1305_init(&pctx, otk);
    if (aad_len > 0) {
        poly1305_update(&pctx, aad, aad_len);
        poly1305_pad16(&pctx, aad_len);
    }
    size_t off = 0;
    while (off < pt_len) {
        size_t chunk = pt_len - off;
        if (chunk > CHACHA_FUSE_CHUNK) chunk = CHACHA_FUSE_CHUNK;
        chacha20_xor_with_state(state, pt + off, out_ct_and_tag + off, chunk);
        poly1305_update(&pctx, out_ct_and_tag + off, chunk);
        off += chunk;
    }
    poly1305_pad16(&pctx, pt_len);
    uint8_t lens[16];
    store64_le(lens, (uint64_t)aad_len);
    store64_le(lens + 8, (uint64_t)pt_len);
    poly1305_update(&pctx, lens, 16);
    poly1305_finish(&pctx, out_ct_and_tag + pt_len);

    secure_zero(otk, sizeof(otk));
    secure_zero(state, sizeof(state));
    return 0;
}

int airplay_chacha20_poly1305_open(
    const uint8_t key[32],
    const uint8_t nonce[12],
    const uint8_t *aad,
    size_t aad_len,
    const uint8_t *ct_and_tag,
    size_t ct_and_tag_len,
    uint8_t *out_pt
) {
    if (ct_and_tag_len < 16u) return -1;
    size_t ct_len = ct_and_tag_len - 16u;
    uint32_t state[16];
    uint8_t otk[64];
    chacha20_init_state(state, key, nonce, 0u);
    chacha20_block(state, otk);
    state[12] = 1u;

    poly1305_ctx pctx;
    poly1305_init(&pctx, otk);
    if (aad_len > 0) {
        poly1305_update(&pctx, aad, aad_len);
        poly1305_pad16(&pctx, aad_len);
    }
    size_t off = 0;
    while (off < ct_len) {
        size_t chunk = ct_len - off;
        if (chunk > CHACHA_FUSE_CHUNK) chunk = CHACHA_FUSE_CHUNK;
        /* Authenticate ciphertext before decrypting so in-place (ct == out) stays exact and L1D-hot. */
        poly1305_update(&pctx, ct_and_tag + off, chunk);
        chacha20_xor_with_state(state, ct_and_tag + off, out_pt + off, chunk);
        off += chunk;
    }
    poly1305_pad16(&pctx, ct_len);
    uint8_t lens[16];
    store64_le(lens, (uint64_t)aad_len);
    store64_le(lens + 8, (uint64_t)ct_len);
    poly1305_update(&pctx, lens, 16);
    uint8_t expected[16];
    poly1305_finish(&pctx, expected);

    uint8_t diff = 0;
    const uint8_t *tag = ct_and_tag + ct_len;
    for (int i = 0; i < 16; i++) diff |= (uint8_t)(expected[i] ^ tag[i]);
    secure_zero(expected, sizeof(expected));
    secure_zero(otk, sizeof(otk));
    secure_zero(state, sizeof(state));
    if (diff != 0) {
        /* Fail closed: never leave unauthenticated plaintext in caller-visible output. */
        if (ct_len > 0 && out_pt != NULL) secure_zero(out_pt, ct_len);
        return -2;
    }
    return 0;
}

JNIEXPORT jint JNICALL Java_com_shilapi_xcertplay_airplay_NativeAirPlayChacha_nativeSeal(
    JNIEnv *env,
    jobject thiz,
    jbyteArray jkey,
    jbyteArray jnonce,
    jbyteArray jplain,
    jbyteArray jaad,
    jbyteArray jout
) {
    (void)thiz;
    if (!jkey || !jnonce || !jplain || !jaad || !jout) return -1;
    jsize key_len = (*env)->GetArrayLength(env, jkey);
    jsize nonce_len = (*env)->GetArrayLength(env, jnonce);
    jsize plain_len = (*env)->GetArrayLength(env, jplain);
    jsize aad_len = (*env)->GetArrayLength(env, jaad);
    jsize out_len = (*env)->GetArrayLength(env, jout);
    if (key_len != 32 || nonce_len != 12 || plain_len < 0 || aad_len < 0 || out_len < 16 || out_len - 16 < plain_len) {
        return -1;
    }

    uint8_t key[32];
    uint8_t nonce[12];
    (*env)->GetByteArrayRegion(env, jkey, 0, 32, (jbyte *)key);
    (*env)->GetByteArrayRegion(env, jnonce, 0, 12, (jbyte *)nonce);

    jbyte *aad = NULL;
    jbyte *plain = NULL;
    jbyte *out = NULL;
    if (aad_len > 0) {
        aad = (*env)->GetByteArrayElements(env, jaad, NULL);
        if (!aad) goto seal_oom;
    }
    if (plain_len > 0) {
        plain = (*env)->GetByteArrayElements(env, jplain, NULL);
        if (!plain) goto seal_oom;
    }
    out = (*env)->GetByteArrayElements(env, jout, NULL);
    if (!out) {
seal_oom:
        if (aad) (*env)->ReleaseByteArrayElements(env, jaad, aad, JNI_ABORT);
        if (plain) (*env)->ReleaseByteArrayElements(env, jplain, plain, JNI_ABORT);
        if (out) (*env)->ReleaseByteArrayElements(env, jout, out, JNI_ABORT);
        secure_zero(key, sizeof(key));
        secure_zero(nonce, sizeof(nonce));
        return -1;
    }

    int rc = airplay_chacha20_poly1305_seal(
        key,
        nonce,
        (const uint8_t *)aad,
        (size_t)aad_len,
        (const uint8_t *)plain,
        (size_t)plain_len,
        (uint8_t *)out
    );

    if (aad) (*env)->ReleaseByteArrayElements(env, jaad, aad, JNI_ABORT);
    if (plain) (*env)->ReleaseByteArrayElements(env, jplain, plain, JNI_ABORT);
    (*env)->ReleaseByteArrayElements(env, jout, out, rc == 0 ? 0 : JNI_ABORT);
    secure_zero(key, sizeof(key));
    secure_zero(nonce, sizeof(nonce));
    return (jint)rc;
}

JNIEXPORT jint JNICALL Java_com_shilapi_xcertplay_airplay_NativeAirPlayChacha_nativeOpen(
    JNIEnv *env,
    jobject thiz,
    jbyteArray jkey,
    jbyteArray jnonce,
    jbyteArray jct_and_tag,
    jbyteArray jaad,
    jbyteArray jout
) {
    (void)thiz;
    if (!jkey || !jnonce || !jct_and_tag || !jaad || !jout) return -1;
    jsize key_len = (*env)->GetArrayLength(env, jkey);
    jsize nonce_len = (*env)->GetArrayLength(env, jnonce);
    jsize ct_len_with_tag = (*env)->GetArrayLength(env, jct_and_tag);
    jsize aad_len = (*env)->GetArrayLength(env, jaad);
    jsize out_len = (*env)->GetArrayLength(env, jout);
    if (key_len != 32 || nonce_len != 12 || ct_len_with_tag < 16 || aad_len < 0 || out_len < ct_len_with_tag - 16) {
        return -1;
    }

    uint8_t key[32];
    uint8_t nonce[12];
    (*env)->GetByteArrayRegion(env, jkey, 0, 32, (jbyte *)key);
    (*env)->GetByteArrayRegion(env, jnonce, 0, 12, (jbyte *)nonce);

    jbyte *aad = NULL;
    jbyte *ct = NULL;
    jbyte *out = NULL;
    if (aad_len > 0) {
        aad = (*env)->GetByteArrayElements(env, jaad, NULL);
        if (!aad) goto open_oom;
    }
    ct = (*env)->GetByteArrayElements(env, jct_and_tag, NULL);
    if (!ct) goto open_oom;
    if (out_len > 0) {
        out = (*env)->GetByteArrayElements(env, jout, NULL);
        if (!out) {
open_oom:
            if (aad) (*env)->ReleaseByteArrayElements(env, jaad, aad, JNI_ABORT);
            if (ct) (*env)->ReleaseByteArrayElements(env, jct_and_tag, ct, JNI_ABORT);
            if (out) (*env)->ReleaseByteArrayElements(env, jout, out, JNI_ABORT);
            secure_zero(key, sizeof(key));
            secure_zero(nonce, sizeof(nonce));
            return -1;
        }
    }

    int rc = airplay_chacha20_poly1305_open(
        key,
        nonce,
        (const uint8_t *)aad,
        (size_t)aad_len,
        (const uint8_t *)ct,
        (size_t)ct_len_with_tag,
        (uint8_t *)out
    );

    if (aad) (*env)->ReleaseByteArrayElements(env, jaad, aad, JNI_ABORT);
    (*env)->ReleaseByteArrayElements(env, jct_and_tag, ct, JNI_ABORT);
    if (out) (*env)->ReleaseByteArrayElements(env, jout, out, rc == 0 ? 0 : JNI_ABORT);
    secure_zero(key, sizeof(key));
    secure_zero(nonce, sizeof(nonce));
    return (jint)rc;
}

#define CHACHA_STACK_FAST_CT_MAX 4096
#define CHACHA_STACK_FAST_AAD_MAX 256

JNIEXPORT jint JNICALL Java_com_shilapi_xcertplay_airplay_NativeAirPlayChacha_nativeOpenSlice(
    JNIEnv *env,
    jobject thiz,
    jbyteArray jkey,
    jbyteArray jnonce,
    jbyteArray jct_and_tag,
    jint ct_off,
    jint ct_len_with_tag,
    jbyteArray jaad,
    jint aad_off,
    jint aad_len,
    jbyteArray jout,
    jint out_off
) {
    (void)thiz;
    if (!jkey || !jnonce || !jct_and_tag || !jaad || !jout) return -1;
    jsize key_len = (*env)->GetArrayLength(env, jkey);
    jsize nonce_len = (*env)->GetArrayLength(env, jnonce);
    jsize ct_arr_len = (*env)->GetArrayLength(env, jct_and_tag);
    jsize aad_arr_len = (*env)->GetArrayLength(env, jaad);
    jsize out_arr_len = (*env)->GetArrayLength(env, jout);
    if (key_len != 32 || nonce_len != 12) return -1;
    if (ct_off < 0 || ct_len_with_tag < 16 || ct_off > ct_arr_len - ct_len_with_tag) return -1;
    if (aad_off < 0 || aad_len < 0 || aad_off > aad_arr_len - aad_len) return -1;
    jsize plain_len = ct_len_with_tag - 16;
    if (out_off < 0 || out_off > out_arr_len - plain_len) return -1;

    uint8_t key[32];
    uint8_t nonce[12];
    (*env)->GetByteArrayRegion(env, jkey, 0, 32, (jbyte *)key);
    (*env)->GetByteArrayRegion(env, jnonce, 0, 12, (jbyte *)nonce);

    if (ct_len_with_tag <= CHACHA_STACK_FAST_CT_MAX && aad_len <= CHACHA_STACK_FAST_AAD_MAX) {
        uint8_t buf[CHACHA_STACK_FAST_CT_MAX];
        uint8_t aad_buf[CHACHA_STACK_FAST_AAD_MAX];
        (*env)->GetByteArrayRegion(env, jct_and_tag, ct_off, ct_len_with_tag, (jbyte *)buf);
        if (aad_len > 0) {
            (*env)->GetByteArrayRegion(env, jaad, aad_off, aad_len, (jbyte *)aad_buf);
        }
        int rc = airplay_chacha20_poly1305_open(
            key,
            nonce,
            aad_len > 0 ? aad_buf : NULL,
            (size_t)aad_len,
            buf,
            (size_t)ct_len_with_tag,
            buf
        );
        if (rc == 0 && plain_len > 0) {
            (*env)->SetByteArrayRegion(env, jout, out_off, plain_len, (const jbyte *)buf);
            secure_zero(buf, (size_t)plain_len);
        }
        if (aad_len > 0) secure_zero(aad_buf, (size_t)aad_len);
        secure_zero(key, sizeof(key));
        secure_zero(nonce, sizeof(nonce));
        return (jint)rc;
    }

    uint8_t aad_stack[CHACHA_STACK_FAST_AAD_MAX];
    jbyte *aad_elems = NULL;
    const uint8_t *aad_ptr = NULL;
    if (aad_len > 0) {
        if (aad_len <= CHACHA_STACK_FAST_AAD_MAX) {
            (*env)->GetByteArrayRegion(env, jaad, aad_off, aad_len, (jbyte *)aad_stack);
            aad_ptr = aad_stack;
        } else {
            aad_elems = (*env)->GetByteArrayElements(env, jaad, NULL);
            if (!aad_elems) {
                secure_zero(key, sizeof(key));
                secure_zero(nonce, sizeof(nonce));
                return -1;
            }
            aad_ptr = (const uint8_t *)(aad_elems + aad_off);
        }
    }

    jbyte *ct = (*env)->GetByteArrayElements(env, jct_and_tag, NULL);
    jbyte *out = plain_len > 0 ? (*env)->GetByteArrayElements(env, jout, NULL) : NULL;
    if (!ct || (plain_len > 0 && !out)) {
        if (aad_elems) (*env)->ReleaseByteArrayElements(env, jaad, aad_elems, JNI_ABORT);
        if (ct) (*env)->ReleaseByteArrayElements(env, jct_and_tag, ct, JNI_ABORT);
        if (out) (*env)->ReleaseByteArrayElements(env, jout, out, JNI_ABORT);
        if (aad_len > 0 && aad_len <= CHACHA_STACK_FAST_AAD_MAX) secure_zero(aad_stack, (size_t)aad_len);
        secure_zero(key, sizeof(key));
        secure_zero(nonce, sizeof(nonce));
        return -1;
    }

    int rc = airplay_chacha20_poly1305_open(
        key,
        nonce,
        aad_ptr,
        (size_t)aad_len,
        (const uint8_t *)(ct + ct_off),
        (size_t)ct_len_with_tag,
        out ? (uint8_t *)(out + out_off) : NULL
    );

    if (aad_elems) (*env)->ReleaseByteArrayElements(env, jaad, aad_elems, JNI_ABORT);
    (*env)->ReleaseByteArrayElements(env, jct_and_tag, ct, JNI_ABORT);
    if (out) (*env)->ReleaseByteArrayElements(env, jout, out, rc == 0 ? 0 : JNI_ABORT);
    if (aad_len > 0 && aad_len <= CHACHA_STACK_FAST_AAD_MAX) secure_zero(aad_stack, (size_t)aad_len);
    secure_zero(key, sizeof(key));
    secure_zero(nonce, sizeof(nonce));
    return (jint)rc;
}

JNIEXPORT jint JNICALL Java_com_shilapi_xcertplay_airplay_NativeAirPlayChacha_nativeSealSlice(
    JNIEnv *env,
    jobject thiz,
    jbyteArray jkey,
    jbyteArray jnonce,
    jbyteArray jplain,
    jint plain_off,
    jint plain_len,
    jbyteArray jaad,
    jint aad_off,
    jint aad_len,
    jbyteArray jout,
    jint out_off
) {
    (void)thiz;
    if (!jkey || !jnonce || !jplain || !jaad || !jout) return -1;
    jsize key_len = (*env)->GetArrayLength(env, jkey);
    jsize nonce_len = (*env)->GetArrayLength(env, jnonce);
    jsize plain_arr_len = (*env)->GetArrayLength(env, jplain);
    jsize aad_arr_len = (*env)->GetArrayLength(env, jaad);
    jsize out_arr_len = (*env)->GetArrayLength(env, jout);
    if (key_len != 32 || nonce_len != 12) return -1;
    if (plain_off < 0 || plain_len < 0 || plain_off > plain_arr_len - plain_len) return -1;
    if (aad_off < 0 || aad_len < 0 || aad_off > aad_arr_len - aad_len) return -1;
    if (out_off < 0 || out_arr_len < 16 || plain_len > out_arr_len - 16 || out_off > out_arr_len - 16 - plain_len) {
        return -1;
    }

    jsize out_len = plain_len + 16;
    uint8_t key[32];
    uint8_t nonce[12];
    (*env)->GetByteArrayRegion(env, jkey, 0, 32, (jbyte *)key);
    (*env)->GetByteArrayRegion(env, jnonce, 0, 12, (jbyte *)nonce);

    if (out_len <= CHACHA_STACK_FAST_CT_MAX && aad_len <= CHACHA_STACK_FAST_AAD_MAX) {
        uint8_t out_buf[CHACHA_STACK_FAST_CT_MAX];
        uint8_t aad_buf[CHACHA_STACK_FAST_AAD_MAX];
        if (plain_len > 0) {
            (*env)->GetByteArrayRegion(env, jplain, plain_off, plain_len, (jbyte *)out_buf);
        }
        if (aad_len > 0) {
            (*env)->GetByteArrayRegion(env, jaad, aad_off, aad_len, (jbyte *)aad_buf);
        }
        int rc = airplay_chacha20_poly1305_seal(
            key,
            nonce,
            aad_len > 0 ? aad_buf : NULL,
            (size_t)aad_len,
            plain_len > 0 ? out_buf : NULL,
            (size_t)plain_len,
            out_buf
        );
        if (rc == 0) {
            (*env)->SetByteArrayRegion(env, jout, out_off, out_len, (const jbyte *)out_buf);
        }
        secure_zero(out_buf, (size_t)out_len);
        if (aad_len > 0) secure_zero(aad_buf, (size_t)aad_len);
        secure_zero(key, sizeof(key));
        secure_zero(nonce, sizeof(nonce));
        return (jint)rc;
    }

    uint8_t aad_stack[CHACHA_STACK_FAST_AAD_MAX];
    jbyte *aad_elems = NULL;
    uint8_t *aad_heap = NULL;
    const uint8_t *aad_ptr = NULL;
    jbyte *plain_elems = NULL;
    const uint8_t *plain_ptr = NULL;
    jbyte *out = NULL;
    int rc = -1;

    if (aad_len > 0 && aad_len <= CHACHA_STACK_FAST_AAD_MAX) {
        (*env)->GetByteArrayRegion(env, jaad, aad_off, aad_len, (jbyte *)aad_stack);
        aad_ptr = aad_stack;
    }

    out = (*env)->GetByteArrayElements(env, jout, NULL);
    if (!out) goto seal_slice_cleanup;

    if (aad_len > CHACHA_STACK_FAST_AAD_MAX) {
        if ((*env)->IsSameObject(env, jaad, jout)) {
            if (aad_off + aad_len <= out_off || out_off + out_len <= aad_off) {
                aad_ptr = (const uint8_t *)(out + aad_off);
            } else {
                aad_heap = (uint8_t *)malloc((size_t)aad_len);
                if (!aad_heap) goto seal_slice_cleanup;
                memcpy(aad_heap, out + aad_off, (size_t)aad_len);
                aad_ptr = aad_heap;
            }
        } else {
            aad_elems = (*env)->GetByteArrayElements(env, jaad, NULL);
            if (!aad_elems) goto seal_slice_cleanup;
            aad_ptr = (const uint8_t *)(aad_elems + aad_off);
        }
    }

    if (plain_len > 0) {
        if ((*env)->IsSameObject(env, jplain, jout)) {
            if (plain_off != out_off &&
                plain_off + plain_len > out_off &&
                out_off + plain_len > plain_off) {
                memmove(out + out_off, out + plain_off, (size_t)plain_len);
                plain_ptr = (const uint8_t *)(out + out_off);
            } else {
                plain_ptr = (const uint8_t *)(out + plain_off);
            }
        } else {
            plain_elems = (*env)->GetByteArrayElements(env, jplain, NULL);
            if (!plain_elems) goto seal_slice_cleanup;
            plain_ptr = (const uint8_t *)(plain_elems + plain_off);
        }
    }

    rc = airplay_chacha20_poly1305_seal(
        key,
        nonce,
        aad_ptr,
        (size_t)aad_len,
        plain_ptr,
        (size_t)plain_len,
        (uint8_t *)(out + out_off)
    );

seal_slice_cleanup:
    if (plain_elems) (*env)->ReleaseByteArrayElements(env, jplain, plain_elems, JNI_ABORT);
    if (aad_elems) (*env)->ReleaseByteArrayElements(env, jaad, aad_elems, JNI_ABORT);
    if (aad_heap) {
        secure_zero(aad_heap, (size_t)aad_len);
        free(aad_heap);
        aad_heap = NULL;
    }
    if (out) (*env)->ReleaseByteArrayElements(env, jout, out, rc == 0 ? 0 : JNI_ABORT);
    if (aad_len > 0 && aad_len <= CHACHA_STACK_FAST_AAD_MAX) secure_zero(aad_stack, (size_t)aad_len);
    secure_zero(key, sizeof(key));
    secure_zero(nonce, sizeof(nonce));
    return (jint)rc;
}
