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
import com.openminis.app.data.repository.SkillRepository
import com.openminis.app.skills.AgentSkillCheck
import com.openminis.app.skills.AgentSkillLibrary
import com.openminis.app.skills.AgentSkillScenario
import com.openminis.app.skills.AgentSkillSignal
import com.openminis.app.skills.AgentSkillValidation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AgentSkillsScreen(ordinarySkills: SkillRepository?, onBack: () -> Unit) {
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
            AgentSkillList(repo, ordinarySkills, Modifier.fillMaxSize().padding(padding))
        }
    }
}

@Composable
private fun AgentSkillList(repo: AgentSkillLibrary, ordinarySkills: SkillRepository?, modifier: Modifier) {
    val snapshot by repo.state.collectAsState()
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    var skillId by remember { mutableStateOf<String?>(null) }
    var draftId by remember { mutableStateOf<String?>(null) }
    val draft = snapshot.drafts.firstOrNull { it.id == draftId }
    var editing by remember(draftId) { mutableStateOf(false) }
    var revisedBody by remember(draftId) { mutableStateOf("") }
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
        item {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
                Text(stringResource(R.string.agent_skills_auto_switch), Modifier.weight(1f))
                Switch(snapshot.autoApprove, { value -> write { repo.setAutoApprove(value) } }, enabled = !busy && !snapshot.paused)
            }
        }
        item { Text(stringResource(R.string.agent_skills_feedback_help), style = MaterialTheme.typography.bodyMedium) }
        item { Text(stringResource(R.string.agent_skills_commands), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        if (snapshot.drafts.isNotEmpty()) item { Text(stringResource(R.string.agent_skills_pending), style = MaterialTheme.typography.titleMedium) }
        items(snapshot.drafts, key = { "draft:${it.id}" }) { item ->
            AgentSkillTile(item.name, item.description, if (item.targetId != null) stringResource(R.string.agent_skills_revision) else null) { draftId = item.id }
        }
        if (snapshot.skills.isNotEmpty()) item { Text(stringResource(R.string.agent_skills_library), style = MaterialTheme.typography.titleMedium) }
        items(snapshot.skills, key = { it.id }) { item ->
            val status = stringResource(if (item.archived) R.string.agent_skills_archived else R.string.agent_skills_active)
            AgentSkillTile(item.name, item.description, stringResource(R.string.agent_skills_card, item.version, status, item.uses)) { skillId = item.id }
        }
        if (snapshot.feedback.isNotEmpty()) item {
            val recent = snapshot.feedback.last()
            val outcome = stringResource(when (recent.outcome) {
                AgentSkillLibrary.FeedbackOutcome.STARTED -> R.string.agent_skills_outcome_started
                AgentSkillLibrary.FeedbackOutcome.NO_PROPOSAL -> R.string.agent_skills_outcome_none
                AgentSkillLibrary.FeedbackOutcome.REVIEW -> R.string.agent_skills_pending
                AgentSkillLibrary.FeedbackOutcome.AUTO_APPROVED -> R.string.agent_skills_auto_reason
            })
            Text(stringResource(R.string.agent_skills_latest_feedback, skillSignalLabel(recent.kind), outcome),
                style = MaterialTheme.typography.bodySmall)
        }
        if (snapshot.skills.isEmpty() && snapshot.drafts.isEmpty()) item { Text(stringResource(R.string.agent_skills_empty)) }
    }
    draft?.let { item ->
        val target = snapshot.skills.firstOrNull { it.id == item.targetId }
        val stale = item.targetId != null && (target == null || target.archived ||
            (item.baseVersion != null && target.version != item.baseVersion))
        AlertDialog(onDismissRequest = { draftId = null }, title = { Text(item.name) }, text = {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item { Text(item.description, style = MaterialTheme.typography.titleSmall) }
                item { Text(stringResource(R.string.agent_skills_source, item.sourceSession)) }
                item.baseVersion?.let { version -> item { Text(stringResource(R.string.agent_skills_base_version, version)) } }
                if (stale) item { Text(stringResource(R.string.agent_skills_stale)) }
                item.signal?.let { signal -> item { Text(skillSignalLabel(signal)) } }
                item { SkillValidationSummary(item.validation) }
                if (editing) item {
                    OutlinedTextField(revisedBody, { if (it.length <= 6_000) revisedBody = it },
                        label = { Text(stringResource(R.string.agent_skills_edit)) }, minLines = 5, maxLines = 10)
                } else {
                    item { Text(item.body) }
                    item { TextButton(enabled = !busy && !stale, onClick = { revisedBody = item.body; editing = true }) {
                        Text(stringResource(R.string.agent_skills_edit))
                    } }
                }
            }
        }, confirmButton = {
            if (editing) TextButton(enabled = !busy && revisedBody.isNotBlank(), onClick = {
                val body = revisedBody
                write { repo.reviseDraft(item, body) }
                editing = false
            }) { Text(stringResource(R.string.common_save)) }
            else TextButton(enabled = !busy && !stale && (item.targetId == null || item.baseVersion != null), onClick = {
                write { repo.approve(item, approvedReason, ordinarySkills?.skills?.value.orEmpty().map { it.name }) }
            }) { Text(stringResource(R.string.agent_skills_approve)) }
        }, dismissButton = {
            if (editing) TextButton(onClick = { editing = false }) { Text(stringResource(R.string.common_cancel)) }
            else TextButton(enabled = !busy, onClick = { write { repo.discard(item) } }) { Text(stringResource(R.string.agent_skills_discard)) }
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
                    val version = skill.versionOffset + actual + 1
                    val reason = if (revision.automatic) stringResource(R.string.agent_skills_auto_reason) else revision.reason
                    Text("v$version · $reason", style = MaterialTheme.typography.titleSmall)
                    revision.signal?.let { Text(skillSignalLabel(it)) }
                    revision.validation?.let { SkillValidationSummary(it) }
                    revision.sourceSession?.let { Text(stringResource(R.string.agent_skills_source, it)) }
                    Text(revision.body)
                    if (index > 0) TextButton(enabled = !busy, onClick = { rollbackVersion = version }) { Text(stringResource(R.string.agent_skills_rollback)) }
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
private fun skillSignalLabel(signal: AgentSkillSignal): String = stringResource(when (signal) {
    AgentSkillSignal.CORRECTION -> R.string.agent_skills_origin_correction
    AgentSkillSignal.SUCCESS -> R.string.agent_skills_origin_success
})

@Composable
private fun SkillValidationSummary(validation: AgentSkillValidation?) {
    if (validation == null) {
        Text(stringResource(R.string.agent_skills_not_validated), style = MaterialTheme.typography.bodySmall)
        return
    }
    val scenario = stringResource(when (validation.scenario) {
        AgentSkillScenario.SUMMARY -> R.string.agent_skills_case_summary
        AgentSkillScenario.CHECKLIST -> R.string.agent_skills_case_checklist
        AgentSkillScenario.STUDY -> R.string.agent_skills_case_study
    })
    Text(stringResource(R.string.agent_skills_result, scenario, checkLabel(validation.taskFormat),
        checkLabel(validation.taskFacts), checkLabel(validation.boundary)), style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun checkLabel(check: AgentSkillCheck): String = stringResource(when (check) {
    AgentSkillCheck.PASS -> R.string.agent_skills_check_pass
    AgentSkillCheck.FAIL -> R.string.agent_skills_check_fail
    AgentSkillCheck.UNAVAILABLE -> R.string.agent_skills_check_unavailable
})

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
