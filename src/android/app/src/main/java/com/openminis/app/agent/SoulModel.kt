package com.openminis.app.agent

data class SoulMetadata(
    val name: String,
    /**
     * Raw `emoji` value as it appears in SOUL.md's YAML frontmatter.
     *
     * Kept ONLY for round-trip preservation when serializing back to disk:
     * a user might have set a custom emoji on another platform / older
     * build, and we don't want to silently overwrite their file when
     * Settings → Save runs on this device.
     *
     * **Do NOT use this for UI.** All UI surfaces (Settings preview,
     * chat bubble header) must read [displayEmoji] instead, which is
     * locked to the canonical ✨ sparkle. This decision matches the
     * iOS rollback of the emoji-customization field.
     */
    val emoji: String,
    /**
     * [T-android-soul-custom-icon] The user-settable identity icon: either a
     * short emoji literal, or a `data:image/png;base64,…` URI. Empty means the
     * default sparkle.
     *
     * This is a NEW key, deliberately separate from the legacy [emoji] field
     * above — that one is a round-trip holder for a rolled-back feature and is
     * never serialized, so reusing it would resurrect the old semantics.
     *
     * [T-android-soul-icon-sidecar] In MEMORY this is always the data URI (or
     * an emoji, or empty) — that has not changed. On DISK the bytes now live
     * in a `SOUL.icon.png` sidecar and the frontmatter holds only its name;
     * see [SoulStore.iconFileLocation] for why, and for why the two objections
     * this comment used to record (backup coverage, sync) do not hold.
     */
    val icon: String,
    val style: String,
    /** `"auto"`, `"zh"`, `"en"`, or any free-form tag. */
    val lang: String,
) {
    /**
     * The emoji the user actually sees in Settings preview + chat bubble
     * header. Locked to ✨ regardless of what's in the SOUL.md file —
     * the emoji-customization field was removed without breaking
     * file-format compatibility.
     */
    val displayEmoji: String get() = DISPLAY_EMOJI

    companion object {
        /** Locked identity emoji shown in every UI surface. */
        const val DISPLAY_EMOJI = "✨"

        val DEFAULT = SoulMetadata(
            name = "Minis",
            // Default emoji is intentionally empty — UI uses the fixed
            // [displayEmoji] sparkle and [SoulMDParser.serialize] no longer
            // writes the `emoji:` line. The field is kept on the struct only
            // so the parser can round-trip an `emoji: "..."` line that
            // survives in an old user-authored SOUL.md; the next save drops
            // it on disk too.
            emoji = "",
            icon = "",
            style = "",
            lang = "auto",
        )
    }
}

data class SoulFile(val metadata: SoulMetadata, val body: String)

/**
 * Lightweight YAML-frontmatter parser. Intentionally NOT a real YAML
 * implementation — only handles the four keys used by SOUL.md, each on
 * its own line in `key: "value"` form. Designed to be lossless enough
 * that `serialize(parse(s)) == s` for files this app writes itself.
 */
object SoulMDParser {

    fun parse(source: String): SoulFile {
        val trimmedLeading = source.dropWhile { it == '\n' || it == '\r' }
        if (!trimmedLeading.startsWith("---")) {
            return SoulFile(SoulMetadata.DEFAULT, source)
        }
        val lines = trimmedLeading.split("\n")
        if (lines.firstOrNull()?.trim() != "---") {
            return SoulFile(SoulMetadata.DEFAULT, source)
        }
        val closeIdx = lines.drop(1).indexOfFirst { it.trim() == "---" }
        if (closeIdx < 0) return SoulFile(SoulMetadata.DEFAULT, source)
        // indexOfFirst on drop(1) result is offset by 1 — restore absolute index.
        val absCloseIdx = closeIdx + 1
        val frontmatter = lines.subList(1, absCloseIdx)
        val bodyLines = if (absCloseIdx + 1 <= lines.size) lines.subList(absCloseIdx + 1, lines.size) else emptyList()
        val body = bodyLines.joinToString("\n").dropWhile { it == '\n' || it == '\r' }

        var name = SoulMetadata.DEFAULT.name
        var emoji = SoulMetadata.DEFAULT.emoji
        var icon = SoulMetadata.DEFAULT.icon
        var style = SoulMetadata.DEFAULT.style
        var lang = SoulMetadata.DEFAULT.lang
        for (raw in frontmatter) {
            val line = raw.trim()
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            // [T-android-soul-custom-icon] FIRST colon only. The `icon` value
            // can be `data:image/png;base64,…`, which contains further colons —
            // splitting on all of them would truncate the payload. (indexOf
            // already gives the first; this comment exists so it stays that way.)
            val key = line.substring(0, colon).trim().lowercase()
            var value = line.substring(colon + 1).trim()
            if (value.length >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
                value = value.substring(1, value.length - 1)
            }
            when (key) {
                "name" -> if (value.isNotEmpty()) name = value
                "emoji" -> if (value.isNotEmpty()) emoji = value
                "icon" -> icon = value
                "style" -> style = value
                "lang" -> if (value.isNotEmpty()) lang = value
                else -> Unit
            }
        }
        return SoulFile(SoulMetadata(name, emoji, icon, style, lang), body)
    }

    /**
     * Serialize back to SOUL.md text. Emits a 3-key frontmatter block
     * (name / style / lang) followed by an empty line and the body.
     *
     * The `emoji` field is deliberately NOT written — the UI is locked to a
     * fixed sparkle ([SoulMetadata.DISPLAY_EMOJI]), so persisting a `emoji:`
     * line would imply user-controlled customization that doesn't exist.
     * Old files containing `emoji: "..."` still parse cleanly (the value is
     * kept in memory for round-trip safety) but the line is dropped on the
     * next save, naturally migrating disk state to the new schema.
     *
     * [T-android-soul-custom-icon] `icon` is the one CONDITIONAL key: it is
     * written only when non-empty, so a user who never set one keeps the
     * existing 3-key file shape and clearing the icon removes the line
     * outright rather than leaving `icon: ""` behind. It is emitted after
     * `name` so an added icon shows as a clean one-line insert in sync diffs.
     */
    fun serialize(file: SoulFile): String {
        val sb = StringBuilder()
        sb.append("---\n")
        sb.append("name: \"").append(escape(file.metadata.name)).append("\"\n")
        if (file.metadata.icon.isNotEmpty()) {
            sb.append("icon: \"").append(escape(file.metadata.icon)).append("\"\n")
        }
        sb.append("style: \"").append(escape(file.metadata.style)).append("\"\n")
        sb.append("lang: \"").append(escape(file.metadata.lang)).append("\"\n")
        sb.append("---\n\n")
        sb.append(file.body)
        if (!sb.endsWith("\n")) sb.append("\n")
        return sb.toString()
    }

    private fun escape(s: String): String =
        s.replace("\\", "\\\\").replace("\"", "\\\"")
}

/**
 * Result of a SOUL.md body length check. The hard limit depends on what
 * language the body is written in — Chinese / Japanese / Korean text is
 * information-dense per character so the cap is in chars, while English /
 * other Latin-alphabet text is capped by word count.
 *
 * Mirrors `SoulStore.isOverLimit(_:)` on iOS. The associated value carries
 * the observed magnitude and the matching cap so callers can surface a
 * precise "your body is N / max M" message.
 */
sealed class SoulBodyLimitCheck {
    object Ok : SoulBodyLimitCheck()
    data class OverLimitChinese(val chars: Int, val cap: Int) : SoulBodyLimitCheck()
    data class OverLimitEnglish(val words: Int, val cap: Int) : SoulBodyLimitCheck()

    val isOverLimit: Boolean get() = this !is Ok
}
