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
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout

/** A bounded, local discussion turn. It does not claim DSH Go protocol compatibility. */
internal class HiveChatRunner(private val context: Context, private val repo: ProviderRepository) {
    suspend fun run(
        sessionId: String,
        config: HiveSessionConfig,
        history: List<LLMMessage>,
        progress: (HiveMember, HiveMemberPhase) -> Unit,
        publish: suspend (HiveMember, HiveMemberPhase, String) -> Unit,
    ) {
        config.members.forEach { progress(it, HiveMemberPhase.WAITING) }
        val personas = PersonaStore.load(context)
        val inputs = normalize(history)
        suspend fun ask(member: HiveMember, phase: HiveMemberPhase, instruction: String): String? {
            progress(member, phase)
            val answer = try {
                withTimeout(120_000) {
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
                }
            } catch (_: TimeoutCancellationException) {
                null
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (answer == null) progress(member, HiveMemberPhase.FAILED)
            return answer
        }
        val result = HiveModeRunner.run(config, ::ask) { member, phase, reply ->
            publish(member, phase, reply)
            progress(member, HiveMemberPhase.COMPLETED)
        }
        if (config.mode == HiveMode.COMMANDER) {
            when (result.failure) {
                HiveModeRunner.Failure.NO_WORKERS -> error(context.getString(com.openminis.app.R.string.yf_hive_commander_no_workers))
                HiveModeRunner.Failure.PLAN_FAILED -> error(context.getString(com.openminis.app.R.string.yf_hive_commander_plan_failed))
                HiveModeRunner.Failure.FINAL_FAILED -> error(context.getString(com.openminis.app.R.string.yf_hive_commander_final_failed))
                null -> Unit
            }
            check(result.reviewed) { context.getString(com.openminis.app.R.string.yf_hive_commander_final_failed) }
        } else {
            check(result.answered > 0) { context.getString(com.openminis.app.R.string.yf_hive_run_error) }
            check(config.members.size == 1 || result.reviewed) {
                context.getString(com.openminis.app.R.string.yf_hive_review_failed)
            }
        }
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
