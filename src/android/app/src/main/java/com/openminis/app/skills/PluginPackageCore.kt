package com.openminis.app.skills

import java.io.ByteArrayInputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/**
 * [YF-plugin-market] Classifies a downloaded GitHub repository archive as a
 * SKILL pack or a Cordis/DSH plugin, and decides what this build can honour.
 *
 * Input is the zip GitHub serves for `https://codeload.github.com/<o>/<r>/zip/HEAD`
 * (whole repo, one top-level `<repo>-HEAD/` folder). Output is a plan the
 * installer executes; nothing here touches the filesystem, so the same code runs
 * in the release verification harness against real repositories.
 *
 * Three outcomes, in this order:
 *
 *  1. **SKILL pack** — a `SKILL.md` at ANY depth. Every directory containing one
 *     becomes a skill (`<parent>/` → `skills/<id>/`), so a repo holding 40
 *     skills installs 40 skills, not one.
 *  2. **Cordis/DSH plugin** — `package.json` + `cordis.patch.yml`. Only the
 *     *declarative* part is portable without a Node host: the patch file's
 *     `personaPrefix` / `personaSuffix` / `postPrompt` (including `|` and `>`
 *     block scalars), a bundled `skills/` tree, and `presets/…/agent.cordis.yml`
 *     persona prefixes. Everything that needs JavaScript — tool registration,
 *     waterfall interception, child processes, SQLite, dshGo panels, the
 *     `client.js` front end — is reported as UNSUPPORTED and shown on the
 *     plugin's detail page. This fork never reports "installed successfully" for
 *     an install that could not do what the plugin does.
 *  3. **Rejected** — neither shape. The usual cause is pasting a marketplace /
 *     listing page URL instead of a repository URL, and the message says so.
 */
object PluginPackageCore {

    /** Extraction guards (same numbers as the bundled-skill installer). */
    const val MAX_ENTRIES = 40_000
    const val MAX_TOTAL_BYTES = 128L * 1024 * 1024

    class PackageRejected(message: String) : IllegalStateException(message)

    data class Entry(val name: String, val isDir: Boolean, val bytes: ByteArray)

    /** One installable skill: `<relPath inside the skill>/file`. */
    data class SkillDir(val id: String, val files: Map<String, ByteArray>)

    /** The declarative slice of a Cordis plugin this build can actually apply. */
    data class CordisSpec(
        val packageName: String,
        val packageVersion: String,
        val personaPrefix: String,
        val personaSuffix: String,
        val postPrompt: String,
        /** `presets/<preset>/agent.cordis.yml` → its personaPrefix, in name order. */
        val presetPrefixes: List<Pair<String, String>>,
    )

    data class Unsupported(val feature: String, val why: String)

    /**
     * [YF-plugin-verdict] Does this package change ANYTHING in this build?
     *
     * True only when something this build executes exists: a skill pack's
     * SKILL.md dirs, or a Cordis plugin's declarative personaPrefix /
     * personaSuffix / postPrompt (or its bundled skills). A plugin whose whole
     * behaviour lives in JS hooks (llm/stream, systemPrompt.section, commands,
     * webServer...) contributes nothing here — its files are saved, and it is
     * reported as NOT effective instead of "installed".
     */
    fun isEffective(c: Classification): Boolean = when (c) {
        is Classification.SkillPack -> c.skills.isNotEmpty()
        is Classification.Cordis -> c.skills.isNotEmpty() ||
            c.spec.personaPrefix.isNotBlank() || c.spec.personaSuffix.isNotBlank() || c.spec.postPrompt.isNotBlank()
    }

    /** The Cordis spec is a declarative-only shell: it declares a loader row
     *  (`- insert: ...`) and no persona text at all. */
    fun hasDeclarativePrompt(spec: CordisSpec): Boolean =
        spec.personaPrefix.isNotBlank() || spec.personaSuffix.isNotBlank() || spec.postPrompt.isNotBlank()

    sealed class Classification {
        data class SkillPack(val skills: List<SkillDir>) : Classification()
        data class Cordis(
            val spec: CordisSpec,
            val skills: List<SkillDir>,
            val unsupported: List<Unsupported>,
        ) : Classification()
    }

    // -- Entry reading ---------------------------------------------------

    fun readEntries(zipBytes: ByteArray): List<Entry> {
        val out = ArrayList<Entry>()
        var total = 0L
        var count = 0
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            while (true) {
                val e = zis.nextEntry ?: break
                count += 1
                if (count > MAX_ENTRIES) {
                    throw PackageRejected("压缩包条目超过 $MAX_ENTRIES，拒绝解包")
                }
                if (e.isDirectory) { zis.closeEntry(); continue }
                val data = zis.readBytes()
                total += data.size
                if (total > MAX_TOTAL_BYTES) {
                    throw PackageRejected("解包后超过 ${MAX_TOTAL_BYTES / 1024 / 1024}MB，拒绝解包")
                }
                out.add(Entry(e.name.replace('\\', '/'), false, data))
                zis.closeEntry()
            }
        }
        return out
    }

    /** Drops the single `<repo>-HEAD/` wrapper GitHub adds, so paths are repo-relative. */
    fun stripWrapper(entries: List<Entry>): List<Entry> {
        val firstSegments = entries.map { it.name.substringBefore('/') }.distinct()
        if (firstSegments.size != 1) return entries
        val root = firstSegments.first()
        if (entries.none { it.name.contains('/') }) return entries
        return entries.mapNotNull { e ->
            val rest = e.name.removePrefix("$root/")
            if (rest.isEmpty() || rest == e.name) null else e.copy(name = rest)
        }
    }

    // -- Classification --------------------------------------------------

    fun inspect(rawEntries: List<Entry>): Classification {
        val entries = stripWrapper(rawEntries)
        if (entries.isEmpty()) throw PackageRejected("压缩包是空的")
        val unsafe = entries.filter { !BundledSkillsCore.isSafeRelative(it.name) }
        if (unsafe.isNotEmpty()) {
            // Hard reject on a traversal entry: a package that tries it is not
            // something to install "most of".
            throw PackageRejected("压缩包包含不安全路径，拒绝安装：${unsafe.first().name}")
        }

        val byName = entries.associateBy { it.name }
        // Order matters: a Cordis plugin may BUNDLE skills/ (that is how it
        // ships its tools' documentation), so the plugin declaration wins over
        // the mere presence of a SKILL.md. Only a repo that declares no plugin
        // is treated as a pure skill pack.
        val pkgJson = byName["package.json"]
        val patch = byName["cordis.patch.yml"] ?: byName["cordis.patch.yaml"]
            ?: entries.firstOrNull { it.name.endsWith("/cordis.patch.yml") }?.let { byName[it.name] }
        if (pkgJson != null && patch != null) {
            val text = patch.bytes.toString(Charsets.UTF_8)
            val base = patch.name.removeSuffix("cordis.patch.yml").removeSuffix("cordis.patch.yaml")
                .trimEnd('/')
            val patchMap = MiniYaml.parse(text)
            val spec = CordisSpec(
                packageName = jsonString(pkgJson.bytes, "name").orEmpty(),
                packageVersion = jsonString(pkgJson.bytes, "version").orEmpty(),
                personaPrefix = MiniYaml.scalar(patchMap, "personaPrefix"),
                personaSuffix = MiniYaml.scalar(patchMap, "personaSuffix"),
                postPrompt = MiniYaml.scalar(patchMap, "postPrompt"),
                presetPrefixes = collectPresetPrefixes(entries, base),
            )
            return Classification.Cordis(
                spec = spec,
                skills = collectSkillDirs(entries),
                unsupported = detectUnsupported(entries, text),
            )
        }

        // No plugin declaration: a SKILL.md at any depth makes this a skill pack.
        if (entries.any { it.name == "SKILL.md" || it.name.endsWith("/SKILL.md") }) {
            val skills = collectSkillDirs(entries)
            if (skills.isEmpty()) throw PackageRejected("找到 SKILL.md 但无法确定技能目录")
            return Classification.SkillPack(skills)
        }

        throw PackageRejected(
            "这个地址里既没有 SKILL.md，也没有 package.json + cordis.patch.yml —— " +
                "地址可能是市场列表页，不是插件仓库"
        )
    }

    /** Every directory that holds a `SKILL.md`, flattened to `id -> files`. */
    private fun collectSkillDirs(entries: List<Entry>): List<SkillDir> {
        val roots = entries.filter { it.name == "SKILL.md" || it.name.endsWith("/SKILL.md") }
            .map { it.name.removeSuffix("SKILL.md").trimEnd('/') }
            .distinct()
        // Nested skill roots, so a repo whose SKILL.md sits at the top level
        // takes everything EXCEPT the subtrees that are their own skills —
        // "整目录落" without installing the same file twice under two ids.
        val nestedRoots = roots.filter { it.isNotEmpty() }
        val out = ArrayList<SkillDir>()
        for (root in roots) {
            val prefix = if (root.isEmpty()) "" else "$root/"
            val files = LinkedHashMap<String, ByteArray>()
            for (e in entries) {
                val rel: String = if (prefix.isEmpty()) {
                    // Root-level SKILL.md: the whole repo is the skill.
                    if (nestedRoots.any { e.name.startsWith("$it/") }) continue
                    e.name
                } else {
                    if (!e.name.startsWith(prefix)) continue
                    e.name.removePrefix(prefix)
                }
                if (rel.isEmpty()) continue
                files[rel] = e.bytes
            }
            if (files.keys.none { it == "SKILL.md" }) continue
            val id = when {
                root.isEmpty() -> "repo-skill"
                else -> root.substringAfterLast('/')
            }
            out.add(SkillDir(id = normalizeId(id), files = files))
        }
        return out.sortedBy { it.id }
    }

    private fun collectPresetPrefixes(entries: List<Entry>, base: String): List<Pair<String, String>> {
        val prefix = if (base.isEmpty()) "" else "$base/"
        return entries
            .filter { it.name.startsWith(prefix) || prefix.isEmpty() }
            .filter { it.name.startsWith("presets/") || it.name.contains("/presets/") }
            .filter { it.name.endsWith("agent.cordis.yml") || it.name.endsWith("agent.cordis.yaml") }
            .sortedBy { it.name }
            .mapNotNull { e ->
                val preset = e.name.removePrefix(prefix).removeSuffix("agent.cordis.yml")
                    .removeSuffix("agent.cordis.yaml").trimEnd('/').substringAfterLast('/')
                val v = MiniYaml.scalar(MiniYaml.parse(e.bytes.toString(Charsets.UTF_8)), "personaPrefix")
                if (v.isBlank()) null else preset to v
            }
    }

    // -- Unsupported features --------------------------------------------

    /**
     * What this build cannot do for a Cordis plugin, derived from what the
     * package actually contains (not a static list), so the detail page is
     * specific: "工具注册 lib/tools/….js" is better than "需要 Node".
     */
    fun detectUnsupported(entries: List<Entry>, patchText: String): List<Unsupported> {
        val out = ArrayList<Unsupported>()
        val jsFiles = entries.filter { it.name.endsWith(".js") || it.name.endsWith(".mjs") || it.name.endsWith(".cjs") }
        val libJs = jsFiles.filter { it.name.startsWith("lib/") || it.name.contains("/lib/") }
        if (libJs.isNotEmpty()) {
            out += Unsupported(
                "lib/*.js 工具注册（${libJs.size} 个文件）",
                "需要 Node 宿主执行 JS；本版没有 JS 运行时，工具不会被注册",
            )
        }
        if (jsFiles.any { it.name.endsWith("client.js") || it.name.contains("client.js") }) {
            out += Unsupported("client.js 前端面板", "需要 Node 宿主 + WebView 桥；本版不加载前端脚本")
        }
        val allText = buildString {
            append(patchText)
            for (e in jsFiles.take(50)) {
                if (e.bytes.size < 200_000) append('\n').append(e.bytes.toString(Charsets.UTF_8))
            }
        }
        if (allText.contains("waterfall", ignoreCase = true)) {
            out += Unsupported("waterfall 拦截", "需要在消息管道内挂钩子；本版只有静态提示词移植")
        }
        if (allText.contains("child_process") || allText.contains("spawn(")) {
            out += Unsupported("子进程", "插件要拉起子进程；本版不启动任何 Node 进程")
        }
        if (allText.contains("sqlite", ignoreCase = true) || allText.contains("better-sqlite3")) {
            out += Unsupported("SQLite 服务", "插件自带持久化服务；本版不加载其数据库层")
        }
        if (allText.contains("dshGo", ignoreCase = true)) {
            out += Unsupported("dshGo 面板", "需要宿主专有面板通道；本版无此接口")
        }
        return out
    }

    // -- Helpers ---------------------------------------------------------

    /** `My Skill!` → `my-skill`; non-Latin falls back to a stable hash-ish id. */
    fun normalizeId(raw: String): String {
        val slug = raw.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')
        if (slug.isNotBlank()) return slug.take(48)
        val h = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())
            .take(4).joinToString("") { "%02x".format(it) }
        return "skill-$h"
    }

    private fun jsonString(bytes: ByteArray, key: String): String? {
        val text = bytes.toString(Charsets.UTF_8)
        val m = Regex("\"$key\"\\s*:\\s*\"([^\"]*)\"").find(text) ?: return null
        return m.groupValues[1]
    }

    /** `true` when a file list would land inside [root] (zip-slip guard). */
    fun planTargets(root: File, skills: List<SkillDir>): List<Pair<File, ByteArray>> =
        skills.flatMap { s ->
            s.files.map { (rel, bytes) ->
                val dest = File(File(root, s.id), rel)
                if (!BundledSkillsCore.isInside(dest, root)) {
                    throw PackageRejected("目标路径逃出 skills 目录：${s.id}/$rel")
                }
                dest to bytes
            }
        }
}

/**
 * The smallest YAML reader that can honour `cordis.patch.yml`.
 *
 * Deliberately not a general YAML implementation: it reads top-level and
 * one-level-nested `key: value` pairs and the two block scalar styles the plugin
 * format uses —
 *
 *     personaPrefix: |
 *       literal lines, newlines kept
 *     postPrompt: >
 *       folded text, single
 *       paragraph
 *
 * Quoted scalars are unquoted; `#` comments and blank lines outside a block are
 * dropped. Anything it cannot parse is skipped rather than guessed at.
 */
object MiniYaml {

    fun parse(text: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        val lines = text.replace("\r\n", "\n").split('\n')
        var i = 0
        var lastTopKey = ""
        while (i < lines.size) {
            val raw = lines[i]
            if (raw.isBlank() || raw.trimStart().startsWith("#")) { i += 1; continue }
            val indent = raw.length - raw.trimStart().length
            val line = raw.trimStart()
            val colon = line.indexOf(':')
            if (colon <= 0) { i += 1; continue }
            val key = line.substring(0, colon).trim()
            val rest = line.substring(colon + 1).trim()
            if (rest.startsWith("|") || rest.startsWith(">")) {
                val fold = rest.startsWith(">")
                // Optional chomping indicator (|-, >-) — treated the same: strip
                // a single trailing newline at the end.
                val block = ArrayList<String>()
                var j = i + 1
                var blockIndent = -1
                while (j < lines.size) {
                    val l = lines[j]
                    val li = l.length - l.trimStart().length
                    if (l.isBlank()) { block.add(""); j += 1; continue }
                    if (li <= indent) break
                    if (blockIndent < 0) blockIndent = li
                    block.add(l.substring(minOf(blockIndent, l.length)))
                    j += 1
                }
                // Drop trailing blank lines the loop collected.
                while (block.isNotEmpty() && block.last().isBlank()) block.removeAt(block.size - 1)
                val value = if (fold) {
                    // Folded: consecutive non-blank lines join with a space,
                    // blank lines become newlines.
                    val sb = StringBuilder()
                    var pendingBreak = false
                    for (b in block) {
                        if (b.isBlank()) { pendingBreak = true; continue }
                        if (sb.isNotEmpty()) sb.append(if (pendingBreak) "\n" else " ")
                        sb.append(b.trim())
                        pendingBreak = false
                    }
                    sb.toString()
                } else {
                    block.joinToString("\n")
                }
                put(out, indent, key, lastTopKey, value)
                i = j
                continue
            }
            if (rest.isEmpty()) {
                // A mapping opens; nested keys get dotted names.
                lastTopKey = key
                i += 1
                continue
            }
            put(out, indent, key, lastTopKey, unquote(rest))
            i += 1
        }
        return out
    }

    private fun put(out: MutableMap<String, String>, indent: Int, key: String, parent: String, value: String) {
        val name = if (indent > 0 && parent.isNotEmpty()) "$parent.$key" else key
        out[name] = value
    }

    private fun unquote(v: String): String {
        var s = v
        val hash = indexOfComment(s)
        if (hash >= 0) s = s.substring(0, hash).trimEnd()
        if (s.length >= 2 && ((s.startsWith("\"") && s.endsWith("\"")) || (s.startsWith("'") && s.endsWith("'")))) {
            s = s.substring(1, s.length - 1)
        }
        return s
    }

    /** `#` starting a comment (preceded by space / at start), not inside quotes. */
    private fun indexOfComment(s: String): Int {
        var inQuote = false
        for ((idx, ch) in s.withIndex()) {
            when {
                ch == '"' -> inQuote = !inQuote
                ch == '#' && !inQuote && (idx == 0 || s[idx - 1] == ' ') -> return idx
            }
        }
        return -1
    }

    /** Top-level scalar, else the first nested one with that leaf name. */
    fun scalar(map: Map<String, String>, key: String): String =
        map[key] ?: map.entries.firstOrNull { it.key.endsWith(".$key") }?.value ?: ""
}
