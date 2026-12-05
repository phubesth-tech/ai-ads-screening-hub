package com.cockpit.remote

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread

class LgWebOsClient(
    private val onStatusChange: (connected: Boolean, status: String, clientKey: String) -> Unit,
    private val onDiscovered: (tvListJson: String) -> Unit
) {
    private val cmdSeq = AtomicInteger(1)
    private var mainWs: WebSocket? = null
    private var pointerWs: WebSocket? = null
    @Volatile private var connected = false
    private var savedKey = ""

    private val client: OkHttpClient by lazy {
        val trustAll = arrayOf<TrustManager>(object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
        })
        val sslContext = SSLContext.getInstance("TLS").apply {
            init(null, trustAll, SecureRandom())
        }
        OkHttpClient.Builder()
            .sslSocketFactory(sslContext.socketFactory, trustAll[0] as X509TrustManager)
            .hostnameVerifier { _, _ -> true }
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(18, TimeUnit.SECONDS)
            .build()
    }

    fun isConnected(): Boolean = connected

    fun disconnect() {
        connected = false
        try { pointerWs?.close(1000, "bye") } catch (_: Exception) {}
        try { mainWs?.close(1000, "bye") } catch (_: Exception) {}
        pointerWs = null
        mainWs = null
    }

    fun connect(ip: String, useSsl: Boolean, existingKey: String) {
        disconnect()
        val cleanIp = ip.trim()
        if (cleanIp.isEmpty()) {
            onStatusChange(false, "กรุณาระบุ IP ทีวี LG", "")
            return
        }
        savedKey = existingKey.trim()
        val url = if (useSsl) "wss://$cleanIp:3001" else "ws://$cleanIp:3000"
        onStatusChange(false, "กำลังเชื่อม $url ...", savedKey)

        val req = Request.Builder().url(url).build()
        mainWs = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val manifest = JSONObject().apply {
                    put("manifestVersion", 1)
                    put("permissions", JSONArray(listOf(
                        "LAUNCH", "LAUNCH_WEBAPP", "CONTROL_AUDIO", "CONTROL_POWER",
                        "CONTROL_INPUT_TV", "CONTROL_INPUT_MEDIA_PLAYBACK",
                        "CONTROL_MOUSE_AND_KEYBOARD", "WRITE_NOTIFICATION_TOAST",
                        "CONTROL_INPUT_TEXT", "READ_INSTALLED_APPS"
                    )))
                }
                val payload = JSONObject().apply {
                    put("forcePairing", false)
                    put("pairingType", "PROMPT")
                    put("manifest", manifest)
                    if (savedKey.isNotEmpty()) put("client-key", savedKey)
                }
                val reg = JSONObject().apply {
                    put("id", "reg_0")
                    put("type", "register")
                    put("payload", payload)
                }
                webSocket.send(reg.toString())
                onStatusChange(false, "ส่งคำขอแล้ว กรุณากด ยอมรับ บนหน้าจอทีวี LG", savedKey)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    val msg = JSONObject(text)
                    val type = msg.optString("type")
                    val id = msg.optString("id")
                    val payload = msg.optJSONObject("payload")

                    if (type == "registered" && payload != null) {
                        val key = payload.optString("client-key", savedKey)
                        savedKey = key
                        connected = true
                        onStatusChange(true, "เชื่อมต่อทีวี LG สำเร็จ!", key)
                        // ขอ Pointer Input Socket สำหรับปุ่มลูกศร/OK/Back/Home
                        sendCommand("ssap://com.webos.service.networkinput/getPointerInputSocket", "{}", "ptr_req")
                    } else if (id == "ptr_req" && payload != null) {
                        val sockPath = payload.optString("socketPath")
                        if (sockPath.isNotEmpty()) connectPointerSocket(sockPath)
                    }
                } catch (_: Exception) {}
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                connected = false
                onStatusChange(false, "เชื่อมต่อไม่สำเร็จ (${t.message ?: "เช็ก IP/พอร์ต"})", savedKey)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                connected = false
                onStatusChange(false, "ตัดการเชื่อมต่อทีวี LG แล้ว", savedKey)
            }
        })
    }

    private fun connectPointerSocket(socketPath: String) {
        try { pointerWs?.close(1000, "reopen") } catch (_: Exception) {}
        val req = Request.Builder().url(socketPath).build()
        pointerWs = client.newWebSocket(req, object : WebSocketListener() {})
    }

    fun sendCommand(uri: String, payloadJson: String = "{}", customId: String? = null): Boolean {
        val ws = mainWs ?: return false
        return try {
            val obj = JSONObject().apply {
                put("id", customId ?: "c_${cmdSeq.getAndIncrement()}")
                put("type", "request")
                put("uri", uri)
                put("payload", JSONObject(if (payloadJson.isBlank()) "{}" else payloadJson))
            }
            ws.send(obj.toString())
        } catch (_: Exception) {
            false
        }
    }

    fun sendButton(buttonName: String): Boolean {
        val pws = pointerWs ?: return false
        return pws.send("type:button\nname:${buttonName.uppercase()}\n\n")
    }

    fun insertText(text: String, replace: Boolean): Boolean {
        val payload = JSONObject().apply {
            put("text", text)
            put("replace", if (replace) 1 else 0)
        }
        return sendCommand("ssap://com.webos.service.ime/insertText", payload.toString())
    }

    fun clearAndInsertText(text: String, hitEnter: Boolean): Boolean {
        if (!isConnected()) return false
        thread(start = true) {
            try {
                deleteChars(50)
                Thread.sleep(150)
                insertText(text, true)
                if (hitEnter) {
                    Thread.sleep(240)
                    sendEnter()
                }
            } catch (_: Exception) {}
        }
        return true
    }

    fun sendEnter(): Boolean = sendCommand("ssap://com.webos.service.ime/sendEnterKey", "{}")

    fun deleteChars(count: Int): Boolean {
        val payload = JSONObject().apply { put("count", count.coerceAtLeast(1)) }
        return sendCommand("ssap://com.webos.service.ime/deleteCharacters", payload.toString())
    }

    fun launchYouTubeSearch(query: String): Boolean {
        if (!isConnected()) return false
        val clean = query.trim()
        val encoded = URLEncoder.encode(clean, "UTF-8")
        if (clean.isEmpty()) {
            val payload = JSONObject().apply { put("id", "youtube.leanback.v4") }
            return sendCommand("ssap://system.launcher/launch", payload.toString())
        }
        thread(start = true) {
            try {
                val closePayload = JSONObject().apply { put("id", "youtube.leanback.v4") }
                sendCommand("ssap://system.launcher/close", closePayload.toString())
                Thread.sleep(480)
                val params = JSONObject().apply {
                    put("contentTarget", "q=$encoded")
                    put("query", clean)
                }
                val launchPayload = JSONObject().apply {
                    put("id", "youtube.leanback.v4")
                    put("params", params)
                }
                sendCommand("ssap://system.launcher/launch", launchPayload.toString())
            } catch (_: Exception) {}
        }
        return true
    }

    fun discoverTvs() {
        thread(start = true) {
            val found = LinkedHashMap<String, String>()
            var socket: DatagramSocket? = null
            try {
                socket = DatagramSocket().apply { soTimeout = 2500 }
                val msg = (
                    "M-SEARCH * HTTP/1.1\r\n" +
                    "HOST: 239.255.255.250:1900\r\n" +
                    "MAN: \"ssdp:discover\"\r\n" +
                    "MX: 2\r\n" +
                    "ST: urn:lge-com:service:webos-second-screen:1\r\n\r\n"
                ).toByteArray()
                val packet = DatagramPacket(msg, msg.size, InetAddress.getByName("239.255.255.250"), 1900)
                socket.send(packet)

                val buf = ByteArray(2048)
                val endAt = System.currentTimeMillis() + 2600
                while (System.currentTimeMillis() < endAt) {
                    try {
                        val resp = DatagramPacket(buf, buf.size)
                        socket.receive(resp)
                        val body = String(resp.data, 0, resp.length)
                        val ip = resp.address.hostAddress ?: continue
                        val label = if (body.contains("LG", true) || body.contains("webOS", true)) {
                            "LG Smart TV ($ip)"
                        } else {
                            "Smart TV ($ip)"
                        }
                        found[ip] = label
                    } catch (_: SocketTimeoutException) {
                        break
                    }
                }
            } catch (_: Exception) {
            } finally {
                try { socket?.close() } catch (_: Exception) {}
            }

            val arr = JSONArray()
            for ((ip, name) in found) {
                arr.put(JSONObject().apply {
                    put("ip", ip)
                    put("name", name)
                })
            }
            onDiscovered(arr.toString())
        }
    }
}
