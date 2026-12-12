package wtf.mahdi.glassesconnect.soul

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import wtf.mahdi.glassesconnect.soul.llm.OpenAiCompatClient

class ApiKeyCopyTest {
    private val wrapped = " \uFEFFBearer sk-example\r\n123\u200B4\t "
    @Test fun wrappedKeyReachesChatCompletionsAsOneHeader() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"role":"assistant","content":"{}"},"finish_reason":"stop"}]}"""))
            val settings = SoulSettings(llmBaseUrl = server.url("/v1").toString(), llmApiKey = wrapped)
            OpenAiCompatClient(OkHttpClient()).runJsonCompletion(settings, "test", "hello")
            val request = server.takeRequest()
            assertEquals("/v1/chat/completions", request.path)
            assertEquals(listOf("Bearer sk-example1234"), request.headers.values("Authorization"))
        }
    }

    @Test fun cleansStoredKeysAndRejectsAmbiguousOrInvalidInputWithoutEcho() {
        val settings = SoulSettings(llmApiKey = wrapped, asrApiKey = wrapped, visionApiKey = wrapped,
            mimoApiKey = wrapped, breezeBlueApiKey = wrapped, customTtsApiKey = wrapped).sanitized()
        listOf(settings.llmApiKey, settings.asrApiKey, settings.visionApiKey,
            settings.mimoApiKey, settings.breezeBlueApiKey, settings.customTtsApiKey).forEach {
            assertEquals("sk-example1234", it)
        }
        for (input in listOf("sk-example\nsk-second", "sk-example\u0000", "sk-example中文")) {
            val error = runCatching { SoulSettings.requestApiKey(input) }.exceptionOrNull()
            assertTrue(error is IllegalArgumentException)
            assertFalse(error!!.message.orEmpty().contains("example"))
        }
    }
}
