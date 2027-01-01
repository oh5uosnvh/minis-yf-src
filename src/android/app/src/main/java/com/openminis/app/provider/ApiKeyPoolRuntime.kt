package com.openminis.app.provider

import com.openminis.app.data.model.ApiKeyPoolConfig
import com.openminis.app.data.model.KeyRotationStrategy
import com.openminis.app.data.model.LLMError
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class ApiKeyPoolRuntime(initial: ApiKeyPoolConfig) {
    private data class State(val key: String, val enabled: Boolean, var cooldownUntil: Long = 0L, var disabled: Boolean = false, var failures: Int = 0)
    private val lock = Mutex()
    @Volatile private var config = initial
    @Volatile private var states = initial.entries.map { State(it.key, it.enabled) }
    private var cursor = 0

    fun update(next: ApiKeyPoolConfig) {
        config = next
        states = next.entries.map { State(it.key, it.enabled) }
        cursor = 0
    }

    suspend fun <T> call(fn: suspend (String) -> T): T {
        val tried = mutableSetOf<Int>()
        var last: Throwable? = null
        while (true) {
            val picked = lock.withLock {
                val now = System.currentTimeMillis()
                if (states.isEmpty()) null else {
                    val order = when (config.strategy) {
                        KeyRotationStrategy.order -> states.indices.toList()
                        KeyRotationStrategy.rotate, KeyRotationStrategy.sequential ->
                            states.indices.map { (cursor + it) % states.size }
                    }
                    order.firstOrNull { it !in tried && states[it].enabled && !states[it].disabled && states[it].cooldownUntil <= now }
                        ?.also {
                            tried += it
                            if (config.strategy == KeyRotationStrategy.rotate) cursor = (it + 1) % states.size
                        }
                }
            } ?: throw last ?: IllegalStateException("No enabled API key is available")
            val state = states[picked]
            try {
                val result = fn(state.key)
                lock.withLock {
                    state.failures = 0
                    if (config.strategy == KeyRotationStrategy.sequential) cursor = picked
                }
                return result
            } catch (e: Throwable) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                if (e is NonRotatingStreamFailure) throw (e.cause ?: e)
                if (!shouldRotate(e)) throw e
                lock.withLock {
                    state.failures++
                    when (e) {
                        is LLMError.InvalidApiKey -> state.disabled = true
                        is LLMError.RateLimited -> state.cooldownUntil = System.currentTimeMillis() + ((e.retryAfterSec ?: 60).coerceAtLeast(1) * 1000L)
                        is LLMError.ProviderError -> {
                            state.cooldownUntil = System.currentTimeMillis() + if (e.httpStatus == 402) 1_800_000L else backoff(state.failures)
                        }
                        is LLMError.TransientError -> state.cooldownUntil = System.currentTimeMillis() + backoff(state.failures)
                        else -> state.cooldownUntil = System.currentTimeMillis() + backoff(state.failures)
                    }
                    if (config.strategy == KeyRotationStrategy.sequential) cursor = (picked + 1) % states.size
                }
                last = e
            }
        }
    }

    private fun backoff(failures: Int): Long = minOf(1_800_000L, 60_000L shl (failures - 1).coerceAtMost(4))
    private fun shouldRotate(e: Throwable): Boolean = when (e) {
        is LLMError.InvalidApiKey, is LLMError.RateLimited, is LLMError.TransientError -> true
        is LLMError.ProviderError -> e.httpStatus == 402 || e.httpStatus == 429 || e.httpStatus in 500..599
        else -> false
    }
}

internal class NonRotatingStreamFailure(cause: Throwable) : RuntimeException(cause)
