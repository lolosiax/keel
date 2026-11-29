package moe.lolosia.keel.plugins.image.api.service

import moe.lolosia.keel.api.annotation.PublicApi

/**
 * 编码输入：一段 RGBA8 像素流 + 目标参数。
 *
 * 继承 [ImageSource]：`size() == width * height * 4`，[open] 按字节区间读取行优先 RGBA。
 * 目标格式 / 质量放在同一个共享对象上，避免“共享对象参数 + 普通参数”混用。
 */
@PublicApi
interface ImageEncodeSource : ImageSource {

    suspend fun width(): Int

    suspend fun height(): Int

    suspend fun format(): String

    /** 1–100；只对 JPEG / WebP 等有损格式有意义。 */
    suspend fun quality(): Int
}
