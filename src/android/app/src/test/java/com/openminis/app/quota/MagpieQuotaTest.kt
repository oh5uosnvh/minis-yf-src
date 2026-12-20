package com.openminis.app.quota

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal
import java.net.URI

/**
 * [YF-magpie-quota] The sample payloads of magpie's own Go tests
 * (internal/provider/planquota_test.go, balance_openrouter_free_test.go,
 * mistral_plan_test.go, stepfun_plan_test.go, sub2api_usage.go, balance.go's
 * newAPIKeyField) replayed against the Kotlin ports, so both implementations
 * are shown to read the same reply the same way.
 */
class MagpieQuotaTest {

    private val now = 1_800_000_000_000L
    private fun same(a: BigDecimal?, b: String) = a != null && a.compareTo(BigDecimal(b)) == 0
    private fun desc(base: String?, kind: QuotaInstanceDescriptor.ProviderKind = QuotaInstanceDescriptor.ProviderKind.openAI, openCode: Boolean = false) =
        QuotaInstanceDescriptor("i", "L", kind, false, true, base, openCode)
    private fun sid(v: QuotaVendor) = QuotaSubjectID(v, "abcd1234abcd1234")

    private class UrlTransport(private val routes: Map<String, Pair<Int, String>>) : QuotaHttpTransport {
        val hits = mutableListOf<String>()
        override suspend fun get(url: String, bearer: String, headers: Map<String, String>): QuotaHttpResponse {
            hits += url
            val key = url.removePrefix("https://")
            val (code, body) = routes[key] ?: routes[URI(url).path] ?: (404 to "404 page not found")
            return QuotaHttpResponse(code, body.toByteArray(), emptyMap())
        }
    }

    private fun fetch(adapter: ProviderQuotaAdapter, d: QuotaInstanceDescriptor, t: QuotaHttpTransport, key: String = "k"): Result<QuotaFetchOutcome> =
        runBlocking {
            runCatching {
                adapter.fetch(QuotaFetchContext(d, sid(adapter.vendor), key, t, now))
            }
        }

    // ── Zhipu / Z.ai ────────────────────────────────────────────────────────

    @Test fun `Zhipu plan - 5h window, TIME_LIMIT aside dropped, level kept`() {
        val body = """{"success":true,"data":{"level":"pro","limits":[{"type":"TOKENS_LIMIT","unit":3,"number":5,"percentage":20,"nextResetTime":4102444800000}]}}"""
        val s = ZhipuQuotaAdapter.parsePlan(body.toByteArray(), sid(QuotaVendor.zhipu), now)
        val p = s.pools.single()
        assertTrue(p.kind == QuotaPool.Kind.usageWindow && p.vendorLabel == "Zhipu pro")
        val w = p.windows.single()
        assertTrue(w.id == "5h" && w.durationSeconds == 18000L && same(w.reportedUsedFraction, "0.20"))
        assertEquals(4102444800000L, w.resetsAt)
        assertEquals("pro", s.plan?.rawId)
        // TIME_LIMIT (MCP tool calls) is aside, never a window
        val withTime = """{"success":true,"data":{"limits":[{"type":"TIME_LIMIT","unit":5,"number":1,"percentage":99},{"type":"TOKENS_LIMIT","unit":6,"number":1,"percentage":10}]}}"""
        val s2 = ZhipuQuotaAdapter.parsePlan(withTime.toByteArray(), sid(QuotaVendor.zhipu), now)
        assertTrue(s2.pools.single().windows.map { it.id } == listOf("7d"))
    }

    @Test fun `Zhipu envelope refusal is an error, not a zero`() {
        val refused = """{"code":1000,"msg":"身份验证失败。","success":false}"""
        val e = runCatching { ZhipuQuotaAdapter.parsePlan(refused.toByteArray(), sid(QuotaVendor.zhipu), now) }.exceptionOrNull() as QuotaFetchError
        assertEquals(QuotaError.Kind.unauthorized, e.kind)
        val limited = """{"code":1302,"msg":"并发数过高","success":false}"""
        val e2 = runCatching { ZhipuQuotaAdapter.parsePlan(limited.toByteArray(), sid(QuotaVendor.zhipu), now) }.exceptionOrNull() as QuotaFetchError
        assertEquals(QuotaError.Kind.rateLimited, e2.kind)
    }

    @Test fun `Zhipu balance - coding key with nothing is no card, pay-as-you-go zero is a card`() {
        val zero = """{"data":{"balance":0,"availableBalance":0,"rechargeAmount":0,"giveAmount":0}}"""
        assertNull(ZhipuQuotaAdapter.parseBalance(zero.toByteArray(), sid(QuotaVendor.zhipu), now, "¥", payg = false))
        val paid = """{"data":{"balance":120,"availableBalance":98.5,"rechargeAmount":100,"giveAmount":20}}"""
        val b = ZhipuQuotaAdapter.parseBalance(paid.toByteArray(), sid(QuotaVendor.zhipu), now, "¥", payg = false)!!
        assertTrue(b.pools.single().unit == QuotaUnit.Currency("CNY") && same(b.pools.single().amounts?.remaining, "98.5"))
        val payg = ZhipuQuotaAdapter.parseBalance(zero.toByteArray(), sid(QuotaVendor.zhipu), now, "$", payg = true)!!
        assertTrue(payg.pools.single().unit == QuotaUnit.Currency("USD") && same(payg.pools.single().amounts?.remaining, "0"))
    }

    @Test fun `Zhipu fetch - coding key asks plan only, api key asks plan and balance`() {
        val planBody = """{"success":true,"data":{"level":"pro","limits":[{"type":"TOKENS_LIMIT","unit":3,"number":5,"percentage":20,"nextResetTime":4102444800000}]}}"""
        val balBody = """{"data":{"balance":50,"availableBalance":42.5,"rechargeAmount":50,"giveAmount":0}}"""
        val coding = UrlTransport(mapOf(
            "open.bigmodel.cn/api/monitor/usage/quota/limit" to (200 to planBody),
        ))
        val o1 = fetch(ZhipuQuotaAdapter, desc("https://open.bigmodel.cn/api/coding/paas/v4"), coding).getOrThrow()
        assertTrue("coding key: no balance query", coding.hits == listOf("https://open.bigmodel.cn/api/monitor/usage/quota/limit"))
        assertTrue(o1.snapshot.pools.size == 1 && o1.isComplete)

        val payg = UrlTransport(mapOf(
            "open.bigmodel.cn/api/monitor/usage/quota/limit" to (200 to planBody),
            "open.bigmodel.cn/api/biz/account/query-customer-account-report" to (200 to balBody),
        ))
        val o2 = fetch(ZhipuQuotaAdapter, desc("https://open.bigmodel.cn/api/paas/v4"), payg).getOrThrow()
        assertTrue(o2.snapshot.pools.size == 2 && payg.hits.size == 2)

        val zai = UrlTransport(mapOf(
            "api.z.ai/api/monitor/usage/quota/limit" to (200 to planBody),
            "api.z.ai/api/biz/account/query-customer-account-report" to (200 to """{"data":{"balance":3,"availableBalance":3,"rechargeAmount":3,"giveAmount":0}}"""),
        ))
        val o3 = fetch(ZhipuQuotaAdapter, desc("https://api.z.ai/api/anthropic"), zai).getOrThrow()
        assertTrue(o3.snapshot.pools.any { it.unit == QuotaUnit.Currency("USD") })
    }

    // ── MiniMax ─────────────────────────────────────────────────────────────

    @Test fun `MiniMax plan - general bucket only, 75 percent and 96 percent left`() {
        val body = """{"model_remains":[{"model_name":"general","current_interval_remaining_percent":75,"current_interval_status":1,"current_weekly_remaining_percent":96,"current_weekly_status":1},{"model_name":"video","current_interval_remaining_percent":10,"current_interval_status":1}],"base_resp":{"status_code":0,"status_msg":"success"}}"""
        val s = MiniMaxQuotaAdapter.parsePlan(body.toByteArray(), sid(QuotaVendor.miniMax), now)
        val ws = s.pools.single().windows
        assertTrue(ws.map { it.id } == listOf("interval", "7d"))
        assertTrue(same(ws[0].reportedUsedFraction, "0.25") && same(ws[1].reportedUsedFraction, "0.04"))
    }

    @Test fun `MiniMax wallet - sk-api key on minimax_cn`() {
        val body = """{"base_resp":{"status_code":0,"status_msg":"success"},"available_amount":-0.05}"""
        val s = MiniMaxQuotaAdapter.parseWallet(body.toByteArray(), sid(QuotaVendor.miniMax), now)
        val p = s.pools.single()
        assertTrue(p.unit == QuotaUnit.Currency("CNY") && same(p.amounts?.remaining, "-0.05"))
        val t = UrlTransport(mapOf("api.minimax.cn/account/query_balance" to (200 to body)))
        val o = fetch(MiniMaxQuotaAdapter, desc("https://api.minimax.cn/v1"), t, key = "sk-api-x").getOrThrow()
        assertTrue(t.hits == listOf("https://api.minimax.cn/account/query_balance") && o.snapshot.pools.size == 1)
    }

    // ── Xiaomi MiMo ─────────────────────────────────────────────────────────

    @Test fun `Xiaomi balance and token plan`() {
        val bal = """{"balance_infos":[{"currency":"CNY","total_available":"500.50"},{"currency":"USD","total_available":"3"}]}"""
        val s = XiaomiMiMoQuotaAdapter.parseBalance(bal.toByteArray(), sid(QuotaVendor.xiaomiMiMo), now)
        assertTrue(s.pools.size == 2 && same(s.pools[0].amounts?.remaining, "500.5") && s.pools[0].unit == QuotaUnit.Currency("CNY"))
        val plan = """{"plan_code":"pro","period":{"start_at":"2026-12-01 00:00:00","end_at":"2027-01-01 00:00:00"},"quota":{"total_credits":1000,"used_credits":250,"remaining_credits":750}}"""
        val sp = XiaomiMiMoQuotaAdapter.parseTokenPlan(plan.toByteArray(), sid(QuotaVendor.xiaomiMiMo), now)
        val p = sp.pools.single()
        assertTrue(p.kind == QuotaPool.Kind.allowance && p.vendorLabel == "MiMo Token Plan" && sp.plan?.rawId == "pro")
        val w = p.windows.single()
        assertTrue(same(w.amounts?.total, "1000") && same(w.amounts?.used, "250") && same(w.amounts?.remaining, "750"))
        assertEquals(31L * 86400, w.durationSeconds)
        val t = UrlTransport(mapOf("api.xiaomimimo.com/v1/platform/balance" to (200 to bal)))
        assertTrue(fetch(XiaomiMiMoQuotaAdapter, desc("https://api.xiaomimimo.com/v1"), t).isSuccess)
        val t2 = UrlTransport(mapOf("token-plan-cn.xiaomimimo.com/v1/platform/token_plan" to (200 to plan)))
        assertTrue(fetch(XiaomiMiMoQuotaAdapter, desc("https://token-plan-cn.xiaomimimo.com/v1"), t2).isSuccess)
    }

    // ── StepFun ─────────────────────────────────────────────────────────────

    @Test fun `StepFun balance and Step Plan usage windows`() {
        val bal = """{"object":"account","type":"prepaid","balance":26.00,"total_cash_balance":0.00,"total_voucher_balance":26.00}"""
        val b = StepFunQuotaAdapter.parseBalance(bal.toByteArray(), sid(QuotaVendor.stepFun), now, "CNY", "api.stepfun.com/v1/accounts")
        assertTrue(b.pools.single().unit == QuotaUnit.Currency("CNY") && same(b.pools.single().amounts?.remaining, "26"))
        val usage = """{"schema_version":1,"plan":{"state":"known","family":"token","name":"Token-Plus-月付-官方原价","subscription":{"expires_at_ms":1769875200000}},"quota":{"state":"known","allowed":true,"reason":null,"windows":[{"type":"five_hour","used_percent":40,"resets_at_ms":1790680000000}],"credit_buckets":[{"type":"subscription","total":"1600000000","remaining":"983000000","used_percent":38.5625,"resets_at_ms":1792000000000,"expires_at_ms":1769875200000}]}}"""
        val s = StepFunQuotaAdapter.parsePlanUsage(usage.toByteArray(), sid(QuotaVendor.stepFun), now, "api.stepfun.com/step_plan/v1/usage")!!
        val ws = s.pools.single().windows
        assertTrue(ws.map { it.id } == listOf("5h", "credits"))
        assertTrue(same(ws[0].reportedUsedFraction, "0.40"))
        assertTrue(same(ws[1].amounts?.total, "1600000000") && same(ws[1].amounts?.remaining, "983000000"))
        assertEquals(1792000000000L, ws[1].resetsAt)
        assertEquals("Token-Plus-月付-官方原价", s.plan?.rawId)
        // no plan running: no card, no error
        val none = """{"plan":{"family":"none","name":null},"quota":{"allowed":false,"reason":"no_active_subscription","windows":[],"credit_buckets":[]}}"""
        assertNull(StepFunQuotaAdapter.parsePlanUsage(none.toByteArray(), sid(QuotaVendor.stepFun), now, "e"))
        // refused with windows -> windows held at 100%
        val refused = """{"plan":{"family":"token","name":"Plus"},"quota":{"allowed":false,"reason":"quota_exhausted","windows":[],"credit_buckets":[{"type":"subscription","total":"100","remaining":"0","used_percent":100}]}}"""
        val r = StepFunQuotaAdapter.parsePlanUsage(refused.toByteArray(), sid(QuotaVendor.stepFun), now, "e")!!
        assertTrue(same(r.pools.single().windows.single().reportedUsedFraction, "1"))
        // fetch: balance + plan only when base URL is /step_plan
        val t = UrlTransport(mapOf(
            "api.stepfun.com/v1/accounts" to (200 to bal),
            "api.stepfun.com/step_plan/v1/usage" to (200 to usage),
        ))
        val o = fetch(StepFunQuotaAdapter, desc("https://api.stepfun.com/step_plan/v1"), t).getOrThrow()
        assertTrue(o.snapshot.pools.size == 2 && t.hits.size == 2)
        val t2 = UrlTransport(mapOf("api.stepfun.com/v1/accounts" to (200 to bal)))
        val o2 = fetch(StepFunQuotaAdapter, desc("https://api.stepfun.com/v1"), t2).getOrThrow()
        assertTrue(o2.snapshot.pools.size == 1 && t2.hits == listOf("https://api.stepfun.com/v1/accounts"))
    }

    // ── Ollama ──────────────────────────────────────────────────────────────

    @Test fun `Ollama plan allowance plus purchased credits`() {
        val body = """{"included":{"balance_usd":72.5,"allowance_usd":100,"period":{"from":"2026-12-01T00:00:00Z","until":"2027-01-01T00:00:00Z"}},"purchased":{"balance_usd":25.0}}"""
        val s = OllamaQuotaAdapter.parse(body.toByteArray(), sid(QuotaVendor.ollama), now)
        assertTrue(s.pools.size == 2)
        val plan = s.pools[0]
        assertTrue(plan.id.rawValue.endsWith(":plan") && plan.kind == QuotaPool.Kind.usageWindow)
        val w = plan.windows.single()
        assertTrue(w.id == "month" && same(w.amounts?.total, "100") && same(w.amounts?.used, "27.5") && same(w.amounts?.remaining, "72.5"))
        assertTrue(s.pools[1].kind == QuotaPool.Kind.prepaidBalance && same(s.pools[1].amounts?.remaining, "25"))
        // legacy windows
        val legacy = """{"included":{"session":{"remaining_percent":60},"weekly":{"remaining_percent":80,"resets_at":"2027-01-01T00:00:00Z"}}}"""
        val l = OllamaQuotaAdapter.parse(legacy.toByteArray(), sid(QuotaVendor.ollama), now)
        assertTrue(l.pools.single().windows.map { it.id } == listOf("session", "weekly"))
        // purchased 0 beside a plan is no card
        val noBought = """{"included":{"balance_usd":10,"allowance_usd":10,"period":{"from":"2026-12-01T00:00:00Z","until":"2027-01-01T00:00:00Z"}},"purchased":{"balance_usd":0}}"""
        assertTrue(OllamaQuotaAdapter.parse(noBought.toByteArray(), sid(QuotaVendor.ollama), now).pools.size == 1)
    }

    // ── Mistral ─────────────────────────────────────────────────────────────

    @Test fun `Mistral budget - chat key shows vibe and api, api key shows api only`() {
        val budget = """{"vibe_budget":{"usage_percentage":42.5,"initial_budget":300.0,"currency":"EUR","reset_at":"2026-11-01T00:00:00Z","payg_enabled":false},"api_budget":{"usage_percentage":3.0,"initial_budget":50.0,"currency":"EUR","reset_at":"2026-11-01T00:00:00Z"}}"""
        val chat = MistralQuotaAdapter.parseBudget(budget.toByteArray(), sid(QuotaVendor.mistral), now, "chat", "Pro")
        assertTrue(chat.pools.single().windows.map { it.id } == listOf("month", "api-month"))
        val w = chat.pools.single().windows[0]
        assertTrue(same(w.amounts?.total, "300") && same(w.amounts?.used, "127.5") && same(w.reportedUsedFraction, "0.425"))
        assertEquals("Pro", chat.plan?.rawId)
        val api = MistralQuotaAdapter.parseBudget(budget.toByteArray(), sid(QuotaVendor.mistral), now, "api")
        assertTrue(api.pools.single().windows.map { it.id } == listOf("month"))
        val empty = MistralQuotaAdapter.parseBudget("""{"vibe_budget":{"usage_percentage":0,"initial_budget":0}}""".toByteArray(), sid(QuotaVendor.mistral), now, "chat")
        assertTrue(empty.pools.isEmpty())
        val t = UrlTransport(mapOf(
            "console.mistral.ai/api/vibe/whoami" to (200 to """{"plan_type":"chat"}"""),
            "api.mistral.ai/v1/billing/budget" to (200 to budget),
            "api.mistral.ai/v1/billing/subscription" to (200 to """{"plan_name":"INDIVIDUAL"}"""),
        ))
        val o = fetch(MistralQuotaAdapter, desc("https://api.mistral.ai/v1"), t).getOrThrow()
        assertTrue(o.snapshot.pools.single().vendorLabel == "Pro")
        val t2 = UrlTransport(mapOf("console.mistral.ai/api/vibe/whoami" to (200 to """{"plan_type":"other"}""")))
        val o2 = fetch(MistralQuotaAdapter, desc("https://api.mistral.ai/v1"), t2).getOrThrow()
        assertTrue(o2.snapshot.pools.isEmpty() && t2.hits.size == 1)
    }

    // ── Synthetic ───────────────────────────────────────────────────────────

    @Test fun `Synthetic quotas - current, previous and legacy shapes`() {
        val cur = """{"planWeeklyLimit":{"percentRemaining":85,"nextRegenAt":"2027-01-01T00:00:00Z"},"search":{"hourly":{"used":3}}}"""
        val w = SyntheticQuotaAdapter.parse(cur.toByteArray(), sid(QuotaVendor.synthetic), now).pools.single().windows.single()
        assertTrue(w.id == "7d" && same(w.reportedUsedFraction, "0.15"))
        val prev = """{"rollingFiveHourLimit":{"max":100,"remaining":40,"limited":false,"nextTickAt":"2026-12-20T00:00:00Z"},"weeklyTokenLimit":{"percentRemaining":90}}"""
        val ws = SyntheticQuotaAdapter.parse(prev.toByteArray(), sid(QuotaVendor.synthetic), now).pools.single().windows
        assertTrue(ws.map { it.id } == listOf("5h", "7d") && same(ws[0].reportedUsedFraction, "0.6") && same(ws[1].reportedUsedFraction, "0.1"))
        val legacy = """{"subscription":{"limit":1000,"requests":250,"renewsAt":"2026-12-21T00:00:00Z"}}"""
        val l = SyntheticQuotaAdapter.parse(legacy.toByteArray(), sid(QuotaVendor.synthetic), now).pools.single().windows.single()
        assertTrue(same(l.amounts?.total, "1000") && same(l.amounts?.used, "250") && same(l.reportedUsedFraction, "0.25"))
        val err = runCatching { SyntheticQuotaAdapter.parse("""{"error":"unauthorized"}""".toByteArray(), sid(QuotaVendor.synthetic), now) }.exceptionOrNull() as QuotaFetchError
        assertEquals(QuotaError.Kind.badResponse, err.kind)
    }

    // ── Vercel ──────────────────────────────────────────────────────────────

    @Test fun `Vercel credits - balance with Token Pass part, 403 is no card`() {
        val body = """{"balance":"95.50","token_pass":{"remaining":"12.34"},"total_used":"4.50"}"""
        val s = VercelQuotaAdapter.parse(body.toByteArray(), sid(QuotaVendor.vercel), now)
        val p = s.pools.single()
        assertTrue(same(p.amounts?.remaining, "95.5") && p.amounts?.breakdown?.size == 1 &&
            same(p.amounts!!.breakdown[0].amount, "12.34") && p.amounts!!.breakdown[0].role == QuotaAmounts.Role.Other("Token Pass"))
        val t = UrlTransport(mapOf("ai-gateway.vercel.sh/v1/credits" to (403 to "{}")))
        val o = fetch(VercelQuotaAdapter, desc("https://ai-gateway.vercel.sh/v1"), t).getOrThrow()
        assertTrue(o.snapshot.pools.isEmpty() && o.isComplete)
    }

    // ── ModelScope / AiHubMix ───────────────────────────────────────────────

    @Test fun `ModelScope balance uses available_balance and the site's unit`() {
        val body = """{"data":{"total_balance":120,"available_balance":100.5,"frozen_balance":19.5}}"""
        val cn = ModelScopeQuotaAdapter.parse(body.toByteArray(), sid(QuotaVendor.modelScope), now, "魔粒")
        assertTrue(cn.pools.single().unit == QuotaUnit.Custom("魔粒") && same(cn.pools.single().amounts?.remaining, "100.5"))
        val t = UrlTransport(mapOf("modelscope.ai/openapi/v1/magicubes/balance" to (200 to body)))
        val o = fetch(ModelScopeQuotaAdapter, desc("https://api-inference.modelscope.ai/v1"), t).getOrThrow()
        assertTrue(t.hits == listOf("https://modelscope.ai/openapi/v1/magicubes/balance") && o.snapshot.pools.single().unit == QuotaUnit.Custom("Magicubes"))
    }

    @Test fun `AiHubMix remain - a limited key reads, an unlimited one is an error`() {
        val ok = AiHubMixQuotaAdapter.parse("""{"object":"list","total_usage":12.5}""".toByteArray(), sid(QuotaVendor.aiHubMix), now)
        assertTrue(same(ok.pools.single().amounts?.remaining, "12.5"))
        val neg = runCatching { AiHubMixQuotaAdapter.parse("""{"object":"list","total_usage":-1}""".toByteArray(), sid(QuotaVendor.aiHubMix), now) }.exceptionOrNull() as QuotaFetchError
        assertEquals(QuotaError.Kind.unsupportedResponse, neg.kind)
        assertTrue(neg.detail.contains("no limit"))
        val sentinel = runCatching { AiHubMixQuotaAdapter.parse("""{"object":"list","total_usage":100000000}""".toByteArray(), sid(QuotaVendor.aiHubMix), now) }.exceptionOrNull() as QuotaFetchError
        assertEquals(QuotaError.Kind.unsupportedResponse, sentinel.kind)
    }

    // ── Command Code ────────────────────────────────────────────────────────

    @Test fun `Command Code credits - windows and plan credits`() {
        val body = """{"credits":{"planId":"individual-goat-monthly","monthlyCredits":41.2,"purchasedCredits":5,"freeCredits":0},"windowLimits":{"limited":true,"fiveHour":{"used":3.1,"cap":10,"resetAt":1790000000000},"weekly":{"used":12,"cap":40,"resetAt":1790400000000}}}"""
        val s = CommandCodeQuotaAdapter.parse(body.toByteArray(), sid(QuotaVendor.commandCode), now)
        val p = s.pools.single()
        assertTrue(p.vendorLabel == "Command Code GOAT" && s.plan?.rawId == "GOAT")
        val ws = p.windows
        assertTrue(ws.map { it.id } == listOf("5h", "7d", "credits"))
        assertTrue(same(ws[0].amounts?.total, "10") && same(ws[1].amounts?.total, "40") && same(ws[2].amounts?.remaining, "41.2"))
        assertEquals(1790000000000L, ws[0].resetsAt)
        // no plan id, credits only -> a plain USD balance
        val bare = """{"credits":{"monthlyCredits":0,"purchasedCredits":7.5,"freeCredits":0}}"""
        val b = CommandCodeQuotaAdapter.parse(bare.toByteArray(), sid(QuotaVendor.commandCode), now).pools.single()
        assertTrue(b.kind == QuotaPool.Kind.prepaidBalance && same(b.amounts?.remaining, "7.5"))
    }

    // ── OpenCode Go ─────────────────────────────────────────────────────────

    @Test fun `OpenCode Go usage - rolling, weekly, monthly, Zen has no query`() {
        val body = """{"usage":{"rolling":{"status":"ok","percent":37,"resetsAt":"2026-12-20T00:00:00Z"},"weekly":{"percent":10},"monthly":{"percent":0}}}"""
        val s = OpenCodeGoQuotaAdapter.parse(body.toByteArray(), sid(QuotaVendor.openCode), now)
        val ws = s.pools.single().windows
        assertTrue(ws.map { it.id } == listOf("5h", "7d", "month"))
        assertTrue(same(ws[0].reportedUsedFraction, "0.37") && ws[0].resetsAt != null)
        assertNull("zero percent -> no reset time", ws[2].resetsAt)
        val go = desc("https://opencode.ai/zen/go/v1", openCode = true)
        assertTrue(OpenCodeGoQuotaAdapter.capability(go).active)
        assertTrue(OpenCodeGoQuotaAdapter.capability(desc("https://opencode.ai/inference/go/openai/v1", openCode = true)).active)
        assertFalse(OpenCodeGoQuotaAdapter.capability(desc("https://opencode.ai/zen/v1", openCode = true)).active)
        assertTrue(QuotaVendorDetector.vendor(desc("https://opencode.ai/zen/go/v1", openCode = true)) == QuotaVendor.openCode)
        assertTrue(QuotaAdapterRegistry.adapter(QuotaVendor.openCode) is OpenCodeGoQuotaAdapter)
    }

    // ── OpenRouter free models daily (magpie balance_openrouter_free_test.go) ──

    @Test fun `OpenRouter free daily window - magpie's table`() {
        val cases = listOf(
            Triple("""{"data":{"free_model_daily_requests":{"used":12,"limit":50,"remaining":38}}}""", true, "12"),
            Triple("""{"data":{"free_model_daily_requests":{"used":"12","limit":"50","remaining":"38"}}}""", true, "12"),
            Triple("""{"data":{"free_model_daily_requests":{"limit":1000,"remaining":750}}}""", true, "250"),
            Triple("""{"data":{"free_model_daily_requests":{"used":0,"limit":50,"remaining":50}}}""", true, "0"),
            Triple("""{"data":{"free_model_daily_requests":{"used":1004,"limit":1000,"remaining":0}}}""", true, "1004"),
            Triple("""{"data":{"label":"x","usage":0}}""", false, ""),
            Triple("""{"data":{"free_model_daily_requests":null}}""", false, ""),
            Triple("""{"data":{"free_model_daily_requests":{"used":3}}}""", false, ""),
            Triple("""{"data":{"free_model_daily_requests":{"used":3,"limit":0,"remaining":0}}}""", false, ""),
            Triple("""{"data":{"free_model_daily_requests":{"used":3,"limit":"n/a"}}}""", false, ""),
            Triple("""{"data":{"free_model_daily_requests":{"limit":50}}}""", false, ""),
            Triple("""{"error":{"code":401,"message":"No auth credentials found"}}""", false, ""),
            Triple("<html>", false, ""),
        )
        // 2026-12-09 23:59:30 CST = 2026-12-09 15:59:30 UTC -> resets 2026-12-10 00:00 UTC
        val at = 1796831970000L
        for ((body, ok, used) in cases) {
            val w = OpenRouterQuotaAdapter.parseKeyFreeDaily(body.toByteArray(), at)
            assertEquals(body, ok, w != null)
            if (w == null) continue
            assertTrue(body, same(w.amounts?.used, used))
            assertEquals(body, 1796860800000L, w.resetsAt)
            assertEquals(body, 24 * 3600L, w.durationSeconds)
        }
        // past the limit: share held at 100%
        val past = OpenRouterQuotaAdapter.parseKeyFreeDaily("""{"data":{"free_model_daily_requests":{"used":1004,"limit":1000,"remaining":0}}}""".toByteArray(), at)!!
        assertTrue(same(past.reportedUsedFraction, "1"))
    }

    // ── SiliconFlow retired query ───────────────────────────────────────────

    @Test fun `SiliconFlow 410 or code 20092 says the query is retired`() {
        for ((code, body) in listOf(410 to """{"code":20092,"message":"gone"}""", 200 to """{"code":20092,"message":"gone"}""")) {
            val t = UrlTransport(mapOf("api.siliconflow.cn/v1/user/info" to (code to body)))
            val e = fetch(SiliconFlowQuotaAdapter, desc("https://api.siliconflow.cn/v1"), t).exceptionOrNull() as QuotaFetchError
            assertEquals(QuotaError.Kind.notFound, e.kind)
            assertTrue(e.detail.contains("retired"))
        }
    }

    // ── Relay: new-api and sub2api, magpie's reads ──────────────────────────

    private val rsub = QuotaSubjectID(QuotaVendor.customRelay, "k")
    private fun rdesc(base: String?) = QuotaInstanceDescriptor("i", "L", QuotaInstanceDescriptor.ProviderKind.openAI, false, true, base)

    @Test fun `New API - 1 dollar is 500000 units and an unlimited key falls back to the account user_quota`() {
        val plain = """{"code":true,"data":{"name":"Default Token","total_granted":1000000,"total_used":250000,"total_available":750000,"unlimited_quota":false}}"""
        val p1 = RelayQuotaAdapter.parseNewAPI(plain.toByteArray(), rsub, "r", now).pools.single()
        assertTrue(p1.unit == QuotaUnit.Currency("USD") && same(p1.amounts?.total, "2") && same(p1.amounts?.used, "0.5") && same(p1.amounts?.remaining, "1.5"))
        val unl = """{"code":true,"data":{"name":"x","total_granted":0,"total_used":0,"total_available":-4280000,"unlimited_quota":true,"user_quota":{"total_available":2500000,"subscription_available":500000}}}"""
        val p2 = RelayQuotaAdapter.parseNewAPI(unl.toByteArray(), rsub, "r", now).pools.single()
        assertTrue("wallet + plan summed, not the key's -$8.56", same(p2.amounts?.remaining, "6") && p2.vendorLabel?.endsWith("account") == true)
        val unlPlanOnly = """{"code":true,"data":{"total_granted":0,"unlimited_quota":true,"user_quota":{"subscription_available":1000000}}}"""
        val p3 = RelayQuotaAdapter.parseNewAPI(unlPlanOnly.toByteArray(), rsub, "r", now).pools.single()
        assertTrue(same(p3.amounts?.remaining, "2") && p3.vendorLabel?.endsWith("plan") == true)
        val unlNone = """{"code":true,"data":{"total_granted":0,"unlimited_quota":true}}"""
        val e = runCatching { RelayQuotaAdapter.parseNewAPI(unlNone.toByteArray(), rsub, "r", now) }.exceptionOrNull() as QuotaFetchError
        assertTrue(e.kind == QuotaError.Kind.unsupportedResponse && e.detail.contains("Allow querying user quota"))
    }

    // ── infistar.ai: unlimited new-api key, relay tells no user_quota ───────

    private val infistarToken = """{"code":true,"data":{"expires_at":0,"model_limits":{},"model_limits_enabled":false,"name":"默认令牌","object":"token_usage","total_available":477613,"total_granted":500000,"total_used":22387,"unlimited_quota":true},"message":"ok"}"""
    private val infistarUsage = """{"object":"list","total_usage":4.4774}"""

    @Test fun `New API unlimited key with no user_quota shows spend beside unlimited, not an error`() {
        // the relay's own query says unlimited and tells no account quota
        assertTrue(RelayQuotaAdapter.newAPINeedsBillingUsage(infistarToken.toByteArray()))
        val p = RelayQuotaAdapter.parseNewAPI(infistarToken.toByteArray(), rsub, "infistar.ai", now, infistarUsage.toByteArray()).pools.single()
        assertTrue(p.unlimited && p.kind == QuotaPool.Kind.allowance && p.unit == QuotaUnit.Currency("USD"))
        assertTrue(p.vendorLabel == "New API · 默认令牌 · unlimited")
        assertTrue(same(p.amounts?.used, "0.044774") && p.amounts?.remaining == null && p.amounts?.total == null)
        // no usage reply either: still the relay's own message, never $0
        val e = runCatching { RelayQuotaAdapter.parseNewAPI(infistarToken.toByteArray(), rsub, "infistar.ai", now) }.exceptionOrNull() as QuotaFetchError
        assertTrue(e.kind == QuotaError.Kind.unsupportedResponse && e.detail.contains("Allow querying user quota"))
        // the fetch path asks /v1/dashboard/billing/usage only for this shape
        val t = UrlTransport(mapOf(
            "relay.example.com/api/usage/token" to (200 to infistarToken),
            "relay.example.com/v1/dashboard/billing/usage" to (200 to infistarUsage),
        ))
        val o = fetch(RelayQuotaAdapter, desc("https://relay.example.com/v1"), t, key = "sk-relay").getOrThrow()
        assertEquals(RelayKind.newAPI, o.relayKind)
        assertTrue(t.hits.contains("https://relay.example.com/v1/dashboard/billing/usage"))
        val q = o.snapshot.pools.single()
        assertTrue(q.unlimited && same(q.amounts?.used, "0.044774"))
        // a normal key never asks the billing usage
        val t2 = UrlTransport(mapOf("relay.example.com/api/usage/token" to (200 to """{"code":true,"data":{"total_granted":1000000,"total_used":250000,"total_available":750000,"unlimited_quota":false}}""")))
        val o2 = fetch(RelayQuotaAdapter, desc("https://relay.example.com/v1"), t2, key = "sk-relay").getOrThrow()
        assertTrue(o2.snapshot.pools.single().amounts?.remaining != null)
        assertFalse(t2.hits.any { it.contains("dashboard/billing/usage") })
    }

    @Test fun `Sub2API plan - day, week and month windows, remaining is never a balance`() {
        val body = """{"mode":"unrestricted","isValid":true,"planName":"Pro","unit":"USD","remaining":12.5,"subscription":{"daily_usage_usd":2,"weekly_usage_usd":5,"monthly_usage_usd":20,"daily_limit_usd":10,"weekly_limit_usd":50,"monthly_limit_usd":200,"weekly_window_start":"2027-01-14T00:00:00Z","expires_at":"2027-02-18T00:00:00Z"}}"""
        val p = RelayQuotaAdapter.parseSub2API(body.toByteArray(), rsub, "r", now).pools.single()
        assertTrue(p.kind == QuotaPool.Kind.usageWindow && p.vendorLabel == "Sub2API · Pro")
        assertTrue(p.windows.map { it.id } == listOf("day", "7d", "month"))
        assertTrue(same(p.windows[0].amounts?.total, "10") && same(p.windows[1].amounts?.remaining, "45") && same(p.windows[2].amounts?.total, "200"))
        assertNotNull(p.windows[1].resetsAt)
        // week passed: its spend resets to 0 and reset time is unknown
        val stale = """{"mode":"unrestricted","isValid":true,"planName":"Pro","subscription":{"weekly_usage_usd":5,"weekly_limit_usd":50,"weekly_window_start":"2026-01-01T00:00:00Z"}}"""
        val sw = RelayQuotaAdapter.parseSub2API(stale.toByteArray(), rsub, "r", now).pools.single().windows.single()
        assertTrue(same(sw.amounts?.used, "0") && sw.resetsAt == null)
        // no subscription running -> error
        val none = """{"mode":"unrestricted","isValid":true,"planName":"Pro","remaining":0}"""
        val e = runCatching { RelayQuotaAdapter.parseSub2API(none.toByteArray(), rsub, "r", now) }.exceptionOrNull() as QuotaFetchError
        assertEquals(QuotaError.Kind.badResponse, e.kind)
        // plan with no limits -> unlimited
        val unlim = """{"mode":"unrestricted","isValid":true,"planName":"Flat","subscription":{"daily_usage_usd":1,"weekly_usage_usd":1,"monthly_usage_usd":1}}"""
        assertTrue(RelayQuotaAdapter.parseSub2API(unlim.toByteArray(), rsub, "r", now).pools.single().unlimited)
    }

    @Test fun `Sub2API key rate_limits - 5h, 1d, 7d windows beside the wallet`() {
        val body = """{"isValid":true,"balance":50,"rate_limits":[{"window":"5h","limit":10,"used":2,"reset_at":"2026-12-20T00:00:00Z"},{"window":"1d","limit":20,"used":5},{"window":"7d","limit":80,"used":12.5,"reset_at":"2026-12-25T00:00:00Z"}]}"""
        val p = RelayQuotaAdapter.parseSub2API(body.toByteArray(), rsub, "r", now).pools.single()
        assertTrue(same(p.amounts?.remaining, "50") && p.vendorLabel == "Sub2API wallet")
        assertTrue(p.windows.map { it.id } == listOf("5h", "day", "7d"))
        assertTrue(same(p.windows[0].reportedUsedFraction, "0.2") && same(p.windows[1].reportedUsedFraction, "0.25") && same(p.windows[2].reportedUsedFraction, "0.15625"))
    }

    @Test fun `OpenAI billing credit_grants - total_available dollars`() {
        val s = RelayQuotaAdapter.parseOpenAIBilling(
            """{"total_granted":100,"total_used":30,"total_available":70}""".toByteArray(), null, rsub, "r", now,
        ).pools.single()
        assertTrue(s.kind == QuotaPool.Kind.prepaidBalance && same(s.amounts?.remaining, "70") && same(s.amounts?.total, "100"))
        val t = UrlTransport(mapOf(
            "/v1/usage" to (404 to "no"),
            "/api/usage/token" to (404 to "no"),
            "/v1/dashboard/billing/subscription" to (404 to "no"),
            "/v1/dashboard/billing/credit_grants" to (200 to """{"total_granted":100,"total_used":30,"total_available":70}"""),
        ))
        val o = fetch(RelayQuotaAdapter, rdesc("https://relay.example.com/v1"), t, key = "sk-relay").getOrThrow()
        assertTrue(o.relayKind == RelayKind.openAIBilling && same(o.snapshot.pools.single().amounts?.remaining, "70"))
    }

    // ── Wiring ──────────────────────────────────────────────────────────────

    @Test fun `every magpie vendor routes to its adapter and a console link`() {
        val hosts = mapOf(
            "https://open.bigmodel.cn/api/coding/paas/v4" to QuotaVendor.zhipu,
            "https://api.z.ai/api/anthropic" to QuotaVendor.zhipu,
            "https://api.minimax.cn/v1" to QuotaVendor.miniMax,
            "https://api.stepfun.com/v1" to QuotaVendor.stepFun,
            "https://ollama.com/v1" to QuotaVendor.ollama,
            "https://api.mistral.ai/v1" to QuotaVendor.mistral,
            "https://api.synthetic.new/v1" to QuotaVendor.synthetic,
            "https://ai-gateway.vercel.sh/v1" to QuotaVendor.vercel,
            "https://api-inference.modelscope.cn/v1" to QuotaVendor.modelScope,
            "https://aihubmix.com/v1" to QuotaVendor.aiHubMix,
            "https://api.commandcode.ai/provider/v1" to QuotaVendor.commandCode,
            "https://token-plan-sgp.xiaomimimo.com/v1" to QuotaVendor.xiaomiMiMo,
        )
        for ((base, vendor) in hosts) {
            val d = desc(base)
            assertEquals(base, vendor, QuotaVendorDetector.vendor(d))
            val a = QuotaAdapterRegistry.adapter(vendor)
            assertTrue("$base active", a.capability(d).active)
            assertFalse("$base not a relay", a is RelayQuotaAdapter)
            assertNotNull("$base console link", QuotaConsoleLink.url(d))
        }
    }
}
