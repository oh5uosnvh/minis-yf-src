package com.openminis.app.ui.hive

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.text.Normalizer

/** Protocol values are inert data. Unknown fields, references and action types are rejected. */
internal object HiveRoundtableProtocol {
    const val MAX_RAW = 4096
    const val MAX_FIELD = 480
    enum class Check { COMPARE, REASON, DRAFT }
    enum class Finding { SUPPORTS, CHALLENGES, INCONCLUSIVE, DRAFT }
    data class CheckRequest(val kind: Check, val source: String, val question: String)
    data class Opening(val claim: String, val evidence: Evidence, val check: CheckRequest?)
    data class Evidence(val source: String, val basis: String)
    sealed interface Critique {
        data object Clear : Critique
        data object Pass : Critique
        data class Challenge(val target: String, val issue: String, val evidence: Evidence, val wouldChange: String) : Critique
    }
    data class Response(val stance: String, val explanation: String, val evidence: Evidence)
    data class Report(val finding: Finding, val evidence: Evidence)

    fun opening(raw: String?, sources: Set<String>, scrub: (String) -> String): Opening? {
        val f = fields(raw, scrub, "type", "claim", "source", "basis", "check", "question") ?: return null
        if (f.tag("type") != "PROPOSE") return null
        val evidence = f.evidence(sources) ?: return null
        val check = when (val kind = f.tag("check")) {
            "NONE" -> if (f.tag("question").isEmpty()) null else return null
            else -> CheckRequest(Check.entries.firstOrNull { it.name == kind } ?: return null,
                evidence.source.takeIf { it in sources } ?: return null, f.text("question") ?: return null)
        }
        return Opening(f.text("claim") ?: return null, evidence, check)
    }

    fun critique(raw: String?, targets: Set<String>, sources: Set<String>, scrub: (String) -> String): Critique? {
        fields(raw, scrub, "type")?.let { return when (it.tag("type")) {
            "CLEAR" -> Critique.Clear
            "PASS" -> Critique.Pass
            else -> null
        } }
        val f = fields(raw, scrub, "type", "target", "issue", "source", "basis", "wouldChange") ?: return null
        if (f.tag("type") != "CHALLENGE") return null
        return Critique.Challenge(f.tag("target").takeIf { it in targets } ?: return null,
            f.text("issue") ?: return null, f.evidence(sources) ?: return null, f.text("wouldChange") ?: return null)
    }

    fun response(raw: String?, target: String, sources: Set<String>, scrub: (String) -> String): Response? {
        val f = fields(raw, scrub, "type", "target", "explanation", "source", "basis") ?: return null
        return Response(f.tag("type").takeIf { it in setOf("REVISE", "DEFEND", "CONCEDE") } ?: return null,
            f.text("explanation")?.takeIf { f.tag("target") == target } ?: return null, f.evidence(sources) ?: return null)
    }

    fun report(raw: String?, id: String, check: CheckRequest, scrub: (String) -> String): Report? {
        val f = fields(raw, scrub, "type", "target", "source", "basis", "finding") ?: return null
        if (f.tag("type") != "REPORT" || f.tag("target") != id || f.tag("source") != check.source) return null
        val finding = Finding.entries.firstOrNull { it.name == f.tag("finding") } ?: return null
        if (check.kind == Check.DRAFT && finding !in setOf(Finding.DRAFT, Finding.INCONCLUSIVE) ||
            check.kind != Check.DRAFT && finding == Finding.DRAFT) return null
        return Report(finding, f.evidence(setOf(check.source)) ?: return null)
    }

    fun summary(raw: String?, scrub: (String) -> String): String? = fields(raw, scrub, "deliverable")?.text("deliverable", 2500)

    private class Fields(private val values: Map<String, String>, private val scrub: (String) -> String) {
        fun tag(key: String) = values.getValue(key)
        fun text(key: String, limit: Int = MAX_FIELD): String? = tag(key).takeIf {
            it.isNotBlank() && it.length <= limit && it.none { c -> c.isISOControl() && c !in "\t\r\n" }
        }?.let(scrub)?.takeIf { it.isNotBlank() && it.length <= limit }
        fun evidence(sources: Set<String>): Evidence? {
            val source = tag("source").takeIf { it == "NONE" || it in sources } ?: return null
            return Evidence(source, text("basis") ?: return null)
        }
    }

    private fun fields(raw: String?, scrub: (String) -> String, vararg keys: String): Fields? {
        if (raw == null || raw.length > MAX_RAW) return null
        val text = raw.trim().let { if (it.startsWith("```json\n") && it.endsWith("\n```")) it.drop(8).dropLast(4) else it }
        // Scan a bounded flat grammar before decoding. No recursive regex or nested objects.
        var i = 0
        fun space() { while (i < text.length && text[i] in " \t\r\n") i++ }
        fun take(c: Char): Boolean {
            space()
            if (i >= text.length || text[i] != c) return false
            i++
            return true
        }
        fun readString(): String? {
            space()
            if (i >= text.length || text[i] != '"') return null
            val start = i++
            while (i < text.length) {
                val c = text[i++]
                if (c == '"') return runCatching { (Json.parseToJsonElement(text.substring(start, i)) as JsonPrimitive).content }.getOrNull()
                if (c < ' ') return null
                if (c == '\\') {
                    if (i >= text.length) return null
                    i++
                }
            }
            return null
        }
        if (!take('{')) return null
        val data = linkedMapOf<String, String>()
        repeat(keys.size) { index ->
            if (index != 0 && !take(',')) return null
            val key = readString()?.takeIf { it in keys && it !in data } ?: return null
            if (!take(':')) return null
            data[key] = readString()?.trim() ?: return null
        }
        if (!take('}')) return null
        space()
        return if (i == text.length) Fields(data, scrub) else null
    }

    /** Strip configured attribution from model-written fields, not from material supplied by the user. */
    fun redactor(identities: Collection<String>): (String) -> String {
        val names = identities.map { cleanIdentity(it.trim()) }.filter { it.isNotBlank() }.distinct().sortedByDescending { it.length }
        val patterns = names.map { name ->
            Regex("(?<![\\p{L}\\p{N}])${Regex.escape(name)}(?![\\p{L}\\p{N}])", RegexOption.IGNORE_CASE)
        }
        return { value -> patterns.fold(cleanIdentity(value)) { text, pattern -> pattern.replace(text, "[redacted]") } }
    }

    private fun cleanIdentity(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFKC)
        .filterNot { Character.getType(it) == Character.FORMAT.toInt() }

    fun Evidence.json() = buildJsonObject { put("source", source); put("basis", basis) }
}
