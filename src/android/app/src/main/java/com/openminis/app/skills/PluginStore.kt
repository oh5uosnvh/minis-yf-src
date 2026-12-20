package com.openminis.app.skills

import android.content.Context
import com.openminis.app.agent.PluginPromptRenderer
import com.openminis.app.data.repository.SkillRepository
import com.openminis.app.logging.AppLogger
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

/**
 * [YF-plugin-market-spec] Single source of truth for INSTALLED plugins.
 *
 * Reads `meta.json` from two roots so both the new npm-tarball installer
 * (`filesDir/plugins/<id>/`, per the spec) and the pre-existing GitHub-repo
 * installer (`filesDir/minis-global/plugins/<id>/`) surface in the same list,
 * prompt composition and session toggle:
 *
 *   filesDir/plugins/<id>/             — spec location, full unpacked tree
 *   filesDir/minis-global/plugins/<id>/ — legacy declarative port
 *
 * The result is memoised on a cheap disk signature (path+mtime+length of every
 * meta.json) so the twice-per-send prompt build does not re-read the directory
 * repeatedly, while a fresh install/uninstall (which calls [invalidate]) is
 * picked up immediately.
 */
object PluginStore {

    private const val TAG = "PluginStore"
    const val MARKER_NAME = ".plugin-id"
    private const val META = "meta.json"

    /** Everything the UI / prompt / session layer needs about one plugin. */
    data class InstalledPlugin(
        val pluginId: String,
        val kind: String,
        val packageName: String,
        val version: String,
        val title: String,
        val summary: String,
        val category: String,
        val official: Boolean,
        val sourceUrl: String,
        val skillIds: List<String>,
        val personaPrefix: String,
        val personaSuffix: String,
        val postPrompt: String,
        val unsupported: List<String>,
        val blockedVersions: List<String>,
        val license: String,
        val size: Long,
    ) {
        /** [YF-plugin-verdict] True when the plugin contributes something this
         *  build executes: bundled skills or declarative persona prompt text. */
        val effective: Boolean
            get() = skillIds.isNotEmpty() || personaPrefix.isNotBlank() ||
                personaSuffix.isNotBlank() || postPrompt.isNotBlank()

        /** One-line "summary" for a session row: falls back sensibly if empty. */
        val displaySummary: String
            get() = summary.ifBlank {
                when {
                    skillIds.isNotEmpty() -> "${skillIds.size} 个技能"
                    effective -> "声明式插件（persona）"
                    else -> "不会生效：仅 JS 功能，本版无 Node 宿主"
                }
            }
    }

    private val json = Json { ignoreUnknownKeys = true; isLenient = true; coerceInputValues = true }

    fun marketRoot(context: Context): File = File(context.filesDir, "plugins")
    fun legacyRoot(context: Context): File = File(context.filesDir, "minis-global/plugins")
    fun skillsRoot(context: Context): File = File(context.filesDir, "minis-global/skills")

    private fun roots(context: Context): List<File> = listOf(marketRoot(context), legacyRoot(context))

    // -- Cache -----------------------------------------------------------

    @Volatile
    private var cache: Pair<Long, List<InstalledPlugin>>? = null

    fun invalidate() {
        cache = null
    }

    private fun signature(context: Context): Long {
        var sig = 1469598103934665603L
        for (root in roots(context)) {
            val dirs = root.listFiles() ?: continue
            for (d in dirs) {
                if (!d.isDirectory) continue
                val meta = File(d, META)
                if (!meta.isFile) continue
                sig = sig * 1099511628211L + d.name.hashCode()
                sig = sig * 1099511628211L + meta.lastModified()
                sig = sig * 1099511628211L + meta.length()
            }
        }
        return sig
    }

    fun listInstalled(context: Context): List<InstalledPlugin> {
        val sig = signature(context)
        cache?.let { if (it.first == sig) return it.second }
        val scanned = scan(context)
        cache = sig to scanned
        return scanned
    }

    fun installed(context: Context, pluginId: String): InstalledPlugin? =
        listInstalled(context).firstOrNull { it.pluginId == pluginId }

    private fun scan(context: Context): List<InstalledPlugin> {
        val out = ArrayList<InstalledPlugin>()
        val seenIds = HashSet<String>()
        for (root in roots(context)) {
            val dirs = root.listFiles() ?: continue
            for (d in dirs.sortedBy { it.name }) {
                if (!d.isDirectory) continue
                val meta = File(d, META)
                if (!meta.isFile) continue
                val parsed = runCatching { parseMeta(d.name, meta.readText()) }.getOrNull() ?: continue
                if (!seenIds.add(parsed.pluginId)) continue // market root wins over legacy on id clash
                out.add(parsed)
            }
        }
        return out.sortedBy { it.title.lowercase() }
    }

    private fun parseMeta(dirName: String, text: String): InstalledPlugin? {
        val o = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return null
        fun str(k: String): String = (o[k] as? JsonPrimitive)?.contentOrNull.orEmpty()
        fun bool(k: String): Boolean = str(k).equals("true", ignoreCase = true)
        fun list(k: String): List<String> {
            val el = o[k]
            if (el is JsonArray) return el.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.filter { it.isNotBlank() }
            val raw = str(k)
            if (raw.isBlank()) return emptyList()
            // Legacy stores the list 0x01-joined; also tolerate comma.
            return raw.split('\u0001', ',', '\n').map { it.trim() }.filter { it.isNotBlank() }
        }
        val pluginId = str("pluginId").ifBlank { dirName }
        val packageName = str("packageName")
        val title = str("title").ifBlank { packageName.ifBlank { pluginId } }
        val version = str("version").ifBlank { str("packageVersion") }
        return InstalledPlugin(
            pluginId = pluginId,
            kind = str("kind").ifBlank { "cordis" },
            packageName = packageName,
            version = version,
            title = title,
            summary = str("summary"),
            category = str("category").ifBlank { "other" },
            official = bool("official"),
            sourceUrl = str("sourceUrl"),
            skillIds = list("skills"),
            personaPrefix = str("personaPrefix"),
            personaSuffix = str("personaSuffix"),
            postPrompt = str("postPrompt"),
            unsupported = list("unsupported"),
            blockedVersions = list("blockedVersions"),
            license = str("license"),
            size = str("size").toLongOrNull() ?: 0L,
        )
    }

    // -- Prompt / session -------------------------------------------------

    /** Declarative prompt fragments of the plugins enabled for [sessionId]. */
    fun promptFragmentsForSession(context: Context, sessionId: String?): List<PluginPromptRenderer.Fragment> {
        val list = listInstalled(context)
        if (list.isEmpty()) return emptyList()
        val out = ArrayList<PluginPromptRenderer.Fragment>()
        for (p in list) {
            if (sessionId != null && !PluginSessionStore.isEnabledForSession(context, p.pluginId, sessionId)) continue
            if (p.personaPrefix.isBlank() && p.personaSuffix.isBlank() && p.postPrompt.isBlank()) continue
            out.add(
                PluginPromptRenderer.Fragment(
                    pluginId = p.pluginId,
                    personaPrefix = p.personaPrefix,
                    personaSuffix = p.personaSuffix,
                    postPrompt = p.postPrompt,
                ),
            )
        }
        return out
    }

    /** `skillId -> pluginId` from the `.plugin-id` markers on disk. */
    fun skillIdToPluginId(context: Context): Map<String, String> {
        val root = skillsRoot(context)
        val out = HashMap<String, String>()
        for (dir in root.listFiles() ?: emptyArray()) {
            if (!dir.isDirectory) continue
            val marker = File(dir, MARKER_NAME)
            if (!marker.isFile) continue
            val pid = runCatching { marker.readText().trim() }.getOrNull()?.takeIf { it.isNotBlank() } ?: continue
            out[dir.name] = pid
        }
        return out
    }

    // -- Uninstall --------------------------------------------------------

    /**
     * Delete ONLY plugin-owned directories: skill dirs whose `.plugin-id` equals
     * [pluginId], plus the plugin's own meta directory under either root. A
     * hand-written skill has no marker and is never touched. Returns the removed
     * skill dir names.
     */
    fun uninstall(context: Context, pluginId: String, repository: SkillRepository?): List<String> {
        val removed = ArrayList<String>()
        val skillsRoot = skillsRoot(context)
        for (dir in skillsRoot.listFiles() ?: emptyArray()) {
            if (!dir.isDirectory) continue
            val marker = File(dir, MARKER_NAME)
            if (!marker.isFile) continue
            val id = runCatching { marker.readText().trim() }.getOrNull()
            if (id != pluginId) continue
            if (!BundledSkillsCore.isInside(dir, skillsRoot)) continue
            if (dir.deleteRecursively()) removed.add(dir.name)
        }
        for (root in roots(context)) {
            val d = File(root, pluginId)
            if (d.isDirectory && BundledSkillsCore.isInside(d, root)) d.deleteRecursively()
        }
        invalidate()
        runCatching { repository?.reloadFromDisk() }
        AppLogger.info(TAG, "uninstalled $pluginId removedSkills=${removed.size}")
        return removed
    }
}
