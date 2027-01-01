package com.openminis.app.quota

import com.openminis.app.ProductionSources
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal
import java.net.URI

/**
 * [T-quota-relay-probe] Port of the iOS ProviderQuotaTests "Relay probe"
 * block plus the Android wiring (store hint / capability record / UI).
 */
class QuotaRelayTest {

    private val now = 1_800_000_000_000L
    private val rsub = QuotaSubjectID(QuotaVendor.customRelay, "k")
    private fun same(a: BigDecimal?, b: String) = a != null && a.compareTo(BigDecimal(b)) == 0
    private fun desc(base: String?) =
        QuotaInstanceDescriptor("i", "L", QuotaInstanceDescriptor.ProviderKind.openAI, false, true, base)

    private class RouteTransport(private val routes: Map<String, Pair<Int, String>>) : QuotaHttpTransport {
        val hits = mutableListOf<String>()
        val bearers = mutableListOf<String>()
        override suspend fun get(url: String, bearer: String, headers: Map<String, String>): QuotaHttpResponse {
            hits += url
            bearers += bearer
            val (code, body) = routes[URI(url).path] ?: (404 to "404 page not found")
            return QuotaHttpResponse(code, body.toByteArray(), emptyMap())
        }
    }

    private fun run(t: RouteTransport, base: String = "https://relay.example.com/v1", hint: RelayKind? = null): Result<QuotaFetchOutcome> =
        runBlocking {
            runCatching {
                RelayQuotaAdapter.fetch(QuotaFetchContext(desc(base), rsub, "sk-relay", t, now, relayKindHint = hint))
            }
        }

    private val sub2Wallet = """{"isValid":true,"balance":12.34,"usage":{"total":{"actual_cost":3.2}}}"""
    private val newAPI = """{"code":true,"message":"ok","data":{"object":"token_usage","name":"Default Token","total_granted":1000000,"total_used":250000,"total_available":750000,"unlimited_quota":false,"expires_at":0}}"""
    private val billingUse = """{"object":"list","total_usage":1234}"""

    @Test fun `Sub2API detected by isValid in one request`() {
        val t = RouteTransport(mapOf("/v1/usage" to (200 to sub2Wallet)))
        val o = run(t).getOrThrow()
        assertEquals(RelayKind.sub2api, o.relayKind)
        assertEquals(listOf("https://relay.example.com/v1/usage"), t.hits)
        val p = o.snapshot.pools.first()
        assertTrue(same(p.amounts?.remaining, "12.34") && p.unit == QuotaUnit.Currency("USD"))
        assertTrue(o.snapshot.provenance.source == QuotaSource.relayAccountLedger &&
            o.snapshot.provenance.confidence == QuotaConfidence.thirdParty &&
            o.snapshot.provenance.relayHost == "relay.example.com")
    }

    @Test fun `New API detected on the second endpoint, quota units kept`() {
        val t = RouteTransport(mapOf("/api/usage/token/" to (200 to newAPI)))
        val o = run(t).getOrThrow()
        assertEquals(RelayKind.newAPI, o.relayKind)
        assertEquals(3, t.hits.size)
        // [YF-magpie-quota] new-api's units are dollars at 500000 per $1
        // (magpie's newAPIKeyPath), not a bare "quota" counter.
        val p = o.snapshot.pools.first()
        assertTrue(p.unit == QuotaUnit.Currency("USD") && same(p.amounts?.total, "2") &&
            same(p.amounts?.used, "0.5") && same(p.amounts?.remaining, "1.5"))
        assertEquals(0.25, QuotaBarRules.poolFraction(p)!!, 1e-9)
    }

    private val infistarStatus = """{"success":true,"data":{"quota_display_type":"CNY","quota_per_unit":500000,"usd_exchange_rate":6.676298}}"""
    private fun infistarToken(available: Int = 410991, used: Int = 89009, extra: String = "") =
        """{"code":true,"data":{"object":"token_usage","total_granted":500000,"total_available":$available,"total_used":$used,"unlimited_quota":true$extra}}"""

    @Test fun `Infistar live response shows native available balance without claiming wallet`() {
        val t = RouteTransport(mapOf("/api/usage/token/" to (200 to infistarToken()), "/api/status" to (200 to infistarStatus)))
        val o = run(t, base = "https://infistar.ai/v1", hint = RelayKind.openAIBilling).getOrThrow()
        val pool = o.snapshot.pools.single()
        assertEquals(listOf("https://infistar.ai/api/usage/token/", "https://infistar.ai/api/status"), t.hits)
        assertEquals(listOf("sk-relay", ""), t.bearers)
        assertEquals(QuotaPool.Kind.reportedBalance, pool.kind)
        assertEquals(QuotaUnit.Currency("CNY"), pool.unit)
        assertTrue(same(pool.amounts?.remaining, "5.487796782636"))
        assertTrue(same(pool.amounts?.used, "1.188501217364"))
        assertEquals(null, QuotaBarRules.poolFraction(pool))
        val state = QuotaState(pools = mapOf(pool.id to pool), bindings = o.snapshot.bindings,
            instanceSubjects = mapOf("i" to rsub))
        val headline = state.headline("i", now)!!
        assertEquals(state.poolsOf(rsub).first(), headline.first)
        val locale = java.util.Locale.CHINA
        val formatted = QuotaFormat.amount(BigDecimal("5.49"), pool.unit, locale, QuotaStrings.English)
        assertEquals("Available $formatted", QuotaPickerHintRules.headerText(headline.first, headline.second, locale))
    }

    @Test fun `reported zero stays visible and never means payment is blocked`() {
        val t = RouteTransport(mapOf("/api/usage/token/" to (200 to infistarToken(0, 500000)), "/api/status" to (200 to infistarStatus)))
        val p = run(t, base = "https://infistar.ai/v1").getOrThrow().snapshot.pools.single()
        assertTrue(same(p.amounts?.remaining, "0"))
        val h = QuotaHeadline.pick(listOf(p), now)!!
        assertTrue(QuotaPickerHintRules.headerText(h.first, h.second)!!.startsWith("Available "))
        assertEquals(QuotaLevel.normal, QuotaLevelRules.level(listOf(h.second to p)))
    }

    @Test fun `unlimited token fields alone cannot invent an account balance`() {
        val standard = mapOf("/api/usage/token/" to (200 to infistarToken()), "/api/status" to (200 to infistarStatus))
        val other = run(RouteTransport(standard), base = "https://infistar.ai.example.org/v1").getOrThrow().snapshot.pools.single()
        val noStatus = run(RouteTransport(standard - "/api/status"), base = "https://infistar.ai/v1").getOrThrow().snapshot.pools.single()
        for (p in listOf(other, noStatus)) {
            assertTrue(p.unlimited && p.amounts?.remaining == null)
            assertEquals(null, QuotaPickerHintRules.headerText(p, QuotaStatusRules.poolStatus(p, now)))
        }
    }

    @Test fun `prefer explicit wallet even with unlimited Infistar key and a separate usage allowance`() {
        val token = infistarToken(extra = """, "user_quota":{"total_available":250000,"subscription_available":1}""")
        val t = RouteTransport(mapOf("/api/usage/token/" to (200 to token), "/api/status" to (200 to infistarStatus)))
        val pools = run(t, base = "https://infistar.ai/v1").getOrThrow().snapshot.pools
        assertTrue(pools.none { it.kind == QuotaPool.Kind.reportedBalance })
        val h = QuotaHeadline.pick(pools, now)!!
        assertEquals(QuotaPool.Kind.prepaidBalance, h.first.kind)
        assertTrue(same(h.first.amounts?.remaining, "3.338149"))
        assertTrue(QuotaPickerHintRules.headerText(h.first, h.second)!!.startsWith("Balance "))
    }

    @Test fun `upgrade invalidates only old Infistar uncapped cache`() {
        val body = infistarToken().toByteArray()
        val old = RelayQuotaAdapter.parseNewAPI(body, rsub, "infistar.ai", now).pools.single()
        val other = RelayQuotaAdapter.parseNewAPI(body, rsub.copy(accountKey = "other"), "other.example", now).pools.single()
        val legacy = QuotaStoreFile(version = 1, pools = listOf(old, other),
            instanceSubjects = mapOf("i" to rsub, "x" to other.subjectId))
        val migrated = QuotaStoreFile.decode(QuotaStoreFile.encode(legacy))!!.refreshLegacyInfistar()
        assertEquals(listOf(other), migrated.pools)
        assertEquals(mapOf("x" to other.subjectId), migrated.instanceSubjects)
        val current = legacy.copy(version = QuotaStoreFile.CURRENT_VERSION)
        assertEquals(current, current.refreshLegacyInfistar())
    }

    @Test fun `New API keeps wallet zero and subscription separate and converts exactly`() {
        val status = """{"data":{"quota_display_type":"CNY","quota_per_unit":250000,"usd_exchange_rate":6.676298}}"""
        val token = """{"data":{"unlimited_quota":true,"total_available":500000,"user_quota":{"total_available":0,"subscription_available":250000}}}"""
        val pools = RelayQuotaAdapter.parseNewAPI(token.toByteArray(), rsub, "example.com", now,
            status = status.toByteArray()).pools
        val wallet = pools.single { it.kind == QuotaPool.Kind.prepaidBalance }
        val subscription = pools.single { it.kind == QuotaPool.Kind.usageWindow }
        assertEquals(QuotaUnit.Currency("CNY"), wallet.unit)
        assertTrue(same(wallet.amounts?.remaining, "0"))
        assertTrue(same(subscription.amounts?.remaining, "6.676298"))
        val tokens = RelayQuotaAdapter.parseNewAPI(newAPI.toByteArray(), rsub, "example.com", now,
            status = """{"data":{"quota_display_type":"TOKENS","quota_per_unit":500000}}""".toByteArray()).pools.single()
        assertEquals(QuotaUnit.Tokens(QuotaUnit.TokenKind.total), tokens.unit)
        assertTrue(same(tokens.amounts?.remaining, "750000"))
    }

    @Test fun `legacy alias and LiteLLM self budget work in native store format`() {
        val old = RouteTransport(mapOf("/dashboard/billing/subscription" to (200 to """{"hard_limit_usd":42}"""),
            "/dashboard/billing/usage" to (200 to """{"total_usage":200}""")))
        assertTrue(same(run(old, hint = RelayKind.openAIBilling).getOrThrow().snapshot.pools.single().amounts?.remaining, "40"))
        val lite = RouteTransport(mapOf("/key/info" to (200 to """{"info":{"spend":2.5,"max_budget":10}}""")))
        val o = run(lite, hint = RelayKind.newAPI).getOrThrow()
        assertEquals(RelayKind.liteLLM, o.relayKind)
        assertTrue(same(o.snapshot.pools.single().amounts?.remaining, "7.5"))
        assertTrue(lite.hits.none { '?' in it })
    }

    @Test fun `401 403 and 429 immediately stop other authenticated probes`() {
        for (kind in RelayKind.entries) {
            for (status in listOf(401, 403, 429)) {
                val t = RouteTransport(mapOf(kind.path to (status to "{}")))
                val err = run(t, hint = kind).exceptionOrNull() as QuotaFetchError
                assertEquals(status, err.httpStatus)
                assertEquals(1, t.hits.size)
            }
        }
    }

    @Test fun `billing figures in screenshots use the same remaining amount in card and badge`() {
        for ((limit, billed, remaining) in listOf(Triple("100", "2083", "79.17"), Triple("3815.67", "203591", "1779.76"))) {
            fun parse(sub: String, use: String?) = RelayQuotaAdapter.parseOpenAIBilling(sub.toByteArray(), use?.toByteArray(), rsub, "r", now).pools.single()
            val p = parse("""{"hard_limit_usd":$limit}""", """{"total_usage":$billed}""")
            val h = QuotaHeadline.pick(listOf(p), now)!!
            val expected = QuotaFormat.amount(BigDecimal(remaining), p.unit, java.util.Locale.US)
            assertTrue(same(QuotaFormat.headlineAmount(p), remaining))
            assertEquals("Billing left $expected", QuotaPickerHintRules.headerText(h.first, h.second, java.util.Locale.US))
            val limitOnly = parse("""{"hard_limit_usd":$limit}""", null)
            assertEquals(null, QuotaFormat.headlineAmount(limitOnly))
            assertEquals(null, QuotaPickerHintRules.headerText(limitOnly, QuotaStatusRules.poolStatus(limitOnly, now)))
        }
        val key = RelayQuotaAdapter.parseNewAPI(newAPI.toByteArray(), rsub, "r", now).pools.single()
        assertEquals(null, QuotaPickerHintRules.headerText(key, QuotaStatusRules.poolStatus(key, now)))
    }

    @Test fun `a Sub2API wallet wins over independent exhausted Key windows`() {
        for (amount in listOf("840.11", "0")) {
            val schema = """{"isValid":true,"mode":"quota_limited","balance":$amount,"quota":{"remaining":0,"limit":5,"used":5},"rate_limits":[{"window":"1d","limit":1,"used":1}]}"""
            val pools = RelayQuotaAdapter.parseSub2API(schema.toByteArray(), rsub, "r", now).pools
            val h = QuotaHeadline.pick(pools, now)!!
            assertEquals(QuotaPool.Kind.prepaidBalance, h.first.kind)
            assertTrue(same(QuotaFormat.headlineAmount(h.first), amount))
            assertTrue(QuotaPickerHintRules.headerText(h.first, h.second)!!.startsWith("Balance "))
            assertEquals(QuotaStatus.exhausted, QuotaStatusRules.poolStatus(pools.single { it.kind == QuotaPool.Kind.spendCap }, now).status)
        }
        val subscription = RelayQuotaAdapter.parseSub2API("""{"isValid":true,"remaining":7}""".toByteArray(), rsub, "r", now).pools.single()
        assertEquals(QuotaPool.Kind.usageWindow, subscription.kind)
    }

    @Test fun `both large pickers use the native balance tag and refresh affordance`() {
        for (path in listOf("ui/chat/ChatModelPickerSheet.kt", "ui/components/UnifiedModelPickerSheet.kt")) {
            val source = ProductionSources.read(path)
            assertTrue(source.contains("leading = {"))
            assertTrue(source.contains("PickerBalanceRefreshButton("))
            assertTrue(source.contains("QuotaSectionHeaderBadge("))
            assertTrue(source.contains("QuotaDetailSheet("))
        }
        val hints = ProductionSources.read("ui/quota/QuotaPickerHints.kt")
        assertTrue(hints.contains("Icon(Icons.Filled.Refresh"))
        assertTrue(hints.contains("QuotaStore.refreshPickerBalances(instanceIds)"))
        val card = ProductionSources.read("ui/quota/QuotaUi.kt")
        assertTrue(card.contains("QuotaFormat.headlineAmount(pool)"))
    }

    @Test fun `SPA HTML is not mistaken for a relay, billing detected`() {
        val html = "<!doctype html><html><body>SPA</body></html>"
        val t = RouteTransport(mapOf(
            "/v1/usage" to (200 to html), "/api/usage/token/" to (200 to html),
            "/v1/dashboard/billing/subscription" to (200 to """{"object":"billing_subscription","hard_limit_usd":50,"has_payment_method":true}"""),
            "/v1/dashboard/billing/usage" to (200 to billingUse),
        ))
        val o = run(t).getOrThrow()
        assertEquals(RelayKind.openAIBilling, o.relayKind)
        val p = o.snapshot.pools.first()
        assertTrue(p.kind == QuotaPool.Kind.spendCap && same(p.amounts?.total, "50") &&
            same(p.amounts?.used, "12.34") && same(p.amounts?.remaining, "37.66"))

        val t3b = RouteTransport(mapOf(
            "/v1/dashboard/billing/subscription" to (200 to """{"hard_limit_usd":100000000}"""),
            "/v1/dashboard/billing/usage" to (200 to billingUse),
        ))
        val u = run(t3b).getOrThrow().snapshot.pools.first()
        assertTrue("1e8 = unlimited, no fake cap", u.unlimited && u.amounts?.total == null)
    }

    @Test fun `nothing answers, every family refuses, hints and path prefixes`() {
        val none = run(RouteTransport(emptyMap())).exceptionOrNull() as QuotaFetchError
        assertTrue(none.kind == QuotaError.Kind.notFound && none.detail.contains("/v1/usage") &&
            none.detail.contains("/api/usage/token/") && none.detail.contains("/v1/dashboard/billing/subscription"))
        val all401 = run(RouteTransport(mapOf(
            "/v1/usage" to (401 to "{}"), "/api/usage/token/" to (401 to "{}"), "/v1/dashboard/billing/subscription" to (401 to "{}"),
        ))).exceptionOrNull() as QuotaFetchError
        assertEquals("the key, not a missing endpoint", QuotaError.Kind.unauthorized, all401.kind)

        val t6 = RouteTransport(mapOf("/api/usage/token/" to (200 to newAPI), "/v1/usage" to (200 to sub2Wallet)))
        val o6 = run(t6, hint = RelayKind.newAPI).getOrThrow()
        assertTrue("a known type skips the probe", o6.relayKind == RelayKind.newAPI && t6.hits == listOf("https://relay.example.com/api/usage/token/", "https://relay.example.com/api/status"))
        val t7 = RouteTransport(mapOf("/api/usage/token/" to (401 to "{}")))
        val e7 = run(t7, hint = RelayKind.newAPI).exceptionOrNull() as QuotaFetchError
        assertTrue("no re-probe storm", e7.kind == QuotaError.Kind.unauthorized && t7.hits.size == 1)
        val t8 = RouteTransport(mapOf("/gw/v1/usage" to (200 to sub2Wallet)))
        val o8 = run(t8, base = "https://relay.example.com/gw/v1/").getOrThrow()
        assertTrue("root keeps a path prefix, drops the trailing /v1",
            o8.relayKind == RelayKind.sub2api && t8.hits == listOf("https://relay.example.com/gw/v1/usage"))
    }

    @Test fun `Sub2API modes and capability`() {
        val ql = RelayQuotaAdapter.parseSub2API(
            """{"isValid":true,"mode":"quota_limited","quota":{"limit":20,"remaining":5,"used":15}}""".toByteArray(), rsub, "r", now,
        ).pools.first()
        assertTrue(ql.kind == QuotaPool.Kind.spendCap)
        assertEquals(0.75, QuotaBarRules.poolFraction(ql)!!, 1e-9)
        val unl = RelayQuotaAdapter.parseSub2API(
            """{"isValid":true,"remaining":-1,"usage":{"total":{"actual_cost":2}}}""".toByteArray(), rsub, "r", now,
        ).pools.first()
        assertTrue(unl.unlimited)
        assertTrue(RelayQuotaAdapter.capability(desc("https://r.example.com/v1")).active)
        assertFalse(RelayQuotaAdapter.capability(desc(null)).active)
        assertEquals(
            QuotaCapability.activeQuery(QuotaSource.relayAccountLedger, QuotaConfidence.thirdParty),
            QuotaAdapterRegistry.adapter(desc("https://relay.example.com/v1")).capability(desc("https://relay.example.com/v1")),
        )
        assertTrue(RelayKind.entries.all { RelayKind.fromAdapterId(it.adapterId) == it })
        assertEquals(null, RelayKind.fromAdapterId("deepseek.balance"))
    }

    @Test fun `relay detection text from the capability record`() {
        val d = desc("https://relay.example.com/v1")
        val key = d.capabilityKey
        val found = QuotaState(capabilities = mapOf(key to QuotaCapabilityRecord(
            key, RelayKind.sub2api.adapterId, QuotaCapabilityRecord.Status.supported, probedAt = now, detail = "Sub2API · /v1/usage",
        )))
        assertEquals(QuotaState.RelayDetection("Sub2API · /v1/usage", true, now), found.relayDetection(d))
        val failed = QuotaState(capabilities = mapOf(key to QuotaCapabilityRecord(
            key, "relay.probe", QuotaCapabilityRecord.Status.failed, probedAt = now, detail = "no balance endpoint",
        )))
        assertEquals(QuotaState.RelayDetection("no balance endpoint", false, now), failed.relayDetection(d))
        assertEquals("not a relay", null, found.relayDetection(desc("https://api.deepseek.com/v1")))
    }

    @Test fun `wiring - hint reuse, detected type recorded, shown in footer and sheet`() {
        val store = ProductionSources.read("quota/QuotaStore.kt")
        assertTrue(store.contains("RelayKind.fromAdapterId(it.adapterId)") && store.contains("relayHint,"))
        assertTrue(store.contains("adapterId = relayKind?.adapterId ?: adapter.adapterId") &&
            store.contains("detail = relayKind?.let { \"\${it.displayName} · \${it.path}\" }"))
        val section = ProductionSources.read("ui/quota/ProviderQuotaSection.kt")
        assertTrue(section.contains("R.string.quota_relay_type_detected") && section.contains("R.string.quota_relay_none_found"))
        assertTrue(section.contains("stringResource(R.string.quota_relay_type)"))
    }
}
