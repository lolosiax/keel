package moe.lolosia.keel.api.error

/**
 * 在错误的线程上调用了 WorkerOnly API。
 *
 * 只用于真正需要 Worker 线程亲和的接口（`ctx.routes.register`、`ctx.materialize`、
 * 生命周期操作）；其余 `ctx.*` 可以从任意插件线程调用。
 *
 * 修复方式通常是包一层 `ctx.onWorker { ... }`。
 */
class WrongThreadException(
    val api: String,
    message: String,
) : IllegalStateException(message)
