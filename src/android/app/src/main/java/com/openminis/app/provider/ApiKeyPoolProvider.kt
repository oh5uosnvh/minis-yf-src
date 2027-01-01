package com.openminis.app.provider

import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.LLMMessage
import com.openminis.app.data.model.LLMModel
import com.openminis.app.data.model.LLMResponse
import com.openminis.app.data.model.LLMStreamChunk
import com.openminis.app.data.model.ThinkingLevel
import com.openminis.app.network.NetworkTagged
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow

internal class ApiKeyPoolProvider(
    private val pool: ApiKeyPoolRuntime,
    initialKey: String,
    initialModel: LLMModel,
    private val factory: (String, LLMModel) -> LLMProvider,
) : LLMProvider, NetworkTagged {
    @Volatile private var requestedModel: LLMModel = initialModel
    @Volatile private var delegate: LLMProvider? = factory(initialKey, initialModel)

    internal fun currentProvider(): LLMProvider? = delegate
    override val name: String get() = delegate?.name ?: "Provider"
    override var model: LLMModel
        get() = requestedModel
        set(value) { requestedModel = value; delegate?.model = value }

    var quotaInstanceId: String?
        get() = (delegate as? com.openminis.app.provider.openai.OpenAIProvider)?.quotaInstanceId
        set(value) { (delegate as? com.openminis.app.provider.openai.OpenAIProvider)?.quotaInstanceId = value }
    var thinkingRuleInstanceId: String?
        get() = (delegate as? com.openminis.app.provider.openai.OpenAIProvider)?.thinkingRuleInstanceId
        set(value) { (delegate as? com.openminis.app.provider.openai.OpenAIProvider)?.thinkingRuleInstanceId = value }
    var responseIdleTimeoutSec: Int
        get() = (delegate as? com.openminis.app.provider.openai.OpenAIProvider)?.responseIdleTimeoutSec ?: ResponseIdleTimeoutSetting.DEFAULT_SECONDS
        set(value) { (delegate as? com.openminis.app.provider.openai.OpenAIProvider)?.responseIdleTimeoutSec = value }
    var expectedPromptTokens: Int
        get() = (delegate as? com.openminis.app.provider.openai.OpenAIProvider)?.expectedPromptTokens ?: 0
        set(value) { (delegate as? com.openminis.app.provider.openai.OpenAIProvider)?.expectedPromptTokens = value }
    var sessionId: String?
        get() = (delegate as? com.openminis.app.provider.openai.OpenAIProvider)?.sessionId
        set(value) { (delegate as? com.openminis.app.provider.openai.OpenAIProvider)?.sessionId = value }
    var modelOverrides: com.openminis.app.data.model.ModelOverrides?
        get() = (delegate as? com.openminis.app.provider.openai.OpenAIProvider)?.modelOverrides
        set(value) { (delegate as? com.openminis.app.provider.openai.OpenAIProvider)?.modelOverrides = value }
    var perRequestHeaders: ((org.json.JSONObject) -> Map<String, String>)?
        get() = (delegate as? com.openminis.app.provider.openai.OpenAIProvider)?.perRequestHeaders
        set(value) { (delegate as? com.openminis.app.provider.openai.OpenAIProvider)?.perRequestHeaders = value }
    override var netTag: String?
        get() = (delegate as? NetworkTagged)?.netTag
        set(value) { (delegate as? NetworkTagged)?.netTag = value }

    private fun build(key: String): LLMProvider = factory(key, requestedModel).also { current ->
        if (current is com.openminis.app.provider.openai.OpenAIProvider) {
            quotaInstanceId?.let { current.quotaInstanceId = it }
            thinkingRuleInstanceId?.let { current.thinkingRuleInstanceId = it }
            current.responseIdleTimeoutSec = responseIdleTimeoutSec
            current.expectedPromptTokens = expectedPromptTokens
            sessionId?.let { current.sessionId = it }
            modelOverrides?.let { current.modelOverrides = it }
            perRequestHeaders?.let { current.perRequestHeaders = it }
        }
        (current as? NetworkTagged)?.netTag = netTag
        delegate = current
    }

    internal suspend fun <T> withSelectedAdapter(block: suspend (LLMProvider) -> T): T =
        pool.call { key -> block(build(key)) }

    override suspend fun sendMessageClamped(messages: List<LLMMessage>, systemPrompt: String?, maxTokens: Int, temperature: Double?, imageParts: List<LLMMessage.ImagePart>, tools: List<AgentToolDefinition>, thinkingLevel: ThinkingLevel): LLMResponse =
        pool.call { key -> build(key).sendMessage(messages, systemPrompt, maxTokens, temperature, imageParts, tools, thinkingLevel) }

    override fun streamMessageClamped(messages: List<LLMMessage>, systemPrompt: String?, maxTokens: Int, temperature: Double?, imageParts: List<LLMMessage.ImagePart>, tools: List<AgentToolDefinition>, thinkingLevel: ThinkingLevel): Flow<LLMStreamChunk> = flow {
        pool.call { key ->
            val current = build(key)
            var emitted = false
            try {
                current.streamMessage(messages, systemPrompt, maxTokens, temperature, imageParts, tools, thinkingLevel).collect { chunk ->
                    emitted = true
                    emit(chunk)
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                if (emitted) throw NonRotatingStreamFailure(failure)
                throw failure
            }
        }
    }

    override fun effectiveMaxOutputTokens(model: LLMModel): Int = delegate?.effectiveMaxOutputTokens(model) ?: model.maxOutputTokens ?: 16_384
    override val defaultMaxOutputTokens: Int get() = delegate?.defaultMaxOutputTokens ?: 16_384
    override val streamTextIsMonolithic: Boolean get() = delegate?.streamTextIsMonolithic ?: false
    override fun echoesReasoningContent(thinkingLevel: ThinkingLevel): Boolean = delegate?.echoesReasoningContent(thinkingLevel) ?: false
}
