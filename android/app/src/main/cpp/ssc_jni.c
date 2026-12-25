/* JNI bindings for the Samsung SSC encoder (upstream: WillyBilly06/samsung-ssc-encoder,
 * BSD-3-Clause; encoder sources vendored unmodified under ssc/).
 *
 * Handles are opaque longs (pointer values). All calls are synchronous; the
 * encoder instance is not thread-safe, so callers must serialise per handle.
 */
#include <jni.h>
#include <stdlib.h>
#include <string.h>
#include "ssc_encoder.h"

#define FRAME_SAMPLES SSC_ENC_FRAME_SAMPLES /* 864 stereo samples = 1728 int16 */

JNIEXPORT jlong JNICALL
Java_com_ssc_transmitter_SscEncoderNative_nativeCreate(JNIEnv *env, jclass cls, jint sampleRate) {
    (void) cls;
    ssc_encoder *enc = ssc_encoder_create((int) sampleRate);
    return (jlong) (intptr_t) enc;
}

JNIEXPORT void JNICALL
Java_com_ssc_transmitter_SscEncoderNative_nativeDestroy(JNIEnv *env, jclass cls, jlong handle) {
    (void) env; (void) cls;
    ssc_encoder *enc = (ssc_encoder *) (intptr_t) handle;
    if (enc) ssc_encoder_destroy(enc);
}

JNIEXPORT void JNICALL
Java_com_ssc_transmitter_SscEncoderNative_nativeReset(JNIEnv *env, jclass cls, jlong handle) {
    (void) env; (void) cls;
    ssc_encoder *enc = (ssc_encoder *) (intptr_t) handle;
    if (enc) ssc_encoder_reset(enc);
}

JNIEXPORT jint JNICALL
Java_com_ssc_transmitter_SscEncoderNative_nativeFrameBytes(JNIEnv *env, jclass cls,
                                                           jint sampleRate, jint bitrate) {
    (void) env; (void) cls;
    return (jint) ssc_encoder_frame_bytes((int) sampleRate, (int) bitrate);
}

JNIEXPORT jint JNICALL
Java_com_ssc_transmitter_SscEncoderNative_nativeBitrate(JNIEnv *env, jclass cls, jint bitrateOrCode) {
    (void) env; (void) cls;
    return (jint) ssc_encoder_bitrate((int) bitrateOrCode);
}

/* Encode one frame: pcm = 1728 interleaved int16 (L R L R ...), out = frame buffer.
 * Returns bytes written, or a negative SSC_ENC_ERR_* code. */
JNIEXPORT jint JNICALL
Java_com_ssc_transmitter_SscEncoderNative_nativeEncode(JNIEnv *env, jclass cls, jlong handle,
                                                       jshortArray pcm, jint pcmOffset,
                                                       jint bitrate, jint flags,
                                                       jbyteArray out, jint outOffset) {
    (void) cls;
    ssc_encoder *enc = (ssc_encoder *) (intptr_t) handle;
    if (!enc) return SSC_ENC_ERR_ARG;
    if (pcm == NULL || out == NULL || pcmOffset < 0 || outOffset < 0) return SSC_ENC_ERR_ARG;
    jint n = (*env)->GetArrayLength(env, pcm);
    jint outLen = (*env)->GetArrayLength(env, out);
    if (pcmOffset > n - FRAME_SAMPLES * 2 || outOffset > outLen) return SSC_ENC_ERR_ARG;
    jshort *pcmPtr = (*env)->GetShortArrayElements(env, pcm, NULL);
    if (!pcmPtr) return SSC_ENC_ERR_INTERNAL;
    uint8_t buf[SSC_ENC_MAX_FRAME_BYTES];
    int written = ssc_encode(enc, (const int16_t *) &pcmPtr[pcmOffset], (int) bitrate,
                             (unsigned) flags, buf, (int) sizeof(buf));
    (*env)->ReleaseShortArrayElements(env, pcm, pcmPtr, JNI_ABORT);
    if (written < 0) return (jint) written;
    if (written > outLen - outOffset) return SSC_ENC_ERR_BUFFER;
    (*env)->SetByteArrayRegion(env, out, outOffset, written, (const jbyte *) buf);
    return (jint) written;
}

/* Encode one frame from normalized interleaved float PCM [-1, 1). */
JNIEXPORT jint JNICALL
Java_com_ssc_transmitter_SscEncoderNative_nativeEncodeFloat(JNIEnv *env, jclass cls, jlong handle,
                                                            jfloatArray pcm, jint pcmOffset,
                                                            jint bitrate, jint flags,
                                                            jbyteArray out, jint outOffset) {
    (void) cls;
    ssc_encoder *enc = (ssc_encoder *) (intptr_t) handle;
    if (!enc) return SSC_ENC_ERR_ARG;
    if (pcm == NULL || out == NULL || pcmOffset < 0 || outOffset < 0) return SSC_ENC_ERR_ARG;
    jint n = (*env)->GetArrayLength(env, pcm);
    jint outLen = (*env)->GetArrayLength(env, out);
    if (pcmOffset > n - FRAME_SAMPLES * 2 || outOffset > outLen) return SSC_ENC_ERR_ARG;
    jfloat *pcmPtr = (*env)->GetFloatArrayElements(env, pcm, NULL);
    if (!pcmPtr) return SSC_ENC_ERR_INTERNAL;
    uint8_t buf[SSC_ENC_MAX_FRAME_BYTES];
    int written = ssc_encode_float(enc, (const float *) &pcmPtr[pcmOffset], (int) bitrate,
                                   (unsigned) flags, buf, (int) sizeof(buf));
    (*env)->ReleaseFloatArrayElements(env, pcm, pcmPtr, JNI_ABORT);
    if (written < 0) return (jint) written;
    if (written > outLen - outOffset) return SSC_ENC_ERR_BUFFER;
    (*env)->SetByteArrayRegion(env, out, outOffset, written, (const jbyte *) buf);
    return (jint) written;
}

/* Encode one frame of right-justified signed integer PCM (16..32 significant bits). */
JNIEXPORT jint JNICALL
Java_com_ssc_transmitter_SscEncoderNative_nativeEncodeS32(JNIEnv *env, jclass cls, jlong handle,
                                                          jintArray pcm, jint pcmOffset,
                                                          jint bitsPerSample, jint bitrate, jint flags,
                                                          jbyteArray out, jint outOffset) {
    (void) cls;
    ssc_encoder *enc = (ssc_encoder *) (intptr_t) handle;
    if (!enc || !pcm || !out || pcmOffset < 0 || outOffset < 0 || bitsPerSample < 16 || bitsPerSample > 32)
        return SSC_ENC_ERR_ARG;
    jint n = (*env)->GetArrayLength(env, pcm);
    jint outLen = (*env)->GetArrayLength(env, out);
    if (pcmOffset > n - FRAME_SAMPLES * 2 || outOffset > outLen) return SSC_ENC_ERR_ARG;
    jint *pcmPtr = (*env)->GetIntArrayElements(env, pcm, NULL);
    if (!pcmPtr) return SSC_ENC_ERR_INTERNAL;
    uint8_t buf[SSC_ENC_MAX_FRAME_BYTES];
    int written = ssc_encode_s32(enc, (const int32_t *) &pcmPtr[pcmOffset], bitsPerSample,
                                 (int) bitrate, (unsigned) flags, buf, (int) sizeof(buf));
    (*env)->ReleaseIntArrayElements(env, pcm, pcmPtr, JNI_ABORT);
    if (written < 0) return (jint) written;
    if (written > outLen - outOffset) return SSC_ENC_ERR_BUFFER;
    (*env)->SetByteArrayRegion(env, out, outOffset, written, (const jbyte *) buf);
    return (jint) written;
}

/* Stateful stereo SoXR streaming resampler. SoXR is dynamically linked under
 * its LGPL-2.1-or-later terms. Handles are opaque soxr_t pointers. */
#include <stdint.h>
#include <math.h>
#include "soxr.h"

JNIEXPORT jlong JNICALL
Java_com_ssc_transmitter_SoXRNative_nativeCreate(JNIEnv *env, jobject thiz,
                                                  jint inputRate, jint outputRate) {
    (void) env; (void) thiz;
    if (inputRate <= 0 || outputRate <= 0) return 0;
    soxr_error_t error = NULL;
    soxr_io_spec_t io = soxr_io_spec(SOXR_FLOAT32_I, SOXR_FLOAT32_I);
    /* VHQ + steep rolloff: prioritise stop-band rejection and passband
       accuracy over minimum latency. One thread keeps scheduling predictable. */
    soxr_quality_spec_t quality = soxr_quality_spec(SOXR_VHQ | SOXR_STEEP_FILTER, 0);
    soxr_runtime_spec_t runtime = soxr_runtime_spec(1);
    soxr_t resampler = soxr_create((double) inputRate, (double) outputRate, 2,
                                   &error, &io, &quality, &runtime);
    if (error || !resampler) return 0;
    return (jlong) (intptr_t) resampler;
}

JNIEXPORT void JNICALL
Java_com_ssc_transmitter_SoXRNative_nativeDestroy(JNIEnv *env, jobject thiz, jlong handle) {
    (void) env; (void) thiz;
    soxr_t resampler = (soxr_t) (intptr_t) handle;
    if (resampler) soxr_delete(resampler);
}

JNIEXPORT void JNICALL
Java_com_ssc_transmitter_SoXRNative_nativeClear(JNIEnv *env, jobject thiz, jlong handle) {
    (void) env; (void) thiz;
    soxr_t resampler = (soxr_t) (intptr_t) handle;
    if (resampler) (void) soxr_clear(resampler);
}

static jfloatArray soxr_process_array(JNIEnv *env, soxr_t resampler,
                                      const jfloat *input, size_t inputFrames,
                                      int flush) {
    if (!resampler) return NULL;
    size_t capacityFrames = flush ? 8192u :
        (size_t) ceil((double) inputFrames * 2.1) + 8192u;
    if (capacityFrames < 8192u) capacityFrames = 8192u;
    float *output = (float *) malloc(capacityFrames * 2u * sizeof(float));
    if (!output) return NULL;
    size_t consumed = 0, produced = 0;
    int iterations = 0;
    do {
        size_t idone = 0, odone = 0;
        size_t remaining = inputFrames - consumed;
        const float *in = flush ? NULL : (input ? input + consumed * 2u : NULL);
        size_t outRoom = capacityFrames - produced;
        if (outRoom < 1024u) {
            size_t nextCapacity = capacityFrames * 2u;
            float *grown = (float *) realloc(output, nextCapacity * 2u * sizeof(float));
            if (!grown) { free(output); return NULL; }
            output = grown;
            capacityFrames = nextCapacity;
            outRoom = capacityFrames - produced;
        }
        soxr_error_t error = soxr_process(resampler, in, flush ? 0u : remaining,
                                           &idone, output + produced * 2u,
                                           outRoom, &odone);
        if (error) { free(output); return NULL; }
        consumed += idone;
        produced += odone;
        iterations++;
        if (flush) {
            if (odone == 0) break;
        } else if (consumed >= inputFrames) {
            break;
        } else if (idone == 0 && odone == 0) {
            free(output);
            return NULL;
        }
    } while (iterations < 128);
    if (iterations >= 128) { free(output); return NULL; }
    if (produced > (size_t) INT32_MAX / 2u) { free(output); return NULL; }
    jfloatArray result = (*env)->NewFloatArray(env, (jsize) (produced * 2u));
    if (result && produced)
        (*env)->SetFloatArrayRegion(env, result, 0, (jsize) (produced * 2u), output);
    free(output);
    return result;
}

JNIEXPORT jfloatArray JNICALL
Java_com_ssc_transmitter_SoXRNative_nativeProcess(JNIEnv *env, jobject thiz,
                                                   jlong handle, jfloatArray pcm) {
    (void) thiz;
    soxr_t resampler = (soxr_t) (intptr_t) handle;
    if (!resampler || !pcm) return NULL;
    jsize length = (*env)->GetArrayLength(env, pcm);
    if (length <= 0 || (length & 1)) return (*env)->NewFloatArray(env, 0);
    jfloat *input = (*env)->GetFloatArrayElements(env, pcm, NULL);
    if (!input) return NULL;
    jfloatArray result = soxr_process_array(env, resampler, input,
                                             (size_t) length / 2u, 0);
    (*env)->ReleaseFloatArrayElements(env, pcm, input, JNI_ABORT);
    return result;
}

JNIEXPORT jfloatArray JNICALL
Java_com_ssc_transmitter_SoXRNative_nativeFlush(JNIEnv *env, jobject thiz, jlong handle) {
    (void) thiz;
    return soxr_process_array(env, (soxr_t) (intptr_t) handle, NULL, 0, 1);
}
