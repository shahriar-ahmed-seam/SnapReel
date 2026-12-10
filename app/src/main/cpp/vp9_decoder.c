#include <android/native_window_jni.h>
#include <errno.h>
#include <jni.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#include "vpx/vp8dx.h"
#include "vpx/vpx_decoder.h"

typedef struct {
    vpx_codec_ctx_t codec;
    vpx_codec_dec_cfg_t config;
    const vpx_image_t *frame;
    bool initialized;
} Vp9Context;

static bool initialize(Vp9Context *context) {
    context->initialized = vpx_codec_dec_init(&context->codec, vpx_codec_vp9_dx(),
                                              &context->config, 0) == VPX_CODEC_OK;
    if (context->initialized) {
        vpx_codec_control(&context->codec, VP9D_SET_ROW_MT, 1);
        vpx_codec_control(&context->codec, VP9D_SET_LOOP_FILTER_OPT, 1);
    }
    return context->initialized;
}

JNIEXPORT jlong JNICALL Java_com_snapreel_app_player_Vp9Decoder_nativeCreate(
        JNIEnv *env, jobject decoder, jint threads) {
    Vp9Context *context = calloc(1, sizeof(*context));
    if (context == NULL) return 0;
    context->config.threads = threads;
    if (!initialize(context)) {
        free(context);
        return 0;
    }
    return (jlong)(intptr_t)context;
}

JNIEXPORT jboolean JNICALL Java_com_snapreel_app_player_Vp9Decoder_nativeReset(
        JNIEnv *env, jobject decoder, jlong handle) {
    Vp9Context *context = (Vp9Context *)(intptr_t)handle;
    if (context->initialized) vpx_codec_destroy(&context->codec);
    context->frame = NULL;
    return initialize(context);
}

JNIEXPORT void JNICALL Java_com_snapreel_app_player_Vp9Decoder_nativeClose(
        JNIEnv *env, jobject decoder, jlong handle) {
    Vp9Context *context = (Vp9Context *)(intptr_t)handle;
    if (context->initialized) vpx_codec_destroy(&context->codec);
    free(context);
}

JNIEXPORT jlong JNICALL Java_com_snapreel_app_player_Vp9Decoder_nativeDecode(
        JNIEnv *env, jobject decoder, jlong handle, jobject input, jint offset, jint length) {
    Vp9Context *context = (Vp9Context *)(intptr_t)handle;
    const uint8_t *bytes = (*env)->GetDirectBufferAddress(env, input);
    const jlong capacity = (*env)->GetDirectBufferCapacity(env, input);
    context->frame = NULL;
    if (bytes == NULL || offset < 0 || length <= 0 || (jlong)offset + length > capacity ||
        vpx_codec_decode(&context->codec, bytes + offset, length, NULL, 0) != VPX_CODEC_OK) {
        return -1;
    }

    vpx_codec_iter_t iterator = NULL;
    const vpx_image_t *frame = vpx_codec_get_frame(&context->codec, &iterator);
    if (frame == NULL) return 0;  // VP9 can contain frames used only as references.
    if (frame->d_w == 0 || frame->d_h == 0 || frame->bit_depth < 8 || frame->bit_depth > 12 ||
        frame->planes[VPX_PLANE_Y] == NULL || frame->planes[VPX_PLANE_U] == NULL ||
        frame->planes[VPX_PLANE_V] == NULL) {
        return -1;
    }
    context->frame = frame;
    return ((jlong)frame->d_w << 32) | frame->d_h;
}

static void copy_rows(uint8_t *dest, int dest_stride, const uint8_t *source, int source_stride,
                      int width, int height) {
    for (int row = 0; row < height; ++row) {
        memcpy(dest + row * dest_stride, source + row * source_stride, width);
    }
}

static unsigned int sample(const uint8_t *row, int column, bool high_depth) {
    return high_depth ? ((const uint16_t *)row)[column] : row[column];
}

static void average_rows(uint8_t *restrict dest, const uint8_t *top, const uint8_t *bottom, int width) {
    for (int column = 0; column < width; ++column) {
        dest[column] = (uint8_t)((top[column] + bottom[column] + 1) / 2);
    }
}

// Media3's YUV buffers and Android's YV12 surface both use 4:2:0. Average the extra
// chroma samples when libvpx returns 4:2:2, 4:4:4 or 4:4:0. Keep the luma resolution.
static void copy_plane(const vpx_image_t *frame, int plane, uint8_t *dest) {
    const bool chroma = plane != VPX_PLANE_Y;
    const int x_shift = chroma ? frame->x_chroma_shift : 0;
    const int y_shift = chroma ? frame->y_chroma_shift : 0;
    const int width = chroma ? (frame->d_w + 1) / 2 : frame->d_w;
    const int height = chroma ? (frame->d_h + 1) / 2 : frame->d_h;
    const int x_step = chroma && x_shift == 0 ? 2 : 1;
    const int y_step = chroma && y_shift == 0 ? 2 : 1;
    const uint8_t *source = frame->planes[plane];
    const int stride = frame->stride[plane];
    const bool high_depth = (frame->fmt & VPX_IMG_FMT_HIGHBITDEPTH) != 0;
    if (!high_depth && x_step == 1) {
        if (y_step == 1) {
            copy_rows(dest, width, source, stride, width, height);
        } else {
            // 8-bit VP9 4:2:2 already has the right chroma width. Average pairs of rows.
            const int row_pairs = frame->d_h / 2;
            for (int row = 0; row < row_pairs; ++row) {
                const uint8_t *top = source + row * 2 * stride;
                average_rows(dest + row * width, top, top + stride, width);
            }
            if (height > row_pairs) {
                memcpy(dest + row_pairs * width, source + row_pairs * 2 * stride, width);
            }
        }
        return;
    }

    const unsigned int depth_shift = frame->bit_depth - 8;
    for (int row = 0; row < height; ++row) {
        const int y = row * y_step;
        const int next_y = y + (y_step == 2 && y + 1 < frame->d_h);
        const uint8_t *top = source + y * stride;
        const uint8_t *bottom = source + next_y * stride;
        for (int column = 0; column < width; ++column) {
            const int x = column * x_step;
            const int next_x = x + (x_step == 2 && x + 1 < frame->d_w);
            const unsigned int sum = sample(top, x, high_depth) + sample(top, next_x, high_depth) +
                                     sample(bottom, x, high_depth) + sample(bottom, next_x, high_depth);
            const unsigned int value = ((sum + 2) / 4) >> depth_shift;
            dest[row * width + column] = (uint8_t)value;
        }
    }
}

JNIEXPORT jboolean JNICALL Java_com_snapreel_app_player_Vp9Decoder_nativeCopyFrame(
        JNIEnv *env, jobject decoder, jlong handle, jobject output) {
    const Vp9Context *context = (Vp9Context *)(intptr_t)handle;
    const vpx_image_t *frame = context->frame;
    uint8_t *dest = (*env)->GetDirectBufferAddress(env, output);
    if (frame == NULL || dest == NULL) return JNI_FALSE;

    const size_t y_size = (size_t)frame->d_w * frame->d_h;
    const size_t uv_size = (size_t)((frame->d_w + 1) / 2) * ((frame->d_h + 1) / 2);
    const jlong capacity = (*env)->GetDirectBufferCapacity(env, output);
    if (capacity < 0 || (uint64_t)capacity < y_size + 2 * uv_size) return JNI_FALSE;

    copy_plane(frame, VPX_PLANE_Y, dest);
    copy_plane(frame, VPX_PLANE_U, dest + y_size);
    copy_plane(frame, VPX_PLANE_V, dest + y_size + uv_size);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL Java_com_snapreel_app_player_Vp9Decoder_nativeRender(
        JNIEnv *env, jobject decoder, jobject surface, jobject output, jint width, jint height) {
    if (width <= 0 || height <= 0) return JNI_FALSE;
    const int uv_width = (width + 1) / 2;
    const int uv_height = (height + 1) / 2;
    const size_t y_size = (size_t)width * height;
    const size_t uv_size = (size_t)uv_width * uv_height;
    const uint8_t *source = (*env)->GetDirectBufferAddress(env, output);
    const jlong capacity = (*env)->GetDirectBufferCapacity(env, output);
    if (source == NULL || capacity < 0 || (uint64_t)capacity < y_size + 2 * uv_size) return JNI_FALSE;

    ANativeWindow *window = ANativeWindow_fromSurface(env, surface);
    if (window == NULL) return JNI_FALSE;

    const int yv12 = 0x32315659; // android.graphics.ImageFormat.YV12
    const int buffer_width = uv_width * 2;
    const int buffer_height = uv_height * 2;
    int status = 0;
    if (ANativeWindow_getWidth(window) != buffer_width || ANativeWindow_getHeight(window) != buffer_height ||
        ANativeWindow_getFormat(window) != yv12) {
        status = ANativeWindow_setBuffersGeometry(window, buffer_width, buffer_height, yv12);
    }

    ANativeWindow_Buffer buffer;
    if (status == 0) status = ANativeWindow_lock(window, &buffer, NULL);
    if (status == 0) {
        const bool valid = buffer.bits != NULL && buffer.format == yv12 &&
            buffer.width >= buffer_width && buffer.height >= buffer_height && buffer.stride >= buffer_width;
        if (valid) {
            const int uv_stride = ((buffer.stride / 2) + 15) & ~15;
            uint8_t *y = buffer.bits;
            uint8_t *v = y + (size_t)buffer.stride * buffer.height;
            uint8_t *u = v + (size_t)uv_stride * ((buffer.height + 1) / 2);
            copy_rows(y, buffer.stride, source, width, width, height);
            copy_rows(v, uv_stride, source + y_size + uv_size, uv_width, uv_width, uv_height);
            copy_rows(u, uv_stride, source + y_size, uv_width, uv_width, uv_height);
        }
        const int post_status = ANativeWindow_unlockAndPost(window);
        status = valid ? post_status : -EINVAL;
    }
    ANativeWindow_release(window);
    return status == 0 || status == -ENODEV;  // The pager can detach a surface between frames.
}
