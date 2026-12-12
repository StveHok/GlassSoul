package wtf.mahdi.glassesconnect.soul.usage

import wtf.mahdi.glassesconnect.soul.SoulSettings

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URI

/**
 * Result of an API account balance lookup.
 */
data class BalanceResult(
    val supported: Boolean,
    val balanceText: String = "",
    val currency: String = "",
    val detail: String = "",
)

/**
 * Provider selector for [BalanceChecker.checkBalance].
 * [AUTO] detects DeepSeek or SiliconFlow automatically from the `baseUrl` host.
 */
enum class BalanceProvider {
    AUTO,
    DEEPSEEK,
    SILICONFLOW,
}

/**
 * Queries account balance for providers that expose an official REST balance endpoint:
 * - DeepSeek: `GET {base_url}/user/balance` (`balance_infos`)
 * - SiliconFlow: `GET {origin}/v1/user/info` (`data.totalBalance`)
 *
 * Never throws on unsupported providers, HTTP errors, or malformed JSON.
 */
class BalanceChecker(
    private val client: OkHttpClient,
) {
    fun checkBalance(
        baseUrl: String,
        apiKey: String,
        provider: BalanceProvider = BalanceProvider.AUTO,
    ): BalanceResult {
        val cleanBase = baseUrl.trim().trimEnd('/')
        val cleanKey = SoulSettings.requestApiKey(apiKey)

        if (cleanBase.isEmpty()) {
            return BalanceResult(supported = false, detail = "未配置 API 地址")
        }

        val resolvedProvider = when (provider) {
            BalanceProvider.AUTO -> detectProvider(cleanBase)
            else -> provider
        }

        if (resolvedProvider == null) {
            return BalanceResult(supported = false, detail = "当前服务商暂不支持余额查询")
        }

        if (cleanKey.isEmpty()) {
            return BalanceResult(supported = true, detail = "未配置 API Key")
        }

        return when (resolvedProvider) {
            BalanceProvider.DEEPSEEK -> queryDeepSeekBalance(cleanBase, cleanKey)
            BalanceProvider.SILICONFLOW -> querySiliconFlowBalance(cleanBase, cleanKey)
            BalanceProvider.AUTO -> BalanceResult(supported = false, detail = "当前服务商暂不支持余额查询")
        }
    }

    internal fun detectProvider(baseUrl: String): BalanceProvider? {
        val host = try {
            URI(baseUrl).host?.trim()?.lowercase().orEmpty()
        } catch (_: Exception) {
            ""
        }
        return when {
            host == "deepseek.com" || host.endsWith(".deepseek.com") -> BalanceProvider.DEEPSEEK
            host == "siliconflow.cn" || host.endsWith(".siliconflow.cn") ||
                host == "siliconflow.com" || host.endsWith(".siliconflow.com") -> BalanceProvider.SILICONFLOW
            else -> null
        }
    }

    internal fun resolveDeepSeekUrl(baseUrl: String): String {
        val trimmed = baseUrl.trim().trimEnd('/')
        return when {
            trimmed.endsWith("/user/balance") -> trimmed
            trimmed.endsWith("/v1/chat/completions") -> "${trimmed.removeSuffix("/v1/chat/completions")}/user/balance"
            trimmed.endsWith("/v1") -> "${trimmed.removeSuffix("/v1")}/user/balance"
            else -> "$trimmed/user/balance"
        }
    }

    internal fun resolveSiliconFlowUrl(baseUrl: String): String {
        val uri = URI(baseUrl.trim())
        val scheme = uri.scheme?.takeIf { it.isNotBlank() } ?: "https"
        val host = uri.host?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("Invalid SiliconFlow base URL")
        val portPart = if (uri.port != -1) ":${uri.port}" else ""
        return "$scheme://$host$portPart/v1/user/info"
    }

    private fun queryDeepSeekBalance(baseUrl: String, apiKey: String): BalanceResult {
        return try {
            val url = resolveDeepSeekUrl(baseUrl)
            val req = Request.Builder()
                .url(url)
                .get()
                .header("Authorization", "Bearer $apiKey")
                .header("Accept", "application/json")
                .build()

            client.newCall(req).execute().use { resp ->
                val rawBody = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val snippet = scrubSecret(rawBody.take(160).trim(), apiKey)
                    return BalanceResult(
                        supported = true,
                        detail = "查询失败 (HTTP ${resp.code})${if (snippet.isNotEmpty()) ": $snippet" else ""}",
                    )
                }

                val root = JSONObject(rawBody)
                val infos = root.optJSONArray("balance_infos")
                if (infos == null || infos.length() == 0) {
                    return BalanceResult(supported = true, detail = "未返回余额明细")
                }

                var selected: JSONObject? = null
                for (i in 0 until infos.length()) {
                    val item = infos.optJSONObject(i) ?: continue
                    if (selected == null) selected = item
                    if (item.optString("currency").equals("CNY", ignoreCase = true)) {
                        selected = item
                        break
                    }
                }
                if (selected == null) {
                    return BalanceResult(supported = true, detail = "余额数据为空")
                }

                val currency = optNonNullString(selected, "currency").ifBlank { "CNY" }
                val total = optNonNullString(selected, "total_balance").trim()
                val granted = optNonNullString(selected, "granted_balance").trim()
                val toppedUp = optNonNullString(selected, "topped_up_balance").trim()
                val isAvailable = root.optBoolean("is_available", true)

                val detailParts = mutableListOf<String>()
                if (!isAvailable) detailParts.add("余额不足")
                if (toppedUp.isNotEmpty()) detailParts.add("充值 $toppedUp")
                if (granted.isNotEmpty()) detailParts.add("赠送 $granted")

                BalanceResult(
                    supported = true,
                    balanceText = total,
                    currency = currency,
                    detail = detailParts.joinToString(" · "),
                )
            }
        } catch (e: Exception) {
            val msg = scrubSecret(e.message ?: e.javaClass.simpleName, apiKey)
            BalanceResult(supported = true, detail = "查询异常: $msg")
        }
    }

    private fun querySiliconFlowBalance(baseUrl: String, apiKey: String): BalanceResult {
        return try {
            val url = resolveSiliconFlowUrl(baseUrl)
            val req = Request.Builder()
                .url(url)
                .get()
                .header("Authorization", "Bearer $apiKey")
                .header("Accept", "application/json")
                .build()

            client.newCall(req).execute().use { resp ->
                val rawBody = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val snippet = scrubSecret(rawBody.take(160).trim(), apiKey)
                    return BalanceResult(
                        supported = true,
                        detail = "查询失败 (HTTP ${resp.code})${if (snippet.isNotEmpty()) ": $snippet" else ""}",
                    )
                }

                val root = JSONObject(rawBody)
                val data = root.optJSONObject("data")
                    ?: return BalanceResult(supported = true, detail = "未返回账户信息")

                val totalBalance = optNonNullString(data, "totalBalance").trim()
                    .ifEmpty { optNonNullString(data, "balance").trim() }
                val giftBalance = optNonNullString(data, "balance").trim()
                val chargeBalance = optNonNullString(data, "chargeBalance").trim()

                val detailParts = mutableListOf<String>()
                if (chargeBalance.isNotEmpty()) detailParts.add("充值 $chargeBalance")
                if (giftBalance.isNotEmpty() && giftBalance != totalBalance) detailParts.add("赠送 $giftBalance")

                BalanceResult(
                    supported = true,
                    balanceText = totalBalance,
                    currency = "CNY",
                    detail = detailParts.joinToString(" · "),
                )
            }
        } catch (e: Exception) {
            val msg = scrubSecret(e.message ?: e.javaClass.simpleName, apiKey)
            BalanceResult(supported = true, detail = "查询异常: $msg")
        }
    }

    private fun optNonNullString(obj: JSONObject, key: String): String =
        if (!obj.has(key) || obj.isNull(key)) "" else obj.optString(key, "")

    private fun scrubSecret(text: String, secret: String): String {
        if (text.isEmpty() || secret.isEmpty()) return text
        return text.replace(secret, "***")
    }
}
