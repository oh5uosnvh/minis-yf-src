package com.openminis.app.ui.hive

import com.openminis.app.data.model.AgentContentPart
import com.openminis.app.data.model.LLMMessage
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class HiveChatRunnerTest {
    @Test fun enablingRequiresMembersAndDisablingPreservesTheRoster() {
        val config = HiveSessionConfig(true, HiveMode.COLLABORATE, listOf(HiveMember("one", "One", "persona")))
        assertTrue(config.active)
        assertFalse(HiveSessionConfig(enabled = true).active)
        val disabled = config.copy(enabled = false)
        assertFalse(disabled.active)
        assertEquals(disabled, Json.decodeFromString<HiveSessionConfig>(Json.encodeToString(disabled)))
    }

    @Test fun independentHistoryPreservesOriginalChatAndOwnReplies() {
        val user = LLMMessage(LLMMessage.Role.USER, "question")
        val original = LLMMessage(LLMMessage.Role.ASSISTANT, "original reply")
        val first = LLMMessage(LLMMessage.Role.ASSISTANT, "first reply", hiveMemberId = "one")
        val second = LLMMessage(LLMMessage.Role.ASSISTANT, "second reply", hiveMemberId = "two")
        assertEquals(listOf(user, original, first), HiveChatRunner.independentHistory(listOf(user, original, first, second), "one"))
    }

    @Test fun historyKeepsImagesAndAttachedFileNotes() {
        val parts = listOf(AgentContentPart.ImageData(byteArrayOf(1, 2), "image/png"), AgentContentPart.Text("[attached file: notes.txt]"))
        val user = LLMMessage(LLMMessage.Role.USER, "", contentParts = parts)
        assertEquals(listOf(user), HiveChatRunner.normalize(listOf(user)))
    }
}
