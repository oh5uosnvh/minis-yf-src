package com.openminis.app.provider

import com.openminis.app.data.model.ApiKeyPoolConfig
import com.openminis.app.data.model.KeyRotationStrategy
import com.openminis.app.data.model.LLMError

internal class ApiKeyPoolRuntime(initial: ApiKeyPoolConfig) {
    private data class State(val key: String, val enabled: Boolean, var cooldownUntil: Long = 0L, var quotaUntil: Long = 0L, var low: Boolean = false, var disabled: Boolean = false, var failures: Int = 0)
    private val lock = Any()
    @Volatile private var config = initial
    @Volatile private var states = initial.entries.map { State(it.key, it.enabled) }
    private var cursor = 0

    fun balance(key: String, left: Double, usd: Boolean, reset: Long?) = synchronized(lock) {
        val state = states.firstOrNull { it.key == key } ?: return@synchronized
        val now = System.currentTimeMillis()
        state.low = usd && left < 0.1
        state.quotaUntil = if (left <= 0) reset?.takeIf { it > now } ?: (now + 1_800_000) else 0L
    }

    fun update(next: ApiKeyPoolConfig) = synchronized(lock) {
        config = next
        val old = states.associateBy { it.key }
        states = next.entries.map { old[it.key]?.copy(enabled = it.enabled) ?: State(it.key, it.enabled) }
        cursor = 0
    }

    suspend fun <T> call(fn: suspend (String) -> T): T {
        val tried = mutableSetOf<String>()
        var last: Throwable? = null
        while (true) {
            val (picked, state) = synchronized(lock) {
                val now = System.currentTimeMillis()
                if (states.isEmpty()) null else {
                    val order = when (config.strategy) {
                        KeyRotationStrategy.order -> states.indices.toList()
                        KeyRotationStrategy.rotate, KeyRotationStrategy.sequential ->
                            states.indices.map { (cursor + it) % states.size }
                    }
                    val available = order.filter { states[it].key !in tried && states[it].enabled && !states[it].disabled &&
                        states[it].cooldownUntil <= now && states[it].quotaUntil <= now }
                    val best = if (config.strategy == KeyRotationStrategy.sequential) available.firstOrNull { !states[it].low } else null
                    (best ?: available.firstOrNull())
                        ?.also {
                            tried += states[it].key
                            if (config.strategy == KeyRotationStrategy.rotate) cursor = (it + 1) % states.size
                        }?.let { it to states[it] }
                }
            } ?: throw last ?: IllegalStateException("No enabled API key is available")
            try {
                val result = fn(state.key)
                synchronized(lock) {
                    state.failures = 0
                    if (states.getOrNull(picked) === state && config.strategy == KeyRotationStrategy.sequential) cursor = picked
                }
                return result
            } catch (e: Throwable) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                if (e is NonRotatingStreamFailure) throw (e.cause ?: e)
                if (!shouldRotate(e)) throw e
                synchronized(lock) {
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
                    if (states.getOrNull(picked) === state && config.strategy == KeyRotationStrategy.sequential) cursor = (picked + 1) % states.size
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
