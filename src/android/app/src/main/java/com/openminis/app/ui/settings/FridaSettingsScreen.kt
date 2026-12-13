package com.openminis.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.openminis.app.R
import com.openminis.app.sandbox.FridaManager
import com.openminis.app.sandbox.FridaManager.Status
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Settings > Frida 设置：沙盒运行时诊断工具链的安装 / 启停 / 看门狗状态。
 * 结构对齐 EnvironmentVariablesScreen：一个 Screen + 顶层卡片区，无 Tab。
 */
@Composable
fun FridaSettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val state by FridaManager.state.collectAsState()
    var logText by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val enableLabel = stringResource(R.string.frida_settings_enable)
    val statusLabel = statusText(state)

    LaunchedEffect(Unit) {
        val log = File(FridaManager.fridaDir(context), "watchdog.log")
        logText = withContext(Dispatchers.IO) {
            try {
                if (log.exists()) {
                    // tail only: read the last 8KB instead of the whole file (T3 #1)
                    val bytes = log.readBytes()
                    val start = if (bytes.size > 8192) bytes.size - 8192 else 0
                    String(bytes, start, bytes.size - start).takeLast(4000)
                } else ""
            } catch (_: Exception) {
                ""
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = stringResource(R.string.frida_settings_title),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            OutlinedButton(onClick = onBack) { Text(stringResource(R.string.browser_settings_done)) }
        }

        Card(
            colors = CardDefaults.cardColors(),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.frida_settings_enable),
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            text = statusText(state),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (busy || state.status == Status.DOWNLOADING) {
                        CircularProgressIndicator(modifier = Modifier.height(20.dp))
                        Spacer(Modifier.width(10.dp))
                    }
                    Switch(
                        checked = state.status == Status.RUNNING,
                        onCheckedChange = { want ->
                            if (busy) return@Switch
                            busy = true
                            when {
                                want && state.status in listOf(Status.NOT_INSTALLED, Status.ERROR) -> {
                                    FridaManager.install(context) { ok, msg ->
                                        busy = false
                                        if (ok) FridaManager.start(context)
                                    }
                                }
                                want -> FridaManager.start(context)
                                else -> FridaManager.stop(context)
                            }
                        },
                        modifier = Modifier.semantics {
                            contentDescription = enableLabel + " — " + statusLabel
                        },
                    )
                }

                Text(
                    text = stringResource(R.string.frida_settings_version, state.version),
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (state.status == Status.DOWNLOADING) {
                    Text(
                        text = stringResource(R.string.frida_settings_progress, state.downloadProgress),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                if (state.lastError.isNotEmpty()) {
                    Text(
                        text = state.lastError,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                if (state.watchdogRestarts > 0) {
                    Text(
                        text = stringResource(R.string.frida_settings_restarts, state.watchdogRestarts),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { FridaManager.start(context) }, enabled = state.status == Status.READY) {
                        Text(stringResource(R.string.frida_settings_start))
                    }
                    OutlinedButton(
                        onClick = { FridaManager.stop(context) },
                        enabled = state.status == Status.RUNNING,
                    ) {
                        Text(stringResource(R.string.frida_settings_stop))
                    }
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.frida_settings_log_title),
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    text = logText.ifEmpty { stringResource(R.string.frida_settings_log_empty) },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun statusText(state: FridaManager.State): String = when (state.status) {
    Status.NOT_INSTALLED -> stringResource(R.string.frida_status_not_installed)
    Status.DOWNLOADING -> stringResource(R.string.frida_status_downloading)
    Status.READY -> stringResource(R.string.frida_status_ready)
    Status.RUNNING -> stringResource(R.string.frida_status_running)
    Status.STOPPED -> stringResource(R.string.frida_status_stopped)
    Status.ERROR -> stringResource(R.string.frida_status_error)
}
