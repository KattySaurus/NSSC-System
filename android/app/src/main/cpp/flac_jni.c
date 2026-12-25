#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <FLAC/stream_decoder.h>

typedef struct {
    JNIEnv *env; jobject input; jobject sink; jmethodID input_read; jmethodID sink_pcm;
    jbyteArray read_buffer; jlong skip_frames; int errors; int callback_failed;
} flac_context;

static FLAC__StreamDecoderReadStatus flac_read(const FLAC__StreamDecoder *decoder,
        FLAC__byte buffer[], size_t *bytes, void *client_data) {
    (void) decoder;
    flac_context *ctx = (flac_context *) client_data;
    if (*bytes == 0) return FLAC__STREAM_DECODER_READ_STATUS_ABORT;
    jsize capacity = *bytes > 16384u ? 16384 : (jsize) *bytes;
    jint count = (*ctx->env)->CallIntMethod(ctx->env, ctx->input, ctx->input_read,
                                            ctx->read_buffer, 0, capacity);
    if ((*ctx->env)->ExceptionCheck(ctx->env)) {
        ctx->callback_failed = 1;
        return FLAC__STREAM_DECODER_READ_STATUS_ABORT;
    }
    if (count < 0) { *bytes = 0; return FLAC__STREAM_DECODER_READ_STATUS_END_OF_STREAM; }
    if (count == 0) { *bytes = 0; return FLAC__STREAM_DECODER_READ_STATUS_ABORT; }
    (*ctx->env)->GetByteArrayRegion(ctx->env, ctx->read_buffer, 0, count, (jbyte *) buffer);
    if ((*ctx->env)->ExceptionCheck(ctx->env)) {
        ctx->callback_failed = 1;
        return FLAC__STREAM_DECODER_READ_STATUS_ABORT;
    }
    *bytes = (size_t) count;
    return FLAC__STREAM_DECODER_READ_STATUS_CONTINUE;
}

static FLAC__StreamDecoderWriteStatus flac_write(const FLAC__StreamDecoder *decoder,
        const FLAC__Frame *frame, const FLAC__int32 * const buffer[], void *client_data) {
    (void) decoder;
    flac_context *ctx = (flac_context *) client_data;
    const uint32_t channels = frame->header.channels, blocksize = frame->header.blocksize;
    const uint32_t rate = frame->header.sample_rate, bits = frame->header.bits_per_sample;
    if (!channels || channels > 8 || !blocksize || !rate || bits < 4 || bits > 32) {
        ctx->callback_failed = 1;
        return FLAC__STREAM_DECODER_WRITE_STATUS_ABORT;
    }
    uint32_t skip = 0;
    if (ctx->skip_frames > 0) {
        skip = ctx->skip_frames > (jlong) blocksize ? blocksize : (uint32_t) ctx->skip_frames;
        ctx->skip_frames -= skip;
    }
    uint32_t frames = blocksize - skip;
    if (!frames) return FLAC__STREAM_DECODER_WRITE_STATUS_CONTINUE;
    if ((uint64_t) frames * channels > (uint64_t) INT32_MAX) {
        ctx->callback_failed = 1;
        return FLAC__STREAM_DECODER_WRITE_STATUS_ABORT;
    }
    jsize count = (jsize) (frames * channels);
    jintArray samples = (*ctx->env)->NewIntArray(ctx->env, count);
    if (!samples) { ctx->callback_failed = 1; return FLAC__STREAM_DECODER_WRITE_STATUS_ABORT; }
    jint *interleaved = (jint *) malloc((size_t) count * sizeof(jint));
    if (!interleaved) {
        (*ctx->env)->DeleteLocalRef(ctx->env, samples);
        ctx->callback_failed = 1;
        return FLAC__STREAM_DECODER_WRITE_STATUS_ABORT;
    }
    for (uint32_t i = 0; i < frames; i++)
        for (uint32_t ch = 0; ch < channels; ch++)
            interleaved[(size_t) i * channels + ch] = (jint) buffer[ch][i + skip];
    (*ctx->env)->SetIntArrayRegion(ctx->env, samples, 0, count, interleaved);
    free(interleaved);
    if (!(*ctx->env)->ExceptionCheck(ctx->env))
        (*ctx->env)->CallVoidMethod(ctx->env, ctx->sink, ctx->sink_pcm,
            (jint) rate, (jint) channels, (jint) bits, samples, (jint) frames);
    (*ctx->env)->DeleteLocalRef(ctx->env, samples);
    if ((*ctx->env)->ExceptionCheck(ctx->env)) {
        ctx->callback_failed = 1;
        return FLAC__STREAM_DECODER_WRITE_STATUS_ABORT;
    }
    return FLAC__STREAM_DECODER_WRITE_STATUS_CONTINUE;
}

static void flac_metadata(const FLAC__StreamDecoder *decoder,
        const FLAC__StreamMetadata *metadata, void *client_data) {
    (void) decoder; (void) metadata; (void) client_data;
}
static void flac_error(const FLAC__StreamDecoder *decoder,
        FLAC__StreamDecoderErrorStatus status, void *client_data) {
    (void) decoder; (void) status;
    ((flac_context *) client_data)->errors++;
}

JNIEXPORT jint JNICALL Java_com_ssc_transmitter_FlacNative_decode(
        JNIEnv *env, jclass clazz, jobject input, jobject sink, jlong skip_frames) {
    (void) clazz;
    if (!input || !sink || skip_frames < 0) return -10;
    jclass input_class = (*env)->GetObjectClass(env, input);
    jclass sink_class = (*env)->GetObjectClass(env, sink);
    if (!input_class || !sink_class) return -11;
    flac_context ctx;
    memset(&ctx, 0, sizeof(ctx));
    ctx.env = env; ctx.input = input; ctx.sink = sink; ctx.skip_frames = skip_frames;
    ctx.input_read = (*env)->GetMethodID(env, input_class, "read", "([BII)I");
    ctx.sink_pcm = (*env)->GetMethodID(env, sink_class, "onFlacPcm", "(III[II)V");
    ctx.read_buffer = (*env)->NewByteArray(env, 16384);
    (*env)->DeleteLocalRef(env, input_class);
    (*env)->DeleteLocalRef(env, sink_class);
    if (!ctx.input_read || !ctx.sink_pcm || !ctx.read_buffer || (*env)->ExceptionCheck(env)) {
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        if (ctx.read_buffer) (*env)->DeleteLocalRef(env, ctx.read_buffer);
        return -12;
    }
    FLAC__StreamDecoder *decoder = FLAC__stream_decoder_new();
    if (!decoder) { (*env)->DeleteLocalRef(env, ctx.read_buffer); return -13; }
    FLAC__stream_decoder_set_md5_checking(decoder, true);
    FLAC__StreamDecoderInitStatus init = FLAC__stream_decoder_init_stream(
        decoder, flac_read, NULL, NULL, NULL, NULL,
        flac_write, flac_metadata, flac_error, &ctx);
    if (init != FLAC__STREAM_DECODER_INIT_STATUS_OK) {
        FLAC__stream_decoder_delete(decoder);
        (*env)->DeleteLocalRef(env, ctx.read_buffer);
        return -14 - (jint) init;
    }
    FLAC__bool ok = FLAC__stream_decoder_process_until_end_of_stream(decoder);
    FLAC__stream_decoder_finish(decoder);
    FLAC__stream_decoder_delete(decoder);
    (*env)->DeleteLocalRef(env, ctx.read_buffer);
    if (ctx.callback_failed) return -15;
    if (!ok) return -16;
    return (jint) ctx.errors;
}
