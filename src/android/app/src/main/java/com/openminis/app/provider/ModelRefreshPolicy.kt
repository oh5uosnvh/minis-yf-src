package com.openminis.app.provider

/**
 * [YF-model-refresh] How a provider's model list is reconciled with a fresh
 * fetch: **replace, don't merge**.
 *
 * Upstream 1.15 keeps catalog entries the provider stopped listing for
 * [ProviderRepository.MODEL_ABSENCE_GRACE_MS] (24h), marked unavailable, so a
 * relay that drops a model for one response does not lose the user's overrides.
 * The cost of that design is the bug this fork fixes: "Refresh" does not
 * actually refresh. A model deleted upstream keeps sitting in the picker for a
 * day, and repeated refreshes only ever ADD rows, so the list only grows.
 *
 * The rule here is the one the fork's acceptance criteria ask for:
 *
 *   after a SUCCESSFUL fetch, the entries for that provider are exactly
 *   `fetched` (+ the user's own `isCustom` entries) — nothing else survives.
 *
 * `isCustom` entries are the one exception, and they are not "old fetched
 * models": they are models the user typed in by hand, which no /v1/models
 * answer mentions by definition. Deleting them would be data loss, not a
 * refresh.
 *
 * Failure semantics live in the caller, not here: `ProviderRepository`
 * only calls the replacement with a non-empty fetch. A failed fetch keeps the
 * existing list and reports the error, so this function never sees an empty
 * fetched set in the failure case.
 *
 * Pure by construction (no Android, no I/O) so the replacement rule is
 * unit-tested directly and the same code runs in the release verification.
 */
object ModelRefreshPolicy {

    /** The three facts the policy needs from a stored entry. */
    data class EntryRef(
        val modelId: String,
        val isCustom: Boolean = false,
        /** Upstream's grace-window stamp; only used for the report/log line. */
        val absentSince: Long? = null,
    )

    data class Plan(
        /** Entries to keep, in order: fetched ids first, then the kept custom ones. */
        val keep: List<EntryRef>,
        /** Entries the fetch no longer lists — dropped immediately, not after a grace window. */
        val drop: List<EntryRef>,
    ) {
        val before: Int get() = keep.size + drop.size
        val after: Int get() = keep.size
    }

    /**
     * @param existing entries currently stored for ONE provider instance.
     * @param fetchedIds ids returned by the successful fetch (must be non-empty;
     *   the caller guarantees that — an empty fetch is a failure, not a refresh).
     */
    fun plan(existing: List<EntryRef>, fetchedIds: Set<String>): Plan {
        val keepFetched = existing.filter { it.modelId in fetchedIds }
        val keepCustom = existing.filter { it.isCustom && it.modelId !in fetchedIds }
        val drop = existing.filter { !it.isCustom && it.modelId !in fetchedIds }
        return Plan(keep = keepFetched + keepCustom, drop = drop)
    }

    /**
     * True when [fetchedIds] is a real catalog answer. Guards the "failed fetch
     * must not empty the list" rule at the policy boundary, so no caller can
     * accidentally wipe a provider by passing an empty list.
     */
    fun isUsableFetch(fetchedIds: Set<String>): Boolean = fetchedIds.isNotEmpty()
}
