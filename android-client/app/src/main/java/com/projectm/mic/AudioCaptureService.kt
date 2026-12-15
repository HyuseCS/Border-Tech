package com.projectm.mic

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.OutputStream
import java.math.BigInteger
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.*
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLServerSocketFactory
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

class AudioCaptureService : Service() {

    enum class ConnectionState {
        DISCONNECTED,
        CONNECTING,
        CONNECTED,
        ERROR
    }

    data class PendingApproval(
        val peerIp: String,
        val shortFingerprint: String,
        private val decision: CompletableDeferred<Boolean>
    ) {
        fun approve() {
            decision.complete(true)
        }

        fun deny() {
            decision.complete(false)
        }
    }

    companion object {
        private const val TAG = "AudioCaptureService"
        const val NOTIFICATION_ID = 1001
        const val CHANNEL_ID = "audio_capture_channel"
        const val ACTION_STOP = "com.projectm.mic.ACTION_STOP"
        private const val TRUSTED_PREFS = "sonus_trusted_pcs"
        private const val KEY_TRUSTED_CERTS = "trusted_certs"
        private const val HANDSHAKE_TIMEOUT_MS = 10_000
        private const val APPROVAL_TIMEOUT_MS = 30_000L
        private const val WATCHDOG_TIMEOUT_MS = 5_000L
        private const val WATCHDOG_POLL_MS = 1_000L
        private const val ACCEPT_RETRY_DELAY_MS = 200L
        private const val MAX_ACCEPT_FAILURES = 5

        var state = mutableStateOf(ConnectionState.DISCONNECTED)
        var errorMessage = mutableStateOf("")
        var isServiceRunning = mutableStateOf(false)
        var pendingApproval = mutableStateOf<PendingApproval?>(null)
        var trustedPcCount = mutableIntStateOf(0)

        fun refreshTrustedCount(context: Context) {
            val prefs = context.getSharedPreferences(TRUSTED_PREFS, Context.MODE_PRIVATE)
            trustedPcCount.intValue = prefs.getStringSet(KEY_TRUSTED_CERTS, emptySet())?.size ?: 0
        }

        fun clearTrustedPcs(context: Context) {
            val prefs = context.getSharedPreferences(TRUSTED_PREFS, Context.MODE_PRIVATE)
            prefs.edit().remove(KEY_TRUSTED_CERTS).apply()
            trustedPcCount.intValue = 0
        }

        private fun isTrustedCert(context: Context, fingerprint: String): Boolean {
            val prefs = context.getSharedPreferences(TRUSTED_PREFS, Context.MODE_PRIVATE)
            val trusted = prefs.getStringSet(KEY_TRUSTED_CERTS, emptySet()) ?: emptySet()
            return trusted.contains(fingerprint)
        }

        private fun addTrustedCert(context: Context, fingerprint: String): Int {
            val prefs = context.getSharedPreferences(TRUSTED_PREFS, Context.MODE_PRIVATE)
            val existing = prefs.getStringSet(KEY_TRUSTED_CERTS, emptySet()) ?: emptySet()
            val updated = HashSet(existing)
            updated.add(fingerprint)
            prefs.edit().putStringSet(KEY_TRUSTED_CERTS, updated).apply()
            return updated.size
        }

        fun startService(context: Context, port: Int, isUsb: Boolean) {
            val intent = Intent(context, AudioCaptureService::class.java).apply {
                putExtra("EXTRA_PORT", port)
                putExtra("EXTRA_IS_USB", isUsb)
            }
            context.startForegroundService(intent)
        }

        fun stopService(context: Context) {
            val intent = Intent(context, AudioCaptureService::class.java)
            context.stopService(intent)
        }
    }

    private val serviceScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var captureJob: Job? = null
    @Volatile private var serverSocket: ServerSocket? = null
    private val activeClientSocket = AtomicReference<Socket?>(null)
    private val audioRecord = AtomicReference<AudioRecord?>(null)
    @Volatile private var lastSuccessfulWriteMs: Long = System.currentTimeMillis()
    @Volatile private var lastClientFailed: Boolean = false

    override fun onCreate() {
        super.onCreate()
        Log.d(TAG, "Service onCreate")
        isServiceRunning.value = true
        refreshTrustedCount(this)
        createNotificationChannel()

        // Register BouncyCastle Provider
        Security.removeProvider("BC")
        Security.addProvider(BouncyCastleProvider())
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Must be the FIRST statement so ACTION_STOP tears down cleanly instead of restarting.
        if (intent?.action == ACTION_STOP) {
            Log.d(TAG, "onStartCommand: ACTION_STOP received")
            stopService(this)
            return START_NOT_STICKY
        }

        val port = intent?.getIntExtra("EXTRA_PORT", 47999) ?: 47999
        val isUsb = intent?.getBooleanExtra("EXTRA_IS_USB", true) ?: true

        Log.d(TAG, "onStartCommand: port=$port, isUsb=$isUsb")
        startForegroundNotification()

        state.value = ConnectionState.CONNECTING
        errorMessage.value = ""

        captureJob?.cancel()
        captureJob = serviceScope.launch(Dispatchers.IO) {
            runServerLoop(port, isUsb)
        }

        return START_NOT_STICKY
    }

    private fun startForegroundNotification() {
        val notification = createNotification("Initializing Sonus...")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createNotification(text: String): Notification {
        // Tapping the notification opens MainActivity; Stop is a dedicated notification action.
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPendingIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, AudioCaptureService::class.java).setAction(ACTION_STOP)
        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Sonus Audio Server")
            .setContentText(text)
            .setContentIntent(openPendingIntent)
            .addAction(0, "Stop", stopPendingIntent)
            .setSmallIcon(R.drawable.ic_launcher_mic)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun updateNotification(text: String) {
        val notification = createNotification(text)
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, notification)
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Microphone Streaming Status",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Shows status of the active mic server"
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(channel)
    }

    private suspend fun runServerLoop(port: Int, isUsb: Boolean) {
        try {
            Log.d(TAG, "Setting up SSL Context...")
            val sslContext = setupSslContext()
            val ssf: SSLServerSocketFactory = sslContext.serverSocketFactory

            Log.d(TAG, "Creating SSL Server Socket on port $port (isUsb=$isUsb)...")
            // Bind strictly to loopback in USB mode so only ADB-forwarded localhost traffic can connect.
            val bindAddress = if (isUsb) InetAddress.getByName("127.0.0.1") else null
            serverSocket = ssf.createServerSocket(port, 50, bindAddress) as SSLServerSocket
            (serverSocket as SSLServerSocket).apply {
                needClientAuth = !isUsb
                enabledProtocols = arrayOf("TLSv1.3", "TLSv1.2")
            }

            Log.d(TAG, "Server socket ready, entering accept loop")
            var consecutiveAcceptFailures = 0
            while (isServiceRunning.value) {
                serviceScope.launch(Dispatchers.Main) {
                    state.value = ConnectionState.CONNECTING
                    val modeText = if (isUsb) "USB" else "Wi-Fi"
                    updateNotification(
                        if (lastClientFailed) "Connection lost - waiting for $modeText reconnect on port $port"
                        else "Waiting for $modeText connection on port $port"
                    )
                }

                val clientSocket = try {
                    serverSocket?.accept()
                } catch (e: Exception) {
                    Log.e(TAG, "Accept error: ${e.message}")
                    null
                }

                if (clientSocket == null) {
                    consecutiveAcceptFailures++
                    if (consecutiveAcceptFailures >= MAX_ACCEPT_FAILURES) {
                        Log.e(TAG, "Giving up after $consecutiveAcceptFailures consecutive accept failures")
                        break
                    }
                    delay(ACCEPT_RETRY_DELAY_MS)
                    continue
                }
                consecutiveAcceptFailures = 0

                handleClient(clientSocket, isUsb)
            }

        } catch (e: Exception) {
            Log.e(TAG, "Server loop error", e)
            serviceScope.launch(Dispatchers.Main) {
                state.value = ConnectionState.ERROR
                errorMessage.value = e.localizedMessage ?: e.javaClass.simpleName
                updateNotification("Server Error: ${errorMessage.value}")
            }
        } finally {
            cleanup()
        }
    }

    private suspend fun handleClient(socket: Socket, isUsb: Boolean) {
        var watchdogJob: Job? = null
        activeClientSocket.set(socket)
        try {
            socket.soTimeout = HANDSHAKE_TIMEOUT_MS
            if (socket is SSLSocket) {
                Log.d(TAG, "Starting mTLS handshake with ${socket.inetAddress}...")
                socket.startHandshake()
                Log.d(TAG, "mTLS handshake successful")
            }
            socket.soTimeout = 0
            socket.tcpNoDelay = true

            val peerAddr = socket.inetAddress.hostAddress ?: "Unknown PC"
            val outputStream = socket.getOutputStream()

            if (!isUsb) {
                val peerCert = (socket as? SSLSocket)?.session?.peerCertificates?.firstOrNull() as? X509Certificate
                if (peerCert == null) {
                    Log.w(TAG, "Rejecting Wi-Fi client without client certificate")
                    sendDecision(outputStream, approved = false)
                    socket.close()
                    return
                }

                val fingerprint = sha256Hex(peerCert.encoded)
                if (!isTrustedCert(this, fingerprint)) {
                    val shortFp = fingerprint.take(12).uppercase(Locale.US).chunked(4).joinToString("-")
                    val deferred = CompletableDeferred<Boolean>()
                    val request = PendingApproval(
                        peerIp = peerAddr,
                        shortFingerprint = shortFp,
                        decision = deferred
                    )
                    serviceScope.launch(Dispatchers.Main) {
                        pendingApproval.value = request
                        updateNotification("Approve Wi-Fi PC ($peerAddr)?")
                    }

                    val approved = try {
                        withTimeoutOrNull(APPROVAL_TIMEOUT_MS) { deferred.await() } == true
                    } finally {
                        serviceScope.launch(Dispatchers.Main) {
                            if (pendingApproval.value === request) {
                                pendingApproval.value = null
                            }
                        }
                    }

                    if (!approved) {
                        Log.i(TAG, "Wi-Fi client $peerAddr ($shortFp) denied or timed out")
                        sendDecision(outputStream, approved = false)
                        socket.close()
                        return
                    }

                    val newCount = addTrustedCert(this, fingerprint)
                    serviceScope.launch(Dispatchers.Main) {
                        trustedPcCount.intValue = newCount
                    }
                    Log.i(TAG, "Trusted and remembered PC certificate $shortFp for $peerAddr")
                } else {
                    Log.d(TAG, "Recognized trusted PC certificate for $peerAddr")
                }
            }

            // Signal approval so Lampyris pins the server cert and opens its audio sink.
            sendDecision(outputStream, approved = true)

            lastClientFailed = false
            serviceScope.launch(Dispatchers.Main) {
                state.value = ConnectionState.CONNECTED
                updateNotification("Streaming audio to $peerAddr")
            }

            // Audio Record configuration
            val sampleRate = 48000
            val channelConfig = AudioFormat.CHANNEL_IN_MONO
            val audioFormat = AudioFormat.ENCODING_PCM_16BIT

            val minBufferSize = AudioRecord.getMinBufferSize(sampleRate, channelConfig, audioFormat)
            val bufferSize = minBufferSize.coerceAtLeast(480 * 2)

            @Suppress("MissingPermission")
            val recorder = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                sampleRate,
                channelConfig,
                audioFormat,
                bufferSize
            )
            audioRecord.set(recorder)

            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                throw IllegalStateException("Failed to initialize AudioRecord")
            }

            recorder.startRecording()
            Log.d(TAG, "AudioRecord started, streaming...")

            lastSuccessfulWriteMs = System.currentTimeMillis()
            watchdogJob = serviceScope.launch(Dispatchers.IO) {
                while (isActive) {
                    delay(WATCHDOG_POLL_MS)
                    if (System.currentTimeMillis() - lastSuccessfulWriteMs > WATCHDOG_TIMEOUT_MS) {
                        Log.w(TAG, "Watchdog: no successful write for ${WATCHDOG_TIMEOUT_MS}ms, closing socket")
                        try { socket.close() } catch (_: Exception) {}
                        break
                    }
                }
            }

            val buffer = ByteArray(480)
            var seqNum: Short = 0
            var writeStallsCount = 0
            var writeOkCount = 0
            var isDegraded = false

            // Uses the local `recorder` reference intentionally so teardown via audioRecord.getAndSet(null)
            // fails fast with IllegalStateException rather than silently spinning.
            while (isServiceRunning.value && socket.isConnected && !socket.isClosed) {
                val bytesRead = recorder.read(buffer, 0, buffer.size)
                if (bytesRead > 0) {
                    val payloadToSend: ByteArray
                    val lengthToSend: Int
                    if (isDegraded) {
                        payloadToSend = downsampleTo24kHz(buffer, bytesRead)
                        lengthToSend = payloadToSend.size
                    } else {
                        payloadToSend = buffer
                        lengthToSend = bytesRead
                    }

                    val startTime = System.currentTimeMillis()
                    try {
                        sendAudioPacket(outputStream, payloadToSend, lengthToSend, seqNum, isDegraded)
                        outputStream.flush()
                    } catch (e: Exception) {
                        Log.e(TAG, "Socket write error", e)
                        break
                    }
                    lastSuccessfulWriteMs = System.currentTimeMillis()
                    val duration = System.currentTimeMillis() - startTime

                    seqNum = (seqNum + 1).toShort()

                    if (duration > 50) {
                        writeStallsCount++
                        writeOkCount = 0
                        if (writeStallsCount >= 3 && !isDegraded) {
                            isDegraded = true
                            Log.w(TAG, "TCP write stall detected (${duration}ms for ${writeStallsCount} frames). Degrading to 24kHz.")
                        }
                    } else {
                        writeStallsCount = 0
                        if (duration <= 10) {
                            writeOkCount++
                            if (writeOkCount >= 10 && isDegraded) {
                                isDegraded = false
                                Log.i(TAG, "TCP backpressure cleared (10 frames sent in <= 10ms). Restoring to 48kHz.")
                            }
                        } else {
                            writeOkCount = 0
                        }
                    }
                } else if (bytesRead < 0) {
                    Log.w(TAG, "AudioRecord read error: $bytesRead")
                    break
                }
            }

        } catch (e: Exception) {
            Log.e(TAG, "Handle client error", e)
            lastClientFailed = true
            serviceScope.launch(Dispatchers.Main) {
                state.value = ConnectionState.ERROR
                errorMessage.value = e.localizedMessage ?: e.javaClass.simpleName
            }
        } finally {
            Log.d(TAG, "Cleaning up client connection")
            watchdogJob?.cancel()
            activeClientSocket.compareAndSet(socket, null)
            try { socket.close() } catch (_: Exception) {}
            audioRecord.getAndSet(null)?.let {
                try { it.stop() } catch (_: Exception) {}
                try { it.release() } catch (_: Exception) {}
            }

            serviceScope.launch(Dispatchers.Main) {
                if (isServiceRunning.value && state.value != ConnectionState.ERROR) {
                    state.value = ConnectionState.CONNECTING
                }
            }
        }
    }

    private fun sendDecision(out: OutputStream, approved: Boolean) {
        try {
            val payload = if (approved) {
                byteArrayOf('O'.code.toByte(), 'K'.code.toByte())
            } else {
                byteArrayOf('N'.code.toByte(), 'O'.code.toByte())
            }
            out.write(payload)
            out.flush()
        } catch (_: Exception) {}
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { b -> String.format(Locale.US, "%02x", b) }
    }

    private fun sendAudioPacket(out: OutputStream, pcmData: ByteArray, length: Int, seqNum: Short, is24khz: Boolean) {
        val verFlags = ((1 shl 4) or (if (is24khz) 1 else 0)).toByte()
        val header = byteArrayOf(
            'M'.code.toByte(),
            'C'.code.toByte(),
            verFlags,
            (seqNum.toInt() shr 8).toByte(),
            (seqNum.toInt() and 0xFF).toByte(),
            (length shr 8).toByte(),
            (length and 0xFF).toByte()
        )
        out.write(header)
        out.write(pcmData, 0, length)
    }

    private fun downsampleTo24kHz(pcm48: ByteArray, length48: Int): ByteArray {
        val numSamples48 = length48 / 2
        val numSamples24 = numSamples48 / 2
        val pcm24 = ByteArray(numSamples24 * 2)
        for (i in 0 until numSamples24) {
            pcm24[i * 2] = pcm48[i * 4]
            pcm24[i * 2 + 1] = pcm48[i * 4 + 1]
        }
        return pcm24
    }

    private fun setupSslContext(): SSLContext {
        val keystoreFile = java.io.File(filesDir, "keystore.p12")
        val passwordChars = "sonus_keystore_pass".toCharArray()
        val keyStore = KeyStore.getInstance("PKCS12")

        if (keystoreFile.exists()) {
            Log.i(TAG, "Loading persistent keystore from ${keystoreFile.absolutePath}")
            java.io.FileInputStream(keystoreFile).use { fis ->
                keyStore.load(fis, passwordChars)
            }
        } else {
            Log.i(TAG, "Generating new persistent keystore...")
            val keyPairGenerator = KeyPairGenerator.getInstance("EC", "BC")
            keyPairGenerator.initialize(256, SecureRandom())
            val keyPair = keyPairGenerator.generateKeyPair()

            val cert = generateSelfSignedCertificate(keyPair)

            keyStore.load(null, null)
            keyStore.setKeyEntry("sonus-key", keyPair.private, passwordChars, arrayOf(cert))
            java.io.FileOutputStream(keystoreFile).use { fos ->
                keyStore.store(fos, passwordChars)
            }
        }

        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(keyStore, passwordChars)

        // Accept self-signed PC client certificates at the TLS chain layer; TLS still verifies
        // the client's CertificateVerify signature, and handleClient() enforces SHA-256 cert trust.
        @SuppressLint("CustomX509TrustManager")
        val clientTrustManagers = arrayOf<TrustManager>(object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) {
                if (chain.isNullOrEmpty()) {
                    throw CertificateException("Client certificate is required")
                }
                chain[0].checkValidity()
            }

            override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) {
                throw CertificateException("Server certificate validation not supported here")
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        })

        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(kmf.keyManagers, clientTrustManagers, SecureRandom())
        return sslContext
    }

    private fun generateSelfSignedCertificate(keyPair: KeyPair): X509Certificate {
        val issuer = X500Name("CN=Sonus, O=ProjectM, L=Local, C=US")
        val serial = BigInteger.valueOf(System.currentTimeMillis())
        val notBefore = Date(System.currentTimeMillis() - 1000L * 60 * 60 * 24)
        val notAfter = Date(System.currentTimeMillis() + 1000L * 60 * 60 * 24 * 365)

        val certBuilder = JcaX509v3CertificateBuilder(
            issuer,
            serial,
            notBefore,
            notAfter,
            issuer,
            keyPair.public
        )

        val signer = JcaContentSignerBuilder("SHA256withECDSA").setProvider("BC").build(keyPair.private)
        return JcaX509CertificateConverter().setProvider("BC").getCertificate(certBuilder.build(signer))
    }

    private fun cleanup() {
        Log.d(TAG, "Service cleanup")
        pendingApproval.value?.deny()
        audioRecord.getAndSet(null)?.let {
            try { it.stop() } catch (_: Exception) {}
            try { it.release() } catch (_: Exception) {}
        }

        try {
            activeClientSocket.getAndSet(null)?.close()
        } catch (_: Exception) {}

        try {
            serverSocket?.close()
        } catch (_: Exception) {}
        serverSocket = null

        serviceScope.launch(Dispatchers.Main) {
            pendingApproval.value = null
            if (state.value != ConnectionState.ERROR) {
                state.value = ConnectionState.DISCONNECTED
            }
            isServiceRunning.value = false
        }
    }

    override fun onDestroy() {
        Log.d(TAG, "Service onDestroy")
        isServiceRunning.value = false
        captureJob?.cancel()
        cleanup()
        pendingApproval.value = null
        if (state.value != ConnectionState.ERROR) {
            state.value = ConnectionState.DISCONNECTED
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
