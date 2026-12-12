package wtf.mahdi.glassesconnect.soul

import java.io.IOException
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import wtf.mahdi.glassesconnect.soul.llm.OpenAiCompatClient

class GatewayResponseTest {
    private val host = "https://slb-v1.api.fan"
    private val settings = SoulSettings(llmBaseUrl = host, llmApiKey = "example", llmModel = "deepseek-v4-flash")

    @Test fun gatewayRootAndUnversionedRouteUseV1WithoutChangingOtherPathsOrKeys() {
        listOf(host, "$host/", "$host/chat/completions", "$host/v1", "$host/v1/chat/completions/").forEach {
            assertEquals("$host/v1/chat/completions", OpenAiCompatClient.resolveCompletionsUrl(it))
        }
        val restored = settings.sanitized()
        assertEquals("$host/v1", restored.llmBaseUrl)
        assertEquals(settings.llmApiKey, restored.llmApiKey)
        assertEquals(settings.llmModel, restored.llmModel)
        listOf("$host/custom", "https://slb-v1.api.fan.example.org", "http://127.0.0.1:11434").forEach {
            assertEquals("$it/chat/completions", OpenAiCompatClient.resolveCompletionsUrl(it))
        }
    }

    private fun chat(body: String, mime: String? = null): String {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            assertEquals("$host/v1/chat/completions", chain.request().url.toString())
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").apply { mime?.let { header("Content-Type", it) } }
                .body(body.toResponseBody()).build()
        }.build()
        return OpenAiCompatClient(client).runTextTurnStream(settings, "", userText = "2+3=?").answer
    }

    @Test fun gatewayStreamReturnsFinalAnswer() {
        val body = """
            data: {"choices":[{"delta":{"reasoning_content":"internal"}}]}

            data: {"choices":[{"delta":{"content":"5"}}]}

            data: {"choices":[{"delta":{},"finish_reason":"stop"}]}

            data: {"choices":[],"usage":{"completion_tokens":5}}

            data: [DONE]
        """.trimIndent()
        assertEquals("5", chat(body, "text/event-stream"))
    }

    @Test fun httpSuccessWithoutAnAnswerDoesNotPretendToAcknowledge() {
        listOf("" to null, " " to "application/json", "data: [DONE]" to "text/event-stream",
            """{"choices":[]}""" to "application/json",
            """data: {"error":{"message":"private"}}""" to "text/event-stream",
            """data: {"choices":[{"delta":{"reasoning_content":"private"}}]}""" to "text/event-stream",
            "<html></html>" to "text/html"
        ).forEach { (body, type) ->
            val error = runCatching { chat(body, type) }.exceptionOrNull()
            assertTrue(error is IOException)
            assertFalse(error!!.message.orEmpty().contains("private"))
        }
    }
}
