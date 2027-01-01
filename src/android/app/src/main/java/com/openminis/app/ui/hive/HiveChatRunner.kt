package com.openminis.app.ui.hive

import android.content.Context
import com.openminis.app.agent.PersonaStore
import com.openminis.app.auth.ClaudeOAuthManager
import com.openminis.app.data.model.AgentContentPart
import com.openminis.app.data.model.LLMMessage
import com.openminis.app.data.repository.ProviderRepository
import com.openminis.app.provider.ProviderFactory
import com.openminis.app.provider.anthropic.AnthropicProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/** A bounded, local discussion turn. It does not claim DSH Go protocol compatibility. */
internal class HiveChatRunner(private val context: Context, private val repo: ProviderRepository) {
    suspend fun run(
        sessionId: String,
        config: HiveSessionConfig,
        history: List<LLMMessage>,
        progress: (HiveMember, HiveMemberPhase) -> Unit,
        roster: HiveTurnRoster,
        publish: suspend (HiveMember, HiveMemberPhase, String, String?) -> Unit,
    ) {
        if (config.mode == HiveMode.ROUNDTABLE) {
            runRoundtable(config.members, history, progress, roster, publish)
            return
        }
        config.members.forEach { progress(it, HiveMemberPhase.WAITING) }
        val personas = PersonaStore.load(context)
        val inputs = normalize(history)
        suspend fun ask(member: HiveMember, phase: HiveMemberPhase, instruction: String): String? {
            if (!roster.allows(member)) return null
            progress(member, phase)
            val answer = withTimeoutOrNull(120_000) { roster.request(member) {
                try {
                    val entry = requireNotNull(repo.allVisibleEntries().firstOrNull { it.id == member.entryId && it.model.isTextOutput })
                    val instance = requireNotNull(repo.instance(entry.providerInstanceId)?.takeIf { it.isEnabled })
                    val credential = requireNotNull(repo.requestCredential(instance))
                    val provider = ProviderFactory.create(instance, credential, entry.model, context, sessionId, entry.overrides)
                    val persona = member.personaId?.let(personas::byId) ?: personas.activePersona()
                    val prefix = if ((provider as? AnthropicProvider)?.isOAuth == true)
                        ClaudeOAuthManager.ANTHROPIC_OAUTH_IDENTIFIER_PROMPT + "\n\n" else ""
                    val prompt = prefix + "You are a member of a multi-model discussion. Answer in the user's language. " +
                        "You have no enabled tools in this discussion. Never claim to have run a command or read files you were not given. " +
                        instruction + (persona?.let { "\n\nPersona:\n" + PersonaStore.soulOf(context, it).body }.orEmpty())
                    val memberHistory = if (config.mode == HiveMode.INDEPENDENT && phase != HiveMemberPhase.REVIEWING) {
                        independentHistory(inputs, member.seatId)
                    } else inputs
                    val result = provider.sendMessage(memberHistory, prompt, minOf(4096, entry.model.maxOutputTokens ?: 4096)).text.trim()
                    result.takeIf { it.isNotEmpty() }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
            } }
            if (answer == null) progress(member, HiveMemberPhase.FAILED)
            return answer
        }
        val result = HiveModeRunner.run(config, ::ask, publish = { member, phase, reply ->
            roster.publish(member) { publish(member, phase, reply, null) }
            progress(member, HiveMemberPhase.COMPLETED)
        }, eligible = roster::allows, publishPlan = { member, assignments ->
            val text = assignments.joinToString("\n\n") { (target, work) ->
                "${work.slot}. ${HiveRoundtablePresentation.inert(target.label)}: ${HiveRoundtablePresentation.inert(work.text)}"
            }
            roster.publish(member) { publish(member, HiveMemberPhase.PLANNING, text, "plan") }
        })
        val active = config.members.count(roster::allows)
        if (active == 0) return
        check(result.answered > 0) { context.getString(com.openminis.app.R.string.yf_hive_run_error) }
        check(active == 1 || result.reviewed) {
            context.getString(com.openminis.app.R.string.yf_hive_review_failed)
        }
    }

    private suspend fun runRoundtable(
        members: List<HiveMember>,
        history: List<LLMMessage>,
        progress: (HiveMember, HiveMemberPhase) -> Unit,
        roster: HiveTurnRoster,
        publish: suspend (HiveMember, HiveMemberPhase, String, String?) -> Unit,
    ) {
        val supplied = HiveRoundtableInput(history)
        val entries = repo.allVisibleEntries().associateBy { it.id }
        val identities = members.flatMap { member ->
            val entry = entries[member.entryId]
            val instance = entry?.let { repo.instance(it.providerInstanceId) }
            listOfNotNull(member.label, member.entryId, member.seatId, entry?.model?.id, entry?.model?.displayName,
                entry?.model?.provider, instance?.label, instance?.providerType?.name)
        }
        val presentation = HiveRoundtablePresentation(context)
        members.forEach { progress(it, HiveMemberPhase.WAITING) }
        val result = HiveRoundtableRunner.run(members, supplied.ids, HiveRoundtableProtocol.redactor(identities),
            ask = { member, request ->
                progress(member, request.phase)
                roster.request(member) {
                    try {
                    val entry = requireNotNull(entries[member.entryId]?.takeIf { it.model.isTextOutput })
                    val instance = requireNotNull(repo.instance(entry.providerInstanceId)?.takeIf { it.isEnabled })
                    val credential = requireNotNull(repo.requestCredential(instance))
                    // No persona, provider session ID or arbitrary body overrides in anonymous requests.
                    val provider = ProviderFactory.create(instance, credential, entry.model, context, sessionId = null)
                    val prefix = if ((provider as? AnthropicProvider)?.isOAuth == true)
                        ClaudeOAuthManager.ANTHROPIC_OAUTH_IDENTIFIER_PROMPT + "\n\n" else ""
                    val cap = if (request.phase == HiveMemberPhase.REVIEWING) HiveRoundtableRunner.FINAL_TOKENS else HiveRoundtableRunner.TURN_TOKENS
                    provider.sendMessage(listOf(supplied.message(request)), prefix + request.instruction,
                        minOf(cap, entry.model.maxOutputTokens ?: cap), tools = emptyList()).text
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                }
            },
            publishOpening = { member, proposal ->
                roster.publish(member) { publish(member, HiveMemberPhase.ANSWERING, presentation.opening(proposal), null) }
                progress(member, HiveMemberPhase.COMPLETED)
            },
            onInvalid = { progress(it, HiveMemberPhase.FAILED) },
            eligible = roster::allows,
            discuss = { member, event ->
                val kind = when (event) {
                    is HiveRoundtableRunner.Discussion.Challenge -> "challenge"
                    is HiveRoundtableRunner.Discussion.Reply -> "defense"
                    is HiveRoundtableRunner.Discussion.Check -> "check"
                }
                roster.publish(member) { publish(member, HiveMemberPhase.ANSWERING, presentation.discussion(event), kind) }
                progress(member, HiveMemberPhase.COMPLETED)
            },
        )
        if (members.none(roster::allows)) return
        checkNotNull(result) { context.getString(com.openminis.app.R.string.yf_hive_roundtable_no_openings) }
        roster.publish(result.synthesizer) { publish(result.synthesizer, HiveMemberPhase.REVIEWING, presentation.final(result), null) }
        if (result.deliverable != null) progress(result.synthesizer, HiveMemberPhase.COMPLETED)
    }

    companion object {
        internal fun independentHistory(history: List<LLMMessage>, memberId: String): List<LLMMessage> =
            history.filter { it.role == LLMMessage.Role.USER || !it.hiveReview && (it.hiveMemberId == null || it.hiveMemberId == memberId) }

        /** Keep images/text in the original order; don't forward dangling tool call/result IDs. */
        internal fun normalize(history: List<LLMMessage>): List<LLMMessage> = history.mapNotNull { msg ->
            val parts = msg.contentParts.filter { it is AgentContentPart.Text || it is AgentContentPart.ImageData }
            if (parts.isEmpty() && msg.contentParts.isNotEmpty()) return@mapNotNull null
            if (msg.content.isBlank() && parts.isEmpty() && msg.imageParts.isEmpty() && msg.audioParts.isEmpty()) null
            else msg.copy(contentParts = parts)
        }.dropWhile { it.role != LLMMessage.Role.USER }
    }
}
