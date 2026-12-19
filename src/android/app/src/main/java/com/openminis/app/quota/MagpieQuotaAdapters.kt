package com.openminis.app.quota

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.async
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.math.BigDecimal
import java.math.MathContext
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

// [YF-magpie-quota] Provider key quota / balance queries, ported 1:1 from
// yetone/magpie (internal/provider/balance.go, planquota.go, stepfun_plan.go,
// mistral_plan.go, ollama_usage.go, commandcode_plan.go, balance.go's
// readOpenRouterFreeDaily / readZhipuBalance / readMiniMaxBalance /
// readXiaomiBalance / readStepFun / readVercelCredits / readModelScope /
// readAiHubMix / readAiHubMixAccount, and internal/provider/sub2api_usage.go).
//
// Every parser below mirrors the Go reader it is named after: same endpoints,
// same JSON field paths, same currency signs, same "no balance is an error,
// never zero" rule, same status handling. The Go tests' sample payloads are
// reused in MagpieQuotaTest so the two implementations agree byte for byte.

private val HUNDRED_D = BigDecimal(100)

private fun BigDecimal.normalized(): BigDecimal = if (signum() == 0) BigDecimal.ZERO else stripTrailingZeros()

private fun pctOf(used: BigDecimal, total: BigDecimal): BigDecimal =
    used.divide(total, MathContext.DECIMAL128).multiply(HUNDRED_D).normalized()

/** Raw path of the configured base URL, lower-cased, no trailing slash. */
internal fun QuotaInstanceDescriptor.basePath(): String =
    runCatching { java.net.URI(customBaseURL?.trim().orEmpty()).rawPath }.getOrNull()
        ?.lowercase()?.trimEnd('/').orEmpty()

internal fun QuotaInstanceDescriptor.hasPath(fragment: String): Boolean =
    basePath().contains(fragment.lowercase())

/** "yyyy-MM-dd HH:mm:ss" (UTC) as MiniMax / Xiaomi send times, or epoch millis. */
private fun parseDateTime(raw: String?): Long? {
    val s = raw?.trim().orEmpty()
    if (s.isEmpty()) return null
    s.toDoubleOrNull()?.let { n ->
        if (n <= 0) return null
        return if (n > 1e11) n.toLong() else (n * 1000).toLong()
    }
    for (pattern in listOf("yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd'T'HH:mm:ss")) {
        val f = SimpleDateFormat(pattern, Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        runCatching { f.parse(s)?.time }.getOrNull()?.let { return it }
    }
    ClaudeSubscriptionQuotaAdapter.parseIsoDate(s)?.let { return it }
    return null
}

private fun JsonObject.timeField(key: String): Long? {
    val el = this[key] as? JsonPrimitive ?: return null
    if (el.isString) return parseDateTime(el.content)
    return QuotaDecimalParser.parse(el)?.toDouble()?.let { n ->
        if (n <= 0) null else if (n > 1e11) n.toLong() else (n * 1000).toLong()
    }
}

// MARK: - Zhipu / Z.ai envelope (zhipu_envelope.go)

object ZhipuEnvelope {
    data class Refusal(val code: Int, val msg: String)

    /** `{"code":1000,"msg":"身份验证失败。","success":false}` read as a refusal. */
    fun refusal(data: ByteArray): Refusal? {
        val o = runCatching { QuotaHttp.json.parseToJsonElement(data.decodeToString()) as? JsonObject }.getOrNull()
            ?: return null
        val success = o["success"] as? JsonPrimitive ?: return null
        if (success.content.toBooleanStrictOrNull() != false) return null
        val code = QuotaDecimalParser.parse(o["code"])?.toInt() ?: 0
        val msg = (o["msg"] as? JsonPrimitive)?.content?.trim().orEmpty()
        return if (code != 0 || msg.isNotEmpty()) Refusal(code, msg) else null
    }

    fun keyRefused(code: Int): Boolean = code in 1000..1005

    /** HTTP status Zhipu gives a business error code (docs.bigmodel.cn API-code table). */
    fun codeStatus(code: Int): Int = when {
        code in 1000..1005 -> 401
        code == 1113 || code in 1302..1399 -> 429
        code == 1220 -> 403
        code in 1210..1229 || code == 1261 || code == 1301 -> 400
        else -> 502
    }

    /** Maps a refusal to the QuotaFetchError the store expects, or null. */
    fun toError(r: Refusal, endpoint: String): QuotaFetchError {
        val status = codeStatus(r.code)
        val kind = when (status) {
            401 -> QuotaError.Kind.unauthorized
            403 -> QuotaError.Kind.forbidden
            429 -> QuotaError.Kind.rateLimited
            400 -> QuotaError.Kind.badResponse
            else -> QuotaError.Kind.server
        }
        return QuotaFetchError(kind, "Zhipu code ${r.code}: ${r.msg.ifEmpty { "refused" }}", status)
    }
}

private fun zhipuErrorOrNull(data: ByteArray, endpoint: String): QuotaFetchError? =
    ZhipuEnvelope.refusal(data)?.let { ZhipuEnvelope.toError(it, endpoint) }

// MARK: - Zhipu / Z.ai (plan windows + account balance)

/**
 * 1:1 port of magpie's Zhipu/Z.ai sources:
 *  - plan:   GET {host}/api/monitor/usage/quota/limit  (readZhipuPlan)
 *  - balance GET {host}/api/biz/account/query-customer-account-report
 *            (readZhipuBalance), only when the base URL is not the Coding
 *            Plan's /api/coding path.
 * host is open.bigmodel.cn (¥) or api.z.ai ($).
 */
object ZhipuQuotaAdapter : ProviderQuotaAdapter {
    override val adapterId = "zhipu.plan+balance"
    override val vendor = QuotaVendor.zhipu
    val hosts = listOf("open.bigmodel.cn", "api.z.ai")
    const val PLAN_PATH = "/api/monitor/usage/quota/limit"
    const val BALANCE_PATH = "/api/biz/account/query-customer-account-report"

    override fun capability(d: QuotaInstanceDescriptor) =
        QuotaCapability.activeQuery(QuotaSource.providerDashboardAPI, QuotaConfidence.observedClient)

    override suspend fun fetch(ctx: QuotaFetchContext): QuotaFetchOutcome = coroutineScope {
        val host = ctx.descriptor.customHost?.takeIf { it in hosts } ?: hosts[0]
        val sign = if (host == "api.z.ai") "$" else "¥"
        val coding = ctx.descriptor.hasPath("/api/coding/")
        val payg = ctx.descriptor.basePath() == "/api/paas/v4"
        val planDeferred = async {
            runCatching { run(ctx, "https://$host$PLAN_PATH", host) }
        }
        val balanceDeferred = async {
            if (coding) Result.success(null) else runCatching { runBalance(ctx, host, sign, payg) }
        }
        combine(planDeferred.await(), balanceDeferred.await(), ctx, sign)
    }

    private suspend fun run(ctx: QuotaFetchContext, url: String, host: String): UpstreamQuotaSnapshot {
        // Zhipu takes the bare key as the Authorization on the plan query.
        val r = ctx.transport.get(url, RAW_AUTH_PREFIX + ctx.credential)
        QuotaHttp.error(r, host + PLAN_PATH, ctx.now)?.let { throw it }
        zhipuErrorOrNull(r.body, PLAN_PATH)?.let { throw it }
        return parsePlan(r.body, ctx.subjectId, ctx.now, host + PLAN_PATH)
    }

    private suspend fun runBalance(ctx: QuotaFetchContext, host: String, sign: String, payg: Boolean): UpstreamQuotaSnapshot {
        val url = "https://$host$BALANCE_PATH"
        val r = ctx.transport.get(url, ctx.credential)
        QuotaHttp.error(r, host + BALANCE_PATH, ctx.now)?.let { throw it }
        zhipuErrorOrNull(r.body, BALANCE_PATH)?.let { throw it }
        return parseBalance(r.body, ctx.subjectId, ctx.now, sign, payg, host + BALANCE_PATH)
            ?: throw QuotaFetchError(QuotaError.Kind.unsupportedResponse, "no Zhipu balance to show for this key")
    }

    private fun combine(
        plan: Result<UpstreamQuotaSnapshot>,
        balance: Result<UpstreamQuotaSnapshot?>,
        ctx: QuotaFetchContext,
        sign: String,
    ): QuotaFetchOutcome {
        val pools = mutableListOf<QuotaPool>()
        val bindings = mutableListOf<QuotaPoolBinding>()
        val errors = mutableListOf<QuotaFetchError>()
        var planOk = false
        var balanceOk = false
        plan.fold(
            onSuccess = { s -> pools += s.pools; bindings += s.bindings; planOk = true },
            onFailure = { errors += (it as? QuotaFetchError ?: QuotaFetchError(QuotaError.Kind.network, it.javaClass.simpleName)) },
        )
        balance.fold(
            onSuccess = { s ->
                if (s != null) { pools += s.pools; bindings += s.bindings }
                balanceOk = true
            },
            onFailure = { errors += (it as? QuotaFetchError ?: QuotaFetchError(QuotaError.Kind.network, it.javaClass.simpleName)) },
        )
        if (!planOk && !balanceOk) {
            val auth = errors.firstOrNull { it.kind == QuotaError.Kind.unauthorized || it.kind == QuotaError.Kind.forbidden }
            throw auth ?: errors.first()
        }
        // A pay-as-you-go key answers the plan query with no windows: that is
        // not a failure, the balance is the card.
        if (pools.isEmpty()) {
            val first = errors.firstOrNull { it.kind != QuotaError.Kind.unsupportedResponse }
            if (first != null) throw first
        }
        val prov = QuotaProvenance(QuotaSource.providerDashboardAPI, QuotaConfidence.observedClient, adapterId, "zhipu", null)
        return QuotaFetchOutcome(
            UpstreamQuotaSnapshot(
                subjectId = ctx.subjectId, provenance = prov, capturedAt = ctx.now,
                pools = pools, bindings = bindings,
            ),
            isComplete = planOk && balanceOk, partialErrors = errors,
        )
    }

    /** readZhipuPlan: `data.limits[]` with unit 3 = hours, 6 = weeks; TIME_LIMIT aside. */
    fun parsePlan(data: ByteArray, subjectId: QuotaSubjectID, now: Long, endpoint: String = "open.bigmodel.cn$PLAN_PATH"): UpstreamQuotaSnapshot {
        // zhipuEnvelope first (magpie readZhipuPlan): a refused key (1000-1005)
        // or a rate limit in the 200 envelope (1302, 1303...) is said as that
        // status, before the body is read as a plan.
        ZhipuEnvelope.refusal(data)?.let { throw ZhipuEnvelope.toError(it, endpoint) }
        val o = QuotaHttp.jsonObject(data, endpoint)
        val prov = QuotaProvenance(QuotaSource.providerDashboardAPI, QuotaConfidence.observedClient, adapterId, endpoint)
        val success = (o["success"] as? JsonPrimitive)?.content?.toBooleanStrictOrNull()
        val d = o.obj("data")
        if (success == false || d == null) {
            val msg = (o["msg"] as? JsonPrimitive)?.content.orEmpty()
            throw QuotaFetchError(QuotaError.Kind.unsupportedResponse, msg.ifEmpty { "no plan in the reply" })
        }
        val level = d.str("level")
        val windows = mutableListOf<QuotaWindow>()
        val usedIds = HashMap<String, Int>()
        fun unique(id: String): String {
            val n = (usedIds[id] ?: 0) + 1
            usedIds[id] = n
            return if (n == 1) id else "$id #$n"
        }
        for (el in d.arr("limits").orEmpty()) {
            val l = el as? JsonObject ?: continue
            val type = l.str("type").orEmpty()
            val unit = l.dec("unit")?.toInt() ?: 0
            val number = l.dec("number")?.toInt() ?: 0
            val pct = l.dec("percentage")
            val reset = l.dec("nextResetTime")?.toLong()?.takeIf { it > 0 }
            val isTimeLimit = type.equals("TIME_LIMIT", ignoreCase = true)
            if (isTimeLimit) continue // the month's MCP tool calls: aside, never gates models
            val (id, span) = when {
                unit == 3 -> {
                    val n = if (number <= 0) 5 else maxOf(number, 1)
                    "${n}h" to n * 3600L
                }
                unit == 6 -> "7d" to 7 * 86400L
                else -> "allowance" to null
            }
            windows += QuotaWindow(
                id = unique(id),
                durationSeconds = span,
                isRolling = span != null,
                reportedUsedFraction = pct?.let { it.divide(HUNDRED_D).normalized() },
                resetsAt = reset,
                observedAt = now,
                provenance = prov,
            )
        }
        if (windows.isEmpty()) {
            throw QuotaFetchError(QuotaError.Kind.unsupportedResponse, "no plan limits in $endpoint")
        }
        val key = QuotaPoolKey.of(subjectId, "plan")
        val pool = QuotaPool(
            id = key, subjectId = subjectId, kind = QuotaPool.Kind.usageWindow,
            unit = QuotaUnit.PercentOnly,
            vendorLabel = if (level.isNullOrEmpty()) "Zhipu plan" else "Zhipu $level",
            windows = windows, provenance = prov, observedAt = now,
        )
        return UpstreamQuotaSnapshot(
            subjectId = subjectId, provenance = prov, capturedAt = now,
            plan = level?.takeIf { it.isNotEmpty() }?.let { QuotaPlan(it) },
            pools = listOf(pool),
            bindings = listOf(QuotaPoolBinding(key, QuotaPoolBinding.Target.Subject, QuotaPoolBinding.Evidence.assumedSubjectWide)),
        )
    }

    /**
     * readZhipuBalance: availableBalance is what is left to spend. A Coding
     * Plan key that was never paid/given anything has no balance card (not ¥0);
     * at the pay-as-you-go path ¥0.00 is a real balance.
     */
    fun parseBalance(
        data: ByteArray,
        subjectId: QuotaSubjectID,
        now: Long,
        sign: String,
        payg: Boolean,
        endpoint: String = "open.bigmodel.cn$BALANCE_PATH",
    ): UpstreamQuotaSnapshot? {
        val o = QuotaHttp.jsonObject(data, endpoint)
        val d = o.obj("data")
            ?: throw QuotaFetchError(QuotaError.Kind.unsupportedResponse, "account report has no data")
        val available = d.dec("availableBalance")
            ?: throw QuotaFetchError(QuotaError.Kind.unsupportedResponse, "account report has no availableBalance")
        val cur = if (sign == "$") "USD" else "CNY"
        if (!payg) {
            val bal = d.dec("balance") ?: BigDecimal.ZERO
            val paid = d.dec("rechargeAmount") ?: BigDecimal.ZERO
            val given = d.dec("giveAmount") ?: BigDecimal.ZERO
            if (available.signum() == 0 && bal.signum() == 0 && paid.signum() == 0 && given.signum() == 0) return null
        }
        val prov = QuotaProvenance(QuotaSource.providerDashboardAPI, QuotaConfidence.observedClient, adapterId, endpoint)
        val key = QuotaPoolKey.of(subjectId, "balance", cur)
        val pool = QuotaPool(
            id = key, subjectId = subjectId, kind = QuotaPool.Kind.prepaidBalance,
            unit = QuotaUnit.Currency(cur), vendorLabel = "$cur balance",
            amounts = QuotaAmounts(remaining = available),
            provenance = prov, observedAt = now,
        )
        return UpstreamQuotaSnapshot(
            subjectId = subjectId, provenance = prov, capturedAt = now,
            pools = listOf(pool), bindings = listOf(accountWideBinding(key)),
        )
    }
}

// MARK: - MiniMax (plan windows + China wallet balance)

/**
 * 1:1 port of magpie's MiniMax sources:
 *  - plan:   GET {host}/v1/token_plan/remains (readMiniMaxPlan) — general
 *            bucket only (video/image buckets are aside), status 3 = not in
 *            the plan, status 2 = used up.
 *  - wallet: GET https://api.minimax.cn/account/query_balance for a
 *            `sk-api-…` key on the China hosts (readMiniMaxBalance).
 */
object MiniMaxQuotaAdapter : ProviderQuotaAdapter {
    override val adapterId = "minimax.plan+wallet"
    override val vendor = QuotaVendor.miniMax
    val hosts = listOf("api.minimaxi.com", "api.minimax.cn", "api.minimax.io")

    override fun capability(d: QuotaInstanceDescriptor) =
        QuotaCapability.activeQuery(QuotaSource.providerDashboardAPI, QuotaConfidence.observedClient)

    override suspend fun fetch(ctx: QuotaFetchContext): QuotaFetchOutcome = coroutineScope {
        val host = ctx.descriptor.customHost?.takeIf { it in hosts } ?: hosts[0]
        val isWalletKey = host == "api.minimax.cn" && ctx.credential.startsWith("sk-api-")
        val planDeferred = async {
            if (isWalletKey) Result.success(null) else runCatching { runPlan(ctx, host) as UpstreamQuotaSnapshot? }
        }
        val walletDeferred = async {
            if (!isWalletKey) Result.success(null) else runCatching { runWallet(ctx) as UpstreamQuotaSnapshot? }
        }
        combine(planDeferred.await(), walletDeferred.await(), ctx)
    }

    private suspend fun runPlan(ctx: QuotaFetchContext, host: String): UpstreamQuotaSnapshot {
        val endpoint = "$host/v1/token_plan/remains"
        val r = ctx.transport.get("https://$endpoint", ctx.credential)
        QuotaHttp.error(r, endpoint, ctx.now)?.let { throw it }
        return parsePlan(r.body, ctx.subjectId, ctx.now, endpoint)
    }

    private suspend fun runWallet(ctx: QuotaFetchContext): UpstreamQuotaSnapshot {
        val endpoint = "api.minimax.cn/account/query_balance"
        val r = ctx.transport.get("https://$endpoint", ctx.credential)
        QuotaHttp.error(r, endpoint, ctx.now)?.let { throw it }
        return parseWallet(r.body, ctx.subjectId, ctx.now, endpoint)
    }

    private fun combine(
        plan: Result<UpstreamQuotaSnapshot?>,
        wallet: Result<UpstreamQuotaSnapshot?>,
        ctx: QuotaFetchContext,
    ): QuotaFetchOutcome {
        val pools = mutableListOf<QuotaPool>()
        val bindings = mutableListOf<QuotaPoolBinding>()
        val errors = mutableListOf<QuotaFetchError>()
        var ok = 0
        plan.fold(
            onSuccess = { s -> if (s != null) { pools += s.pools; bindings += s.bindings }; ok++ },
            onFailure = { errors += (it as? QuotaFetchError ?: QuotaFetchError(QuotaError.Kind.network, it.javaClass.simpleName)) },
        )
        wallet.fold(
            onSuccess = { s -> if (s != null) { pools += s.pools; bindings += s.bindings }; ok++ },
            onFailure = { errors += (it as? QuotaFetchError ?: QuotaFetchError(QuotaError.Kind.network, it.javaClass.simpleName)) },
        )
        if (pools.isEmpty() && errors.isNotEmpty()) {
            val auth = errors.firstOrNull { it.kind == QuotaError.Kind.unauthorized || it.kind == QuotaError.Kind.forbidden }
            throw auth ?: errors.first()
        }
        if (pools.isEmpty()) {
            throw QuotaFetchError(QuotaError.Kind.unsupportedResponse, "no MiniMax plan or balance in the reply")
        }
        val prov = QuotaProvenance(QuotaSource.providerDashboardAPI, QuotaConfidence.observedClient, adapterId, "minimax", null)
        return QuotaFetchOutcome(
            UpstreamQuotaSnapshot(subjectId = ctx.subjectId, provenance = prov, capturedAt = ctx.now, pools = pools, bindings = bindings),
            isComplete = ok == 2 || errors.isEmpty(), partialErrors = errors,
        )
    }

    /** readMiniMaxPlan: `model_remains[]`, general bucket's interval + week windows. */
    fun parsePlan(data: ByteArray, subjectId: QuotaSubjectID, now: Long, endpoint: String = "api.minimaxi.com/v1/token_plan/remains"): UpstreamQuotaSnapshot {
        val o = QuotaHttp.jsonObject(data, endpoint)
        val base = o.obj("base_resp")
            ?: throw QuotaFetchError(QuotaError.Kind.unsupportedResponse, "no base_resp in $endpoint")
        val code = base.dec("status_code")?.toInt() ?: 0
        if (code != 0) {
            val msg = base.str("status_msg").orEmpty()
            throw QuotaFetchError(QuotaError.Kind.badResponse, msg.ifEmpty { "MiniMax said $code" }, 200)
        }
        val prov = QuotaProvenance(QuotaSource.providerDashboardAPI, QuotaConfidence.observedClient, adapterId, endpoint)
        val windows = mutableListOf<QuotaWindow>()
        for (el in o.arr("model_remains").orEmpty()) {
            val b = el as? JsonObject ?: continue
            val name = b.str("model_name")?.trim().orEmpty()
            if (name.isEmpty() || !name.equals("general", ignoreCase = true)) continue
            fun bucket(prefix: String, week: Boolean) {
                val status = b.dec("${prefix}_status")?.toInt() ?: 0
                val left = b.dec("${prefix}_remaining_percent")
                if (status == 3 || (left == null && status != 2)) return
                val usedPct = if (status == 2) BigDecimal(100) else (BigDecimal(100) - left!!).coerceIn(BigDecimal.ZERO, HUNDRED_D)
                val startKey = if (week) "weekly_start_time" else "start_time"
                val endKey = if (week) "weekly_end_time" else "end_time"
                val start = b.timeField(startKey)
                val end = b.timeField(endKey)
                var span = if (start != null && end != null && end > start) (end - start) / 1000 else if (week) 7 * 86400L else null
                val id = when {
                    week -> "7d"
                    span != null && span % 86400L == 0L -> "${span / 86400L}d"
                    span != null && span % 3600L == 0L -> "${span / 3600L}h"
                    else -> "interval"
                }
                windows += QuotaWindow(
                    id = id,
                    durationSeconds = span,
                    isRolling = span != null,
                    reportedUsedFraction = usedPct.divide(HUNDRED_D).normalized(),
                    resetsAt = end,
                    observedAt = now,
                    provenance = prov,
                )
            }
            bucket("current_interval", false)
            bucket("current_weekly", true)
        }
        if (windows.isEmpty()) {
            throw QuotaFetchError(QuotaError.Kind.unsupportedResponse, "no token plan windows in $endpoint")
        }
        val key = QuotaPoolKey.of(subjectId, "plan")
        val pool = QuotaPool(
            id = key, subjectId = subjectId, kind = QuotaPool.Kind.usageWindow, unit = QuotaUnit.PercentOnly,
            vendorLabel = "MiniMax plan", windows = windows, provenance = prov, observedAt = now,
        )
        return UpstreamQuotaSnapshot(
            subjectId = subjectId, provenance = prov, capturedAt = now, pools = listOf(pool),
            bindings = listOf(QuotaPoolBinding(key, QuotaPoolBinding.Target.Subject, QuotaPoolBinding.Evidence.assumedSubjectWide)),
        )
    }

    /** readMiniMaxBalance: `{"base_resp":{"status_code":0},"available_amount":-0.05}` → ¥. */
    fun parseWallet(data: ByteArray, subjectId: QuotaSubjectID, now: Long, endpoint: String = "api.minimax.cn/account/query_balance"): UpstreamQuotaSnapshot {
        val o = QuotaHttp.jsonObject(data, endpoint)
        val base = o.obj("base_resp")
            ?: throw QuotaFetchError(QuotaError.Kind.unsupportedResponse, "no MiniMax balance status in the reply")
        val code = base.dec("status_code")?.toInt()
            ?: throw QuotaFetchError(QuotaError.Kind.unsupportedResponse, "no MiniMax balance status in the reply")
        if (code != 0) {
            throw QuotaFetchError(QuotaError.Kind.badResponse, "MiniMax balance status $code: ${base.str("status_msg").orEmpty()}", 200)
        }
        val available = o.dec("available_amount")
            ?: throw QuotaFetchError(QuotaError.Kind.unsupportedResponse, "no balance in the reply")
        val prov = QuotaProvenance(QuotaSource.providerDashboardAPI, QuotaConfidence.observedClient, adapterId, endpoint)
        val key = QuotaPoolKey.of(subjectId, "balance", "CNY")
        val pool = QuotaPool(
            id = key, subjectId = subjectId, kind = QuotaPool.Kind.prepaidBalance,
            unit = QuotaUnit.Currency("CNY"), vendorLabel = "CNY balance",
            amounts = QuotaAmounts(remaining = available), provenance = prov, observedAt = now,
        )
        return UpstreamQuotaSnapshot(
            subjectId = subjectId, provenance = prov, capturedAt = now, pools = listOf(pool),
            bindings = listOf(accountWideBinding(key)),
        )
    }

}

// MARK: - Xiaomi MiMo (pay-as-you-go balance + Token Plan windows)

/**
 * 1:1 port of magpie's Xiaomi sources:
 *  - payg balance: GET https://api.xiaomimimo.com/v1/platform/balance
 *      {"balance_infos":[{"currency":"CNY","total_available":"500.50"}]}
 *  - token plan:   GET https://token-plan-{cn,sgp,ams}.xiaomimimo.com/v1/platform/token_plan
 *      {"plan_code":"pro","period":{"start_at":"…","end_at":"…"},
 *       "quota":{"total_credits":…,"used_credits":…,"remaining_credits":…}}
 */
object XiaomiMiMoQuotaAdapter : ProviderQuotaAdapter {
    override val adapterId = "xiaomi.balance+plan"
    override val vendor = QuotaVendor.xiaomiMiMo
    val balanceHost = "api.xiaomimimo.com"
    val planHosts = listOf(
        "token-plan-cn.xiaomimimo.com", "token-plan-sgp.xiaomimimo.com", "token-plan-ams.xiaomimimo.com",
    )

    override fun capability(d: QuotaInstanceDescriptor) =
        QuotaCapability.activeQuery(QuotaSource.providerDashboardAPI, QuotaConfidence.observedClient)

    override suspend fun fetch(ctx: QuotaFetchContext): QuotaFetchOutcome {
        val host = ctx.descriptor.customHost.orEmpty()
        return when (host) {
            balanceHost -> {
                val endpoint = "$balanceHost/v1/platform/balance"
                val r = ctx.transport.get("https://$endpoint", ctx.credential)
                QuotaHttp.error(r, endpoint, ctx.now)?.let { throw it }
                QuotaFetchOutcome(parseBalance(r.body, ctx.subjectId, ctx.now, endpoint), isComplete = true)
            }
            in planHosts -> {
                val endpoint = "$host/v1/platform/token_plan"
                val r = ctx.transport.get("https://$endpoint", ctx.credential)
                QuotaHttp.error(r, endpoint, ctx.now)?.let { throw it }
                QuotaFetchOutcome(parseTokenPlan(r.body, ctx.subjectId, ctx.now, endpoint), isComplete = true)
            }
            else -> throw QuotaFetchError(QuotaError.Kind.unsupportedResponse, "not a Xiaomi MiMo host")
        }
    }

    /** readXiaomiBalance: one pool per currency in `balance_infos[]`. */
    fun parseBalance(data: ByteArray, subjectId: QuotaSubjectID, now: Long, endpoint: String = "$balanceHost/v1/platform/balance"): UpstreamQuotaSnapshot {
        val o = QuotaHttp.jsonObject(data, endpoint)
        val infos = o.arr("balance_infos")
            ?: throw QuotaFetchError(QuotaError.Kind.unsupportedResponse, "missing balance_infos")
        val prov = QuotaProvenance(QuotaSource.providerDashboardAPI, QuotaConfidence.observedClient, adapterId, endpoint)
        val pools = mutableListOf<QuotaPool>()
        for (el in infos) {
            val i = el as? JsonObject ?: continue
            val cur = i.str("currency")?.uppercase()?.takeIf { it.isNotEmpty() } ?: continue
            val total = i.dec("total_available") ?: continue
            val key = QuotaPoolKey.of(subjectId, "balance", cur)
            pools += QuotaPool(
                id = key, subjectId = subjectId, kind = QuotaPool.Kind.prepaidBalance,
                unit = QuotaUnit.Currency(cur), vendorLabel = "$cur balance",
                amounts = QuotaAmounts(remaining = total), provenance = prov, observedAt = now,
            )
        }
        if (pools.isEmpty()) throw QuotaFetchError(QuotaError.Kind.unsupportedResponse, "no balance in the reply")
        return UpstreamQuotaSnapshot(
            subjectId = subjectId, provenance = prov, capturedAt = now,
            pools = pools, bindings = pools.map { accountWideBinding(it.id) },
        )
    }

    /** readXiaomiTokenPlan: a Credits window over the plan period. */
    fun parseTokenPlan(data: ByteArray, subjectId: QuotaSubjectID, now: Long, endpoint: String = "token-plan-cn.xiaomimimo.com/v1/platform/token_plan"): UpstreamQuotaSnapshot {
        val o = QuotaHttp.jsonObject(data, endpoint)
        val quota = o.obj("quota")
            ?: throw QuotaFetchError(QuotaError.Kind.unsupportedResponse, "no token plan quota in the reply")
        val total = quota.dec("total_credits")
        val usedRaw = quota.dec("used_credits")
        if (total == null || usedRaw == null || total.signum() <= 0) {
            throw QuotaFetchError(QuotaError.Kind.unsupportedResponse, "no token plan quota in the reply")
        }
        val used = usedRaw.max(BigDecimal.ZERO)
        val period = o.obj("period")
        val start = parseDateTime(period?.str("start_at"))
        val end = parseDateTime(period?.str("end_at"))
        val prov = QuotaProvenance(QuotaSource.providerDashboardAPI, QuotaConfidence.observedClient, adapterId, endpoint)
        val key = QuotaPoolKey.of(subjectId, "plan")
        val pool = QuotaPool(
            id = key, subjectId = subjectId, kind = QuotaPool.Kind.allowance,
            unit = QuotaUnit.Credits("credits"), vendorLabel = "MiMo Token Plan",
            windows = listOf(
                QuotaWindow(
                    id = "credits",
                    durationSeconds = if (start != null && end != null && end > start) (end - start) / 1000 else null,
                    isRolling = false,
                    amounts = QuotaAmounts(total = total, used = used, remaining = total.subtract(used).max(BigDecimal.ZERO)),
                    resetsAt = end,
                    observedAt = now,
                    provenance = prov,
                ),
            ),
            provenance = prov, observedAt = now,
        )
        return UpstreamQuotaSnapshot(
            subjectId = subjectId, provenance = prov, capturedAt = now,
            plan = o.str("plan_code")?.takeIf { it.isNotBlank() }?.let { QuotaPlan(it) },
            pools = listOf(pool),
            bindings = listOf(QuotaPoolBinding(key, QuotaPoolBinding.Target.Subject, QuotaPoolBinding.Evidence.assumedSubjectWide)),
        )
    }
}

// MARK: - StepFun (balance + Step Plan by key)

/**
 * 1:1 port of magpie's StepFun sources:
 *  - balance: GET https://api.stepfun.{com,ai}/v1/accounts  → balance, currency by site
 *  - plan:    GET https://api.stepfun.{com,ai}/step_plan/v1/usage (only when
 *             the base URL is the Step Plan endpoint, `/step_plan` in path)
 */
object StepFunQuotaAdapter : ProviderQuotaAdapter {
    override val adapterId = "stepfun.balance+plan"
    override val vendor = QuotaVendor.stepFun
    val hosts = listOf("api.stepfun.com", "api.stepfun.ai")

    override fun capability(d: QuotaInstanceDescriptor) = QuotaCapability.activeQuery()

    override suspend fun fetch(ctx: QuotaFetchContext): QuotaFetchOutcome = coroutineScope {
        val host = ctx.descriptor.customHost?.takeIf { it in hosts } ?: hosts[0]
        val cur = if (host.endsWith(".ai")) "USD" else "CNY"
        val plan = ctx.descriptor.hasPath("/step_plan")
        val balDeferred = async { runCatching { runBalance(ctx, host, cur) } }
        val planDeferred = async {
            if (!plan) Result.success(null) else runCatching { runPlan(ctx, host) as UpstreamQuotaSnapshot? }
        }
        val bal = balDeferred.await()
        val pl = planDeferred.await()
        val pools = mutableListOf<QuotaPool>()
        val bindings = mutableListOf<QuotaPoolBinding>()
        val errors = mutableListOf<QuotaFetchError>()
        var ok = 0
        bal.fold(
            onSuccess = { s -> pools += s.pools; bindings += s.bindings; ok++ },
            onFailure = { errors += (it as? QuotaFetchError ?: QuotaFetchError(QuotaError.Kind.network, it.javaClass.simpleName)) },
        )
        pl.fold(
            onSuccess = { s -> if (s != null) { pools += s.pools; bindings += s.bindings }; ok++ },
            onFailure = { errors += (it as? QuotaFetchError ?: QuotaFetchError(QuotaError.Kind.network, it.javaClass.simpleName)) },
        )
        if (pools.isEmpty()) {
            val auth = errors.firstOrNull { it.kind == QuotaError.Kind.unauthorized || it.kind == QuotaError.Kind.forbidden }
            throw auth ?: errors.firstOrNull() ?: QuotaFetchError(QuotaError.Kind.unsupportedResponse, "no StepFun quota")
        }
        val prov = QuotaProvenance(QuotaSource.officialQuery, QuotaConfidence.documented, adapterId, host, null)
        QuotaFetchOutcome(
            UpstreamQuotaSnapshot(subjectId = ctx.subjectId, provenance = prov, capturedAt = ctx.now, pools = pools, bindings = bindings),
            isComplete = errors.isEmpty(), partialErrors = errors,
        )
    }

    private suspend fun runBalance(ctx: QuotaFetchContext, host: String, cur: String): UpstreamQuotaSnapshot {
        val endpoint = "$host/v1/accounts"
        val r = ctx.transport.get("https://$endpoint", ctx.credential)
        QuotaHttp.error(r, endpoint, ctx.now)?.let { throw it }
        return parseBalance(r.body, ctx.subjectId, ctx.now, cur, endpoint)
    }

    private suspend fun runPlan(ctx: QuotaFetchContext, host: String): UpstreamQuotaSnapshot? {
        val endpoint = "$host/step_plan/v1/usage"
        val r = ctx.transport.get("https://$endpoint", ctx.credential)
        if (r.status == 404 || r.status == 405) return null
        QuotaHttp.error(r, endpoint, ctx.now)?.let { throw it }
        return parsePlanUsage(r.body, ctx.subjectId, ctx.now, endpoint)
    }

    /** readStepFun: `{"object":"account","type":"prepaid","balance":26.00,…}`. */
    fun parseBalance(data: ByteArray, subjectId: QuotaSubjectID, now: Long, cur: String, endpoint: String): UpstreamQuotaSnapshot {
        val o = QuotaHttp.jsonObject(data, endpoint)
        val balance = o.dec("balance")
            ?: throw QuotaFetchError(QuotaError.Kind.unsupportedResponse, "no balance in the reply")
        val prov = officialProvenance(adapterId, endpoint)
        val key = QuotaPoolKey.of(subjectId, "balance", cur)
        val pool = QuotaPool(
            id = key, subjectId = subjectId, kind = QuotaPool.Kind.prepaidBalance,
            unit = QuotaUnit.Currency(cur), vendorLabel = "$cur balance",
            amounts = QuotaAmounts(remaining = balance), provenance = prov, observedAt = now,
        )
        return UpstreamQuotaSnapshot(
            subjectId = subjectId, provenance = prov, capturedAt = now, pools = listOf(pool),
            bindings = listOf(accountWideBinding(key)),
        )
    }

    /**
     * readStepPlanUsage: `quota.windows[]` (used_percent / resets_at_ms) plus
     * `quota.credit_buckets[]` summed into one Credits window. `plan.family
     * == "none"` or `reason == "no_active_subscription"` = no plan, no card.
     */
    fun parsePlanUsage(data: ByteArray, subjectId: QuotaSubjectID, now: Long, endpoint: String): UpstreamQuotaSnapshot? {
        val o = QuotaHttp.jsonObject(data, endpoint)
        val plan = o.obj("plan")
        val quota = o.obj("quota") ?: throw QuotaFetchError(QuotaError.Kind.unsupportedResponse, "no quota in $endpoint")
        val prov = officialProvenance(adapterId, endpoint)
        val windows = mutableListOf<QuotaWindow>()
        val usedIds = HashMap<String, Int>()
        fun unique(id: String): String {
            val n = (usedIds[id] ?: 0) + 1
            usedIds[id] = n
            return if (n == 1) id else "$id #$n"
        }
        for (el in quota.arr("windows").orEmpty()) {
            val m = el as? JsonObject ?: continue
            val usedPct = m.dec("used_percent") ?: run {
                val t = m.dec("total"); val l = m.dec("remaining")
                if (t == null || l == null || t.signum() <= 0) return@run null
                pctOf((t - l).coerceIn(BigDecimal.ZERO, t), t)
            } ?: continue
            val reset = m.dec("resets_at_ms")?.toLong()
            val rawName = (m.str("name") ?: m.str("type")).orEmpty()
            val key = rawName.lowercase().replace("-", "_").replace(" ", "_")
            val (id, span) = when {
                key.contains("five_hour") || key.contains("5_hour") || key == "5h" -> "5h" to 5 * 3600L
                key.contains("week") || key == "7d" -> "7d" to 7 * 86400L
                else -> {
                    val spanMs = m.dec("window_ms")?.toLong() ?: m.dec("duration_ms")?.toLong()
                    val spanSec = m.dec("window_seconds")?.toLong() ?: m.dec("duration_seconds")?.toLong()
                    val secs = spanSec ?: (spanMs?.let { it / 1000 })
                    val label = rawName.ifBlank { "Window" }
                    label to secs
                }
            }
            windows += QuotaWindow(
                id = unique(id), durationSeconds = span, isRolling = span != null,
                reportedUsedFraction = usedPct.coerceIn(BigDecimal.ZERO, HUNDRED_D).divide(HUNDRED_D).normalized(),
                resetsAt = reset, observedAt = now, provenance = prov,
            )
        }
        var total = BigDecimal.ZERO
        var left = BigDecimal.ZERO
        var read = false
        var reset: Long? = null
        for (el in quota.arr("credit_buckets").orEmpty()) {
            val b = el as? JsonObject ?: continue
            val t = b.dec("total")
            var l = b.dec("remaining")
            if (t == null || l == null) {
                val u = b.dec("used_percent") ?: continue
                val tt = BigDecimal(100)
                val ll = BigDecimal(100) - u.coerceIn(BigDecimal.ZERO, HUNDRED_D)
                read = true
                total += tt; left += ll
                val r = b.dec("resets_at_ms")?.toLong()
                if (r != null && (b.str("type") == "subscription" || reset == null)) reset = r
                continue
            }
            read = true
            l = l.coerceIn(BigDecimal.ZERO, t)
            total += t; left += l
            val r = b.dec("resets_at_ms")?.toLong()
            if (r != null && (b.str("type") == "subscription" || reset == null)) reset = r
        }
        if (read) {
            val used = total - left
            val usedPct = if (total.signum() > 0) pctOf(used, total) else BigDecimal(100)
            windows += QuotaWindow(
                id = unique("credits"), durationSeconds = null, isRolling = false,
                amounts = QuotaAmounts(total = total, used = used, remaining = left),
                reportedUsedFraction = usedPct.coerceIn(BigDecimal.ZERO, HUNDRED_D).divide(HUNDRED_D).normalized(),
                resetsAt = reset, observedAt = now, provenance = prov,
            )
        }
        val allowed = quota.bool("allowed")
        val reason = quota.str("reason")
        val family = plan?.str("family")
        if (windows.isEmpty() && (family == "none" || reason == "no_active_subscription")) return null
        if (allowed == false) {
            if (windows.isEmpty()) {
                throw QuotaFetchError(
                    QuotaError.Kind.badResponse,
                    "StepFun refuses calls on this Step Plan now: ${reason.orEmpty().ifEmpty { "no reason given" }}",
                )
            }
        }
        if (windows.isEmpty()) return null
        val key = QuotaPoolKey.of(subjectId, "plan")
        val planName = plan?.str("name")?.trim()?.takeIf { it.isNotEmpty() }
        val pool = QuotaPool(
            id = key, subjectId = subjectId, kind = QuotaPool.Kind.usageWindow,
            unit = QuotaUnit.Custom("Step Plan"),
            vendorLabel = planName ?: "Step Plan",
            windows = windows, provenance = prov, observedAt = now,
        )
        return UpstreamQuotaSnapshot(
            subjectId = subjectId, provenance = prov, capturedAt = now,
            plan = planName?.let { QuotaPlan(it) },
            pools = listOf(pool),
            bindings = listOf(QuotaPoolBinding(key, QuotaPoolBinding.Target.Subject, QuotaPoolBinding.Evidence.assumedSubjectWide)),
        )
    }
}

// MARK: - Ollama Cloud (included allowance + purchased credits)

/**
 * 1:1 port of magpie's readOllamaPlan / readOllamaCredits:
 * GET https://ollama.com/api/balance
 *   {"included":{"balance_usd":72.5,"allowance_usd":100,
 *     "period":{"from":"…","until":"…"}},
 *    "purchased":{"balance_usd":25.0}}
 * Legacy plans: included.session / included.weekly with remaining_percent.
 */
object OllamaQuotaAdapter : ProviderQuotaAdapter {
    override val adapterId = "ollama.balance"
    override val vendor = QuotaVendor.ollama
    const val ENDPOINT = "ollama.com/api/balance"

    override fun capability(d: QuotaInstanceDescriptor) = QuotaCapability.activeQuery()

    override suspend fun fetch(ctx: QuotaFetchContext): QuotaFetchOutcome {
        val r = ctx.transport.get("https://$ENDPOINT", ctx.credential)
        QuotaHttp.error(r, ENDPOINT, ctx.now)?.let { throw it }
        return QuotaFetchOutcome(parse(r.body, ctx.subjectId, ctx.now), isComplete = true)
    }

    fun parse(data: ByteArray, subjectId: QuotaSubjectID, now: Long): UpstreamQuotaSnapshot {
        val o = QuotaHttp.jsonObject(data, ENDPOINT)
        val prov = officialProvenance(adapterId, ENDPOINT)
        val included = o.obj("included")
        val purchased = o.obj("purchased")?.dec("balance_usd")
        val bought = purchased != null && purchased.signum() > 0
        val pools = mutableListOf<QuotaPool>()
        val bindings = mutableListOf<QuotaPoolBinding>()

        val windows = mutableListOf<QuotaWindow>()
        included?.let { inc ->
            fun limitWindow(name: String, id: String, span: Long?): QuotaWindow? {
                val l = inc.obj(name) ?: return null
                val left = l.dec("remaining_percent") ?: return null
                val used = (BigDecimal(100) - left).coerceIn(BigDecimal.ZERO, HUNDRED_D)
                return QuotaWindow(
                    id = id, durationSeconds = span, isRolling = span != null,
                    reportedUsedFraction = used.divide(HUNDRED_D).normalized(),
                    resetsAt = parseDateTime(l.str("resets_at")), observedAt = now, provenance = prov,
                )
            }
            limitWindow("session", "session", null)?.let { windows += it }
            limitWindow("weekly", "weekly", 7 * 86400L)?.let { windows += it }
            val allowance = inc.dec("allowance_usd")
            val left = inc.dec("balance_usd")
            if (allowance != null && left != null && allowance.signum() > 0) {
                val used = (allowance - left).coerceIn(BigDecimal.ZERO, allowance)
                val period = inc.obj("period")
                val from = parseDateTime(period?.str("from"))
                val until = parseDateTime(period?.str("until"))
                val span = if (from != null && until != null && until > from) (until - from) / 1000 else null
                val days = span?.let { it / 86400.0 }
                val id = if (days != null && days >= 27 && days <= 32) "month" else "allowance"
                windows += QuotaWindow(
                    id = id, durationSeconds = span, isRolling = false,
                    amounts = QuotaAmounts(total = allowance, used = used, remaining = left),
                    resetsAt = until, observedAt = now, provenance = prov,
                )
            }
        }
        if (windows.isNotEmpty()) {
            val key = QuotaPoolKey.of(subjectId, "plan")
            pools += QuotaPool(
                id = key, subjectId = subjectId, kind = QuotaPool.Kind.usageWindow,
                unit = QuotaUnit.Custom("USD"), vendorLabel = "Ollama plan",
                windows = windows, provenance = prov, observedAt = now,
            )
            bindings += QuotaPoolBinding(key, QuotaPoolBinding.Target.Subject, QuotaPoolBinding.Evidence.assumedSubjectWide)
        }
        // readOllamaCredits: a $0 purchased balance beside a plan is no card.
        if (purchased != null && (purchased.signum() > 0 || windows.isEmpty())) {
            val key = QuotaPoolKey.of(subjectId, "balance", "USD")
            pools += QuotaPool(
                id = key, subjectId = subjectId, kind = QuotaPool.Kind.prepaidBalance,
                unit = QuotaUnit.Currency("USD"), vendorLabel = "USD balance",
                amounts = QuotaAmounts(remaining = purchased), provenance = prov, observedAt = now,
            )
            bindings += accountWideBinding(key)
        }
        if (pools.isEmpty()) {
            throw QuotaFetchError(
                QuotaError.Kind.unsupportedResponse,
                "Ollama's reply has no included or purchased balance",
            )
        }
        return UpstreamQuotaSnapshot(
            subjectId = subjectId, provenance = prov, capturedAt = now, pools = pools, bindings = bindings,
        )
    }
}

// MARK: - Mistral (Le Chat plan month + API month)

/**
 * 1:1 port of magpie's mistral_plan.go:
 *  - GET https://console.mistral.ai/api/vibe/whoami  → plan_type ("chat"/"api")
 *  - GET https://api.mistral.ai/v1/billing/budget    → vibe_budget / api_budget
 *  - GET https://api.mistral.ai/v1/billing/subscription → plan_name (optional)
 * A "chat" (Vibe) key shows its Vibe month + API month; a Studio "api" key
 * shows the API month only. Any other plan_type = no card.
 */
object MistralQuotaAdapter : ProviderQuotaAdapter {
    override val adapterId = "mistral.billing"
    override val vendor = QuotaVendor.mistral
    const val BUDGET_URL = "https://api.mistral.ai/v1/billing/budget"
    const val SUBSCRIPTION_URL = "https://api.mistral.ai/v1/billing/subscription"
    const val WHOAMI_URL = "https://console.mistral.ai/api/vibe/whoami"

    private val planTitles = mapOf("FREE" to "Free", "INDIVIDUAL" to "Pro", "EDU" to "Student", "TEAM" to "Team")

    override fun capability(d: QuotaInstanceDescriptor) =
        QuotaCapability.activeQuery(QuotaSource.providerDashboardAPI, QuotaConfidence.observedClient)

    override suspend fun fetch(ctx: QuotaFetchContext): QuotaFetchOutcome {
        val who = ctx.transport.get(WHOAMI_URL, ctx.credential)
        QuotaHttp.error(who, WHOAMI_URL, ctx.now)?.let { throw it }
        val kind = QuotaHttp.jsonObject(who.body, WHOAMI_URL).str("plan_type")?.trim()?.lowercase()
            ?: throw QuotaFetchError(QuotaError.Kind.unsupportedResponse, "mistral whoami: no plan_type in its reply")
        if (kind != "chat" && kind != "api") {
            return QuotaFetchOutcome(emptySnapshot(ctx, "mistral", QuotaSource.providerDashboardAPI), isComplete = true)
        }
        val b = ctx.transport.get(BUDGET_URL, ctx.credential)
        QuotaHttp.error(b, BUDGET_URL, ctx.now)?.let { throw it }
        var planName: String? = null
        val sub = runCatching { ctx.transport.get(SUBSCRIPTION_URL, ctx.credential) }.getOrNull()
        if (sub != null && sub.status in 200..299) {
            val raw = QuotaHttp.jsonObject(sub.body, SUBSCRIPTION_URL).str("plan_name").orEmpty()
            planName = planTitles[raw.trim().uppercase()] ?: raw.trim().takeIf { it.isNotEmpty() }
        }
        val snap = parseBudget(b.body, ctx.subjectId, ctx.now, kind, planName)
        return QuotaFetchOutcome(snap, isComplete = true)
    }

    private fun emptySnapshot(ctx: QuotaFetchContext, endpoint: String, source: QuotaSource) =
        UpstreamQuotaSnapshot(
            subjectId = ctx.subjectId,
            provenance = QuotaProvenance(source, QuotaConfidence.observedClient, adapterId, endpoint),
            capturedAt = ctx.now, pools = emptyList(), bindings = emptyList(),
        )

    fun parseBudget(
        data: ByteArray,
        subjectId: QuotaSubjectID,
        now: Long,
        kind: String,
        planName: String? = null,
    ): UpstreamQuotaSnapshot {
        val o = QuotaHttp.jsonObject(data, BUDGET_URL)
        val prov = QuotaProvenance(QuotaSource.providerDashboardAPI, QuotaConfidence.observedClient, adapterId, BUDGET_URL)
        fun month(key: String, name: String, id: String): QuotaWindow? {
            val b = o.obj(key) ?: return null
            val initial = b.dec("initial_budget") ?: return null
            if (initial.signum() <= 0) return null
            val pct = (b.dec("usage_percentage") ?: BigDecimal.ZERO).max(BigDecimal.ZERO).coerceIn(BigDecimal.ZERO, HUNDRED_D)
            val cur = b.str("currency")?.uppercase()?.takeIf { it.isNotEmpty() } ?: "USD"
            val reset = parseDateTime(b.str("reset_at"))
            val used = initial.multiply(pct).divide(HUNDRED_D, MathContext.DECIMAL128)
            return QuotaWindow(
                id = id, durationSeconds = 30L * 86400, isRolling = false,
                amounts = QuotaAmounts(total = initial, used = used, remaining = initial.subtract(used).max(BigDecimal.ZERO)),
                reportedUsedFraction = pct.divide(HUNDRED_D).normalized(),
                resetsAt = reset, observedAt = now, provenance = prov,
            )
        }
        val windows = mutableListOf<QuotaWindow>()
        when (kind) {
            "api" -> month("api_budget", "API · Month", "month")?.let { windows += it }
            "chat" -> {
                month("vibe_budget", "Month", "month")?.let { windows += it }
                month("api_budget", "API · Month", "api-month")?.let { windows += it }
            }
        }
        if (windows.isEmpty()) {
            return UpstreamQuotaSnapshot(
                subjectId = subjectId, provenance = prov, capturedAt = now, pools = emptyList(), bindings = emptyList(),
            )
        }
        val key = QuotaPoolKey.of(subjectId, "plan")
        val pool = QuotaPool(
            id = key, subjectId = subjectId, kind = QuotaPool.Kind.usageWindow,
            unit = QuotaUnit.Custom("Mistral plan"), vendorLabel = planName ?: "Mistral plan",
            windows = windows, provenance = prov, observedAt = now,
        )
        return UpstreamQuotaSnapshot(
            subjectId = subjectId, provenance = prov, capturedAt = now,
            plan = planName?.let { QuotaPlan(it) },
            pools = listOf(pool),
            bindings = listOf(QuotaPoolBinding(key, QuotaPoolBinding.Target.Subject, QuotaPoolBinding.Evidence.assumedSubjectWide)),
        )
    }
}

// MARK: - Synthetic (subscription plan windows)

/**
 * 1:1 port of magpie's readSyntheticPlan: GET https://api.synthetic.new/v2/quotas
 * Current plans: `planWeeklyLimit.percentRemaining` → one 7-day window.
 * Previous generation: `rollingFiveHourLimit` + `weeklyTokenLimit`.
 * Legacy: `subscription` counter; `search.hourly` is aside (dropped).
 */
object SyntheticQuotaAdapter : ProviderQuotaAdapter {
    override val adapterId = "synthetic.quotas"
    override val vendor = QuotaVendor.synthetic
    const val ENDPOINT = "api.synthetic.new/v2/quotas"

    override fun capability(d: QuotaInstanceDescriptor) = QuotaCapability.activeQuery()

    override suspend fun fetch(ctx: QuotaFetchContext): QuotaFetchOutcome {
        val r = ctx.transport.get("https://$ENDPOINT", ctx.credential)
        QuotaHttp.error(r, ENDPOINT, ctx.now)?.let { throw it }
        return QuotaFetchOutcome(parse(r.body, ctx.subjectId, ctx.now), isComplete = true)
    }

    fun parse(data: ByteArray, subjectId: QuotaSubjectID, now: Long): UpstreamQuotaSnapshot {
        val o = QuotaHttp.jsonObject(data, ENDPOINT)
        val err = o["error"]
        if (err != null && err.toString() != "null" && err.toString() != "\"\"") {
            throw QuotaFetchError(QuotaError.Kind.badResponse, "Synthetic said: ${err.toString().take(200)}")
        }
        val prov = officialProvenance(adapterId, ENDPOINT)
        fun clampPct(v: BigDecimal) = v.coerceIn(BigDecimal.ZERO, HUNDRED_D)
        val windows = mutableListOf<QuotaWindow>()
        val planWeekly = o.obj("planWeeklyLimit")
        val rolling = o.obj("rollingFiveHourLimit")
        val weeklyTokens = o.obj("weeklyTokenLimit")
        when {
            planWeekly?.dec("percentRemaining") != null -> {
                val used = clampPct(BigDecimal(100) - planWeekly.dec("percentRemaining")!!)
                windows += QuotaWindow(
                    id = "7d", durationSeconds = 7 * 86400L, isRolling = true,
                    reportedUsedFraction = used.divide(HUNDRED_D).normalized(),
                    resetsAt = parseDateTime(planWeekly.str("nextRegenAt")), observedAt = now, provenance = prov,
                )
            }
            rolling != null || weeklyTokens != null -> {
                if (rolling != null) {
                    val max = rolling.dec("max")
                    val remaining = rolling.dec("remaining")
                    val limited = rolling.bool("limited") == true
                    if (max != null && max.signum() > 0 && (remaining != null || limited)) {
                        val used = if (limited) BigDecimal(100) else clampPct(
                            max.subtract(remaining!!).divide(max, MathContext.DECIMAL128).multiply(HUNDRED_D),
                        )
                        windows += QuotaWindow(
                            id = "5h", durationSeconds = 5 * 3600L, isRolling = true,
                            reportedUsedFraction = used.divide(HUNDRED_D).normalized(),
                            resetsAt = parseDateTime(rolling.str("nextTickAt")), observedAt = now, provenance = prov,
                        )
                    }
                }
                if (weeklyTokens != null) {
                    val left = weeklyTokens.dec("percentRemaining")
                    if (left != null) {
                        val used = clampPct(BigDecimal(100) - left)
                        windows += QuotaWindow(
                            id = "7d", durationSeconds = 7 * 86400L, isRolling = true,
                            reportedUsedFraction = used.divide(HUNDRED_D).normalized(),
                            resetsAt = parseDateTime(weeklyTokens.str("nextRegenAt")), observedAt = now, provenance = prov,
                        )
                    }
                }
            }
        }
        if (windows.isEmpty()) {
            val sub = o.obj("subscription")
            val lim = sub?.dec("limit")
            if (lim != null && lim.signum() > 0) {
                val req = (sub.dec("requests") ?: BigDecimal.ZERO).max(BigDecimal.ZERO)
                val used = pctOf(req, lim).coerceIn(BigDecimal.ZERO, HUNDRED_D)
                windows += QuotaWindow(
                    id = "5h", durationSeconds = 5 * 3600L, isRolling = true,
                    amounts = QuotaAmounts(total = lim, used = req, remaining = lim.subtract(req).max(BigDecimal.ZERO)),
                    reportedUsedFraction = used.divide(HUNDRED_D).normalized(),
                    resetsAt = parseDateTime(sub.str("renewsAt")), observedAt = now, provenance = prov,
                )
            }
        }
        if (windows.isEmpty()) {
            throw QuotaFetchError(QuotaError.Kind.unsupportedResponse, "no Synthetic plan windows in the reply")
        }
        val key = QuotaPoolKey.of(subjectId, "plan")
        val pool = QuotaPool(
            id = key, subjectId = subjectId, kind = QuotaPool.Kind.usageWindow, unit = QuotaUnit.PercentOnly,
            vendorLabel = "Synthetic plan", windows = windows, provenance = prov, observedAt = now,
        )
        return UpstreamQuotaSnapshot(
            subjectId = subjectId, provenance = prov, capturedAt = now, pools = listOf(pool),
            bindings = listOf(QuotaPoolBinding(key, QuotaPoolBinding.Target.Subject, QuotaPoolBinding.Evidence.assumedSubjectWide)),
        )
    }
}

// MARK: - Vercel AI Gateway (credits + Token Pass split)

/**
 * 1:1 port of magpie's readVercelCredits: GET https://ai-gateway.vercel.sh/v1/credits
 *   {"balance":"95.50","token_pass":{"remaining":"12.34",…},"total_used":"4.50"}
 * A 403 means a Token-Pass-scoped key: no card (never an error card).
 */
object VercelQuotaAdapter : ProviderQuotaAdapter {
    override val adapterId = "vercel.credits"
    override val vendor = QuotaVendor.vercel
    const val ENDPOINT = "ai-gateway.vercel.sh/v1/credits"

    override fun capability(d: QuotaInstanceDescriptor) = QuotaCapability.activeQuery()

    override suspend fun fetch(ctx: QuotaFetchContext): QuotaFetchOutcome {
        val r = ctx.transport.get("https://$ENDPOINT", ctx.credential)
        if (r.status == 403) {
            return QuotaFetchOutcome(
                UpstreamQuotaSnapshot(
                    subjectId = ctx.subjectId,
                    provenance = officialProvenance(adapterId, ENDPOINT),
                    capturedAt = ctx.now, pools = emptyList(), bindings = emptyList(),
                ),
                isComplete = true,
            )
        }
        QuotaHttp.error(r, ENDPOINT, ctx.now)?.let { throw it }
        return QuotaFetchOutcome(parse(r.body, ctx.subjectId, ctx.now), isComplete = true)
    }

    fun parse(data: ByteArray, subjectId: QuotaSubjectID, now: Long): UpstreamQuotaSnapshot {
        val o = QuotaHttp.jsonObject(data, ENDPOINT)
        val balance = o.dec("balance")
            ?: throw QuotaFetchError(QuotaError.Kind.unsupportedResponse, "no balance in the reply")
        val prov = officialProvenance(adapterId, ENDPOINT)
        val parts = mutableListOf<QuotaAmounts.Part>()
        o.obj("token_pass")?.dec("remaining")?.let {
            parts += QuotaAmounts.Part(QuotaAmounts.Role.Other("Token Pass"), it)
        }
        val key = QuotaPoolKey.of(subjectId, "balance", "USD")
        val pool = QuotaPool(
            id = key, subjectId = subjectId, kind = QuotaPool.Kind.prepaidBalance,
            unit = QuotaUnit.Currency("USD"), vendorLabel = "USD balance",
            amounts = QuotaAmounts(remaining = balance, breakdown = parts),
            provenance = prov, observedAt = now,
        )
        return UpstreamQuotaSnapshot(
            subjectId = subjectId, provenance = prov, capturedAt = now, pools = listOf(pool),
            bindings = listOf(accountWideBinding(key)),
        )
    }
}

// MARK: - ModelScope (魔粒 / Magicubes balance)

/**
 * 1:1 port of magpie's readModelScope:
 *  - https://modelscope.cn/openapi/v1/magicubes/balance  → unit 魔粒
 *  - https://modelscope.ai/openapi/v1/magicubes/balance  → unit Magicubes
 * available_balance is what can be spent (total holds frozen tasks).
 */
object ModelScopeQuotaAdapter : ProviderQuotaAdapter {
    override val adapterId = "modelscope.balance"
    override val vendor = QuotaVendor.modelScope
    val hosts = listOf("api-inference.modelscope.cn", "api-inference.modelscope.ai")

    override fun capability(d: QuotaInstanceDescriptor) = QuotaCapability.activeQuery()

    override suspend fun fetch(ctx: QuotaFetchContext): QuotaFetchOutcome {
        val host = ctx.descriptor.customHost?.takeIf { it in hosts } ?: hosts[0]
        val global = host.endsWith(".ai")
        val endpoint = if (global) "modelscope.ai/openapi/v1/magicubes/balance" else "modelscope.cn/openapi/v1/magicubes/balance"
        val unit = if (global) "Magicubes" else "魔粒"
        val r = ctx.transport.get("https://$endpoint", ctx.credential)
        QuotaHttp.error(r, endpoint, ctx.now)?.let { throw it }
        return QuotaFetchOutcome(parse(r.body, ctx.subjectId, ctx.now, unit, endpoint), isComplete = true)
    }

    fun parse(data: ByteArray, subjectId: QuotaSubjectID, now: Long, unit: String, endpoint: String = "modelscope.cn/openapi/v1/magicubes/balance"): UpstreamQuotaSnapshot {
        val o = QuotaHttp.jsonObject(data, endpoint)
        val d = o.obj("data") ?: throw QuotaFetchError(QuotaError.Kind.unsupportedResponse, "no data in the reply")
        val available = d.dec("available_balance")
            ?: throw QuotaFetchError(QuotaError.Kind.unsupportedResponse, "no balance in the reply")
        val prov = officialProvenance(adapterId, endpoint)
        val key = QuotaPoolKey.of(subjectId, "balance", unit)
        val pool = QuotaPool(
            id = key, subjectId = subjectId, kind = QuotaPool.Kind.prepaidBalance,
            unit = QuotaUnit.Custom(unit), vendorLabel = unit,
            amounts = QuotaAmounts(remaining = available), provenance = prov, observedAt = now,
        )
        return UpstreamQuotaSnapshot(
            subjectId = subjectId, provenance = prov, capturedAt = now, pools = listOf(pool),
            bindings = listOf(accountWideBinding(key)),
        )
    }
}

// MARK: - AiHubMix (key balance)

/**
 * 1:1 port of magpie's readAiHubMix: GET https://aihubmix.com/dashboard/billing/remain
 *   {"object":"list","total_usage":12.5}  → $ left on the key, despite the name.
 * total_usage < 0 or == 100000000 is a key with no limit: an error, never $0.
 */
object AiHubMixQuotaAdapter : ProviderQuotaAdapter {
    override val adapterId = "aihubmix.remain"
    override val vendor = QuotaVendor.aiHubMix
    const val ENDPOINT = "aihubmix.com/dashboard/billing/remain"

    override fun capability(d: QuotaInstanceDescriptor) =
        QuotaCapability.activeQuery(QuotaSource.providerDashboardAPI, QuotaConfidence.observedClient)

    override suspend fun fetch(ctx: QuotaFetchContext): QuotaFetchOutcome {
        val r = ctx.transport.get("https://$ENDPOINT", ctx.credential)
        QuotaHttp.error(r, ENDPOINT, ctx.now)?.let { throw it }
        return QuotaFetchOutcome(parse(r.body, ctx.subjectId, ctx.now), isComplete = true)
    }

    fun parse(data: ByteArray, subjectId: QuotaSubjectID, now: Long): UpstreamQuotaSnapshot {
        val o = QuotaHttp.jsonObject(data, ENDPOINT)
        val remain = o.dec("total_usage")
            ?: throw QuotaFetchError(QuotaError.Kind.unsupportedResponse, "no balance in the reply")
        if (remain.signum() < 0 || remain.compareTo(BigDecimal(100_000_000)) == 0) {
            throw QuotaFetchError(
                QuotaError.Kind.unsupportedResponse,
                "this key has no limit: add the account's management key (AiHubMix → Developer → Management Key) " +
                    "in this provider's settings to see the account's balance, or give the API key a limit in AiHubMix's console",
            )
        }
        val prov = QuotaProvenance(QuotaSource.providerDashboardAPI, QuotaConfidence.observedClient, adapterId, ENDPOINT)
        val key = QuotaPoolKey.of(subjectId, "balance", "USD")
        val pool = QuotaPool(
            id = key, subjectId = subjectId, kind = QuotaPool.Kind.prepaidBalance,
            unit = QuotaUnit.Currency("USD"), vendorLabel = "USD balance",
            amounts = QuotaAmounts(remaining = remain), provenance = prov, observedAt = now,
        )
        return UpstreamQuotaSnapshot(
            subjectId = subjectId, provenance = prov, capturedAt = now, pools = listOf(pool),
            bindings = listOf(QuotaPoolBinding(key, QuotaPoolBinding.Target.Subject, QuotaPoolBinding.Evidence.assumedSubjectWide)),
        )
    }
}

// MARK: - Command Code (plan windows + credits)

/**
 * 1:1 port of magpie's commandcode_plan.go (cmdPlans / cmdWindows / cmdLeft /
 * readCommandCodePlan / readCommandCode):
 * GET https://api.commandcode.ai/alpha/billing/credits
 *   {"credits":{"planId":"individual-goat-monthly","monthlyCredits":41.2,
 *      "purchasedCredits":5,"freeCredits":0},
 *    "windowLimits":{"limited":true,
 *      "fiveHour":{"used":3.1,"cap":10,"resetAt":1790000000000},
 *      "weekly":{"used":12,"cap":40,"resetAt":1790400000000}}}
 */
object CommandCodeQuotaAdapter : ProviderQuotaAdapter {
    override val adapterId = "commandcode.credits"
    override val vendor = QuotaVendor.commandCode
    const val ENDPOINT = "api.commandcode.ai/alpha/billing/credits"

    private data class Plan(val name: String, val monthly: BigDecimal, val units: Boolean)
    private val plans = listOf(
        "individual-provider" to Plan("Provider", BigDecimal.ZERO, false),
        "individual-pro-v1" to Plan("Pro", BigDecimal(80), true),
        "individual-goat" to Plan("GOAT", BigDecimal(70), true),
        "individual-ultra" to Plan("Ultra", BigDecimal(300), false),
        "individual-max" to Plan("Max", BigDecimal(150), false),
        "individual-pro" to Plan("Pro", BigDecimal(30), true),
        "individual-go" to Plan("Go", BigDecimal(10), true),
        "teams-pro" to Plan("Teams Pro", BigDecimal(40), false),
    )

    private fun planOf(id: String): Plan? {
        val norm = id.lowercase().replace("_", "-")
        return plans.firstOrNull { norm.startsWith(it.first) }?.second
    }

    override fun capability(d: QuotaInstanceDescriptor) =
        QuotaCapability.activeQuery(QuotaSource.providerDashboardAPI, QuotaConfidence.observedClient)

    override suspend fun fetch(ctx: QuotaFetchContext): QuotaFetchOutcome {
        val r = ctx.transport.get("https://$ENDPOINT", ctx.credential)
        QuotaHttp.error(r, ENDPOINT, ctx.now)?.let { throw it }
        val snap = parse(r.body, ctx.subjectId, ctx.now)
        // cmdKeyPlanID: billing/credits leaves the plan out, so a key with
        // windows and no planId reads its subscription for the plan's name
        // and the month's end (the Credits window's reset).
        val hasWindows = (snap.pools.firstOrNull()?.windows?.size ?: 0) > 0
        val planId = QuotaHttp.jsonObject(r.body, ENDPOINT).obj("credits")?.str("planId").orEmpty()
        if (hasWindows && planId.isEmpty()) {
            val sub = runCatching { ctx.transport.get("https://$SUBSCRIPTIONS_ENDPOINT", ctx.credential) }.getOrNull()
            if (sub != null && sub.status in 200..299) {
                val s = QuotaHttp.jsonObject(sub.body, SUBSCRIPTIONS_ENDPOINT)
                val d = s.obj("data")
                val id = d?.str("planId").orEmpty()
                val status = d?.str("status").orEmpty()
                if (id.isNotEmpty() && status != "canceled" && status != "incomplete_expired") {
                    val until = cmdTime(d?.get("currentPeriodEnd"))
                    val name = planOf(id)?.name ?: id
                    val fixed = snap.copy(
                        plan = QuotaPlan(id, name),
                        pools = snap.pools.map { p ->
                            p.copy(windows = p.windows.map { w ->
                                if (w.id == "credits" && until != null && until > ctx.now) w.copy(resetsAt = until) else w
                            })
                        },
                    )
                    return QuotaFetchOutcome(fixed, isComplete = true)
                }
            }
        }
        return QuotaFetchOutcome(snap, isComplete = true)
    }

    const val SUBSCRIPTIONS_ENDPOINT = "api.commandcode.ai/alpha/billing/subscriptions"

    fun parse(data: ByteArray, subjectId: QuotaSubjectID, now: Long): UpstreamQuotaSnapshot {
        val o = QuotaHttp.jsonObject(data, ENDPOINT)
        val prov = QuotaProvenance(QuotaSource.providerDashboardAPI, QuotaConfidence.observedClient, adapterId, ENDPOINT)
        val credits = o.obj("credits") ?: JsonObject(emptyMap())
        val plan = planOf(credits.str("planId").orEmpty())
        val windows = mutableListOf<QuotaWindow>()
        val wl = o.obj("windowLimits")
        fun addWindow(name: String, id: String, span: Long, w: JsonObject?) {
            val win = w ?: return
            val used = win.dec("used") ?: return
            val cap = win.dec("cap") ?: return
            if (cap.signum() <= 0) return
            val pct = pctOf(used.max(BigDecimal.ZERO), cap).coerceIn(BigDecimal.ZERO, HUNDRED_D)
            windows += QuotaWindow(
                id = id, durationSeconds = span, isRolling = true,
                amounts = QuotaAmounts(total = cap, used = used.max(BigDecimal.ZERO), remaining = cap.subtract(used).max(BigDecimal.ZERO)),
                reportedUsedFraction = pct.divide(HUNDRED_D).normalized(),
                resetsAt = cmdTime(win["resetAt"]), observedAt = now, provenance = prov,
            )
        }
        addWindow("5 hours", "5h", 5 * 3600L, wl?.obj("fiveHour"))
        addWindow("Weekly", "7d", 7 * 86400L, wl?.obj("weekly"))

        val monthly = credits.dec("monthlyCredits")?.max(BigDecimal.ZERO)
        val purchased = credits.dec("purchasedCredits")?.max(BigDecimal.ZERO)
        val free = credits.dec("freeCredits")?.max(BigDecimal.ZERO)
        var left = BigDecimal.ZERO
        var known = false
        for (v in listOfNotNull(monthly, purchased, free)) { left += v; known = true }
        if (known && plan != null) {
            // cmdQuotaOf: `monthlyCredits` is what is LEFT of the plan's month.
            val m = monthly ?: BigDecimal.ZERO
            val pool = if (plan.monthly > BigDecimal.ZERO) plan.monthly.max(m) else plan.monthly
            if (plan.monthly > BigDecimal.ZERO && plan.units) {
                // credits are usage-value units, not dollars: the month's
                // credits alone (bought/free dollars are said beside them)
                val used = pool.subtract(m).max(BigDecimal.ZERO)
                val pct = if (pool.signum() > 0) pctOf(used, pool).coerceIn(BigDecimal.ZERO, HUNDRED_D) else BigDecimal.ZERO
                windows += QuotaWindow(
                    id = "credits", durationSeconds = 30L * 86400, isRolling = false,
                    amounts = QuotaAmounts(total = pool, used = used, remaining = m.min(pool)),
                    reportedUsedFraction = pct.divide(HUNDRED_D).normalized(),
                    observedAt = now, provenance = prov,
                )
            } else if (plan.monthly > BigDecimal.ZERO) {
                val totalPool = pool.add(left).subtract(m)
                val used = totalPool.subtract(left).max(BigDecimal.ZERO)
                windows += QuotaWindow(
                    id = "credits", durationSeconds = 30L * 86400, isRolling = false,
                    amounts = QuotaAmounts(total = totalPool, used = used, remaining = left),
                    observedAt = now, provenance = prov,
                )
            }
        }
        if (windows.isNotEmpty()) {
            val key = QuotaPoolKey.of(subjectId, "plan")
            val p = QuotaPool(
                id = key, subjectId = subjectId, kind = QuotaPool.Kind.usageWindow,
                unit = QuotaUnit.Custom("Command Code"), vendorLabel = plan?.name?.let { "Command Code $it" } ?: "Command Code",
                windows = windows, provenance = prov, observedAt = now,
            )
            return UpstreamQuotaSnapshot(
                subjectId = subjectId, provenance = prov, capturedAt = now,
                plan = plan?.let { QuotaPlan(it.name) },
                pools = listOf(p),
                bindings = listOf(QuotaPoolBinding(key, QuotaPoolBinding.Target.Subject, QuotaPoolBinding.Evidence.assumedSubjectWide)),
            )
        }
        if (known) {
            val key = QuotaPoolKey.of(subjectId, "balance", "USD")
            val p = QuotaPool(
                id = key, subjectId = subjectId, kind = QuotaPool.Kind.prepaidBalance,
                unit = QuotaUnit.Currency("USD"), vendorLabel = "USD balance",
                amounts = QuotaAmounts(remaining = left), provenance = prov, observedAt = now,
            )
            return UpstreamQuotaSnapshot(
                subjectId = subjectId, provenance = prov, capturedAt = now, pools = listOf(p),
                bindings = listOf(QuotaPoolBinding(key, QuotaPoolBinding.Target.Subject, QuotaPoolBinding.Evidence.assumedSubjectWide)),
            )
        }
        throw QuotaFetchError(QuotaError.Kind.unsupportedResponse, "no balance in the reply")
    }

    private fun cmdTime(v: JsonElement?): Long? {
        val p = v as? JsonPrimitive ?: return null
        if (p.isString) {
            p.content.toDoubleOrNull()?.let { return epoch(it) }
            ClaudeSubscriptionQuotaAdapter.parseIsoDate(p.content)?.let { return it }
            return null
        }
        val n = QuotaDecimalParser.parse(p)?.toDouble() ?: return null
        return epoch(n)
    }

    private fun epoch(n: Double): Long? {
        if (n <= 0) return null
        return if (n < 1e12) (n * 1000).toLong() else n.toLong()
    }
}

// MARK: - OpenCode Go (rolling 5h / weekly / monthly windows)

/**
 * 1:1 port of magpie's readOpenCodeGo: GET https://opencode.ai/zen/go/v1/usage
 *   {"usage":{"rolling":{"status":"ok","percent":37,"resetsAt":"…"},
 *             "weekly":{…},"monthly":{…}}}
 * Only the Go gateway (`/zen/go` or `/inference/go`); Zen has no usage API.
 */
object OpenCodeGoQuotaAdapter : ProviderQuotaAdapter {
    override val adapterId = "opencodego.usage"
    override val vendor = QuotaVendor.openCode
    const val ENDPOINT = "opencode.ai/zen/go/v1/usage"

    /** Only the Go gateway (`/zen/go`, `/inference/go`) has a usage query. */
    fun isGoGateway(d: QuotaInstanceDescriptor): Boolean {
        val path = d.basePath()
        return path.startsWith("/zen/go") || path.startsWith("/inference/go")
    }

    override fun capability(d: QuotaInstanceDescriptor) =
        if (isGoGateway(d)) {
            QuotaCapability.activeQuery(QuotaSource.providerDashboardAPI, QuotaConfidence.observedClient)
        } else {
            QuotaCapability.unsupported(QuotaSubject.UnsupportedReason.vendorHasNoQuotaAPI)
        }

    override suspend fun fetch(ctx: QuotaFetchContext): QuotaFetchOutcome {
        val r = ctx.transport.get("https://$ENDPOINT", ctx.credential)
        QuotaHttp.error(r, ENDPOINT, ctx.now)?.let { throw it }
        return QuotaFetchOutcome(parse(r.body, ctx.subjectId, ctx.now), isComplete = true)
    }

    fun parse(data: ByteArray, subjectId: QuotaSubjectID, now: Long): UpstreamQuotaSnapshot {
        val o = QuotaHttp.jsonObject(data, ENDPOINT)
        val usage = o.obj("usage")
            ?: throw QuotaFetchError(QuotaError.Kind.unsupportedResponse, "OpenCode Go's reply has no usage")
        val prov = QuotaProvenance(QuotaSource.providerDashboardAPI, QuotaConfidence.observedClient, adapterId, ENDPOINT)
        val windows = mutableListOf<QuotaWindow>()
        for ((key, id, span) in listOf(
            Triple("rolling", "5h", 5 * 3600L),
            Triple("weekly", "7d", 7 * 86400L),
            Triple("monthly", "month", 30 * 86400L),
        )) {
            val w = usage.obj(key) ?: continue
            val pct = w.dec("percent") ?: continue
            val resets = if (pct.signum() > 0) parseDateTime(w.str("resetsAt")) else null
            windows += QuotaWindow(
                id = id, durationSeconds = span, isRolling = true,
                reportedUsedFraction = pct.coerceIn(BigDecimal.ZERO, HUNDRED_D).divide(HUNDRED_D).normalized(),
                resetsAt = resets, observedAt = now, provenance = prov,
            )
        }
        if (windows.isEmpty()) {
            throw QuotaFetchError(QuotaError.Kind.unsupportedResponse, "OpenCode Go's reply has no rolling, weekly or monthly window")
        }
        val poolKey = QuotaPoolKey.of(subjectId, "plan")
        val pool = QuotaPool(
            id = poolKey, subjectId = subjectId, kind = QuotaPool.Kind.usageWindow, unit = QuotaUnit.PercentOnly,
            vendorLabel = "OpenCode Go", windows = windows, provenance = prov, observedAt = now,
        )
        return UpstreamQuotaSnapshot(
            subjectId = subjectId, provenance = prov, capturedAt = now, pools = listOf(pool),
            bindings = listOf(QuotaPoolBinding(poolKey, QuotaPoolBinding.Target.Subject, QuotaPoolBinding.Evidence.assumedSubjectWide)),
        )
    }
}
