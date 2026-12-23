package com.brickemupy.wear

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Watch-side Direct Wi-Fi / Hotspot / VPN / Mobile Data TCP Mirror Client.
 * Automatically discovers the phone on Wi-Fi via mDNS (`_brickemupy._tcp.`) or connects directly
 * to the cached/configured phone IP:Port when Bluetooth is turned off!
 */
class WatchNetworkMirrorClient(
    private val context: Context,
    private val onVram: (ByteArray) -> Unit,
    private val onAudio: (ByteArray) -> Unit,
    private val onAudioReset: () -> Unit,
    private val onBundle: (ByteArray) -> Unit,
    private val onDisconnected: () -> Unit,
    private val onCatalog: (ByteArray) -> Unit = {},
    private val onColorFrame: (ByteArray) -> Unit = {}
) {
    companion object {
        const val DEFAULT_PORT = 47823
        const val SERVICE_TYPE = "_brickemupy._tcp."
        const val TYPE_VRAM: Byte = 0x01
        const val TYPE_AUDIO: Byte = 0x02
        const val TYPE_AUDIO_RESET: Byte = 0x03
        const val TYPE_BUNDLE: Byte = 0x04
        const val TYPE_CATALOG: Byte = 0x05
        const val TYPE_COLOR_FRAME: Byte = 0x06
        const val TYPE_INPUT: Byte = 0x10
        const val TYPE_PING: Byte = 0x7F
        const val TYPE_PONG: Byte = 0x7E
        private const val MAX_PAYLOAD_BYTES = 16 * 1024 * 1024
    }

    private val connected = AtomicBoolean(false)
    private val sendQueue = LinkedBlockingQueue<Pair<Byte, ByteArray>>(32)
    @Volatile
    private var socket: Socket? = null
    @Volatile
    private var connectedHost: String? = null

    fun isConnected(): Boolean = connected.get()

    fun activeEndpointLabel(): String? = connectedHost

    /**
     * Attempts to connect to the phone over Wi-Fi / Mobile Data:
     * 1. Tries direct connection to any cached/configured phone IP(s) first (instant < 200 ms)
     * 2. Falls back to mDNS `_brickemupy._tcp.` discovery on the local Wi-Fi/Hotspot network
     */
    suspend fun connectAuto(candidateHosts: List<String>, port: Int = DEFAULT_PORT): Boolean =
        withContext(Dispatchers.IO) {
            disconnect(notify = false)

            // Fast path: try remembered phone IP(s) directly (works on Wi-Fi, Hotspot, VPN, Mobile!)
            for (raw in candidateHosts) {
                val trimmed = raw.trim()
                if (trimmed.isEmpty()) continue
                val (host, p) = parseHostPort(trimmed, port)
                if (tryConnectSocket(host, p, timeoutMs = 1300)) {
                    return@withContext true
                }
            }

            // Auto-discovery path: mDNS `_brickemupy._tcp.` on local Wi-Fi / Hotspot
            val discovered = discoverViaMdns(timeoutMs = 2600L)
            if (discovered != null) {
                val (host, p) = discovered
                if (tryConnectSocket(host, p, timeoutMs = 1800)) {
                    WearSyncedStore(context).lastPhoneNetworkHost = "$host:$p"
                    return@withContext true
                }
            }
            false
        }

    fun sendInput(command: String): Boolean {
        if (!connected.get()) return false
        sendQueue.offer(TYPE_INPUT to command.toByteArray(Charsets.UTF_8))
        return true
    }

    fun disconnect(notify: Boolean = false) {
        val wasConnected = connected.getAndSet(false)
        connectedHost = null
        sendQueue.clear()
        runCatching { socket?.close() }
        socket = null
        if (notify && wasConnected) {
            onDisconnected()
        }
    }

    private fun parseHostPort(spec: String, defaultPort: Int): Pair<String, Int> {
        val idx = spec.lastIndexOf(':')
        if (idx > 0 && idx < spec.length - 1) {
            val p = spec.substring(idx + 1).toIntOrNull()
            if (p != null && p in 1..65535) {
                return spec.substring(0, idx) to p
            }
        }
        return spec to defaultPort
    }

    private fun tryConnectSocket(host: String, port: Int, timeoutMs: Int): Boolean {
        val sock = Socket()
        return try {
            sock.connect(InetSocketAddress(host, port), timeoutMs)
            sock.tcpNoDelay = true
            sock.soTimeout = 12_000
            socket = sock
            connectedHost = "$host:$port"
            connected.set(true)
            startIoLoops(sock)
            true
        } catch (_: Throwable) {
            runCatching { sock.close() }
            false
        }
    }

    private fun startIoLoops(sock: Socket) {
        // Outbound writer + 4s keepalive ping thread
        Thread({
            try {
                val dos = DataOutputStream(BufferedOutputStream(sock.getOutputStream(), 4096))
                while (connected.get() && !sock.isClosed) {
                    val item = sendQueue.poll(4, java.util.concurrent.TimeUnit.SECONDS)
                        ?: (TYPE_PING to ByteArray(0))
                    dos.writeByte(item.first.toInt())
                    dos.writeInt(item.second.size)
                    if (item.second.isNotEmpty()) dos.write(item.second)
                    dos.flush()
                }
            } catch (_: Throwable) {
            } finally {
                disconnect(notify = true)
            }
        }, "BrickEmuPy-WatchNetTx").apply {
            isDaemon = true
            start()
        }

        // Inbound reader thread receiving live VRAM, Watch Speaker audio, and synced game bundles
        Thread({
            try {
                val dis = DataInputStream(BufferedInputStream(sock.getInputStream(), 16384))
                while (connected.get() && !sock.isClosed) {
                    val type = dis.readByte()
                    val len = dis.readInt()
                    if (len < 0 || len > MAX_PAYLOAD_BYTES) break
                    val payload = if (len > 0) ByteArray(len).also { dis.readFully(it) } else ByteArray(0)
                    when (type) {
                        TYPE_VRAM -> if (payload.isNotEmpty()) onVram(payload)
                        TYPE_AUDIO -> if (payload.isNotEmpty()) onAudio(payload)
                        TYPE_AUDIO_RESET -> onAudioReset()
                        TYPE_BUNDLE -> if (payload.isNotEmpty()) onBundle(payload)
                        TYPE_CATALOG -> if (payload.isNotEmpty()) onCatalog(payload)
                        TYPE_COLOR_FRAME -> if (payload.isNotEmpty()) onColorFrame(payload)
                        TYPE_PONG -> { /* keepalive ok */ }
                    }
                }
            } catch (_: Throwable) {
            } finally {
                disconnect(notify = true)
            }
        }, "BrickEmuPy-WatchNetRx").apply {
            isDaemon = true
            start()
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun discoverViaMdns(timeoutMs: Long): Pair<String, Int>? {
        val mgr = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return null
        val result = CompletableDeferred<Pair<String, Int>?>()
        val discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {}
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (result.isCompleted) return
                runCatching {
                    mgr.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(si: NsdServiceInfo, errorCode: Int) {}
                        override fun onServiceResolved(si: NsdServiceInfo) {
                            val ip = si.host?.hostAddress
                            if (!ip.isNullOrBlank() && si.port > 0) {
                                result.complete(ip to si.port)
                            }
                        }
                    })
                }
            }
            override fun onServiceLost(serviceInfo: NsdServiceInfo) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                result.complete(null)
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        }

        return try {
            mgr.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener)
            withTimeoutOrNull(timeoutMs) { result.await() }
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { mgr.stopServiceDiscovery(discoveryListener) }
        }
    }
}
