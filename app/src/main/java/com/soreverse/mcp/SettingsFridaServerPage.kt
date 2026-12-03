// SPDX-License-Identifier: AGPL-3.0-or-later
package com.soreverse.mcp

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.soreverse.mcp.core.FridaServerManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * frida-server 的导入与部署页。
 *
 * 这条链路存在的理由：FridaBridge 连的是 127.0.0.1:27042，但 App 本身不负责
 * 让那个端口上有人监听。root 设备上把 frida-server 推到 /data/local/tmp、
 * chmod、起后台进程、再确认端口通——每一步都容易出错，而且报错信息通常只有
 * "connection refused"。这一页把这些步骤收成两个按钮。
 */
@Composable
internal fun SettingsFridaServerPage(t: UiText) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf(JSONObject()) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }

    fun refresh() {
        scope.launch {
            status = withContext(Dispatchers.IO) {
                runCatching { FridaServerManager(context).status() }
                    .getOrElse { JSONObject().put("ok", false).put("error", it.message.orEmpty()) }
            }
        }
    }

    LaunchedEffect(Unit) { refresh() }

    val picker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true
        message = ""
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val stream = context.contentResolver.openInputStream(uri)
                        ?: error("cannot open the selected file")
                    stream.use { FridaServerManager(context).importFrom(it) }
                }
            }
            busy = false
            message = result.fold(
                onSuccess = { "已导入 ${it.optLong("size")} 字节" },
                onFailure = { "导入失败：${it.message.orEmpty()}" }
            )
            refresh()
        }
    }

    PageScroll {
        GlassGroup {
            Column(Modifier.padding(14.dp)) {
                Text(
                    "Frida Server",
                    fontWeight = FontWeight.SemiBold,
                    style = MaterialTheme.typography.titleMedium
                )
                Text(
                    if (t.zh) {
                        "Frida 通道连接本机 127.0.0.1:27042，需要设备上已有 frida-server 在运行。" +
                            "这一页负责把你选定的二进制推送到 /data/local/tmp 并启动，不内置任何 frida-server。"
                    } else {
                        "The Frida bridge connects to 127.0.0.1:27042 and expects frida-server to be running. " +
                            "This page pushes a binary you pick into /data/local/tmp and starts it; nothing is bundled."
                    },
                    modifier = Modifier.padding(top = 8.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall
                )
                Text(
                    when (status.optString("source")) {
                        "imported" -> if (t.zh) "当前来源：自定义导入" else "Source: imported binary"

                        "builtin" -> (if (t.zh) "当前来源：内置官方版 " else "Source: builtin ") +
                            status.optString("builtinVersion")

                        else -> if (t.zh) "当前来源：无可用二进制" else "Source: none"
                    },
                    modifier = Modifier.padding(top = 8.dp),
                    color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.bodySmall
                )
                StatusLine(
                    if (t.zh) "自定义导入" else "Custom import",
                    status.optBoolean("imported")
                )
                StatusLine(if (t.zh) "Root 可用" else "Root available", status.optBoolean("root"))
                StatusLine(if (t.zh) "进程在跑" else "Process running", status.optBoolean("running"))
                StatusLine(
                    if (t.zh) "27042 可达" else "27042 reachable",
                    status.optBoolean("reachable")
                )
                if (status.optBoolean("imported")) {
                    Text(
                        "${status.optLong("importedSize")} bytes",
                        modifier = Modifier.padding(top = 6.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
            GroupDivider()
            Column(Modifier.padding(14.dp)) {
                PrimaryActionButton(
                    if (t.zh) "选择 frida-server 文件" else "Pick frida-server binary",
                    { picker.launch(arrayOf("*/*")) },
                    Modifier.fillMaxWidth()
                )
                SecondaryActionButton(
                    if (t.zh) "部署并启动" else "Deploy and start",
                    {
                        if (busy) return@SecondaryActionButton
                        busy = true
                        message = ""
                        scope.launch {
                            val result = withContext(Dispatchers.IO) {
                                runCatching { FridaServerManager(context).deploy() }
                                    .getOrElse {
                                        JSONObject().put("ok", false)
                                            .put("code", "ERROR")
                                            .put("message", it.message.orEmpty())
                                    }
                            }
                            busy = false
                            message = when {
                                !result.optBoolean("ok") &&
                                    result.optString("code").isNotBlank() ->
                                    "${result.optString("code")}: ${result.optString("message")}".trim()

                                result.optBoolean("reachable") ->
                                    if (t.zh) "已启动，27042 可达" else "Started; 27042 is reachable"

                                else ->
                                    if (t.zh) {
                                        "进程起了但端口不通：多半是 frida-server 与设备 ABI 不匹配，" +
                                            "或 su 会话退出时进程被回收"
                                    } else {
                                        "Process started but the port is closed: likely an ABI mismatch " +
                                            "or the process was reaped with the su session"
                                    }
                            }
                            refresh()
                        }
                    },
                    Modifier.fillMaxWidth().padding(top = 10.dp)
                )
                SecondaryActionButton(
                    if (t.zh) "停止 frida-server" else "Stop frida-server",
                    {
                        scope.launch {
                            message = withContext(Dispatchers.IO) {
                                runCatching { FridaServerManager(context).stop() }
                                    .getOrElse { JSONObject().put("ok", false) }
                                if (t.zh) "已发送停止请求" else "Stop requested"
                            }
                            refresh()
                        }
                    },
                    Modifier.fillMaxWidth().padding(top = 10.dp)
                )
                if (busy) {
                    Text(
                        if (t.zh) "处理中…" else "Working…",
                        modifier = Modifier.padding(top = 10.dp),
                        color = MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                if (message.isNotBlank()) {
                    Text(
                        message,
                        modifier = Modifier.padding(top = 10.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        }
    }
}

@Composable
private fun StatusLine(label: String, on: Boolean) {
    Row(Modifier.padding(top = 6.dp)) {
        Text(
            if (on) "● " else "○ ",
            color = if (on) statusSuccess() else MaterialTheme.colorScheme.outline,
            style = MaterialTheme.typography.bodySmall
        )
        Text(label, style = MaterialTheme.typography.bodySmall)
    }
}
