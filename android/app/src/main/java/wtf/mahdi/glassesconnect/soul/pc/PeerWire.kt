package wtf.mahdi.glassesconnect.soul.pc

import computer.iroh.*
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.IOException

/** Identity is pinned by the endpoint ticket, not by the last known IP address. */
internal class PeerWire(val mode: String, val ticket: String, private val key: ByteArray) {
    private var endpoint: Endpoint? = null
    private var connection: Connection? = null
    @Volatile var route = ""
        private set

    @Synchronized fun stop() {
        connection?.close(0L, byteArrayOf())
        endpoint?.let { runBlocking { withTimeoutOrNull(2500) { it.shutdown() } } }
        connection = null
        endpoint = null
        route = ""
    }

    @Synchronized fun exchange(path: String, data: JSONObject): JSONObject = runBlocking {
        val lan = mode == "lan"
        try {
            withTimeout(if (path == "/pair") 32000L else 45000L) {
                val addr = EndpointTicket.fromString(ticket).endpointAddr()
                require(mode == "p2p" || (lan && addr.relayUrl()==null &&
                    addr.directAddresses().all { s ->
                        val host = s.substringBeforeLast(':').trim('[',']')
                        host.matches(Regex("[0-9.:a-fA-F]+")) &&
                            java.net.InetAddress.getByName(host).let { it.isSiteLocalAddress || it.isLoopbackAddress }
                    }))
                val ep = endpoint ?: Endpoint.bind(EndpointOptions(
                    preset = if (lan) presetMinimal() else presetN0(),
                    relayMode = if (lan) RelayMode.disabled() else RelayMode.defaultMode(),
                    secretKey = key
                )).also { endpoint = it }
                val conn = connection?.takeIf { it.closeReason() == null } ?: withTimeout(if(lan) 6500L else 20000L) {
                    ep.connect(addr, "glasssoul/2".toByteArray())
                }.also { connection = it }
                val stream = conn.openBi()
                val send = stream.send()
                send.writeAll(JSONObject().put("path",path).put("data",data).toString().toByteArray())
                send.finish()
                val response = JSONObject(stream.recv().readToEnd(16777216u).decodeToString())
                val selected = conn.paths().firstOrNull { it.isSelected }
                route = when {
                    lan -> "局域网直连"
                    selected?.isRelay == true -> "P2P · 加密中继"
                    selected?.isIp != true -> "P2P · 已加密"
                    else -> "P2P · 直连"
                }
                response
            }
        } catch (e: Exception) {
            connection?.runCatching { close(0L,byteArrayOf()) }
            connection = null
            route = ""
            throw IOException(if(lan) "局域网不可达，请检查同一 Wi-Fi、电脑地址及防火墙"
                else "P2P 未连通，请检查电脑在线状态和网络，或刷新配对码",e)
        }
    }
}
