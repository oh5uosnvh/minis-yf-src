package com.openminis.app.skills

/** Manual slash commands: never allow a generated skill to launch an ordinary tool-enabled turn. */
internal sealed interface AgentSkillCommand {
    data class Use(val name: String, val task: String) : AgentSkillCommand
    data class Draft(val source: String) : AgentSkillCommand
    data class Search(val query: String) : AgentSkillCommand
    data class Feedback(val feedback: AgentSkillFeedbackText) : AgentSkillCommand
    data object Invalid : AgentSkillCommand

    companion object {
        fun parse(text: String): AgentSkillCommand? {
            val input = text.trim()
            val command = input.takeWhile { !it.isWhitespace() }
            val tail = input.drop(command.length).trim()
            return when (command) {
                "/agent-skill" -> {
                    val name = tail.substringBefore('|').trim()
                    val task = tail.substringAfter('|', "").trim()
                    if (name.isBlank() || name.length > 80 || task.isBlank() || task.length > 8_000) Invalid else Use(name, task)
                }
                "/agent-skill-draft" -> if (tail.length !in 40..8_000) Invalid else Draft(tail)
                "/agent-skills" -> Search(tail.take(100))
                "/agent-skill-feedback" -> {
                    val kind = when (tail.substringBefore('|').trim().lowercase()) {
                        "correction" -> AgentSkillSignal.CORRECTION
                        "success" -> AgentSkillSignal.SUCCESS
                        else -> null
                    }
                    kind?.let { AgentSkillFeedbackText.from(it, tail.substringAfter('|', "")) }
                        ?.let { Feedback(it) } ?: Invalid
                }
                else -> null
            }
        }
    }
}
