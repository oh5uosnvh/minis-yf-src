package com.openminis.app.skills

import android.content.Context
import com.openminis.app.data.repository.SkillRepository
import com.openminis.app.logging.AppLogger
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * [YF-plugin-market] Installs a whole GitHub repository as skills and/or a
 * declaratively-ported Cordis plugin.
 *
 * Uses `https://codeload.github.com/<owner>/<repo>/zip/HEAD` — one request for
 * the entire tree, no contents API, no per-file fan-out, no rate-limit
 * negotiation. That is also what makes "整仓地址" work: a repo with 40 skills
 * installs 40 skills in a single download.
 *
 * What lands on disk:
 *
 *   skills/<id>/…            one directory per skill, each carrying a
 *                            `.plugin-id` marker naming the source package.
 *                            The marker is the ONLY thing uninstall deletes by —
 *                            a skill the user wrote by hand never has one.
 *   plugins/<plugin-id>/     prompt fragments + meta.json (kind, source URL,
 *                            unsupported-feature list) for the detail page.
 *
 * Skills that need a Node host are NOT silently installed as if they worked:
 * [PluginPackageCore] lists them, [Installed.unsupported] carries that list to
 * the UI, and meta.json persists it so the detail page can say what this build
 * cannot do long after the install.
 */
object PluginInstaller {

    private const val TAG = "PluginInstaller"

    const val MARKER_NAME = ".plugin-id"
    private const val PLUGINS_SUBDIR = "minis-global/plugins"

    enum class Kind { SKILL_PACK, CORDIS }

    data class Installed(
        val pluginId: String,
        val kind: Kind,
        val skillIds: List<String>,
        /** Empty for a skill pack; the declarative bits for a Cordis plugin. */
        val personaPrefix: String,
        val personaSuffix: String,
        val postPrompt: String,
        val unsupported: List<String>,
        val sourceUrl: String,
    )

    /** A plugin found on disk, for the uninstall list. */
    data class InstalledRecord(
        val pluginId: String,
        val kind: String,
        val sourceUrl: String,
        val skillIds: List<String>,
        val unsupported: List<String>,
    )

    class InstallFailure(message: String) : Exception(message)

    // -- URL handling ----------------------------------------------------

    /**
     * Accept the shapes users actually paste and reduce them to a codeload zip
     * URL. Returns null for anything that is not a github.com repo.
     *
     *   https://github.com/o/r
     *   https://github.com/o/r.git
     *   https://github.com/o/r/tree/main/sub/dir   (sub-path ignored: the whole
     *                                              repo is what gets classified)
     *   github.com/o/r
     *   o/r
     */
    fun normalizeRepoUrl(raw: String): String? {
        var s = raw.trim()
        if (s.isEmpty()) return null
        s = s.removePrefix("git@github.com:").removePrefix("https://").removePrefix("http://")
        s = s.removePrefix("www.").removePrefix("github.com/")
        s = s.removeSuffix(".git")
        val parts = s.split('/').filter { it.isNotBlank() }
        if (parts.size < 2) return null
        val owner = parts[0]
        val repo = parts[1]
        if (!owner.matches(Regex("[A-Za-z0-9_.-]+")) || !repo.matches(Regex("[A-Za-z0-9_.-]+"))) return null
        return "https://codeload.github.com/$owner/$repo/zip/HEAD"
    }

    fun pluginIdFor(repoUrl: String, zipBytes: ByteArray): String {
        val slug = repoUrl.substringAfter("codeload.github.com/")
            .substringBefore("/zip/")
            .replace('/', '-')
            .lowercase()
            .replace(Regex("[^a-z0-9._-]+"), "-")
        val hash = BundledSkillsCore.sha256Hex(zipBytes).take(8)
        return "$slug-$hash"
    }

    // -- Install ---------------------------------------------------------

    suspend fun install(
        context: Context,
        repoUrl: String,
        repository: SkillRepository,
    ): Installed = withContext(Dispatchers.IO) {
        val zipUrl = normalizeRepoUrl(repoUrl)
            ?: throw InstallFailure("不是 GitHub 仓库地址：$repoUrl")
        val zipBytes = try {
            httpGet(zipUrl)
        } catch (e: IOException) {
            throw InstallFailure("下载失败（$zipUrl）：${e.message}")
        }
        if (zipBytes.size > PluginPackageCore.MAX_TOTAL_BYTES) {
            throw InstallFailure("仓库压缩包超过 128MB，拒绝安装")
        }

        val pluginId = pluginIdFor(zipUrl, zipBytes)
        val skillsRoot = skillsRoot(context)
        val classification = try {
            PluginPackageCore.inspect(PluginPackageCore.readEntries(zipBytes))
        } catch (e: PluginPackageCore.PackageRejected) {
            throw InstallFailure(e.message ?: "无法识别这个仓库")
        }

        val skillIds = when (classification) {
            is PluginPackageCore.Classification.SkillPack -> {
                writeSkills(skillsRoot, classification.skills, pluginId)
                classification.skills.map { it.id }
            }
            is PluginPackageCore.Classification.Cordis -> {
                writeSkills(skillsRoot, classification.skills, pluginId)
                writePluginMeta(context, pluginId, zipUrl, classification)
                classification.skills.map { it.id }
            }
        }

        // [YF] Rescan, not restart: the DB registry is rebuilt from disk.
        runCatching { repository.reloadFromDisk() }
            .onFailure { AppLogger.warning(TAG, "post-install rescan failed: ${it.message}") }

        val installed = when (classification) {
            is PluginPackageCore.Classification.SkillPack -> Installed(
                pluginId = pluginId,
                kind = Kind.SKILL_PACK,
                skillIds = skillIds,
                personaPrefix = "",
                personaSuffix = "",
                postPrompt = "",
                unsupported = emptyList(),
                sourceUrl = zipUrl,
            )
            is PluginPackageCore.Classification.Cordis -> Installed(
                pluginId = pluginId,
                kind = Kind.CORDIS,
                skillIds = skillIds,
                personaPrefix = classification.spec.personaPrefix,
                personaSuffix = classification.spec.personaSuffix,
                postPrompt = classification.spec.postPrompt +
                    classification.spec.presetPrefixes.joinToString("") { (name, prefix) ->
                        if (prefix.isBlank()) "" else "\n\n[$name]\n$prefix"
                    },
                unsupported = classification.unsupported.map { "${it.feature} — ${it.why}" },
                sourceUrl = zipUrl,
            )
        }
        AppLogger.info(
            TAG,
            "installed ${installed.kind} $pluginId skills=${skillIds.size} " +
                "unsupported=${installed.unsupported.size}",
        )
        installed
    }

    private fun writeSkills(root: File, skills: List<PluginPackageCore.SkillDir>, pluginId: String) {
        for (skill in skills) {
            val dir = File(root, skill.id)
            dir.mkdirs()
            for ((rel, bytes) in skill.files) {
                if (!BundledSkillsCore.isSafeRelative(rel)) continue
                val dest = File(dir, rel)
                if (!BundledSkillsCore.isInside(dest, root)) continue
                dest.parentFile?.mkdirs()
                dest.writeBytes(bytes)
            }
            // The marker is the uninstall key AND the proof this directory came
            // from a package rather than the user's own pen.
            File(dir, MARKER_NAME).writeText(pluginId)
        }
    }

    private fun writePluginMeta(
        context: Context,
        pluginId: String,
        sourceUrl: String,
        cordis: PluginPackageCore.Classification.Cordis,
    ) {
        val dir = File(File(context.filesDir, PLUGINS_SUBDIR), pluginId)
        dir.mkdirs()
        val json = Json { prettyPrint = true }
        val meta = buildJsonObject {
            put("pluginId", pluginId)
            put("kind", "cordis")
            put("sourceUrl", sourceUrl)
            put("packageName", cordis.spec.packageName)
            put("packageVersion", cordis.spec.packageVersion)
            put("personaPrefix", cordis.spec.personaPrefix)
            put("personaSuffix", cordis.spec.personaSuffix)
            put("postPrompt", cordis.spec.postPrompt)
            put("skills", cordis.skills.joinToString(",") { it.id })
            put("unsupported", cordis.unsupported.joinToString("\u0001") { "${it.feature} — ${it.why}" })
        }
        File(dir, "meta.json").writeText(json.encodeToString(JsonObject.serializer(), meta))
    }

    // -- Prompt fragments -------------------------------------------------

    /**
     * Concatenated declarative prompt fragments of every installed Cordis
     * plugin: prefix first, then suffix + postPrompt. Read by
     * [com.openminis.app.agent.PluginPromptRenderer] at prompt-build time, so a
     * newly installed plugin affects the next turn without a restart.
     */
    fun promptFragments(context: Context): List<PromptFragment> {
        val root = File(context.filesDir, PLUGINS_SUBDIR)
        if (!root.isDirectory) return emptyList()
        val json = Json { ignoreUnknownKeys = true; isLenient = true }
        return root.listFiles().orEmpty().filter { it.isDirectory }.sortedBy { it.name }.mapNotNull { dir ->
            val meta = File(dir, "meta.json").takeIf { it.isFile } ?: return@mapNotNull null
            val o = runCatching { json.parseToJsonElement(meta.readText()).jsonObject }.getOrNull()
                ?: return@mapNotNull null
            fun str(k: String) = o[k]?.jsonPrimitive?.contentOrNull.orEmpty()
            val f = PromptFragment(
                pluginId = str("pluginId").ifBlank { dir.name },
                personaPrefix = str("personaPrefix"),
                personaSuffix = str("personaSuffix"),
                postPrompt = str("postPrompt"),
            )
            if (f.isEmpty()) null else f
        }
    }

    data class PromptFragment(
        val pluginId: String,
        val personaPrefix: String,
        val personaSuffix: String,
        val postPrompt: String,
    ) {
        fun isEmpty(): Boolean =
            personaPrefix.isBlank() && personaSuffix.isBlank() && postPrompt.isBlank()
    }

    // -- Uninstall -------------------------------------------------------

    fun installedRecords(context: Context): List<InstalledRecord> {
        val root = skillsRoot(context)
        val byPlugin = LinkedHashMap<String, MutableList<String>>()
        for (dir in root.listFiles().orEmpty()) {
            if (!dir.isDirectory) continue
            val marker = File(dir, MARKER_NAME).takeIf { it.isFile } ?: continue
            val id = runCatching { marker.readText().trim() }.getOrNull()?.takeIf { it.isNotBlank() } ?: continue
            byPlugin.getOrPut(id) { mutableListOf() }.add(dir.name)
        }
        val pluginMetaRoot = File(context.filesDir, PLUGINS_SUBDIR)
        val out = ArrayList<InstalledRecord>()
        for ((id, skills) in byPlugin) {
            val metaDir = File(pluginMetaRoot, id)
            val meta = File(metaDir, "meta.json").takeIf { it.isFile }
            var kind = "skill"
            var source = ""
            var unsupported = emptyList<String>()
            if (meta != null) {
                runCatching {
                    val json = Json { ignoreUnknownKeys = true; isLenient = true }
                    val o = json.parseToJsonElement(meta.readText()).jsonObject
                    kind = o["kind"]?.jsonPrimitive?.contentOrNull ?: "cordis"
                    source = o["sourceUrl"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    unsupported = o["unsupported"]?.jsonPrimitive?.contentOrNull
                        ?.split('\u0001')?.filter { it.isNotBlank() }.orEmpty()
                }
            }
            out.add(InstalledRecord(id, kind, source, skills.sorted(), unsupported))
        }
        return out
    }

    /**
     * Deletes ONLY directories that carry a matching `.plugin-id` marker, plus
     * the plugin's own meta directory. A hand-written skill has no marker and is
     * therefore untouchable here — the guard is the marker, not the name.
     */
    fun uninstall(context: Context, pluginId: String, repository: SkillRepository): List<String> {
        val root = skillsRoot(context)
        val removed = ArrayList<String>()
        for (dir in root.listFiles().orEmpty()) {
            if (!dir.isDirectory) continue
            val marker = File(dir, MARKER_NAME).takeIf { it.isFile } ?: continue
            val id = runCatching { marker.readText().trim() }.getOrNull()
            if (id != pluginId) continue
            if (!BundledSkillsCore.isInside(dir, root)) continue
            if (dir.deleteRecursively()) removed.add(dir.name)
        }
        File(File(context.filesDir, PLUGINS_SUBDIR), pluginId).deleteRecursively()
        runCatching { repository.reloadFromDisk() }
        AppLogger.info(TAG, "uninstalled $pluginId removed=${removed.size}")
        return removed
    }

    fun skillsRoot(context: Context): File = File(context.filesDir, "minis-global/skills")

    // -- HTTP ------------------------------------------------------------

    private fun httpGet(url: String): ByteArray {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 20_000
            readTimeout = 60_000
            instanceFollowRedirects = true
            setRequestProperty("Accept", "application/zip")
            setRequestProperty("User-Agent", "MinisYF/1.15-yf")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IOException("HTTP $code from ${conn.url}")
            }
            return conn.inputStream.use { it.readBytes() }
        } finally {
            conn.disconnect()
        }
    }
}
