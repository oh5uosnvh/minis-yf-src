package com.openminis.app.skills

import android.content.Context
import com.openminis.app.data.repository.SkillRepository
import com.openminis.app.logging.AppLogger
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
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
 * [YF-plugin-market-spec] The DSH Go plugin market: fetch + cache the catalogue,
 * and install one npm plugin with the exact semantics the spec pins down.
 *
 * Install contract (never softened):
 *   1. exact semver only — `latest` / ranges / git URLs are rejected
 *   2. tarball from registry.npmjs.org
 *   3. verify the npm `dist.integrity` SHA-512 (and an entry's sha256+size when
 *      one is supplied); mismatch ⇒ refuse, install nothing
 *   4. unpack only — never run package scripts (`--ignore-scripts` semantics)
 *   5. extraction limits: ≤40000 entries, ≤128MB, no `..`/absolute/`:`,
 *      no segment ending in `.`/space, no case-insensitive duplicate target
 *   6. blockedVersions / withdrawn ⇒ refuse with the reason
 *   7. officialPackages ⇒ cosmetic "官方" badge only, no extra privilege
 *
 * The declarative slice (personaPrefix/Suffix/postPrompt incl. `|` and `>`
 * block scalars, bundled skills, presets persona prefix) is applied at prompt
 * time by [PluginPromptRenderer]; everything else is reported as unsupported on
 * the plugin's detail page instead of being faked as "installed".
 */
object PluginMarket {

    private const val TAG = "PluginMarket"

    /**
     * [YF-plugin-market-real] The live DSH plugin catalogue. The old default
     * `go.dshtui.com` no longer resolves (NXDOMAIN), which left the page as an
     * empty shell. awesome-dsh-plugin.com serves the 8,600+ entry DSH format-1
     * index.json (title / description in en+zh, 23 categories); the jsDelivr
     * copy of the same index (npm package dsh-plugin-catalog) is the mirror.
     */
    const val DEFAULT_BASE = "https://awesome-dsh-plugin.com/"
    val FALLBACK_BASES: List<String> = listOf(
        "https://cdn.jsdelivr.net/npm/dsh-plugin-catalog/",
    )
    private const val REGISTRY = "https://registry.npmjs.org/"
    const val INSPECT_MAX_BYTES: Long = 12L * 1024 * 1024

    /** The capabilities this Android build cannot provide, shown verbatim on the
     *  detail page so "installed" never silently means "installed and useless". */
    val UNSUPPORTED_FEATURES: List<String> = listOf(
        "lib/*.js 工具注册 — 本版无 Node 运行时，插件注册的工具不会出现",
        "waterfall 拦截 — 本版只有静态提示词移植，不挂钩消息管道",
        "子进程启动 — 本版不拉起任何 Node 进程",
        "SQLite 服务 — 本版不加载插件自带的数据库层",
        "dshGo 面板渲染 — 本版无宿主专有面板通道",
        "client.js 前端面板 — 本版不加载插件前端脚本",
    )

    data class NpmMeta(
        val license: String,
        val unpackedSize: Long,
        val tarball: String,
        val integrity: String,
    )

    data class InstallResult(
        val ok: Boolean,
        val pluginId: String,
        val message: String,
        val skillCount: Int = 0,
        val personaInjected: Boolean = false,
        val unsupported: List<String> = emptyList(),
        val blocked: Boolean = false,
        /** [YF-plugin-market-real] false when nothing in the package can run in
         *  this build (JS-only plugin): files are kept, but the plugin is inert. */
        val effective: Boolean = true,
    )

    /** What a package would contribute in this build, read from its tarball. */
    data class RemoteInspect(
        val kind: String,
        val skillCount: Int,
        val persona: Boolean,
        val unsupported: List<String>,
        val effective: Boolean,
    )

    /**
     * [YF-plugin-market-real] Look inside the npm tarball before installing:
     * which part of the plugin this build can actually apply (skills, persona
     * prompt) and which part needs the Node host. Skips tarballs over
     * [INSPECT_MAX_BYTES] so opening a detail page never downloads 30 MB.
     */
    suspend fun inspectRemote(name: String, version: String, maxBytes: Long = INSPECT_MAX_BYTES): RemoteInspect? =
        withContext(Dispatchers.IO) {
            if (!PluginModels.isExactVersion(version)) return@withContext null
            val meta = fetchNpmMeta(name, version) ?: return@withContext null
            if (meta.unpackedSize > maxBytes) return@withContext null
            val bytes = runCatching { httpGetBytes(meta.tarball) }.getOrNull() ?: return@withContext null
            if (bytes.size > maxBytes) return@withContext null
            val entries = runCatching { PluginTar.readEntries(bytes) }.getOrNull() ?: return@withContext null
            val cls = runCatching { PluginPackageCore.inspect(entries) }.getOrNull() ?: return@withContext null
            when (cls) {
                is PluginPackageCore.Classification.SkillPack -> RemoteInspect(
                    kind = "skill", skillCount = cls.skills.size, persona = false,
                    unsupported = emptyList(), effective = cls.skills.isNotEmpty(),
                )
                is PluginPackageCore.Classification.Cordis -> {
                    val persona = cls.spec.personaPrefix.isNotBlank() ||
                        cls.spec.personaSuffix.isNotBlank() || cls.spec.postPrompt.isNotBlank()
                    RemoteInspect(
                        kind = "cordis", skillCount = cls.skills.size, persona = persona,
                        unsupported = cls.unsupported.map { "${it.feature} — ${it.why}" },
                        effective = persona || cls.skills.isNotEmpty(),
                    )
                }
            }
        }

    // -- Cache -----------------------------------------------------------

    private fun cacheDir(context: Context) = File(context.filesDir, "plugins_market_cache")
    private fun indexFile(context: Context) = File(cacheDir(context), "index.json")
    private fun policyFile(context: Context) = File(cacheDir(context), "policy.json")
    private fun workshopFile(context: Context) = File(cacheDir(context), "dsh-go.json")
    private fun stampFile(context: Context) = File(cacheDir(context), "stamp.txt")

    fun cacheAgeMs(context: Context): Long {
        val f = stampFile(context)
        return if (f.isFile) System.currentTimeMillis() - f.lastModified() else -1L
    }

    /** Cached snapshot, or null when never successfully fetched. */
    fun loadCached(context: Context): PluginModels.MarketSnapshot? {
        val idx = indexFile(context)
        if (!idx.isFile) return null
        val index = runCatching { idx.readText() }.getOrNull() ?: return null
        // The compact cache written by refresh() is recognised by its shape;
        // a raw index.json from an older build still parses.
        val policyText = runCatching { policyFile(context).takeIf { it.isFile }?.readText() }.getOrNull()
        val snap = runCatching { PluginModels.parseCompact(index) }.getOrNull()?.let { compact ->
            // The compact cache does not carry policy.json; keep reading it
            // from disk so official / blocked badges survive a cache load.
            if (policyText != null) compact.copy(policy = PluginModels.parsePolicy(policyText)) else compact
        } ?: run {
            val workshop = runCatching { workshopFile(context).takeIf { it.isFile }?.readText() }.getOrNull()
            PluginModels.parseSnapshot(index, policyText, workshop)
        }
        return if (snap.plugins.isEmpty()) null else snap
    }

    /**
     * Fetch index.json (+ policy.json, dsh-go.json) from [baseUrl], cache them,
     * and return the parsed snapshot. Index failure ⇒ the whole refresh fails
     * (the caller keeps showing the cached copy + a "刷新失败" hint).
     */
    suspend fun refresh(context: Context, baseUrl: String): Result<PluginModels.MarketSnapshot> =
        withContext(Dispatchers.IO) {
            val primary = baseUrl.trim().let { if (it.endsWith("/")) it else "$it/" }
            // Only the built-in default gets the mirrors: a user-supplied
            // address is taken literally.
            val bases = if (primary == DEFAULT_BASE) listOf(primary) + FALLBACK_BASES else listOf(primary)
            var lastError: Exception? = null
            for (base in bases) {
                try {
                    val index = httpGetString(base + "index.json")
                    if (index == null) {
                        lastError = Exception("index.json 拉取失败（$base）")
                        continue
                    }
                    val policy = runCatching { httpGetString(base + "policy.json") }.getOrNull()
                    val workshop = runCatching { httpGetString(base + "dsh-go.json") }.getOrNull()
                    val snap = PluginModels.parseSnapshot(index, policy, workshop)
                    if (snap.plugins.isEmpty()) {
                        lastError = Exception("index.json 无有效插件条目（$base）")
                        continue
                    }
                    val dir = cacheDir(context)
                    dir.mkdirs()
                    runCatching {
                        indexFile(context).writeText(PluginModels.encodeCompact(snap))
                        if (policy != null) policyFile(context).writeText(policy)
                        if (workshop != null) workshopFile(context).writeText(workshop)
                        stampFile(context).writeText(System.currentTimeMillis().toString())
                    }
                    AppLogger.info(TAG, "market refresh ok plugins=${snap.plugins.size} base=$base")
                    return@withContext Result.success(snap)
                } catch (e: Exception) {
                    AppLogger.warning(TAG, "market refresh failed base=$base: ${e.message}")
                    lastError = e
                }
            }
            Result.failure(lastError ?: Exception("插件市场不可达"))
        }

    // -- npm metadata ----------------------------------------------------

    private fun encodeName(name: String): String =
        URLEncoder.encode(name, "UTF-8").replace("+", "%20")

    fun npmTarballUrl(name: String, version: String): String {
        val base = name.substringAfterLast('/')
        return "$REGISTRY$name/-/$base-$version.tgz"
    }

    suspend fun fetchNpmMeta(name: String, version: String): NpmMeta? = withContext(Dispatchers.IO) {
        runCatching {
            val packument = httpGetString("$REGISTRY${encodeName(name)}") ?: return@runCatching null
            val root = Json { ignoreUnknownKeys = true; isLenient = true }.parseToJsonElement(packument).jsonObject
            val versions = root["versions"] as? JsonObject ?: return@runCatching null
            val ver = versions[version] as? JsonObject ?: return@runCatching null
            val dist = ver["dist"] as? JsonObject ?: return@runCatching null
            val tarball = dist["tarball"]?.jsonPrimitive?.contentOrNull.orEmpty()
            // Only trust a tarball URL that points at the npm registry itself.
            val safeTarball = if (tarball.startsWith("$REGISTRY") || tarball.startsWith("https://registry.npmjs.org/")) {
                tarball
            } else {
                npmTarballUrl(name, version)
            }
            NpmMeta(
                license = ver["license"]?.let { if (it is kotlinx.serialization.json.JsonPrimitive) it.contentOrNull else null }
                    ?: "",
                unpackedSize = dist["unpackedSize"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L,
                tarball = safeTarball,
                integrity = dist["integrity"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            )
        }.getOrNull()
    }

    // -- Install ---------------------------------------------------------

    suspend fun install(
        context: Context,
        plugin: PluginModels.MarketPlugin,
        policy: PluginModels.Policy,
        repository: SkillRepository,
    ): InstallResult = withContext(Dispatchers.IO) {
        val name = plugin.name
        val version = plugin.version

        // 1. exact version only.
        if (!PluginModels.isExactVersion(version)) {
            return@withContext InstallResult(false, "", "版本不是精确 semver（拒绝 latest/范围/git）：$version")
        }
        // 6. blocked versions.
        if (policy.isBlocked(name, version)) {
            return@withContext InstallResult(false, "", "该版本已被封禁（blockedVersions），不许安装", blocked = true)
        }

        // Fetch npm metadata for the exact version (license / size / integrity).
        val meta = fetchNpmMeta(name, version)
            ?: return@withContext InstallResult(false, "", "无法从 npm 取得 $name@$version 的元数据")
        if (meta.integrity.isBlank()) {
            return@withContext InstallResult(false, "", "npm 未提供完整性哈希，无法校验，拒绝安装")
        }
        if (meta.unpackedSize > PluginPackageCore.MAX_TOTAL_BYTES) {
            return@withContext InstallResult(false, "", "包解压体积超限（>128MB）")
        }

        // 2. download tarball.
        val tarBytes = try {
            httpGetBytes(meta.tarball)
        } catch (e: Exception) {
            return@withContext InstallResult(false, "", "tarball 下载失败：${e.message}")
        } ?: return@withContext InstallResult(false, "", "tarball 下载失败（HTTP 错误）")
        if (tarBytes.size.toLong() > PluginPackageCore.MAX_TOTAL_BYTES) {
            return@withContext InstallResult(false, "", "tarball 超过 128MB，拒绝安装")
        }

        // 3. integrity — SHA-512 from npm.
        if (!verifySha512(tarBytes, meta.integrity)) {
            return@withContext InstallResult(false, "", "完整性校验失败（sha512 与 npm 不一致），拒绝安装")
        }

        // 5. extract (guards inside PluginTar).
        val entries = try {
            PluginTar.readEntries(tarBytes)
        } catch (e: Exception) {
            return@withContext InstallResult(false, "", "解包失败：${e.message}")
        }

        // Classify the declarative slice (drops the package/ root internally).
        val classification = try {
            PluginPackageCore.inspect(entries)
        } catch (e: Exception) {
            return@withContext InstallResult(false, "", "无法识别插件（package.json/cordis.patch.yml/SKILL.md 均不匹配）：${e.message}")
        }

        val pluginId = pluginIdFor(name, version, tarBytes)
        val stripped = PluginPackageCore.stripWrapper(entries)

        // 1) full unpacked tree → filesDir/plugins/<plugin-id>/
        val pluginRoot = File(PluginStore.marketRoot(context), pluginId)
        runCatching { pluginRoot.deleteRecursively() }
        pluginRoot.mkdirs()
        if (!writeTree(pluginRoot, stripped)) {
            runCatching { pluginRoot.deleteRecursively() }
            return@withContext InstallResult(false, "", "写入插件目录失败（路径不安全）")
        }
        File(pluginRoot, PluginStore.MARKER_NAME).writeText(pluginId)

        // 3) skills → skillsRoot/<id>/ with .plugin-id marker, then rescan.
        val skillIds = ArrayList<String>()
        val skills = when (classification) {
            is PluginPackageCore.Classification.SkillPack -> classification.skills
            is PluginPackageCore.Classification.Cordis -> classification.skills
        }
        writeSkills(context, skills, pluginId, skillIds)

        val spec = (classification as? PluginPackageCore.Classification.Cordis)?.spec
        val unsupported = (classification as? PluginPackageCore.Classification.Cordis)
            ?.unsupported?.map { "${it.feature} — ${it.why}" } ?: emptyList()
        val personaPrefix = spec?.personaPrefix ?: ""
        val personaSuffix = spec?.personaSuffix ?: ""
        val postPrompt = (spec?.postPrompt ?: "") +
            (spec?.presetPrefixes?.joinToString("") { (n, p) -> if (p.isBlank()) "" else "\n\n[$n]\n$p" } ?: "")

        // 1) + meta.json
        writeMeta(
            pluginRoot = pluginRoot,
            pluginId = pluginId,
            plugin = plugin,
            policy = policy,
            meta = meta,
            kind = if (spec == null) "skill" else "cordis",
            personaPrefix = personaPrefix,
            personaSuffix = personaSuffix,
            postPrompt = postPrompt,
            skillIds = skillIds,
            unsupported = unsupported,
        )

        PluginStore.invalidate()
        runCatching { repository.reloadFromDisk() }
        AppLogger.info(
            TAG,
            "installed $name@$version id=$pluginId skills=${skillIds.size} " +
                "persona=${personaPrefix.isNotBlank() || personaSuffix.isNotBlank() || postPrompt.isNotBlank()} " +
                "unsupported=${unsupported.size}",
        )
        val personaInjected = personaPrefix.isNotBlank() || personaSuffix.isNotBlank() || postPrompt.isNotBlank()
        val effective = personaInjected || skillIds.isNotEmpty()
        InstallResult(
            ok = true,
            pluginId = pluginId,
            // [YF-plugin-market-real] An inert (JS-only) plugin is never sold as
            // a working install: the files are kept, and the message says so.
            message = if (effective) {
                buildString {
                    append("安装成功")
                    if (skillIds.isNotEmpty()) append(" · ${skillIds.size} 个技能已生效")
                    if (personaInjected) append(" · 人格提示词已注入")
                }
            } else {
                "已保存文件，但本版无法运行它的 JS 功能（无 Node 宿主），插件未生效"
            },
            skillCount = skillIds.size,
            personaInjected = personaInjected,
            unsupported = unsupported,
            effective = effective,
        )
    }

    fun pluginIdFor(name: String, version: String, tarBytes: ByteArray): String {
        val slug = (name.replace('/', '-').replace('@', ' ') + "-" + version)
            .lowercase()
            .replace(Regex("[^a-z0-9._-]+"), "-")
            .trim('-')
            .take(60)
        val hash = BundledSkillsCore.sha256Hex(tarBytes).take(8)
        return "$slug-$hash"
    }

    // -- Writers ---------------------------------------------------------

    private fun writeTree(root: File, entries: List<PluginPackageCore.Entry>): Boolean {
        for (e in entries) {
            if (!BundledSkillsCore.isSafeRelative(e.name)) return false
            val dest = File(root, e.name)
            if (!BundledSkillsCore.isInside(dest, root)) return false
            dest.parentFile?.mkdirs()
            runCatching { dest.writeBytes(e.bytes) }.onFailure { return false }
        }
        return true
    }

    private fun writeSkills(
        context: Context,
        skills: List<PluginPackageCore.SkillDir>,
        pluginId: String,
        outIds: MutableList<String>,
    ) {
        val root = PluginStore.skillsRoot(context)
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
            File(dir, PluginStore.MARKER_NAME).writeText(pluginId)
            outIds.add(skill.id)
        }
    }

    private fun writeMeta(
        pluginRoot: File,
        pluginId: String,
        plugin: PluginModels.MarketPlugin,
        policy: PluginModels.Policy,
        meta: NpmMeta,
        kind: String,
        personaPrefix: String,
        personaSuffix: String,
        postPrompt: String,
        skillIds: List<String>,
        unsupported: List<String>,
    ) {
        val json = Json { prettyPrint = true }
        val obj = buildJsonObject {
            put("pluginId", pluginId)
            put("kind", kind)
            put("packageName", plugin.name)
            put("packageVersion", plugin.version)
            put("version", plugin.version)
            put("title", plugin.title.pick("en").ifBlank { plugin.name })
            put("summary", plugin.summary.pick("en"))
            put("category", plugin.category)
            put("official", policy.isOfficial(plugin.name))
            put("sourceUrl", npmTarballUrl(plugin.name, plugin.version))
            put("license", meta.license)
            put("size", meta.unpackedSize)
            put("personaPrefix", personaPrefix)
            put("personaSuffix", personaSuffix)
            put("postPrompt", postPrompt)
            put("skills", skillIds.joinToString(","))
            put("unsupported", unsupported.joinToString("\u0001"))
            put("blockedVersions", (policy.blockedVersions[plugin.name] ?: emptySet()).joinToString("\u0001"))
        }
        File(pluginRoot, "meta.json").writeText(json.encodeToString(JsonObject.serializer(), obj))
    }

    // -- Integrity -------------------------------------------------------

    private fun verifySha512(bytes: ByteArray, integrity: String): Boolean {
        // npm integrity may be a space-separated list; accept any sha512 entry.
        for (token in integrity.trim().split(Regex("\\s+"))) {
            if (!token.startsWith("sha512-")) continue
            val expected = token.removePrefix("sha512-")
            val digest = java.security.MessageDigest.getInstance("SHA-512").digest(bytes)
            val actual = android.util.Base64.encodeToString(digest, android.util.Base64.NO_WRAP)
            if (actual == expected) return true
        }
        return false
    }

    // -- HTTP ------------------------------------------------------------

    private fun httpGetString(url: String): String? {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 20_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", "MinisYF/1.15-yf.2")
        }
        try {
            if (conn.responseCode !in 200..299) return null
            return conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        } finally {
            conn.disconnect()
        }
    }

    private fun httpGetBytes(url: String): ByteArray? {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 20_000
            readTimeout = 60_000
            instanceFollowRedirects = true
            setRequestProperty("Accept", "application/octet-stream, application/gzip, */*")
            setRequestProperty("User-Agent", "MinisYF/1.15-yf.2")
        }
        try {
            if (conn.responseCode !in 200..299) return null
            return conn.inputStream.use { it.readBytes() }
        } finally {
            conn.disconnect()
        }
    }
}
