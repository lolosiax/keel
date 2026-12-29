package moe.lolosia.template.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import moe.lolosia.template.ui.api.TemplateEchoRequest
import moe.lolosia.template.ui.api.TemplateState
import moe.lolosia.template.ui.api.TemplateUiApi

/**
 * 模板页面：Compose 代码直接以 suspend 调用面向 [TemplateUiApi] 接口编程，
 * 不关心底层是 WebView RPC 还是本地 Mock。
 */
@Composable
fun TemplateUiApp(api: TemplateUiApi, fontFamily: FontFamily? = null) {
    var state by remember { mutableStateOf(TemplateState("loading", 0)) }
    var input by remember { mutableStateOf("hello keel-ui") }
    var notice by remember { mutableStateOf("") }
    var pingText by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()

    suspend fun refresh() {
        state = api.state()
    }

    LaunchedEffect(Unit) {
        runCatching { refresh() }
            .onFailure { notice = "state failed: ${it.message}" }
        runCatching { pingText = api.ping() }
            .onFailure { notice = "ping failed: ${it.message}" }
    }

    MaterialTheme(typography = templateTypography(fontFamily)) {
        Column(
            modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("keel-template-ui", style = MaterialTheme.typography.headlineSmall)
            Text("${state.title} · count=${state.count} · ping=${pingText.ifBlank { "-" }}")

            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("message") },
            )

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    scope.launch {
                        runCatching {
                            val reply = api.echo(TemplateEchoRequest(input))
                            notice = "echo=\"${reply.message}\" length=${reply.length}"
                            refresh()
                        }.onFailure { notice = "echo failed: ${it.message}" }
                    }
                }) { Text("Echo") }

                OutlinedButton(onClick = {
                    scope.launch {
                        runCatching {
                            api.reset()
                            refresh()
                            notice = "state reset"
                        }.onFailure { notice = "reset failed: ${it.message}" }
                    }
                }) { Text("Reset") }
            }

            if (notice.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(notice, color = MaterialTheme.colorScheme.secondary)
            }
            Text(
                "此页面由 keel-ui 公共协议与 keel-ui-ksp 生成代理驱动；未检测到 WebView 桥时退回本地 Mock。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.align(Alignment.Start),
            )
        }
    }
}

/** 与下游项目一致：把载入的系统字体应用到 Material3 的全部文字样式。 */
private fun templateTypography(fontFamily: FontFamily?): Typography {
    if (fontFamily == null) return Typography()
    val base = Typography()
    return Typography(
        displayLarge = base.displayLarge.copy(fontFamily = fontFamily),
        displayMedium = base.displayMedium.copy(fontFamily = fontFamily),
        displaySmall = base.displaySmall.copy(fontFamily = fontFamily),
        headlineLarge = base.headlineLarge.copy(fontFamily = fontFamily),
        headlineMedium = base.headlineMedium.copy(fontFamily = fontFamily),
        headlineSmall = base.headlineSmall.copy(fontFamily = fontFamily),
        titleLarge = base.titleLarge.copy(fontFamily = fontFamily),
        titleMedium = base.titleMedium.copy(fontFamily = fontFamily),
        titleSmall = base.titleSmall.copy(fontFamily = fontFamily),
        bodyLarge = base.bodyLarge.copy(fontFamily = fontFamily),
        bodyMedium = base.bodyMedium.copy(fontFamily = fontFamily),
        bodySmall = base.bodySmall.copy(fontFamily = fontFamily),
        labelLarge = base.labelLarge.copy(fontFamily = fontFamily),
        labelMedium = base.labelMedium.copy(fontFamily = fontFamily),
        labelSmall = base.labelSmall.copy(fontFamily = fontFamily),
    )
}
