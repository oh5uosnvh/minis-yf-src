package com.openminis.app.ui.hive

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Check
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.openminis.app.R
import com.openminis.app.agent.PersonaStore
import com.openminis.app.data.repository.ProviderRepository
import com.openminis.app.ui.components.LiftSheet
import com.openminis.app.ui.chat.ChatMessage
import com.openminis.app.ui.components.MinisMenu
import com.openminis.app.ui.components.ModelPickerHeader
import com.openminis.app.ui.markdown.MarkdownText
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
    var chooseCommander by remember { mutableStateOf(false) }
    var replacingId by remember { mutableStateOf<String?>(null) }
    var editing by remember { mutableStateOf<HiveMember?>(null) }
    val personas by produceState(emptyList<com.openminis.app.agent.Persona>(), context) {
        value = withContext(Dispatchers.IO) { PersonaStore.load(context).items }
    }
    val commander = draft.commanderMember().takeIf { draft.mode == HiveMode.COMMANDER }
    val isCommanderMode = draft.mode == HiveMode.COMMANDER
    val workers = if (isCommanderMode) draft.workerMembers() else draft.members
    val valid = !draft.enabled || (draft.members.isNotEmpty() && (!isCommanderMode || workers.isNotEmpty()))
    LiftSheet(onDismiss = onDismiss) { close ->
        ModelPickerHeader(
            title = stringResource(R.string.yf_hive_title), close = close, onDismiss = onDismiss,
            doneEnabled = valid, onDone = { onSave(draft) },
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
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.yf_hive_mode), style = MaterialTheme.typography.titleSmall)
                    Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        HiveMode.entries.forEach { mode ->
                            HiveModeOption(mode, selected = draft.mode == mode, modifier = Modifier.weight(1f)) {
                                draft = draft.copy(mode = mode)
                            }
                        }
                    }
                }
            }
            if (isCommanderMode) {
                item {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.yf_hive_lead_model), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                        if (draft.members.size > 1) {
                            TextButton(onClick = { chooseCommander = true }) {
                                Text(stringResource(R.string.yf_hive_choose_lead))
                            }
                        }
                    }
                }
                if (commander == null) {
                    item {
                        OutlinedButton(onClick = { picking = true }, modifier = Modifier.fillMaxWidth()) {
                            Text(stringResource(R.string.yf_hive_choose_lead))
                        }
                    }
                } else {
                    item(key = commander.seatId) {
                        HiveMemberRow(
                            commander,
                            personas.firstOrNull { it.id == commander.personaId }?.name,
                            onReplace = { replacingId = commander.seatId },
                            onPersona = { editing = commander },
                            onRemove = {
                                draft = draft.copy(members = draft.members.filterNot { it.seatId == commander.seatId }, commanderSeatId = null)
                            },
                        )
                    }
                }
            }
            item {
                Text(stringResource(if (isCommanderMode) R.string.yf_hive_worker_models else R.string.yf_hive_models), style = MaterialTheme.typography.titleSmall)
            }
            items(workers, key = { it.seatId }) { member ->
                HiveMemberRow(
                    member,
                    personas.firstOrNull { it.id == member.personaId }?.name,
                    onReplace = { replacingId = member.seatId },
                    onPersona = { editing = member },
                    onRemove = {
                        draft = draft.copy(
                            members = draft.members.filterNot { it.seatId == member.seatId },
                            commanderSeatId = draft.commanderSeatId.takeUnless { it == member.seatId },
                        )
                    },
                )
            }
            if (isCommanderMode && workers.isEmpty()) {
                item {
                    Text(stringResource(R.string.yf_hive_worker_required), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (!isCommanderMode || commander != null) {
                item {
                    OutlinedButton(onClick = { picking = true }, enabled = draft.members.size < HiveProtocol.MAX_MEMBERS, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(if (isCommanderMode) R.string.yf_hive_add_worker else R.string.yf_hive_add_model))
                    }
                }
            }
        }
    }
    if (chooseCommander) {
        LiftSheet(onDismiss = { chooseCommander = false }) { close ->
            ModelPickerHeader(stringResource(R.string.yf_hive_choose_lead), close, onDismiss = { chooseCommander = false })
            LazyColumn(Modifier.fillMaxWidth().weight(1f).selectableGroup(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items(draft.members, key = { it.seatId }) { member ->
                    PersonaOption(member.label, commander?.seatId == member.seatId) {
                        draft = draft.copy(commanderSeatId = member.seatId)
                        close { chooseCommander = false }
                    }
                }
            }
        }
    }
    // The shared picker reports taps immediately; use the seat id only for replacements.
    val replacing = draft.members.firstOrNull { it.seatId == replacingId }
    if (picking || replacing != null) UnifiedModelPickerSheet(
        providerRepository = repo,
        title = stringResource(when {
            replacing != null -> R.string.yf_hive_replace_model
            !isCommanderMode -> R.string.yf_hive_add_model
            commander == null -> R.string.yf_hive_choose_lead
            else -> R.string.yf_hive_add_worker
        }),
        modalityFilter = PickerModalityFilter.CHAT, boundGroup = null, boundGroupName = null, selectedId = replacing?.entryId,
        onSelect = { id ->
            val entry = config.modelEntries.firstOrNull { it.id == id }
            if (entry != null && entry.model.isTextOutput) {
                if (replacing != null) {
                    draft = draft.copy(members = replaceHiveModel(draft.members, replacing.seatId, entry.id, entry.model.displayName))
                } else if (draft.members.size < HiveProtocol.MAX_MEMBERS && draft.members.none { it.entryId == id }) {
                    val member = HiveMember(entry.id, entry.model.displayName, seatId = java.util.UUID.randomUUID().toString())
                    draft = draft.copy(
                        members = draft.members + member,
                        commanderSeatId = if (isCommanderMode && commander == null) member.seatId else draft.commanderSeatId,
                    )
                }
            }
        },
        onDismiss = { picking = false; replacingId = null },
    )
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

private fun HiveMode.labelResource(): Int = when (this) {
    HiveMode.COLLABORATE -> R.string.yf_hive_collab
    HiveMode.INDEPENDENT -> R.string.yf_hive_independent
    HiveMode.COMMANDER -> R.string.yf_hive_commander
}

@Composable
private fun HiveModeOption(mode: HiveMode, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(12.dp)
    Surface(
        modifier = modifier.heightIn(min = 44.dp), shape = shape,
        color = if (selected) colors.secondaryContainer else colors.surface,
        contentColor = if (selected) colors.onSecondaryContainer else colors.onSurfaceVariant,
        border = if (selected) null else BorderStroke(1.dp, colors.outlineVariant),
    ) {
        Box(
            Modifier.fillMaxWidth().selectable(selected, role = Role.RadioButton, onClick = onClick)
                .padding(horizontal = 4.dp, vertical = 8.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(stringResource(mode.labelResource()), style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.Center)
        }
    }
}

@Composable
private fun HiveMemberRow(
    member: HiveMember,
    personaName: String?,
    onReplace: () -> Unit,
    onPersona: () -> Unit,
    onRemove: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    var expanded by remember { mutableStateOf(false) }
    Surface(shape = RoundedCornerShape(16.dp), color = colors.surfaceContainerHigh) {
        Row(
            Modifier.fillMaxWidth().padding(start = 14.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(member.label, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
                Text(
                    personaName ?: stringResource(R.string.yf_hive_default_persona),
                    maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelMedium,
                    color = colors.onSurfaceVariant,
                )
            }
            Box {
                IconButton(onClick = { expanded = true }) {
                    Icon(Icons.Default.Menu, stringResource(R.string.yf_hive_member_actions))
                }
                MinisMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                    DropdownMenuItem(text = { Text(stringResource(R.string.yf_hive_action_model)) }, onClick = { expanded = false; onReplace() })
                    DropdownMenuItem(text = { Text(stringResource(R.string.yf_hive_action_persona)) }, onClick = { expanded = false; onPersona() })
                    DropdownMenuItem(text = { Text(stringResource(R.string.common_delete), color = colors.error) }, onClick = { expanded = false; onRemove() })
                }
            }
        }
    }
}

/** Read-only: opening the composer icon does not edit the running roster. */
@Composable
internal fun HiveMembersSheet(
    config: HiveSessionConfig,
    phases: Map<String, HiveMemberPhase>,
    replies: Map<String, List<ChatMessage>>,
    onDismiss: () -> Unit,
) {
    var selectedId by remember { mutableStateOf<String?>(null) }
    val selected = config.members.firstOrNull { it.seatId == selectedId }
    val leadId = config.commanderMember().takeIf { config.mode == HiveMode.COMMANDER }?.seatId
    val colors = MaterialTheme.colorScheme
    LiftSheet(onDismiss = onDismiss) { close ->
        ModelPickerHeader(
            title = stringResource(if (selected == null) R.string.yf_hive_view_members else R.string.yf_hive_member_detail),
            close = close, onDismiss = onDismiss,
            leading = if (selected == null) null else {
                {
                    IconButton(onClick = { selectedId = null }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.common_back))
                    }
                }
            },
        )
        key(selected?.seatId) {
            LazyColumn(Modifier.fillMaxWidth().weight(1f), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (selected == null) {
                    item { Text(stringResource(config.mode.labelResource()), color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelLarge) }
                    items(config.members, key = { it.seatId }) { member ->
                        Surface(onClick = { selectedId = member.seatId }, shape = RoundedCornerShape(16.dp), color = colors.surfaceContainerHigh) {
                            Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    HiveMemberStatus(member, leadId, phases[member.seatId], replies[member.seatId].orEmpty().isNotEmpty())
                                }
                                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = colors.onSurfaceVariant)
                            }
                        }
                    }
                } else {
                    val posts = replies[selected.seatId].orEmpty().asReversed()
                    item {
                        Surface(shape = RoundedCornerShape(16.dp), color = colors.surfaceContainerHigh) {
                            Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                HiveMemberStatus(selected, leadId, phases[selected.seatId], posts.isNotEmpty())
                            }
                        }
                    }
                    item { Text(stringResource(R.string.yf_hive_member_replies), style = MaterialTheme.typography.titleSmall) }
                    if (posts.isEmpty()) item {
                        Text(stringResource(R.string.yf_hive_no_reply), color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                    }
                    items(posts, key = { it.id }) { reply ->
                        Surface(shape = RoundedCornerShape(16.dp), color = colors.surfaceContainerHigh) {
                            Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(
                                    reply.hiveModelLabel ?: selected.label,
                                    style = MaterialTheme.typography.titleSmall,
                                    color = colors.primary,
                                )
                                if (reply.hiveReview) Text(stringResource(R.string.agent_detail_summary), style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                                SelectionContainer { MarkdownText(reply.content) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HiveMemberStatus(member: HiveMember, leadId: String?, phase: HiveMemberPhase?, hasReply: Boolean) {
    Text(member.label, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
    if (leadId != null) {
        Text(
            stringResource(if (leadId == member.seatId) R.string.yf_hive_lead_model else R.string.yf_hive_worker_model),
            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary,
        )
    }
    Text(stringResource(phase.labelResource(hasReply)), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
