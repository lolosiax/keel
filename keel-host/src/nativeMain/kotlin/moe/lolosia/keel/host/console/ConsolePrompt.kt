package moe.lolosia.keel.host.console

import kotlin.concurrent.Volatile
import kotlinx.cinterop.CPointer
import moe.lolosia.keel.abi.c.KeelLock
import moe.lolosia.keel.abi.c.keel_lock_acquire
import moe.lolosia.keel.abi.c.keel_lock_create
import moe.lolosia.keel.abi.c.keel_lock_release
import moe.lolosia.keel.host.ansiSupported
import platform.posix.fflush
import platform.posix.stdout

/**
 * 控制台的 `> ` 提示符与日志行输出。
 *
 * 交互式终端下常驻一行提示符；每条日志输出前用 `\r` 回到行首覆盖它，
 * 输出后补回。提示符必须立即 [fflush]，否则 stdout 的行缓冲会把它一直
 * 憋到下一条日志，用户还是看不到。
 *
 * 日志可能来自 Ktor、事件泵等多个线程，所以「覆盖提示符 → 正文与换行 →
 * 补回提示符」整段必须持有同一把锁：`println` 会把正文与 `'\n'` 拆成两次
 * 写入，不串行化时两个线程的正文 / 换行会交错，日志里出现两行粘成一行；
 * 提示符也会因为状态竞争残留成下一行行首的 `> `。
 *
 * 只有 stdin 与 stdout 都是终端时由 [HostConsole.start] 启用；管道 / 重定向模式完全关闭，
 * 不往脚本输出里掺提示符。
 */
internal object ConsolePrompt {

    /** 并发日志共用一把锁；只保护控制台输出，不涉及日志归档。 */
    private val lock: CPointer<KeelLock> = keel_lock_create() ?: error("创建控制台输出锁失败")

    @Volatile
    private var enabled = false

    @Volatile
    private var visible = false

    /** 启用并立即画一次提示符。 */
    fun enable() = locked {
        enabled = true
        show()
    }

    /**
     * 关闭提示符并擦掉当前那一行。
     *
     * 进程退出前必须先调用：否则停机日志的每一行后面还会补 `> `，
     * 最后在屏幕底部留下一个没有意义的提示符。
     */
    fun disable() = locked {
        enabled = false
        if (!visible) return@locked
        clearLine()
        visible = false
    }

    /** 日志行输出前调用：光标回到行首，让日志覆盖掉提示符。 */
    fun beforeLine() = locked { hide() }

    /** 日志行输出后调用：补回提示符。 */
    fun afterLine() = locked { if (enabled && !visible) show() }

    /**
     * 原子地输出一整行日志（不含换行），交互模式下先覆盖提示符、写完补回。
     *
     * 正文与换行在同一次 [write] 里写出，避免并发时被别的线程从中间插入。
     */
    fun writeLine(line: String) = locked {
        hide()
        write(line + "\n")
        if (enabled) show()
    }

    private fun hide() {
        if (!visible) return
        write("\r")
        visible = false
    }

    private fun show() {
        if (!enabled) return
        write("> ")
        visible = true
    }

    private fun write(text: String) {
        print(text)
        fflush(stdout)
    }

    /** 回到行首并擦掉提示符；支持 VT 时顺便清掉用户没提交的半行输入。 */
    private fun clearLine() {
        if (ansiSupported()) {
            write("\r\u001B[K")
        } else {
            write("\r  \r")
        }
    }

    private inline fun <T> locked(block: () -> T): T {
        keel_lock_acquire(lock)
        try {
            return block()
        } finally {
            keel_lock_release(lock)
        }
    }
}
