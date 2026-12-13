package com.openminis.app.yf

import com.openminis.app.ui.settings.builtInUserAgents
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BuiltInUserAgentsTest {
    @Test fun presetsHaveUniqueLabelsAndPrintableHttpValues() {
        val labels = builtInUserAgents.map { it.name }
        val values = builtInUserAgents.map { it.value }
        assertEquals(labels.size, labels.distinct().size)
        assertEquals(values.size, values.distinct().size)
        assertTrue(values.all { it.isNotBlank() && it == it.trim() && it.all { c -> c in ' '..'~' } })
        for (tool in listOf("Claude Code", "OpenAI Codex CLI", "Gemini CLI", "OpenCode",
            "Aider", "Cursor", "Continue", "Cline", "Chrome", "Firefox")) {
            assertTrue(tool, labels.any { it.startsWith(tool) })
        }
    }
}
