package com.openminis.app.ui.hive

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class HiveMemberActivityTest {
    @Test fun replacingModelKeepsPersonaAndSeatHistory() {
        val previous = HiveMember("old-model", "Old", "reviewer")
        val other = HiveMember("busy-model", "Other")
        val roster = listOf(previous, other)
        val changed = replaceHiveModel(roster, previous.seatId, "new-model", "New")
        assertEquals(previous.copy(entryId = "new-model", label = "New"), changed.first())
        assertEquals("old-model", changed.first().seatId)
        assertEquals(changed, Json.decodeFromString<List<HiveMember>>(Json.encodeToString(changed)))
        assertEquals(roster, replaceHiveModel(roster, previous.seatId, other.entryId, "Duplicate"))
        val legacy = Json.decodeFromString<HiveMember>("""{"entryId":"old-model","label":"Old","personaId":"reviewer"}""")
        assertEquals(previous, legacy)
    }
}
