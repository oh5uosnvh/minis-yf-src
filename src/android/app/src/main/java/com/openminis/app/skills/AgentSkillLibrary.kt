package com.openminis.app.skills

import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Separate from the ordinary skill repository and not mounted in the agent sandbox. */
internal class AgentSkillLibrary(private val directory: File) {
    @Serializable data class Revision(val body: String, val reason: String, val at: Long, val sourceSession: String? = null)
    @Serializable data class Draft(val name: String, val description: String, val body: String, val sourceSession: String, val at: Long, val targetId: String? = null)
    @Serializable data class Skill(
        val id: String,
        val name: String,
        val description: String,
        val history: List<Revision>,
        val archived: Boolean = false,
        val uses: Int = 0,
        val lastUsed: Long? = null,
        val userTouched: Boolean = false,
    ) {
        val current: Revision get() = history.last()
        val version: Int get() = history.size
    }
    @Serializable data class State(val paused: Boolean = false, val skills: List<Skill> = emptyList(), val drafts: List<Draft> = emptyList())

    private val file = File(directory, "library.json")
    private val json = Json { ignoreUnknownKeys = true }
    private var loadFailed = false
    private val _state = MutableStateFlow(read())
    val state = _state.asStateFlow()

    private fun read(): State = try {
        if (file.exists()) {
            require(file.length() in 1..MAX_BYTES)
            json.decodeFromString<State>(file.readText()).also { restored ->
                require(restored.skills.size <= MAX_SKILLS)
                require(restored.skills.distinctBy { it.id }.size == restored.skills.size)
                require(restored.skills.all { it.history.isNotEmpty() && it.history.size <= MAX_REVISIONS })
            }
        } else State()
    } catch (_: Exception) {
        loadFailed = true
        State()
    }

    @Synchronized private fun update(transform: (State) -> State): Boolean {
        if (loadFailed) return false
        val before = _state.value
        val next = transform(before)
        if (next == before) return false
        val bytes = json.encodeToString(State.serializer(), next).toByteArray()
        if (bytes.size.toLong() > MAX_BYTES) return false
        return runCatching {
            check(directory.isDirectory || directory.mkdirs())
            val temp = File.createTempFile("agent-skills-", ".tmp", directory)
            try {
                FileOutputStream(temp).use { out -> out.write(bytes); out.fd.sync() }
                check(temp.renameTo(file))
                _state.value = next
                true
            } finally { temp.delete() }
        }.getOrDefault(false)
    }

    fun setPaused(paused: Boolean) = update { it.copy(paused = paused) }
    fun save(name: String, description: String, body: String, reason: String, id: String? = null): Boolean {
        val n = name.trim()
        val d = description.trim()
        val b = body.trim()
        val why = reason.trim()
        if (n.isEmpty() || n.length > 80 || n.any { it.isISOControl() } || d.isEmpty() || d.length > 240 ||
            b.isEmpty() || b.length > 6_000 || why.length > 240) return false
        val revision = Revision(b, why, System.currentTimeMillis())
        return update { state ->
            if (state.skills.any { it.id != id && it.name.equals(n, ignoreCase = true) }) return@update state
            if (id == null) {
                if (state.skills.size >= MAX_SKILLS) state else state.copy(skills = state.skills +
                    Skill(UUID.randomUUID().toString(), n, d, listOf(revision), userTouched = true))
            } else state.copy(skills = state.skills.map { skill ->
                if (skill.id != id || skill.history.size >= MAX_REVISIONS) skill else
                    skill.copy(name = n, description = d, history = skill.history + revision, userTouched = true)
            })
        }
    }

    fun rollback(id: String, version: Int, reason: String): Boolean = update { state ->
        state.copy(skills = state.skills.map { skill ->
            val revision = skill.history.getOrNull(version - 1)
            if (skill.id != id || revision == null || skill.history.size >= MAX_REVISIONS) skill else
                skill.copy(history = skill.history + Revision(revision.body, reason.take(240), System.currentTimeMillis()), userTouched = true)
        })
    }
    fun setArchived(id: String, archived: Boolean) = update { state ->
        state.copy(skills = state.skills.map { if (it.id == id) it.copy(archived = archived) else it })
    }
    fun recordUse(id: String) = update { state ->
        state.copy(skills = state.skills.map { if (it.id == id) it.copy(uses = it.uses + 1, lastUsed = System.currentTimeMillis()) else it })
    }

    fun search(query: String, userNames: Collection<String>): List<Skill> {
        val words = query.trim().split(Regex("\\s+")).filter { it.length >= 2 }.take(8)
        return state.value.skills.asSequence()
            .filter { !it.archived && userNames.none { name -> name.equals(it.name, ignoreCase = true) } }
            .map { it to words.count { word -> it.name.contains(word, true) || it.description.contains(word, true) } }
            .filter { words.isEmpty() || it.second > 0 }
            .sortedWith(compareByDescending<Pair<Skill, Int>> { it.second }.thenByDescending { it.first.lastUsed ?: 0L })
            .take(6).map { it.first }.toList()
    }

    fun propose(name: String, description: String, body: String, sourceSession: String, userNames: Collection<String>): Boolean {
        val n = name.trim(); val d = description.trim(); val b = body.trim()
        if (n.length !in 1..80 || n.any { it.isISOControl() || it == '|' } || d.length !in 1..240 || b.length !in 1..6_000 ||
            userNames.any { it.equals(n, true) }) return false
        return update { state ->
            if (state.paused || state.drafts.size >= 12 || state.drafts.any { it.name.equals(n, true) }) return@update state
            val target = state.skills.firstOrNull { it.name.equals(n, true) }
            state.copy(drafts = state.drafts + Draft(n, d, b, sourceSession, System.currentTimeMillis(), target?.id))
        }
    }

    fun discard(draft: Draft): Boolean = update { it.copy(drafts = it.drafts - draft) }

    fun approve(draft: Draft, reason: String): Boolean = update { state ->
        if (draft !in state.drafts) return@update state
        val revision = Revision(draft.body, reason.take(240), System.currentTimeMillis(), draft.sourceSession)
        val target = state.skills.firstOrNull { it.id == draft.targetId }
        val skills = if (target != null) {
            if (target.history.size >= MAX_REVISIONS) return@update state
            state.skills.map { if (it.id != target.id) it else it.copy(description = draft.description, history = it.history + revision) }
        } else {
            if (draft.targetId != null || state.skills.size >= MAX_SKILLS || state.skills.any { it.name.equals(draft.name, true) }) return@update state
            state.skills + Skill(UUID.randomUUID().toString(), draft.name, draft.description, listOf(revision))
        }
        state.copy(skills = skills, drafts = state.drafts - draft)
    }

    /** Never auto-inject generated instructions into an agent turn that has tools. */
    fun select(name: String, userNames: Collection<String>): Skill? {
        if (userNames.any { it.equals(name.trim(), ignoreCase = true) }) return null
        return state.value.skills.firstOrNull { !it.archived && it.name.equals(name.trim(), ignoreCase = true) }
    }

    companion object {
        private const val MAX_SKILLS = 80
        private const val MAX_REVISIONS = 32
        private const val MAX_BYTES = 8_000_000L
        private val instances = mutableMapOf<String, AgentSkillLibrary>()
        @Synchronized fun at(appFiles: File): AgentSkillLibrary {
            val directory = File(appFiles, "minis-agent-skill-library")
            return instances.getOrPut(directory.absolutePath) { AgentSkillLibrary(directory) }
        }
    }
}
