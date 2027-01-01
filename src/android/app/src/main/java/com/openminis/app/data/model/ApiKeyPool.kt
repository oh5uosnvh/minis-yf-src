package com.openminis.app.data.model

import kotlinx.serialization.Serializable

@Serializable
enum class KeyRotationStrategy { rotate, sequential, order }

@Serializable
data class ApiKeyPoolEntry(
    val key: String,
    val enabled: Boolean = true,
)

@Serializable
data class ApiKeyPoolConfig(
    val strategy: KeyRotationStrategy = KeyRotationStrategy.sequential,
    val entries: List<ApiKeyPoolEntry> = emptyList(),
)

fun String.maskApiKey(): String = if (length <= 8) "***" else take(3) + "***" + takeLast(3)
