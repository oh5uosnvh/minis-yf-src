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
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Groups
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
    var replacingId by remember { mutableStateOf<String?>(null) }
    var editing by remember { mutableStateOf<HiveMember?>(null) }
    val personas by produceState(emptyList<com.openminis.app.agent.Persona>(), context) {
        value = withContext(Dispatchers.IO) { PersonaStore.load(context).items }
    }
    val valid = !draft.enabled || draft.members.isNotEmpty()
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
                    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        HiveMode.entries.forEach { mode ->
                            HiveModeOption(mode, selected = draft.mode == mode, modifier = Modifier.weight(1f)) {
                                draft = draft.copy(mode = mode)
                            }
                        }
                    }
                    if (draft.mode == HiveMode.ROUNDTABLE) {
                        Text(stringResource(R.string.yf_hive_roundtable_note), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            item {
                Text(stringResource(R.string.yf_hive_models), style = MaterialTheme.typography.titleSmall)
            }
            items(draft.members, key = { it.seatId }) { member ->
                HiveMemberRow(
                    member,
                    personas.firstOrNull { it.id == member.personaId }?.name,
                    onReplace = { replacingId = member.seatId },
                    onPersona = { editing = member },
                    onRemove = {
                        draft = draft.copy(
                            members = draft.members.filterNot { it.seatId == member.seatId },
                        )
                    },
                )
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
        title = stringResource(when {
            replacing != null -> R.string.yf_hive_replace_model
            else -> R.string.yf_hive_add_model
        }),
        modalityFilter = PickerModalityFilter.CHAT, boundGroup = null, boundGroupName = null, selectedId = replacing?.entryId,
        onSelect = { id ->
            val entry = config.modelEntries.firstOrNull { it.id == id }
            if (entry != null && entry.model.isTextOutput) {
                if (replacing != null) {
                    draft = draft.copy(members = replaceHiveModel(draft.members, replacing.seatId, entry.id, entry.model.displayName))
                } else if (draft.members.size < HiveProtocol.MAX_MEMBERS && draft.members.none { it.entryId == id }) {
                    val member = HiveMember(entry.id, entry.model.displayName, seatId = java.util.UUID.randomUUID().toString())
                    draft = draft.copy(members = draft.members + member)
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
    HiveMode.ROUNDTABLE -> R.string.yf_hive_roundtable
}

@Composable
private fun HiveModeOption(mode: HiveMode, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(12.dp)
    Surface(
        modifier = modifier.heightIn(min = 48.dp).fillMaxHeight(), shape = shape,
        color = if (selected) colors.secondaryContainer else colors.surfaceContainerHigh,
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

/** Member replies and the chronological, read-only discussion are separate from roster edits. */
@Composable
internal fun HiveMembersSheet(
    config: HiveSessionConfig,
    phases: Map<String, HiveMemberPhase>,
    transcript: List<ChatMessage>,
    repo: ProviderRepository,
    onEdit: (seatId: String, replacementEntryId: String?) -> Unit,
    onOpenSettings: () -> Unit,
    onDismiss: () -> Unit,
) {
    var selectedId by remember { mutableStateOf<String?>(null) }
    var replacingId by remember { mutableStateOf<String?>(null) }
    var group by remember { mutableStateOf(false) }
    val selected = config.members.firstOrNull { it.seatId == selectedId }
    val models = remember(transcript) { transcript.filter { it.isHiveReply } }
    val bySeat = remember(models) { models.groupBy { it.hiveMemberId } }
    val colors = MaterialTheme.colorScheme
    LiftSheet(onDismiss = onDismiss) { close ->
        ModelPickerHeader(
            title = stringResource(if (group) R.string.yf_hive_group_chat else R.string.yf_hive_view_members),
            close = close, onDismiss = onDismiss,
            leading = {
                if (group || selected != null) {
                    IconButton(onClick = { group = false; selectedId = null }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.common_back))
                    }
                } else {
                    TextButton(onClick = { group = true }, contentPadding = PaddingValues(horizontal = 8.dp)) {
                        Icon(Icons.Default.Groups, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(5.dp))
                        Text(stringResource(R.string.yf_hive_group_chat_button), maxLines = 1)
                    }
                }
            },
        )
        key(group, selected?.seatId) {
            val state = androidx.compose.foundation.lazy.rememberLazyListState()
            // Follow new posts only when the group was already at the bottom.
            var seen by remember { mutableStateOf(0) }
            LaunchedEffect(group, models.size) {
                if (group && models.isNotEmpty() && (seen == 0 || !state.canScrollForward ||
                    state.layoutInfo.visibleItemsInfo.lastOrNull()?.index == seen)) {
                    state.scrollToItem(models.size)
                }
                seen = models.size
            }
            LazyColumn(Modifier.fillMaxWidth().weight(1f), state = state, contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                when {
                    group -> {
                        item("group-roster") {
                            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                Text(stringResource(R.string.yf_hive_group_roster), style = MaterialTheme.typography.titleSmall)
                                Text(config.members.joinToString(" · ") { it.label }.ifBlank { stringResource(R.string.yf_hive_no_members) },
                                    style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                                if (models.isEmpty()) Text(stringResource(R.string.yf_hive_no_reply), style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                        items(models, key = { it.id }) { reply -> HivePost(reply) }
                    }
                    selected == null -> {
                        item { Text(stringResource(config.mode.labelResource()), color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelLarge) }
                        items(config.members, key = { it.seatId }) { member ->
                            var edit by remember { mutableStateOf(false) }
                            Surface(shape = RoundedCornerShape(16.dp), color = colors.surfaceContainerHigh) {
                                Row(Modifier.fillMaxWidth().padding(end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f).clickable { selectedId = member.seatId }
                                        .padding(horizontal = 14.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        HiveMemberStatus(member, phases[member.seatId], bySeat[member.seatId].orEmpty().isNotEmpty())
                                    }
                                    Box {
                                        IconButton(onClick = { edit = true }) {
                                            Icon(Icons.Default.Edit, stringResource(R.string.yf_hive_edit_member, member.label))
                                        }
                                        MinisMenu(expanded = edit, onDismissRequest = { edit = false }) {
                                            DropdownMenuItem(text = { Text(stringResource(R.string.yf_hive_replace_model)) }, onClick = {
                                                edit = false
                                                replacingId = member.seatId
                                            })
                                            DropdownMenuItem(text = { Text(stringResource(R.string.yf_hive_kick_model), color = colors.error) }, onClick = {
                                                edit = false
                                                onEdit(member.seatId, null)
                                            })
                                        }
                                    }
                                }
                            }
                        }
                        if (config.members.isEmpty()) item {
                            Text(stringResource(R.string.yf_hive_no_members), color = colors.onSurfaceVariant)
                            OutlinedButton(onClick = { close(onOpenSettings) }) { Text(stringResource(R.string.yf_hive_add_model)) }
                        }
                    }
                    else -> {
                        val posts = bySeat[selected.seatId].orEmpty().asReversed()
                        item {
                            Surface(shape = RoundedCornerShape(16.dp), color = colors.surfaceContainerHigh) {
                                Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                    HiveMemberStatus(selected, phases[selected.seatId], posts.isNotEmpty())
                                }
                            }
                        }
                        item { Text(stringResource(R.string.yf_hive_member_replies), style = MaterialTheme.typography.titleSmall) }
                        if (posts.isEmpty()) item {
                            Text(stringResource(R.string.yf_hive_no_reply), color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                        }
                        items(posts, key = { it.id }) { reply -> HivePost(reply, selected.label) }
                    }
                }
            }
        }
    }
    val replacing = config.members.firstOrNull { it.seatId == replacingId }
    if (replacing != null) UnifiedModelPickerSheet(
        providerRepository = repo,
        title = stringResource(R.string.yf_hive_replace_model),
        modalityFilter = PickerModalityFilter.CHAT,
        boundGroup = null,
        boundGroupName = null,
        selectedId = replacing.entryId,
        onSelect = { id -> if (id != null && id != replacing.entryId) onEdit(replacing.seatId, id) },
        onDismiss = { replacingId = null },
        excludedEntryIds = config.members.filterNot { it.seatId == replacing.seatId }.mapTo(mutableSetOf()) { it.entryId },
    )
}

@Composable
private fun HivePost(reply: ChatMessage, fallbackLabel: String? = null) {
    val colors = MaterialTheme.colorScheme
    Surface(shape = RoundedCornerShape(16.dp), color = colors.surfaceContainerHigh) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(reply.hiveModelLabel ?: fallbackLabel ?: stringResource(R.string.yf_hive_models),
                style = MaterialTheme.typography.titleSmall, color = colors.primary)
            val stage = when (reply.hiveDiscussion) {
                "plan" -> R.string.yf_hive_group_plan
                "challenge" -> R.string.yf_hive_group_challenge
                "defense" -> R.string.yf_hive_group_defense
                "check" -> R.string.yf_hive_roundtable_checks
                else -> if (reply.hiveReview) R.string.agent_detail_summary else null
            }
            if (stage != null) Text(stringResource(stage), style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
            SelectionContainer { MarkdownText(reply.content) }
        }
    }
}

@Composable
private fun HiveMemberStatus(member: HiveMember, phase: HiveMemberPhase?, hasReply: Boolean) {
    Text(member.label, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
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
