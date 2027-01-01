package com.openminis.app.skills

import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Separate from the ordinary skill repository and not mounted in the agent sandbox. */
internal class AgentSkillLibrary(private val directory: File) {
    @Serializable data class Revision(
        val body: String, val reason: String, val at: Long, val sourceSession: String? = null,
        val description: String? = null, val validation: AgentSkillValidation? = null,
        val signal: AgentSkillSignal? = null, val automatic: Boolean = false,
    )
    @Serializable data class Draft(
        val name: String, val description: String, val body: String, val sourceSession: String, val at: Long,
        val targetId: String? = null, val baseVersion: Int? = null,
        val validation: AgentSkillValidation? = null, val signal: AgentSkillSignal? = null,
        val id: String = "", val edited: Boolean = false,
    )
    @Serializable data class CompletedTask(
        val session: String, val replyId: String, val at: Long,
        val skillId: String? = null, val skillVersion: Int? = null, val userId: String? = null,
    )
    @Serializable data class Feedback(
        val task: CompletedTask, val kind: AgentSkillSignal, val at: Long,
        val outcome: FeedbackOutcome = FeedbackOutcome.STARTED, val proposal: String? = null,
    )
    @Serializable enum class FeedbackOutcome { STARTED, NO_PROPOSAL, REVIEW, AUTO_APPROVED }
    enum class ProposalResult { NOT_SAVED, REVIEW, AUTO_APPROVED }
    @Serializable data class Skill(
        val id: String,
        val name: String,
        val description: String,
        val history: List<Revision>,
        val archived: Boolean = false,
        val uses: Int = 0,
        val lastUsed: Long? = null,
        val userTouched: Boolean = false,
        val versionOffset: Int = 0,
    ) {
        val current: Revision get() = history.last()
        val version: Int get() = versionOffset + history.size
    }
    @Serializable data class State(
        val paused: Boolean = false, val skills: List<Skill> = emptyList(), val drafts: List<Draft> = emptyList(),
        val autoApprove: Boolean = false, val completed: List<CompletedTask> = emptyList(),
        val feedback: List<Feedback> = emptyList(), val proposalEpoch: Long = 0,
    )

    val learningGate = Mutex()
    private val file = File(directory, "library.json")
    private val json = Json { ignoreUnknownKeys = true }
    private var loadFailed = false
    private val _state = MutableStateFlow(read())
    val state = _state.asStateFlow()

    private fun read(): State = try {
        if (file.exists()) {
            require(file.length() in 1..MAX_BYTES)
            json.decodeFromString<State>(file.readText()).let { stored ->
                val restored = stored.copy(drafts = stored.drafts.map {
                    // Old revisions have no base version. Leave them unapprovable until explicitly revised.
                    if (it.id.isEmpty()) it.copy(id = UUID.randomUUID().toString()) else it
                })
                require(restored.skills.size <= MAX_SKILLS)
                require(restored.skills.distinctBy { it.id }.size == restored.skills.size)
                require(restored.skills.all { it.history.isNotEmpty() && it.history.size <= MAX_REVISIONS && it.versionOffset >= 0 })
                restored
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

    fun setPaused(paused: Boolean) = update {
        if (it.paused == paused) it else it.copy(paused = paused, proposalEpoch = it.proposalEpoch + 1)
    }
    fun setAutoApprove(enabled: Boolean) = update { it.copy(autoApprove = enabled) }

    fun save(name: String, description: String, body: String, reason: String, id: String? = null): Boolean {
        val n = name.trim(); val d = description.trim(); val b = body.trim()
        if (!AgentSkillSafety.valid(n, d, b) || reason.length > 240) return false
        return update { state ->
            if (state.skills.any { it.id != id && it.name.equals(n, true) }) return@update state
            val revision = Revision(b, reason, System.currentTimeMillis(), description = d)
            if (id == null) {
                if (state.skills.size >= MAX_SKILLS) state else state.copy(skills = state.skills +
                    Skill(UUID.randomUUID().toString(), n, d, listOf(revision), userTouched = true))
            } else state.copy(skills = state.skills.map { skill ->
                if (skill.id != id) skill else skill.append(revision).copy(name = n, userTouched = true)
            })
        }
    }

    fun rollback(id: String, version: Int, reason: String): Boolean = update { state ->
        state.copy(skills = state.skills.map { skill ->
            val revision = skill.history.getOrNull(version - skill.versionOffset - 1)
            val description = revision?.description ?: skill.description
            if (skill.id != id || revision == null || version == skill.version ||
                !AgentSkillSafety.valid(skill.name, description, revision.body)) skill else skill.append(
                revision.copy(reason = reason.take(240), at = System.currentTimeMillis(), description = description, automatic = false),
            ).copy(userTouched = true)
        })
    }

    private fun Skill.append(revision: Revision): Skill {
        val next = history + revision
        return copy(description = revision.description ?: description, history = next.takeLast(MAX_REVISIONS),
            versionOffset = versionOffset + (next.size - MAX_REVISIONS).coerceAtLeast(0))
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
            .filter { !it.archived && AgentSkillSafety.valid(it.name, it.description, it.current.body) && userNames.none { name -> name.equals(it.name, ignoreCase = true) } }
            .map { it to words.count { word -> it.name.contains(word, true) || it.description.contains(word, true) } }
            .filter { words.isEmpty() || it.second > 0 }
            .sortedWith(compareByDescending<Pair<Skill, Int>> { it.second }.thenByDescending { it.first.lastUsed ?: 0L })
            .take(6).map { it.first }.toList()
    }

    fun recordCompletion(task: CompletedTask) = update { state ->
        // Keep only the newest eligible completion per chat. No transcript text is stored here.
        if (state.paused) state else state.copy(completed = (state.completed.filterNot { it.session == task.session } + task).takeLast(MAX_FEEDBACK))
    }

    fun beginFeedback(task: CompletedTask, kind: AgentSkillSignal, epoch: Long, now: Long) = update { state ->
        if (state.paused || state.proposalEpoch != epoch || task !in state.completed || now - task.at !in 0..FEEDBACK_TTL ||
            state.feedback.any { it.task.session == task.session && it.task.replyId == task.replyId }) state else
            state.copy(feedback = (state.feedback + Feedback(task, kind, now)).takeLast(MAX_FEEDBACK))
    }

    fun finishFeedback(task: CompletedTask) = update { state ->
        state.copy(feedback = state.feedback.map {
            if (it.task == task && it.outcome == FeedbackOutcome.STARTED) it.copy(outcome = FeedbackOutcome.NO_PROPOSAL) else it
        })
    }

    fun propose(
        candidate: AgentSkillCandidate, sourceSession: String, userNames: Collection<String>, epoch: Long,
        validation: AgentSkillValidation?, task: CompletedTask? = null,
    ): ProposalResult {
        val (name, description, body, scenario) = candidate.sanitized() ?: return ProposalResult.NOT_SAVED
        if (userNames.any { it.equals(name, true) } || (validation != null && validation.scenario != scenario)) return ProposalResult.NOT_SAVED
        var result = ProposalResult.NOT_SAVED
        val stored = update { state ->
            if (state.paused || state.proposalEpoch != epoch || state.drafts.any { it.name.equals(name, true) }) return@update state
            val evidence = task?.let { t -> state.feedback.firstOrNull { it.task == t && it.outcome == FeedbackOutcome.STARTED } }
            if (task != null && evidence == null) return@update state
            val target = state.skills.firstOrNull { it.name.equals(name, true) }
            // Feedback on ordinary chat cannot silently take over an existing skill of the same name.
            if (task != null && (target?.id != task.skillId || target?.version != task.skillVersion)) return@update state
            if (target?.archived == true || (target?.current?.body == body && target.description == description)) return@update state
            val draft = Draft(target?.name ?: name, description, body, sourceSession, System.currentTimeMillis(), target?.id,
                target?.version, validation, evidence?.kind, UUID.randomUUID().toString())
            // Revisions always need human review: one held-out scenario cannot establish non-regression.
            val auto = evidence != null && target == null && state.autoApprove && validation?.passed == true
            val next = if (auto) promote(state, draft, "Auto-approved after held-out validation", automatic = true)
                ?: return@update state else {
                if (state.drafts.size >= MAX_DRAFTS || (target == null && state.skills.size >= MAX_SKILLS)) return@update state
                state.copy(drafts = state.drafts + draft)
            }
            result = if (auto) ProposalResult.AUTO_APPROVED else ProposalResult.REVIEW
            next.copy(feedback = next.feedback.map {
                if (it != evidence) it else it.copy(proposal = name,
                    outcome = if (auto) FeedbackOutcome.AUTO_APPROVED else FeedbackOutcome.REVIEW)
            })
        }
        return if (stored) result else ProposalResult.NOT_SAVED
    }

    // Kept for the existing explicit proposal API; it never auto-approves.
    fun propose(name: String, description: String, body: String, sourceSession: String, userNames: Collection<String>) =
        propose(AgentSkillCandidate(name, description, body, AgentSkillScenario.SUMMARY), sourceSession, userNames,
            state.value.proposalEpoch, validation = null) == ProposalResult.REVIEW

    fun discard(draft: Draft): Boolean = update { it.copy(drafts = it.drafts - draft) }

    fun reviseDraft(draft: Draft, body: String): Boolean = update { state ->
        val revised = body.trim()
        val target = state.skills.firstOrNull { it.id == draft.targetId }
        if (draft !in state.drafts || !AgentSkillSafety.valid(draft.name, draft.description, revised) ||
            (draft.targetId != null && (target == null || target.archived || target.version != draft.baseVersion && draft.baseVersion != null))) return@update state
        state.copy(drafts = state.drafts.map {
            if (it != draft) it else draft.copy(body = revised, validation = null, edited = true, baseVersion = target?.version)
        })
    }

    fun approve(draft: Draft, reason: String, userNames: Collection<String> = emptyList()): Boolean = update { state ->
        if (draft !in state.drafts || userNames.any { it.equals(draft.name, true) }) state
        else promote(state, draft, reason, automatic = false) ?: state
    }

    private fun promote(state: State, draft: Draft, reason: String, automatic: Boolean): State? {
        if (!AgentSkillSafety.valid(draft.name, draft.description, draft.body)) return null
        val revision = Revision(draft.body, reason.take(240), System.currentTimeMillis(), draft.sourceSession,
            draft.description, draft.validation, draft.signal, automatic)
        val target = state.skills.firstOrNull { it.id == draft.targetId }
        val skills = if (target != null) {
            if (target.archived || target.version != draft.baseVersion || target.name != draft.name) return null
            state.skills.map { if (it.id != target.id) it else it.append(revision) }
        } else {
            if (draft.targetId != null || state.skills.size >= MAX_SKILLS || state.skills.any { it.name.equals(draft.name, true) }) return null
            state.skills + Skill(UUID.randomUUID().toString(), draft.name, draft.description, listOf(revision))
        }
        return state.copy(skills = skills, drafts = state.drafts - draft)
    }

    /** Never auto-inject generated instructions into an agent turn that has tools. */
    fun select(name: String, userNames: Collection<String>): Skill? {
        if (userNames.any { it.equals(name.trim(), ignoreCase = true) }) return null
        return state.value.skills.firstOrNull { !it.archived && it.name.equals(name.trim(), ignoreCase = true) && AgentSkillSafety.valid(it.name, it.description, it.current.body) }
    }

    companion object {
        private const val MAX_SKILLS = 80
        private const val MAX_DRAFTS = 12
        private const val MAX_FEEDBACK = 64
        private const val FEEDBACK_TTL = 7 * 24 * 60 * 60 * 1000L
        private const val MAX_REVISIONS = 32
        private const val MAX_BYTES = 8_000_000L
        private val instances = mutableMapOf<String, AgentSkillLibrary>()
        @Synchronized fun at(appFiles: File): AgentSkillLibrary {
            val directory = File(appFiles, "minis-agent-skill-library")
            return instances.getOrPut(directory.absolutePath) { AgentSkillLibrary(directory) }
        }
    }
}
