package com.openminis.app.ui.hive

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** A send-time roster. An edit retires the old model immediately; a replacement joins next turn. */
internal class HiveTurnRoster(members: List<HiveMember>) {
    private val lock = Any()
    private val starting = members.associateBy { it.seatId }
    private val exitSignals = starting.keys.associateWith { CompletableDeferred<Unit>() }
    private val activeRequests = mutableMapOf<String, Job>()
    // A blocking vendor transport must not keep the caller waiting after its seat leaves.
    private val transport = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val publication = Mutex()

    fun allows(member: HiveMember): Boolean = synchronized(lock) {
        starting[member.seatId]?.entryId == member.entryId && exitSignals[member.seatId]?.isCompleted == false
    }

    fun update(members: List<HiveMember>): Set<String> {
        val next = members.associateBy { it.seatId }
        return synchronized(lock) {
            starting.values.mapNotNullTo(linkedSetOf()) { member ->
                val id = member.seatId
                if (next[id]?.entryId == member.entryId || !exitSignals.getValue(id).complete(Unit)) null
                else {
                    activeRequests[id]?.cancel()
                    id
                }
            }
        }
    }

    suspend fun <T> request(member: HiveMember, work: suspend () -> T?): T? {
        val request = synchronized(lock) {
            if (!allows(member)) return null
            transport.async { work() }.also { activeRequests[member.seatId] = it }
        }
        try {
            return select<T?> {
                exitSignals.getValue(member.seatId).onAwait { null }
                request.onAwait { value -> value.takeIf { allows(member) } }
            }
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            if (allows(member)) throw cancelled
            return null
        } finally {
            request.cancel()
            synchronized(lock) { if (activeRequests[member.seatId] === request) activeRequests.remove(member.seatId) }
        }
    }

    suspend fun publish(member: HiveMember, write: suspend () -> Unit) = publication.withLock {
        if (allows(member)) write()
    }

    // Cancels waiting clients and suppresses late results. Blocking vendor transports may unwind later.
    fun close() { transport.coroutineContext[Job]?.cancel() }
}
