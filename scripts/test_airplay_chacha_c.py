"""Compile-and-UBSan host tests for shared/src/main/jni/airplay_chacha_jni.c."""
from __future__ import annotations

import pathlib
import shutil
import subprocess
import tempfile
import unittest

REPO_ROOT = pathlib.Path(__file__).resolve().parents[1]
JNI_C = REPO_ROOT / "shared" / "src" / "main" / "jni" / "airplay_chacha_jni.c"

JNI_STUB_H = r"""#ifndef _JNI_STUB_H
#define _JNI_STUB_H
#include <stdint.h>
#include <stddef.h>

typedef int32_t jint;
typedef int32_t jsize;
typedef int8_t jbyte;
typedef uint8_t jboolean;
typedef void *jobject;

typedef struct {
    jbyte *data;
    jsize len;
} StubByteArray;

typedef StubByteArray *jbyteArray;

#define JNIEXPORT
#define JNICALL
#define JNI_ABORT 2

struct JNINativeInterface_;
typedef const struct JNINativeInterface_ *JNIEnv;

struct JNINativeInterface_ {
    jsize (*GetArrayLength)(JNIEnv *env, jbyteArray array);
    void (*GetByteArrayRegion)(JNIEnv *env, jbyteArray array, jsize start, jsize len, jbyte *buf);
    void (*SetByteArrayRegion)(JNIEnv *env, jbyteArray array, jsize start, jsize len, const jbyte *buf);
    jbyte *(*GetByteArrayElements)(JNIEnv *env, jbyteArray array, jboolean *isCopy);
    void (*ReleaseByteArrayElements)(JNIEnv *env, jbyteArray array, jbyte *elems, jint mode);
    jboolean (*IsSameObject)(JNIEnv *env, jobject ref1, jobject ref2);
};

#endif
"""

HARNESS_C = r"""#include <jni.h>
#include <assert.h>
#include <limits.h>
#include <stdio.h>
#include <string.h>

JNIEXPORT jint JNICALL Java_com_shilapi_xcertplay_airplay_NativeAirPlayChacha_nativeSeal(
    JNIEnv *env, jobject thiz, jbyteArray jkey, jbyteArray jnonce,
    jbyteArray jplain, jbyteArray jaad, jbyteArray jout);
JNIEXPORT jint JNICALL Java_com_shilapi_xcertplay_airplay_NativeAirPlayChacha_nativeOpen(
    JNIEnv *env, jobject thiz, jbyteArray jkey, jbyteArray jnonce,
    jbyteArray jct_and_tag, jbyteArray jaad, jbyteArray jout);
JNIEXPORT jint JNICALL Java_com_shilapi_xcertplay_airplay_NativeAirPlayChacha_nativeOpenSlice(
    JNIEnv *env, jobject thiz, jbyteArray jkey, jbyteArray jnonce,
    jbyteArray jct_and_tag, jint ct_off, jint ct_len_with_tag,
    jbyteArray jaad, jint aad_off, jint aad_len,
    jbyteArray jout, jint out_off);
JNIEXPORT jint JNICALL Java_com_shilapi_xcertplay_airplay_NativeAirPlayChacha_nativeSealSlice(
    JNIEnv *env, jobject thiz, jbyteArray jkey, jbyteArray jnonce,
    jbyteArray jplain, jint plain_off, jint plain_len,
    jbyteArray jaad, jint aad_off, jint aad_len,
    jbyteArray jout, jint out_off);

static jsize stub_len(JNIEnv *env, jbyteArray arr) {
    (void)env;
    return arr->len;
}
static void stub_get_region(JNIEnv *env, jbyteArray arr, jsize start, jsize len, jbyte *buf) {
    (void)env;
    memcpy(buf, arr->data + start, (size_t)len);
}
static void stub_set_region(JNIEnv *env, jbyteArray arr, jsize start, jsize len, const jbyte *buf) {
    (void)env;
    memcpy(arr->data + start, buf, (size_t)len);
}
static jbyte *stub_get_elems(JNIEnv *env, jbyteArray arr, jboolean *isCopy) {
    (void)env;
    if (isCopy) *isCopy = 0;
    return arr->data;
}
static void stub_rel_elems(JNIEnv *env, jbyteArray arr, jbyte *elems, jint mode) {
    (void)env; (void)arr; (void)elems; (void)mode;
}
static jboolean stub_is_same_object(JNIEnv *env, jobject ref1, jobject ref2) {
    (void)env;
    return (jboolean)(ref1 == ref2);
}

int main(void) {
    struct JNINativeInterface_ iface = {
        stub_len, stub_get_region, stub_set_region, stub_get_elems, stub_rel_elems,
        stub_is_same_object
    };
    JNIEnv env = &iface;

    uint8_t key[32];
    uint8_t nonce[12];
    uint8_t aad[8] = {1, 2, 3, 4, 5, 6, 7, 8};
    uint8_t plain[16] = "hello-airplay!!";
    uint8_t sealed[32];
    uint8_t opened[16];
    memset(key, 0x42, sizeof(key));
    memset(nonce, 0x11, sizeof(nonce));

    StubByteArray jkey = {(jbyte *)key, 32};
    StubByteArray jnonce = {(jbyte *)nonce, 12};
    StubByteArray jaad = {(jbyte *)aad, 8};
    StubByteArray jplain = {(jbyte *)plain, 16};
    StubByteArray jsealed = {(jbyte *)sealed, 32};
    StubByteArray jopened = {(jbyte *)opened, 16};

    assert(Java_com_shilapi_xcertplay_airplay_NativeAirPlayChacha_nativeSeal(
        &env, NULL, &jkey, &jnonce, &jplain, &jaad, &jsealed) == 0);
    assert(Java_com_shilapi_xcertplay_airplay_NativeAirPlayChacha_nativeOpen(
        &env, NULL, &jkey, &jnonce, &jsealed, &jaad, &jopened) == 0);
    assert(memcmp(plain, opened, 16) == 0);

    /* Official RFC 8439 Section 2.8.2 AEAD test vector. */
    static const uint8_t rfc_key[32] = {
        0x80,0x81,0x82,0x83,0x84,0x85,0x86,0x87,0x88,0x89,0x8a,0x8b,0x8c,0x8d,0x8e,0x8f,
        0x90,0x91,0x92,0x93,0x94,0x95,0x96,0x97,0x98,0x99,0x9a,0x9b,0x9c,0x9d,0x9e,0x9f
    };
    static const uint8_t rfc_nonce[12] = {
        0x07,0x00,0x00,0x00,0x40,0x41,0x42,0x43,0x44,0x45,0x46,0x47
    };
    static const uint8_t rfc_aad[12] = {
        0x50,0x51,0x52,0x53,0xc0,0xc1,0xc2,0xc3,0xc4,0xc5,0xc6,0xc7
    };
    static const char rfc_pt[] =
        "Ladies and Gentlemen of the class of '99: If I could offer you only one tip for the future, sunscreen would be it.";
    static const uint8_t rfc_expected_tag[16] = {
        0x1a,0xe1,0x0b,0x59,0x4f,0x09,0xe2,0x6a,0x7e,0x90,0x2e,0xcb,0xd0,0x60,0x06,0x91
    };
    uint8_t rfc_sealed[sizeof(rfc_pt) - 1 + 16];
    uint8_t rfc_opened[sizeof(rfc_pt) - 1];
    StubByteArray j_rk = {(jbyte *)rfc_key, 32};
    StubByteArray j_rn = {(jbyte *)rfc_nonce, 12};
    StubByteArray j_ra = {(jbyte *)rfc_aad, 12};
    StubByteArray j_rp = {(jbyte *)rfc_pt, (jsize)(sizeof(rfc_pt) - 1)};
    StubByteArray j_rs = {(jbyte *)rfc_sealed, (jsize)sizeof(rfc_sealed)};
    StubByteArray j_ro = {(jbyte *)rfc_opened, (jsize)sizeof(rfc_opened)};
    assert(Java_com_shilapi_xcertplay_airplay_NativeAirPlayChacha_nativeSeal(
        &env, NULL, &j_rk, &j_rn, &j_rp, &j_ra, &j_rs) == 0);
    assert(memcmp(rfc_sealed + sizeof(rfc_pt) - 1, rfc_expected_tag, 16) == 0);
    assert(Java_com_shilapi_xcertplay_airplay_NativeAirPlayChacha_nativeOpenSlice(
        &env, NULL, &j_rk, &j_rn, &j_rs, 0, (jint)sizeof(rfc_sealed),
        &j_ra, 0, 12, &j_ro, 0) == 0);
    assert(memcmp(rfc_pt, rfc_opened, sizeof(rfc_pt) - 1) == 0);

    /* Multi-size round-trip across NEON 4-block (256 B), fused chunk (2048 B), stack (4096 B), and scalar (64 B) boundaries. */
    static const size_t sizes[] = {
        0, 1, 63, 64, 65, 255, 256, 257, 512, 1024,
        2047, 2048, 2049, 4095, 4096, 4097, 8192, 65537
    };
    static uint8_t big_plain[65537];
    static uint8_t big_sealed[65537 + 16 + 32];
    static uint8_t big_aad[300];
    static uint8_t big_out[65537 + 32];
    for (size_t i = 0; i < sizeof(big_plain); i++) big_plain[i] = (uint8_t)(i * 31u + 7u);
    for (size_t i = 0; i < sizeof(big_aad); i++) big_aad[i] = (uint8_t)(i ^ 0x5au);

    for (size_t si = 0; si < sizeof(sizes) / sizeof(sizes[0]); si++) {
        size_t sz = sizes[si];
        StubByteArray j_bp = {(jbyte *)big_plain, (jsize)sz};
        StubByteArray j_bs_plain = {(jbyte *)(big_sealed + 12), (jsize)(sz + 16)};
        StubByteArray j_ba_plain = {(jbyte *)(big_aad + 5), 12};
        assert(Java_com_shilapi_xcertplay_airplay_NativeAirPlayChacha_nativeSeal(
            &env, NULL, &jkey, &jnonce, &j_bp, &j_ba_plain, &j_bs_plain) == 0);

        /* Non-zero offsets via nativeOpenSlice (covers both stack <=4096 and large >4096 paths). */
        memset(big_out, 0xaa, sizeof(big_out));
        StubByteArray j_bs = {(jbyte *)big_sealed, (jsize)sizeof(big_sealed)};
        StubByteArray j_ba = {(jbyte *)big_aad, (jsize)sizeof(big_aad)};
        StubByteArray j_bo = {(jbyte *)big_out, (jsize)sizeof(big_out)};
        assert(Java_com_shilapi_xcertplay_airplay_NativeAirPlayChacha_nativeOpenSlice(
            &env, NULL, &jkey, &jnonce,
            &j_bs, 12, (jint)(sz + 16),
            &j_ba, 5, 12,
            &j_bo, 12) == 0);
        if (sz > 0) assert(memcmp(big_plain, big_out + 12, sz) == 0);

        /* Tampered tag on slice must fail with -2 and never leak unauthenticated plaintext. */
        big_sealed[12 + sz + 15] ^= 0x01;
        memset(big_out, 0x55, sizeof(big_out));
        assert(Java_com_shilapi_xcertplay_airplay_NativeAirPlayChacha_nativeOpenSlice(
            &env, NULL, &jkey, &jnonce,
            &j_bs, 12, (jint)(sz + 16),
            &j_ba, 5, 12,
            &j_bo, 12) == -2);
        if (sz + 16 <= 4096 && sz > 0) {
            for (size_t k = 0; k < sz; k++) assert(big_out[12 + k] == 0x55);
        } else if (sz > 0) {
            for (size_t k = 0; k < sz; k++) assert(big_out[12 + k] == 0x00);
        }
    }

    /* In-place seal and open (input == output) across fused chunk boundary must stay exact. */
    static uint8_t inplace_buf[5000 + 16];
    static uint8_t inplace_expected[5000 + 16];
    for (size_t i = 0; i < 5000; i++) {
        inplace_buf[i] = (uint8_t)(i * 17u + 3u);
        big_plain[i] = inplace_buf[i];
    }
    StubByteArray j_ip_plain = {(jbyte *)inplace_buf, 5000};
    StubByteArray j_ip_full = {(jbyte *)inplace_buf, 5000 + 16};
    StubByteArray j_ref_plain = {(jbyte *)big_plain, 5000};
    StubByteArray j_ref_sealed = {(jbyte *)inplace_expected, 5000 + 16};
    assert(Java_com_shilapi_xcertplay_airplay_NativeAirPlayChacha_nativeSeal(
        &env, NULL, &jkey, &jnonce, &j_ref_plain, &jaad, &j_ref_sealed) == 0);
    assert(Java_com_shilapi_xcertplay_airplay_NativeAirPlayChacha_nativeSeal(
        &env, NULL, &jkey, &jnonce, &j_ip_plain, &jaad, &j_ip_full) == 0);
    assert(memcmp(inplace_buf, inplace_expected, 5000 + 16) == 0);
    assert(Java_com_shilapi_xcertplay_airplay_NativeAirPlayChacha_nativeOpen(
        &env, NULL, &jkey, &jnonce, &j_ip_full, &jaad, &j_ip_plain) == 0);
    assert(memcmp(inplace_buf, big_plain, 5000) == 0);

    /* nativeSealSlice (from ticket #04) small (<= 4096 B) and large (> 4096 B) aliased slices. */
    static uint8_t slice_buf[16 + 5000 + 32];
    static uint8_t slice_out[16 + 5000 + 32];
    static uint8_t slice_ref[5000 + 16];
    static uint8_t slice_opened[5000];
    for (size_t i = 0; i < 5000; i++) big_plain[i] = (uint8_t)(i * 29u + 11u);
    /* Small slice (300 B plain, non-zero offsets). */
    memset(slice_buf, 0x33, sizeof(slice_buf));
    memset(slice_out, 0x44, sizeof(slice_out));
    memcpy(slice_buf + 8, big_plain, 300);
    StubByteArray j_sbuf = {(jbyte *)slice_buf, (jsize)sizeof(slice_buf)};
    StubByteArray j_sout = {(jbyte *)slice_out, (jsize)sizeof(slice_out)};
    StubByteArray j_sref = {(jbyte *)slice_ref, 300 + 16};
    StubByteArray j_sp300 = {(jbyte *)big_plain, 300};
    StubByteArray j_sopen = {(jbyte *)slice_opened, (jsize)sizeof(slice_opened)};
    assert(Java_com_shilapi_xcertplay_airplay_NativeAirPlayChacha_nativeSeal(
        &env, NULL, &jkey, &jnonce, &j_sp300, &jaad, &j_sref) == 0);
    assert(Java_com_shilapi_xcertplay_airplay_NativeAirPlayChacha_nativeSealSlice(
        &env, NULL, &jkey, &jnonce, &j_sbuf, 8, 300, &jaad, 0, 8, &j_sout, 12) == 0);
    assert(memcmp(slice_out + 12, slice_ref, 300 + 16) == 0);
    assert(Java_com_shilapi_xcertplay_airplay_NativeAirPlayChacha_nativeOpenSlice(
        &env, NULL, &jkey, &jnonce, &j_sout, 12, 300 + 16, &jaad, 0, 8, &j_sopen, 0) == 0);
    assert(memcmp(slice_opened, big_plain, 300) == 0);
    /* Large aliased slice (5000 B plain, jplain == jout, overlapping shifted offset). */
    memcpy(slice_buf + 12, big_plain, 5000);
    StubByteArray j_sp5000 = {(jbyte *)big_plain, 5000};
    StubByteArray j_sref5000 = {(jbyte *)slice_ref, 5000 + 16};
    assert(Java_com_shilapi_xcertplay_airplay_NativeAirPlayChacha_nativeSeal(
        &env, NULL, &jkey, &jnonce, &j_sp5000, &jaad, &j_sref5000) == 0);
    assert(Java_com_shilapi_xcertplay_airplay_NativeAirPlayChacha_nativeSealSlice(
        &env, NULL, &jkey, &jnonce, &j_sbuf, 12, 5000, &jaad, 0, 8, &j_sbuf, 4) == 0);
    assert(memcmp(slice_buf + 4, slice_ref, 5000 + 16) == 0);
    memset(slice_opened, 0, sizeof(slice_opened));
    assert(Java_com_shilapi_xcertplay_airplay_NativeAirPlayChacha_nativeOpenSlice(
        &env, NULL, &jkey, &jnonce, &j_sbuf, 4, 5000 + 16, &jaad, 0, 8, &j_sopen, 0) == 0);
    assert(memcmp(slice_opened, big_plain, 5000) == 0);

    /* Out-of-bounds / overflow slice arguments must return -1 safely. */
    StubByteArray j_bs = {(jbyte *)big_sealed, 128};
    StubByteArray j_ba = {(jbyte *)big_aad, 32};
    StubByteArray j_bo = {(jbyte *)big_out, 128};
    assert(Java_com_shilapi_xcertplay_airplay_NativeAirPlayChacha_nativeOpenSlice(
        &env, NULL, &jkey, &jnonce, &j_bs, -1, 32, &j_ba, 0, 8, &j_bo, 0) == -1);
    assert(Java_com_shilapi_xcertplay_airplay_NativeAirPlayChacha_nativeOpenSlice(
        &env, NULL, &jkey, &jnonce, &j_bs, 100, 32, &j_ba, 0, 8, &j_bo, 0) == -1);
    assert(Java_com_shilapi_xcertplay_airplay_NativeAirPlayChacha_nativeOpenSlice(
        &env, NULL, &jkey, &jnonce, &j_bs, 0, 32, &j_ba, 0, 8, &j_bo, 120) == -1);
    assert(Java_com_shilapi_xcertplay_airplay_NativeAirPlayChacha_nativeOpenSlice(
        &env, NULL, &jkey, &jnonce, &j_bs, 0, INT32_MAX, &j_ba, 0, 8, &j_bo, 0) == -1);

    /* Tampered ciphertext/tag must fail cleanly. */
    sealed[31] ^= 0x01;
    assert(Java_com_shilapi_xcertplay_airplay_NativeAirPlayChacha_nativeOpen(
        &env, NULL, &jkey, &jnonce, &jsealed, &jaad, &jopened) != 0);

    /* Near-INT_MAX plain_len must fail length check without signed integer overflow. */
    StubByteArray huge_plain = {(jbyte *)plain, INT32_MAX - 10};
    StubByteArray small_out = {(jbyte *)sealed, 32};
    assert(Java_com_shilapi_xcertplay_airplay_NativeAirPlayChacha_nativeSeal(
        &env, NULL, &jkey, &jnonce, &huge_plain, &jaad, &small_out) == -1);

    return 0;
}
"""


class AirPlayChachaCTest(unittest.TestCase):
    def test_host_compile_ubsan_asan(self) -> None:
        cc = shutil.which("clang") or shutil.which("cc")
        if cc is None:
            self.skipTest("no host C compiler available")
        with tempfile.TemporaryDirectory() as tmp:
            tdir = pathlib.Path(tmp)
            (tdir / "jni.h").write_text(JNI_STUB_H, encoding="utf-8")
            harness = tdir / "harness.c"
            harness.write_text(HARNESS_C, encoding="utf-8")
            binary = tdir / "chacha_test"
            cmd = [
                cc,
                "-std=c99",
                "-O2",
                "-Wall",
                "-Wextra",
                "-Werror",
                "-fsanitize=undefined,address",
                "-fno-sanitize-recover=all",
                f"-I{tdir}",
                str(JNI_C),
                str(harness),
                "-o",
                str(binary),
            ]
            subprocess.run(cmd, check=True)
            subprocess.run([str(binary)], check=True)


if __name__ == "__main__":
    unittest.main()
