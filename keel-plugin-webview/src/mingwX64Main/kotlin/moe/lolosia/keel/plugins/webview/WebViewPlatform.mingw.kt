package moe.lolosia.keel.plugins.webview

import keel.webview.keel_webview_config
import kotlinx.cinterop.*
import platform.windows.FreeLibrary
import platform.windows.GetFullPathNameW
import platform.windows.GetProcAddress
import platform.windows.HMODULE
import platform.windows.LoadLibraryExW

@OptIn(ExperimentalForeignApi::class)
private fun nativeOnMessage(text: CPointer<ByteVar>?, @Suppress("UNUSED_PARAMETER") user: COpaquePointer?) {
    val value = text?.toKString().orEmpty()
    if (value.isNotEmpty()) WebViewBridge.onRawMessage(value)
}

@OptIn(ExperimentalForeignApi::class)
private object WebViewDll {

    private var module: HMODULE? = null
    private var startFn: CPointer<CFunction<(CPointer<keel_webview_config>?) -> Int>>? = null
    private var stopFn: CPointer<CFunction<() -> Int>>? = null
    private var isRunningFn: CPointer<CFunction<() -> Int>>? = null
    private var showFn: CPointer<CFunction<() -> Int>>? = null
    private var sendFn: CPointer<CFunction<(CPointer<ByteVar>?) -> Int>>? = null
    private var lastErrorFn: CPointer<CFunction<() -> CPointer<ByteVar>?>>? = null
    private var clearResourcesFn: CPointer<CFunction<() -> Int>>? = null
    private var addResourceFn: CPointer<CFunction<(CPointer<ByteVar>?, CPointer<UByteVar>?, Int) -> Int>>? = null

    fun ensureLoaded(nativeDir: String): Boolean {
        if (module != null) return true
        val path = absolutePath("$nativeDir\\keel_webview.dll")
        val loaded = LoadLibraryExW(
            path,
            null,
            LOAD_LIBRARY_SEARCH_DLL_LOAD_DIR or LOAD_LIBRARY_SEARCH_DEFAULT_DIRS,
        ) ?: return false
        val start = GetProcAddress(loaded, "keel_webview_start")
            ?.reinterpret<CFunction<(CPointer<keel_webview_config>?) -> Int>>()
        val stop = GetProcAddress(loaded, "keel_webview_stop")
            ?.reinterpret<CFunction<() -> Int>>()
        val isRunning = GetProcAddress(loaded, "keel_webview_is_running")
            ?.reinterpret<CFunction<() -> Int>>()
        val show = GetProcAddress(loaded, "keel_webview_show")
            ?.reinterpret<CFunction<() -> Int>>()
        val send = GetProcAddress(loaded, "keel_webview_send")
            ?.reinterpret<CFunction<(CPointer<ByteVar>?) -> Int>>()
        val lastError = GetProcAddress(loaded, "keel_webview_last_error")
            ?.reinterpret<CFunction<() -> CPointer<ByteVar>?>>()
        val clearResources = GetProcAddress(loaded, "keel_webview_clear_resources")
            ?.reinterpret<CFunction<() -> Int>>()
        val addResource = GetProcAddress(loaded, "keel_webview_add_resource")
            ?.reinterpret<CFunction<(CPointer<ByteVar>?, CPointer<UByteVar>?, Int) -> Int>>()
        if (start == null || stop == null || isRunning == null || show == null ||
            send == null || lastError == null || clearResources == null || addResource == null
        ) {
            FreeLibrary(loaded)
            return false
        }
        module = loaded
        startFn = start
        stopFn = stop
        isRunningFn = isRunning
        showFn = show
        sendFn = send
        lastErrorFn = lastError
        clearResourcesFn = clearResources
        addResourceFn = addResource
        return true
    }

    fun setResources(nativeDir: String, resources: Map<String, ByteArray>): Boolean {
        if (!ensureLoaded(nativeDir)) return false
        clearResourcesFn?.invoke()
        resources.forEach { (path, bytes) ->
            memScoped {
                val pathValue = path.cstr.ptr
                if (bytes.isEmpty()) {
                    addResourceFn?.invoke(pathValue, null, 0)
                } else {
                    bytes.usePinned { pinned ->
                        addResourceFn?.invoke(
                            pathValue,
                            pinned.addressOf(0).reinterpret<UByteVar>(),
                            bytes.size,
                        )
                    }
                }
            }
        }
        return true
    }

    fun start(config: WebViewStartConfig): Int = memScoped {
        if (!ensureLoaded(config.nativeDir)) return -1
        val native = alloc<keel_webview_config>()
        native.data_dir = config.dataDir.cstr.ptr
        native.title = config.title.cstr.ptr
        native.width = 1120
        native.height = 760
        native.min_width = 860
        native.min_height = 600
        native.enable_devtools = if (config.enableDevtools) 1 else 0
        native.reserved = 0
        native.on_message = staticCFunction(::nativeOnMessage)
        native.on_message_user = null
        startFn?.invoke(native.ptr) ?: -1
    }

    fun stop(): Int {
        val fn = stopFn ?: return -1
        val result = fn()
        module?.let { FreeLibrary(it) }
        module = null
        startFn = null
        stopFn = null
        isRunningFn = null
        showFn = null
        sendFn = null
        lastErrorFn = null
        clearResourcesFn = null
        addResourceFn = null
        return result
    }

    fun show(): Int = showFn?.invoke() ?: -1

    fun isRunning(): Boolean = (isRunningFn?.invoke() ?: 0) != 0

    fun send(text: String): Int = memScoped {
        sendFn?.invoke(text.cstr.ptr) ?: -1
    }

    fun lastError(): String = lastErrorFn?.invoke()?.toKString().orEmpty()

    private fun absolutePath(path: String): String {
        val required = GetFullPathNameW(path, 0u, null, null)
        if (required == 0u) return path
        return memScoped {
            val buffer = allocArray<UShortVar>(required.toInt() + 1)
            val written = GetFullPathNameW(path, required + 1u, buffer, null)
            if (written == 0u) path else buffer.toKString()
        }
    }

    private const val LOAD_LIBRARY_SEARCH_DLL_LOAD_DIR = 0x00000100u
    private const val LOAD_LIBRARY_SEARCH_DEFAULT_DIRS = 0x00001000u
}

@OptIn(ExperimentalForeignApi::class)
internal actual object WebViewPlatform {

    actual fun setResources(nativeDir: String, resources: Map<String, ByteArray>) {
        check(WebViewDll.setResources(nativeDir, resources)) { "无法加载 keel_webview.dll" }
    }

    actual fun start(config: WebViewStartConfig): Int = WebViewDll.start(config)

    actual fun stop(): Int = WebViewDll.stop()

    actual fun show(): Int = WebViewDll.show()

    actual fun isRunning(): Boolean = WebViewDll.isRunning()

    actual fun send(text: String): Int = WebViewDll.send(text)

    actual fun lastError(): String = WebViewDll.lastError()
}
