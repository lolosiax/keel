package moe.lolosia.template.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.window.ComposeViewport
import kotlinx.browser.document
import moe.lolosia.keel.ui.KeelUiClient
import moe.lolosia.keel.ui.WasmUiTransport
import moe.lolosia.template.ui.api.TemplateUiApi
import moe.lolosia.template.ui.api.TemplateUiProxy

@OptIn(ExperimentalComposeUiApi::class)
fun main() {
    val api: TemplateUiApi = if (WasmUiTransport.available()) {
        TemplateUiProxy(
            KeelUiClient(
                transport = WasmUiTransport(),
                pluginId = "template-ui",
            ),
        )
    } else {
        MockTemplateUiApi()
    }
    ComposeViewport(document.body!!) {
        TemplateUiRoot(api)
    }
}

@Composable
private fun TemplateUiRoot(api: TemplateUiApi) {
    var fontFamily by remember { mutableStateOf<FontFamily?>(null) }
    LaunchedEffect(Unit) { fontFamily = loadSystemFont() }
    TemplateUiApp(api, fontFamily)
}
