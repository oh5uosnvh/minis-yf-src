package com.openminis.app.ui.settings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.openminis.app.R
import com.openminis.app.data.model.LLMModel
import com.openminis.app.data.model.ProviderInstance
import com.openminis.app.data.repository.ProviderRepository
import com.openminis.app.ui.components.LiftSheet
import com.openminis.app.ui.components.MinisTextButton
import com.openminis.app.ui.components.ModelPickerHeader
import com.openminis.app.ui.components.rememberSheetScrollGuard
import kotlinx.coroutines.CancellationException

internal fun selectedModels(catalog: List<LLMModel>, checked: Set<String>): List<LLMModel>? =
    catalog.takeIf { it.isNotEmpty() }?.filter { it.id in checked }?.distinctBy { it.id }

private val reasoning = Regex("(^|[-_/])(o[134]|r1|gpt-[56])([./_-]|$)|reason|thinking|codex")
private val vision = Regex("vision|(^|[-_/])vl([-/_.]|$)|gpt-4o|gpt-4[.]1")
private val chat = Regex("chat|instruct|gpt-|claude|gemini|llama|qwen|deepseek|mistral|grok")

internal fun modelCapability(id: String): String {
    val name = id.lowercase()
    return when {
        "embed" in name -> "embedding"
        reasoning.containsMatchIn(name) -> "reasoning"
        vision.containsMatchIn(name) -> "vision"
        chat.containsMatchIn(name) -> "chat"
        else -> "-"
    }
}

/**
 * [YF-model-list-sheet] The "获取模型" picker.
 *
 * Header per the fork's spec: 全选 / 清空 on the LEFT (清空 in the error red)
 * and 完成 on the RIGHT; the count line under the search field reads
 * "选 X 个模型"; lift / drop is a fixed 250 ms slide via [LiftSheet].
 */
@Composable
internal fun ProviderModelSheet(
    instance: ProviderInstance,
    repository: ProviderRepository,
    onDismiss: () -> Unit,
) {
    var catalog by remember { mutableStateOf<List<LLMModel>?>(null) }
    var checked by remember { mutableStateOf(emptySet<String>()) }
    var query by remember { mutableStateOf("") }
    LaunchedEffect(instance.id) {
        val models = try {
            repository.fetchModelChoices(instance).distinctBy { it.id }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
        val existing = repository.entriesFor(instance.id).map { it.baseModel.id }.toSet()
        checked = models.map { it.id }.toSet().intersect(existing)
        catalog = models
    }
    LiftSheet(onDismiss = onDismiss) { close ->
        Column(Modifier.fillMaxWidth().fillMaxHeight().navigationBarsPadding()) {
            val models = catalog.orEmpty()
            ModelPickerHeader(
                title = stringResource(R.string.provider_detail_fetch_models),
                close = close,
                onDismiss = onDismiss,
                doneEnabled = models.isNotEmpty(),
                leading = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        MinisTextButton(onClick = { checked = models.map { it.id }.toSet() }) {
                            Text(stringResource(R.string.model_picker_select_all))
                        }
                        MinisTextButton(
                            onClick = { checked = emptySet() },
                            colors = ButtonDefaults.textButtonColors(
                                contentColor = MaterialTheme.colorScheme.error,
                            ),
                        ) {
                            Text(stringResource(R.string.model_picker_clear_all))
                        }
                    }
                },
                onDone = {
                    selectedModels(models, checked)?.let { repository.replaceEntries(instance.id, it, userSelectedOnly = true) }
                    onDismiss()
                },
            )
            if (catalog == null) {
                CircularProgressIndicator(Modifier.align(Alignment.CenterHorizontally))
            } else if (models.isEmpty()) {
                Text(
                    stringResource(R.string.provider_fetch_failed),
                    Modifier.padding(16.dp),
                    color = MaterialTheme.colorScheme.onSurface,
                )
            } else {
                OutlinedTextField(
                    value = query, onValueChange = { query = it }, singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    placeholder = { Text(stringResource(R.string.model_picker_search_placeholder)) },
                )
                Text(stringResource(R.string.provider_fetch_replace, checked.size),
                    Modifier.padding(16.dp), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                val filtered = remember(models, query) {
                    models.filter { it.id.contains(query.trim(), ignoreCase = true) }
                }
                LazyColumn(Modifier.weight(1f).nestedScroll(rememberSheetScrollGuard())) {
                    items(filtered, key = { it.id }) { model ->
                        val selected = model.id in checked
                        Row(
                            Modifier.fillMaxWidth().toggleable(selected, role = Role.Checkbox) {
                                checked = if (it) checked + model.id else checked - model.id
                            }.padding(start = 16.dp, end = 8.dp).heightIn(min = 48.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(model.id, Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurface)
                            Text(
                                modelCapability(model.id),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Icon(
                                if (selected) Icons.Default.CheckCircle else Icons.Default.RadioButtonUnchecked,
                                contentDescription = null,
                                tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f),
                                modifier = Modifier.size(22.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}
