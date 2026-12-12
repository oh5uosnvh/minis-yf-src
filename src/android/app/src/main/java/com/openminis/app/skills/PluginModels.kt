package com.openminis.app.skills

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * [YF-plugin-market-spec] Pure parsers for the DSH Go plugin market's three
 * on-disk artefacts. 1:1 with `dsh-Go/market`:
 *
 *   index.json      — DSH format 1, npm-shaped plugin catalogue
 *   dsh-go.json     — DSH Go sidecar schema 1, the "workshop" catalogue
 *                     (pet / companion / theme — NOT installable plugins)
 *   policy.json     — { officialPackages:[], blockedVersions:{} }
 *
 * Parsing is deliberately loose: unknown fields are ignored, a missing field
 * degrades to an empty/default value, and a malformed document yields an empty
 * result rather than throwing. The UI then shows "刷新失败/无数据" instead of
 * crashing — the requirement that a broken JSON never takes the app down.
 *
 * Nothing here touches the filesystem or network, so the same code runs in the
 * JVM verification harness.
 */
object PluginModels {

    /** A language code → string map (title/summary). `en` is required upstream. */
    data class LocalizedText(val values: Map<String, String>) {
        fun pick(languageTag: String): String {
            val tag = languageTag.lowercase()
            return values[tag]
                ?: values[tag.substringBefore('-')]
                ?: values["en"]
                ?: values.values.firstOrNull()
                ?: ""
        }
        val isEmpty: Boolean get() = values.isEmpty() || values.values.all { it.isBlank() }
    }

    /** One installable npm plugin as the market index describes it. */
    data class MarketPlugin(
        val name: String,
        val version: String,
        val title: LocalizedText,
        val summary: LocalizedText,
        val category: String,
        val screenshots: List<String>,
        val homepage: String?,
        val publishedAt: Long?,
    ) {
        val officialName: String get() = name
    }

    /** `policy.json` — official identity + permanently-blocked versions. */
    data class Policy(
        val officialPackages: Set<String> = emptySet(),
        val blockedVersions: Map<String, Set<String>> = emptyMap(),
    ) {
        fun isOfficial(name: String): Boolean = name in officialPackages
        fun isBlocked(name: String, version: String): Boolean =
            blockedVersions[name]?.contains(version) == true
    }

    /** One workshop artefact (pet / companion / theme). Not a plugin. */
    data class WorkshopEntry(
        val kind: String,
        val id: String,
        val version: String,
        val title: String,
        val author: String,
        val license: String,
        val source: String,
        val url: String,
        val sha256: String,
        val size: Long,
        val blockedVersions: List<String>,
        val previewSource: String?,
        val description: String,
    )

    data class Workshop(
        val schema: Int,
        val generatedAt: String,
        val entries: List<WorkshopEntry>,
        val withdrawn: Int,
        val features: List<String>,
    )

    /** Everything the market screen needs, parsed from the three artefacts. */
    data class MarketSnapshot(
        val plugins: List<MarketPlugin>,
        val policy: Policy,
        val workshop: Workshop?,
        val title: String,
        val generatedAt: String?,
    )

    /** The kinds the workshop schema defines today. Anything else is IGNORED,
     *  never interpreted as a plugin (schema comment: unknown kinds must be
     *  ignored by older clients). */
    private val KNOWN_WORKSHOP_KINDS = setOf("pet", "companion", "theme")

    /** The categories plugin.schema.json allows. */
    val CATEGORIES = listOf("tools", "media", "productivity", "communication", "other")

    private val json = Json { ignoreUnknownKeys = true; isLenient = true; coerceInputValues = true }

    private val SEMVER = Regex(
        "^(0|[1-9]\\d*)\\.(0|[1-9]\\d*)\\.(0|[1-9]\\d*)" +
            "(?:-(?:0|[1-9]\\d*|[0-9A-Za-z-][0-9A-Za-z-]*)(?:\\.(?:0|[1-9]\\d*|[0-9A-Za-z-][0-9A-Za-z-]*))*)?$"
    )

    /** Exact semver only. `latest`, ranges, git URLs and bare majors are rejected. */
    fun isExactVersion(v: String): Boolean = SEMVER.matches(v.trim())

    private fun objOrNull(text: String?): JsonObject? = try {
        if (text.isNullOrBlank()) null else json.parseToJsonElement(text).jsonObject
    } catch (_: Throwable) {
        null
    }

    private fun JsonObject.str(key: String): String? {
        val el = this[key] ?: return null
        return (el as? JsonPrimitive)?.contentOrNull
    }

    private fun JsonObject.obj(key: String): JsonObject? = (this[key] as? JsonObject)

    private fun JsonObject.arr(key: String): JsonArray? = (this[key] as? JsonArray)

    private fun textOf(el: JsonElement?): LocalizedText {
        val o = el as? JsonObject ?: return LocalizedText(emptyMap())
        val out = LinkedHashMap<String, String>()
        for ((k, v) in o) {
            val s = (v as? JsonPrimitive)?.contentOrNull
            if (!s.isNullOrBlank() && k.length in 2..8) out[k.lowercase()] = s
        }
        return LocalizedText(out)
    }

    /** Parse `index.json` (DSH format 1). Returns only entries with a name+version. */
    fun parseIndexPlugins(text: String?): List<MarketPlugin> {
        val root = objOrNull(text) ?: return emptyList()
        val plugins = root.arr("plugins") ?: return emptyList()
        val out = ArrayList<MarketPlugin>()
        for (pe in plugins) {
            val p = pe as? JsonObject ?: continue
            val name = p.str("name") ?: continue
            if (name.isBlank()) continue
            val versions = p.arr("versions")
            val version = versions?.firstOrNull()?.let { it as? JsonObject }?.str("version") ?: continue
            if (version.isBlank()) continue
            val publishedAt = (versions?.firstOrNull() as? JsonObject)
                ?.let { v -> v["publishTimestamp"]?.let { runCatching { it.jsonPrimitive.content.toLong() }.getOrNull() } }
            val category = p.obj("metadata")?.str("category")?.takeIf { it in CATEGORIES } ?: "other"
            val screenshots = p.arr("screenshots")
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                ?.filter { it.startsWith("https://") }
                ?.take(4)
                ?: emptyList()
            val homepage = p.str("homepage")?.takeIf { it.startsWith("https://") }
            out.add(
                MarketPlugin(
                    name = name,
                    version = version,
                    title = textOf(p["title"]),
                    summary = textOf(p["description"] ?: p["summary"]),
                    category = category,
                    screenshots = screenshots,
                    homepage = homepage,
                    publishedAt = publishedAt,
                ),
            )
        }
        return out
    }

    fun parseTitle(text: String?): String {
        val root = objOrNull(text) ?: return ""
        return textOf(root["title"]).pick("en").ifBlank { "" }
    }

    /** Parse `policy.json`. Missing/invalid → an empty but usable policy. */
    fun parsePolicy(text: String?): Policy {
        val root = objOrNull(text) ?: return Policy()
        val official = root.arr("officialPackages")
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf { s -> s.isNotBlank() } }
            ?.toSet()
            ?: emptySet()
        val blocked = LinkedHashMap<String, Set<String>>()
        val blockedObj = root["blockedVersions"] as? JsonObject
        blockedObj?.forEach { (name, versionsEl) ->
            val set = (versionsEl as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf { s -> s.isNotBlank() } }
                ?.toSet()
                ?: emptySet()
            if (set.isNotEmpty()) blocked[name] = set
        }
        return Policy(official, blocked)
    }

    /** Parse `dsh-go.json` leniently. Unknown entry kinds are dropped. */
    fun parseWorkshop(text: String?): Workshop? {
        val root = objOrNull(text) ?: return null
        val schema = root.str("schema")?.toIntOrNull() ?: 1
        val generatedAt = root.str("generatedAt") ?: ""
        val features = (root["features"] as? JsonObject)
            ?.mapNotNull { (k, v) -> if ((v as? JsonPrimitive)?.contentOrNull == "true") k else null }
            ?: emptyList()
        val entries = ArrayList<WorkshopEntry>()
        root.arr("entries")?.forEach { ee ->
            val e = ee as? JsonObject ?: return@forEach
            val kind = e.str("kind") ?: return@forEach
            if (kind !in KNOWN_WORKSHOP_KINDS) return@forEach // ignore unknown kinds
            val id = e.str("id") ?: return@forEach
            val version = e.str("version") ?: return@forEach
            entries.add(
                WorkshopEntry(
                    kind = kind,
                    id = id,
                    version = version,
                    title = textOf(e["title"]).pick("en"),
                    author = e.str("author") ?: "",
                    license = e.str("license") ?: "",
                    source = e.str("source") ?: "",
                    url = e.str("url") ?: "",
                    sha256 = e.str("sha256") ?: "",
                    size = e.str("size")?.toLongOrNull() ?: 0L,
                    blockedVersions = e.arr("blockedVersions")
                        ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } ?: emptyList(),
                    previewSource = e.str("previewSource"),
                    description = e.str("description") ?: "",
                ),
            )
        }
        val withdrawn = (root["withdrawn"] as? JsonArray)?.size ?: 0
        return Workshop(schema, generatedAt, entries, withdrawn, features)
    }

    /** Build a full snapshot from the three raw documents. */
    fun parseSnapshot(indexText: String?, policyText: String?, workshopText: String?): MarketSnapshot {
        val title = parseTitle(indexText).ifBlank { "DSH Go plugins" }
        val generated = runCatching {
            objOrNull(workshopText)?.str("generatedAt")
        }.getOrNull()
        return MarketSnapshot(
            plugins = parseIndexPlugins(indexText),
            policy = parsePolicy(policyText),
            workshop = parseWorkshop(workshopText),
            title = title,
            generatedAt = generated,
        )
    }
}
