package com.openminis.app.ui.settings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.openminis.app.R
import com.openminis.app.skills.AgentSkillLibrary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AgentSkillsScreen(onBack: () -> Unit) {
    val files = LocalContext.current.filesDir
    val library by produceState<AgentSkillLibrary?>(null, files) {
        value = withContext(Dispatchers.IO) { AgentSkillLibrary.at(files) }
    }
    Scaffold(topBar = {
        TopAppBar(title = { Text(stringResource(R.string.agent_skills_title)) }, navigationIcon = {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.common_back)) }
        })
    }) { padding ->
        val repo = library
        if (repo == null) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        } else {
            AgentSkillList(repo, Modifier.fillMaxSize().padding(padding))
        }
    }
}

@Composable
private fun AgentSkillList(repo: AgentSkillLibrary, modifier: Modifier) {
    val snapshot by repo.state.collectAsState()
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    var skillId by remember { mutableStateOf<String?>(null) }
    var draft by remember { mutableStateOf<AgentSkillLibrary.Draft?>(null) }
    val current = snapshot.skills.firstOrNull { it.id == skillId }
    val approvedReason = stringResource(R.string.agent_skills_approved)
    val rollbackReason = stringResource(R.string.agent_skills_rollback)
    fun write(operation: () -> Boolean) {
        if (busy) return
        busy = true
        error = false
        scope.launch {
            try { error = !withContext(Dispatchers.IO) { operation() } } finally { busy = false }
        }
    }
    LazyColumn(modifier, contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                Row(Modifier.fillMaxWidth().padding(16.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
                    Text(stringResource(R.string.agent_skills_pause_switch), Modifier.weight(1f))
                    Switch(checked = snapshot.paused, onCheckedChange = { value -> write { repo.setPaused(value) } }, enabled = !busy)
                }
            }
        }
        item { Text(stringResource(R.string.agent_skills_commands), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        if (snapshot.drafts.isNotEmpty()) item { Text(stringResource(R.string.agent_skills_pending), style = MaterialTheme.typography.titleMedium) }
        items(snapshot.drafts, key = { "draft:${it.name}" }) { item ->
            AgentSkillTile(item.name, item.description, if (item.targetId != null) stringResource(R.string.agent_skills_revision) else null) { draft = item }
        }
        if (snapshot.skills.isNotEmpty()) item { Text(stringResource(R.string.agent_skills_library), style = MaterialTheme.typography.titleMedium) }
        items(snapshot.skills, key = { it.id }) { item ->
            val status = stringResource(if (item.archived) R.string.agent_skills_archived else R.string.agent_skills_active)
            AgentSkillTile(item.name, item.description, stringResource(R.string.agent_skills_card, item.version, status, item.uses)) { skillId = item.id }
        }
        if (snapshot.skills.isEmpty() && snapshot.drafts.isEmpty()) item { Text(stringResource(R.string.agent_skills_empty)) }
    }
    draft?.let { item ->
        AlertDialog(onDismissRequest = { draft = null }, title = { Text(item.name) }, text = {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item { Text(item.description, style = MaterialTheme.typography.titleSmall) }
                item { Text(stringResource(R.string.agent_skills_source, item.sourceSession)) }
                item { Text(item.body) }
            }
        }, confirmButton = {
            TextButton(enabled = !busy, onClick = { draft = null; write { repo.approve(item, approvedReason) } }) { Text(stringResource(R.string.agent_skills_approve)) }
        }, dismissButton = {
            TextButton(enabled = !busy, onClick = { draft = null; write { repo.discard(item) } }) { Text(stringResource(R.string.agent_skills_discard)) }
        })
    }
    current?.let { skill ->
        var rollbackVersion by remember(skill.id) { mutableStateOf<Int?>(null) }
        AlertDialog(onDismissRequest = { skillId = null }, title = { Text(skill.name) }, text = {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                item { Text(skill.description) }
                item {
                    OutlinedButton(enabled = !busy, onClick = { write { repo.setArchived(skill.id, !skill.archived) } }) {
                        Text(stringResource(if (skill.archived) R.string.agent_skills_restore else R.string.agent_skills_archive))
                    }
                }
                items(skill.history.size) { index ->
                    val actual = skill.history.lastIndex - index
                    val revision = skill.history[actual]
                    Text("v${actual + 1} · ${revision.reason}", style = MaterialTheme.typography.titleSmall)
                    revision.sourceSession?.let { Text(stringResource(R.string.agent_skills_source, it)) }
                    Text(revision.body)
                    if (index > 0) TextButton(enabled = !busy, onClick = { rollbackVersion = actual + 1 }) { Text(stringResource(R.string.agent_skills_rollback)) }
                    HorizontalDivider()
                }
            }
        }, confirmButton = { TextButton(onClick = { skillId = null }) { Text(stringResource(R.string.common_back)) } })
        rollbackVersion?.let { version ->
            AlertDialog(onDismissRequest = { rollbackVersion = null }, title = { Text(stringResource(R.string.agent_skills_rollback)) },
                text = { Text(stringResource(R.string.agent_skills_rollback_confirm, version)) },
                confirmButton = { TextButton(enabled = !busy, onClick = { rollbackVersion = null; write { repo.rollback(skill.id, version, rollbackReason) } }) { Text(stringResource(R.string.common_save)) } },
                dismissButton = { TextButton(onClick = { rollbackVersion = null }) { Text(stringResource(R.string.common_cancel)) } })
        }
    }
    if (error) AlertDialog(onDismissRequest = { error = false }, text = { Text(stringResource(R.string.agent_skills_write_error)) },
        confirmButton = { TextButton(onClick = { error = false }) { Text(stringResource(R.string.common_back)) } })
}

@Composable
private fun AgentSkillTile(name: String, description: String, meta: String?, onClick: () -> Unit) {
    Surface(onClick = onClick, color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = MaterialTheme.shapes.large) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(name, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(description, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 3, overflow = TextOverflow.Ellipsis)
            if (meta != null) Text(meta, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
        }
    }
}
