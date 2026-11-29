#include "keel_pngscale.h"

#include <limits.h>
#include <png.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define KEEL_PNG_CHANNELS 4

typedef struct {
    const uint8_t *data;
    size_t size;
    size_t offset;
} keel_png_reader;

/* 所有会被 longjmp 跨过的状态都放在堆上：setjmp 之后修改的自动变量在 longjmp
 * 返回时可能是未定义的，堆对象不受影响。 */
typedef struct {
    png_structp png;
    png_infop info;
    uint8_t *pixels;
    uint8_t *rows;
    uint8_t *scratch;
} keel_png_state;

typedef struct {
    char *buf;
    size_t size;
} keel_png_error_ctx;

static void keel_png_set_error(keel_png_error_ctx *ctx, const char *message) {
    if (ctx == NULL || ctx->buf == NULL || ctx->size == 0) return;
    snprintf(ctx->buf, ctx->size, "%s", message != NULL ? message : "PNG error");
}

/* libpng 的读回调：从内存里搬运数据，越界时交给 png_error 走 longjmp。 */
static void keel_png_read_callback(png_structp png, png_bytep out, png_size_t length) {
    keel_png_reader *reader = (keel_png_reader *)png_get_io_ptr(png);
    if (reader == NULL || length > reader->size - reader->offset) {
        png_error(png, "unexpected end of PNG data");
        return;
    }
    memcpy(out, reader->data + reader->offset, length);
    reader->offset += length;
}

static void keel_png_error_callback(png_structp png, png_const_charp message) {
    keel_png_set_error((keel_png_error_ctx *)png_get_error_ptr(png), message);
    longjmp(png_jmpbuf(png), 1);
}

static void keel_png_warning_callback(png_structp png, png_const_charp message) {
    (void)png;
    (void)message;
}

static void keel_png_free_state(keel_png_state *state, int free_pixels) {
    if (state == NULL) return;
    free(state->rows);
    free(state->scratch);
    if (state->png != NULL || state->info != NULL) {
        png_destroy_read_struct(&state->png, &state->info, NULL);
    }
    if (free_pixels) free(state->pixels);
    free(state);
}

static void keel_png_copy_row(uint8_t *dst, const uint8_t *src, size_t width, size_t step) {
    if (step == 1) {
        memcpy(dst, src, width * KEEL_PNG_CHANNELS);
        return;
    }
    for (size_t x = 0; x < width; x++) {
        memcpy(dst + x * KEEL_PNG_CHANNELS, src + x * step * KEEL_PNG_CHANNELS, KEEL_PNG_CHANNELS);
    }
}

int keel_png_decode_scaled(
    const uint8_t *data,
    size_t size,
    int max_edge,
    uint8_t **out_pixels,
    int *out_width,
    int *out_height,
    char *error,
    size_t error_size) {
    keel_png_error_ctx err;
    keel_png_reader reader;
    keel_png_state *state;

    err.buf = error;
    err.size = (error != NULL) ? error_size : 0;
    if (error != NULL && error_size > 0) error[0] = '\0';
    if (out_pixels != NULL) *out_pixels = NULL;
    if (out_width != NULL) *out_width = 0;
    if (out_height != NULL) *out_height = 0;

    if (data == NULL || size < 8 || max_edge <= 0 ||
        out_pixels == NULL || out_width == NULL || out_height == NULL) {
        keel_png_set_error(&err, "invalid arguments");
        return 1;
    }

    state = (keel_png_state *)calloc(1, sizeof(*state));
    if (state == NULL) {
        keel_png_set_error(&err, "out of memory allocating PNG state");
        return 1;
    }

    state->png = png_create_read_struct(
        PNG_LIBPNG_VER_STRING, &err, keel_png_error_callback, keel_png_warning_callback);
    if (state->png == NULL) {
        keel_png_free_state(state, 0);
        keel_png_set_error(&err, "out of memory creating PNG read struct");
        return 1;
    }
    state->info = png_create_info_struct(state->png);
    if (state->info == NULL) {
        keel_png_free_state(state, 0);
        keel_png_set_error(&err, "out of memory creating PNG info struct");
        return 1;
    }

    if (setjmp(png_jmpbuf(state->png)) != 0) {
        keel_png_free_state(state, 1);
        if (err.buf != NULL && err.size > 0 && err.buf[0] == '\0') {
            keel_png_set_error(&err, "PNG decode failed");
        }
        return 1;
    }

    reader.data = data;
    reader.size = size;
    reader.offset = 0;
    png_set_read_fn(state->png, &reader, keel_png_read_callback);
    png_read_info(state->png, state->info);

    png_uint_32 width = png_get_image_width(state->png, state->info);
    png_uint_32 height = png_get_image_height(state->png, state->info);
    int color_type = png_get_color_type(state->png, state->info);
    int bit_depth = png_get_bit_depth(state->png, state->info);
    int has_trns = png_get_valid(state->png, state->info, PNG_INFO_tRNS) != 0;

    if (width == 0 || height == 0 ||
        width > (png_uint_32)INT_MAX || height > (png_uint_32)INT_MAX) {
        keel_png_free_state(state, 0);
        keel_png_set_error(&err, "unsupported PNG dimensions");
        return 1;
    }

    /* 统一成 8-bit RGBA：调色板 / 低位深 / tRNS / 16-bit / 灰度都在这里展开。 */
    if (color_type == PNG_COLOR_TYPE_PALETTE) {
        png_set_palette_to_rgb(state->png);
    }
    if (color_type == PNG_COLOR_TYPE_GRAY && bit_depth < 8) {
        png_set_expand_gray_1_2_4_to_8(state->png);
    }
    if (has_trns) {
        png_set_tRNS_to_alpha(state->png);
    }
    if (bit_depth == 16) {
        png_set_strip_16(state->png);
    }
    if (color_type == PNG_COLOR_TYPE_GRAY || color_type == PNG_COLOR_TYPE_GRAY_ALPHA) {
        png_set_gray_to_rgb(state->png);
    }
    if ((color_type & PNG_COLOR_MASK_ALPHA) == 0 && !has_trns) {
        png_set_add_alpha(state->png, 0xff, PNG_FILLER_AFTER);
    }

    /* 交错图必须显式开启 interlace 处理，并且要在 read_update_info 之前。 */
    int passes = png_set_interlace_handling(state->png);
    png_read_update_info(state->png, state->info);

    if (png_get_channels(state->png, state->info) != KEEL_PNG_CHANNELS) {
        keel_png_free_state(state, 0);
        keel_png_set_error(&err, "unexpected PNG channel count after transforms");
        return 1;
    }
    size_t rowbytes = png_get_rowbytes(state->png, state->info);
    if (rowbytes != (size_t)width * KEEL_PNG_CHANNELS) {
        keel_png_free_state(state, 0);
        keel_png_set_error(&err, "unexpected PNG row size after transforms");
        return 1;
    }

    size_t longest = (width > height) ? (size_t)width : (size_t)height;
    size_t step = (longest + (size_t)max_edge - 1) / (size_t)max_edge;
    if (step < 1) step = 1;
    size_t out_w = ((size_t)width + step - 1) / step;
    size_t out_h = ((size_t)height + step - 1) / step;
    if (out_w == 0 || out_h == 0 ||
        out_w > (size_t)INT_MAX || out_h > (size_t)INT_MAX ||
        out_w > SIZE_MAX / out_h / KEEL_PNG_CHANNELS) {
        keel_png_free_state(state, 0);
        keel_png_set_error(&err, "scaled PNG output is too large");
        return 1;
    }

    size_t out_rowbytes = out_w * KEEL_PNG_CHANNELS;
    state->pixels = (uint8_t *)malloc(out_h * out_rowbytes);
    state->scratch = (uint8_t *)malloc(rowbytes);
    if (state->pixels == NULL || state->scratch == NULL) {
        keel_png_free_state(state, 1);
        keel_png_set_error(&err, "out of memory allocating scaled PNG");
        return 1;
    }

    if (passes > 1) {
        /* 交错图：抽样命中的行要跨 pass 保留，libpng 会把后续 pass 的像素合并进来；
         * 未命中的行只需要一个可丢弃的 scratch。 */
        if (out_h > SIZE_MAX / rowbytes) {
            keel_png_free_state(state, 1);
            keel_png_set_error(&err, "scaled PNG output is too large");
            return 1;
        }
        state->rows = (uint8_t *)calloc(out_h, rowbytes);
        if (state->rows == NULL) {
            keel_png_free_state(state, 1);
            keel_png_set_error(&err, "out of memory allocating interlaced PNG rows");
            return 1;
        }

        for (int pass = 0; pass < passes; pass++) {
            for (size_t y = 0; y < (size_t)height; y++) {
                png_bytep row = (y % step == 0)
                    ? state->rows + (y / step) * rowbytes
                    : state->scratch;
                png_read_row(state->png, row, NULL);
            }
        }

        for (size_t y = 0; y < out_h; y++) {
            keel_png_copy_row(
                state->pixels + y * out_rowbytes,
                state->rows + y * rowbytes,
                out_w,
                step);
        }
    } else {
        size_t out_y = 0;
        for (size_t y = 0; y < (size_t)height; y++) {
            png_read_row(state->png, state->scratch, NULL);
            if (y % step != 0) continue;
            keel_png_copy_row(
                state->pixels + out_y * out_rowbytes,
                state->scratch,
                out_w,
                step);
            out_y++;
        }
    }

    png_read_end(state->png, NULL);

    uint8_t *pixels = state->pixels;
    state->pixels = NULL;
    keel_png_free_state(state, 0);

    *out_pixels = pixels;
    *out_width = (int)out_w;
    *out_height = (int)out_h;
    return 0;
}

void keel_png_free(void *pixels) {
    free(pixels);
}
