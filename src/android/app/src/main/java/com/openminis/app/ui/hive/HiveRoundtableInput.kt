package com.openminis.app.ui.hive

import com.openminis.app.data.model.AgentContentPart
import com.openminis.app.data.model.LLMMessage
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/** An anonymous request is rebuilt from user text, not forwarded chat messages or attribution. */
internal class HiveRoundtableInput(history: List<LLMMessage>) {
    private data class Source(val id: String, val text: String, val truncated: Boolean, val omittedMedia: Boolean)
    private val sources = history.asReversed().asSequence()
        .filter { it.role == LLMMessage.Role.USER }
        .take(4).toList().asReversed().mapIndexed { index, message ->
            val limit = if (index == 0) 12_000 else 8_000
            val text = buildString {
                val parts = message.contentParts.filterIsInstance<AgentContentPart.Text>()
                val values = if (parts.isEmpty()) listOf(message.content) else parts.map { it.text }
                for (part in values) {
                    if (length > limit) break
                    if (isNotEmpty()) append('\n')
                    append(part.take((limit + 1 - length).coerceAtLeast(0)))
                }
            }
            Source("S${index + 1}", text.take(limit), text.length > limit,
                message.imageParts.isNotEmpty() || message.audioParts.isNotEmpty() ||
                    message.contentParts.any { it is AgentContentPart.ImageData })
        }
    val ids = sources.filter { it.text.isNotBlank() }.map { it.id }.toSet()

    fun message(request: HiveRoundtableRunner.Request): LLMMessage = LLMMessage(LLMMessage.Role.USER, buildJsonObject {
        val selected = if (request.source == null) sources else sources.filter { it.id == request.source }
        put("suppliedSources", buildJsonObject { selected.forEach { source -> put(source.id, buildJsonObject {
            put("text", JsonPrimitive(source.text)); put("truncated", JsonPrimitive(source.truncated))
            put("nonTextOmitted", JsonPrimitive(source.omittedMedia))
        }) } })
        if (request.source == null) sources.lastOrNull()?.let { put("latestUserRequest", JsonPrimitive(it.id)) }
        request.data?.let { put("roundtableData", it) }
    }.toString())
}
