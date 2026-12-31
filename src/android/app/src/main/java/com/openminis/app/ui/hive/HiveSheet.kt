package com.openminis.app.ui.hive

import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.openminis.app.R
import com.openminis.app.data.repository.ProviderRepository
import com.openminis.app.ui.components.LiftSheet
import com.openminis.app.ui.components.ModelPickerHeader
import com.openminis.app.ui.components.PickerModalityFilter
import com.openminis.app.ui.components.UnifiedModelPickerSheet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

@Composable
internal fun HiveGlyph() {
    val color = LocalContentColor.current
    Canvas(Modifier.size(24.dp)) {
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
    sessionId: String,
    repo: ProviderRepository,
    initialTranscript: List<Pair<String, String>> = emptyList(),
    initialTitle: String = "",
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val store = remember(sessionId) { HiveStore(context.applicationContext, sessionId) }
    val runtime = remember(store, repo) { HiveRuntime(context.applicationContext, repo, store) }
    val scope = rememberCoroutineScope()
    val lock = remember(store) { Mutex() }
    val config by repo.config.collectAsState()
    var loaded by remember(store) { mutableStateOf(false) }
    var rooms by remember(store) { mutableStateOf(emptyList<HiveRoom>()) }
    var roomId by rememberSaveable(sessionId) { mutableStateOf<String?>(null) }
    val room = rooms.find { it.id == roomId }
    var creating by rememberSaveable(sessionId) { mutableStateOf(true) }
    var title by rememberSaveable(sessionId) { mutableStateOf(initialTitle) }
    var goal by rememberSaveable(sessionId) { mutableStateOf("") }
    var mode by rememberSaveable(sessionId) { mutableStateOf(HiveMode.COLLABORATE) }
    var workspace by rememberSaveable(sessionId) { mutableStateOf<Uri?>(null) }
    var icon by remember(store) { mutableStateOf<HiveAttachment?>(null) }
    var members by remember(store) { mutableStateOf(emptyList<HiveMember>()) }
    var enabledInSession by rememberSaveable(sessionId) { mutableStateOf(initialTranscript.isNotEmpty()) }
    var detailMemberId by rememberSaveable(sessionId) { mutableStateOf<String?>(null) }
    var pickModel by remember(store) { mutableStateOf(false) }
    var replacingMemberId by remember(store) { mutableStateOf<String?>(null) }
    var editingMemberId by remember(store) { mutableStateOf<String?>(null) }
    var editingPersonaId by remember(store) { mutableStateOf<String?>(null) }
    val personaSet by remember { mutableStateOf(com.openminis.app.agent.PersonaStore.load(context)) }
    var draft by remember(roomId) { mutableStateOf("") }
    var files by remember(roomId) { mutableStateOf(emptyList<HiveAttachment>()) }
    var recipient by remember(roomId) { mutableStateOf<String?>(null) }
    var importing by remember(store) { mutableStateOf(false) }
    var job by remember(store) { mutableStateOf<Job?>(null) }
    var error by remember(store) { mutableStateOf<Int?>(null) }
    val busy = job != null || importing

    suspend fun persist(transform: (List<HiveRoom>) -> List<HiveRoom>) = lock.withLock {
        val next = transform(rooms)
        withContext(Dispatchers.IO) { store.save(next) }
        rooms = next
    }

    LaunchedEffect(store) {
        try { rooms = withContext(Dispatchers.IO) { store.load() }; loaded = true }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { error = R.string.yf_hive_error }
    }
    LaunchedEffect(loaded, sessionId) {
        if (loaded && initialTranscript.isNotEmpty()) {
            val existing = rooms.firstOrNull()
            if (existing != null) {
                roomId = existing.id
                title = existing.title
                goal = existing.objective
                mode = existing.mode
                workspace = existing.folder?.let(Uri::parse)
                icon = existing.icon
                members = existing.members
                creating = false
                enabledInSession = true
            } else {
                val imported = HiveRoom(
                    title = initialTitle.ifBlank { "Hive" }.take(64),
                    objective = "Continue the current conversation as a hive.",
                    mode = HiveMode.COLLABORATE,
                    members = emptyList(),
                    posts = initialTranscript.takeLast(120).map { (role, text) ->
                        HivePost(author = null, body = if (role == "user") text else "[Earlier assistant context]\\n$text")
                    },
                )
                persist { listOf(imported) }
                roomId = imported.id
                enabledInSession = true
            }
        }
    }
    val chooseFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            try {
                context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                workspace = uri
            } catch (_: SecurityException) { error = R.string.yf_hive_error }
        }
    }
    val chooseIcon = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            importing = true
            scope.launch {
                try {
                    val previous = icon
                    val next = withContext(Dispatchers.IO) {
                        store.add(uri, HiveProtocol.MAX_FILE_BYTES).also { file ->
                            if (!file.mime.startsWith("image/")) { store.remove(file); error("Invalid icon") }
                            previous?.let(store::remove)
                        }
                    }
                    icon = next
                    error = null
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { error = R.string.yf_hive_attachment_error }
                finally { importing = false }
            }
        }
    }
    val documents = remember { ActivityResultContracts.OpenMultipleDocuments() }
    val chooseFiles = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val uris = documents.parseResult(result.resultCode, result.data)
        if (uris.isNotEmpty()) {
            importing = true
            scope.launch {
                val added = mutableListOf<HiveAttachment>()
                try {
                    require(uris.size + files.size <= HiveProtocol.MAX_FILES)
                    withContext(Dispatchers.IO) {
                        var remaining = HiveProtocol.MAX_MESSAGE_BYTES - files.sumOf { it.bytes }
                        for (uri in uris) {
                            val addedFile = store.add(uri, remaining)
                            remaining -= addedFile.bytes
                            added += addedFile
                        }
                    }
                    files = files + added
                    error = null
                } catch (e: CancellationException) { withContext(NonCancellable + Dispatchers.IO) { added.forEach(store::remove) }; throw e }
                catch (_: Exception) { withContext(Dispatchers.IO) { added.forEach(store::remove) }; error = R.string.yf_hive_attachment_error }
                finally { importing = false }
            }
        }
    }

    fun send(active: HiveRoom) {
        val selected = recipient
        val post = HivePost(null, draft.trim(), files, recipients = selected?.let(::listOf).orEmpty())
        val snapshot = active.copy(posts = (active.posts + post).takeLast(180), interrupted = true)
        job = scope.launch {
            try {
                persist { all -> all.map { if (it.id == active.id) snapshot else it } }
                draft = ""
                files = emptyList()
                error = null
                runtime.run(snapshot, post, selected) { reply ->
                    persist { all -> all.map { if (it.id == active.id) it.copy(posts = (it.posts + reply).takeLast(180)) else it } }
                }
                persist { all -> all.map { if (it.id == active.id) it.copy(interrupted = false) else it } }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { error = R.string.yf_hive_error }
            finally { job = null }
        }
    }

    LiftSheet(onDismiss = onDismiss) { close ->
        val heading = room?.title ?: stringResource(R.string.yf_hive_title)
        ModelPickerHeader(heading, close, onDismiss)
        error?.let { Text(stringResource(it), Modifier.padding(horizontal = 20.dp), color = MaterialTheme.colorScheme.error) }
        if (room == null && !creating) {
            LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        HiveGlyph()
                        Text(stringResource(R.string.yf_hive_local), Modifier.weight(1f))
                        Button(onClick = { creating = true }, enabled = loaded) { Text(stringResource(R.string.yf_hive_create)) }
                    }
                }
                items(rooms, key = { it.id }) { item ->
                    TextButton(onClick = { roomId = item.id; error = null }, modifier = Modifier.fillMaxWidth()) {
                        item.icon?.let { AsyncImage(store.storedFile(it), null, Modifier.size(30.dp)) }
                        Text(item.title, Modifier.weight(1f).padding(start = 8.dp))
                        Text(stringResource(R.string.yf_hive_members_count, item.members.size))
                    }
                }
            }
        } else if (room == null || creating) {
            val editingRoom = room
            LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                item { OutlinedTextField(title, { title = it.take(64) }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.yf_hive_name)) }, singleLine = true) }
                item { OutlinedTextField(goal, { goal = it.take(4000) }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.yf_hive_goal)) }, maxLines = 5) }
                item {
                    Text(stringResource(R.string.yf_hive_mode))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        HiveMode.entries.forEach { item ->
                            FilterChip(
                                selected = mode == item,
                                onClick = { mode = item },
                                label = { Text(stringResource(when (item) {
                                    HiveMode.COLLABORATE -> R.string.yf_hive_collab
                                    HiveMode.INDEPENDENT -> R.string.yf_hive_independent
                                    HiveMode.COMMANDER -> R.string.yf_hive_commander
                                })) },
                            )
                        }
                    }
                }
                item {
                    OutlinedButton(onClick = { chooseFolder.launch(workspace) }) { Text(stringResource(R.string.yf_hive_folder)) }
                    workspace?.let { Text(it.lastPathSegment.orEmpty().substringAfterLast(':')) }
                    Text(stringResource(R.string.yf_hive_folder_note), style = MaterialTheme.typography.bodySmall)
                }
                item {
                    OutlinedButton(onClick = { chooseIcon.launch(arrayOf("image/png", "image/jpeg", "image/webp", "image/gif")) }, enabled = !busy) {
                        Text(stringResource(R.string.yf_hive_icon))
                    }
                    icon?.let { AsyncImage(store.storedFile(it), null, Modifier.size(32.dp)) }
                }
                items(members, key = { it.entryId }) { member ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(member.label, Modifier.weight(1f))
                        IconButton(onClick = {
                            editingMemberId = member.entryId
                            editingPersonaId = member.personaId
                        }, enabled = !busy) {
                            Icon(Icons.Default.Edit, contentDescription = stringResource(R.string.yf_hive_edit_persona))
                        }
                        IconButton(onClick = { members = members - member }, enabled = !busy) {
                            Icon(Icons.Default.Delete, contentDescription = stringResource(R.string.common_delete), tint = MaterialTheme.colorScheme.error)
                        }
                    }
                }
                item { TextButton(onClick = { pickModel = true }, enabled = !busy && members.size < HiveProtocol.MAX_MEMBERS) { Text(stringResource(R.string.yf_model_add_manual)) } }
                item {
                    Button(onClick = {
                        val newRoom = editingRoom?.copy(title = title.trim(), objective = goal.trim(), mode = mode, members = members, folder = workspace?.toString(), icon = icon)
                            ?: HiveRoom(title.trim(), goal.trim(), mode, members, workspace?.toString(), icon)
                        job = scope.launch {
                            try {
                                persist { all -> if (editingRoom == null) listOf(newRoom) + all else all.map { if (it.id == editingRoom.id) newRoom else it } }
                                roomId = newRoom.id; creating = false; error = null
                            } catch (e: CancellationException) { throw e }
                            catch (_: Exception) { error = R.string.yf_hive_error }
                            finally { job = null }
                        }
                    }, enabled = !busy && title.isNotBlank() && members.isNotEmpty()) { Text(stringResource(R.string.yf_hive_create)) }
                    TextButton(onClick = { creating = false }, enabled = !busy) { Text(stringResource(R.string.yf_hive_rooms)) }
                }
            }
        } else if (room != null) {
            LaunchedEffect(room.id, room.members) { members = room.members }
            val list = rememberLazyListState()
            LaunchedEffect(room.posts.size) { if (room.posts.isNotEmpty()) list.scrollToItem(room.posts.lastIndex) }
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                room.icon?.let { AsyncImage(store.storedFile(it), null, Modifier.size(28.dp)) }
                TextButton(onClick = { creating = true; title = room.title; goal = room.objective; mode = room.mode; members = room.members; workspace = room.folder?.let(Uri::parse); icon = room.icon }, enabled = !busy) {
                    Text(room.title)
                }
                Spacer(Modifier.weight(1f))
                TextButton(onClick = { detailMemberId = if (detailMemberId == null) room.members.firstOrNull()?.entryId else null }) {
                    HiveGlyph()
                }
                if (job != null) TextButton(onClick = { job?.cancel() }) { Text(stringResource(R.string.yf_hive_stop)) }
                else if (room.folder != null) TextButton(onClick = {
                    scope.launch {
                        try { withContext(Dispatchers.IO) { store.export(room) }; error = R.string.yf_hive_exported }
                        catch (e: CancellationException) { throw e }
                        catch (_: Exception) { error = R.string.yf_hive_error }
                    }
                }) { Text(stringResource(R.string.yf_hive_export)) }
            }
            if (room.members.isEmpty()) {
                TextButton(onClick = { creating = true; title = room.title; goal = room.objective; mode = room.mode; members = room.members }) {
                    Text(stringResource(R.string.yf_model_add_manual))
                }
            }
            detailMemberId?.let { memberId ->
                room.members.firstOrNull { it.entryId == memberId }?.let { member ->
                    Card(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
                        Column(Modifier.padding(12.dp)) {
                            Text(member.label, style = MaterialTheme.typography.titleMedium)
                            room.posts.filter { it.author == member.entryId }.takeLast(8).forEach { Text(it.body.take(500)) }
                            Row {
                                TextButton(onClick = { replacingMemberId = member.entryId; pickModel = true }) { Text(stringResource(R.string.yf_hive_replace_model)) }
                                TextButton(onClick = { detailMemberId = null }) { Text(stringResource(R.string.common_cancel)) }
                            }
                        }
                    }
                }
            }
            if (room.interrupted && job == null) Text(stringResource(R.string.yf_hive_interrupted), Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodySmall)
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = list, contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(room.posts) { post ->
                    val who = room.members.find { it.entryId == post.author }?.label ?: post.author ?: stringResource(R.string.yf_hive_you)
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(who, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
                            if (post.failed) Text(stringResource(R.string.yf_hive_model_failed), color = MaterialTheme.colorScheme.error)
                            else if (post.body.isNotBlank()) Text(post.body)
                            post.files.forEach { file ->
                                TextButton(onClick = {
                                    try { store.openAttachment(context, file); error = null }
                                    catch (_: Exception) { error = R.string.yf_hive_open_error }
                                }) {
                                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        if (file.mime.startsWith("image/")) AsyncImage(store.storedFile(file), file.name, Modifier.size(88.dp))
                                        Text("${file.name} · ${file.bytes} B", style = MaterialTheme.typography.labelSmall)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            var chooseRecipient by remember { mutableStateOf(false) }
            Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box {
                        TextButton(onClick = { chooseRecipient = true }, enabled = !busy) {
                            Text(room.members.find { it.entryId == recipient }?.label ?: stringResource(R.string.yf_hive_everyone))
                        }
                        DropdownMenu(expanded = chooseRecipient, onDismissRequest = { chooseRecipient = false }) {
                            DropdownMenuItem(text = { Text(stringResource(R.string.yf_hive_everyone)) }, onClick = { recipient = null; chooseRecipient = false })
                            room.members.forEach { member -> DropdownMenuItem(text = { Text(member.label) }, onClick = { recipient = member.entryId; chooseRecipient = false }) }
                        }
                    }
                    TextButton(onClick = {
                        val intent = documents.createIntent(context, arrayOf("*/*"))
                        room.folder?.let { raw ->
                            runCatching {
                                val tree = Uri.parse(raw)
                                DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
                            }.getOrNull()?.let { intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, it) }
                        }
                        chooseFiles.launch(intent)
                    }, enabled = !busy && files.size < HiveProtocol.MAX_FILES) { Text(stringResource(R.string.yf_hive_attach)) }
                }
                for (file in files) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(file.name, Modifier.weight(1f), style = MaterialTheme.typography.labelSmall)
                        TextButton(onClick = { files = files - file; scope.launch(Dispatchers.IO) { store.remove(file) } }, enabled = !busy) { Text(stringResource(R.string.common_delete)) }
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(draft, { draft = it.take(HiveProtocol.MAX_POST_CHARS) }, Modifier.weight(1f),
                        placeholder = { Text(stringResource(R.string.yf_hive_message)) }, maxLines = 4, enabled = !busy)
                    Button(onClick = { send(room) }, enabled = !busy && (draft.isNotBlank() || files.isNotEmpty())) { Text(stringResource(R.string.yf_hive_send)) }
                }
            }
        }
        Spacer(Modifier.navigationBarsPadding().height(4.dp))
    }
    if (editingMemberId != null) {
        val member = members.firstOrNull { it.entryId == editingMemberId }
        if (member != null) {
            LiftSheet(onDismiss = { editingMemberId = null }) { close ->
                ModelPickerHeader(
                    stringResource(R.string.yf_hive_edit_persona),
                    close,
                    onDismiss = { editingMemberId = null },
                )
                LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(16.dp)) {
                    item {
                        ListItem(
                            headlineContent = { Text(stringResource(R.string.yf_hive_default_persona)) },
                            supportingContent = { Text(stringResource(R.string.yf_hive_default_persona_note)) },
                            leadingContent = { RadioButton(selected = editingPersonaId == null, onClick = { editingPersonaId = null }) },
                            modifier = Modifier.fillMaxWidth().clickable { editingPersonaId = null },
                        )
                    }
                    items(personaSet.items, key = { it.id }) { persona ->
                        ListItem(
                            headlineContent = { Text(persona.name) },
                            leadingContent = { RadioButton(selected = editingPersonaId == persona.id, onClick = { editingPersonaId = persona.id }) },
                            modifier = Modifier.fillMaxWidth().clickable { editingPersonaId = persona.id },
                        )
                    }
                }
                    Button(onClick = {
                        val updated = members.map { if (it.entryId == member.entryId) it.copy(personaId = editingPersonaId) else it }
                        members = updated
                        room?.let { active ->
                            scope.launch { persist { all -> all.map { if (it.id == active.id) it.copy(members = updated) else it } } }
                        }
                        editingMemberId = null
                    }, modifier = Modifier.fillMaxWidth().padding(16.dp)) { Text(stringResource(R.string.common_save)) }
            }
        }
    }
    if (pickModel) {
        UnifiedModelPickerSheet(
            providerRepository = repo, title = stringResource(R.string.yf_model_add_manual), modalityFilter = PickerModalityFilter.CHAT,
            boundGroup = null, boundGroupName = null, selectedId = null,
            onSelect = { id ->
                val entry = config.modelEntries.find { it.id == id }
                if (entry != null) {
                    val replacing = replacingMemberId
                    val current = members.firstOrNull { it.entryId == replacing }
                    val updated = if (current != null) members.map { if (it.entryId == replacing) HiveMember(entry.id, entry.model.displayName, current.personaId) else it }
                    else if (members.size < HiveProtocol.MAX_MEMBERS && members.none { it.entryId == id }) members + HiveMember(entry.id, entry.model.displayName)
                    else members
                    members = updated
                    room?.let { active ->
                        scope.launch { persist { all -> all.map { if (it.id == active.id) it.copy(members = updated) else it } } }
                    }
                }
                replacingMemberId = null
                pickModel = false
            },
            onDismiss = { pickModel = false },
        )
    }
}
