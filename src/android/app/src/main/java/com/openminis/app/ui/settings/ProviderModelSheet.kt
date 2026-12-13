package com.openminis.app.ui.settings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.openminis.app.R
import com.openminis.app.data.model.LLMModel
import com.openminis.app.data.model.ProviderInstance
import com.openminis.app.data.repository.ProviderRepository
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

@OptIn(ExperimentalMaterial3Api::class)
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
    val state = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = state,
        sheetGesturesEnabled = false,
        dragHandle = null,
    ) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(0.9f).navigationBarsPadding()) {
            val models = catalog.orEmpty()
            ModelPickerHeader(
                title = stringResource(R.string.provider_detail_fetch_models),
                sheetState = state,
                onDismiss = onDismiss,
                doneEnabled = models.isNotEmpty(),
                onDone = {
                    selectedModels(models, checked)?.let { repository.replaceEntries(instance.id, it) }
                    onDismiss()
                },
            )
            if (catalog == null) {
                CircularProgressIndicator(Modifier.align(Alignment.CenterHorizontally))
            } else if (models.isEmpty()) {
                Text(stringResource(R.string.provider_fetch_failed), Modifier.padding(16.dp))
            } else {
                OutlinedTextField(
                    value = query, onValueChange = { query = it }, singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    placeholder = { Text(stringResource(R.string.model_picker_search_placeholder)) },
                )
                Text(stringResource(R.string.provider_fetch_replace, checked.size),
                    Modifier.padding(16.dp), style = MaterialTheme.typography.bodySmall)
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
                            Text(model.id, Modifier.weight(1f))
                            Text(modelCapability(model.id), style = MaterialTheme.typography.bodySmall)
                            Checkbox(checked = selected, onCheckedChange = null)
                        }
                    }
                }
            }
        }
    }
}
