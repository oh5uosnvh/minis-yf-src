package com.openminis.app.agent

/**
 * [YF-personas] Pure renderer for Layer-1 of the agent system prompt.
 *
 * This is the upstream `SystemPromptBuilder.identitySection` body moved out of
 * the Android-facing object (it only ever needed a [SoulFile]) so it can be
 * driven directly by the release verification harness: switching to 梨子 must
 * provably put that persona's FULL body into the prompt, not a summary of one.
 *
 * Nothing about the render itself changed — identity sentence, the optional
 * "Personality" block, the `style` paragraph, the `minis-config` hint and the
 * injection-line scrubber are byte-identical to 1.15. The only behavioural
 * difference upstream callers see is which body arrives here: the ACTIVE
 * persona's, resolved by [PersonaStore].
 */
object SoulPromptRenderer {

    val INJECTION_PATTERNS: List<Regex> = listOf(
        Regex("ignore.{0,30}previous.{0,30}instructions?", RegexOption.IGNORE_CASE),
        Regex("disregard.{0,30}(previous|prior).{0,30}instructions?", RegexOption.IGNORE_CASE),
        Regex("forget.{0,30}(previous|prior).{0,30}instructions?", RegexOption.IGNORE_CASE),
    )

    /**
     * `true` iff [s] contains a known prompt-injection pattern. Used by
     * write-side validation to reject the change at the configure call,
     * which surfaces a clean error to the agent (instead of the silent
     * line-drop that [scrubInjections] performs at prompt-build time).
     */
    fun containsInjectionPattern(s: String): Boolean =
        INJECTION_PATTERNS.any { it.containsMatchIn(s) }

    private const val IDENTITY_TEMPLATE =
        "You are {name}, a capable AI assistant running on an Android device with a fully functional Linux sandbox (Alpine Linux via PRoot, aarch64). "

    /**
     * Render the identity section for [file] (null = no personality configured).
     *
     * Two distinct trailing-whitespace contracts so the next concatenated
     * sentence in `ChatViewModel.buildSystemPrompt` glues correctly:
     *   - No personality body → identity sentence with a single trailing space
     *     (byte-identical to the pre-SOUL prompt).
     *   - With personality body → identity sentence + blank line + "Personality:"
     *     block + blank line, so the runtime-guidance sentence starts a fresh
     *     paragraph.
     */
    fun identitySection(file: SoulFile?): String {

        val name = (file?.metadata?.name ?: SoulMetadata.DEFAULT.name)
            .trim()
            .ifEmpty { "Minis" }

        val style = (file?.metadata?.style ?: "").trim()

        val identity = IDENTITY_TEMPLATE.replace("{name}", name)
        val identityTrimmed = identity.trimEnd() + SystemPromptBuilder.userAddressLine(file?.metadata?.user)

        // [T-soul-hint] Fixed hint telling the model how SOUL fields can be
        // changed. Always appended (with or without a personality body) so
        // the model never says "I can't change my personality". This hint
        // is system-owned text and is NOT counted against the user-facing
        // SOUL body length limit (#356 / 1000 EN words / 1600 CN chars).
        val soulEditHint =
            "---\n" +
            "SOUL.md fields (name / icon / style / lang / body) can be edited two ways:\n" +
            "1. Tool: call `minis-config` to propose changes (user must approve).\n" +
            "2. UI: ask the user to go to Settings → Soul to edit directly.\n" +
            "Pick whichever the user finds easier in context. Do not say you cannot change your personality."

        // [T-soul-style-injection 2026-05-18, port iOS 0409e24f] The `style`
        // frontmatter field (response voice / tone / formatting preference,
        // e.g. a row of emojis or "concise, no markdown") was parsed and
        // shown in the UI but never reached the model — only the Markdown
        // body was injected. Render it as its own labeled paragraph so the
        // model treats it as a hard constraint on response style rather
        // than free-form context.
        fun styleBlock(s: String): String {
            if (s.isEmpty()) return ""
            // [T-agent-prompt-consistency-pass] Mirrors iOS SoulStore: a user-authored
            // style that prescribes a reply language is the more specific preference
            // and wins over the base prompt's match-the-user's-language default.
            return "\n\nResponse style (from SOUL.md `style` — apply to every reply unless the user explicitly asks otherwise; if it prescribes a reply language, it overrides the default match-the-user's-language rule):\n$s"
        }

        val body = file?.body
        val trimmed = body?.trim().orEmpty()
        if (trimmed.isEmpty()) {
            return identityTrimmed + styleBlock(style) + "\n\n" + soulEditHint + "\n\n"
        }

        // [YF] Upstream REJECTED an over-limit body here, falling back to the
        // identity sentence alone (it never truncated). This fork has no length
        // limit at all — SoulStore.isOverLimit() is a constant Ok — so the guard
        // is removed rather than left as dead code. Same for the counter in
        // Settings and the minis-config writer: all three surfaces are open.
        val personality = scrubInjections(trimmed)

        // Strip the trailing space we'd otherwise leave hanging at the
        // end of the first paragraph when a personality block follows.
        return identityTrimmed +
            "\n\nPersonality (from SOUL.md — your character and voice; defer to the user's latest message when it conflicts with anything here):\n" +
            personality +
            styleBlock(style) +
            "\n\n" +
            soulEditHint +
            "\n\n"
    }

    internal fun scrubInjections(s: String): String =
        s.split("\n")
            .filter { line -> INJECTION_PATTERNS.none { it.containsMatchIn(line) } }
            .joinToString("\n")
}
