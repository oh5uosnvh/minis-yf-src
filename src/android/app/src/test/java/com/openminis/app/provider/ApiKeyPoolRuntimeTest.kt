package com.openminis.app.provider

import com.openminis.app.data.model.ApiKeyPoolConfig
import com.openminis.app.data.model.ApiKeyPoolEntry
import com.openminis.app.data.model.KeyRotationStrategy
import com.openminis.app.data.model.LLMError
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ApiKeyPoolRuntimeTest {
    @Test fun rotateMovesToNextKeyAfterEachSuccess() = runBlocking {
        val pool = ApiKeyPoolRuntime(ApiKeyPoolConfig(KeyRotationStrategy.rotate, listOf(ApiKeyPoolEntry("a"), ApiKeyPoolEntry("b"))))
        assertEquals("a", pool.call { it })
        assertEquals("b", pool.call { it })
        assertEquals("a", pool.call { it })
    }

    @Test fun sequentialKeepsCurrentUntilFailureThenMovesForward() = runBlocking {
        val pool = ApiKeyPoolRuntime(ApiKeyPoolConfig(KeyRotationStrategy.sequential, listOf(ApiKeyPoolEntry("a"), ApiKeyPoolEntry("b"))))
        assertEquals("a", pool.call { it })
        assertEquals("a", pool.call { it })
        assertEquals("b", pool.call { if (it == "a") throw LLMError.InvalidApiKey() else it })
    }

    @Test fun orderStartsFromFirstKeyForEveryCall() = runBlocking {
        val pool = ApiKeyPoolRuntime(ApiKeyPoolConfig(KeyRotationStrategy.order, listOf(ApiKeyPoolEntry("a"), ApiKeyPoolEntry("b"))))
        assertEquals("b", pool.call { if (it == "a") throw LLMError.InvalidApiKey() else it })
        assertEquals("b", pool.call { if (it == "a") throw LLMError.InvalidApiKey() else it })
    }

    @Test fun requestErrorsAreNotRetriedOnAnotherKey() = runBlocking {
        val pool = ApiKeyPoolRuntime(ApiKeyPoolConfig(KeyRotationStrategy.rotate, listOf(ApiKeyPoolEntry("a"), ApiKeyPoolEntry("b"))))
        var calls = 0
        try {
            pool.call<String> { calls++; throw LLMError.ProviderError("bad request", 400) }
            fail("expected provider error")
        } catch (e: LLMError.ProviderError) { assertEquals(400, e.httpStatus) }
        assertEquals(1, calls)
    }

    @Test fun zeroBalanceRecoveryAndDisabledPool() = runBlocking {
        val config = ApiKeyPoolConfig(KeyRotationStrategy.order, listOf(ApiKeyPoolEntry("a"), ApiKeyPoolEntry("b")))
        val pool = ApiKeyPoolRuntime(config)
        pool.balance("a", 0.0, true, null)
        assertEquals("b", pool.call { it })
        pool.balance("a", 2.0, true, null)
        assertEquals("a", pool.call { it })
        pool.update(config.copy(entries = config.entries.map { it.copy(enabled = false) }))
        assertTrue(runCatching { pool.call { it } }.exceptionOrNull() is IllegalStateException)
    }

    @Test fun disabledKeysAreSkipped() = runBlocking {
        val pool = ApiKeyPoolRuntime(ApiKeyPoolConfig(KeyRotationStrategy.order, listOf(ApiKeyPoolEntry("a", false), ApiKeyPoolEntry("b"))))
        assertEquals("b", pool.call { it })
    }
}
