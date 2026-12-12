package wtf.mahdi.glassesconnect.soul

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import wtf.mahdi.glassesconnect.soul.llm.LlmUsage
import wtf.mahdi.glassesconnect.soul.usage.BalanceChecker
import wtf.mahdi.glassesconnect.soul.usage.BalanceProvider
import wtf.mahdi.glassesconnect.soul.usage.JsonFileUsageStore
import wtf.mahdi.glassesconnect.soul.usage.UsageLedger
import java.io.File
import java.nio.file.Files
import java.util.TimeZone

class UsageAndBalanceTest {

    @Test
    fun usageLedgerPersistsToJsonFileAndComputesDailyMonthlyRiceBowls() {
        val tempDir = Files.createTempDirectory("glasssoul_usage_test").toFile()
        val storeFile = File(tempDir, "usage_ledger.json")
        try {
            val utc = TimeZone.getTimeZone("UTC")
            // 2026-12-12T10:00:00Z and 2026-12-11T10:00:00Z
            val day1Ms = 1_796_983_200_000L // 2026-12-11
            val day2Ms = 1_797_069_600_000L // 2026-12-12
            var bowlSize = 10_000

            val store1 = JsonFileUsageStore(storeFile)
            val ledger1 = UsageLedger(
                store = store1,
                tokensPerRiceBowlProvider = { bowlSize },
                clockMs = { day2Ms },
                timeZone = utc,
            )

            ledger1.recordAsr("FunAudioLLM/SenseVoiceSmall", audioSeconds = 4.5, createdAtMs = day2Ms)
            ledger1.recordLlm("deepseek-chat", LlmUsage(promptTokens = 8_000, completionTokens = 2_000), createdAtMs = day2Ms)
            ledger1.recordLlm("deepseek-chat", LlmUsage(promptTokens = 4_000, completionTokens = 1_000), createdAtMs = day2Ms)
            ledger1.recordLlm("Qwen/Qwen2.5-VL-7B", LlmUsage(promptTokens = 5_000, completionTokens = 500), kind = UsageLedger.KIND_VISION, createdAtMs = day2Ms)
            ledger1.recordTts("breezeblue", chars = 68, createdAtMs = day2Ms)
            // Yesterday entry (same month)
            ledger1.recordLlm("deepseek-chat", LlmUsage(promptTokens = 9_000, completionTokens = 1_000), createdAtMs = day1Ms)

            // Reload from disk via a fresh JsonFileUsageStore instance
            val ledger2 = UsageLedger(
                store = JsonFileUsageStore(storeFile),
                tokensPerRiceBowlProvider = { bowlSize },
                clockMs = { day2Ms },
                timeZone = utc,
            )
            val todayStr = ledger2.dateStrFor(day2Ms)
            val monthStr = ledger2.monthStrFor(day2Ms)

            val daily = ledger2.getDailySummary(todayStr)
            assertEquals(20_500, daily.totalTokens)
            assertEquals(17_000, daily.promptTokens)
            assertEquals(3_500, daily.completionTokens)
            assertEquals(2.05, daily.riceBowls, 0.0001)
            assertEquals(4.5, daily.asrSeconds, 0.001)
            assertEquals(68, daily.ttsChars)
            assertEquals(2, daily.turnsCount)
            assertTrue(ledger2.formatRiceBowlHeadline(daily).contains("2.1 碗白饭"))

            val monthly = ledger2.getMonthlySummary(monthStr)
            assertEquals(30_500, monthly.totalTokens)
            assertEquals(3.05, monthly.riceBowls, 0.0001)
            assertEquals(3, monthly.turnsCount)

            // Changing tokensPerRiceBowl updates conversion live
            bowlSize = 5_000
            assertEquals(4.1, ledger2.getDailySummary(todayStr).riceBowls, 0.0001)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun balanceCheckerParsesDeepSeekSiliconFlowAndHandlesUnsupportedSafely() {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """{
                        "is_available": true,
                        "balance_infos": [
                            {"currency": "USD", "total_balance": "1.00", "granted_balance": "0.00", "topped_up_balance": "1.00"},
                            {"currency": "CNY", "total_balance": "28.50", "granted_balance": "3.50", "topped_up_balance": "25.00"}
                        ]
                    }""",
                ),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """{
                        "code": 20000,
                        "status": true,
                        "data": {"balance": "14.00", "chargeBalance": "20.00", "totalBalance": "34.00"}
                    }""",
                ),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(401)
                .setBody("invalid token sk-secret-bal"),
        )
        server.start()
        try {
            val checker = BalanceChecker(OkHttpClient())

            // Auto-detection check
            assertEquals(BalanceProvider.DEEPSEEK, checker.detectProvider("https://api.deepseek.com/v1"))
            assertEquals(BalanceProvider.SILICONFLOW, checker.detectProvider("https://api.siliconflow.cn/v1"))
            assertEquals(null, checker.detectProvider("https://api.openai.com/v1"))

            // 1. DeepSeek balance (strips trailing /v1 -> /user/balance, prefers CNY)
            assertEquals("https://api.deepseek.com/user/balance", checker.resolveDeepSeekUrl("https://api.deepseek.com/v1"))
            assertEquals("https://api.deepseek.com/user/balance", checker.resolveDeepSeekUrl("https://api.deepseek.com/v1/"))
            assertEquals("https://api.deepseek.com/user/balance", checker.resolveDeepSeekUrl("https://api.deepseek.com"))
            val dsRes = checker.checkBalance(
                baseUrl = server.url("/v1").toString(),
                apiKey = "ds-key-1",
                provider = BalanceProvider.DEEPSEEK,
            )
            assertTrue(dsRes.supported)
            assertEquals("28.50", dsRes.balanceText)
            assertEquals("CNY", dsRes.currency)
            assertTrue(dsRes.detail.contains("25.00"))
            val dsReq = server.takeRequest()
            assertEquals("/user/balance", dsReq.path)
            assertEquals("Bearer ds-key-1", dsReq.getHeader("Authorization"))

            // 2. SiliconFlow balance (resolves origin + /v1/user/info even when baseUrl has nested path)
            val sfRes = checker.checkBalance(
                baseUrl = server.url("/custom/nested/v1").toString(),
                apiKey = "sf-key-2",
                provider = BalanceProvider.SILICONFLOW,
            )
            assertTrue(sfRes.supported)
            assertEquals("34.00", sfRes.balanceText)
            assertEquals("CNY", sfRes.currency)
            val sfReq = server.takeRequest()
            assertEquals("/v1/user/info", sfReq.path)
            assertEquals("Bearer sf-key-2", sfReq.getHeader("Authorization"))

            // 3. HTTP 401 never throws and scrubs secret key
            val errRes = checker.checkBalance(
                baseUrl = server.url("/v1").toString(),
                apiKey = "sk-secret-bal",
                provider = BalanceProvider.DEEPSEEK,
            )
            assertTrue(errRes.supported)
            assertEquals("", errRes.balanceText)
            assertFalse(errRes.detail.contains("sk-secret-bal"))
            assertTrue(errRes.detail.contains("401"))

            // 4. Unsupported provider returns supported=false with zero HTTP calls
            val unsupported = checker.checkBalance("https://api.openai.com/v1", "sk-openai")
            assertFalse(unsupported.supported)
            assertEquals(3, server.requestCount)
        } finally {
            server.shutdown()
        }
    }
}
