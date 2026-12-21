// Hardware H.264 -> MP4 encoder using Android's NDK MediaCodec/MediaMuxer (no ffmpeg needed).
#include <jni.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#include <errno.h>
#include <fcntl.h>
#include <unistd.h>
#include <media/NdkMediaCodec.h>
#include <media/NdkMediaFormat.h>
#include <media/NdkMediaMuxer.h>
#include <media/NdkMediaError.h>

typedef struct {
    AMediaCodec *codec;
    AMediaMuxer *muxer;
    int fd, w, h, fps, muxStarted;
    ssize_t track;
    int64_t lastPts, baseSlot, lastSlot;
    uint8_t *cur, *prev;   // NV12 scratch: current and previous frame (for duplicating to keep constant fps)
    int *xmap;
    int xmapSw;
} Enc;

static char g_err[300] = "";
static void seterr(const char *what, long code) { snprintf(g_err, sizeof g_err, "%s (%ld)", what, code); }

static int drain(Enc *e, int64_t timeoutUs, int *eos) {
    AMediaCodecBufferInfo info;
    for (;;) {
        ssize_t idx = AMediaCodec_dequeueOutputBuffer(e->codec, &info, timeoutUs);
        if (idx == AMEDIACODEC_INFO_TRY_AGAIN_LATER) return 0;
        if (idx == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED) {
            AMediaFormat *f = AMediaCodec_getOutputFormat(e->codec);
            e->track = AMediaMuxer_addTrack(e->muxer, f);
            AMediaFormat_delete(f);
            if (e->track < 0) { seterr("muxer addTrack failed", e->track); return -1; }
            media_status_t st = AMediaMuxer_start(e->muxer);
            if (st != AMEDIA_OK) { seterr("muxer start failed", st); return -1; }
            e->muxStarted = 1;
            continue;
        }
        if (idx == AMEDIACODEC_INFO_OUTPUT_BUFFERS_CHANGED) continue;
        if (idx < 0) { seterr("dequeueOutputBuffer error", idx); return -1; }
        if (info.size > 0 && e->muxStarted && !(info.flags & AMEDIACODEC_BUFFER_FLAG_CODEC_CONFIG)) {
            size_t cap = 0;
            uint8_t *buf = AMediaCodec_getOutputBuffer(e->codec, idx, &cap);
            if (buf) AMediaMuxer_writeSampleData(e->muxer, e->track, buf, &info);
        }
        if (info.flags & AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM) *eos = 1;
        AMediaCodec_releaseOutputBuffer(e->codec, idx, 0);
    }
}

static void destroy(Enc *e) {
    if (e->codec) { AMediaCodec_stop(e->codec); AMediaCodec_delete(e->codec); }
    if (e->muxer) { if (e->muxStarted) AMediaMuxer_stop(e->muxer); AMediaMuxer_delete(e->muxer); }
    if (e->fd >= 0) close(e->fd);
    free(e->xmap); free(e->cur); free(e->prev);
    free(e);
}

JNIEXPORT jlong JNICALL Java_dev_gamerecorder_NativeEncoder_nOpen(JNIEnv *env, jclass cls, jstring jpath,
                                                                  jint w, jint h, jint fps, jint bitrate) {
    const char *path = (*env)->GetStringUTFChars(env, jpath, 0);
    Enc *e = calloc(1, sizeof(Enc));
    e->w = w; e->h = h; e->fps = fps; e->track = -1; e->fd = -1; e->baseSlot = -1; e->lastSlot = -1;
    e->fd = open(path, O_CREAT | O_RDWR | O_TRUNC, 0644);
    int err = errno;
    (*env)->ReleaseStringUTFChars(env, jpath, path);
    if (e->fd < 0) { seterr("cannot create file", err); free(e); return 0; }

    e->codec = AMediaCodec_createEncoderByType("video/avc");
    if (!e->codec) { seterr("no H.264 encoder on this device", 0); destroy(e); return 0; }

    AMediaFormat *f = AMediaFormat_new();
    AMediaFormat_setString(f, "mime", "video/avc");
    AMediaFormat_setInt32(f, "width", w);
    AMediaFormat_setInt32(f, "height", h);
    AMediaFormat_setInt32(f, "bitrate", bitrate);
    AMediaFormat_setInt32(f, "frame-rate", fps);
    AMediaFormat_setInt32(f, "i-frame-interval", 2);
    AMediaFormat_setInt32(f, "color-format", 21); // COLOR_FormatYUV420SemiPlanar (NV12)
    AMediaFormat_setInt32(f, "priority", 0);        // realtime
    AMediaFormat_setInt32(f, "operating-rate", fps);
    media_status_t st = AMediaCodec_configure(e->codec, f, NULL, NULL, AMEDIACODEC_CONFIGURE_FLAG_ENCODE);
    AMediaFormat_delete(f);
    if (st != AMEDIA_OK) { seterr("encoder configure failed", st); destroy(e); return 0; }
    st = AMediaCodec_start(e->codec);
    if (st != AMEDIA_OK) { seterr("encoder start failed", st); destroy(e); return 0; }
    e->muxer = AMediaMuxer_new(e->fd, AMEDIAMUXER_OUTPUT_FORMAT_MPEG_4);
    if (!e->muxer) { seterr("muxer create failed", 0); destroy(e); return 0; }
    return (jlong)(intptr_t)e;
}

static void convert(Enc *e, const uint8_t *src, int sw, int sh, uint8_t *dst) {
    int w = e->w, h = e->h;
    if (e->xmapSw != sw) {
        free(e->xmap);
        e->xmap = malloc(sizeof(int) * w);
        for (int x = 0; x < w; x++) e->xmap[x] = (int)((int64_t)x * sw / w);
        e->xmapSw = sw;
    }
    uint8_t *Y = dst, *UV = dst + (size_t)w * h;
    for (int y = 0; y < h; y++) {
        int sy = (int)((int64_t)y * sh / h);
        const uint8_t *row = src + (size_t)(sh - 1 - sy) * sw * 4; // GL rows are bottom-up
        uint8_t *yo = Y + (size_t)y * w;
        if ((y & 1) == 0) {
            uint8_t *uv = UV + (size_t)(y >> 1) * w;
            for (int x = 0; x < w; x++) {
                const uint8_t *p = row + (size_t)e->xmap[x] * 4;
                int r = p[0], g = p[1], b = p[2];
                yo[x] = (uint8_t)(((66 * r + 129 * g + 25 * b + 128) >> 8) + 16);
                if ((x & 1) == 0) {
                    uv[x]     = (uint8_t)(((-38 * r - 74 * g + 112 * b + 128) >> 8) + 128);
                    uv[x + 1] = (uint8_t)(((112 * r - 94 * g - 18 * b + 128) >> 8) + 128);
                }
            }
        } else {
            for (int x = 0; x < w; x++) {
                const uint8_t *p = row + (size_t)e->xmap[x] * 4;
                yo[x] = (uint8_t)(((66 * p[0] + 129 * p[1] + 25 * p[2] + 128) >> 8) + 16);
            }
        }
    }
}

static int queue_frame(Enc *e, const uint8_t *nv12, int64_t pts, int *eos) {
    ssize_t ib = -1;
    for (int t = 0; t < 100 && ib < 0; t++) {
        ib = AMediaCodec_dequeueInputBuffer(e->codec, 10000);
        if (ib < 0 && drain(e, 0, eos) < 0) return -2;
    }
    if (ib < 0) return 1;
    size_t cap = 0, need = (size_t)e->w * e->h * 3 / 2;
    uint8_t *dst = AMediaCodec_getInputBuffer(e->codec, ib, &cap);
    if (!dst || cap < need) { seterr("encoder input buffer too small", (long)cap); return -3; }
    memcpy(dst, nv12, need);
    media_status_t st = AMediaCodec_queueInputBuffer(e->codec, ib, 0, need, pts, 0);
    if (st != AMEDIA_OK) { seterr("queueInputBuffer failed", st); return -4; }
    e->lastPts = pts;
    if (drain(e, 0, eos) < 0) return -5;
    return 0;
}

// slot = frame index at the target fps. Missed slots are filled with copies of the previous frame,
// so the MP4 always has an exact constant frame rate.
// returns 0 = ok, <0 = error
JNIEXPORT jint JNICALL Java_dev_gamerecorder_NativeEncoder_nWriteFrame(JNIEnv *env, jclass cls, jlong handle,
                                                                       jobject buf, jint sw, jint sh, jlong slot) {
    Enc *e = (Enc *)(intptr_t)handle;
    const uint8_t *src = (*env)->GetDirectBufferAddress(env, buf);
    if (!src) { seterr("buffer is not direct", 0); return -1; }
    size_t need = (size_t)e->w * e->h * 3 / 2;
    if (!e->cur) { e->cur = malloc(need); e->prev = malloc(need); }
    if (!e->cur || !e->prev) { seterr("out of memory", 0); return -6; }
    if (e->baseSlot < 0) e->baseSlot = slot;
    convert(e, src, sw, sh, e->cur);
    int eos = 0, r;
    if (e->lastSlot >= 0) {
        for (int64_t s = e->lastSlot + 1; s < slot; s++) {
            r = queue_frame(e, e->prev, (s - e->baseSlot) * 1000000LL / e->fps, &eos);
            if (r < 0) return r;
        }
    }
    r = queue_frame(e, e->cur, (slot - e->baseSlot) * 1000000LL / e->fps, &eos);
    if (r < 0) return r;
    uint8_t *t = e->prev; e->prev = e->cur; e->cur = t;
    e->lastSlot = slot;
    return 0;
}

JNIEXPORT jint JNICALL Java_dev_gamerecorder_NativeEncoder_nClose(JNIEnv *env, jclass cls, jlong handle) {
    Enc *e = (Enc *)(intptr_t)handle;
    int eos = 0;
    for (int t = 0; t < 100; t++) {
        ssize_t ib = AMediaCodec_dequeueInputBuffer(e->codec, 10000);
        if (ib >= 0) {
            AMediaCodec_queueInputBuffer(e->codec, ib, 0, 0, e->lastPts, AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM);
            break;
        }
        if (drain(e, 0, &eos) < 0) break;
    }
    for (int t = 0; t < 500 && !eos; t++) if (drain(e, 10000, &eos) < 0) break;
    destroy(e);
    return 0;
}

JNIEXPORT jstring JNICALL Java_dev_gamerecorder_NativeEncoder_nLastError(JNIEnv *env, jclass cls) {
    return (*env)->NewStringUTF(env, g_err);
}
