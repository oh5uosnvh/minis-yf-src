package com.openminis.app.ui.hive

import java.io.File
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class DshRoomProjectionTest {
    private fun records(vararg body: String): List<JsonObject> = body.mapIndexed { i, json ->
        val clock = i + 1
        Json.parseToJsonElement("""{"id":"r$clock","at":[$clock,"a"],"time":$clock,"by":"a",$json}""").jsonObject
    }

    @Test fun doneBeatsLongerOpenBranchAndRetainsOtherFinishes() {
        val items = records(
            """"add":{"id":"task"}""",
            """"on":"r1","change":{"state":"doing","who":"worker"}""",
            """"on":"r2","change":{"step":2}""",
            """"on":"r3","change":{"step":3}""",
            """"on":"r1","change":{"state":"done","result":"winner"}""",
            """"on":"r1","change":{"state":"done","result":"alternative"}""",
        )
        val projection = DshRoomProjection.derive(items)
        val task = projection.activeTasks.single()
        assertEquals(JsonPrimitive("r5"), task["rev"])
        assertEquals(JsonPrimitive("alternative"), task.getValue("others").jsonArray.single().jsonObject["result"])
        assertEquals(projection, DshRoomProjection.derive(items.reversed() + items.first()))
    }

    @Test fun archivedDependencyAndSeatTombstoneAreStable() {
        val items = records(
            """"seat":{"id":"lead","label":"Lead"}""",
            """"seatRebind":{"seat":"lead","name":"New name"}""",
            """"seatRemove":{"seat":"lead"}""",
            """"add":{"id":"dependency"}""",
            """"on":"r4","change":{"state":"done"}""",
            """"boardCleared":{"ids":["dependency"]}""",
            """"add":{"id":"next","needs":["dependency"]}""",
            """"paused":true""",
            """"paused":false""",
        )
        val room = DshRoomProjection.derive(items.reversed())
        assertTrue(room.seats.isEmpty())
        assertFalse(room.paused)
        assertEquals(2, room.allTasks.size)
        assertEquals(listOf("next"), room.readyTaskIds)
        assertEquals(listOf("next"), room.activeTasks.map { it.getValue("id").jsonPrimitive.content })
    }

    @Test fun duplicateEventIdWithDifferentContentIsRejected() {
        val first = records(""""paused":true""").single()
        val collision = records(""""paused":false""").single()
        assertThrows(IllegalArgumentException::class.java) { DshRoomProjection.derive(listOf(first, collision)) }
    }

    @Test fun upstreamRoomRecordingsConvergeInAnyArrivalOrder() {
        val file = System.getenv("DSH_ROOM_FIXTURE")
        org.junit.Assume.assumeTrue("Set DSH_ROOM_FIXTURE to run the pinned upstream recordings", !file.isNullOrBlank())
        val cases = Json.parseToJsonElement(File(requireNotNull(file)).readText()).jsonArray
        assertEquals(24, cases.size)
        for (case in cases.map { it.jsonObject }) {
            val source = case.getValue("records").jsonArray.map { it.jsonObject }
            val actual = DshRoomProjection.derive(source)
            val label = case.getValue("title").jsonPrimitive.content
            assertEquals(label, case.getValue("title"), actual.about?.get("title"))
            assertEquals(label, case.getValue("paused").jsonPrimitive.boolean, actual.paused)
            assertEquals(label, case.getValue("seats").jsonArray, JsonArray(actual.seats))
            assertEquals(label, case.getValue("order").jsonArray, JsonArray(actual.order.map(::JsonPrimitive)))
            val expected = case.getValue("board").jsonArray.map { it.jsonObject }
            assertEquals(label, expected.size, actual.activeTasks.size)
            expected.zip(actual.activeTasks).forEach { (expectedTask, actualTask) ->
                val normalized = JsonObject(expectedTask.keys.associateWith { key ->
                    actualTask[key] ?: if (key == "options") JsonArray(emptyList()) else JsonNull
                })
                assertEquals("$label ${expectedTask["id"]}", expectedTask, normalized)
            }
            assertEquals(label, actual, DshRoomProjection.derive(source.reversed()))
        }
    }
}
