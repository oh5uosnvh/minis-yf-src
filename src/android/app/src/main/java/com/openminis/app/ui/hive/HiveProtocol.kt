package com.openminis.app.ui.hive

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import java.util.UUID

@Serializable(with = HiveModeSerializer::class)
internal enum class HiveMode { COLLABORATE, INDEPENDENT, ROUNDTABLE }

/** Maps the removed mode at the wire boundary for both session settings and room history. */
internal object HiveModeSerializer : KSerializer<HiveMode> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("com.openminis.app.ui.hive.HiveMode", PrimitiveKind.STRING)

    override fun deserialize(decoder: Decoder): HiveMode = when (val value = decoder.decodeString()) {
        "COLLABORATE", "COMMANDER" -> HiveMode.COLLABORATE
        "INDEPENDENT" -> HiveMode.INDEPENDENT
        "ROUNDTABLE" -> HiveMode.ROUNDTABLE
        else -> throw SerializationException("Unknown hive mode: $value")
    }

    override fun serialize(encoder: Encoder, value: HiveMode) = encoder.encodeString(value.name)
}

@Serializable
internal data class HiveAttachment(val name: String, val mime: String, val bytes: Int, val id: String = UUID.randomUUID().toString())

@Serializable
internal data class HiveMember(
    val entryId: String,
    val label: String,
    val personaId: String? = null,
    // Older sessions used model-entry ids for message attribution.
    val seatId: String = entryId,
)

@Serializable
internal data class HivePost(
    val author: String?,
    val body: String,
    val files: List<HiveAttachment> = emptyList(),
    val failed: Boolean = false,
    val recipients: List<String> = emptyList(),
)

@Serializable
internal data class HiveRoom(
    val title: String,
    val objective: String,
    val mode: HiveMode,
    val members: List<HiveMember>,
    val folder: String? = null,
    val icon: HiveAttachment? = null,
    val posts: List<HivePost> = emptyList(),
    val id: String = UUID.randomUUID().toString(),
    val interrupted: Boolean = false,
)

/** A bounded local room planner. No model can enqueue calls, access files, or execute tools. */
internal object HiveProtocol {
    const val MAX_MEMBERS = 4
    const val MAX_FILES = 6
    const val MAX_FILE_BYTES = 2 * 1024 * 1024
    const val MAX_MESSAGE_BYTES = 5 * 512 * 1024
    const val MAX_HISTORY = 18
    const val MAX_POST_CHARS = 8000
    const val MAX_TEXT_ATTACHMENT_CHARS = 10_000

    fun recipients(room: HiveRoom, only: String?): List<HiveMember> =
        room.members.filter { only == null || it.entryId == only }

    fun safeName(name: String): String = name.substringAfterLast('/').substringAfterLast('\\')
        .filterNot { it.isISOControl() || it in "<>:\"|?*" }.trim().trimStart('.').take(100)
        .ifBlank { "attachment" }

    fun transcript(posts: List<HivePost>, member: HiveMember, independent: Boolean): String = posts
        .asSequence().filterNot { it.failed }
        .filter { it.recipients.isEmpty() || member.entryId in it.recipients }
        .filter { it.author == null || (!independent || it.author == member.entryId) }
        .toList().takeLast(MAX_HISTORY)
        .joinToString("\n\n") {
            val author = if (it.author == null) "User" else if (it.author == member.entryId) "Your earlier reply" else "Another member"
            "$author: ${it.body.take(2_000)}"
        }

    fun imageMime(data: ByteArray): String? = when {
        data.size >= 8 && data.copyOfRange(0, 8).contentEquals(byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)) -> "image/png"
        data.size >= 3 && data[0] == 0xff.toByte() && data[1] == 0xd8.toByte() && data[2] == 0xff.toByte() -> "image/jpeg"
        data.size >= 6 && data.copyOfRange(0, 6).decodeToString() in setOf("GIF87a", "GIF89a") -> "image/gif"
        data.size >= 12 && data.copyOfRange(0, 4).decodeToString() == "RIFF" && data.copyOfRange(8, 12).decodeToString() == "WEBP" -> "image/webp"
        else -> null
    }
}
