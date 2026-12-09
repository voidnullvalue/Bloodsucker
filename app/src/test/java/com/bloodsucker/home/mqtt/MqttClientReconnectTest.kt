package com.bloodsucker.home.mqtt

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MqttClientReconnectTest {
    @Test
    fun repeatedConnectDoesNotReplaceAHealthyConnection() {
        val connected = CountDownLatch(1)
        val broker = FakeBroker { _, socket, input, _ ->
            readUntilClosed(socket, input)
        }
        val client = MqttClient(CoroutineScope(SupervisorJob() + Dispatchers.IO), { isConnected, _ ->
            if (isConnected) connected.countDown()
        }, { _, _, _ -> })

        try {
            val uri = "tcp://127.0.0.1:" + broker.port
            client.connect(uri, "idempotent-test")
            assertTrue("initial MQTT connection was not established", connected.await(3, TimeUnit.SECONDS))

            client.connect(uri, "idempotent-test")
            Thread.sleep(250)

            assertEquals("connect() restarted an already healthy socket", 1, broker.connectionCount)
        } finally {
            client.disconnect()
            broker.close()
        }
    }

    @Test
    fun reconnectNowRetiresTheSocketAndWakesTheRetryWorkerImmediately() {
        val firstConnected = CountDownLatch(1)
        val secondConnected = CountDownLatch(1)
        val broker = FakeBroker { _, socket, input, _ ->
            readUntilClosed(socket, input)
        }
        val connectionNumber = AtomicInteger()
        val client = MqttClient(CoroutineScope(SupervisorJob() + Dispatchers.IO), { isConnected, _ ->
            if (isConnected) {
                if (connectionNumber.incrementAndGet() == 1) firstConnected.countDown()
                else secondConnected.countDown()
            }
        }, { _, _, _ -> })

        try {
            client.connect("tcp://127.0.0.1:" + broker.port, "network-change-test")
            assertTrue("initial connection was not established", firstConnected.await(3, TimeUnit.SECONDS))

            client.reconnectNow()

            assertTrue("network change did not trigger an immediate reconnect", secondConnected.await(3, TimeUnit.SECONDS))
            assertTrue("broker did not receive a replacement connection", broker.connectionCount >= 2)
        } finally {
            client.disconnect()
            broker.close()
        }
    }

    @Test
    fun missingPingResponseRetiresHalfOpenSocketAndReconnects() {
        val firstPing = CountDownLatch(1)
        val secondConnection = CountDownLatch(1)
        val broker = FakeBroker { index, socket, input, _ ->
            if (index == 1) secondConnection.countDown()
            readUntilClosed(socket, input) { header, _ ->
                if (header ushr 4 == 12) firstPing.countDown() // Deliberately omit PINGRESP.
            }
        }
        val timing = MqttTiming(
            connectTimeoutMs = 500,
            readTimeoutMs = 50,
            pingIntervalMs = 100,
            pingTimeoutMs = 200,
            retryBaseMs = 50,
            retryMaxMs = 100,
            retryJitterMs = 0
        )
        val client = MqttClient(CoroutineScope(SupervisorJob() + Dispatchers.IO), { _, _ -> },
            { _, _, _ -> }, timing = timing)

        try {
            client.connect("tcp://127.0.0.1:" + broker.port, "heartbeat-test")

            assertTrue("client never sent its MQTT heartbeat", firstPing.await(3, TimeUnit.SECONDS))
            assertTrue("client kept a half-open socket after a missing PINGRESP",
                secondConnection.await(3, TimeUnit.SECONDS))
        } finally {
            client.disconnect()
            broker.close()
        }
    }

    private inner class FakeBroker(
        private val onClient: (Int, Socket, DataInputStream, DataOutputStream) -> Unit
    ) : Closeable {
        private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        private val accepted = AtomicInteger()
        private val thread = Thread({ acceptLoop() }, "mqtt-reconnect-test-broker").apply {
            isDaemon = true
            start()
        }

        val port: Int get() = server.localPort
        val connectionCount: Int get() = accepted.get()

        private fun acceptLoop() {
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (_: IOException) { break }
                val index = accepted.getAndIncrement()
                try {
                    socket.soTimeout = 2_000
                    val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
                    val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
                    val (header, _) = readPacket(input)
                    check(header ushr 4 == 1) { "expected MQTT CONNECT" }
                    writePacket(output, 0x20, byteArrayOf(0, 0))
                    socket.soTimeout = 500
                    onClient(index, socket, input, output)
                } catch (_: IOException) {
                    // Socket closure is the expected signal when a client reconnects.
                } finally {
                    runCatching { socket.close() }
                }
            }
        }

        override fun close() {
            runCatching { server.close() }
            thread.join(1_000)
        }
    }

    private fun readUntilClosed(
        socket: Socket,
        input: DataInputStream,
        onPacket: (Int, ByteArray) -> Unit = { _, _ -> }
    ) {
        while (!socket.isClosed) {
            try {
                val (header, body) = readPacket(input)
                onPacket(header, body)
            } catch (_: SocketTimeoutException) {
                // Keep waiting for the client to close or send another packet.
            } catch (_: IOException) {
                break
            }
        }
    }

    private fun readPacket(input: DataInputStream): Pair<Int, ByteArray> {
        val header = input.readUnsignedByte()
        var multiplier = 1
        var length = 0
        var digit: Int
        do {
            digit = input.readUnsignedByte()
            length += (digit and 127) * multiplier
            multiplier *= 128
        } while (digit and 128 != 0)
        val body = ByteArray(length)
        input.readFully(body)
        return header to body
    }

    private fun writePacket(out: DataOutputStream, header: Int, body: ByteArray) {
        out.write(header)
        var remaining = body.size
        do {
            var digit = remaining % 128
            remaining /= 128
            if (remaining > 0) digit = digit or 128
            out.write(digit)
        } while (remaining > 0)
        out.write(body)
        out.flush()
    }
}
