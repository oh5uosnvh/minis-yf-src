package com.openminis.app.ui.hive

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

@Serializable
internal data class HiveSessionConfig(
    val enabled: Boolean = false,
    val mode: HiveMode = HiveMode.COLLABORATE,
    val members: List<HiveMember> = emptyList(),
) {
    val active: Boolean get() = enabled && members.isNotEmpty()
}

/** Android-only session wrapper field. Carries no credentials or mount grants. */
internal object HiveSettingsRecord {
    const val FIELD = "yfHiveSettings"
    private val json = Json { ignoreUnknownKeys = true }

    fun encode(config: HiveSessionConfig): JsonElement = json.encodeToJsonElement(HiveSessionConfig.serializer(), config)

    fun decode(value: JsonElement): HiveSessionConfig {
        require(value is JsonObject)
        val config = json.decodeFromJsonElement(HiveSessionConfig.serializer(), value)
        require(config.members.size <= HiveProtocol.MAX_MEMBERS)
        require(config.members.all { it.entryId.isNotBlank() && it.seatId.isNotBlank() })
        require(config.members.distinctBy { it.seatId }.size == config.members.size)
        require(config.members.distinctBy { it.entryId }.size == config.members.size)
        return config
    }
}
