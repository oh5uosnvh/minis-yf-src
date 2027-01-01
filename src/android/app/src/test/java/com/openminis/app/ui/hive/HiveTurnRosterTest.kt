package com.openminis.app.ui.hive

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class HiveTurnRosterTest {
    private val a = HiveMember("a", "Slow", seatId = "first")
    private val b = HiveMember("b", "Ready", seatId = "second")
    private val replacement = a.copy(entryId = "c", label = "New")

    @Test fun replacingABlockedModelLetsOtherSeatsFinishWithoutItsResult() = runBlocking {
        val starting = listOf(a, b)
        val roster = HiveTurnRoster(starting)
        val started = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val published = mutableListOf<String>()
        try {
            val turn = async {
                HiveModeRunner.run(HiveSessionConfig(true, HiveMode.INDEPENDENT, starting),
                    ask = { member, phase, _ ->
                        roster.request(member) {
                            if (member == a) {
                                started.complete(Unit)
                                check(release.await(8, TimeUnit.SECONDS))
                                "late"
                            } else if (phase == HiveMemberPhase.REVIEWING) "review" else "ready"
                        }
                    }, publish = { member, _, text -> roster.publish(member) { published += text } },
                    eligible = roster::allows)
            }
            withTimeout(4_000) {
                started.await()
                assertEquals(setOf(a.seatId), roster.update(listOf(replacement, b)))
                assertEquals(HiveModeRunner.Result(1, 1, true), turn.await())
                assertEquals(listOf("ready", "review"), published)
                assertEquals(1L, release.count)
                assertNull(roster.request(replacement) { error("Replacement is for the next turn") })
            }
        } finally {
            release.countDown()
            roster.close()
        }
    }

    @Test fun kickIsFinalForThisTurnAndDoesNotRemoveOtherSeats() = runBlocking {
        val roster = HiveTurnRoster(listOf(a, b))
        try {
            assertEquals(setOf(a.seatId), roster.update(listOf(b)))
            assertEquals(emptySet<String>(), roster.update(listOf(a, b)))
            assertFalse(roster.allows(a))
            assertTrue(roster.allows(b))
            roster.publish(a) { fail("Retired model may not publish new replies") }
            assertEquals("kept", roster.request(b) { "kept" })
        } finally { roster.close() }
    }
}
