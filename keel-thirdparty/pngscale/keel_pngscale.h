/* keel 自己的 libpng 封装：解码时就按行 / 列降采样，避免为超大 PNG 分配整幅 RGBA。
 *
 * libpng 的低层接口用 setjmp/longjmp 报错，这套机制只在 C 里出现；
 * Kotlin 侧只看到错误码 + 错误字符串，不需要接触 png_struct。
 */
#ifndef KEEL_PNGSCALE_H
#define KEEL_PNGSCALE_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/** 错误缓冲区建议大小（含结尾 '\0'）。 */
#define KEEL_PNG_ERROR_SIZE 256

/**
 * 按 [max_edge] 对 PNG 做行 / 列抽样解码。
 *
 * - 输出固定为 RGBA8，最长边不超过 [max_edge]；
 * - 8 / 16 bit、调色板、tRNS、灰度、Adam7 交错都支持；
 * - 非交错图逐行读取，只保留抽样命中的行，内存约为输出大小；
 * - 交错图按 pass 读入抽样命中的行（约全图的 1/step），最后再做列抽样。
 *
 * 成功返回 0，*out_pixels 由 malloc 分配，调用方必须用 [keel_png_free] 释放；
 * 失败返回非 0，error 里是 libpng 的错误信息（可能为空）。
 */
int keel_png_decode_scaled(
    const uint8_t *data,
    size_t size,
    int max_edge,
    uint8_t **out_pixels,
    int *out_width,
    int *out_height,
    char *error,
    size_t error_size);

/** 释放 [keel_png_decode_scaled] 返回的像素缓冲。 */
void keel_png_free(void *pixels);

#ifdef __cplusplus
}
#endif

#endif /* KEEL_PNGSCALE_H */
