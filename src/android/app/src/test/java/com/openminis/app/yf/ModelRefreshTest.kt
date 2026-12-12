package com.openminis.app.yf

import com.openminis.app.provider.ModelRefreshPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [YF-model-refresh] "Refresh replaces, it does not append."
 *
 * The scenario mirrors the reported bug: a provider's list has 5 models, the
 * provider then drops 2 of them. Upstream kept the dropped pair for 24h (grace
 * window) so the picker only ever grew. The policy under test must produce
 * exactly the fetched set, immediately, idempotently — while leaving the user's
 * own hand-added models alone (those are not "fetched rows").
 */
class ModelRefreshTest {

    private fun ref(id: String, custom: Boolean = false, absent: Long? = null) =
        ModelRefreshPolicy.EntryRef(modelId = id, isCustom = custom, absentSince = absent)

    @Test
    fun refreshReplacesTheListInsteadOfAppending() {
        val before = listOf(ref("gpt-5"), ref("gpt-5-mini"), ref("gpt-4o"), ref("o3"), ref("my-local-llm", custom = true))
        // Provider now lists only three of them.
        val fetched = setOf("gpt-5", "gpt-5-mini", "o3")

        val plan = ModelRefreshPolicy.plan(before, fetched)
        println("[models] before=${plan.before} after=${plan.after} dropped=${plan.drop.map { it.modelId }}")
        assertEquals("five entries before", 5, plan.before)
        assertEquals("four entries after (3 fetched + 1 custom)", 4, plan.after)
        assertEquals(
            "the two dropped catalog ids must be gone, not merely marked",
            setOf("gpt-4o"),
            plan.drop.map { it.modelId }.toSet(),
        )
        assertTrue("custom entry survives", plan.keep.any { it.modelId == "my-local-llm" && it.isCustom })
        assertFalse("dropped ids must not be kept", plan.keep.any { it.modelId == "gpt-4o" })
    }

    @Test
    fun secondRefreshIsIdempotent() {
        val before = listOf(ref("a"), ref("b"))
        val fetched = setOf("a", "b")
        val once = ModelRefreshPolicy.plan(before, fetched)
        val twice = ModelRefreshPolicy.plan(once.keep, fetched)
        println("[models] idempotent: ${once.after} -> ${twice.after}")
        assertEquals(once.after, twice.after)
        assertEquals(emptyList<String>(), twice.drop.map { it.modelId })
    }

    @Test
    fun aModelThatReallyDisappearedLosesItsRowImmediately() {
        // Even with an absence stamp already set (upstream's grace path), the
        // fork drops it now: the stamp is reported, not honoured.
        val before = listOf(ref("gone", absent = 1L))
        val plan = ModelRefreshPolicy.plan(before, setOf("kept"))
        assertEquals(1, plan.drop.size)
        assertEquals(0, plan.keep.size)
        assertEquals("gone", plan.drop.single().modelId)
    }

    @Test
    fun emptyFetchIsNotUsableSoAFailureNeverEmptiesThePicker() {
        // ProviderRepository only calls replaceEntries with a non-empty list; the
        // guard is here so no caller can wipe a provider by passing an empty set.
        assertFalse(ModelRefreshPolicy.isUsableFetch(emptySet()))
        assertTrue(ModelRefreshPolicy.isUsableFetch(setOf("x")))
    }
}
