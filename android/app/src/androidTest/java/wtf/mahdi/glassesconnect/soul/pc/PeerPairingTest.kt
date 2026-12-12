package wtf.mahdi.glassesconnect.soul.pc

import androidx.test.platform.app.InstrumentationRegistry
import android.util.Base64
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import wtf.mahdi.glassesconnect.soul.SoulSettings

/** Pass an ephemeral, read-only test invite from scripts/android_peer_smoke.py. */
class PeerPairingTest {
    @Test fun ephemeralPairAndDownload() {
        val raw=InstrumentationRegistry.getArguments().getString("invite")
        assumeTrue(!raw.isNullOrBlank())
        val qr=JSONObject(Base64.decode(raw!!, Base64.URL_SAFE).decodeToString())
        val ctx=InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = ctx.getSharedPreferences("peer-test-" + java.util.UUID.randomUUID(), 0)
        var settings=SoulSettings(llmBaseUrl="https://slb-v1.api.fan", llmApiKey="example\nkey",
            llmModel="deepseek-v4-flash").sanitized()
        val office=PeerOffice(ctx){settings}
        settings=office.pair(qr,setOf("read"),setOf("demo"))
            settings.save(prefs)
            SoulSettings.savePcSyncTime(prefs, 123L)
            val restored=SoulSettings.load(prefs)
            assertEquals(settings.pcPluginToken,restored.pcPluginToken)
            assertEquals(PeerOffice.BASE,restored.pcPluginUrl)
            assertFalse(restored.pcSyncEnabled)
            assertEquals(123L,restored.pcLastSyncMs)
            assertEquals("https://slb-v1.api.fan/v1",restored.llmBaseUrl)
            assertEquals("examplekey",restored.llmApiKey)
            settings=restored
        try {
            val client=PcPluginClient(okhttp3.OkHttpClient.Builder().addInterceptor(office).build())
            val caps=client.fetchCapabilities(settings.pcPluginUrl, settings.pcPluginToken)
            assertTrue(caps.ok)
            assertEquals(listOf("demo"),caps.allowedRoots)
            assertEquals(4,caps.toolSchemasJson.size)
            val args=JSONObject().put("query","sample")
            val list=client.executeTool(settings.pcPluginUrl,settings.pcPluginToken,"search_workspace_files",args.toString())
            assertEquals("demo/sample.txt",list.getJSONArray("files").getJSONObject(0).getString("path"))
            val request=JSONObject().put("path","demo/sample.txt").put("question","test")
            val pending=office.tool("read_document_summary",request)
            assertFalse(pending.has("excerpts"))
            val id=pending.getString("confirmation_id")
            val response=office.call("/v1/plugin/confirmations/$id/approve").getJSONObject("result")
            assertTrue(response.getString("excerpts").contains("abcdefgh"))
            assertTrue(office.tool("read_document_summary",request).has("excerpts"))
            settings=settings.copy(llmModel="different-model")
            assertTrue(office.tool("read_document_summary",request).has("confirmation_id"))
            val doc=office.tool("send_file_to_phone",JSONObject().put("path","demo/sample.txt"))
            assertEquals(640000L,doc.getLong("size"))
            val partial=java.io.File(ctx.cacheDir,"pc-"+doc.getString("sha256")+".part")
            partial.writeText("abcdefgh".repeat(10000))
            assertTrue(office.download(doc).contains("sample.txt"))
            office.disconnect(settings.pcPluginToken)
            assertTrue(client.fetchCapabilities(settings.pcPluginUrl,settings.pcPluginToken).ok)
            android.util.Log.i("PeerTest",office.route.value)
            office.call("/unpair")
            assertTrue(runCatching {client.fetchCapabilities(settings.pcPluginUrl,settings.pcPluginToken)}.isFailure)
        } finally {
            prefs.edit().clear().apply()
            office.disconnect(settings.pcPluginToken,true)
        }
    }
}
