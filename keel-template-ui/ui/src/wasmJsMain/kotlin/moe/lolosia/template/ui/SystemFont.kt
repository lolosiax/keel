@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package moe.lolosia.template.ui

import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.platform.Font
import kotlinx.browser.window
import moe.lolosia.keel.ui.KeelUiFonts

/** 载入通用 WebView2 壳提供的系统中文字体，避免 Compose wasm 把中文画成豆腐块。 */
suspend fun loadSystemFont(): FontFamily? = runCatching {
    val bytes = KeelUiFonts.fetchSystemFont(window.location.search) ?: return@runCatching null
    FontFamily(Font("keel-system", bytes))
}.getOrNull()
