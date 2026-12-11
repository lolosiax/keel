package moe.lolosia.keel.host.script

import java.util.concurrent.atomic.AtomicLong
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import moe.lolosia.keel.abi.jvm.KeelScriptProvider
import org.luaj.vm2.Globals
import org.luaj.vm2.LuaError
import org.luaj.vm2.LuaTable
import org.luaj.vm2.LuaValue
import org.luaj.vm2.Varargs
import org.luaj.vm2.lib.VarArgFunction
import org.luaj.vm2.lib.jse.JsePlatform

/**
 * JVM 调试回路的内嵌 Lua 引擎。
 *
 * 与 Native 的 `keel-plugin-lua`（Lua 5.4）保持同一套语义：
 * - 每个脚本一份独立 `Globals`（即一份 Lua state），owner 之间完全隔离；
 * - `lua/` 模块按 owner 登记，脚本内 `require` 按脚本缓存；
 * - `log` / `metrics` / `shared` / `json` / `msg` 由 Host 注入，`print` 走日志；
 * - 沙箱：不提供 `io` / `os` / `package` / `debug` / `dofile` / `loadfile`。
 *
 * 状态都是 Host 进程内的对象；插件经 parent-first 的 `KeelScriptBridge` 调用。
 */
internal object JvmScriptEngine : KeelScriptProvider {

    /** 单条脚本源码上限；与 Native 默认配额一致。 */
    private const val MAX_SCRIPT_BYTES = 1024 * 1024

    /** 单 owner 的待转发消息上限；超出后丢弃并计数。 */
    private const val MAX_OUTBOX = 1024

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    /** 保护 owner / 脚本表与 outbox、日志队列；脚本执行本身按脚本加锁。 */
    private val lock = Any()

    private val nextHandle = AtomicLong(1000)

    private val owners = mutableMapOf<String, Owner>()

    private class Owner(val id: String) {
        val modules = mutableMapOf<String, String>()
        val scripts = LinkedHashMap<Long, Script>()
        val outbox = ArrayDeque<OutboxMessage>()
        val logs = ArrayDeque<LogEntry>()
        val shared = mutableMapOf<String, SharedValue>()
        val metrics = mutableMapOf<String, Double>()

        var outboxDrops = 0L
        var calls = 0L
        var errors = 0L
        var timeouts = 0L
    }

    private class Script(
        val owner: Owner,
        val name: String,
        val handle: Long,
        val generation: Long,
        val sizeBytes: Int,
        val loadedAtMs: Long,
        val globals: Globals,
    ) {
        /** `require` 的按脚本缓存；同名模块在脚本内只执行一次。 */
        val moduleCache = mutableMapOf<String, LuaValue>()

        @Volatile
        var dead = false
    }

    private class OutboxMessage(
        val owner: String,
        val script: String?,
        val target: String,
        val channel: String,
        val payload: String,
    )

    private class LogEntry(val owner: String, val level: Int, val message: String)

    private class SharedValue(var value: Double, var expiresAtMs: Long)

    // ——— 生命周期 ———

    override fun loadScript(owner: String, name: String, source: String): Long {
        require(source.length <= MAX_SCRIPT_BYTES) { "脚本超过 $MAX_SCRIPT_BYTES 字节：$name" }
        val state = ownerOf(owner)
        val moduleCache = mutableMapOf<String, LuaValue>()
        var current: Script? = null
        val globals = createGlobals(state, moduleCache) { current?.name }
        // 编译并执行一次：语法 / 初始化错误在装载期暴露，与 Native 一致
        globals.load(source, "@$name").call()

        val handle = nextHandle.incrementAndGet()
        val script = Script(
            owner = state,
            name = name,
            handle = handle,
            generation = handle,
            sizeBytes = source.length,
            loadedAtMs = System.currentTimeMillis(),
            globals = globals,
        )
        current = script
        synchronized(lock) {
            val replaced = state.scripts.values.firstOrNull { it.name == name }
            if (replaced != null) {
                replaced.dead = true
                state.scripts.remove(replaced.handle)
            }
            state.scripts[handle] = script
        }
        return handle
    }

    override fun loadModule(owner: String, name: String, source: String) {
        require(source.length <= MAX_SCRIPT_BYTES) { "模块超过 $MAX_SCRIPT_BYTES 字节：$name" }
        synchronized(lock) {
            ownerOf(owner).modules[name] = source
        }
    }

    override fun unloadScript(owner: String, handle: Long) {
        synchronized(lock) {
            val state = owners[owner] ?: return
            val script = state.scripts.remove(handle) ?: return
            script.dead = true
        }
    }

    override fun listScripts(owner: String): String? {
        val scripts = synchronized(lock) {
            owners[owner]?.scripts?.values?.toList().orEmpty()
        }
        return buildJsonArray {
            scripts.forEach { script ->
                add(
                    buildJsonObject {
                        put("handle", JsonPrimitive(script.handle))
                        put("name", JsonPrimitive(script.name))
                        put("generation", JsonPrimitive(script.generation))
                        put("sizeBytes", JsonPrimitive(script.sizeBytes))
                        put("loadedAtMs", JsonPrimitive(script.loadedAtMs))
                    },
                )
            }
        }.toString()
    }

    override fun unloadOwner(owner: String) {
        synchronized(lock) {
            owners.remove(owner)?.scripts?.values?.forEach { it.dead = true }
        }
    }

    // ——— 调用 ———

    override fun invoke(owner: String, handle: Long, function: String?, argsJson: String?): String? {
        val script = synchronized(lock) {
            owners[owner]?.scripts?.get(handle)
        } ?: throw IllegalArgumentException("脚本不存在：$handle")
        return synchronized(script) {
            if (script.dead) throw IllegalStateException("脚本已卸载：$handle")
            val name = function?.takeIf { it.isNotBlank() } ?: "handle"
            val target = script.globals.get(name)
            if (!target.isfunction()) {
                recordCall(script.owner, ok = false, timeout = false)
                throw IllegalStateException("脚本函数不存在：$name")
            }
            val argument = argsJson?.takeIf { it.isNotBlank() }
                ?.let { elemToLua(json.parseToJsonElement(it)) }
                ?: LuaValue.NIL
            val result = try {
                target.call(argument)
            } catch (e: LuaError) {
                recordCall(script.owner, ok = false, timeout = false)
                throw IllegalStateException(e.message ?: "脚本执行失败", e)
            }
            recordCall(script.owner, ok = true, timeout = false)
            if (result.isnil()) null else luaToJson(result).toString()
        }
    }

    override fun post(owner: String, handle: Long, target: String, channel: String, payloadJson: String?) {
        val scriptName = synchronized(lock) {
            owners[owner]?.scripts?.get(handle)?.name
        }
        val payload = payloadJson?.takeIf { it.isNotBlank() } ?: "null"
        synchronized(lock) {
            val state = ownerOf(owner)
            if (state.outbox.size >= MAX_OUTBOX) {
                state.outboxDrops++
                return
            }
            state.outbox.addLast(OutboxMessage(owner, scriptName, target, channel, payload))
        }
    }

    // ——— drain / 统计 ———

    override fun pollOutbox(): String? {
        val drained = synchronized(lock) {
            val result = mutableListOf<OutboxMessage>()
            owners.values.forEach { owner ->
                result += owner.outbox
                owner.outbox.clear()
            }
            result
        }
        if (drained.isEmpty()) return null
        return buildJsonArray {
            drained.forEach { message ->
                add(
                    buildJsonObject {
                        put("owner", JsonPrimitive(message.owner))
                        message.script?.let { put("script", JsonPrimitive(it)) }
                        put("target", JsonPrimitive(message.target))
                        put("channel", JsonPrimitive(message.channel))
                        put("payload", parsePayload(message.payload))
                    },
                )
            }
        }.toString()
    }

    override fun drainLogs(): String? {
        val drained = synchronized(lock) {
            val result = mutableListOf<LogEntry>()
            owners.values.forEach { owner ->
                result += owner.logs
                owner.logs.clear()
            }
            result
        }
        if (drained.isEmpty()) return null
        return buildJsonArray {
            drained.forEach { entry ->
                add(
                    buildJsonObject {
                        put("owner", JsonPrimitive(entry.owner))
                        put("level", JsonPrimitive(LEVEL_NAMES[entry.level.coerceIn(0, 4)]))
                        put("message", JsonPrimitive(entry.message))
                    },
                )
            }
        }.toString()
    }

    override fun stats(owner: String?): String? {
        val snapshot = synchronized(lock) {
            if (owner != null) {
                listOfNotNull(owners[owner])
            } else {
                owners.values.toList()
            }
        }
        var calls = 0L
        var errors = 0L
        var timeouts = 0L
        var drops = 0L
        var scripts = 0
        snapshot.forEach {
            calls += it.calls
            errors += it.errors
            timeouts += it.timeouts
            drops += it.outboxDrops
            scripts += it.scripts.size
        }
        return buildJsonObject {
            put("calls", JsonPrimitive(calls))
            put("errors", JsonPrimitive(errors))
            put("timeouts", JsonPrimitive(timeouts))
            put("outboxDrops", JsonPrimitive(drops))
            put("scripts", JsonPrimitive(scripts))
        }.toString()
    }

    // ——— Lua 环境 ———

    private fun ownerOf(owner: String): Owner = synchronized(lock) {
        owners.getOrPut(owner) { Owner(owner) }
    }

    /**
     * 建立一份受控环境。
     *
     * 只装基础 / 表 / 字符串 / 数学 / 协程 / bit32；文件与包加载入口全部置空，
     * 再用 Host 版本替换 `require` / `print` / `json` / `log` 等全局。
     */
    private fun createGlobals(
        owner: Owner,
        moduleCache: MutableMap<String, LuaValue>,
        scriptName: () -> String?,
    ): Globals {
        // standardGlobals 才有 Loader / 编译器；随后把文件与包入口全部摘掉
        val globals = JsePlatform.standardGlobals()
        listOf("dofile", "loadfile", "package", "io", "os", "debug", "luajava")
            .forEach { globals.set(it, LuaValue.NIL) }

        globals.set(
            "require",
            object : VarArgFunction() {
                override fun invoke(args: Varargs): Varargs {
                    val key = args.arg(1).tojstring()
                    moduleCache[key]?.let { return it }
                    val source = synchronized(lock) { owner.modules[key] }
                        ?: throw LuaError("module not found: $key")
                    var result = globals.load(source, "@$key").call().arg1()
                    if (result.isnil()) result = LuaValue.TRUE
                    moduleCache[key] = result
                    return result
                }
            },
        )

        globals.set(
            "print",
            object : VarArgFunction() {
                override fun invoke(args: Varargs): Varargs {
                    val parts = ArrayList<String>(args.narg())
                    for (index in 1..args.narg()) parts += args.arg(index).tojstring()
                    appendLog(owner, 2, parts.joinToString("\t"))
                    return LuaValue.NONE
                }
            },
        )

        val log = LuaTable()
        listOf("trace" to 0, "debug" to 1, "info" to 2, "warn" to 3, "error" to 4).forEach { (name, level) ->
            log.set(
                name,
                object : VarArgFunction() {
                    override fun invoke(args: Varargs): Varargs {
                        appendLog(owner, level, args.arg(1).tojstring())
                        return LuaValue.NONE
                    }
                },
            )
        }
        globals.set("log", log)

        val metrics = LuaTable()
        metrics.set(
            "inc",
            object : VarArgFunction() {
                override fun invoke(args: Varargs): Varargs {
                    val name = args.arg(1).checkjstring()
                    val delta = if (args.arg(2).isnumber()) args.arg(2).todouble() else 1.0
                    synchronized(lock) {
                        owner.metrics[name] = (owner.metrics[name] ?: 0.0) + delta
                    }
                    return LuaValue.NONE
                }
            },
        )
        globals.set("metrics", metrics)

        val shared = LuaTable()
        shared.set(
            "get",
            object : VarArgFunction() {
                override fun invoke(args: Varargs): Varargs =
                    LuaValue.valueOf(synchronized(lock) { sharedValue(owner, args.arg(1).checkjstring()) } ?: return LuaValue.NIL)
            },
        )
        shared.set(
            "set",
            object : VarArgFunction() {
                override fun invoke(args: Varargs): Varargs {
                    val key = args.arg(1).checkjstring()
                    val value = args.arg(2)
                    val ttl = if (args.arg(3).isnumber()) args.arg(3).toint() else 0
                    synchronized(lock) {
                        if (value.isnil()) {
                            owner.shared.remove(key)
                        } else {
                            owner.shared[key] = SharedValue(
                                value = value.todouble(),
                                expiresAtMs = if (ttl > 0) System.currentTimeMillis() + ttl * 1000L else 0L,
                            )
                        }
                    }
                    return LuaValue.NONE
                }
            },
        )
        shared.set(
            "incr",
            object : VarArgFunction() {
                override fun invoke(args: Varargs): Varargs {
                    val key = args.arg(1).checkjstring()
                    val delta = if (args.arg(2).isnumber()) args.arg(2).todouble() else 1.0
                    val ttl = if (args.arg(3).isnumber()) args.arg(3).toint() else 0
                    val result = synchronized(lock) {
                        val entry = owner.shared[key]
                        if (entry == null || expired(entry)) {
                            owner.shared[key] = SharedValue(
                                value = delta,
                                expiresAtMs = if (ttl > 0) System.currentTimeMillis() + ttl * 1000L else 0L,
                            )
                            delta
                        } else {
                            entry.value += delta
                            entry.expiresAtMs = if (ttl > 0) System.currentTimeMillis() + ttl * 1000L else 0L
                            entry.value
                        }
                    }
                    return LuaValue.valueOf(result)
                }
            },
        )
        globals.set("shared", shared)

        val jsonLib = LuaTable()
        jsonLib.set(
            "encode",
            object : VarArgFunction() {
                override fun invoke(args: Varargs): Varargs = LuaValue.valueOf(luaToJson(args.arg(1)).toString())
            },
        )
        jsonLib.set(
            "decode",
            object : VarArgFunction() {
                override fun invoke(args: Varargs): Varargs {
                    val text = args.arg(1)
                    if (text.isnil()) return LuaValue.NIL
                    val raw = text.tojstring()
                    if (raw.isEmpty()) return LuaValue.NIL
                    return runCatching { elemToLua(json.parseToJsonElement(raw)) }.getOrElse { LuaValue.NIL }
                }
            },
        )
        globals.set("json", jsonLib)

        val msg = LuaTable()
        msg.set(
            "post",
            object : VarArgFunction() {
                override fun invoke(args: Varargs): Varargs {
                    val target = args.arg(1).checkjstring()
                    val channel = if (args.arg(2).isstring()) args.arg(2).tojstring() else "default"
                    val payload = luaToJson(args.arg(3)).toString()
                    val accepted = synchronized(lock) {
                        if (owner.outbox.size >= MAX_OUTBOX) {
                            owner.outboxDrops++
                            false
                        } else {
                            owner.outbox.addLast(
                                OutboxMessage(owner.id, scriptName(), target, channel, payload),
                            )
                            true
                        }
                    }
                    return LuaValue.valueOf(accepted)
                }
            },
        )
        globals.set("msg", msg)

        return globals
    }

    private fun appendLog(owner: Owner, level: Int, message: String) {
        synchronized(lock) {
            // 与 Native 一致：单 owner 日志队列不设硬上限，由 Host 定时 drain
            owner.logs.addLast(LogEntry(owner.id, level, message))
        }
    }

    private fun recordCall(owner: Owner, ok: Boolean, timeout: Boolean) {
        synchronized(lock) {
            owner.calls++
            if (!ok) owner.errors++
            if (timeout) owner.timeouts++
        }
    }

    private fun sharedValue(owner: Owner, key: String): Double? {
        val entry = owner.shared[key] ?: return null
        if (expired(entry)) {
            owner.shared.remove(key)
            return null
        }
        return entry.value
    }

    private fun expired(entry: SharedValue): Boolean =
        entry.expiresAtMs != 0L && entry.expiresAtMs <= System.currentTimeMillis()

    // ——— JSON ↔ Lua ———

    private fun parsePayload(text: String): JsonElement =
        runCatching { json.parseToJsonElement(text) }.getOrElse { JsonNull }

    private fun elemToLua(element: JsonElement): LuaValue = when (element) {
        is JsonNull -> LuaValue.NIL
        is JsonPrimitive -> when {
            element.isString -> LuaValue.valueOf(element.content)
            element.booleanOrNull != null -> LuaValue.valueOf(element.booleanOrNull == true)
            else -> {
                val long = element.longOrNull
                if (long != null && long in Int.MIN_VALUE..Int.MAX_VALUE) {
                    LuaValue.valueOf(long.toInt())
                } else {
                    LuaValue.valueOf(element.doubleOrNull ?: 0.0)
                }
            }
        }

        is JsonArray -> LuaTable().also { table ->
            element.forEachIndexed { index, value -> table.set(index + 1, elemToLua(value)) }
        }

        is JsonObject -> LuaTable().also { table ->
            element.forEach { (key, value) -> table.set(key, elemToLua(value)) }
        }
    }

    private fun luaToJson(value: LuaValue): JsonElement = when {
        value.isnil() -> JsonNull
        value.isboolean() -> JsonPrimitive(value.toboolean())
        value.isnumber() -> if (value.isint()) JsonPrimitive(value.toint()) else JsonPrimitive(value.todouble())
        value.isstring() -> JsonPrimitive(value.tojstring())
        value.istable() -> tableToJson(value.checktable())
        else -> JsonPrimitive(value.tojstring())
    }

    private fun tableToJson(table: LuaTable): JsonElement {
        val entries = mutableListOf<Pair<LuaValue, LuaValue>>()
        var key: LuaValue = LuaValue.NIL
        while (true) {
            key = table.next(key).arg1()
            if (key.isnil()) break
            entries += key to table.get(key)
        }
        // 与 Native 的 json.lua 一致：空表按数组输出
        if (entries.isEmpty()) return JsonArray(emptyList())
        val array = entries.all { (key, _) -> key.isint() && key.toint() in 1..entries.size } &&
            entries.mapTo(mutableSetOf()) { it.first.toint() }.size == entries.size
        return if (array) {
            buildJsonArray {
                entries.sortedBy { it.first.toint() }.forEach { add(luaToJson(it.second)) }
            }
        } else {
            buildJsonObject {
                entries.forEach { (key, value) -> put(key.tojstring(), luaToJson(value)) }
            }
        }
    }

    private val LEVEL_NAMES = arrayOf("TRACE", "DEBUG", "INFO", "WARN", "ERROR")
}
