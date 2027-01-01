package com.openminis.app.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.openminis.app.R
import com.openminis.app.data.model.ApiKeyPoolConfig
import com.openminis.app.data.model.ApiKeyPoolEntry
import com.openminis.app.data.model.KeyRotationStrategy
import com.openminis.app.data.model.maskApiKey
import com.openminis.app.data.repository.ProviderRepository
import com.openminis.app.ui.components.LiftSheet
import com.openminis.app.ui.components.ModelPickerHeader

@Composable
internal fun ApiKeyPoolRow(
    repository: ProviderRepository,
    instanceId: String,
    onClick: () -> Unit,
) {
    val pool = repository.loadApiKeyPool(instanceId)
    val summary = if (pool == null || pool.entries.isEmpty()) {
        "未导入"
    } else {
        "${pool.entries.count { it.enabled }}/${pool.entries.size} 已启用"
    }
    SettingsRow(
        title = "多 Key 轮询",
        subtitle = summary,
        onClick = onClick,
        showDivider = false,
    )
}

@Composable
internal fun ApiKeyPoolSheet(
    repository: ProviderRepository,
    instanceId: String,
    initial: ApiKeyPoolConfig?,
    onSave: (ApiKeyPoolConfig) -> Unit,
    onDismiss: () -> Unit,
) {
    var draft by remember { mutableStateOf(initial ?: ApiKeyPoolConfig()) }
    var page by remember { mutableStateOf(0) }
    var input by remember { mutableStateOf("") }
    val dirty = draft != (initial ?: ApiKeyPoolConfig()) || input.isNotBlank()
    var showDeleteAll by remember { mutableStateOf(false) }
    var confirmDiscard by remember { mutableStateOf(false) }
    var editingKey by remember { mutableStateOf<String?>(null) }
    var editedValue by remember { mutableStateOf("") }
    val balances = remember { androidx.compose.runtime.mutableStateMapOf<String, com.openminis.app.quota.KeyBalance>() }
    val clipboard = LocalClipboardManager.current
    fun interceptDismiss(): Boolean {
        if (dirty) confirmDiscard = true
        return dirty
    }
    fun saveAndClose() {
        val imported = input.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val merged = (draft.entries + imported.map { ApiKeyPoolEntry(it) })
            .distinctBy { it.key }
        onSave(draft.copy(entries = merged))
        onDismiss()
    }

    LiftSheet(
        onDismiss = onDismiss,
        interceptDismiss = ::interceptDismiss,
        heightFraction = 0.9f,
    ) { close ->
        val dismiss: () -> Unit = { if (!interceptDismiss()) close(onDismiss) }
        ModelPickerHeader(
            title = "多 Key 轮询", close = close, onDismiss = onDismiss,
            requestDismiss = dismiss,
            leading = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = dismiss) { Icon(Icons.Default.Close, "关闭") }
                    if (page == 1 && draft.entries.isNotEmpty()) {
                        val allEnabled = draft.entries.all { it.enabled }
                        TextButton(onClick = {
                            draft = draft.copy(entries = draft.entries.map { it.copy(enabled = !allEnabled) })
                        }) { Text(if (allEnabled) "取消全选" else "全选") }
                    }
                }
            },
            onDone = ::saveAndClose,
        )
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
            listOf("新增 Key", "Key 管理").forEachIndexed { index, label ->
                SegmentedButton(
                    selected = page == index, onClick = { page = index },
                    shape = SegmentedButtonDefaults.itemShape(index, 2),
                    modifier = Modifier.weight(1f),
                ) { Text(label) }
            }
        }
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (page == 0) {
                item {
                    OutlinedTextField(
                        value = input,
                        onValueChange = { input = it },
                        modifier = Modifier.fillMaxWidth().height(220.dp),
                        placeholder = { Text("一行一个 Key") },
                        label = { Text("API Key") },
                        visualTransformation = PasswordVisualTransformation(),
                    )
                    Spacer(Modifier.height(8.dp))
                    Text("已识别 ${input.lineSequence().count { it.trim().isNotEmpty() }} 个 Key", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } else {
                item {
                    Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("轮询策略", style = MaterialTheme.typography.titleSmall)
                            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                                listOf(KeyRotationStrategy.rotate to "轮流", KeyRotationStrategy.sequential to "用完再换", KeyRotationStrategy.order to "按顺序").forEachIndexed { index, (strategy, label) ->
                                    SegmentedButton(
                                        selected = draft.strategy == strategy,
                                        onClick = { draft = draft.copy(strategy = strategy) },
                                        shape = SegmentedButtonDefaults.itemShape(index, 3),
                                        modifier = Modifier.weight(1f),
                                    ) { Text(label, maxLines = 1) }
                                }
                            }
                        }
                    }
                    repository.instance(instanceId)?.let { instance ->
                        com.openminis.app.ui.quota.KeyBalancePanel(
                            com.openminis.app.ui.quota.balanceBase(instance.providerType, instance.customBaseURL),
                            draft.entries.map { it.key }, instanceId, balances,
                        ) { key, result ->
                            val pool = repository.loadApiKeyPool(instanceId)
                            if (pool != null && result.remaining != null) repository.apiKeyPoolRuntime(instanceId, pool)
                                .balance(key, result.remaining, result.unit == "USD", result.reset)
                        }
                    }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("${draft.entries.count { it.enabled }}/${draft.entries.size} 已启用", Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant)
                        IconButton(onClick = { showDeleteAll = true }) {
                            Icon(Icons.Default.Delete, "删除全部", tint = MaterialTheme.colorScheme.error)
                        }
                    }
                }
                itemsIndexed(draft.entries, key = { _, entry -> entry.key }) { index, entry ->
                    var menu by remember(entry.key) { mutableStateOf(false) }
                    Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                        Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 4.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("${index + 1}. ${entry.key.maskApiKey()}", style = MaterialTheme.typography.bodyMedium)
                                balances[entry.key]?.let { com.openminis.app.ui.quota.KeyBalanceLine(it) }
                                Text(if (entry.enabled) "已启用" else "已停用", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Box {
                                IconButton(onClick = { menu = true }) { Icon(Icons.Default.Settings, "Key 设置") }
                                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                                    DropdownMenuItem(text = { Text("编辑 Key") }, onClick = {
                                        editedValue = entry.key
                                        editingKey = entry.key
                                        menu = false
                                    })
                                    DropdownMenuItem(text = { Text("复制 Key") }, onClick = {
                                        clipboard.setText(AnnotatedString(entry.key)); menu = false
                                    })
                                    DropdownMenuItem(text = { Text("删除 Key") }, onClick = {
                                        draft = draft.copy(entries = draft.entries.filterNot { it.key == entry.key }); menu = false
                                    })
                                }
                            }
                            Box(
                                Modifier.size(30.dp)
                                    .clip(CircleShape)
                                    .background(if (entry.enabled) MaterialTheme.colorScheme.primary else Color.Transparent, CircleShape)
                                    .border(1.5.dp, if (entry.enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline, CircleShape)
                                    .clickable { draft = draft.copy(entries = draft.entries.map { if (it.key == entry.key) it.copy(enabled = !it.enabled) else it }) },
                                contentAlignment = Alignment.Center,
                            ) {
                                if (entry.enabled) Icon(Icons.Default.Check, "已启用", tint = Color.White, modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                }
                if (draft.entries.isEmpty()) item { Text("暂无 Key", color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
        }
    }
    val validEdit = editedValue.trim().isNotEmpty() && editedValue.trim().none { it.isWhitespace() } &&
        draft.entries.none { it.key == editedValue.trim() && it.key != editingKey }
    if (editingKey != null) AlertDialog(
        onDismissRequest = { editingKey = null },
        title = { Text("编辑 Key") },
        text = {
            OutlinedTextField(
                value = editedValue,
                isError = !validEdit,
                supportingText = { if (!validEdit) Text("Key 不能为空、含空格或与已有 Key 重复") },
                onValueChange = { editedValue = it },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                label = { Text("API Key") },
            )
        },
        confirmButton = { TextButton(enabled = validEdit, onClick = {
            val old = editingKey
            val next = editedValue.trim()
            if (old != null && next.isNotEmpty() && draft.entries.none { it.key == next && it.key != old }) {
                draft = draft.copy(entries = draft.entries.map { if (it.key == old) it.copy(key = next) else it })
            }
            editingKey = null
        }) { Text("保存") } },
        dismissButton = { TextButton(onClick = { editingKey = null }) { Text("取消") } },
    )
    if (showDeleteAll) AlertDialog(
        onDismissRequest = { showDeleteAll = false },
        title = { Text("删除全部 Key") },
        text = { Text("确认删除全部 Key？删除后服务商回退使用凭证里的单个 API Key。") },
        confirmButton = { TextButton(onClick = { draft = draft.copy(entries = emptyList()); showDeleteAll = false }) { Text("确认删除") } },
        dismissButton = { TextButton(onClick = { showDeleteAll = false }) { Text("取消") } },
    )
    if (confirmDiscard) AlertDialog(
        onDismissRequest = { confirmDiscard = false },
        title = { Text("放弃修改") },
        text = { Text("未保存的多 Key 修改将丢失。") },
        confirmButton = { TextButton(onClick = {
            confirmDiscard = false
            onDismiss()
        }) { Text("放弃") } },
        dismissButton = { TextButton(onClick = { confirmDiscard = false }) { Text("继续编辑") } },
    )
}
