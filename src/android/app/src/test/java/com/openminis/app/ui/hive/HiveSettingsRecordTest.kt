package com.openminis.app.ui.hive

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import org.junit.Assert.*
import org.junit.Test

class HiveSettingsRecordTest {
    @Test fun disabledRosterRoundTripsWithLegacyAndReplacedSeats() {
        val config = HiveSessionConfig(false, HiveMode.COMMANDER, listOf(
            HiveMember("new-model", "Worker", "persona-2", seatId = "original-seat"),
            HiveMember("other-model", "Reviewer"),
        ), commanderSeatId = "other-model")
        val restored = HiveSettingsRecord.decode(Json.parseToJsonElement(HiveSettingsRecord.encode(config).toString()))
        assertEquals(config, restored)
        assertEquals("other-model", restored.commanderMember()?.seatId)
        assertEquals(listOf("original-seat"), restored.workerMembers().map { it.seatId })
        assertEquals("original-seat", restored.copy(commanderSeatId = null).commanderMember()?.seatId)
        assertFalse(restored.active)
        assertTrue(restored.copy(enabled = true).active)
    }

    @Test fun malformedAndDuplicateSeatsDoNotRestore() {
        val modelA = HiveMember("a", "A", seatId = "duplicate")
        val modelB = HiveMember("b", "B", seatId = "duplicate")
        val invalid = HiveSettingsRecord.encode(HiveSessionConfig(members = listOf(modelA, modelB)))
        assertThrows(IllegalArgumentException::class.java) { HiveSettingsRecord.decode(invalid) }
        assertThrows(IllegalArgumentException::class.java) { HiveSettingsRecord.decode(JsonNull) }
    }
}
