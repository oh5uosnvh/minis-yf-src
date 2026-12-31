package com.openminis.app.ui.hive

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.openminis.app.R
import com.openminis.app.agent.PersonaStore
import com.openminis.app.data.repository.ProviderRepository
import com.openminis.app.ui.components.LiftSheet
import com.openminis.app.ui.components.ModelPickerHeader
import com.openminis.app.ui.components.PickerModalityFilter
import com.openminis.app.ui.components.UnifiedModelPickerSheet
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

@Composable
internal fun HiveGlyph(description: String? = null) {
    val color = LocalContentColor.current
    Canvas(Modifier.size(24.dp).then(if (description == null) Modifier else Modifier.semantics { contentDescription = description })) {
        val radius = size.minDimension * 0.21f
        for ((dx, dy) in listOf(-0.19f to -0.13f, 0.19f to -0.13f, 0f to 0.19f)) {
            val center = Offset(size.width * (0.5f + dx), size.height * (0.5f + dy))
            val path = Path()
            repeat(6) { vertex ->
                val angle = (vertex * 60 - 90) * PI / 180.0
                val x = center.x + radius * cos(angle).toFloat()
                val y = center.y + radius * sin(angle).toFloat()
                if (vertex == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            path.close()
            drawPath(path, color, style = Stroke(width = 1.5.dp.toPx()))
        }
    }
}

@Composable
internal fun HiveSheet(
    initial: HiveSessionConfig,
    repo: ProviderRepository,
    onSave: (HiveSessionConfig) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val config by repo.config.collectAsState()
    var draft by remember(initial) { mutableStateOf(initial) }
    var picking by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<HiveMember?>(null) }
    val personas by produceState(emptyList<com.openminis.app.agent.Persona>(), context) {
        value = withContext(Dispatchers.IO) { PersonaStore.load(context).items }
    }
    val modeLabels = listOf(R.string.yf_hive_collab, R.string.yf_hive_independent, R.string.yf_hive_commander)
    LiftSheet(onDismiss = onDismiss) { close ->
        ModelPickerHeader(
            title = stringResource(R.string.yf_hive_title), close = close, onDismiss = onDismiss,
            doneEnabled = !draft.enabled || draft.members.isNotEmpty(), onDone = { onSave(draft) },
        )
        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Surface(shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.yf_hive_enable_session), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                        Switch(checked = draft.enabled, onCheckedChange = { draft = draft.copy(enabled = it) })
                    }
                }
            }
            item {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(stringResource(R.string.yf_hive_mode), style = MaterialTheme.typography.titleSmall)
                    Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        HiveMode.entries.forEachIndexed { index, mode ->
                            FilterChip(
                                modifier = Modifier.weight(1f), selected = draft.mode == mode,
                                onClick = { draft = draft.copy(mode = mode) },
                                label = { Text(stringResource(modeLabels[index]), style = MaterialTheme.typography.labelSmall, maxLines = 1) },
                            )
                        }
                    }
                }
            }
            item { Text(stringResource(R.string.yf_hive_models), style = MaterialTheme.typography.titleSmall) }
            items(draft.members, key = { it.entryId }) { member ->
                val name = personas.firstOrNull { it.id == member.personaId }?.name
                    ?: stringResource(R.string.yf_hive_default_persona)
                Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                    Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 3.dp, top = 5.dp, bottom = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(member.label, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
                            Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        IconButton(onClick = { editing = member }) {
                            Icon(Icons.Default.Edit, stringResource(R.string.yf_hive_edit_persona))
                        }
                        IconButton(onClick = { draft = draft.copy(members = draft.members.filterNot { it.entryId == member.entryId }) }) {
                            Icon(Icons.Default.Delete, stringResource(R.string.yf_hive_remove_member), tint = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
            item {
                OutlinedButton(onClick = { picking = true }, enabled = draft.members.size < HiveProtocol.MAX_MEMBERS, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.yf_hive_add_model))
                }
            }
        }
    }
    if (picking) UnifiedModelPickerSheet(
        providerRepository = repo, title = stringResource(R.string.yf_hive_add_model),
        modalityFilter = PickerModalityFilter.CHAT, boundGroup = null, boundGroupName = null, selectedId = null,
        onSelect = { id ->
            val entry = config.modelEntries.firstOrNull { it.id == id }
            if (entry != null && draft.members.size < HiveProtocol.MAX_MEMBERS && draft.members.none { it.entryId == id }) {
                draft = draft.copy(members = draft.members + HiveMember(entry.id, entry.model.displayName))
            }
        },
        onDismiss = { picking = false },
    )
    editing?.let { member ->
        var selected by remember(member) { mutableStateOf(member.personaId) }
        LiftSheet(onDismiss = { editing = null }) { close ->
            ModelPickerHeader(
                title = stringResource(R.string.yf_hive_edit_persona), close = close,
                onDismiss = { editing = null }, onDone = {
                    draft = draft.copy(members = draft.members.map { if (it.entryId == member.entryId) it.copy(personaId = selected) else it })
                    editing = null
                },
            )
            LazyColumn(Modifier.fillMaxWidth().weight(1f).selectableGroup(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                item { PersonaOption(stringResource(R.string.yf_hive_default_persona), selected == null) { selected = null } }
                items(personas, key = { it.id }) { persona ->
                    PersonaOption(persona.name, selected == persona.id) { selected = persona.id }
                }
            }
        }
    }
}

@Composable
private fun PersonaOption(label: String, selected: Boolean, select: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(14.dp)
    Row(
        Modifier.fillMaxWidth().background(if (selected) colors.secondaryContainer else colors.surfaceContainerHigh, shape)
            .selectable(selected = selected, role = Role.RadioButton, onClick = select)
            .heightIn(min = 52.dp).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val tint = if (selected) colors.onSecondaryContainer else colors.onSurface
        Text(label, Modifier.weight(1f), color = tint, style = MaterialTheme.typography.bodyLarge)
        if (selected) Icon(Icons.Default.Check, contentDescription = null, tint = tint)
    }
}
