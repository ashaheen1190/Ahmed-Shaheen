package com.example.tvremote

import android.content.SharedPreferences
import android.net.Uri
import android.util.Base64
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.io.DataInputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/**
 * Talks to Samsung TVs over the local network. Tries, in order:
 *  1) WebSocket over TLS  (port 8002)  - 2016+ models
 *  2) WebSocket plain     (port 8001)  - 2015/2016 Tizen models
 *  3) Legacy TCP          (port 55000) - older models
 */
class TvClient(private val prefs: SharedPreferences) {

    private enum class Mode { NONE, WS, LEGACY }

    @Volatile private var mode = Mode.NONE
    @Volatile private var ws: WebSocket? = null
    @Volatile private var sock: Socket? = null

    private val deviceName = "AndroidRemote"
    private val modelName = "UA40J5200"

    // The TV uses a self-signed certificate on 8002, so we accept it.
    // This client is only ever used to talk to a device on your own LAN.
    private val http: OkHttpClient by lazy {
        val trustAll = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
        }
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(null, arrayOf(trustAll), SecureRandom())
        OkHttpClient.Builder()
            .sslSocketFactory(ctx.socketFactory, trustAll)
            .hostnameVerifier { _, _ -> true }
            .connectTimeout(5, TimeUnit.SECONDS)
            .pingInterval(15, TimeUnit.SECONDS)
            .build()
    }

    fun close() {
        mode = Mode.NONE
        try { ws?.cancel() } catch (_: Exception) {}
        try { sock?.close() } catch (_: Exception) {}
        ws = null
        sock = null
    }

    private fun portOpen(ip: String, port: Int): Boolean = try {
        Socket().use { it.connect(InetSocketAddress(ip, port), 1500) }
        true
    } catch (e: Exception) {
        false
    }

    fun connect(ip: String, say: (String) -> Unit): Boolean {
        close()
        if (ip.isBlank()) {
            say("اكتب عنوان IP الخاص بالتلفزيون")
            return false
        }
        say("جاري البحث عن التلفزيون...")
        val ok = when {
            portOpen(ip, 8002) && connectWs(ip, true, say) -> true
            portOpen(ip, 8001) && connectWs(ip, false, say) -> true
            portOpen(ip, 55000) && connectLegacy(ip, say) -> true
            else -> false
        }
        say(
            if (ok) "متصل ✅"
            else "فشل الاتصال. تأكد أن التلفزيون شغال وعلى نفس شبكة الواي فاي، وأن الـ IP صحيح"
        )
        return ok
    }

    // ---------- WebSocket (2015/2016+ models) ----------

    private fun connectWs(ip: String, secure: Boolean, say: (String) -> Unit): Boolean {
        val name = Uri.encode(Base64.encodeToString(deviceName.toByteArray(), Base64.NO_WRAP))
        val token = prefs.getString("token_$ip", null)
        val url = if (secure) {
            "wss://$ip:8002/api/v2/channels/samsung.remote.control?name=$name" +
                (if (token != null) "&token=$token" else "")
        } else {
            "ws://$ip:8001/api/v2/channels/samsung.remote.control?name=$name"
        }

        say("لو ظهرت رسالة على شاشة التلفزيون اختار Allow / سماح")
        val latch = CountDownLatch(1)
        val connected = AtomicBoolean(false)

        val socket = http.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    val json = JSONObject(text)
                    when (json.optString("event").lowercase()) {
                        "ms.channel.connect" -> {
                            val t = json.optJSONObject("data")?.optString("token").orEmpty()
                            if (t.isNotEmpty()) prefs.edit().putString("token_$ip", t).apply()
                            connected.set(true)
                            latch.countDown()
                        }
                        "ms.channel.timeout", "ms.error" -> latch.countDown()
                    }
                } catch (_: Exception) {
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (ws === webSocket) mode = Mode.NONE
                latch.countDown()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (ws === webSocket) mode = Mode.NONE
                latch.countDown()
            }
        })

        latch.await(25, TimeUnit.SECONDS)
        return if (connected.get()) {
            ws = socket
            mode = Mode.WS
            true
        } else {
            socket.cancel()
            false
        }
    }

    private fun wsJson(key: String): String = JSONObject()
        .put("method", "ms.remote.control")
        .put(
            "params", JSONObject()
                .put("Cmd", "Click")
                .put("DataOfCmd", key)
                .put("Option", "false")
                .put("TypeOfRemote", "SendRemoteKey")
        ).toString()

    // ---------- Legacy protocol (port 55000) ----------

    private fun ser(data: ByteArray, b64: Boolean): ByteArray {
        val d = if (b64) Base64.encode(data, Base64.NO_WRAP) else data
        return byteArrayOf((d.size and 0xFF).toByte(), ((d.size shr 8) and 0xFF).toByte()) + d
    }

    private fun ser(s: String, b64: Boolean): ByteArray = ser(s.toByteArray(Charsets.UTF_8), b64)

    private fun readPacket(inp: DataInputStream): ByteArray {
        inp.readUnsignedByte()
        val l1 = inp.readUnsignedByte() or (inp.readUnsignedByte() shl 8)
        inp.readFully(ByteArray(l1))
        val l2 = inp.readUnsignedByte() or (inp.readUnsignedByte() shl 8)
        val payload = ByteArray(l2)
        inp.readFully(payload)
        return payload
    }

    private fun connectLegacy(ip: String, say: (String) -> Unit): Boolean {
        return try {
            say("لو ظهرت رسالة على شاشة التلفزيون اختار Allow / سماح")
            val s = Socket()
            s.connect(InetSocketAddress(ip, 55000), 5000)
            s.soTimeout = 30000
            val myIp = s.localAddress.hostAddress ?: "127.0.0.1"

            val payload = byteArrayOf(0x64, 0x00) +
                ser(myIp, true) + ser("00-AB-11-11-18-11", true) + ser(deviceName, true)
            val packet = byteArrayOf(0x00) + ser("iphone..iapp.samsung", false) + ser(payload, false)
            s.getOutputStream().apply { write(packet); flush() }

            val inp = DataInputStream(s.getInputStream())
            var allowed = false
            for (i in 0 until 6) {
                val p = readPacket(inp)
                if (p.size >= 4 && p[0] == 0x64.toByte()) {
                    allowed = p[2] == 1.toByte()
                    break
                }
                if (p.isNotEmpty() && p[0] == 0x65.toByte()) break // timeout
            }
            if (allowed) {
                s.soTimeout = 0
                sock = s
                mode = Mode.LEGACY
                true
            } else {
                s.close()
                false
            }
        } catch (e: Exception) {
            false
        }
    }

    private fun legacyKey(key: String): ByteArray {
        val payload = byteArrayOf(0x00, 0x00, 0x00) + ser(key, true)
        return byteArrayOf(0x00) + ser("iphone.$modelName.iapp.samsung", false) + ser(payload, false)
    }

    // ---------- Sending keys ----------

    fun send(key: String, say: (String) -> Unit) {
        val ok = try {
            when (mode) {
                Mode.WS -> ws?.send(wsJson(key)) == true
                Mode.LEGACY -> {
                    val out = sock!!.getOutputStream()
                    out.write(legacyKey(key))
                    out.flush()
                    true
                }
                Mode.NONE -> false
            }
        } catch (e: Exception) {
            false
        }
        if (!ok) {
            mode = Mode.NONE
            say("مفيش اتصال. اضغط زرار \"اتصال\"")
        }
    }
}
