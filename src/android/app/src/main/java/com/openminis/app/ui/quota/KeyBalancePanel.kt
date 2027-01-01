package com.openminis.app.ui.quota

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.openminis.app.data.model.ProviderType
import com.openminis.app.data.model.maskApiKey
import com.openminis.app.network.NetworkRuntime
import com.openminis.app.quota.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.DecimalFormat

internal fun balanceBase(type: ProviderType, base: String?): String = base?.trim()?.takeIf { it.isNotBlank() } ?: when (type) {
    ProviderType.openRouter -> "https://openrouter.ai"
    else -> ""
}

private val probes = java.util.concurrent.ConcurrentHashMap<String, KeyBalanceProbe>()

@Composable
internal fun KeyBalancePanel(
    base: String, keys: List<String>, id: String? = null,
    results: MutableMap<String, KeyBalance>? = null,
    onResult: (String, KeyBalance) -> Unit = { _, _ -> },
) {
    if (keys.isEmpty()) return
    if (base.isBlank()) {
        Text("该服务商不支持普通 Key 查询余额，请前往控制台", Modifier.padding(16.dp), style = MaterialTheme.typography.bodySmall)
        return
    }
    key(base, keys) {
        val balances = results ?: remember { mutableStateMapOf<String, KeyBalance>() }
        val scope = rememberCoroutineScope()
        val probe = remember(id) { probes.computeIfAbsent(id.orEmpty()) {
            KeyBalanceProbe(QuotaOkHttpTransport(id?.let { NetworkRuntime.providerTag(it) }))
        } }
        var running by remember { mutableStateOf(false) }
        var custom by remember { mutableStateOf(false) }
        val fields = remember { mutableStateListOf("", "", "", "", "") }
        val mapping = if (custom) BalanceMapping(fields[0], fields[1], fields[2], fields[3], fields[4]) else null
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(enabled = !running && mapping?.valid() != false, onClick = {
                    running = true
                    scope.launch {
                        try {
                            val force = balances.isNotEmpty()
                            for (k in keys) {
                                val result = probe.query(base, k, force = force, custom = mapping)
                                balances[k] = result
                                if (!result.error && mapping == null) onResult(k, result)
                                if (result.scope.contains("限流")) break
                            }
                        } finally { running = false }
                    }
                }) { Text(if (running) "查询中…" else if (balances.isEmpty()) "查询 Key 余额" else "刷新余额") }
                TextButton(enabled = !running, onClick = { custom = !custom; balances.clear() }) {
                    Text(if (custom) "自动识别" else "自定义接口")
                }
            }
            if (custom) {
                listOf("同站路径，如 /api/quota", "剩余 · data.balance", "已用字段（可选）", "总额字段（可选）", "币种字段（可选）").forEachIndexed { i, label ->
                    OutlinedTextField(value = fields[i], onValueChange = { fields[i] = it.trim(); balances.clear() },
                        modifier = Modifier.fillMaxWidth(), singleLine = true, enabled = !running, label = { Text(label) })
                }
            }
            if (results == null) for ((i, k) in keys.withIndex()) {
                balances[k]?.let { KeyBalanceLine(it, if (keys.size == 1) "" else "${i+1}. ${k.maskApiKey()} · ") }
            }
        }
    }
}

@Composable
internal fun KeyBalanceLine(result: KeyBalance, prefix: String = "") {
    var age by remember(result) { mutableStateOf(0L) }
    LaunchedEffect(result) {
        while (true) {
            age = (System.currentTimeMillis() - result.timestamp).coerceAtLeast(0) / 60_000
            delay(15_000)
        }
    }
    val text = remember(result, age, prefix) {
        val fmt = DecimalFormat("#,##0.######")
        buildString {
            append(prefix + result.scope)
            result.remaining?.let { append(" · ${fmt.format(it)} ${result.unit}") }
            result.used?.let { append(" · 已用 ${fmt.format(it)} ${result.unit}") }
            result.total?.let { append(" / ${fmt.format(it)}") }
            if (result.note.isNotBlank()) append(" · ${result.note}")
            if (!result.error) append(if (age == 0L) " · 刚刚更新" else " · $age 分钟前")
        }
    }
    Text(text, style = MaterialTheme.typography.bodySmall, color = when {
        age > 0 -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f)
        result.error || result.low -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.primary
    })
}
