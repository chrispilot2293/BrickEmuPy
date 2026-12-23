package com.brickemupy.android.wearsync

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Direct Phone -> Watch Wi-Fi / Hotspot / VPN / Mobile TCP Live Mirror Server.
 * Allows Wear OS watches to receive full-speed 20 FPS live LCD frames, Watch Speaker audio,
 * ROM/SVG bundle syncs, and send instant button/swipe controls even when Bluetooth is turned OFF!
 *
 * Advertises `_brickemupy._tcp.` via Android NsdManager so watches on the same Wi-Fi/Hotspot
 * discover the phone automatically with zero manual IP setup.
 */
object NetworkMirrorServer {

    const val DEFAULT_PORT = 47823
    const val SERVICE_TYPE = "_brickemupy._tcp."
    const val SERVICE_NAME = "BrickEmuPyPhone"

    const val TYPE_VRAM: Byte = 0x01
    const val TYPE_AUDIO: Byte = 0x02
    const val TYPE_AUDIO_RESET: Byte = 0x03
    const val TYPE_BUNDLE: Byte = 0x04
    const val TYPE_CATALOG: Byte = 0x05
    const val TYPE_COLOR_FRAME: Byte = 0x06
    const val TYPE_INPUT: Byte = 0x10
    const val TYPE_PING: Byte = 0x7F
    const val TYPE_PONG: Byte = 0x7E

    private const val MAX_PAYLOAD_BYTES = 16 * 1024 * 1024 // 16 MB max (covers ROM+SVG ZIP bundles)

    private class ClientSession(
        val id: String,
        val socket: Socket,
        val out: DataOutputStream
    ) {
        val alive = AtomicBoolean(true)
        // Bounded outbound queue prevents latency buildup on slower Wi-Fi/Mobile links
        val queue = LinkedBlockingQueue<Pair<Byte, ByteArray>>(24)

        fun enqueue(type: Byte, payload: ByteArray) {
            if (!alive.get()) return
            if (type == TYPE_VRAM || type == TYPE_COLOR_FRAME) {
                // Drop older queued display frames so watch always renders the freshest frame
                queue.removeIf { it.first == type }
            }
            if (!queue.offer(type to payload)) {
                queue.poll()
                queue.offer(type to payload)
            }
        }

        fun closeQuietly() {
            if (alive.compareAndSet(true, false)) {
                queue.clear()
                runCatching { socket.close() }
            }
        }
    }

    private val started = AtomicBoolean(false)
    private val clientCounter = AtomicInteger(0)
    private val clients = CopyOnWriteArrayList<ClientSession>()
    @Volatile
    private var serverSocket: ServerSocket? = null
    @Volatile
    private var activePort: Int = DEFAULT_PORT
    @Volatile
    private var appContext: Context? = null
    @Volatile
    private var nsdManager: NsdManager? = null
    @Volatile
    private var nsdListener: NsdManager.RegistrationListener? = null

    fun isRunning(): Boolean = started.get()

    fun currentPort(): Int = activePort

    fun connectedClientCount(): Int = clients.size

    fun start(context: Context) {
        appContext = context.applicationContext
        if (!started.compareAndSet(false, true)) return

        Thread({
            var sock: ServerSocket? = null
            try {
                sock = runCatching {
                    ServerSocket(DEFAULT_PORT).apply { reuseAddress = true }
                }.getOrElse {
                    ServerSocket(0).apply { reuseAddress = true }
                }
                serverSocket = sock
                activePort = sock.localPort
                registerMdns(context.applicationContext, activePort)

                while (started.get() && !sock.isClosed) {
                    val accepted = runCatching { sock.accept() }.getOrNull() ?: continue
                    accepted.tcpNoDelay = true
                    accepted.soTimeout = 15_000
                    val cid = "net-${clientCounter.incrementAndGet()}"
                    val dos = DataOutputStream(BufferedOutputStream(accepted.getOutputStream(), 8192))
                    val session = ClientSession(cid, accepted, dos)
                    clients.add(session)
                    onClientConnected(session)
                }
            } catch (_: Throwable) {
            } finally {
                unregisterMdns()
                runCatching { sock?.close() }
                serverSocket = null
                started.set(false)
            }
        }, "BrickEmuPy-NetMirrorAccept").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        started.set(false)
        unregisterMdns()
        runCatching { serverSocket?.close() }
        serverSocket = null
        for (c in clients.toList()) {
            c.closeQuietly()
            clients.remove(c)
            PhoneWearMirrorHub.removeNetworkClient(c.id)
        }
    }

    private fun onClientConnected(session: ClientSession) {
        val ctx = appContext ?: return
        PhoneWearMirrorHub.addNetworkClient(session.id)
        PhoneWearSyncBus.notifyMirrorStarted("net:${session.id}")
        if (!PhoneWearMirrorHub.isMainAppForeground()) {
            PhoneWearMirrorService.startForWatch(ctx, "net:${session.id}")
        }

        // Dedicated writer thread for this watch socket
        Thread({
            try {
                while (session.alive.get()) {
                    val item = session.queue.take()
                    session.out.writeByte(item.first.toInt())
                    session.out.writeInt(item.second.size)
                    if (item.second.isNotEmpty()) {
                        session.out.write(item.second)
                    }
                    session.out.flush()
                }
            } catch (_: Throwable) {
            } finally {
                disconnectClient(session)
            }
        }, "BrickEmuPy-NetTx-${session.id}").apply {
            isDaemon = true
            start()
        }

        // Dedicated reader thread for Watch -> Phone remote button/swipe commands & keepalive pings
        Thread({
            try {
                val dis = DataInputStream(BufferedInputStream(session.socket.getInputStream(), 4096))
                while (session.alive.get()) {
                    val type = dis.readByte()
                    val len = dis.readInt()
                    if (len < 0 || len > MAX_PAYLOAD_BYTES) break
                    val payload = if (len > 0) ByteArray(len).also { dis.readFully(it) } else ByteArray(0)
                    when (type) {
                        TYPE_PING -> session.enqueue(TYPE_PONG, ByteArray(0))
                        TYPE_INPUT -> {
                            val cmd = payload.toString(Charsets.UTF_8)
                            when {
                                cmd == "SYNC_REQ" -> {
                                    PhoneWearSyncBus.notifyMirrorStarted("net:${session.id}")
                                }
                                cmd.startsWith("SWITCH:") -> {
                                    val gameId = cmd.removePrefix("SWITCH:").trim()
                                    if (gameId.isNotEmpty()) {
                                        PhoneWearMirrorHub.addNetworkClient(session.id)
                                        PhoneWearSyncBus.notifySwitchGameRequested(gameId, "net:${session.id}")
                                        if (!PhoneWearMirrorHub.isMainAppForeground()) {
                                            PhoneWearMirrorService.switchGameForWatch(ctx, gameId, "net:${session.id}")
                                        }
                                    }
                                }
                                else -> {
                                    PhoneWearMirrorHub.addNetworkClient(session.id)
                                    val handled = PhoneWearMirrorHub.dispatchRemoteInput(cmd)
                                    if (!handled && !PhoneWearMirrorHub.isMainAppForeground()) {
                                        PhoneWearMirrorService.startForWatch(ctx, "net:${session.id}")
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (_: Throwable) {
            } finally {
                disconnectClient(session)
            }
        }, "BrickEmuPy-NetRx-${session.id}").apply {
            isDaemon = true
            start()
        }
    }

    private fun disconnectClient(session: ClientSession) {
        session.closeQuietly()
        if (clients.remove(session)) {
            PhoneWearMirrorHub.removeNetworkClient(session.id)
            if (!PhoneWearMirrorHub.hasMirrorWatches()) {
                appContext?.let { PhoneWearMirrorService.stopMirror(it) }
            }
        }
    }

    fun broadcastVram(vram: ByteArray) {
        if (clients.isEmpty()) return
        for (c in clients) c.enqueue(TYPE_VRAM, vram)
    }

    fun broadcastColorFrame(encodedFrame: ByteArray) {
        if (clients.isEmpty() || encodedFrame.isEmpty()) return
        for (c in clients) c.enqueue(TYPE_COLOR_FRAME, encodedFrame)
    }

    fun broadcastAudio(encodedWireBytes: ByteArray) {
        if (clients.isEmpty() || encodedWireBytes.isEmpty()) return
        for (c in clients) c.enqueue(TYPE_AUDIO, encodedWireBytes)
    }

    fun broadcastAudioReset() {
        if (clients.isEmpty()) return
        for (c in clients) c.enqueue(TYPE_AUDIO_RESET, ByteArray(0))
    }

    fun broadcastBundle(zipBytes: ByteArray, targetClientId: String? = null) {
        if (clients.isEmpty() || zipBytes.isEmpty()) return
        for (c in clients) {
            if (targetClientId == null || targetClientId == c.id || targetClientId == "net:${c.id}") {
                c.enqueue(TYPE_BUNDLE, zipBytes)
            }
        }
    }

    fun broadcastCatalog(catalogBytes: ByteArray, targetClientId: String? = null) {
        if (clients.isEmpty() || catalogBytes.isEmpty()) return
        for (c in clients) {
            if (targetClientId == null || targetClientId == c.id || targetClientId == "net:${c.id}") {
                c.enqueue(TYPE_CATALOG, catalogBytes)
            }
        }
    }

    /**
     * Returns the phone's active non-loopback IPv4 addresses (Wi-Fi, Hotspot, VPN, or Mobile)
     * prioritized so wlan/ap interfaces appear first.
     */
    fun getLocalIpAddresses(): List<String> {
        val ranked = mutableListOf<Pair<Int, String>>()
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            while (ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val name = nif.name.lowercase()
                val priority = when {
                    name.startsWith("wlan") || name.startsWith("ap") -> 0
                    name.startsWith("tun") || name.startsWith("wg") || name.startsWith("tailscale") -> 1
                    name.startsWith("eth") || name.startsWith("rndis") -> 2
                    else -> 3
                }
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                        addr.hostAddress?.let { ranked.add(priority to it) }
                    }
                }
            }
        }
        return ranked.sortedBy { it.first }.map { it.second }.distinct()
    }

    private fun registerMdns(context: Context, port: Int) {
        runCatching {
            val mgr = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
            val info = NsdServiceInfo().apply {
                serviceName = SERVICE_NAME
                serviceType = SERVICE_TYPE
                setPort(port)
            }
            val listener = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {}
                override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
                override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {}
                override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
            }
            mgr.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
            nsdManager = mgr
            nsdListener = listener
        }
    }

    private fun unregisterMdns() {
        val mgr = nsdManager
        val listener = nsdListener
        nsdManager = null
        nsdListener = null
        if (mgr != null && listener != null) {
            runCatching { mgr.unregisterService(listener) }
        }
    }
}
