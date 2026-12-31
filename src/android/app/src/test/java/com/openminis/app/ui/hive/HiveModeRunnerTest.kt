package com.openminis.app.ui.hive

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class HiveModeRunnerTest {
    private val a = HiveMember("a", "Lead")
    private val b = HiveMember("b", "Member B")
    private val c = HiveMember("c", "Member C")
    private fun config(mode: HiveMode, vararg members: HiveMember) = HiveSessionConfig(true, mode, members.toList())
    private fun plan(count: Int): String = (1..count).joinToString(",", "[", "]") { """{"slot":$it,"task":"part-$it"}""" }

    @Test fun independentCallsRunInParallelAndReviewOnlyAfterBothReplies() = runBlocking {
        withTimeout(5_000) {
            val startedA = CompletableDeferred<Unit>()
            val startedB = CompletableDeferred<Unit>()
            val published = mutableListOf<String>()
            val result = HiveModeRunner.run(config(HiveMode.INDEPENDENT, a, b), { seat, phase, prompt ->
                when (phase) {
                    HiveMemberPhase.ANSWERING -> {
                        assertFalse(prompt.contains("reply-a") || prompt.contains("reply-b"))
                        if (seat == a) { startedA.complete(Unit); startedB.await() } else { startedB.complete(Unit); startedA.await() }
                        "reply-${seat.entryId}"
                    }
                    HiveMemberPhase.REVIEWING -> {
                        assertEquals(a, seat)
                        assertTrue(prompt.contains("reply-a") && prompt.contains("reply-b"))
                        assertEquals(setOf("reply-a", "reply-b"), published.toSet())
                        "review"
                    }
                    else -> error("Unexpected phase: $phase")
                }
            }, { _, _, reply -> published += reply })
            assertEquals(HiveModeRunner.Result(2, 0, true), result)
            assertEquals("review", published.last())
        }
    }

    @Test fun commanderDoesNotExecuteWorkerSeatsAndRequestsCorrectionForMissingWork() = runBlocking {
        val published = mutableListOf<Pair<String, String>>()
        val result = HiveModeRunner.run(config(HiveMode.COMMANDER, a, b, c), { seat, phase, prompt ->
            when (phase) {
                HiveMemberPhase.PLANNING -> { assertEquals(a, seat); plan(2) }
                HiveMemberPhase.ANSWERING -> {
                    assertNotEquals(a, seat)
                    if (seat == c) "part-2-result" else if (prompt.contains("bounded correction")) "recovered" else null
                }
                HiveMemberPhase.REVIEWING -> {
                    assertEquals(a, seat)
                    if (!prompt.contains("<worker_evidence>")) {
                        assertTrue(prompt.contains("No result"))
                        """{"accepted":false,"rework":[{"slot":1,"task":"deliver missing evidence"}]}"""
                    } else {
                        assertTrue(prompt.contains("recovered") && prompt.contains("part-2-result"))
                        "review"
                    }
                }
                else -> error("Unexpected phase: $phase")
            }
        }, { seat, _, reply -> published += seat.entryId to reply })
        assertEquals(HiveModeRunner.Result(2, 0, true), result)
        assertEquals(listOf("c" to "part-2-result", "b" to "recovered", "a" to "review"), published)
    }

    @Test fun badPlanAndUnavailableReviewFallThroughToNextSeat() = runBlocking {
        val plans = mutableListOf<String>()
        val reviews = mutableListOf<String>()
        val result = HiveModeRunner.run(config(HiveMode.COLLABORATE, a, b), { seat, phase, _ ->
            when (phase) {
                HiveMemberPhase.PLANNING -> { plans += seat.entryId; if (seat == a) "not a plan" else plan(2) }
                HiveMemberPhase.ANSWERING -> "answer"
                HiveMemberPhase.REVIEWING -> { reviews += seat.entryId; if (seat == b) null else "review" }
                else -> error("Unexpected phase: $phase")
            }
        }, { _, _, _ -> })
        assertEquals(listOf("a", "b"), plans)
        assertEquals(listOf("b", "a"), reviews)
        assertEquals(HiveModeRunner.Result(2, 0, true), result)
    }

    @Test fun cancellationDoesNotPublishOrStartReview() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val deferred = async {
            HiveModeRunner.run(config(HiveMode.INDEPENDENT, a, b), { _, phase, _ ->
                assertEquals(HiveMemberPhase.ANSWERING, phase)
                entered.complete(Unit)
                CompletableDeferred<String>().await()
            }, { _, _, _ -> error("Cancelled replies must not publish") })
        }
        withTimeout(5_000) { entered.await() }
        deferred.cancel()
        try { deferred.await(); fail("Expected cancellation") } catch (_: CancellationException) { }
    }

    @Test fun singleMemberDoesNotPlanOrReview() = runBlocking {
        val result = HiveModeRunner.run(config(HiveMode.COLLABORATE, a), { member, phase, _ ->
            assertEquals(a, member)
            assertEquals(HiveMemberPhase.ANSWERING, phase)
            "result"
        }, { _, phase, _ -> assertEquals(HiveMemberPhase.ANSWERING, phase) })
        assertEquals(HiveModeRunner.Result(1, 0, false), result)
    }

    @Test fun commanderRejectsLegacySingleSeatInsteadOfSilentlyChangingRole() = runBlocking {
        val result = HiveModeRunner.run(config(HiveMode.COMMANDER, a), { _, _, _ -> error("Must not ask a model") }, { _, _, _ -> })
        assertEquals(HiveModeRunner.Result(0, 0, false, HiveModeRunner.Failure.NO_WORKERS), result)
    }

    @Test fun commanderUsesConfiguredSeatAndGetsFinalSayAfterOneBoundedRework() = runBlocking {
        val commander = HiveMember("b-entry", "Commander", seatId = "b")
        val worker = HiveMember("a-entry", "Worker", seatId = "a")
        val config = HiveSessionConfig(true, HiveMode.COMMANDER, listOf(worker, commander), commanderSeatId = "b")
        val calls = mutableListOf<String>()
        val published = mutableListOf<Pair<String, String>>()
        val result = HiveModeRunner.run(config, { seat, phase, prompt ->
            calls += "${seat.seatId}:$phase"
            when (phase) {
                HiveMemberPhase.PLANNING -> { assertEquals("b", seat.seatId); plan(1) }
                HiveMemberPhase.ANSWERING -> {
                    assertEquals("a", seat.seatId)
                    if (prompt.contains("bounded correction")) "corrected evidence" else "first evidence"
                }
                HiveMemberPhase.REVIEWING -> {
                    assertEquals("b", seat.seatId)
                    if (!prompt.contains("<worker_evidence>")) """{"accepted":false,"rework":[{"slot":1,"task":"fix the missing caveat"}]}"""
                    else { assertTrue(prompt.contains("corrected evidence")); "Final user-facing answer" }
                }
                else -> error("Unexpected phase: $phase")
            }
        }, { seat, _, text -> published += seat.seatId to text })
        assertEquals(HiveModeRunner.Result(1, 0, true), result)
        assertEquals(2, calls.count { it == "a:ANSWERING" })
        assertEquals(listOf("a" to "first evidence", "a" to "corrected evidence", "b" to "Final user-facing answer"), published)
    }

    @Test fun commanderMissingWorkerStillReturnsExplicitFinalOrReportsFailure() = runBlocking {
        val config = config(HiveMode.COMMANDER, a, b)
        val result = HiveModeRunner.run(config, { seat, phase, _ ->
            when (phase) {
                HiveMemberPhase.PLANNING -> plan(1)
                HiveMemberPhase.ANSWERING -> null
                HiveMemberPhase.REVIEWING -> { assertEquals(a, seat); "Work could not be completed; the worker was unavailable." }
                else -> error("Unexpected phase: $phase")
            }
        }, { _, _, _ -> })
        assertEquals(HiveModeRunner.Result(0, 1, true), result)
    }

    @Test fun failedCorrectionRemainsUnverifiedEvenWithAnInitialReply() = runBlocking {
        val result = HiveModeRunner.run(config(HiveMode.COMMANDER, a, b), { _, phase, prompt ->
            when (phase) {
                HiveMemberPhase.PLANNING -> plan(1)
                HiveMemberPhase.ANSWERING -> if (prompt.contains("bounded correction")) null else "initial draft"
                HiveMemberPhase.REVIEWING -> if (!prompt.contains("<worker_evidence>")) {
                    """{"accepted":false,"rework":[{"slot":1,"task":"add proof"}]}"""
                } else {
                    assertTrue(prompt.contains("initial draft") && prompt.contains("correction remains unverified"))
                    "The requested proof was not verified."
                }
                else -> error("Unexpected phase: $phase")
            }
        }, { _, _, _ -> })
        assertEquals(HiveModeRunner.Result(0, 1, true), result)
    }

    @Test fun rejectMalformedOrUnboundedAcceptanceInstructions() {
        assertEquals(HiveModeRunner.Acceptance(true, emptyList()), HiveModeRunner.parseAcceptance("""{"accepted":true,"rework":[]}""", 2))
        assertNull(HiveModeRunner.parseAcceptance("""{"accepted":false,"rework":[{"slot":3,"task":"fix"}]}""", 2))
        assertNull(HiveModeRunner.parseAcceptance("""{"accepted":true,"rework":[{"slot":1,"task":"fix"}]}""", 2))
        assertNull(HiveModeRunner.parseAcceptance("not json", 2))
    }

    @Test fun rejectMissingDuplicateMislabeledOrOutOfRangeSlots() {
        assertEquals(listOf(1, 2), HiveModeRunner.parsePlan(plan(2), 2)?.map { it.slot })
        assertNull(HiveModeRunner.parsePlan("""[{"slot":1,"task":"one"},{"slot":1,"task":"two"}]""", 2))
        assertNull(HiveModeRunner.parsePlan("""[{"slot":"1","task":"one"}]""", 1))
        assertNull(HiveModeRunner.parsePlan("""[{"slot":2,"task":"one"}]""", 1))
        assertNull(HiveModeRunner.parsePlan("""[{"slot":1,"task":""}]""", 1))
    }
}
