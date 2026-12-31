package com.openminis.app.ui.hive

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class HiveProtocolTest {
    private val first = HiveMember("entry-1", "One")
    private val second = HiveMember("entry-2", "Two")
    private val room = HiveRoom("Room", "Review notes", HiveMode.INDEPENDENT, listOf(first, second))

    @Test fun directedMessagesDoNotLeakToAnotherMember() {
        val messages = listOf(HivePost(null, "Public"), HivePost(null, "Private", recipients = listOf(first.entryId)))
        assertEquals(listOf(first), HiveProtocol.recipients(room, first.entryId))
        assertEquals(room.members, HiveProtocol.recipients(room, null))
        assertTrue(HiveProtocol.transcript(messages, first, false).contains("Private"))
        assertFalse(HiveProtocol.transcript(messages, second, false).contains("Private"))
    }

    @Test fun independentModeHidesOtherSeatsReplies() {
        val messages = listOf(HivePost(first.entryId, "One's result"), HivePost(second.entryId, "Two's result"))
        assertFalse(HiveProtocol.transcript(messages, first, true).contains("Two's result"))
        assertTrue(HiveProtocol.transcript(messages, first, false).contains("Two's result"))
    }

    @Test fun restoresRoomWithAttachmentsAndInterruption() {
        val image = HiveAttachment("截图.jpg", "image/jpeg", 256)
        val snapshot = room.copy(icon = image, interrupted = true, posts = listOf(HivePost(null, "", listOf(image))))
        assertEquals(snapshot, Json.decodeFromString<HiveRoom>(Json.encodeToString(snapshot)))
    }

    @Test fun legacyCommanderRoomLoadsAsCollaborateWithoutLosingHistoryOrMembers() {
        val legacy = """{"title":"Commander room","objective":"Delegate and review","mode":"COMMANDER","members":[{"entryId":"entry-1","label":"One","personaId":"reviewer","seatId":"seat-a"},{"entryId":"entry-2","label":"Two","seatId":"seat-b"}],"posts":[{"author":"entry-1","body":"prior answer"}],"id":"room-id","interrupted":true}"""
        val restored = Json.decodeFromString<HiveRoom>(legacy)
        assertEquals(HiveMode.COLLABORATE, restored.mode); assertEquals(listOf("seat-a", "seat-b"), restored.members.map { it.seatId })
        assertEquals("reviewer", restored.members.first().personaId); assertEquals("prior answer", restored.posts.single().body)
        assertEquals("room-id", restored.id); assertTrue(restored.interrupted)
        val persisted=Json.encodeToString(restored); assertFalse(persisted.contains("COMMANDER")); assertEquals(restored,Json.decodeFromString<HiveRoom>(persisted))
    }

    @Test fun filenameAndImageSignatureValidation() {
        assertEquals("截图.jpg", HiveProtocol.safeName("../../.截<图>.jpg"))
        assertEquals("attachment", HiveProtocol.safeName("../.."))
        assertNull(HiveProtocol.imageMime("test.png".encodeToByteArray()))
        assertEquals("image/gif", HiveProtocol.imageMime("GIF89a".encodeToByteArray()))
        assertEquals("image/webp", HiveProtocol.imageMime("RIFF1234WEBP".encodeToByteArray()))
    }
}
