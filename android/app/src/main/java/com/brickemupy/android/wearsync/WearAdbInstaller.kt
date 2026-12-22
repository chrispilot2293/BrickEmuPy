package com.brickemupy.android.wearsync

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

data class DiscoveredAdbEndpoint(
    val host: String,
    val port: Int,
    val serviceName: String,
    val isPairing: Boolean
)

data class AdbInstallProgress(
    val phase: String,
    val fraction: Float,
    val detail: String
)

/**
 * Persisted ADB Connection Manager backed by an RSA-2048 keypair and self-signed X.509 certificate
 * stored in app-private storage so paired Wear OS watches recognize this phone across sessions.
 */
private class BrickAdbConnectionManager(context: Context) : AbsAdbConnectionManager() {

    private val privKey: PrivateKey
    private val cert: Certificate

    init {
        // Target Android 11+ (API 30) TLS wireless debugging protocol used by Wear OS 3/4/5/6
        setApi(30)
        setTimeout(20, TimeUnit.SECONDS)

        val keyDir = File(context.filesDir, "adb_keys").apply { mkdirs() }
        val keyFile = File(keyDir, "adb_key.pk8")
        val certFile = File(keyDir, "adb_cert.der")

        val loaded = if (keyFile.exists() && certFile.exists()) {
            runCatching {
                val kf = KeyFactory.getInstance("RSA")
                val pk = kf.generatePrivate(PKCS8EncodedKeySpec(keyFile.readBytes()))
                val cf = CertificateFactory.getInstance("X.509")
                val c = cf.generateCertificate(ByteArrayInputStream(certFile.readBytes()))
                pk to c
            }.getOrNull()
        } else null

        if (loaded != null) {
            privKey = loaded.first
            cert = loaded.second
        } else {
            val kpg = KeyPairGenerator.getInstance("RSA")
            kpg.initialize(2048, SecureRandom())
            val kp = kpg.generateKeyPair()
            val now = Date(System.currentTimeMillis() - 60_000L)
            val expiry = Date(System.currentTimeMillis() + 3650L * 24 * 60 * 60 * 1000L)
            val subject = X500Name("CN=BrickEmuPy Android")
            val serial = BigInteger(64, SecureRandom()).abs().add(BigInteger.ONE)

            val builder = JcaX509v3CertificateBuilder(
                subject,
                serial,
                now,
                expiry,
                subject,
                kp.public
            )
            val signer = JcaContentSignerBuilder("SHA512withRSA").build(kp.private)
            val holder = builder.build(signer)
            val generatedCert = JcaX509CertificateConverter().getCertificate(holder)

            keyFile.writeBytes(kp.private.encoded)
            certFile.writeBytes(generatedCert.encoded)
            privKey = kp.private
            cert = generatedCert
        }
    }

    override fun getPrivateKey(): PrivateKey = privKey
    override fun getCertificate(): Certificate = cert
    override fun getDeviceName(): String = "BrickEmuPy-Android"
}

/**
 * Direct on-device Wireless ADB pairing and APK installer for Wear OS watches.
 * Supports Android 11+ (Wear OS 3/4/5/6) TLS 1.3 + SPAKE2 pairing, mDNS auto-discovery,
 * binary-clean ADB sync: upload of the embedded Wear APK, pm install, and auto-launch.
 */
class WearAdbInstaller(private val context: Context) {

    companion object {
        private const val PREFS_NAME = "brickemupy_wear_adb"
        private const val KEY_LAST_IP = "last_watch_ip"
        private const val KEY_LAST_CONNECT_PORT = "last_connect_port"
        private const val SERVICE_PAIRING = "_adb-tls-pairing._tcp."
        private const val SERVICE_CONNECT = "_adb-tls-connect._tcp."
        private const val REMOTE_APK_PATH = "/data/local/tmp/brickemupy-wear.apk"
    }

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var lastWatchIp: String
        get() = prefs.getString(KEY_LAST_IP, "") ?: ""
        set(value) = prefs.edit().putString(KEY_LAST_IP, value.trim()).apply()

    var lastConnectPort: String
        get() = prefs.getString(KEY_LAST_CONNECT_PORT, "") ?: ""
        set(value) = prefs.edit().putString(KEY_LAST_CONNECT_PORT, value.trim()).apply()

    /**
     * Scans the local Wi-Fi network via mDNS (NsdManager) for Wireless Debugging pairing and
     * connection endpoints advertised by Wear OS / Android devices.
     */
    suspend fun discoverEndpoints(scanDurationMs: Long = 3000L): List<DiscoveredAdbEndpoint> =
        withContext(Dispatchers.IO) {
            val nsd = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
                ?: return@withContext emptyList()
            val found = CopyOnWriteArrayList<DiscoveredAdbEndpoint>()
            val listeners = mutableListOf<NsdManager.DiscoveryListener>()

            fun startDiscovery(serviceType: String, isPairing: Boolean) {
                val listener = object : NsdManager.DiscoveryListener {
                    override fun onDiscoveryStarted(regType: String) {}
                    override fun onDiscoveryStopped(serviceType: String) {}
                    override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {}
                    override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
                    override fun onServiceLost(serviceInfo: NsdServiceInfo) {}
                    override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                        @Suppress("DEPRECATION")
                        nsd.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                            override fun onResolveFailed(si: NsdServiceInfo, errorCode: Int) {}
                            override fun onServiceResolved(si: NsdServiceInfo) {
                                @Suppress("DEPRECATION")
                                val host = si.host?.hostAddress ?: return
                                if (host.contains(':')) return // skip IPv6 link-local
                                val port = si.port
                                if (port <= 0) return
                                val ep = DiscoveredAdbEndpoint(
                                    host = host,
                                    port = port,
                                    serviceName = si.serviceName ?: "Watch",
                                    isPairing = isPairing
                                )
                                if (found.none { it.host == ep.host && it.port == ep.port && it.isPairing == ep.isPairing }) {
                                    found.add(ep)
                                }
                            }
                        })
                    }
                }
                runCatching {
                    nsd.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener)
                    listeners.add(listener)
                }
            }

            startDiscovery(SERVICE_PAIRING, isPairing = true)
            startDiscovery(SERVICE_CONNECT, isPairing = false)

            delay(scanDurationMs)

            for (l in listeners) {
                runCatching { nsd.stopServiceDiscovery(l) }
            }
            found.toList()
        }

    /**
     * Pairs this phone with a Wear OS watch using its Wireless Debugging IP, Pairing Port,
     * and 6-digit Pairing Code (TLS 1.3 + SPAKE2).
     */
    suspend fun pairWatch(
        host: String,
        pairingPort: Int,
        pairingCode: String
    ): Result<String> = withContext(Dispatchers.IO) {
        val cleanHost = host.trim()
        val cleanCode = pairingCode.filter { it.isDigit() }
        if (cleanHost.isEmpty()) return@withContext Result.failure(IllegalArgumentException("Enter the watch IP address"))
        if (pairingPort !in 1..65535) return@withContext Result.failure(IllegalArgumentException("Enter a valid 5-digit pairing port"))
        if (cleanCode.length != 6) return@withContext Result.failure(IllegalArgumentException("Pairing code must be 6 digits"))

        lastWatchIp = cleanHost
        val manager = BrickAdbConnectionManager(context)
        try {
            val paired = manager.pair(cleanHost, pairingPort, cleanCode)
            if (paired) {
                Result.success("Paired with watch at $cleanHost:$pairingPort! Now enter the Wireless debugging connection port to install.")
            } else {
                Result.failure(IOException("Pairing was rejected. Double-check the 6-digit code and pairing port (keep the pairing screen open on your watch)."))
            }
        } catch (t: Throwable) {
            Result.failure(
                IOException("Pairing failed: ${t.message ?: t.javaClass.simpleName}. Ensure phone and watch are on the same Wi-Fi and the pairing popup is still open on the watch.", t)
            )
        } finally {
            runCatching { manager.close() }
        }
    }

    /**
     * Connects over Wireless ADB to the watch's connection IP:Port, streams the embedded signed
     * Wear OS APK via ADB sync:, installs it with pm install -r, and launches BrickEmuPy on the watch.
     */
    suspend fun installEmbeddedWearApk(
        host: String,
        connectPort: Int,
        onProgress: (AdbInstallProgress) -> Unit
    ): Result<String> = withContext(Dispatchers.IO) {
        val cleanHost = host.trim()
        if (cleanHost.isEmpty()) return@withContext Result.failure(IllegalArgumentException("Enter the watch IP address"))
        if (connectPort !in 1..65535) return@withContext Result.failure(IllegalArgumentException("Enter the Wireless debugging connection port"))

        lastWatchIp = cleanHost
        lastConnectPort = connectPort.toString()

        onProgress(AdbInstallProgress("Preparing", 0.04f, "Extracting embedded Wear OS companion APK…"))
        val apkFile = extractEmbeddedWearApk()
            ?: return@withContext Result.failure(IllegalStateException("Embedded Wear OS APK not found inside app bundle"))

        val manager = BrickAdbConnectionManager(context)
        try {
            onProgress(AdbInstallProgress("Connecting", 0.10f, "Connecting to watch at $cleanHost:$connectPort…"))
            val connected = try {
                manager.connect(cleanHost, connectPort)
            } catch (tlsErr: Throwable) {
                // Retry legacy unencrypted TCP mode (e.g. Wear OS 2 / port 5555) if TLS connection failed
                manager.setApi(28)
                manager.connect(cleanHost, connectPort)
            }
            if (!connected) {
                return@withContext Result.failure(
                    IOException("Could not connect to $cleanHost:$connectPort. Make sure you paired first and entered the main Wireless debugging port (not the pairing port).")
                )
            }

            // 1. Push APK cleanly over ADB sync: protocol (binary-safe, with live MB progress)
            val totalBytes = apkFile.length().coerceAtLeast(1L)
            val totalMb = totalBytes / (1024f * 1024f)
            onProgress(AdbInstallProgress("Uploading", 0.12f, "Uploading Wear APK (0.0 / %.1f MB)…".format(totalMb)))

            pushFileViaAdbSync(manager, apkFile, REMOTE_APK_PATH) { sentBytes ->
                val frac = 0.12f + 0.68f * (sentBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
                val sentMb = sentBytes / (1024f * 1024f)
                onProgress(
                    AdbInstallProgress(
                        "Uploading",
                        frac,
                        "Uploading Wear APK (%.1f / %.1f MB)…".format(sentMb, totalMb)
                    )
                )
            }

            // 2. Run pm install -r on the watch
            onProgress(AdbInstallProgress("Installing", 0.80f, "Installing BrickEmuPy Watch App (10–25 seconds)…"))
            val installOut = runShellCommand(
                manager,
                "pm install -r -g $REMOTE_APK_PATH; rc=\$?; rm -f $REMOTE_APK_PATH; echo __EXIT__:\$rc"
            )

            val succeeded = installOut.contains("Success", ignoreCase = true) || installOut.contains("__EXIT__:0")
            if (!succeeded) {
                val cleaned = installOut.replace("__EXIT__:", "exit code ").trim()
                return@withContext Result.failure(
                    IOException("Watch package installer reported an error:\n$cleaned")
                )
            }

            // 3. Also install the embedded Watch Face Format (WFF v2) Watch Face APK & clear stopped state
            // so "BrickEmuPy Live" appears immediately in the Pixel Watch / Wear OS 5–6 Watch Face picker!
            val watchFaceApk = extractEmbeddedWatchFaceApk()
            var watchFaceInstalled = false
            if (watchFaceApk != null) {
                onProgress(AdbInstallProgress("Watch Face", 0.90f, "Installing BrickEmuPy Live WFF Watch Face…"))
                val remoteWfPath = "/data/local/tmp/brickemupy-watchface.apk"
                runCatching {
                    pushFileViaAdbSync(manager, watchFaceApk, remoteWfPath) {}
                    val wfOut = runShellCommand(
                        manager,
                        "pm install -r $remoteWfPath; rc=\$?; rm -f $remoteWfPath; pm unstop com.brickemupy.watchface 2>/dev/null || cmd package unstop com.brickemupy.watchface 2>/dev/null; echo __EXIT__:\$rc"
                    )
                    watchFaceInstalled = wfOut.contains("Success", ignoreCase = true) || wfOut.contains("__EXIT__:0")
                }
            }

            // 4. Auto-launch BrickEmuPy on the watch!
            onProgress(AdbInstallProgress("Launching", 0.96f, "Opening BrickEmuPy on your watch…"))
            runCatching {
                runShellCommand(
                    manager,
                    "am start -n com.brickemupy.android/com.brickemupy.wear.WearMainActivity"
                )
            }

            val wfNote = if (watchFaceInstalled) {
                " BrickEmuPy Live Watch Face was also installed — long-press your watch face → Add to select it."
            } else {
                ""
            }
            onProgress(AdbInstallProgress("Done", 1.0f, "BrickEmuPy Wear OS & Watch Face installed!"))
            Result.success("BrickEmuPy Wear OS companion installed & launched on $cleanHost!$wfNote You can turn off Wireless debugging on your watch now.")
        } catch (t: Throwable) {
            Result.failure(
                IOException("Wireless ADB install failed: ${t.message ?: t.javaClass.simpleName}", t)
            )
        } finally {
            runCatching { manager.disconnect() }
            runCatching { manager.close() }
        }
    }

    private fun extractEmbeddedWearApk(): File? {
        val resId = context.resources.getIdentifier("android_wear_micro_apk", "raw", context.packageName)
        if (resId == 0) return null
        val outDir = File(context.cacheDir, "wear_adb_stage").apply { mkdirs() }
        val outFile = File(outDir, "brickemupy-wear.apk")
        context.resources.openRawResource(resId).use { input ->
            outFile.outputStream().use { output -> input.copyTo(output) }
        }
        return if (outFile.exists() && outFile.length() > 1024L) outFile else null
    }

    private fun extractEmbeddedWatchFaceApk(): File? {
        val resId = context.resources.getIdentifier("brickemupy_watchface_wff", "raw", context.packageName)
        if (resId == 0) return null
        val outDir = File(context.cacheDir, "wear_adb_stage").apply { mkdirs() }
        val outFile = File(outDir, "brickemupy-watchface.apk")
        context.resources.openRawResource(resId).use { input ->
            outFile.outputStream().use { output -> input.copyTo(output) }
        }
        return if (outFile.exists() && outFile.length() > 1024L) outFile else null
    }

    private fun pushFileViaAdbSync(
        manager: AbsAdbConnectionManager,
        localFile: File,
        remotePath: String,
        onBytesSent: (Long) -> Unit
    ) {
        val stream = manager.openStream("sync:")
        stream.use { s ->
            val out: OutputStream = s.openOutputStream()
            val inp: InputStream = s.openInputStream()

            // SEND header: "SEND" + LE32(len) + "<path>,<mode>" (0100644 octal = 33188 decimal)
            val pathSpec = "$remotePath,33188".toByteArray(Charsets.UTF_8)
            writeSyncPacketHeader(out, "SEND", pathSpec.size)
            out.write(pathSpec)
            out.flush()

            // DATA chunks (max 64 KB per ADB sync spec)
            val buf = ByteArray(64 * 1024)
            var sent = 0L
            var lastReported = 0L
            BufferedInputStream(localFile.inputStream()).use { fis ->
                while (true) {
                    val read = fis.read(buf)
                    if (read <= 0) break
                    writeSyncPacketHeader(out, "DATA", read)
                    out.write(buf, 0, read)
                    sent += read
                    if (sent - lastReported >= 256 * 1024L || sent == localFile.length()) {
                        out.flush()
                        onBytesSent(sent)
                        lastReported = sent
                    }
                }
            }

            // DONE footer: "DONE" + LE32(mtimeSec)
            val mtimeSec = (System.currentTimeMillis() / 1000L).toInt()
            writeSyncPacketHeader(out, "DONE", mtimeSec)
            out.flush()

            // Read 8-byte status reply: "OKAY" + 4 bytes OR "FAIL" + len + message
            val reply = readExact(inp, 8)
            val tag = String(reply, 0, 4, Charsets.US_ASCII)
            val arg = ByteBuffer.wrap(reply, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
            if (tag == "FAIL") {
                val msg = if (arg in 1..4096) String(readExact(inp, arg), Charsets.UTF_8) else "Unknown sync error"
                throw IOException("ADB upload failed: $msg")
            } else if (tag != "OKAY") {
                throw IOException("Unexpected ADB sync reply: $tag")
            }

            // Politely close sync session
            runCatching {
                writeSyncPacketHeader(out, "QUIT", 0)
                out.flush()
            }
        }
    }

    private fun runShellCommand(manager: AbsAdbConnectionManager, command: String): String {
        val stream = manager.openStream("shell:$command")
        val sb = StringBuilder()
        stream.use { s ->
            val inp = s.openInputStream()
            val buf = ByteArray(4096)
            while (true) {
                val n = runCatching { inp.read(buf) }.getOrDefault(-1)
                if (n <= 0) break
                sb.append(String(buf, 0, n, Charsets.UTF_8))
            }
        }
        return sb.toString()
    }

    private fun writeSyncPacketHeader(out: OutputStream, id4: String, arg: Int) {
        val hdr = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        hdr.put(id4.toByteArray(Charsets.US_ASCII), 0, 4)
        hdr.putInt(arg)
        out.write(hdr.array())
    }

    private fun readExact(inp: InputStream, count: Int): ByteArray {
        val dst = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val n = inp.read(dst, offset, count - offset)
            if (n < 0) throw IOException("ADB stream closed unexpectedly")
            offset += n
        }
        return dst
    }
}
