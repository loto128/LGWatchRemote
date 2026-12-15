package com.example.lgwatchremote

import android.app.Activity
import android.animation.ValueAnimator
import android.app.AlertDialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.net.wifi.WifiManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Bundle
import android.os.Build
import android.window.OnBackInvokedCallback
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import okhttp3.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.*

private data class TvProfile(
    var name: String,
    var ip: String = "",
    var mac: String = "",
    var key: String = ""
)
private data class FoundTv(val ip: String, val name: String, val mac: String = "")

class MainActivity : Activity() {
    private val prefs by lazy { getSharedPreferences("lg_remote", MODE_PRIVATE) }
    private val profiles = mutableListOf<TvProfile>()
    private val tvPowerStates = mutableListOf(false, false)
    private var activeIndex = -1
    private var currentScreen = "home"
    private var currentVolume = 0
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var wifiNetwork: Network? = null
    private var wifiNetworkCallback: ConnectivityManager.NetworkCallback? = null
    private var wifiRequestManager: ConnectivityManager? = null
    private var volumeQueryRunnable: Runnable? = null
    private var muted = false
    private var ssap: WebSocket? = null
    private var pointer: WebSocket? = null
    private var pendingPointerUrl: String? = null
    private var requestId = 0
    private var statusView: TextView? = null
    private var backCallback: OnBackInvokedCallback? = null
    private var volumeArc: VolumeArcView? = null
    private lateinit var root: LinearLayout
    private val client: OkHttpClient by lazy {
        val trustManager = object : X509TrustManager {
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                if (chain.isEmpty()) throw CertificateException("TV did not provide a certificate")
            }
        }
        val socketFactory = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf(trustManager), null)
        }.socketFactory
        OkHttpClient.Builder().sslSocketFactory(socketFactory, trustManager)
            .hostnameVerifier { host, session ->
                try {
                    val cert = session.peerCertificates.firstOrNull() as? X509Certificate ?: return@hostnameVerifier false
                    val digest = MessageDigest.getInstance("SHA-256").digest(cert.encoded)
                        .joinToString("") { "%02x".format(it) }
                    val key = "cert_" + host
                    val saved = prefs.getString(key, null)
                    if (saved == null) {
                        prefs.edit().putString(key, digest).apply()
                        true
                    } else saved == digest
                } catch (_: Exception) { false }
            }.build()
    }

    override fun onStart() {
        super.onStart()
        requestWatchWifi()
    }

    private fun requestWatchWifi() {
        if (wifiNetworkCallback != null) return
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        wifiRequestManager = cm
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                wifiNetwork = network
                // Keep local TV traffic on the watch's Wi-Fi LAN rather than a
                // phone-proxied, cellular, or otherwise battery-selected route.
                cm.bindProcessToNetwork(network)
                setStatus("Wi-Fi connected. Ready to reach your TVs.")
            }
            override fun onLost(network: Network) {
                if (wifiNetwork == network) {
                    wifiNetwork = null
                    cm.bindProcessToNetwork(null)
                    setStatus("Wi-Fi connection lost. Reconnecting…")
                }
            }
            override fun onUnavailable() {
                wifiNetworkCallback = null
                setStatus("Wi-Fi is unavailable. Check the watch's saved Wi-Fi network, then try again.")
            }
        }
        wifiNetworkCallback = callback
        try {
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            cm.requestNetwork(request, callback, 20000)
        } catch (e: Exception) {
            wifiNetworkCallback = null
            setStatus("Could not request watch Wi-Fi: " + (e.message ?: "network error"))
        }
    }

    override fun onStop() {
        val cm = wifiRequestManager
        val callback = wifiNetworkCallback
        if (cm != null && callback != null) {
            try { cm.unregisterNetworkCallback(callback) } catch (_: Exception) {}
        }
        if (cm != null && wifiNetwork != null) {
            try { cm.bindProcessToNetwork(null) } catch (_: Exception) {}
        }
        wifiNetwork = null
        wifiNetworkCallback = null
        wifiRequestManager = null
        super.onStop()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        loadProfiles()
        if (Build.VERSION.SDK_INT >= 33) {
            backCallback = OnBackInvokedCallback { navigateBack() }
            onBackInvokedDispatcher.registerOnBackInvokedCallback(0, backCallback!!)
        }
        showHome()
    }

    private fun navigateBack() {
        when (currentScreen) {
            "volume" -> showRemote("Connected to " + profiles[activeIndex].name)
            "remote" -> {
                ssap?.close(1000, "back to TV list")
                pointer?.close(1000, "back to TV list")
                showHome()
            }
            "settings", "discovery", "connecting" -> {
                ssap?.close(1000, "back")
                pointer?.close(1000, "back")
                showHome()
            }
            else -> finish()
        }
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (Build.VERSION.SDK_INT < 33) navigateBack() else super.onBackPressed()
    }

    private fun loadProfiles() {
        profiles.clear()
        val raw = prefs.getString("profiles", null)
        if (raw != null) {
            try {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    profiles.add(TvProfile(o.optString("name"), o.optString("ip"),
                        o.optString("mac"), o.optString("key")))
                }
            } catch (_: Exception) { profiles.clear() }
        }
        if (profiles.isEmpty()) {
            profiles.add(TvProfile("Back House C3"))
            profiles.add(TvProfile("Front House C3"))
            saveProfiles()
        }
        while (profiles.size < 2) profiles.add(TvProfile(if (profiles.size == 0) "Back House C3" else "Front House C3"))
        // Keep pairing keys in their own preference entries as well as in the
        // profile JSON. This protects them if profile metadata is rewritten.
        profiles.forEachIndexed { i, profile ->
            profile.key = prefs.getString("tv_key_" + i, profile.key).orEmpty()
        }
        // These user-confirmed Wi-Fi MACs are the permanent identities of the TVs.
        // Never let discovery or an IP edit silently change which TV belongs to a slot.
        profiles[0].mac = "04:70:56:5B:65:32"
        profiles[1].mac = "34:19:4D:3D:01:08"
        saveProfiles()
    }

    private fun saveProfiles() {
        val arr = JSONArray()
        profiles.forEach { p ->
            arr.put(JSONObject().put("name", p.name).put("ip", p.ip).put("mac", p.mac).put("key", p.key))
        }
        // Pairing keys are duplicated in dedicated slots and committed synchronously
        // as soon as the TV issues them. Ordinary profile edits cannot drop a key.
        val editor = prefs.edit().putString("profiles", arr.toString())
        profiles.forEachIndexed { i, profile -> editor.putString("tv_key_" + i, profile.key) }
        editor.commit()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density + 0.5f).toInt()
    private fun text(s: String, size: Float = 14f, bold: Boolean = false): TextView =
        TextView(this).apply {
            text = s; textSize = size; setTextColor(0xfff5f5f5.toInt())
            gravity = Gravity.CENTER; if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(dp(5), dp(5), dp(5), dp(5))
        }

    private fun button(s: String, action: () -> Unit): TextView = button(s, action, 46)

    private fun button(s: String, action: () -> Unit, height: Int): TextView =
        TextView(this).apply {
            text = s; textSize = 14f; setTextColor(0xffffffff.toInt())
            gravity = Gravity.CENTER; setPadding(dp(5), dp(7), dp(5), dp(7))
            minHeight = dp(height); isClickable = true; isFocusable = true
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(0xff252a32.toInt()); cornerRadius = dp(22).toFloat()
                setStroke(dp(1), 0xff454d59.toInt())
            }
            setOnClickListener { flashPress(this, 0xff252a32.toInt()); action() }
        }

    private fun flashPress(view: View, baseColor: Int) {
        val shape = view.background as? android.graphics.drawable.GradientDrawable ?: return
        ValueAnimator.ofArgb(baseColor, 0xff626b78.toInt(), baseColor).apply {
            duration = 240
            addUpdateListener { shape.setColor(it.animatedValue as Int) }
            start()
        }
    }

    private fun powerButton(action: () -> Unit, size: Int = 44, isOn: Boolean = false, markOffOnClick: Boolean = false): View {
        return object : View(this) {
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = if (isOn) 0xff35d07f.toInt() else 0xffff4b55.toInt()
                style = Paint.Style.STROKE
                strokeWidth = dp(3).toFloat()
                strokeCap = Paint.Cap.ROUND
            }
            init {
                isClickable = true
                isFocusable = true
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(0xff252a32.toInt())
                    cornerRadius = dp(22).toFloat()
                    setStroke(dp(1), 0xff454d59.toInt())
                }
                contentDescription = "Power"
                setOnClickListener {
                    flashPress(this, 0xff252a32.toInt())
                    if (markOffOnClick) paint.color = 0xffff4b55.toInt()
                    action()
                    invalidate()
                }
            }
            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)
                val cx = width / 2f
                val cy = height / 2f + dp(2).toFloat()
                val r = dp(10).toFloat()
                canvas.drawArc(RectF(cx-r, cy-r, cx+r, cy+r),  fortyFive(), 270f, false, paint)
                canvas.drawLine(cx, cy-r-dp(4), cx, cy+dp(1), paint)
            }
            private fun fortyFive() = 315f
        }.apply {
            layoutParams = ViewGroup.LayoutParams(dp(size), dp(size))
        }
    }

    private fun makeRoot(): LinearLayout {
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            setBackgroundColor(0xff090b0f.toInt()); setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
            setPadding(0, dp(3), 0, dp(8))
        }
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
        }
        scroll.addView(root, ViewGroup.LayoutParams(-1, -2))
        outer.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        return outer
    }

    private fun addTitle(title: String, subtitle: String? = null) {
        root.addView(text(title, 18f, true), LinearLayout.LayoutParams(-1, -2))
        if (subtitle != null) root.addView(text(subtitle, 11f), LinearLayout.LayoutParams(-1, -2))
        space(5)
    }
    private fun space(h: Int) { root.addView(View(this), LinearLayout.LayoutParams(1, dp(h))) }
    private fun addButton(label: String, action: () -> Unit) = addButton(label, action, 46, 0f)

    private fun addButton(label: String, action: () -> Unit, height: Int) = addButton(label, action, height, 0f)

    private fun addButton(label: String, action: () -> Unit, height: Int, weight: Float) {
        val lp = LinearLayout.LayoutParams(if (weight > 0f) 0 else -1, dp(height))
        if (weight > 0f) lp.weight = weight
        lp.setMargins(dp(2), dp(3), dp(2), dp(3))
        root.addView(button(label, action, height), lp)
    }
    private fun addStatus(s: String) {
        statusView = text(s, 10f)
        root.addView(statusView, LinearLayout.LayoutParams(-1, -2))
    }
    private fun setStatus(s: String) { runOnUiThread { statusView?.text = s } }

    private fun showHome(refreshPower: Boolean = true) {
        currentScreen = "home"; statusView = null
        val view = makeRoot()
        addTitle("LG TV REMOTE", "Choose a television")
        profiles.forEachIndexed { index, p ->
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(5), dp(5), dp(5), dp(5))
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(0xff171b22.toInt()); cornerRadius = dp(18).toFloat()
                    setStroke(dp(1), 0xff343b46.toInt())
                }
            }
            val wake = powerButton({ wakeTv(index) }, 54, tvPowerStates.getOrElse(index) { false }).apply {
                contentDescription = "Wake " + p.name
            }
            card.addView(wake, LinearLayout.LayoutParams(dp(54), dp(54)).apply { setMargins(dp(2), dp(2), dp(5), dp(2)) })
            val details = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL
                isClickable = true; isFocusable = true
                setOnClickListener { if (p.ip.isBlank()) showDiscovery(index) else connectTo(index) }
            }
            details.addView(text(p.name, 14f, true), LinearLayout.LayoutParams(-1, -2))
            val state = if (p.ip.isBlank()) "Tap to find and pair" else "Tap to connect"
            details.addView(text(state, 10f), LinearLayout.LayoutParams(-1, -2))
            card.addView(details, LinearLayout.LayoutParams(0, dp(60), 1f))
            val lp = LinearLayout.LayoutParams(-1, -2); lp.setMargins(dp(2), dp(5), dp(2), dp(5))
            root.addView(card, lp)
        }
        addButton("FIND / PAIR A TV", { showDiscovery(if (profiles[0].ip.isBlank()) 0 else 1) }, 44)
        addButton("TV SETTINGS", { showTvSettings() }, 40)
        addStatus("First-time pairing asks you to approve the connection on the TV.")
        setContentView(view)
        if (refreshPower) refreshPowerStates()
    }

    private fun setTvPowerState(index: Int, isOn: Boolean) {
        while (tvPowerStates.size <= index) tvPowerStates.add(false)
        tvPowerStates[index] = isOn
    }

    private fun refreshPowerStates() {
        profiles.forEachIndexed { index, profile ->
            if (profile.ip.isBlank()) return@forEachIndexed
            Thread {
                // For paired TVs, require the TV-specific key rather than treating
                // an open TCP port as proof that the television is awake.
                val isOn = if (profile.key.isNotBlank()) {
                    // If DHCP changed the address, search for the same paired TV
                    // before deciding it is offline.
                    verifyTvKey(profile.ip, profile.key) || rediscoverProfileIp(index)
                } else {
                    try {
                        Socket().use { socket ->
                            socket.connect(InetSocketAddress(profile.ip, 3001), 900)
                            true
                        }
                    } catch (_: Exception) { false }
                }
                runOnUiThread {
                    val changed = tvPowerStates.getOrElse(index) { false } != isOn
                    setTvPowerState(index, isOn)
                    if (changed && currentScreen == "home") showHome(false)
                }
            }.start()
        }
    }

    private fun renameProfile(index: Int) {
        val input = EditText(this).apply { setText(profiles[index].name); selectAll() }
        AlertDialog.Builder(this).setTitle("Rename TV").setView(input)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save") { _, _ ->
                profiles[index].name = input.text.toString().trim().ifBlank { if (index == 0) "Back House C3" else "Front House C3" }
                saveProfiles(); showHome()
            }.show()
    }

    private fun showTvSettings() {
        currentScreen = "settings"
        val view = makeRoot()
        addTitle("TV SETTINGS", "Rename, edit network details")
        profiles.forEachIndexed { i, p ->
            addButton(p.name + " • RENAME") { renameProfile(i) }
            addButton(if (p.ip.isBlank()) "Set IP / MAC for " + p.name else p.ip + " • EDIT") { editNetwork(i) }
            if (p.ip.isNotBlank()) addButton("RE-PAIR " + p.name.uppercase()) {
                // Drop the old client key so the TV shows a fresh approval prompt
                // using the updated generic permissions manifest.
                p.key = ""
                saveProfiles()
                connectTo(i)
            }
            if (p.ip.isNotBlank()) addButton("FORGET " + p.name.uppercase()) {
                p.ip = ""; p.key = ""; saveProfiles(); showHome()
            }
        }
        addButton("BACK", { showHome() })
        setContentView(view)
    }

    private fun editNetwork(index: Int) {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(6), dp(18), dp(6)) }
        val ipField = EditText(this).apply {
            hint = "TV IP address (temporary)"
            setText(profiles[index].ip)
            inputType = InputType.TYPE_CLASS_TEXT
        }
        box.addView(text("Fixed TV identity: " + profiles[index].mac, 12f))
        box.addView(text("The app recognizes this TV using its saved webOS pairing key and refreshes its IP automatically. The fixed MAC is used for Wake-on-LAN.", 11f))
        box.addView(ipField)
        AlertDialog.Builder(this).setTitle(profiles[index].name).setView(box)
            .setNegativeButton("Cancel", null).setPositiveButton("Save") { _, _ ->
                profiles[index].ip = ipField.text.toString().trim()
                saveProfiles(); showHome()
            }.show()
    }

    private fun showDiscovery(slot: Int) {
        currentScreen = "discovery"; statusView = null
        val view = makeRoot()
        addTitle("FIND YOUR TV", "Searching for LG TVs on your Wi-Fi…")
        addStatus("Searching your local network")
        addButton("SCAN AGAIN", { showDiscovery(slot) }, 40)
        addButton("ENTER IP MANUALLY", {
            val input = EditText(this).apply { hint = "TV IP address"; inputType = InputType.TYPE_CLASS_TEXT }
            AlertDialog.Builder(this).setTitle("TV network address").setView(input)
                .setNegativeButton("Cancel", null).setPositiveButton("Continue") { _, _ ->
                    val ip = input.text.toString().trim()
                    if (ip.isNotBlank()) {
                        AlertDialog.Builder(this).setTitle("Use this TV?")
                            .setMessage("Assign " + ip + " to " + profiles[slot].name + "?")
                            .setNegativeButton("Cancel", null)
                            .setPositiveButton("Use TV") { _, _ -> assignAndConnect(slot, FoundTv(ip, "LG webOS TV")) }
                            .show()
                    }
                }.show()
        }, 40)
        addButton("BACK", { showHome() }, 40)
        setContentView(view)
        Thread {
            val found = discoverTvs()
            val savedKey = profiles.getOrNull(slot)?.key.orEmpty()
            // A previously paired TV proves its identity by accepting that profile's
            // webOS client key. Discovery never attempts to read an Android ARP MAC.
            val keyedMatch = if (savedKey.isNotBlank())
                found.firstOrNull { verifyTvKey(it.ip, savedKey) } else null
            runOnUiThread {
                if (currentScreen != "discovery") return@runOnUiThread
                if (keyedMatch != null) {
                    setStatus("Recognized " + profiles[slot].name + ". Connecting…")
                    assignAndConnect(slot, keyedMatch)
                    return@runOnUiThread
                }
                root.removeAllViews()
                addTitle("SELECT YOUR TV", if (found.isEmpty()) "No LG TVs found on this network" else "Choose the physical TV for this profile")
                found.forEach { tv ->
                    addButton(tv.name + "\n" + tv.ip, {
                        AlertDialog.Builder(this).setTitle("Use this TV?")
                            .setMessage("You selected " + tv.name + " at " + tv.ip + " for " +
                                profiles[slot].name + ". Confirm that this is the correct physical TV.")
                            .setNegativeButton("Cancel", null)
                            .setPositiveButton("Use this TV") { _, _ -> assignAndConnect(slot, tv) }
                            .show()
                    }, 58)
                }
                addStatus(if (savedKey.isNotBlank())
                    "No saved pairing key matched. Select the correct TV, or use RE-PAIR in TV Settings if its pairing was reset."
                    else "First-time setup: select the correct physical TV. Its pairing key will identify it automatically next time.")
                addButton("SCAN AGAIN", { showDiscovery(slot) }, 40)
                addButton("ENTER IP MANUALLY", {
                    val input = EditText(this).apply { hint = "TV IP address"; inputType = InputType.TYPE_CLASS_TEXT }
                    AlertDialog.Builder(this).setTitle("TV network address").setView(input)
                        .setNegativeButton("Cancel", null).setPositiveButton("Continue") { _, _ ->
                            val ip = input.text.toString().trim()
                            if (ip.isNotBlank()) {
                                AlertDialog.Builder(this).setTitle("Use this TV?")
                                    .setMessage("Assign " + ip + " to " + profiles[slot].name + "?")
                                    .setNegativeButton("Cancel", null)
                                    .setPositiveButton("Use TV") { _, _ -> assignAndConnect(slot, FoundTv(ip, "LG webOS TV")) }
                                    .show()
                            }
                        }.show()
                }, 40)
                addButton("BACK", { showHome() }, 40)
            }
        }.start()
    }

    private fun discoverTvs(): List<FoundTv> {
        val found = linkedMapOf<String, FoundTv>()
        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val lock = try { wifi.createMulticastLock("lg-ssdp").apply { setReferenceCounted(false); acquire() } } catch (_: Exception) { null }
        try {
            DatagramSocket().use { socket ->
                socket.soTimeout = 450
                socket.broadcast = true
                val query = ("M-SEARCH * HTTP/1.1\r\n" +
                    "HOST: 239.255.255.250:1900\r\n" +
                    "MAN: \"ssdp:discover\"\r\nMX: 2\r\n" +
                    "ST: urn:schemas-upnp-org:device:MediaRenderer:1\r\n\r\n").toByteArray()
                socket.send(DatagramPacket(query, query.size, InetAddress.getByName("239.255.255.250"), 1900))
                val end = System.currentTimeMillis() + 3500
                while (System.currentTimeMillis() < end) {
                    try {
                        val data = ByteArray(8192)
                        val packet = DatagramPacket(data, data.size)
                        socket.receive(packet)
                        val response = String(data, 0, packet.length)
                        val location = Regex("(?im)^LOCATION:\\s*(.+)$").find(response)?.groupValues?.get(1)?.trim() ?: continue
                        val ip = packet.address.hostAddress ?: continue
                        if (found.containsKey(ip)) continue
                        val name = readTvName(location) ?: "LG webOS TV"
                        found[ip] = FoundTv(ip, name)
                    } catch (_: java.net.SocketTimeoutException) {}
                }
            }
        } catch (_: Exception) {
        } finally { try { lock?.release() } catch (_: Exception) {} }
        return found.values.sortedBy { it.ip }
    }

    private fun readTvName(location: String): String? {
        return try {
            val c = URL(location).openConnection() as HttpURLConnection
            c.connectTimeout = 1200; c.readTimeout = 1200
            val xml = c.inputStream.bufferedReader().use { it.readText() }
            c.disconnect()
            Regex("(?is)<friendlyName>\\s*(.*?)\\s*</friendlyName>").find(xml)?.groupValues?.get(1)
                ?.replace("&amp;", "&")?.trim()
        } catch (_: Exception) { null }
    }

    private fun assignAndConnect(slot: Int, tv: FoundTv) {
        if (slot !in profiles.indices) return
        if (tv.ip.isBlank()) {
            setStatus("No IP address was found for this TV.")
            return
        }
        // The MAC is fixed in the profile and is never learned from discovery.
        // The selected IP is verified by the saved webOS key on subsequent connects.
        profiles[slot].ip = tv.ip
        saveProfiles()
        connectToResolved(slot)
    }

    // Verify that a candidate IP belongs to a previously paired TV by presenting
    // that profile's saved webOS client key. A different/new key is never accepted
    // as proof and is never written over the saved key.
    private fun verifyTvKey(ip: String, savedKey: String): Boolean {
        if (ip.isBlank() || savedKey.isBlank()) return false
        val finished = CountDownLatch(1)
        val matches = AtomicBoolean(false)
        val request = try { Request.Builder().url("wss://" + ip + ":3001").build() }
            catch (_: Exception) { return false }
        val probe = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val payload = JSONObject().put("pairingType", "PROMPT")
                    .put("manifest", manifest()).put("client-key", savedKey)
                webSocket.send(JSONObject().put("type", "register")
                    .put("id", "identity_probe").put("payload", payload).toString())
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    val obj = JSONObject(text)
                    when (obj.optString("type")) {
                        "registered" -> {
                            val returnedKey = obj.optJSONObject("payload")?.optString("client-key")
                            // A successful 'registered' acknowledgement proves the
                            // supplied key was accepted. Some firmware omits the key
                            // from the acknowledgement; only reject an explicit mismatch.
                            matches.set(returnedKey.isNullOrBlank() || returnedKey == savedKey)
                            finished.countDown()
                            webSocket.close(1000, "identity check complete")
                        }
                        "error" -> {
                            finished.countDown()
                            webSocket.close(1000, "identity check rejected")
                        }
                    }
                } catch (_: Exception) { finished.countDown() }
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                finished.countDown()
            }
        })
        val completed = try { finished.await(4500, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!completed) probe.cancel()
        return completed && matches.get()
    }

    // SSDP supplies candidate IP addresses. The saved webOS pairing key, not an
    // Android ARP/MAC lookup, identifies which candidate belongs to this profile.
    private fun rediscoverProfileIp(index: Int): Boolean {
        if (index !in profiles.indices) return false
        val profile = profiles[index]
        if (profile.key.isBlank()) return false
        val candidates = discoverTvs()
        val match = candidates.firstOrNull { verifyTvKey(it.ip, profile.key) } ?: return false
        if (profile.ip != match.ip) {
            profile.ip = match.ip
            saveProfiles()
        }
        return true
    }

    private fun connectTo(index: Int) {
        if (index !in profiles.indices) return
        val profile = profiles[index]
        activeIndex = index
        if (profile.key.isBlank()) {
            if (profile.ip.isBlank()) showDiscovery(index) else connectToResolved(index)
            return
        }
        currentScreen = "connecting"
        statusView = null
        val view = makeRoot()
        addTitle("FINDING TV", profile.name)
        addStatus("Verifying the saved pairing key…")
        addButton("CANCEL", { showHome() })
        setContentView(view)
        Thread {
            var found = !profile.ip.isBlank() && verifyTvKey(profile.ip, profile.key)
            if (!found) found = rediscoverProfileIp(index)
            runOnUiThread {
                if (currentScreen != "connecting" || activeIndex != -1 && activeIndex != index) return@runOnUiThread
                if (found) connectToResolved(index) else showDiscovery(index)
            }
        }.start()
    }

    private fun connectToResolved(index: Int) {
        activeIndex = index
        val tv = profiles[index]
        if (tv.ip.isBlank()) { showDiscovery(index); return }
        currentScreen = "connecting"
        statusView = null
        val view = makeRoot()
        addTitle("CONNECTING", tv.name)
        addStatus("Waiting for LG TV…")
        addButton("CANCEL", { ssap?.close(1000, "cancel"); showHome() })
        setContentView(view)
        val request = Request.Builder().url("wss://" + tv.ip + ":3001").build()
        ssap?.close(1000, "switch TV"); pointer?.close(1000, "switch TV")
        ssap = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val payload = JSONObject().put("pairingType", "PROMPT").put("manifest", manifest())
                if (tv.key.isNotBlank()) payload.put("client-key", tv.key)
                webSocket.send(JSONObject().put("type", "register").put("id", "register_0").put("payload", payload).toString())
                setStatus(if (tv.key.isBlank()) "Approve the connection on your LG TV…" else "Authenticating with TV…")
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    val obj = JSONObject(text)
                    when (obj.optString("type")) {
                        "registered" -> {
                            val key = obj.optJSONObject("payload")?.optString("client-key")
                            // Treat the TV's 'registered' message as acceptance when
                            // firmware omits the echoed key; reject only an explicit mismatch.
                            if (tv.key.isNotBlank() && !key.isNullOrBlank() && key != tv.key) {
                                setTvPowerState(index, false)
                                webSocket.close(1008, "pairing key did not match this TV")
                                setStatus("This IP did not authenticate as " + tv.name + ". Find the TV again.")
                                runOnUiThread {
                                    if (currentScreen == "connecting" && activeIndex == index)
                                        addButton("FIND TV AGAIN", { showDiscovery(index) })
                                }
                                return
                            }
                            if (tv.key.isBlank() && !key.isNullOrBlank() && key != "null") {
                                tv.key = key
                                saveProfiles()
                            }
                            requestPointer(webSocket)
                            setTvPowerState(index, true)
                            runOnUiThread { showRemote("Connected to " + tv.name) }
                        }
                        "response" -> {
                            val payload = obj.optJSONObject("payload")
                            val path = payload?.optString("socketPath")
                            if (!path.isNullOrBlank() && path != "null") {
                                pendingPointerUrl = if (path.startsWith("ws")) path else "wss://" + tv.ip + ":3001" + path
                                openPointer()
                            }
                            // LG firmware may return volume fields directly in payload,
                            // or nest them under volumeStatus. Accept both response shapes.
                            val powerState = payload?.optString("state")?.lowercase()
                            if (powerState == "active" || powerState == "screen on") {
                                runOnUiThread { setTvPowerState(index, true) }
                            }
                            val vol = payload?.optJSONObject("volumeStatus") ?: payload
                            if (vol != null && (vol.has("volume") || vol.has("muteStatus") || vol.has("muted"))) {
                                currentVolume = vol.optInt("volume", currentVolume).coerceIn(0, 100)
                                muted = vol.optBoolean("muteStatus", vol.optBoolean("muted", muted))
                                runOnUiThread { volumeArc?.setVolume(currentVolume, muted) }
                            }
                        }
                        "error" -> {
                            setStatus("TV error: " + obj.optString("error"))
                            runOnUiThread {
                                if (currentScreen == "connecting" && activeIndex == index)
                                    addButton("FIND TV AGAIN", { showDiscovery(index) })
                            }
                        }
                    }
                } catch (_: Exception) { setStatus("Could not read the TV response") }
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                setTvPowerState(index, false)
                runOnUiThread {
                    if (currentScreen == "connecting" && activeIndex == index) {
                        setStatus("Connection failed. Check the TV is on and both devices share Wi-Fi.")
                        addButton("FIND TV AGAIN", { showDiscovery(index) })
                    }
                }
            }
        })
    }

    private fun manifest(): JSONObject {
        // Newer webOS firmware (43.00.92+) can register legacy signed manifests
        // while silently withholding their elevated permissions. Use the generic
        // unsigned manifest and request capabilities in its top-level permissions.
        val perms = JSONArray().apply {
            arrayOf(
                "LAUNCH", "LAUNCH_WEBAPP", "APP_TO_APP", "CLOSE", "TEST_OPEN",
                "TEST_PROTECTED", "CONTROL_AUDIO", "CONTROL_DISPLAY",
                "CONTROL_INPUT_JOYSTICK", "CONTROL_INPUT_MEDIA_RECORDING",
                "CONTROL_INPUT_MEDIA_PLAYBACK", "CONTROL_INPUT_TV", "CONTROL_POWER",
                "CONTROL_TV_SCREEN", "READ_APP_STATUS", "READ_CURRENT_CHANNEL",
                "READ_INPUT_DEVICE_LIST", "READ_NETWORK_STATE", "READ_RUNNING_APPS",
                "READ_TV_CHANNEL_LIST", "WRITE_NOTIFICATION_TOAST", "READ_POWER_STATE",
                "READ_COUNTRY_INFO", "CONTROL_INPUT_TEXT", "CONTROL_MOUSE_AND_KEYBOARD",
                "READ_INSTALLED_APPS", "READ_SETTINGS", "READ_STORAGE_DEVICE_LIST"
            ).forEach { put(it) }
        }
        return JSONObject()
            .put("manifestVersion", 1)
            .put("appVersion", "1.1")
            .put("permissions", perms)
    }

    private fun requestPointer(ws: WebSocket) {
        ws.send(JSONObject().put("type", "request").put("id", "pointer_" + (++requestId))
            .put("uri", "ssap://com.webos.service.networkinput/getPointerInputSocket").toString())
        ws.send(JSONObject().put("type", "request").put("id", "volume_" + (++requestId))
            .put("uri", "ssap://audio/getVolume").toString())
        ws.send(JSONObject().put("type", "request").put("id", "power_" + (++requestId))
            .put("uri", "ssap://system/getPowerState").toString())
    }

    private fun openPointer() {
        val url = pendingPointerUrl ?: return
        pointer?.close(1000, "reconnect")
        pointer = client.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { setStatus("Navigation ready") }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                setStatus("Navigation connection failed")
            }
        })
    }

    private fun showRemote(message: String) {
        currentScreen = "remote"; statusView = null
        val view = makeRoot()

        // Center the complete remote vertically in the watch's circular safe area.

        // Five equal-size directional controls with a centered OK button.
        val grid = android.widget.GridLayout(this).apply {
            columnCount = 3
            rowCount = 3
            useDefaultMargins = false
        }
        fun padButton(label: String, action: () -> Unit) {
            val b = button(label, action, 50).apply {
                textSize = 21f
                gravity = Gravity.CENTER
                setPadding(0, 0, 0, 0)
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(if (label == "OK") 0xff3b4655.toInt() else 0xff202630.toInt())
                    cornerRadius = dp(25).toFloat()
                    setStroke(dp(if (label == "OK") 2 else 1),
                        if (label == "OK") 0xff8293a8.toInt() else 0xff3b4655.toInt())
                }
                setOnClickListener {
                    flashPress(this, if (label == "OK") 0xff3b4655.toInt() else 0xff202630.toInt())
                    action()
                }
            }
            val lp = android.widget.GridLayout.LayoutParams().apply {
                width = 0
                height = dp(60)
                columnSpec = android.widget.GridLayout.spec(android.widget.GridLayout.UNDEFINED, 1f)
                setMargins(dp(3), dp(3), dp(3), dp(3))
            }
            grid.addView(b, lp)
        }
        fun gapCell() {
            val v = View(this)
            val lp = android.widget.GridLayout.LayoutParams().apply {
                width = 0; height = dp(50)
                columnSpec = android.widget.GridLayout.spec(android.widget.GridLayout.UNDEFINED, 1f)
                setMargins(dp(3), dp(3), dp(3), dp(3))
            }
            grid.addView(v, lp)
        }
        gapCell(); padButton("▲", { key("UP") }); gapCell()
        padButton("◀", { key("LEFT") }); padButton("OK", { key("ENTER") }); padButton("▶", { key("RIGHT") })
        gapCell(); padButton("▼", { key("DOWN") }); gapCell()
        root.addView(grid, LinearLayout.LayoutParams(dp(174), -2).apply { gravity = Gravity.CENTER })

        space(7)
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        fun actionButton(label: String, action: () -> Unit) {
            val control = button(label, action, 42).apply {
                if (label == "⌂") { textSize = 22f; contentDescription = "Home" }
            }
            actions.addView(control,
                LinearLayout.LayoutParams(0, dp(42), 1f).apply {
                    setMargins(dp(2), 0, dp(2), 0)
                })
        }
        actionButton("BACK", { key("BACK") })
        actionButton("⌂", { key("HOME") })
        actionButton("VOLUME", { showVolume() })
        root.addView(actions)

        space(5)
        addStatus(message)
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        bottom.addView(powerButton({
            command("ssap://system/turnOff")
            setTvPowerState(activeIndex, false)
            showRemote("Turning off " + profiles[activeIndex].name)
        }, 32, tvPowerStates.getOrElse(activeIndex) { false }),
            LinearLayout.LayoutParams(dp(32), dp(32)).apply { setMargins(dp(2), 0, dp(4), 0) })
        bottom.addView(button("CHANGE TV", {
            ssap?.close(1000, "change TV")
            pointer?.close(1000, "change TV")
            showHome()
        }, 32), LinearLayout.LayoutParams(0, dp(32), 1f).apply {
            setMargins(dp(4), 0, dp(2), 0)
        })
        root.addView(bottom, LinearLayout.LayoutParams(dp(150), dp(36)).apply { gravity = Gravity.CENTER })
        setContentView(view)
    }

    private fun powerMenu() {
        AlertDialog.Builder(this).setTitle("Power • " + profiles[activeIndex].name)
            .setItems(arrayOf("Turn TV off", "Wake TV")) { _, which ->
                if (which == 0) command("ssap://system/turnOff") else wakeTv()
            }.setNegativeButton("Cancel", null).show()
    }

    private fun showVolume() {
        currentScreen = "volume"; statusView = null
        val view = makeRoot()
        volumeArc = VolumeArcView(this).apply { setVolume(currentVolume, muted) }
        root.addView(volumeArc, LinearLayout.LayoutParams(-1, dp(165)))
        space(8)
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        row.addView(button("−", { adjustVolume(-2) }, 41), LinearLayout.LayoutParams(0, dp(41), 1f).apply { setMargins(dp(3), 0, dp(3), 0) })
        row.addView(button("+", { adjustVolume(2) }, 41), LinearLayout.LayoutParams(0, dp(41), 1f).apply { setMargins(dp(3), 0, dp(3), 0) })
        root.addView(row)
        addButton(if (muted) "UNMUTE" else "MUTE", { toggleMute() }, 42)
        addButton("BACK TO REMOTE", { showRemote("Connected to " + profiles[activeIndex].name) }, 40)
        addStatus("Rotate the watch bezel to adjust volume, if supported.")
        setContentView(view)
        command("ssap://audio/getVolume")
    }

    private fun adjustVolume(delta: Int) {
        if (delta == 0) return
        val steps = kotlin.math.abs(delta).coerceAtMost(10)
        muted = false
        // Keep the displayed value tied to the TV's reported volume, not a local
        // estimate. Relative volume commands can be rounded, ignored at the limits,
        // or adjusted by another remote while this screen is open.
        volumeArc?.setVolume(currentVolume, muted)
        val uri = if (delta > 0) "ssap://audio/volumeUp" else "ssap://audio/volumeDown"
        repeat(steps) { command(uri) }
        volumeQueryRunnable?.let { mainHandler.removeCallbacks(it) }
        volumeQueryRunnable = Runnable {
            command("ssap://audio/getVolume")
        }
        mainHandler.postDelayed(volumeQueryRunnable!!, 300)
    }

    private fun toggleMute() {
        muted = !muted
        volumeArc?.setVolume(currentVolume, muted)
        command("ssap://audio/setMute", JSONObject().put("mute", muted))
        if (currentScreen == "volume") showVolume()
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (currentScreen == "volume" && event.action == MotionEvent.ACTION_SCROLL) {
            val delta = event.getAxisValue(MotionEvent.AXIS_SCROLL)
            if (delta != 0f) { adjustVolume(if (delta > 0) -2 else 2); return true }
        }
        return super.onGenericMotionEvent(event)
    }

    private fun key(name: String) {
        val ws = pointer
        if (ws == null) { setStatus("Navigation channel is still starting"); return }
        ws.send("type:button\nname:" + name + "\n\n")
    }

    private fun command(uri: String, payload: JSONObject = JSONObject()) {
        ssap?.send(JSONObject().put("type", "request").put("id", "cmd_" + (++requestId))
            .put("uri", uri).put("payload", payload).toString())
    }

    private fun wakeTv() = wakeTv(activeIndex)

    private fun awaitWatchWifi(timeoutMs: Long): Network? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            wifiNetwork?.let { return it }
            try { Thread.sleep(250) } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            }
        }
        return wifiNetwork
    }

    private fun sendWakePackets(network: Network, packet: ByteArray) {
        val destinations = linkedSetOf<InetAddress>()
        destinations.add(InetAddress.getByName("255.255.255.255"))
        try {
            val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val dhcp = wifi.dhcpInfo
            if (dhcp.ipAddress != 0 && dhcp.netmask != 0) {
                val b = dhcp.ipAddress or dhcp.netmask.inv()
                destinations.add(InetAddress.getByAddress(byteArrayOf(
                    (b and 0xff).toByte(), ((b shr 8) and 0xff).toByte(),
                    ((b shr 16) and 0xff).toByte(), ((b shr 24) and 0xff).toByte()
                )))
            }
        } catch (_: Exception) {}

        DatagramSocket().use { socket ->
            socket.broadcast = true
            // Explicitly bind the UDP socket to Wi-Fi. Without this, Wear OS can
            // route the packet over its phone proxy or another default network.
            network.bindSocket(socket)
            repeat(3) {
                for (destination in destinations) {
                    for (port in intArrayOf(9, 7)) {
                        socket.send(DatagramPacket(packet, packet.size, destination, port))
                    }
                }
                if (it < 2) Thread.sleep(250)
            }
        }
    }

    private fun wakeTv(index: Int) {
        if (index !in profiles.indices) return
        activeIndex = index
        if (wifiNetwork == null) requestWatchWifi()
        val tv = profiles[index]
        val mac = tv.mac.trim()
        val bytes = mac.split(":", "-").mapNotNull { it.toIntOrNull(16) }
        if (bytes.size != 6) {
            AlertDialog.Builder(this)
                .setTitle("TV MAC address needed")
                .setMessage("Wake-on-LAN needs this TV's known Wi-Fi MAC address. Check TV Settings if it ever needs to be corrected.")
                .setPositiveButton("TV SETTINGS") { _, _ -> showTvSettings() }
                .setNegativeButton("Cancel", null)
                .show()
            return
        }
        val packet = ByteArray(102)
        for (i in 0..5) packet[i] = 0xff.toByte()
        for (i in 0 until 16) for (j in 0..5) packet[6 + i * 6 + j] = bytes[j].toByte()

        setStatus("Connecting the watch to Wi-Fi…")
        Thread {
            try {
                val network = awaitWatchWifi(20000)
                if (network == null) {
                    setStatus("Watch Wi-Fi is not connected. Open Wi-Fi settings and connect to your home network.")
                    return@Thread
                }

                setStatus("Sending wake signal to " + tv.name + "…")
                val deadline = System.currentTimeMillis() + 90000
                var nextPacketAt = 0L
                var nextIdentityCheckAt = 0L
                var ready = false
                while (System.currentTimeMillis() < deadline && !ready) {
                    val now = System.currentTimeMillis()
                    if (now >= nextPacketAt) {
                        sendWakePackets(network, packet)
                        nextPacketAt = now + 5000
                    }

                    if (now >= nextIdentityCheckAt) {
                        if (tv.key.isNotBlank()) {
                            // Once paired, the client key identifies the TV even if
                            // DHCP changed its address while it was asleep.
                            ready = rediscoverProfileIp(index)
                        } else if (tv.ip.isNotBlank()) {
                            ready = try {
                                network.socketFactory.createSocket().use { probe ->
                                    probe.connect(InetSocketAddress(tv.ip, 3001), 1000)
                                    true
                                }
                            } catch (_: Exception) { false }
                        }
                        nextIdentityCheckAt = System.currentTimeMillis() + 8000
                    }
                    if (!ready) Thread.sleep(400)
                }

                if (ready) {
                    // Let webOS finish restoring SSAP after its network interface
                    // starts responding, then authenticate with the saved key.
                    Thread.sleep(2500)
                    runOnUiThread {
                        if (currentScreen == "home" || currentScreen == "connecting") connectTo(index)
                    }
                } else {
                    setStatus("No response after 90 seconds. Confirm TV On With Mobile / Turn on via Wi-Fi is enabled and that this TV's Wi-Fi is connected.")
                }
            } catch (e: Exception) {
                setStatus("Wake-up failed: " + (e.message ?: "network error"))
            }
        }.start()
    }

    override fun onDestroy() {
        ssap?.close(1000, "app closed"); pointer?.close(1000, "app closed")
        if (Build.VERSION.SDK_INT >= 33) backCallback?.let { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it) }
        super.onDestroy()
    }

    private inner class VolumeArcView(context: Context) : View(context) {
        private val track = Paint(3).apply { style = Paint.Style.STROKE; strokeWidth = dp(10).toFloat(); strokeCap = Paint.Cap.ROUND; color = 0xff343b46.toInt() }
        private val active = Paint(3).apply { style = Paint.Style.STROKE; strokeWidth = dp(10).toFloat(); strokeCap = Paint.Cap.ROUND; color = 0xff4da3ff.toInt() }
        private val label = Paint(3).apply { color = 0xffffffff.toInt(); textAlign = Paint.Align.CENTER; textSize = dp(27).toFloat(); typeface = android.graphics.Typeface.DEFAULT_BOLD }
        private val small = Paint(3).apply { color = 0xffb8c1ce.toInt(); textAlign = Paint.Align.CENTER; textSize = dp(11).toFloat() }
        private val volLabel = Paint(3).apply {
            color = 0xffb8c1ce.toInt()
            textAlign = Paint.Align.CENTER
            textSize = dp(12).toFloat()
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        }
        private var value = 0
        private var isMuted = false
        fun setVolume(v: Int, mute: Boolean) { value = v.coerceIn(0, 100); isMuted = mute; invalidate() }
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height * 0.53f
            val radius = (width.coerceAtMost((height * 1.7f).toInt()) / 2f) - dp(19)
            val rect = RectF(cx - radius, cy - radius, cx + radius, cy + radius)
            canvas.drawArc(rect, 150f, 240f, false, track)
            canvas.drawArc(rect, 150f, 240f * value / 100f, false, active)
            canvas.drawText("VOL", cx, cy - dp(23), volLabel)
            canvas.drawText(if (isMuted) "MUTED" else value.toString() + "%", cx, cy + dp(9), label)
            canvas.drawText("0", cx - radius * 0.78f, cy + radius * 0.48f, small)
            canvas.drawText("100", cx + radius * 0.78f, cy + radius * 0.48f, small)
        }
    }
}