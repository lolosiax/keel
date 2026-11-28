package moe.lolosia.keel.host.res

import kotlinx.cinterop.CPointer
import platform.posix.FILE

/**
 * 文件最后修改时间（epoch 毫秒）；不存在或不可读返回 `null`。
 *
 * `stat` 结构体在不同平台的字段名不同（mingw 的 `st_mtime`、linux 的 `st_mtim`），
 * 因此按目标分开实现。
 */
internal expect fun fileLastModifiedOrNull(path: String): Long?

/**
 * 把文件位置移到 [offset]。
 *
 * mingw 的 `fseek` 偏移是 32 位 `long`，大文件要用 `_fseeki64`；
 * linux 用 `fseeko`（`off_t` 是 64 位）。
 */
internal expect fun seekFile(file: CPointer<FILE>, offset: Long): Boolean
