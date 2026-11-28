package com.example.lgwatchremote

import android.app.Activity
import android.os.Bundle
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.widget.*
import android.text.InputType
import okhttp3.*
import okio.ByteString
import org.json.JSONObject
import org.json.JSONArray
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.*

class MainActivity : Activity() {
    private val prefs by lazy { getSharedPreferences("tv", MODE_PRIVATE) }
    private val client by lazy { OkHttpClient.Builder().sslSocketFactory(trustAllSocketFactory(), trustAllManager())
        .hostnameVerifier { _, _ -> true }.build() }
    private var ssap: WebSocket? = null
    private var pointer: WebSocket? = null
    private var pendingPointerUrl: String? = null
    private lateinit var status: TextView
    private lateinit var ip: EditText
    private lateinit var mac: EditText
    private lateinit var root: LinearLayout
    private var requestId = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showSetup()
    }

    private fun base(): LinearLayout {
        val l = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(12, 12, 12, 12)
            setBackgroundColor(Color.BLACK)
        }
        return l
    }

    private fun text(s: String, size: Float = 14f) = TextView(this).apply {
        text = s; textSize = size; setTextColor(Color.WHITE); gravity = Gravity.CENTER
        setPadding(3, 5, 3, 5)
    }

    private fun button(s: String, action: () -> Unit): Button = Button(this).apply {
        text = s; textSize = 12f; setOnClickListener { action() }
    }

    private fun field(hint: String, value: String, type: Int = InputType.TYPE_CLASS_TEXT) =
        EditText(this).apply {
            this.hint = hint; setText(value); inputType = type; textSize = 13f
            setSingleLine(true); setTextColor(Color.WHITE); setHintTextColor(0xffaaaaaa.toInt())
        }

    private fun showSetup() {
        root = base()
        root.addView(text("LG C3 WATCH REMOTE", 17f))
        ip = field("TV IP address", prefs.getString("ip", "") ?: "")
        mac = field("TV MAC address (AA:BB:CC:DD:EE:FF)", prefs.getString("mac", "") ?: "")
        root.addView(ip); root.addView(mac)
        root.addView(button("SAVE & CONNECT") {
            prefs.edit().putString("ip", ip.text.toString().trim())
                .putString("mac", mac.text.toString().trim()).apply()
            connect()
        })
        root.addView(button("FORGET PAIRING") { prefs.edit().remove("key").apply(); setStatus("Pairing key cleared") })
        status = text("Enter the TV's IP and MAC address.")
        root.addView(status)
        setContentView(root)
    }

    private fun setStatus(s: String) {
        runOnUiThread { if (::status.isInitialized) status.text = s }
    }

    private fun connect() {
        val host = prefs.getString("ip", "") ?: ""
        if (host.isBlank()) { setStatus("Enter the TV IP first"); return }
        setStatus("Connecting to $host…")
        val request = Request.Builder().url("wss://$host:3001").build()
        ssap?.close(1000, "reconnect")
        ssap = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val msg = JSONObject().put("type", "register").put("id", "register_0")
                    .put("payload", JSONObject()
                        .put(" pairingType", "PROMPT")
                        .put("manifest", manifest()))
                // Correct key spelling for webOS registration payload.
                msg.getJSONObject("payload").remove(" pairingType")
                msg.getJSONObject("payload").put("pairingType", "PROMPT")
                val saved = prefs.getString("key", null)
                if (saved != null) msg.getJSONObject("payload").put("client-key", saved)
                webSocket.send(msg.toString())
                setStatus(if (saved == null) "Approve the connection on your TV…" else "Authenticating…")
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    val obj = JSONObject(text)
                    when (obj.optString("type")) {
                        "registered" -> {
                            val key = obj.optJSONObject("payload")?.optString("client-key")
                            if (!key.isNullOrBlank() && key != "null") prefs.edit().putString("key", key).apply()
                            requestPointer(webSocket)
                            runOnUiThread { showRemote("Connected") }
                        }
                        "response" -> {
                            val payload = obj.optJSONObject("payload")
                            val url = payload?.optString("socketPath")
                            if (!url.isNullOrBlank() && url != "null") {
                                pendingPointerUrl = if (url.startsWith("ws")) url else "wss://${prefs.getString("ip","")}:3001$url"
                                openPointer()
                            }
                        }
                        "error" -> setStatus("TV error: ${obj.optString("error")}")
                    }
                } catch (_: Exception) { setStatus("Received an unreadable TV response") }
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                setStatus("Connection failed: ${t.message ?: "TV unavailable"}")
            }
        })
    }

    private fun manifest(): JSONObject {
        val perms = JSONArray().put("CONTROL_AUDIO").put("CONTROL_POWER")
            .put("CONTROL_INPUT_TEXT").put("CONTROL_MOUSE_AND_KEYBOARD")
            .put("READ_INSTALLED_APPS").put("LAUNCH").put("READ_CURRENT_CHANNEL")
            .put("READ_TV_CURRENT_TIME").put("READ_NETWORK_STATE")
        return JSONObject().put("manifestVersion", 1).put("appVersion", "1.0")
            .put("signed", JSONObject().put("created", "20240101").put("appId", "com.example.lgwatchremote")
                .put("vendorId", "com.example").put("localizedAppNames", JSONObject().put("", "LG Watch Remote"))
                .put("localizedVendorNames", JSONObject().put("", "Independent"))
                .put("permissions", perms).put("serial", "0000000000000"))
    }

    private fun requestPointer(ws: WebSocket) {
        val id = "pointer_${++requestId}"
        ws.send(JSONObject().put("type", "request").put("id", id)
            .put("uri", "ssap:// com.webos.service.networkinput/getPointerInputSocket".replace(" ", "")).toString())
    }

    private fun openPointer() {
        val url = pendingPointerUrl ?: return
        pointer?.close(1000, "reconnect")
        pointer = client.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { setStatus("Connected to LG C3") }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                setStatus("Remote navigation channel failed: ${t.message}")
            }
        })
    }

    private fun showRemote(message: String) {
        runOnUiThread {
            root = base()
            root.addView(text("LG C3", 18f))
            status = text(message, 11f); root.addView(status)
            val grid = GridLayout(this).apply { columnCount = 3; rowCount = 3 }
            fun add(label: String, action: () -> Unit) {
                val b = button(label, action)
                grid.addView(b, GridLayout.LayoutParams().apply {
                    width = 0; height = 58; columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                })
            }
            add("HOME") { key("HOME") }
            add("▲") { key("UP") }
            add("BACK") { key("BACK") }
            add("◀") { key("LEFT") }
            add("OK") { key("ENTER") }
            add("▶") { key("RIGHT") }
            add("VOL −") { command("ssap://audio/volumeDown") }
            add("▼") { key("DOWN") }
            add("VOL +") { command("ssap://audio/volumeUp") }
            root.addView(grid)
            root.addView(button("MUTE") { command("ssap://audio/setMute", JSONObject().put("mute", true)) })
            root.addView(button("PLAY / PAUSE") { key("PLAY") })
            root.addView(button("POWER OFF") { command("ssap://system/turnOff") })
            root.addView(button("POWER ON  •  WAKE TV") { wakeTv() })
            root.addView(button("SETTINGS") { showSetup() })
            setContentView(root)
        }
    }

    private fun key(name: String) {
        val ws = pointer
        if (ws == null) { setStatus("Navigation channel not ready"); return }
        ws.send("type:button\nname:$name\n\n")
    }

    private fun command(uri: String, payload: JSONObject = JSONObject()) {
        ssap?.send(JSONObject().put("type", "request").put("id", "cmd_${++requestId}")
            .put("uri", uri).put("payload", payload).toString())
    }

    private fun wakeTv() {
        val macText = prefs.getString("mac", "") ?: ""
        val bytes = macText.split(":", "-").mapNotNull { it.toIntOrNull(16) }
        if (bytes.size != 6) { setStatus("Enter a valid TV MAC address in Settings"); return }
        try {
            val packet = ByteArray(102)
            for (i in 0..5) packet[i] = 0xff.toByte()
            for (i in 0 until 16) for (j in 0..5) packet[6 + i * 6 + j] = bytes[j].toByte()
            Thread {
                try {
                    DatagramSocket().use { socket ->
                        socket.broadcast = true
                        repeat(5) {
                            socket.send(DatagramPacket(packet, packet.size, InetAddress.getByName("255.255.255.255"), 9))
                            Thread.sleep(350)
                        }
                    }
                    setStatus("Wake packet sent. Waiting for TV…")
                    Thread.sleep(7000)
                    connect()
                } catch (e: Exception) { setStatus("Wake-up failed: ${e.message}") }
            }.start()
        } catch (e: Exception) { setStatus("Invalid MAC address") }
    }

    private fun trustAllManager(): X509TrustManager = object : X509TrustManager {
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
    }

    private fun trustAllSocketFactory(): SSLSocketFactory {
        val tm = trustAllManager()
        return SSLContext.getInstance("TLS").apply { init(null, arrayOf(tm), SecureRandom()) }.socketFactory
    }

    override fun onDestroy() {
        ssap?.close(1000, "app closed")
        pointer?.close(1000, "app closed")
        super.onDestroy()
    }
}
