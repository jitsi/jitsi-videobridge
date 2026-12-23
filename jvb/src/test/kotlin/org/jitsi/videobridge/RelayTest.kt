/*
 * Copyright @ 2026 - present 8x8, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.jitsi.videobridge

import io.kotest.matchers.longs.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import org.ice4j.util.Buffer
import org.jitsi.ConfigTest
import org.jitsi.nlj.util.BufferPool
import org.jitsi.utils.logging2.LoggerImpl
import org.jitsi.utils.mins
import org.jitsi.utils.secs
import org.jitsi.utils.time.FakeClock
import org.jitsi.videobridge.dcsctp.DcSctpTransport
import org.jitsi.videobridge.relay.Relay
import org.jitsi.videobridge.websocket.ColibriWebSocket
import org.jxmpp.jid.impl.JidCreate
import java.time.Instant

class RelayTest : ConfigTest() {
    private val videobridge = mockk<Videobridge>(relaxed = true)

    init {
        val name = JidCreate.entityBareFrom("roomName@somedomain.com")

        context("Expiring a relay on its own") {
            // The entity expiration timeout is 1 minute by default, and ICE gets 2 minutes to connect.
            should("not expire a relay whose ICE has not connected yet, until the connect timeout") {
                val clock = FakeClock()
                val conference = Conference(videobridge, "id", name, null, false, clock)
                val relay = Relay("relay-id", conference, LoggerImpl("test"), "mesh-id", true, true, clock)
                try {
                    relay.shouldExpire() shouldBe false
                    clock.elapse(119.secs)
                    relay.shouldExpire() shouldBe false
                    clock.elapse(2.secs)
                    relay.shouldExpire() shouldBe true
                } finally {
                    relay.expire()
                    conference.expire()
                }
            }
            should("not expire a relay while its peer keeps answering ICE consent checks, even without media") {
                val clock = FakeClock()
                val conference = Conference(videobridge, "id", name, null, false, clock)
                val relay = Relay("relay-id", conference, LoggerImpl("test"), "mesh-id", true, true, clock)
                try {
                    repeat(100) {
                        clock.elapse(15.secs)
                        relay.transceiver.packetIOActivity.lastIceActivityInstant = clock.instant()
                        relay.shouldExpire() shouldBe false
                    }
                } finally {
                    relay.expire()
                    conference.expire()
                }
            }
            listOf(
                "SRTP" to { time: Instant -> rtpPacket(time) },
                "DTLS" to { time: Instant -> dtlsPacket(time) }
            ).forEach { (kind, packet) ->
                should("not expire a relay while its peer keeps sending $kind, though consent is not refreshed") {
                    val clock = FakeClock()
                    val conference = Conference(videobridge, "id", name, null, false, clock)
                    val relay = Relay("relay-id", conference, LoggerImpl("test"), "mesh-id", true, true, clock)
                    try {
                        // Consent was refreshed when ICE connected, and every later check got a 403.
                        val consent = clock.instant()
                        relay.transceiver.packetIOActivity.lastIceActivityInstant = consent
                        repeat(20) {
                            clock.elapse(15.secs)
                            relay.shouldExpire() shouldBe false
                            relay.iceTransport.incomingDataHandler!!.dataReceived(packet(clock.instant()))
                        }
                        // The packets don't reach the transceiver, so only the relay's own timestamp kept it.
                        relay.transceiver.packetIOActivity.lastIncomingActivityInstant shouldBe consent

                        clock.elapse(59.secs)
                        relay.shouldExpire() shouldBe false
                        clock.elapse(2.secs)
                        relay.shouldExpire() shouldBe true
                    } finally {
                        relay.expire()
                        conference.expire()
                    }
                }
            }
            should("not expire a relay while its peer talks on the WebSocket, though consent is not refreshed") {
                val clock = FakeClock()
                val conference = Conference(videobridge, "id", name, null, false, clock)
                val relay = Relay("relay-id", conference, LoggerImpl("test"), "mesh-id", true, true, clock)
                val webSocket = mockk<ColibriWebSocket>(relaxed = true)
                try {
                    // Consent was refreshed when ICE connected, and every later check got a 403. No media flows.
                    val consent = clock.instant()
                    relay.transceiver.packetIOActivity.lastIceActivityInstant = consent
                    val transport = relay.getMessageTransport()
                    transport.webSocketConnected(webSocket)
                    repeat(20) {
                        clock.elapse(15.secs)
                        relay.shouldExpire() shouldBe false
                        if (it % 2 == 0) {
                            transport.webSocketTextReceived(webSocket, "{\"colibriClass\":\"ClientHello\"}")
                        } else {
                            transport.webSocketPongReceived(webSocket)
                        }
                    }
                    relay.transceiver.packetIOActivity.lastIncomingActivityInstant shouldBe consent

                    clock.elapse(59.secs)
                    relay.shouldExpire() shouldBe false
                    clock.elapse(2.secs)
                    relay.shouldExpire() shouldBe true
                } finally {
                    relay.expire()
                    conference.expire()
                }
            }
            should("expire a relay whose ICE never connects, though its peer talks on the WebSocket") {
                val clock = FakeClock()
                val conference = Conference(videobridge, "id", name, null, false, clock)
                val relay = Relay("relay-id", conference, LoggerImpl("test"), "mesh-id", true, true, clock)
                val webSocket = mockk<ColibriWebSocket>(relaxed = true)
                try {
                    val transport = relay.getMessageTransport()
                    transport.webSocketConnected(webSocket)
                    repeat(8) {
                        clock.elapse(15.secs)
                        relay.shouldExpire() shouldBe false
                        transport.webSocketPongReceived(webSocket)
                    }
                    // 120 seconds after creation, ICE has not connected.
                    clock.elapse(1.secs)
                    relay.shouldExpire() shouldBe true
                } finally {
                    relay.expire()
                    conference.expire()
                }
            }
            should("count a packet without a receive time as received when it is handled") {
                val clock = FakeClock()
                val conference = Conference(videobridge, "id", name, null, false, clock)
                val relay = Relay("relay-id", conference, LoggerImpl("test"), "mesh-id", true, true, clock)
                try {
                    clock.elapse(5.mins)
                    relay.iceTransport.incomingDataHandler!!.dataReceived(rtpPacket(null))
                    relay.lastIncomingActivity shouldBe clock.instant()
                } finally {
                    relay.expire()
                    conference.expire()
                }
            }
            should("set an SCTP heartbeat interval of at most half the inactivity timeout") {
                DcSctpTransport.DEFAULT_SOCKET_OPTIONS.heartbeatInterval shouldBeLessThanOrEqual
                    VideobridgeExpireThreadConfig.config.inactivityTimeout.toMillis() / 2
            }
            should("expire a relay whose peer has gone quiet for the inactivity timeout") {
                val clock = FakeClock()
                val conference = Conference(videobridge, "id", name, null, false, clock)
                val relay = Relay("relay-id", conference, LoggerImpl("test"), "mesh-id", true, true, clock)
                try {
                    clock.elapse(5.mins)
                    relay.transceiver.packetIOActivity.lastIceActivityInstant = clock.instant()
                    relay.shouldExpire() shouldBe false

                    clock.elapse(59.secs)
                    relay.shouldExpire() shouldBe false
                    clock.elapse(2.secs)
                    relay.shouldExpire() shouldBe true
                } finally {
                    relay.expire()
                    conference.expire()
                }
            }
            should("expire only once") {
                val clock = FakeClock()
                val conference = Conference(videobridge, "id", name, null, false, clock)
                val relay = conference.createRelay("relay-id", "mesh-id", true, true)
                try {
                    relay.expire() shouldBe true
                    conference.getRelay("relay-id") shouldBe null
                    // A second call (colibri, the conference and the expire thread can race) must be a no-op.
                    relay.expire() shouldBe false
                } finally {
                    conference.expire()
                }
            }
        }
    }

    /** An RTP packet from an SSRC the relay doesn't know, so the relay drops it. */
    private fun rtpPacket(receivedTime: Instant?): Buffer {
        val bytes = BufferPool.getBuffer(1500)
        bytes.fill(0, 0, 12)
        bytes[0] = 0x80.toByte()
        bytes[1] = 111
        return Buffer(bytes, 0, 12, receivedTime)
    }

    /** A DTLS application data record, as SCTP arrives. The relay has no DTLS session, so it only queues it. */
    private fun dtlsPacket(receivedTime: Instant): Buffer {
        val bytes = BufferPool.getBuffer(1500)
        bytes.fill(0, 0, 13)
        bytes[0] = 23
        bytes[1] = 0xfe.toByte()
        bytes[2] = 0xfd.toByte()
        return Buffer(bytes, 0, 13, receivedTime)
    }
}
