package com.openminis.app.data.repository

import android.content.Context
import com.openminis.app.skills.PluginMarket
import com.openminis.app.skills.PluginModels
import com.openminis.app.skills.PluginSessionStore
import com.openminis.app.skills.PluginStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * [YF-plugin-market-spec] UI/repository facade over the installed-plugin store
 * and the DSH Go market.
 *
 * Holds no state that isn't derivable from disk/DB — it is the object the UI
 * (Settings → 插件, the session plugin sheet, the chat menu) talks to, while the
 * pure/statically-accessible pieces live in [PluginStore], [PluginMarket] and
 * [PluginSessionStore] so the prompt builders can reach them without a cycle.
 */
class PluginRepository(private val context: Context) {

    data class MarketUiState(
        val loading: Boolean = false,
        val snapshot: PluginModels.MarketSnapshot? = null,
        val error: String? = null,
        val lastUpdated: Long = 0L,
    )

    private val appContext = context.applicationContext

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _plugins = MutableStateFlow<List<PluginStore.InstalledPlugin>>(emptyList())
    val plugins: StateFlow<List<PluginStore.InstalledPlugin>> = _plugins.asStateFlow()

    private val _market = MutableStateFlow(MarketUiState())
    val market: StateFlow<MarketUiState> = _market.asStateFlow()

    private val prefs = appContext.getSharedPreferences("plugin_market", Context.MODE_PRIVATE)

    /** User-editable market root. Persisted locally; refresh pulls from it. */
    var baseUrl: String
        get() {
            val saved = prefs.getString("base_url", null)?.trim()
            // [YF-plugin-market-real] The old default host is dead (NXDOMAIN);
            // anyone who ever pressed Refresh in the previous build has it
            // persisted — migrate them to the live catalogue.
            if (saved.isNullOrEmpty() || saved.trimEnd('/') == LEGACY_DEAD_BASE) return PluginMarket.DEFAULT_BASE
            return saved
        }
        set(value) {
            prefs.edit().putString("base_url", value.trim()).apply()
        }

    private companion object {
        const val LEGACY_DEAD_BASE = "https://go.dshtui.com/market"
    }

    init {
        refreshInstalled()
    }

    fun refreshInstalled() {
        _plugins.value = PluginStore.listInstalled(appContext)
    }

    /**
     * Show the cached catalogue immediately (cheap), then fetch fresh. If the
     * fetch fails the cached copy stays on screen with a "刷新失败" hint — never
     * a crash, never a blank list when a cache exists.
     */
    fun loadMarket() {
        scope.launch {
            // Reading/parsing the cached catalogue is I/O-heavy: never on main.
            PluginMarket.loadCached(appContext)?.let { snap ->
                if (_market.value.snapshot == null) _market.value = _market.value.copy(snapshot = snap)
            }
            _market.value = _market.value.copy(loading = true, error = null)
            val result = PluginMarket.refresh(appContext, baseUrl)
            result.onSuccess { snap ->
                _market.value = MarketUiState(
                    loading = false,
                    snapshot = snap,
                    error = null,
                    lastUpdated = System.currentTimeMillis(),
                )
            }.onFailure { e ->
                val cached = PluginMarket.loadCached(appContext) ?: _market.value.snapshot
                _market.value = MarketUiState(
                    loading = false,
                    snapshot = cached,
                    error = "刷新失败：${e.message ?: "网络错误"}",
                    lastUpdated = _market.value.lastUpdated,
                )
            }
        }
    }

    suspend fun install(
        plugin: PluginModels.MarketPlugin,
        skillRepository: SkillRepository,
    ): PluginMarket.InstallResult = withContext(Dispatchers.IO) {
        val policy = _market.value.snapshot?.policy ?: PluginModels.Policy()
        val result = PluginMarket.install(appContext, plugin, policy, skillRepository)
        if (result.ok) refreshInstalled()
        result
    }

    fun uninstall(pluginId: String, skillRepository: SkillRepository): List<String> {
        val removed = PluginStore.uninstall(appContext, pluginId, skillRepository)
        refreshInstalled()
        return removed
    }

    // -- Session toggles (delegate to the shared store) ------------------

    fun isEnabledForSession(pluginId: String, sessionId: String): Boolean =
        PluginSessionStore.isEnabledForSession(appContext, pluginId, sessionId)

    fun setSessionOverride(sessionId: String, pluginId: String, enabled: Boolean) {
        PluginSessionStore.setOverride(appContext, sessionId, pluginId, enabled)
    }

    fun setAllForSession(sessionId: String, pluginIds: List<String>, enabled: Boolean) {
        PluginSessionStore.setAll(appContext, sessionId, pluginIds, enabled)
    }

    fun renameSessionOverrides(fromDraft: String, toReal: String) {
        PluginSessionStore.renameSessionOverrides(appContext, fromDraft, toReal)
    }

    fun clearSessionOverrides(sessionId: String) {
        PluginSessionStore.clearSessionOverrides(appContext, sessionId)
    }
}
