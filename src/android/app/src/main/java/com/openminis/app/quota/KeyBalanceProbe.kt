package com.openminis.app.quota

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

internal data class BalanceMapping(
    val path: String, val remaining: String, val used: String = "", val total: String = "", val currency: String = "",
) {
    fun valid() = path.matches(Regex("/[A-Za-z0-9_-][A-Za-z0-9_./-]{0,180}")) && !path.contains("..") &&
        remaining.isNotBlank() && listOf(remaining, used, total, currency).all { it.matches(Regex("[A-Za-z0-9_.-]{0,120}")) }
}

internal data class KeyBalance(
    val scope: String, val remaining: Double?, val unit: String = "USD", val used: Double? = null,
    val total: Double? = null, val note: String = "", val reset: Long? = null,
    val timestamp: Long = System.currentTimeMillis(), val error: Boolean = false,
) {
    val low get() = remaining != null && (remaining <= 0 || (unit == "USD" && remaining < 0.1))
    companion object { fun failure(reason: String) = KeyBalance(reason, null, error = true) }
}

private fun JsonObject?.field(path: String): String? {
    var node: JsonElement? = this
    for (part in path.split('.')) node = when (val value = node) {
        is JsonObject -> value[part]
        is JsonArray -> value.getOrNull(part.toIntOrNull() ?: return null)
        else -> null
    }
    return (node as? JsonPrimitive)?.contentOrNull
}
private fun JsonObject?.num(path: String) = field(path)?.toDoubleOrNull()?.takeIf { it.isFinite() }
private fun JsonObject?.payload() = (this?.get("data") as? JsonObject) ?: this
private fun String?.unitOr(fallback: String) = this?.uppercase()?.takeIf { it.matches(Regex("[A-Z]{2,10}")) } ?: fallback
private fun String?.epoch(): Long? = this?.let { text ->
    text.toLongOrNull()?.let { if (it in 1..9999999999L) it * 1000 else it }
        ?: runCatching { java.time.Instant.parse(text).toEpochMilli() }.getOrNull()
}

/** Only the configured HTTPS origin receives the credential. No model requests. */
internal class KeyBalanceProbe(private val http: QuotaHttpTransport, private val spacing: Long = 450) {
    private class Site {
        val mutex = Mutex()
        var retryAt = 0L
        var nextAt = 0L
        var hint: String? = null
        val cache = linkedMapOf<String, Pair<Long, KeyBalance>>()
    }
    private val sites = ConcurrentHashMap<String, Site>()
    private class Stop(val reason: String) : Exception()

    suspend fun query(base: String, key: String, force: Boolean = false, custom: BalanceMapping? = null): KeyBalance {
        val url = base.trim().toHttpUrlOrNull() ?: return KeyBalance.failure("请填写有效的 HTTPS 端点")
        if (!url.isHttps || url.username.isNotEmpty() || url.password.isNotEmpty() || url.query != null || url.fragment != null ||
            key.isBlank() || key.any { it.isWhitespace() } || custom?.valid() == false) return KeyBalance.failure("检查 HTTPS 端点、Key 和映射")
        val origin = url.newBuilder().encodedPath("/").build().toString().trimEnd('/')
        val host = url.host.trimEnd('.')
        val site = sites.computeIfAbsent(origin) { Site() }
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).contentToString() + custom.toString()
        val start = System.nanoTime()
        return site.mutex.withLock {
            site.cache[digest]?.let { (at, cached) ->
                if ((!force || at > start) && System.nanoTime() - at < 60_000_000_000L) return@withLock cached
            }
            suspend fun get(path: String, public: Boolean = false, optional: Boolean = false): JsonObject? {
                if (site.retryAt > System.currentTimeMillis()) throw Stop("接口限流，请稍后刷新")
                delay((site.nextAt - System.currentTimeMillis()).coerceAtLeast(0))
                val reply = http.get(origin + path, if (public) "" else key)
                site.nextAt = System.currentTimeMillis() + spacing
                when (reply.status) {
                    401, 403 -> if (optional && reply.status == 403) return null else throw Stop("Key 无效或无查询权限 · ${reply.status}")
                    429 -> {
                        site.retryAt = System.currentTimeMillis() + (reply.headers["retry-after"]?.toLongOrNull() ?: 60).coerceIn(1, 86400) * 1000
                        throw Stop("接口限流，请稍后刷新")
                    }
                    in 300..399 -> throw Stop("已拒绝重定向，请核对端点")
                    !in 200..299 -> return null
                }
                return runCatching { Json.parseToJsonElement(reply.body.decodeToString()) as? JsonObject }.getOrNull()
                    ?.takeUnless { it.field("success") == "false" }
            }
            fun domain(d: String) = host == d || host.endsWith(".$d")
            val wallet = "账户余额（同账户共享）"
            val cap = "Key 额度"
            suspend fun gateway(kind: String): KeyBalance? {
                when (kind) {
                    "new" -> {
                        val status = get("/api/status", public = true).payload()
                        val data = get("/api/usage/token/").payload() ?: return null
                        val display = status.field("quota_display_type").unitOr("USD")
                        val rate = if (display == "CNY") status.num("usd_exchange_rate")?.takeIf { it > 0 } ?: 1.0 else 1.0
                        val factor = if (display == "TOKENS") 1.0 else rate / (status.num("quota_per_unit")?.takeIf { it > 0 } ?: 500000.0)
                        val account = "user_quota" in data || data.field("unlimited_quota") == "true"
                        return KeyBalance(if (account) wallet else cap, (data.num("total_available") ?: return null) * factor,
                            display, data.num("total_used")?.times(factor), data.num("total_granted")?.times(factor))
                    }
                    "sub" -> {
                        val d = get("/v1/usage").payload() ?: return null
                        if (d.field("isValid") == "false") throw Stop("Key 无效")
                        val unit = d.field("unit").unitOr("USD")
                        val windows = mutableListOf<Pair<Double, Long?>>()
                        for (w in (d["rate_limits"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()) {
                            val left = w.num("remaining") ?: ((w.num("limit") ?: continue) - (w.num("used") ?: continue))
                            windows.add(left to w.field("reset_at").epoch())
                        }
                        val sub = d["subscription"] as? JsonObject
                        for (period in listOf("daily", "weekly", "monthly")) {
                            val limit = sub.num("${period}_limit_usd")?.takeIf { it > 0 } ?: continue
                            val used = sub.num("${period}_usage_usd") ?: sub.num("${period}_used_usd") ?: continue
                            windows.add(limit - used to sub.field("${period}_reset_at").epoch())
                        }
                        val total = d.num("quota.limit")
                        val used = d.num("quota.used")
                        val balance = d.num("balance")
                        val left = d.num("remaining")?.takeUnless { it == -1.0 }
                            ?: if (total != null && used != null) total - used else null
                        val tight = windows.minByOrNull { it.first }
                        if (tight != null && (left == null || tight.first <= left) && (sub != null || tight.first <= 0 || total != null)) {
                            return KeyBalance("订阅窗口", tight.first, unit, note = "最紧窗口", reset = tight.second)
                        }
                        if (sub != null && left == null && d.num("remaining") == -1.0) return KeyBalance("订阅窗口", null, note = "无上限")
                        if (balance != null && sub == null && total == null) return KeyBalance(wallet, balance, unit)
                        return KeyBalance(if (sub != null) "订阅窗口" else cap, left ?: return null, unit, used, total)
                    }
                    "legacy" -> {
                        val limit = get("/v1/dashboard/billing/subscription").num("hard_limit_usd") ?: return null
                        val used = (get("/v1/dashboard/billing/usage").num("total_usage") ?: return null) / 100
                        return if (limit >= 1e8) KeyBalance(cap, null, used = used, note = "无上限")
                            else KeyBalance(cap, limit - used, used = used, total = limit)
                    }
                    "lite" -> {
                        val info = get("/key/info")?.get("info") as? JsonObject ?: return null
                        val used = info.num("spend") ?: return null
                        val budget = info.num("max_budget")
                        return KeyBalance("Key 预算", budget?.minus(used), used = used, total = budget, reset = info.field("budget_reset_at").epoch())
                    }
                }
                return null
            }
            suspend fun readBalance(): KeyBalance? {
                if (custom != null) {
                    val d = get(custom.path)
                    return KeyBalance("自定义余额", d.num(custom.remaining) ?: return null, d.field(custom.currency).unitOr("单位未指定"),
                        d.num(custom.used), d.num(custom.total))
                }
                val currency = if (host.endsWith(".cn")) "CNY" else "USD"
                when {
                    domain("openrouter.ai") -> {
                        val info = get("/api/v1/key").payload()
                        val credits = get("/api/v1/credits", optional = true).payload()
                        val all = credits.num("total_credits")
                        val spent = credits.num("total_usage")
                        val quota = info.num("limit_remaining")
                        if (all != null && spent != null) return KeyBalance(wallet, all - spent, used = spent, total = all,
                            note = quota?.let { "Key 剩余 $it USD" }.orEmpty())
                        if (info == null) return null
                        return KeyBalance(cap, quota, used = info.num("usage"), total = info.num("limit"), note = "无账户余额权限")
                    }
                    domain("deepseek.com") -> {
                        val d = get("/user/balance")
                        return KeyBalance(wallet, d.num("balance_infos.0.total_balance") ?: return null,
                            d.field("balance_infos.0.currency").unitOr("CNY"), note = listOfNotNull(
                                d.num("balance_infos.0.topped_up_balance")?.let { "充值 $it" },
                                d.num("balance_infos.0.granted_balance")?.let { "赠送 $it" }).joinToString(" · "))
                    }
                    domain("moonshot.cn") || domain("moonshot.ai") -> {
                        val d = get("/v1/users/me/balance").payload()
                        return KeyBalance(wallet, d.num("available_balance") ?: return null, currency,
                            note = listOfNotNull(d.num("cash_balance")?.let { "现金 $it" }, d.num("voucher_balance")?.let { "代金券 $it" }).joinToString(" · "))
                    }
                    domain("siliconflow.cn") || domain("siliconflow.com") -> {
                        val d = get("/v1/user/info").payload()
                        return KeyBalance(wallet, d.num("totalBalance") ?: d.num("balance") ?: return null, currency)
                    }
                    domain("stepfun.com") || domain("stepfun.ai") -> return KeyBalance(wallet, get("/v1/accounts").payload().num("balance") ?: return null, "CNY")
                    domain("bigmodel.cn") -> {
                        val amount = get("/api/paas/v4/users/me/balance").payload().num("balance")
                            ?: get("/api/biz/account/query-customer-account-report").payload().num("balance") ?: return null
                        return KeyBalance(wallet, amount, "CNY")
                    }
                    listOf("openai.com", "anthropic.com", "x.ai", "googleapis.com", "aliyuncs.com", "chatgpt.com", "kimi.com", "api.githubcopilot.com").any(::domain) ->
                        throw Stop("不支持普通 Key 查询余额，请前往控制台")
                }
                for (kind in (listOfNotNull(site.hint) + listOf("new", "sub", "legacy", "lite")).distinct()) {
                    val amount = gateway(kind) ?: continue
                    site.hint = kind
                    return amount
                }
                return null
            }
            try {
                val result = readBalance() ?: return@withLock KeyBalance.failure("未找到可读余额，可自定义接口")
                site.cache[digest] = System.nanoTime() to result
                if (site.cache.size > 128) site.cache.remove(site.cache.keys.first())
                result
            } catch (e: CancellationException) { throw e }
            catch (e: Stop) { KeyBalance.failure(e.reason) }
            catch (_: Exception) { KeyBalance.failure("网络异常，请检查端点后重试") }
        }
    }
}
