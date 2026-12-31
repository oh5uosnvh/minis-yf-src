package com.openminis.app.ui.hive

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.material.icons.filled.Menu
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
    phases: Map<String, HiveMemberPhase>,
    latestReplies: Map<String, String>,
    onSave: (HiveSessionConfig) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val config by repo.config.collectAsState()
    var draft by remember(initial) { mutableStateOf(initial) }
    var picking by remember { mutableStateOf(false) }
    var detailId by remember { mutableStateOf<String?>(null) }
    var replacingId by remember { mutableStateOf<String?>(null) }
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
            items(draft.members, key = { it.seatId }) { member ->
                val name = personas.firstOrNull { it.id == member.personaId }?.name
                    ?: stringResource(R.string.yf_hive_default_persona)
                Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                    Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 3.dp, top = 5.dp, bottom = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(
                            Modifier.weight(1f).clickable { detailId = member.seatId }.padding(vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            Text(member.label, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
                            Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        IconButton(onClick = { replacingId = member.seatId }) {
                            Icon(Icons.Default.Menu, stringResource(R.string.yf_hive_replace_model))
                        }
                        IconButton(onClick = { editing = member }) {
                            Icon(Icons.Default.Edit, stringResource(R.string.yf_hive_edit_persona))
                        }
                        IconButton(onClick = { draft = draft.copy(members = draft.members.filterNot { it.seatId == member.seatId }) }) {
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
    // The shared picker reports taps immediately; use the seat id only for replacements.
    val replacing = draft.members.firstOrNull { it.seatId == replacingId }
    if (picking || replacing != null) UnifiedModelPickerSheet(
        providerRepository = repo,
        title = stringResource(if (replacing == null) R.string.yf_hive_add_model else R.string.yf_hive_replace_model),
        modalityFilter = PickerModalityFilter.CHAT, boundGroup = null, boundGroupName = null, selectedId = replacing?.entryId,
        onSelect = { id ->
            val entry = config.modelEntries.firstOrNull { it.id == id }
            if (entry != null && entry.model.isTextOutput) {
                if (replacing != null) {
                    draft = draft.copy(members = replaceHiveModel(draft.members, replacing.seatId, entry.id, entry.model.displayName))
                } else if (draft.members.size < HiveProtocol.MAX_MEMBERS && draft.members.none { it.entryId == id }) {
                    draft = draft.copy(members = draft.members + HiveMember(entry.id, entry.model.displayName, seatId = java.util.UUID.randomUUID().toString()))
                }
            }
        },
        onDismiss = { picking = false; replacingId = null },
    )
    if (replacingId == null) draft.members.firstOrNull { it.seatId == detailId }?.let { member ->
        val phase = phases[member.seatId]
        val reply = latestReplies[member.seatId]
        LiftSheet(onDismiss = { detailId = null }) { close ->
            ModelPickerHeader(stringResource(R.string.yf_hive_member_detail), close, onDismiss = { detailId = null })
            LazyColumn(Modifier.fillMaxWidth().weight(1f), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                item {
                    Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                        Row(Modifier.fillMaxWidth().padding(start = 16.dp, top = 8.dp, bottom = 8.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                Text(member.label, style = MaterialTheme.typography.titleMedium)
                                Text(stringResource(phase.labelResource(reply != null)), style = MaterialTheme.typography.labelLarge)
                            }
                            IconButton(onClick = { detailId = null; replacingId = member.seatId }) {
                                Icon(Icons.Default.Menu, stringResource(R.string.yf_hive_replace_model))
                            }
                        }
                    }
                }
                item {
                    Text(stringResource(R.string.yf_hive_latest_reply), style = MaterialTheme.typography.titleSmall)
                    Spacer(Modifier.height(8.dp))
                    Text(reply ?: stringResource(R.string.yf_hive_no_reply), style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
    editing?.let { member ->
        var selected by remember(member) { mutableStateOf(member.personaId) }
        LiftSheet(onDismiss = { editing = null }) { close ->
            ModelPickerHeader(
                title = stringResource(R.string.yf_hive_edit_persona), close = close,
                onDismiss = { editing = null }, onDone = {
                    draft = draft.copy(members = draft.members.map { if (it.seatId == member.seatId) it.copy(personaId = selected) else it })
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

private fun HiveMemberPhase?.labelResource(hasReply: Boolean): Int = when (this) {
    HiveMemberPhase.WAITING -> R.string.yf_hive_phase_waiting
    HiveMemberPhase.PLANNING -> R.string.yf_hive_phase_planning
    HiveMemberPhase.ANSWERING -> R.string.yf_hive_phase_answering
    HiveMemberPhase.REVIEWING -> R.string.yf_hive_phase_reviewing
    HiveMemberPhase.COMPLETED -> R.string.yf_hive_phase_completed
    HiveMemberPhase.FAILED -> R.string.yf_hive_model_failed
    HiveMemberPhase.STOPPED -> R.string.yf_hive_phase_stopped
    null -> if (hasReply) R.string.yf_hive_phase_completed else R.string.yf_hive_phase_idle
}
