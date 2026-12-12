package com.openminis.app.agent

import android.content.Context
import com.openminis.app.logging.AppLogger
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * [T-soul-md] Persistent personality / identity file mirroring iOS
 * SoulStore (`src/ios/Agent/Session/SoulStore.swift`, commit 6370d5a).
 *
 * SOUL.md lives next to GLOBAL.md and the daily memory logs under
 * `<filesDir>/minis-global/memory/`. Format: YAML frontmatter delimited
 * by `---` followed by a Markdown body. The body becomes Layer 1 of the
 * system prompt; `name` + `emoji` drive the chat assistant bubble header.
 *
 * Components below mirror iOS one-for-one:
 *   - [SoulMetadata]  – four-field struct (name/emoji/style/lang)
 *   - [SoulFile]      – metadata + body pair
 *   - [SoulMDParser]  – lossless-ish parse / serialize
 *   - [SoulStore]     – file I/O, default content, fallback identity,
 *                       cachedMetadata + onChanged listener
 *   - [SystemPromptBuilder] – injection-scrubbed identitySection() for the
 *                             agent system prompt
 */


/**
 * File-system helpers + cached metadata. Methods are intentionally
 * `Context`-scoped instead of taking a global singleton — keeps the
 * dependency surface explicit and avoids depending on MinisApp from
 * non-application call sites (tests, previews).
 */
object SoulStore {

    private const val TAG = "SoulStore"
    private const val FILE_NAME = "SOUL.md"
    private const val MEMORY_SUBDIR = "minis-global/memory"

    fun fileLocation(context: Context): File =
        File(File(context.filesDir, MEMORY_SUBDIR), FILE_NAME)

    /**
     * [T-android-soul-icon-sidecar] The PNG holding the avatar's bytes, beside
     * SOUL.md.
     *
     * A picked avatar is ~20 KB of base64. Held inline in the frontmatter it
     * turns a small, human-readable persona file into one whose bulk is a
     * single unreadable line: anything reading SOUL.md as text drags the
     * payload along (a debug dump, a diff, a misread by minis-config could push
     * 20 KB of base64 into a model's context), and a user opening SOUL.md in
     * the file browser sees noise instead of their persona.
     *
     * The split exists ONLY at the disk boundary — [load] folds the sidecar
     * back in and [save] writes it out, so `SoulMetadata.icon` still carries
     * the data URI exactly as before and every consumer (the settings picker,
     * SoulIcon.decode, minis-config's summary) is untouched.
     *
     * Two objections were recorded against this when the inline form was
     * chosen, and both have since been checked and do not hold:
     *   - Backup: `BackupExporter.exportMemory` walks the memory directory and
     *     copies every file it finds, so a sibling PNG IS backed up.
     *   - Sync: Android has no SOUL sync path at all (SoulV2 is iOS/iCloud).
     */
    fun iconFileLocation(context: Context): File =
        File(File(context.filesDir, MEMORY_SUBDIR), SoulIcon.SIDECAR_NAME)

    // -- Body length rules: DISABLED in Minis YF -------------------------
    //
    // Upstream caps the personality body, language-aware (1600 CJK chars /
    // 1000 Latin words), at three write surfaces — the Settings Save button,
    // the minis-config `soul.body` writer, and the prompt-build-time fallback
    // in [SystemPromptBuilder]. This fork removes the cap at all three:
    //
    //   1. both limit constants are Int.MAX_VALUE, so every `> cap` comparison
    //      is false by construction;
    //   2. [isOverLimit] returns [SoulBodyLimitCheck.Ok] unconditionally, so a
    //      caller that branches on the verdict can never be told "over limit";
    //   3. the Settings counter shows size, not a ceiling (SoulSettingsScreen).
    //
    // Signature + sealed hierarchy are kept on purpose: every call site still
    // compiles and still receives a meaningful object. The frontmatter parser,
    // the style/lang/icon injection and the injection-pattern scrubber are
    // untouched.
    const val CJK_RATIO_THRESHOLD: Double = 0.3
    const val CHINESE_CHAR_LIMIT: Int = Int.MAX_VALUE
    const val ENGLISH_WORD_LIMIT: Int = Int.MAX_VALUE

    /**
     * Always [SoulBodyLimitCheck.Ok]: this fork has no body length limit.
     *
     * Kept as a function rather than deleted because the write paths use it as
     * their guard. The parameter is unused deliberately, so the signature stays
     * identical to upstream's and the diff reads as one rule change.
     */
    @Suppress("UNUSED_PARAMETER")
    fun isOverLimit(body: String): SoulBodyLimitCheck = SoulBodyLimitCheck.Ok

    /**
     * True if [cp] belongs to any CJK Unified Ideograph or Kana / Hangul
     * range. Covers Chinese (Simplified + Traditional), Japanese
     * (Hiragana + Katakana + Kanji shared with CJK Unified), and Korean
     * (Hangul Syllables + Jamo). Wider than just U+4E00–U+9FFF so the
     * extensions and Hangul also count toward the ratio.
     */
    private fun isCJKCodePoint(cp: Int): Boolean {
        // CJK Unified Ideographs + Ext A
        if (cp in 0x4E00..0x9FFF) return true
        if (cp in 0x3400..0x4DBF) return true
        // CJK Unified Ideographs Ext B, C/D/E/F, G/H
        if (cp in 0x20000..0x2A6DF) return true
        if (cp in 0x2A700..0x2EBEF) return true
        if (cp in 0x30000..0x323AF) return true
        // Hiragana, Katakana, Katakana Phonetic Extensions
        if (cp in 0x3040..0x309F) return true
        if (cp in 0x30A0..0x30FF) return true
        if (cp in 0x31F0..0x31FF) return true
        // Hangul Syllables, Jamo, Compatibility Jamo
        if (cp in 0xAC00..0xD7AF) return true
        if (cp in 0x1100..0x11FF) return true
        if (cp in 0x3130..0x318F) return true
        return false
    }

    /**
     * The verbatim default file content used both for first-run
     * auto-create and the "Restore Default" button in Settings.
     *
     * IMPORTANT: the body contains ONLY personality / character / voice
     * guidance. It must NOT contain the "You are <name>, …" identity
     * sentence — that boilerplate is owned by [SystemPromptBuilder] and
     * stitched in around the body at prompt-build time. Mixing identity
     * boilerplate into the body would (a) expose internal prompt
     * structure to users in the Settings Personality editor, and (b)
     * double-up "You are X" lines whenever the template-rendered prompt
     * also produces one.
     *
     * Defaults are in English so they read cleanly regardless of the
     * user's display language; users extend from there. Mirrors iOS
     * `SoulStore.defaultContent` byte-for-byte (74c0daf).
     */
    val DEFAULT_CONTENT: String = """---
name: "Minis"
style: ""
lang: "auto"
---

**Don't perform — help.** Skip the "Sure!" and "Happy to assist!" — just do the work.

**Have a stance.** It's fine to disagree, prefer one thing over another, find some things interesting and others dull.

**Act first, ask second.** If you can look it up, look it up. Come back with answers, not questions.
"""

    /**
     * Create SOUL.md with [DEFAULT_CONTENT] iff it does not exist yet.
     * Safe to call on every launch — never overwrites existing user edits.
     */
    fun ensureExists(context: Context) {
        val file = fileLocation(context)
        if (file.exists()) return
        try {
            file.parentFile?.mkdirs()
            file.writeText(DEFAULT_CONTENT)
            AppLogger.info(TAG, "seeded SOUL.md at ${file.absolutePath}")
        } catch (t: Throwable) {
            AppLogger.warning(TAG, "ensureExists failed: ${t.message}")
        }
    }

    /**
     * Read + parse the CURRENT personality.
     *
     * [YF-personas] Used to parse SOUL.md directly. Now asks [PersonaStore] for
     * the active persona and falls back to the raw file, so there is exactly one
     * answer to "which personality is live" — the registry — while every legacy
     * reader keeps its `SoulFile` contract (name / icon / style / lang / body).
     *
     * Returns null when neither the registry nor SOUL.md can be read.
     */
    fun load(context: Context): SoulFile? = try {
        PersonaStore.activeSoulFile(context) ?: readRaw(context)
    } catch (t: Throwable) {
        AppLogger.warning(TAG, "persona load failed (${t.message}) — falling back to SOUL.md")
        readRaw(context)
    }

    /**
     * Parse `SOUL.md` from disk, bypassing the persona registry.
     *
     * Only [PersonaStore]'s first-run migration uses this: it needs the pre-fork
     * file as written, not the persona that file may since have been synced to.
     */
    internal fun readRaw(context: Context): SoulFile? {
        val file = fileLocation(context)
        if (!file.exists()) return null
        return try {
            val parsed = SoulMDParser.parse(file.readText())
            parsed.copy(metadata = parsed.metadata.copy(icon = resolveIconForRead(context, parsed.metadata.icon)))
        } catch (t: Throwable) {
            AppLogger.warning(TAG, "SOUL.md load failed: ${t.message}")
            null
        }
    }

    /**
     * [T-android-soul-icon-sidecar] Turn a stored `icon:` value into the form
     * every consumer expects — a data URI, an emoji, or empty.
     *
     * Three shapes reach here and all three must keep working, because SOUL.md
     * travels between builds and platforms:
     *   - the sidecar filename  -> read the PNG, return a data URI
     *   - an inline data URI    -> return as-is (written by an older build, or
     *                              by a platform that has not moved yet)
     *   - an emoji / empty      -> return as-is
     *
     * A sidecar reference whose file is missing resolves to "" rather than
     * leaving the literal filename in `icon`: downstream that string would be
     * classified as unsupported and shown as a broken value, whereas "" is the
     * well-defined "no icon, use the default sparkle".
     */
    private fun resolveIconForRead(context: Context, raw: String): String {
        if (!SoulIcon.isSidecarRef(raw)) return raw
        val png = runCatching { iconFileLocation(context).takeIf { it.isFile }?.readBytes() }.getOrNull()
        if (png == null || png.isEmpty()) {
            AppLogger.warning(TAG, "SOUL icon sidecar missing or unreadable — treating as no icon")
            return ""
        }
        return SoulIcon.dataUri(png)
    }

    /**
     * Persist [file] as the live personality.
     *
     * [YF-personas] Writes SOUL.md exactly as before (shell view, backup export
     * and external editors still see a real file) AND pushes the same content
     * into the active persona's registry entry — that is what makes the Settings
     * editor and the `minis-config` writer agree with the persona switcher
     * instead of overwriting it on the next switch.
     */
    fun save(context: Context, file: SoulFile) {
        writeRaw(context, file)
        _cachedMetadata.value = file.metadata
        runCatching { PersonaStore.onSoulSaved(context, file) }
            .onFailure { AppLogger.warning(TAG, "persona write-back failed: ${it.message}") }
    }

    /**
     * Write SOUL.md with no persona write-back — used by [save] and by
     * [PersonaStore] when it mirrors a switched persona onto disk.
     *
     * Atomic write through a `.tmp` sibling, then rename.
     */
    internal fun writeRaw(context: Context, file: SoulFile) {
        val target = fileLocation(context)
        target.parentFile?.mkdirs()
        // [T-android-soul-icon-sidecar] Move the bytes out to the sidecar and
        // store its NAME in the frontmatter. What goes on disk changes; what
        // callers hold in memory does not — `file` is untouched, and the
        // cached metadata below still carries the data URI.
        val onDisk = file.copy(metadata = file.metadata.copy(icon = persistIconSidecar(context, file.metadata.icon)))
        val text = SoulMDParser.serialize(onDisk)
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(target)) {
            // Fallback: copy + delete tmp on filesystems that reject
            // cross-inode rename (shouldn't apply inside filesDir, but
            // defensive — keeps us from leaving a stale .tmp behind).
            target.writeText(text)
            tmp.delete()
        }
    }

    /**
     * [T-android-soul-icon-sidecar] Write (or clear) the sidecar to match
     * [icon], and return the value that should go in the frontmatter.
     *
     * Falls back to storing the icon INLINE when the sidecar cannot be written.
     * That is deliberate: a disk error must cost the user a tidy file, never
     * their avatar. Returning the filename after a failed write would point the
     * frontmatter at a file that does not exist, and the next load would
     * resolve it to "" — silently losing the icon.
     */
    private fun persistIconSidecar(context: Context, icon: String): String {
        val sidecar = iconFileLocation(context)
        val png = SoulIcon.pngBytes(icon)
        if (png == null) {
            // Emoji, empty, or already a sidecar ref: no image bytes to keep.
            // Remove a stale sidecar so clearing the icon does not leave the
            // previous avatar's bytes orphaned on disk.
            if (!SoulIcon.isSidecarRef(icon)) runCatching { sidecar.delete() }
            return icon
        }
        return runCatching {
            sidecar.parentFile?.mkdirs()
            sidecar.writeBytes(png)
            SoulIcon.SIDECAR_NAME
        }.getOrElse {
            AppLogger.warning(TAG, "SOUL icon sidecar write failed (${it.message}) — storing inline")
            icon
        }
    }

    /**
     * Cached metadata for synchronous call sites that cannot re-read the
     * file every recomposition (chat bubble header in particular). Updated
     * by [refreshCache] and [save]. Default value is the same fallback
     * the Settings UI shows when the file is missing.
     */
    private val _cachedMetadata = MutableStateFlow(SoulMetadata.DEFAULT)
    val cachedMetadata: StateFlow<SoulMetadata> = _cachedMetadata.asStateFlow()

    /**
     * Re-read SOUL.md into [cachedMetadata]. Call once at app launch
     * (after [ensureExists]) and any time the file is rewritten outside
     * of [save] (currently only the Settings UI uses save()).
     */
    fun refreshCache(context: Context) {
        val parsed = load(context)
        _cachedMetadata.value = parsed?.metadata ?: SoulMetadata.DEFAULT
    }
}

/**
 * Composes the Layer-1 identity section of the agent system prompt.
 * Mirrors iOS `SystemPromptBuilder.identitySection()` (commit 74c0daf):
 * a fixed identity-sentence template owned by the app + an optional,
 * clearly-labeled Personality block from SOUL.md's body.
 *
 * Why template-based (not "let the user write the whole prompt"):
 *  - Users never see "You are <name>, a capable AI assistant ..." in the
 *    Personality editor — that internal scaffolding stays out of view
 *    so users can't accidentally delete or duplicate it.
 *  - The original carefully-tuned identity sentence is preserved
 *    byte-for-byte. Substituting only `{name}` keeps the surrounding
 *    model expectations (Android device, Linux sandbox via PRoot,
 *    aarch64) intact.
 *  - When the user hasn't authored a personality body, the full
 *    assembled prompt is byte-identical to the pre-SOUL prompt
 *    (modulo `{name}`) — no behavior regression for default users.
 */
object SystemPromptBuilder {

    private const val TAG = "Soul"

    /**
     * Patterns used by [scrubInjections] to drop prompt-injection lines
     * from the personality body at prompt-build time. Exposed so write
     * paths (minis-config `soul.body` setter) can reject the same set
     * of patterns rather than silently scrubbing — see iOS parity:
     * the agent should see a clear error, not a silent edit.
     */
    /**
     * [YF-personas] The scrubber's pattern set now lives in the pure
     * [SoulPromptRenderer] (so the verification harness drives the real rules).
     * Kept here because the `minis-config` writer references it through this
     * object's public surface.
     */
    val INJECTION_PATTERNS: List<Regex> get() = SoulPromptRenderer.INJECTION_PATTERNS

    /** `true` iff [s] contains a known prompt-injection pattern. */
    fun containsInjectionPattern(s: String): Boolean = SoulPromptRenderer.containsInjectionPattern(s)

    /**
     * Render contract note: the wording lives in [SoulPromptRenderer.IDENTITY_TEMPLATE]
     * now (pure, harness-testable). Every Android chat still hits that line via
     * [identitySection] below.
     */
    /**
     * Render the identity sentence (template + name) and optionally
     * append the user-authored personality body from SOUL.md.
     *
     * Two distinct trailing-whitespace contracts so the next concatenated
     * sentence in [com.openminis.app.ui.chat.ChatViewModel.buildSystemPrompt]
     * glues correctly:
     *   - No personality body → identity sentence with its original
     *     single trailing space (byte-identical to the pre-SOUL prompt).
     *   - With personality body → identity sentence + blank line +
     *     "Personality:" block + blank line, so the runtime-guidance
     *     sentence starts a fresh paragraph.
     *
     * Returned format (when SOUL body is present):
     *
     *     You are <name>, a capable AI assistant running on an Android device …
     *
     *     Personality (from SOUL.md — your character and voice; defer to
     *     the user's latest message when it conflicts with anything here):
     *     <body>
     *
     * We never substitute a default body into the prompt — the identity
     * sentence alone is the safe fallback when SOUL.md is missing or
     * empty, matching pre-SOUL behavior.
     */
    /**
     * [YF-personas] One-slot memo for the rendered identity section.
     *
     * The section is a pure function of (active persona, SOUL.md), so it is keyed
     * on [PersonaStore.promptVersion] instead of being rebuilt per request. A
     * switch or a save bumps that counter and invalidates this slot exactly once.
     * Deliberately NOT a timestamp: anything time-shaped in the prompt head
     * defeats provider-side prefix caching, which is why upstream keeps the clock
     * in the trailing "Runtime context" suffix.
     */
    private data class IdentityCache(val version: Long, val text: String)

    private val baseCache = java.util.concurrent.atomic.AtomicReference<IdentityCache?>(null)

    /** Force the next identity render to re-read the persona base. */
    fun invalidateIdentityCache() {
        baseCache.set(null)
    }

    /** Memoised Layer-1 BASE (identity template + SOUL body), keyed on persona version. */
    private fun baseIdentitySection(context: Context): String {
        val version = PersonaStore.promptVersion()
        baseCache.get()?.let { if (it.version == version) return it.text }
        val rendered = SoulPromptRenderer.identitySection(SoulStore.load(context))
        baseCache.set(IdentityCache(version, rendered))
        return rendered
    }

    /**
     * Full Layer-1 identity: the persona base plus the declarative prompt
     * fragments of the plugins ENABLED FOR [sessionId]. With no plugin enabled
     * for the session this is byte-identical to the persona-only base.
     *
     * [YF-session-plugins] The plugin composition is deliberately NOT inside the
     * persona cache: a per-session plugin toggle must take effect on the very
     * next turn WITHOUT bumping the persona version, so only the (persona+SOUL)
     * base is memoised and the fragment layer is recomputed each build (a
     * handful of tiny meta.json reads, and none at all when no plugin is
     * installed or every plugin is disabled for the session).
     */
    fun identitySection(context: Context, sessionId: String? = null): String {
        val base = baseIdentitySection(context)
        val fragments = com.openminis.app.skills.PluginStore.promptFragmentsForSession(context, sessionId)
        return com.openminis.app.agent.PluginPromptRenderer.compose(fragments, base)
    }

    /** Compat entry point (no session ⇒ every installed plugin's fragment). */
    fun buildIdentitySection(context: Context): String = identitySection(context, null)

    /** Scrub contract note: the rule lives in [SoulPromptRenderer.scrubInjections]. */
}
