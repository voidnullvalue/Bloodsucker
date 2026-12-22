package com.bloodsucker.home.mqtt

import android.util.Log
import com.bloodsucker.home.data.EsphomeDiscovery
import com.bloodsucker.home.data.EsphomeLight
import com.bloodsucker.home.data.ProjectorH801
import java.io.*
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlin.random.Random

/** Timing policy is injectable so reconnect and heartbeat behavior can be tested quickly. */
data class MqttTiming(
    val connectTimeoutMs: Int = 5_000,
    val readTimeoutMs: Int = 5_000,
    val pingIntervalMs: Long = 15_000L,
    val pingTimeoutMs: Long = 10_000L,
    val retryBaseMs: Long = 1_000L,
    val retryMaxMs: Long = 10_000L,
    val retryJitterMs: Long = 250L
) {
    init {
        require(connectTimeoutMs > 0)
        require(readTimeoutMs > 0)
        require(pingIntervalMs > 0)
        require(pingTimeoutMs > 0)
        require(retryBaseMs > 0 && retryMaxMs >= retryBaseMs)
        require(retryJitterMs >= 0)
    }
}

class MqttClient(
    private val scope: CoroutineScope,
    private val onState: (Boolean, String?) -> Unit,
    private val onMessage: (String, ByteArray, Boolean) -> Unit,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    /**
     * Exact topic filter set this connection subscribes to after CONNACK.
     * Native Geo and H801 retained snapshots precede wildcard discovery so a
     * flooded replay cannot hide them. Dedicated connections can subscribe only
     * to the exact topics they own.
     */
    private val subscriptions: List<String> = DEFAULT_SUBSCRIPTIONS,
    private val timing: MqttTiming = MqttTiming()
) {
    companion object {
        internal const val MAX_INBOUND_PACKET_BYTES = 8 * 1024 * 1024
        private const val DISCARD_BUFFER_BYTES = 16 * 1024
        private const val KEEP_ALIVE_SECONDS = 30
        private const val NO_PACKET = -1

        // Small identity/state streams first. The wildcard still discovers
        // arbitrary devices, but noisy BLE/telemetry replay no longer has to
        // finish before these commonly controlled devices can appear.
        internal val DEVICE_DISCOVERY_SUBSCRIPTIONS = listOf(
            "esphome/discover/+",
            "wled/+/status",
            "kasa/+/availability",
            "wled/+/v",
            "wled/+/g",
            "kasa/+/state",
            "gateway/device/+/switch/state",
            "matter/+/+/6/0"
        )

        internal val DEFAULT_SUBSCRIPTIONS: List<String> =
            listOf(EsphomeLight.STATE_TOPIC, EsphomeLight.AVAILABILITY_TOPIC) +
                ProjectorH801.prioritySubscriptions +
                EsphomeDiscovery.priorityTopics +
                DEVICE_DISCOVERY_SUBSCRIPTIONS +
                "#"
    }

    @Volatile private var socket: Socket? = null
    @Volatile private var output: DataOutputStream? = null
    @Volatile private var connectingSocket: Socket? = null
    @Volatile private var running = false
    @Volatile private var connected = false
    @Volatile private var attempting = false
    @Volatile private var requestedUri: String? = null
    @Volatile private var requestedClientId: String? = null
    @Volatile private var lastPingResponseAt: Long? = null
    private val workerLock = Any()
    private val workerGeneration = AtomicLong(0)
    private val reconnectRequests = Channel<Unit>(Channel.CONFLATED)
    private var worker: Job? = null
    private val packetId = AtomicInteger(1)
    private val writeLock = Any()

    private class ConnectionReplacedException : IOException("MQTT connection was replaced")

    /** Repeated calls are idempotent; a healthy connection is never needlessly restarted. */
    fun connect(uriText: String, clientId: String) {
        synchronized(workerLock) {
            val changed = requestedUri != uriText || requestedClientId != clientId
            requestedUri = uriText
            requestedClientId = clientId

            if (!running || worker?.isActive != true) {
                startWorkerLocked()
                return
            }

            val lastResponse = lastPingResponseAt
            val staleForegroundSession = connected && lastResponse != null &&
                monotonicNow() - lastResponse > timing.pingIntervalMs + timing.pingTimeoutMs
            if (changed || staleForegroundSession) {
                connected = false
                attempting = false
                lastPingResponseAt = null
                reconnectRequests.trySend(Unit)
                closeSocket()
                onState(false, null)
            } else if (!connected && !attempting) {
                // Foregrounding the app wakes a worker that is in retry backoff.
                reconnectRequests.trySend(Unit)
            }
        }
    }

    /** Retire the current socket and wake the same worker for an immediate retry. */
    fun reconnectNow() {
        synchronized(workerLock) {
            if (requestedUri == null || requestedClientId == null) return
            if (!running || worker?.isActive != true) {
                startWorkerLocked()
                return
            }
            connected = false
            attempting = false
            lastPingResponseAt = null
            reconnectRequests.trySend(Unit)
            closeSocket()
            onState(false, null)
        }
    }

    private fun startWorkerLocked() {
        running = true
        connected = false
        attempting = false
        lastPingResponseAt = null
        while (reconnectRequests.tryReceive().isSuccess) { }
        val generation = workerGeneration.incrementAndGet()
        onState(false, null)
        worker = scope.launch(Dispatchers.IO) { connectionLoop(generation) }
    }

    private suspend fun connectionLoop(generation: Long) {
        var backoff = timing.retryBaseMs
        try {
            while (currentCoroutineContext().isActive && running && generation == workerGeneration.get()) {
                val shouldAttempt = synchronized(workerLock) {
                    if (!running || generation != workerGeneration.get()) false
                    else {
                        attempting = true
                        while (reconnectRequests.tryReceive().isSuccess) { }
                        true
                    }
                }
                if (!shouldAttempt) break

                val uriText = requestedUri ?: break
                val clientId = requestedClientId ?: break
                var connectionOutput: DataOutputStream? = null
                var attemptSocket: Socket? = null

                try {
                    val uri = URI(uriText)
                    val opened = openSocket(uri)
                    attemptSocket = opened
                    val out = DataOutputStream(BufferedOutputStream(opened.getOutputStream()))
                    connectionOutput = out
                    installConnection(opened, out)
                    attemptSocket = null

                    if (uriText != requestedUri || clientId != requestedClientId) {
                        throw ConnectionReplacedException()
                    }

                    sendConnect(out, clientId)
                    val input = DataInputStream(BufferedInputStream(opened.getInputStream()))
                    val connType = input.readUnsignedByte()
                    val connLen = readRemaining(input)
                    val conn = ByteArray(connLen)
                    input.readFully(conn)
                    if (connType ushr 4 != 2 || conn.size < 2 || conn[1].toInt() != 0) {
                        throw IOException("Broker rejected MQTT connection")
                    }

                    val accepted = synchronized(workerLock) {
                        if (!running || generation != workerGeneration.get() ||
                            uriText != requestedUri || clientId != requestedClientId || !isCurrent(out)) false
                        else {
                            connected = true
                            attempting = false
                            lastPingResponseAt = monotonicNow()
                            onState(true, null)
                            true
                        }
                    }
                    if (!accepted) throw ConnectionReplacedException()

                    // Re-subscribe in the configured order on every new socket.
                    subscriptions.forEach { subscribe(out, it) }
                    backoff = timing.retryBaseMs

                    var lastPingAt = monotonicNow()
                    var pingSentAt: Long? = null
                    while (currentCoroutineContext().isActive && running && generation == workerGeneration.get()) {
                        val packetType = readPacket(input)
                        val now = monotonicNow()
                        val pendingPing = pingSentAt
                        if (pendingPing != null && now - pendingPing >= timing.pingTimeoutMs) {
                            throw SocketTimeoutException("MQTT heartbeat timed out waiting for PINGRESP")
                        }
                        if (packetType == 14) throw IOException("MQTT broker disconnected")
                        if (packetType == 13) {
                            pingSentAt = null
                            lastPingResponseAt = now
                        }

                        if (pingSentAt == null && now - lastPingAt >= timing.pingIntervalMs) {
                            writePacket(out, 0xC0, byteArrayOf())
                            pingSentAt = now
                            lastPingAt = now
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    attemptSocket?.let { runCatching { it.close() } }
                    val currentGeneration = synchronized(workerLock) {
                        if (generation == workerGeneration.get()) {
                            connected = false
                            attempting = false
                            lastPingResponseAt = null
                            true
                        } else false
                    }

                    if (currentGeneration) {
                        val failedOutput = connectionOutput
                        if (failedOutput != null) {
                            val wasCurrent = isCurrent(failedOutput)
                            closeConnection(failedOutput)
                            if (running && generation == workerGeneration.get() && wasCurrent) {
                                onState(false, failure.message ?: "MQTT connection lost")
                            }
                        } else if (running && generation == workerGeneration.get()) {
                            onState(false, failure.message ?: "MQTT connection failed")
                        }
                    }

                    if (!running || generation != workerGeneration.get()) break
                    val jitter = if (timing.retryJitterMs == 0L) 0L
                        else Random.nextLong(timing.retryJitterMs + 1L)
                    val nudged = withTimeoutOrNull(backoff + jitter) {
                        reconnectRequests.receive()
                        true
                    } ?: false
                    backoff = if (nudged) timing.retryBaseMs
                        else (backoff * 2L).coerceAtMost(timing.retryMaxMs)
                }
            }
        } finally {
            val thisWorker = currentCoroutineContext()[Job]
            synchronized(workerLock) {
                if (worker === thisWorker) {
                    worker = null
                    connected = false
                    attempting = false
                    lastPingResponseAt = null
                    closeSocket()
                }
            }
        }
    }

    private fun openSocket(uri: URI): Socket {
        val scheme = uri.scheme?.lowercase() ?: throw IOException("MQTT broker URI is missing a scheme")
        val host = uri.host ?: throw IOException("MQTT broker URI is missing a host")
        if (scheme !in setOf("tcp", "ssl", "tls")) throw IOException("Unsupported MQTT scheme: $scheme")
        val port = if (uri.port > 0) uri.port else if (scheme == "ssl" || scheme == "tls") 8883 else 1883
        val raw = Socket()
        connectingSocket = raw
        try {
            raw.tcpNoDelay = true
            raw.keepAlive = true
            raw.connect(InetSocketAddress(host, port), timing.connectTimeoutMs)
            raw.soTimeout = timing.readTimeoutMs

            val opened = if (scheme == "ssl" || scheme == "tls") {
                (SSLSocketFactory.getDefault() as SSLSocketFactory)
                    .createSocket(raw, host, port, true) as SSLSocket
            } else raw
            opened.soTimeout = timing.readTimeoutMs
            opened.tcpNoDelay = true
            opened.keepAlive = true
            if (opened is SSLSocket) opened.startHandshake()
            return opened
        } catch (failure: Exception) {
            runCatching { raw.close() }
            if (connectingSocket === raw) connectingSocket = null
            throw failure
        }
    }

    fun disconnect() {
        val oldWorker = synchronized(workerLock) {
            running = false
            connected = false
            attempting = false
            lastPingResponseAt = null
            workerGeneration.incrementAndGet()
            while (reconnectRequests.tryReceive().isSuccess) { }
            closeSocket()
            worker.also { worker = null }
        }
        oldWorker?.cancel()
        onState(false, null)
    }

    fun publish(topic: String, payload: String): Boolean = publishWithCompletion(topic, payload, null)
    fun publish(topic: String, payload: String, onComplete: (Boolean) -> Unit): Boolean =
        publishWithCompletion(topic, payload, onComplete)

    /** QoS 0 publish bound to the output stream current when the command was accepted. */
    fun publishWithCompletion(topic: String, payload: String, onComplete: ((Boolean) -> Unit)?): Boolean {
        val capturedOutput = output ?: run {
            Log.w("BloodsuckerMqtt", "publish rejected: no active output stream")
            return false
        }
        scope.launch(ioDispatcher) {
            val result = runCatching {
                val topicBytes = topic.toByteArray()
                val body = ByteArrayOutputStream().also { b ->
                    writeUtf(b, topicBytes)
                    b.write(payload.toByteArray())
                }.toByteArray()
                writePacket(capturedOutput, 0x30, body)
            }
            result.onFailure { failure ->
                if (failure is ConnectionReplacedException) {
                    Log.w("BloodsuckerMqtt", "publish dropped: connection replaced before write")
                } else {
                    Log.w("BloodsuckerMqtt", "publish failed: " + failure.javaClass.simpleName + ": " + failure.message)
                    val failedCurrentConnection = isCurrent(capturedOutput)
                    if (failedCurrentConnection) {
                        connected = false
                        lastPingResponseAt = null
                        closeConnection(capturedOutput)
                        if (running) onState(false, failure.message ?: "MQTT publish failed")
                    }
                }
            }
            onComplete?.invoke(result.isSuccess)
        }
        return true
    }

    private fun sendConnect(out: DataOutputStream, clientId: String) {
        val body = ByteArrayOutputStream()
        writeUtf(body, "MQTT".toByteArray())
        body.write(4)
        body.write(2)
        body.write(0)
        body.write(KEEP_ALIVE_SECONDS)
        writeUtf(body, clientId.toByteArray())
        writePacket(out, 0x10, body.toByteArray())
    }

    private fun subscribe(out: DataOutputStream, topic: String) {
        val id = nextId()
        val body = ByteArrayOutputStream()
        body.write(id shr 8)
        body.write(id)
        writeUtf(body, topic.toByteArray())
        body.write(0)
        writePacket(out, 0x82, body.toByteArray())
    }

    /** Returns NO_PACKET only when the socket timed out before a packet began. */
    private fun readPacket(input: DataInputStream): Int {
        val header = try {
            input.readUnsignedByte()
        } catch (_: SocketTimeoutException) {
            return NO_PACKET
        }
        val len = readRemaining(input)
        if (len > MAX_INBOUND_PACKET_BYTES) {
            discardPacket(input, len)
            Log.w("BloodsuckerMqtt", "discarded inbound MQTT packet of $len bytes")
            return header ushr 4
        }
        val body = ByteArray(len)
        input.readFully(body)
        when (header ushr 4) {
            3 -> {
                if (body.size >= 2) {
                    val topicLen = ((body[0].toInt() and 255) shl 8) or (body[1].toInt() and 255)
                    if (topicLen <= body.size - 2) {
                        val topic = body.copyOfRange(2, 2 + topicLen).toString(Charsets.UTF_8)
                        var start = 2 + topicLen
                        if ((header shr 1) and 3 > 0) start += 2
                        if (start <= body.size) {
                            onMessage(topic, body.copyOfRange(start, body.size), header and 1 != 0)
                        }
                    }
                }
            }
            13 -> Unit // PINGRESP; the connection loop enforces its deadline.
        }
        return header ushr 4
    }

    private fun discardPacket(input: DataInputStream, length: Int) {
        val buffer = ByteArray(minOf(length, DISCARD_BUFFER_BYTES))
        var remaining = length
        while (remaining > 0) {
            val count = minOf(remaining, buffer.size)
            input.readFully(buffer, 0, count)
            remaining -= count
        }
    }

    private fun writePacket(out: DataOutputStream, header: Int, body: ByteArray) {
        synchronized(writeLock) {
            if (output !== out) throw ConnectionReplacedException()
            writePacketTo(out, header, body)
        }
    }

    private fun writePacketTo(out: DataOutputStream, header: Int, body: ByteArray) {
        out.write(header)
        var n = body.size
        do {
            var digit = n % 128
            n /= 128
            if (n > 0) digit = digit or 128
            out.write(digit)
        } while (n > 0)
        out.write(body)
        out.flush()
    }

    private fun readRemaining(input: DataInputStream): Int {
        var multiplier = 1
        var value = 0
        var digit: Int
        do {
            digit = input.readUnsignedByte()
            value += (digit and 127) * multiplier
            multiplier *= 128
            if (multiplier > 128 * 128 * 128 * 128) throw IOException("Malformed MQTT length")
        } while (digit and 128 != 0)
        return value
    }

    private fun writeUtf(out: OutputStream, bytes: ByteArray) {
        out.write(bytes.size shr 8)
        out.write(bytes.size)
        out.write(bytes)
    }

    private fun nextId() = packetId.getAndUpdate { if (it >= 65535) 1 else it + 1 }

    private fun installConnection(s: Socket, out: DataOutputStream) {
        synchronized(writeLock) {
            socket = s
            output = out
        }
        connectingSocket = null
    }

    private fun isCurrent(out: DataOutputStream): Boolean = synchronized(writeLock) { output === out }

    private fun closeConnection(out: DataOutputStream) {
        val failedSocket = synchronized(writeLock) {
            if (output !== out) return
            val current = socket
            socket = null
            output = null
            current
        }
        runCatching { failedSocket?.close() }
    }

    private fun closeSocket() {
        val pending = connectingSocket
        connectingSocket = null
        val current = synchronized(writeLock) {
            val s = socket
            socket = null
            output = null
            s
        }
        runCatching { pending?.close() }
        runCatching { current?.close() }
    }

    private fun monotonicNow(): Long = System.nanoTime() / 1_000_000L
}
