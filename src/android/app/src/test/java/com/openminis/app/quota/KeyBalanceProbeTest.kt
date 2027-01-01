package com.openminis.app.quota

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class KeyBalanceProbeTest {
    private val calls = mutableListOf<String>()
    private val base = "https://relay.example/v1"
    private fun mock(vararg samples: Pair<String, String>) = KeyBalanceProbe(object : QuotaHttpTransport {
        override suspend fun get(url: String, bearer: String, headers: Map<String, String>): QuotaHttpResponse {
            assertFalse(url.contains("fixture-key"))
            val path = "/" + url.substringAfter("://").substringAfter('/')
            calls.add(path)
            assertEquals(if (path == "/api/status") "" else "fixture-key", bearer)
            val value = samples.toMap()[path] ?: "404"
            return QuotaHttpResponse(value.toIntOrNull() ?: 200, value.toByteArray(), emptyMap())
        }
    }, 0L)
    @Test fun newApiUnitsAndSharedWallet() = runBlocking {
        val result = mock("/api/status" to """{"data":{"quota_per_unit":100,"quota_display_type":"CNY","usd_exchange_rate":7}}""",
            "/api/usage/token/" to """{"data":{"unlimited_quota":true,"total_available":200}}""").query(base, "fixture-key")
        assertEquals(14.0, result.remaining!!, 0.00001)
        assertTrue(result.scope.contains("共享"))
    }
    @Test fun rememberedGatewayAndCustomCacheIsolation() = runBlocking {
        val probe = mock("/v1/usage" to """{"isValid":true,"balance":10}""", "/custom" to """{"data":{"left":3}}""")
        assertEquals(10.0, probe.query(base, "fixture-key").remaining!!, 0.0)
        calls.clear()
        probe.query(base, "fixture-key")
        assertTrue(calls.isEmpty())
        probe.query(base, "fixture-key", true)
        assertEquals(listOf("/v1/usage"), calls)
        assertEquals(3.0, probe.query(base, "fixture-key", custom = BalanceMapping("/custom", "data.left")).remaining!!, 0.0)
        assertFalse(BalanceMapping("//other.example", "left").valid())
    }
    @Test fun rateLimitAndAuthorizationStopImmediately() = runBlocking {
        for (path in listOf("/api/usage/token/", "/v1/usage", "/v1/dashboard/billing/subscription", "/key/info")) {
            for (code in listOf("401", "403", "429", "302")) {
                val probe = mock(path to code)
                assertTrue(probe.query(base, "fixture-key").error)
                assertEquals(path, calls.last())
            }
        }
    }
    @Test fun windowsLegacyAndBudget() = runBlocking {
        val sub = mock("/v1/usage" to """{"remaining":10,"subscription":{"daily_limit_usd":4,"daily_usage_usd":3}}""")
        assertEquals(1.0, sub.query(base, "fixture-key").remaining!!, 0.0)
        val old = mock("/v1/dashboard/billing/subscription" to """{"hard_limit_usd":10}""", "/v1/dashboard/billing/usage" to """{"total_usage":150}""")
        assertEquals(8.5, old.query(base, "fixture-key").remaining!!, 0.0)
        val lite = mock("/key/info" to """{"info":{"spend":2,"max_budget":12}}""")
        assertEquals(10.0, lite.query(base, "fixture-key").remaining!!, 0.0)
    }
    @Test fun officialDomainBoundariesAndZero() = runBlocking {
        val probe = mock("/v1/accounts" to """{"data":{"balance":0}}""")
        assertTrue(probe.query("https://api.openai.com", "fixture-key").error)
        assertTrue(calls.isEmpty())
        assertEquals(0.0, probe.query("https://api.stepfun.com", "fixture-key").remaining!!, 0.0)
        assertTrue(probe.query("https://notstepfun.com", "fixture-key").error)
        val router = mock("/api/v1/key" to """{"data":{"limit_remaining":2}}""", "/api/v1/credits" to "403")
        assertEquals("Key 额度", router.query("https://openrouter.ai/api/v1", "fixture-key").scope)
    }
}
