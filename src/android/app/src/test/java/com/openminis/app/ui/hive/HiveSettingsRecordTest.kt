package com.openminis.app.ui.hive

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class HiveSettingsRecordTest {
    @Test fun disabledRosterRoundTripsWithLegacyAndReplacedSeats() {
        val config = HiveSessionConfig(false, HiveMode.INDEPENDENT, listOf(
            HiveMember("new-model", "One", "persona-2", seatId = "original-seat"),
            HiveMember("other-model", "Two"),
        ))
        val restored = HiveSettingsRecord.decode(Json.parseToJsonElement(HiveSettingsRecord.encode(config).toString()))
        assertEquals(config, restored)
        assertFalse(restored.active)
        assertTrue(restored.copy(enabled = true).active)
    }

    @Test fun legacyCommanderSettingsPreserveRosterAndDropObsoleteRole() {
        val old = """{
            "enabled": true,
            "mode": "COMMANDER",
            "commanderSeatId": "other-model",
            "members": [
                {"entryId":"new-model","label":"One","seatId":"original-seat","personaId":"persona-2"},
                {"entryId":"other-model","label":"Two"}
            ]
        }""".trimIndent()
        val expected = HiveSessionConfig(true, HiveMode.COLLABORATE, listOf(
            HiveMember("new-model", "One", "persona-2", seatId = "original-seat"),
            HiveMember("other-model", "Two"),
        ))
        // SharedPreferences uses the generated config serializer directly.
        assertEquals(expected, Json { ignoreUnknownKeys = true }.decodeFromString<HiveSessionConfig>(old))
        // Backup import uses the envelope's hive settings record.
        val restored = HiveSettingsRecord.decode(Json.parseToJsonElement(old))
        assertEquals(expected, restored)
        assertTrue(restored.active)
        val rewritten = HiveSettingsRecord.encode(restored).jsonObject
        assertFalse(rewritten.containsKey("commanderSeatId"))
        assertFalse(rewritten.toString().contains("COMMANDER"))
        assertEquals(expected, HiveSettingsRecord.decode(rewritten))
    }

    @Test fun malformedAndDuplicateSeatsDoNotRestore() {
        val modelA = HiveMember("a", "A", seatId = "duplicate")
        val modelB = HiveMember("b", "B", seatId = "duplicate")
        val invalid = HiveSettingsRecord.encode(HiveSessionConfig(members = listOf(modelA, modelB)))
        assertThrows(IllegalArgumentException::class.java) { HiveSettingsRecord.decode(invalid) }
        assertThrows(IllegalArgumentException::class.java) { HiveSettingsRecord.decode(JsonNull) }
    }
}
