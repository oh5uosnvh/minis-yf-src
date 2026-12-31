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

    @Test fun commanderDoesNotWorkASeatAndReassignsFailedTasks() = runBlocking {
        val published = mutableListOf<Pair<String, String>>()
        val result = HiveModeRunner.run(config(HiveMode.COMMANDER, a, b, c), { seat, phase, prompt ->
            when (phase) {
                HiveMemberPhase.PLANNING -> { assertEquals(a, seat); plan(2) }
                HiveMemberPhase.ANSWERING -> {
                    assertNotEquals(a, seat)
                    if (seat == b) null else if (prompt.contains("part-1")) "rescued" else "part-2-result"
                }
                HiveMemberPhase.REVIEWING -> {
                    assertEquals(a, seat)
                    assertTrue(prompt.contains("rescued") && prompt.contains("part-2-result"))
                    "review"
                }
                else -> error("Unexpected phase: $phase")
            }
        }, { seat, _, reply -> published += seat.entryId to reply })
        assertEquals(HiveModeRunner.Result(2, 0, true), result)
        assertEquals(listOf("c" to "part-2-result", "c" to "rescued", "a" to "review"), published)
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
        val result = HiveModeRunner.run(config(HiveMode.COMMANDER, a), { member, phase, _ ->
            assertEquals(a, member)
            assertEquals(HiveMemberPhase.ANSWERING, phase)
            "result"
        }, { _, phase, _ -> assertEquals(HiveMemberPhase.ANSWERING, phase) })
        assertEquals(HiveModeRunner.Result(1, 0, false), result)
    }

    @Test fun rejectMissingDuplicateMislabeledOrOutOfRangeSlots() {
        assertEquals(listOf(1, 2), HiveModeRunner.parsePlan(plan(2), 2)?.map { it.slot })
        assertNull(HiveModeRunner.parsePlan("""[{"slot":1,"task":"one"},{"slot":1,"task":"two"}]""", 2))
        assertNull(HiveModeRunner.parsePlan("""[{"slot":"1","task":"one"}]""", 1))
        assertNull(HiveModeRunner.parsePlan("""[{"slot":2,"task":"one"}]""", 1))
        assertNull(HiveModeRunner.parsePlan("""[{"slot":1,"task":""}]""", 1))
    }
}
