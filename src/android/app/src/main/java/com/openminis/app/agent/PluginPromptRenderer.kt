package com.openminis.app.agent

/**
 * [YF-plugin-market] Applies a Cordis plugin's DECLARATIVE prompt additions.
 *
 * A Cordis/DSH plugin describes what it wants the model to hear in
 * `cordis.patch.yml`:
 *
 *   - `personaPrefix`  text that goes BEFORE the personality body (a stance,
 *                      a mode preamble, a policy)
 *   - `personaSuffix`  text that goes AFTER it (closing rules)
 *   - `postPrompt`     text appended at the very end (usually examples /
 *                      formatting mandates)
 *
 * That subset needs no JavaScript, so this fork can honour it exactly — and
 * does, at prompt-build time, from `plugins/<id>/meta.json`. Everything that
 * needed a Node host is reported as unsupported on the plugin page instead of
 * being faked here.
 *
 * Pure: takes already-parsed fragments plus the rendered personality section and
 * returns the composed string, so the release harness can prove that a plugin's
 * prefix really reaches the prompt.
 */
object PluginPromptRenderer {

    data class Fragment(
        val pluginId: String,
        val personaPrefix: String = "",
        val personaSuffix: String = "",
        val postPrompt: String = "",
    )

    private const val PREFIX_HEADER =
        "Plugin persona prefix (installed declaratively; no JS host in this build):\n"

    private const val SUFFIX_HEADER =
        "Plugin additions (installed declaratively; no JS host in this build):\n"

    /** True when at least one fragment carries text. */
    fun hasContent(fragments: List<Fragment>): Boolean =
        fragments.any { it.personaPrefix.isNotBlank() || it.personaSuffix.isNotBlank() || it.postPrompt.isNotBlank() }

    /**
     * Prefix block + [body] + suffix/postPrompt block. With no fragments this
     * returns [body] unchanged, so a build with no plugins produces a prompt
     * byte-identical to the persona-only one.
     */
    fun compose(fragments: List<Fragment>, body: String): String {
        if (!hasContent(fragments)) return body
        val prefix = fragments.mapNotNull { it.personaPrefix.takeIf(String::isNotBlank) }
            .joinToString("\n\n")
        val suffix = buildList {
            fragments.forEach {
                if (it.personaSuffix.isNotBlank()) add(it.personaSuffix)
                if (it.postPrompt.isNotBlank()) add(it.postPrompt)
            }
        }.joinToString("\n\n")

        val sb = StringBuilder()
        if (prefix.isNotBlank()) sb.append(PREFIX_HEADER).append(prefix).append("\n\n")
        sb.append(body)
        if (suffix.isNotBlank()) {
            if (!sb.endsWith("\n\n")) sb.append('\n')
            sb.append(SUFFIX_HEADER).append(suffix).append("\n\n")
        }
        return sb.toString()
    }
}
