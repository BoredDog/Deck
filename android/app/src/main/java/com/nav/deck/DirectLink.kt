package com.nav.deck

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors
import kotlin.coroutines.resume

/**
 * The phone's end of the direct link (docs/sync.md "Direct link"): while the Remote screen is open, finds this phone's
 * Mac on the Wi-Fi by its Bonjour name, proves the link key on the Mac's challenge, and keeps one connection.
 */
object DirectLink {
    enum class State { OFF, LOOKING, AWAY, CONNECTED }

    /** AWAY: not on Wi-Fi, or the Mac didn't show up on this one. */
    var state by mutableStateOf(State.OFF)
        private set
    /** False when the Mac said Deck lacks Accessibility there, so pointer, typing and slides go nowhere. */
    var access by mutableStateOf(true)
        private set
    /** What the Mac is playing, from its last `state` frame on this connection. */
    var media by mutableStateOf<Media?>(null)
        private set
    var heard by mutableStateOf(false)
        private set
    /** Volume keys while the slides remote shows: true for up. */
    @Volatile var volumeKeys: ((Boolean) -> Unit)? = null

    private val main = Handler(Looper.getMainLooper())
    // Anything unexpected ends the search (the screen says the Mac isn't reachable) instead of crashing the app.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, _ -> main.post { state = State.AWAY; heard = false } })
    private val writer = Executors.newSingleThreadExecutor()
    private val nsdThread = Executors.newSingleThreadExecutor()
    private var job: Job? = null
    @Volatile private var conn: Pair<Socket, DirectSession>? = null

    private fun ui(f: () -> Unit) { main.post(f) }

    fun open(c: Context) {
        if (job?.isActive == true) return
        val app = c.applicationContext
        job = scope.launch { run(app) }
    }

    fun close() {
        job?.cancel()
        job = null
        conn?.first?.let { runCatching { it.close() } }
        conn = null
        ui { state = State.OFF; heard = false }
    }

    /** False when not connected, so the caller can go through the mailbox instead. */
    fun send(o: JSONObject): Boolean {
        val (s, session) = conn ?: return false
        writer.execute {
            try { s.getOutputStream().apply { write(session.send(o)); flush() } } catch (_: IOException) { runCatching { s.close() } }
        }
        return true
    }

    /** Music and slides: straight to the Mac on this Wi-Fi, otherwise through the mailbox. */
    fun op(c: Context, op: JSONObject) {
        if (!send(JSONObject().put("type", "op").put("op", op))) LinkSync.queue(c, op, 0)
    }

    private suspend fun run(c: Context) {
        while (currentCoroutineContext().isActive) {
            val link = LinkSync.link(c) ?: return ui { state = State.OFF }
            val wifi = wifi(c)
            val found = wifi?.let { withTimeoutOrNull(6000) { find(c, Direct.serviceName(link.key)) } }
            if (wifi == null || found == null) {
                ui { state = State.AWAY }
                delay(3000)
                continue
            }
            ui { if (state != State.CONNECTED) state = State.LOOKING }
            for (a in found.first.sortedBy { it !is Inet4Address }) {
                if (!currentCoroutineContext().isActive) return
                // A VPN such as Tailscale can forbid tying a socket to Wi-Fi (EPERM); then let Android route it.
                val s = runCatching { wifi.socketFactory.createSocket() }.getOrElse { Socket() }
                val served = runCatching {
                    s.tcpNoDelay = true
                    s.connect(InetSocketAddress(a, found.second), 3000)
                    serve(c, s, link.key)
                }.isSuccess
                runCatching { s.close() }
                if (conn?.first === s) conn = null
                if (!currentCoroutineContext().isActive) return   // closed: a newer search may already own the state
                ui { heard = false; if (state == State.CONNECTED) state = State.LOOKING }
                if (served) break
            }
            delay(1000)
        }
    }

    /** The first Wi-Fi network, so the connection doesn't go out over mobile data when Wi-Fi has no internet. */
    internal fun wifi(c: Context): Network? {
        val cm = c.getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        return cm.allNetworks.firstOrNull { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
    }

    /** Addresses and port of the Mac named `name` ("Deck 1a2b3c4d", or with " (2)" after it when Bonjour renamed it). */
    internal suspend fun find(c: Context, name: String): Pair<List<InetAddress>, Int> {
        val nsd = c.getSystemService(NsdManager::class.java)
        var discovery: NsdManager.DiscoveryListener? = null
        var info: NsdManager.ServiceInfoCallback? = null
        try {
            return suspendCancellableCoroutine { cont ->
                val d = object : NsdManager.DiscoveryListener {
                    override fun onServiceFound(s: NsdServiceInfo) {
                        if (!s.serviceName.startsWith(name) || info != null) return
                        val cb = object : NsdManager.ServiceInfoCallback {
                            override fun onServiceUpdated(i: NsdServiceInfo) {
                                if (i.hostAddresses.isNotEmpty() && i.port > 0) runCatching { cont.resume(i.hostAddresses to i.port) }
                            }
                            override fun onServiceInfoCallbackRegistrationFailed(error: Int) {}
                            override fun onServiceLost() {}
                            override fun onServiceInfoCallbackUnregistered() {}
                        }
                        info = cb
                        runCatching { nsd.registerServiceInfoCallback(s, nsdThread, cb) }
                    }
                    override fun onServiceLost(s: NsdServiceInfo) {}
                    override fun onDiscoveryStarted(type: String) {}
                    override fun onDiscoveryStopped(type: String) {}
                    override fun onStartDiscoveryFailed(type: String, error: Int) {}
                    override fun onStopDiscoveryFailed(type: String, error: Int) {}
                }
                discovery = d
                nsd.discoverServices(Direct.SERVICE, NsdManager.PROTOCOL_DNS_SD, d)
            }
        } finally {
            info?.let { runCatching { nsd.unregisterServiceInfoCallback(it) } }
            discovery?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        }
    }

    /**
     * Proves the link key on the Mac's challenge and returns once the Mac says ok. Throws when it isn't this phone's Mac.
     * Deck Drop sends `{"type":"hello","role":"drop"}` for a file connection of its own.
     */
    internal fun handshake(s: Socket, key: ByteArray, hello: JSONObject = JSONObject().put("type", "hello")): Pair<DataInputStream, DirectSession> {
        s.soTimeout = 5000
        val input = DataInputStream(BufferedInputStream(s.getInputStream()))
        val challenge = read(input, 64)
        if (challenge.size != 32) throw IOException("no challenge")
        val session = DirectSession(key, challenge)
        s.getOutputStream().apply { write(session.send(hello)); flush() }
        if (session.receive(read(input, Direct.MAX_FRAME))?.optString("type") != "ok") throw IOException("not this phone's Mac")
        return input to session
    }

    /** The handshake, then the Mac's messages until the connection ends. Throws when it isn't this phone's Mac. */
    private fun serve(c: Context, s: Socket, key: ByteArray) {
        val (input, session) = handshake(s, key)
        s.soTimeout = 0
        conn = s to session
        ui { state = State.CONNECTED }
        // A write to a Mac that went away fails, which closes the socket and ends the read below.
        val ping = scope.launch { while (isActive) { delay(5000); send(JSONObject().put("type", "ping")) } }
        try {
            while (true) {
                val m = session.receive(read(input, Direct.MAX_FRAME)) ?: return
                if (m.optString("type").startsWith("call.")) Phone.handle(c, m)
                if (m.optString("type") == "state") {
                    val a = m.optBoolean("access", true)
                    val md = m.optJSONObject("media")?.let {
                        Media(it.optString("title"), it.optString("artist"), it.optString("app"), it.optBoolean("playing"), it.optInt("volume"))
                    }
                    ui { access = a; media = md; heard = true }
                }
            }
        } finally {
            ping.cancel()
        }
    }

    internal fun read(input: DataInputStream, max: Int): ByteArray {
        val n = input.readInt()
        if (n <= 0 || n > max) throw IOException("bad frame")
        return ByteArray(n).also(input::readFully)
    }
}
