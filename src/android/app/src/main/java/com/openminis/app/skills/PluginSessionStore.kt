package com.openminis.app.skills

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.openminis.app.logging.AppLogger

/**
 * [YF-session-plugins] Per-session enable/disable state for installed plugins.
 *
 * Exactly parallel to [com.openminis.app.data.repository.SkillRepository]'s
 * `session_skill_overrides` table, but keyed on a plugin id instead of a skill
 * id and with the OPPOSITE default: a plugin is enabled for a session unless an
 * explicit override says otherwise (requirement: a newly installed plugin is ON
 * for the session by default, like skills with no global disable).
 *
 * The state lives in its own SQLite database (`plugin_overrides.db`) so it can be
 * read from three places that do not share an object instance — the system-prompt
 * builder ([com.openminis.app.agent.SystemPromptBuilder]), the skills fragment
 * ([com.openminis.app.data.repository.SkillRepository]) and the session sheet —
 * without threading a repository reference through all of them.
 */
object PluginSessionStore {

    private const val TAG = "Minis.SessionPlugins"
    private const val DB_NAME = "plugin_overrides.db"
    private const val DB_VERSION = 1

    @Volatile
    private var dbRef: SQLiteDatabase? = null

    private fun db(context: Context): SQLiteDatabase {
        dbRef?.let { return it }
        synchronized(this) {
            dbRef?.let { return it }
            val opened = Helper(context.applicationContext).writableDatabase
            dbRef = opened
            return opened
        }
    }

    /** True when [pluginId] is enabled for [sessionId]. Default = enabled. */
    fun isEnabledForSession(context: Context, pluginId: String, sessionId: String): Boolean {
        val cursor = db(context).rawQuery(
            "SELECT is_enabled FROM session_plugin_overrides WHERE session_id=? AND plugin_id=?",
            arrayOf(sessionId, pluginId),
        )
        val override = if (cursor.moveToFirst()) cursor.getInt(0) == 1 else null
        cursor.close()
        return override ?: true
    }

    /** Persist a toggle and emit the verification log line the spec asks for. */
    fun setOverride(context: Context, sessionId: String, pluginId: String, enabled: Boolean) {
        db(context).execSQL(
            "INSERT OR REPLACE INTO session_plugin_overrides (session_id, plugin_id, is_enabled) VALUES (?, ?, ?)",
            arrayOf<Any>(sessionId, pluginId, if (enabled) 1 else 0),
        )
        AppLogger.info(TAG, "session=$sessionId plugin=$pluginId enabled=$enabled")
    }

    fun setAll(context: Context, sessionId: String, pluginIds: List<String>, enabled: Boolean) {
        for (id in pluginIds) setOverride(context, sessionId, id, enabled)
    }

    fun clearSessionOverrides(context: Context, sessionId: String) {
        db(context).execSQL("DELETE FROM session_plugin_overrides WHERE session_id=?", arrayOf<Any>(sessionId))
    }

    /** Re-point draft-session (`__new__<uuid>`) toggles onto the real session id. */
    fun renameSessionOverrides(context: Context, fromDraft: String, toReal: String) {
        if (fromDraft == toReal) return
        db(context).execSQL(
            "UPDATE OR REPLACE session_plugin_overrides SET session_id=? WHERE session_id=?",
            arrayOf<Any>(toReal, fromDraft),
        )
    }

    /** Plugin ids explicitly disabled for [sessionId]. */
    fun disabledPluginIds(context: Context, sessionId: String): Set<String> {
        val out = HashSet<String>()
        db(context).rawQuery(
            "SELECT plugin_id FROM session_plugin_overrides WHERE session_id=? AND is_enabled=0",
            arrayOf(sessionId),
        ).use { c ->
            while (c.moveToNext()) out.add(c.getString(0))
        }
        return out
    }

    /**
     * Skills brought in by a plugin that is disabled for [sessionId]. Reads the
     * skills list of ONLY the disabled plugins' meta.json, so a session with no
     * disabled plugins does no disk I/O at all.
     */
    fun disabledSkillIdsForSession(context: Context, sessionId: String): Set<String> {
        val disabled = disabledPluginIds(context, sessionId)
        if (disabled.isEmpty()) return emptySet()
        val out = HashSet<String>()
        for (plugin in PluginStore.listInstalled(context)) {
            if (plugin.pluginId in disabled) out.addAll(plugin.skillIds)
        }
        return out
    }

    private class Helper(context: Context) : SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE session_plugin_overrides (
                    session_id TEXT NOT NULL,
                    plugin_id TEXT NOT NULL,
                    is_enabled INTEGER NOT NULL,
                    PRIMARY KEY (session_id, plugin_id)
                )
                """.trimIndent(),
            )
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            // v1 — nothing to migrate yet.
        }
    }
}
