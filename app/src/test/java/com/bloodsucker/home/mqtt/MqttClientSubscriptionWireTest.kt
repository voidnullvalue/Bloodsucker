package com.bloodsucker.home.mqtt

import com.bloodsucker.home.data.EsphomeLight
import com.bloodsucker.home.data.EsphomeDiscovery
import com.bloodsucker.home.data.ProjectorH801
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Exercises the production [MqttClient.connect] path against a real local
 * socket. The fake broker records the SUBSCRIBE wire sequence and replays the
 * native retained snapshots before the wildcard replay flood.
 */
class MqttClientSubscriptionWireTest {
    @Test fun garageCommandsUseNonRetainedQosZeroOnTheExistingConnection() {
        val ready = CountDownLatch(1)
        val received = CountDownLatch(2)
        val packets = CopyOnWriteArrayList<Pair<Int, ByteArray>>()
        val broker = FakeBroker { _, input, output ->
            readPolicy(input)
            writePublish(output, "garage/door/state", "CLOSED", retained = true)
            repeat(2) {
                packets += readPacket(input)
                received.countDown()
            }
        }
        val client = MqttClient(CoroutineScope(Dispatchers.IO), { _, _ -> }, { topic, _, retained ->
            if (topic == "garage/door/state" && retained) ready.countDown()
        })
        try {
            client.connect("tcp://127.0.0.1:${broker.port}", "garage-wire-test")
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            for (motion in listOf("OPEN", "CLOSE")) {
                val flushed = CountDownLatch(1)
                assertTrue(client.publish("garage/door/set", motion) { if (it) flushed.countDown() })
                assertTrue(flushed.await(5, TimeUnit.SECONDS))
            }
            assertTrue(received.await(5, TimeUnit.SECONDS))
            assertEquals(listOf("OPEN", "CLOSE"), packets.map { (header, body) ->
                assertEquals(0x30, header)
                val input = DataInputStream(body.inputStream())
                assertEquals("garage/door/set", input.readUTF())
                input.readBytes().decodeToString()
            })
        } finally {
            client.disconnect()
            broker.close()
        }
    }

    private val discoverySubscriptions = listOf(
        "esphome/discover/+", "wled/+/status", "kasa/+/availability",
        "wled/+/v", "wled/+/g", "kasa/+/state",
        "gateway/device/+/switch/state", "matter/+/+/6/0"
    )
    private val expectedSubscriptionOrder =
        listOf(listOf(EsphomeLight.STATE_TOPIC), listOf(EsphomeLight.AVAILABILITY_TOPIC)) +
            ProjectorH801.prioritySubscriptions.map { listOf(it) } +
            EsphomeDiscovery.priorityTopics.map { listOf(it) } +
            discoverySubscriptions.map { listOf(it) } +
            listOf(listOf("#"))

    @Test
    fun keepsExactNativeRetainedSnapshotsEvenWhenWildcardReplayFloodsWithoutThem() {
        val subscriptions = CopyOnWriteArrayList<List<String>>()
        val firstSubscribe = CountDownLatch(1)
        val secondSubscribe = CountDownLatch(1)
        val projectorSubscribes = CountDownLatch(ProjectorH801.prioritySubscriptions.size)
        val wildcardSubscribe = CountDownLatch(1)
        val floodSent = CountDownLatch(1)
        val geoState = CountDownLatch(1)
        val geoAvailability = CountDownLatch(1)
        val projectorRgb = CountDownLatch(1)
        val projectorStatus = CountDownLatch(1)
        val firstFloodMessage = CountDownLatch(1)
        val received = CopyOnWriteArrayList<Received>()

        val broker = FakeBroker { _, input, output ->
            subscriptions += readSubscribe(input).also { firstSubscribe.countDown() }
            writePublish(output, EsphomeLight.STATE_TOPIC, """{"state":"ON","brightness":128,"effect":"Campfire"}""", retained = true)

            subscriptions += readSubscribe(input).also { secondSubscribe.countDown() }
            writePublish(output, EsphomeLight.AVAILABILITY_TOPIC, "online", retained = true)

            ProjectorH801.prioritySubscriptions.forEach { topic ->
                subscriptions += readSubscribe(input).also { projectorSubscribes.countDown() }
                when (topic) {
                    ProjectorH801.RGB_STATE_TOPIC ->
                        writePublish(output, topic, """{"state":"ON","brightness":200,"color":{"r":255,"g":0,"b":10}}""", retained = true)
                    ProjectorH801.STATUS_TOPIC -> writePublish(output, topic, "online", retained = true)
                }
            }

            EsphomeDiscovery.priorityTopics.forEach { _ -> subscriptions += readSubscribe(input) }
            discoverySubscriptions.forEach { filter ->
                subscriptions += readSubscribe(input)
                when (filter) {
                    "esphome/discover/+" -> writePublish(output, "esphome/discover/clock", """{"name":"clock","version":"2026.12"}""", retained = true)
                    "wled/+/status" -> writePublish(output, "wled/abcdef/status", "online", retained = true)
                    "kasa/+/availability" -> writePublish(output, "kasa/aabbccddeeff/availability", "online", retained = true)
                }
            }
            subscriptions += readSubscribe(input).also { wildcardSubscribe.countDown() }
            // The wildcard replay is deliberately flooded without a later native
            // message, mirroring a large retained replay that can miss/delay it.
            repeat(FLOOD_COUNT) { writePublish(output, "flood/$it", "x".repeat(64), retained = true) }
            floodSent.countDown()
            readUntilClosed(input)
        }

        val client = MqttClient(CoroutineScope(Dispatchers.IO), { _, _ -> }, { topic, bytes, retained ->
            received += Received(topic, bytes.toString(Charsets.UTF_8), retained)
            when {
                topic == EsphomeLight.STATE_TOPIC -> geoState.countDown()
                topic == EsphomeLight.AVAILABILITY_TOPIC -> geoAvailability.countDown()
                topic == ProjectorH801.RGB_STATE_TOPIC -> projectorRgb.countDown()
                topic == ProjectorH801.STATUS_TOPIC -> projectorStatus.countDown()
                topic.startsWith("flood/") -> firstFloodMessage.countDown()
            }
        })

        try {
            client.connect("tcp://127.0.0.1:${broker.port}", "wire-test")
            assertTrue("first SUBSCRIBE not observed", firstSubscribe.await(5, TimeUnit.SECONDS))
            assertTrue("second SUBSCRIBE not observed", secondSubscribe.await(5, TimeUnit.SECONDS))
            assertTrue("projector SUBSCRIBEs not observed", projectorSubscribes.await(5, TimeUnit.SECONDS))
            assertTrue("wildcard SUBSCRIBE not observed", wildcardSubscribe.await(5, TimeUnit.SECONDS))
            assertTrue("Geo state not delivered", geoState.await(5, TimeUnit.SECONDS))
            assertTrue("Geo availability not delivered", geoAvailability.await(5, TimeUnit.SECONDS))
            assertTrue("Projector RGB state not delivered", projectorRgb.await(5, TimeUnit.SECONDS))
            assertTrue("Projector status not delivered", projectorStatus.await(5, TimeUnit.SECONDS))
            assertTrue("wildcard flood not sent", floodSent.await(5, TimeUnit.SECONDS))
            assertTrue("wildcard flood not delivered", firstFloodMessage.await(5, TimeUnit.SECONDS))

            assertEquals(expectedSubscriptionOrder, subscriptions.toList())
            val stateIndex = received.indexOfFirst { it.topic == EsphomeLight.STATE_TOPIC }
            val projectorIndex = received.indexOfFirst { it.topic == ProjectorH801.RGB_STATE_TOPIC }
            val floodIndex = received.indexOfFirst { it.topic.startsWith("flood/") }
            assertTrue("Geo retained state was not received", stateIndex >= 0)
            assertTrue("Projector retained state was not received", projectorIndex >= 0)
            assertTrue("Geo retained state must arrive before the wildcard flood", floodIndex > stateIndex)
            assertTrue("Projector retained state must arrive before the wildcard flood", floodIndex > projectorIndex)
            for (topic in listOf("esphome/discover/clock", "wled/abcdef/status", "kasa/aabbccddeeff/availability")) {
                val index = received.indexOfFirst { it.topic == topic }
                assertTrue("$topic must arrive ahead of the wildcard flood", index in 0 until floodIndex)
                assertTrue(received[index].retained)
            }
            assertTrue(received[stateIndex].retained)
            assertEquals("""{"state":"ON","brightness":128,"effect":"Campfire"}""", received[stateIndex].payload)
            assertTrue(received.any { it.topic == EsphomeLight.AVAILABILITY_TOPIC && it.payload == "online" && it.retained })
            assertTrue(received.any { it.topic == ProjectorH801.RGB_STATE_TOPIC && it.payload.contains("\"brightness\":200") && it.retained })
        } finally {
            client.disconnect()
            broker.close()
        }
    }

    @Test
    fun reconnectRepeatsExactNativeBeforeWildcardOnTheSameNewConnection() {
        val connections = CopyOnWriteArrayList<MutableList<List<String>>>()
        val firstConnectionRead = CountDownLatch(1)
        val secondConnectionRead = CountDownLatch(1)
        val secondGeoState = CountDownLatch(1)

        val broker = FakeBroker { index, input, output ->
            val record = CopyOnWriteArrayList<List<String>>()
            connections += record
            record += readPolicy(input)
            if (index == 0) {
                // Read the full policy, then close so the production client
                // retries and must re-issue the subscriptions on a new socket.
                firstConnectionRead.countDown()
            } else {
                writePublish(output, EsphomeLight.STATE_TOPIC, "ON", retained = true)
                secondConnectionRead.countDown()
                readUntilClosed(input)
            }
        }

        val client = MqttClient(CoroutineScope(Dispatchers.IO), { _, _ -> }, { topic, _, _ ->
            if (topic == EsphomeLight.STATE_TOPIC) secondGeoState.countDown()
        })

        try {
            client.connect("tcp://127.0.0.1:${broker.port}", "wire-reconnect-test")
            assertTrue("first connection policy not observed", firstConnectionRead.await(5, TimeUnit.SECONDS))
            assertTrue("reconnect policy not observed", secondConnectionRead.await(10, TimeUnit.SECONDS))
            assertTrue("Geo state not delivered after reconnect", secondGeoState.await(5, TimeUnit.SECONDS))

            assertTrue("reconnect did not happen", connections.size >= 2)
            assertEquals(expectedSubscriptionOrder, connections[0].toList())
            assertEquals(expectedSubscriptionOrder, connections[1].toList())
        } finally {
            client.disconnect()
            broker.close()
        }
    }

    private data class Received(val topic: String, val payload: String, val retained: Boolean)

    /**
     * Minimal MQTT 3.1.1 broker over a loopback socket. It accepts CONNECT and
     * sends CONNACK automatically, then hands the stream to [onClient].
     */
    private class FakeBroker(
        private val onClient: (index: Int, input: DataInputStream, output: DataOutputStream) -> Unit
    ) : Closeable {
        private val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        private val nextIndex = AtomicInteger()
        private val thread = Thread({ acceptLoop() }, "fake-mqtt-broker").apply {
            isDaemon = true
            start()
        }

        val port: Int get() = server.localPort

        private fun acceptLoop() {
            try {
                while (!server.isClosed) {
                    val socket = try { server.accept() } catch (_: IOException) { break }
                    try {
                        val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
                        val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
                        val (header, _) = readPacket(input)
                        check(header ushr 4 == 1) { "expected CONNECT, got type ${header ushr 4}" }
                        writePacket(output, 0x20, byteArrayOf(0, 0))
                        onClient(nextIndex.getAndIncrement(), input, output)
                    } catch (_: IOException) {
                        // Client disconnected; this is expected at test teardown.
                    } finally {
                        runCatching { socket.close() }
                    }
                }
            } catch (_: IOException) {
                // Server socket closed.
            }
        }

        override fun close() {
            runCatching { server.close() }
            thread.join(2_000)
        }
    }

    private companion object {
        const val FLOOD_COUNT = 250

        fun readPolicy(input: DataInputStream): List<List<String>> {
            val policy = mutableListOf<List<String>>()
            var topics: List<String>
            do {
                topics = readSubscribe(input)
                policy += topics
            } while (topics != listOf("#"))
            return policy
        }

        fun readSubscribe(input: DataInputStream): List<String> {
            val (header, body) = readPacket(input)
            check(header ushr 4 == 8) { "expected SUBSCRIBE, got type ${header ushr 4}" }
            var pos = 2 // packet identifier
            val topics = mutableListOf<String>()
            while (pos < body.size) {
                val length = ((body[pos].toInt() and 255) shl 8) or (body[pos + 1].toInt() and 255)
                pos += 2
                topics += body.copyOfRange(pos, pos + length).toString(Charsets.UTF_8)
                pos += length + 1 // requested QoS
            }
            return topics
        }

        fun readPacket(input: DataInputStream): Pair<Int, ByteArray> {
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

        fun writePublish(out: DataOutputStream, topic: String, payload: String, retained: Boolean) {
            val topicBytes = topic.toByteArray(Charsets.UTF_8)
            val payloadBytes = payload.toByteArray(Charsets.UTF_8)
            val body = ByteArrayOutputStream().apply {
                write(topicBytes.size shr 8)
                write(topicBytes.size)
                write(topicBytes)
                write(payloadBytes)
            }.toByteArray()
            writePacket(out, if (retained) 0x31 else 0x30, body)
        }

        fun writePacket(out: DataOutputStream, header: Int, body: ByteArray) {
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

        fun readUntilClosed(input: DataInputStream) {
            try {
                while (true) readPacket(input)
            } catch (_: IOException) {
                // Expected when the client disconnects.
            }
        }
    }
}
