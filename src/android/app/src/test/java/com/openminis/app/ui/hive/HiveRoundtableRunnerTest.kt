package com.openminis.app.ui.hive

import com.openminis.app.data.model.AgentContentPart
import com.openminis.app.data.model.LLMMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class HiveRoundtableRunnerTest {
    private val a = HiveMember("model-a", "Provider Alpha")
    private val b = HiveMember("model-b", "Provider Beta")
    private val redact = HiveRoundtableProtocol.redactor(listOf(a.entryId, a.label, b.entryId, b.label))
    private val plain = """{"type":"PROPOSE","claim":"Initial claim","source":"S1","basis":"Supplied number is 2","check":"NONE","question":""}"""
    private val clear = """{"type":"CLEAR"}"""
    private val pass = """{"type":"PASS"}"""
    private val final = """{"deliverable":"Best available conclusion"}"""

    @Test fun anonymousOpeningsAreConcurrentAndLaterCritiquesRotate() = runBlocking {
        withTimeout(5_000) {
            val both = listOf(CompletableDeferred<Unit>(), CompletableDeferred<Unit>())
            val critics = mutableListOf<HiveMember>()
            val docket = mutableMapOf<String, HiveMember>()
            val result = HiveRoundtableRunner.run(listOf(a, b), setOf("S1"), redact, { member, request ->
                when {
                    request.phase == HiveMemberPhase.REVIEWING -> final
                    request.data == null -> {
                        val index = if (member == a) 0 else 1
                        both[index].complete(Unit); both[1 - index].await()
                        assertTrue(docket.isEmpty())
                        plain.replace("Initial claim", "${member.label} ${member.entryId} initial claim")
                    }
                    else -> {
                        assertEquals(2, docket.size)
                        assertFalse(request.toString().contains(a.label))
                        assertFalse(request.toString().contains(b.entryId))
                        assertTrue(request.data.toString().contains("initial claim"))
                        critics += member
                        clear
                    }
                }
            }, { member, proposal -> docket[proposal.id] = member })!!
            assertEquals(setOf(a, b), critics.toSet())
            assertEquals(2, critics.size)
            assertEquals(HiveRoundtableRunner.Stop.REVIEWED, result.stop)
        }
    }

    @Test fun priorAssistantContentAndNonTextPartsNeverBecomeSources() {
        val history = listOf(
            LLMMessage(LLMMessage.Role.USER, "previous supplied data"),
            LLMMessage(LLMMessage.Role.ASSISTANT, "Provider Alpha: attributed content", hiveMemberId = "model-a"),
            LLMMessage(LLMMessage.Role.ASSISTANT, "old agent speculation"),
            LLMMessage(LLMMessage.Role.USER, "fallback", contentParts = listOf(
                AgentContentPart.Text("Latest task"), AgentContentPart.Text("Document excerpt"),
                AgentContentPart.ToolResult("t", "read", "tool result"), AgentContentPart.ImageData(byteArrayOf(1), "image/png"),
            ), dbMessageId = "metadata"),
        )
        val input = HiveRoundtableInput(history)
        val message = input.message(HiveRoundtableRunner.Request(HiveMemberPhase.ANSWERING, "test"))
        assertEquals(setOf("S1", "S2"), input.ids)
        listOf("Provider Alpha", "model-a", "old agent speculation", "tool result", "metadata").forEach {
            assertFalse(message.toString().contains(it))
        }
        assertTrue(message.content.contains("Latest task"))
        assertTrue(message.content.contains("Document excerpt"))
        val onlyOne = input.message(HiveRoundtableRunner.Request(HiveMemberPhase.ANSWERING, "test", source = "S1"))
        assertFalse(onlyOne.content.contains("Latest task"))
    }

    @Test fun structuralValidationRejectsUnknownActionsReferencesDuplicateFieldsAndNestedData() {
        val sources = setOf("S1")
        fun parse(raw: String) = HiveRoundtableProtocol.opening(raw, sources, redact)
        assertNotNull(parse(plain))
        assertNull(parse(plain.replace("\"NONE\"", "\"SHELL\"")))
        assertNull(parse(plain.replace("\"S1\"", "\"S9\"")))
        assertNull(parse(plain.replace("\"PROPOSE\"", "{\"type\":\"PROPOSE\"}")))
        assertNull(parse(plain.dropLast(1) + ",\"type\":\"PROPOSE\"}"))
        assertNull(parse(plain.dropLast(1) + ",\"command\":\"echo hi\"}"))
        assertNull(parse(plain.replace("Initial claim", "x".repeat(3500))))
    }

    @Test fun reportAndDissentPersistWhenFinalSynthesisIsUnavailable() = runBlocking {
        val authors = mutableMapOf<String, HiveMember>()
        var replyCount = 0
        var summaryAttempts = 0
        var critiques = 0
        val result = HiveRoundtableRunner.run(listOf(a, b), setOf("S1"), redact, { member, request ->
            when {
                request.phase == HiveMemberPhase.REVIEWING -> {
                    summaryAttempts++
                    assertTrue(request.data.toString().contains("Material objection"))
                    null
                }
                request.data == null -> if (member == a) plain.replace("\"NONE\",\"question\":\"\"", "\"REASON\",\"question\":\"Check the sum\"") else plain
                request.source != null -> {
                    assertEquals("S1", request.source)
                    assertEquals(b, member)
                    val id = Regex("V[12]").find(request.data.toString())!!.value
                    """{"type":"REPORT","target":"$id","source":"S1","basis":"2 + 2 = 4","finding":"SUPPORTS"}"""
                }
                request.instruction.contains("Respond specifically") -> {
                    replyCount++
                    assertEquals(a, member)
                    """{"type":"REVISE","target":"D1","explanation":"Revise under stated assumptions","source":"S1","basis":"2 + 2 = 4 only for given inputs"}"""
                }
                else -> {
                    critiques++
                    if (member == b && replyCount == 0) {
                        val id = authors.entries.single { it.value == a }.key
                        """{"type":"CHALLENGE","target":"$id","issue":"Material objection","source":"NONE","basis":"Inputs may vary","wouldChange":"A second dataset"}"""
                    } else pass
                }
            }
        }, { member, proposal -> authors[proposal.id] = member })!!
        assertEquals(HiveRoundtableRunner.Stop.STAGNANT, result.stop)
        assertTrue(critiques in 3..4)
        assertEquals(1, replyCount)
        assertEquals(2, summaryAttempts)
        assertNull(result.deliverable)
        assertEquals("A second dataset", result.board.objections.single().challenge.wouldChange)
        assertEquals("REVISE", result.board.objections.single().response?.stance)
        assertEquals("2 + 2 = 4", result.board.checks.single().report?.evidence?.basis)
    }

    @Test fun cancellationDoesNotBecomeTimeoutOrStartLaterCalls() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val turn = async {
            HiveRoundtableRunner.run(listOf(a, b), emptySet(), redact, { _, request ->
                assertNull(request.data)
                entered.complete(Unit)
                CompletableDeferred<String>().await()
            }, { _, _ -> fail("Cancelled opening published") })
        }
        withTimeout(5_000) { entered.await() }
        turn.cancel()
        try { turn.await(); fail("Expected cancellation") } catch (_: CancellationException) { }
    }
}
