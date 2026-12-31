package com.openminis.app.ui.hive

import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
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
internal fun HiveSheet(sessionId: String, repo: ProviderRepository, onDismiss: () -> Unit) {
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
    var creating by rememberSaveable(sessionId) { mutableStateOf(false) }
    var title by rememberSaveable(sessionId) { mutableStateOf("") }
    var goal by rememberSaveable(sessionId) { mutableStateOf("") }
    var mode by rememberSaveable(sessionId) { mutableStateOf(HiveMode.COLLABORATE) }
    var folder by rememberSaveable(sessionId) { mutableStateOf<Uri?>(null) }
    var icon by remember(store) { mutableStateOf<HiveAttachment?>(null) }
    var members by remember(store) { mutableStateOf(emptyList<HiveMember>()) }
    var pickModel by remember(store) { mutableStateOf(false) }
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
    val chooseFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            try {
                context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                folder = uri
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
        } else if (room == null) {
            LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                item { OutlinedTextField(title, { title = it.take(64) }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.yf_hive_name)) }, singleLine = true) }
                item { OutlinedTextField(goal, { goal = it.take(4000) }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.yf_hive_goal)) }, maxLines = 5) }
                item {
                    Text(stringResource(R.string.yf_hive_mode))
                    HiveMode.entries.forEach { item ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = mode == item, onClick = { mode = item })
                            Text(stringResource(if (item == HiveMode.COLLABORATE) R.string.yf_hive_collab else R.string.yf_hive_independent))
                        }
                    }
                }
                item {
                    OutlinedButton(onClick = { chooseFolder.launch(folder) }) { Text(stringResource(R.string.yf_hive_folder)) }
                    folder?.let { Text(it.lastPathSegment.orEmpty().substringAfterLast(':')) }
                    Text(stringResource(R.string.yf_hive_folder_note), style = MaterialTheme.typography.bodySmall)
                }
                item {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        icon?.let { AsyncImage(store.storedFile(it), null, Modifier.size(32.dp)) }
                        OutlinedButton(onClick = { chooseIcon.launch(arrayOf("image/png", "image/jpeg", "image/webp", "image/gif")) }, enabled = !busy) {
                            Text(stringResource(R.string.yf_hive_icon))
                        }
                    }
                }
                items(members, key = { it.entryId }) { member ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(member.label, Modifier.weight(1f))
                        TextButton(onClick = { members = members - member }, enabled = !busy) { Text(stringResource(R.string.common_delete)) }
                    }
                }
                item { TextButton(onClick = { pickModel = true }, enabled = !busy && members.size < HiveProtocol.MAX_MEMBERS) { Text(stringResource(R.string.yf_model_add_manual)) } }
                item {
                    Button(onClick = {
                        val newRoom = HiveRoom(title.trim(), goal.trim(), mode, members, folder?.toString(), icon)
                        job = scope.launch {
                            try {
                                persist { listOf(newRoom) + it }
                                roomId = newRoom.id; title = ""; goal = ""; members = emptyList(); icon = null; folder = null
                                creating = false; error = null
                            } catch (e: CancellationException) { throw e }
                            catch (_: Exception) { error = R.string.yf_hive_error }
                            finally { job = null }
                        }
                    }, enabled = !busy && title.isNotBlank() && members.isNotEmpty()) { Text(stringResource(R.string.yf_hive_create)) }
                    TextButton(onClick = { creating = false }, enabled = !busy) { Text(stringResource(R.string.yf_hive_rooms)) }
                }
            }
        } else {
            val list = rememberLazyListState()
            LaunchedEffect(room.posts.size) { if (room.posts.isNotEmpty()) list.scrollToItem(room.posts.lastIndex) }
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                room.icon?.let { AsyncImage(store.storedFile(it), null, Modifier.size(28.dp)) }
                TextButton(onClick = { roomId = null; error = null }, enabled = !busy && files.isEmpty()) { Text(stringResource(R.string.yf_hive_rooms)) }
                Spacer(Modifier.weight(1f))
                if (job != null) TextButton(onClick = { job?.cancel() }) { Text(stringResource(R.string.yf_hive_stop)) }
                else if (room.folder != null) TextButton(onClick = {
                    scope.launch {
                        try { withContext(Dispatchers.IO) { store.export(room) }; error = R.string.yf_hive_exported }
                        catch (e: CancellationException) { throw e }
                        catch (_: Exception) { error = R.string.yf_hive_error }
                    }
                }) { Text(stringResource(R.string.yf_hive_export)) }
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
    if (pickModel) {
        UnifiedModelPickerSheet(
            providerRepository = repo, title = stringResource(R.string.yf_model_add_manual), modalityFilter = PickerModalityFilter.CHAT,
            boundGroup = null, boundGroupName = null, selectedId = null,
            onSelect = { id ->
                val entry = config.modelEntries.find { it.id == id }
                if (entry != null && members.size < HiveProtocol.MAX_MEMBERS && members.none { it.entryId == id }) {
                    members = members + HiveMember(entry.id, entry.model.displayName)
                }
                pickModel = false
            },
            onDismiss = { pickModel = false },
        )
    }
}
