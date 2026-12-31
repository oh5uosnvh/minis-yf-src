package com.openminis.app.ui.hive

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
internal data class HiveSessionConfig(
    val enabled: Boolean = false,
    val mode: HiveMode = HiveMode.COLLABORATE,
    val members: List<HiveMember> = emptyList(),
) {
    val active: Boolean get() = enabled && members.isNotEmpty()
}

/** Session metadata only. The chat database remains the sole owner of the transcript. */
internal class HiveSessionSettings private constructor(context: Context) {
    private val prefs = context.getSharedPreferences("yf_hive_sessions", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }
    private val _enabled = MutableStateFlow<Set<String>>(emptySet())
    val enabled = _enabled.asStateFlow()

    fun read(id: String): HiveSessionConfig? = prefs.getString(id, null)?.let { encoded ->
        runCatching { json.decodeFromString<HiveSessionConfig>(encoded) }.getOrNull()
    }

    suspend fun refresh() = withContext(Dispatchers.IO) {
        synchronized(prefs) {
            _enabled.value = prefs.all.keys.filterTo(mutableSetOf()) { read(it)?.active == true }
        }
    }

    suspend fun write(id: String, config: HiveSessionConfig) = withContext(Dispatchers.IO) {
        synchronized(prefs) {
            check(prefs.edit().putString(id, json.encodeToString(HiveSessionConfig.serializer(), config)).commit())
            _enabled.update { if (config.active) it + id else it - id }
        }
    }

    companion object {
        @Volatile private var instance: HiveSessionSettings? = null
        fun get(context: Context): HiveSessionSettings = instance ?: synchronized(this) {
            instance ?: HiveSessionSettings(context.applicationContext).also { instance = it }
        }
    }
}
