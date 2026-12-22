/*
 * Copyright @ 2026 - Present, 8x8, Inc.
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

import io.kotest.core.spec.IsolationMode
import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.jitsi.config.withNewConfig
import org.jitsi.utils.logging2.createLogger
import org.jitsi.utils.ms
import org.jitsi.utils.secs
import org.jitsi.utils.time.FakeClock
import org.jitsi.videobridge.datachannel.DataChannel
import org.jitsi.videobridge.message.ConnectionStats
import org.jitsi.videobridge.message.EndpointMessage
import org.jitsi.videobridge.message.EndpointStats
import org.jitsi.videobridge.message.ForwardedSourcesMessage
import org.jitsi.videobridge.message.LastNMessage
import org.jitsi.videobridge.message.ReceiverVideoConstraintsMessage
import org.jitsi.videobridge.metrics.VideobridgeMetrics
import org.jitsi.videobridge.util.LogCapture

class EndpointMessageTransportTest : ShouldSpec() {
    override fun isolationMode() = IsolationMode.InstancePerLeaf

    init {
        context("The transcriber ID") {
            should("be the value clients match on") {
                // The bridge's transcription results carry it as from, and lib-jitsi-meet compares it as a literal.
                Conference.TRANSCRIBER_ID shouldBe "transcriber"
            }
        }
        context("Forwarding a broadcast endpoint message") {
            should("forward it with the sender's ID as from, overwriting a from set by the sender") {
                val (conference, transport) = setup("abcdef01")
                val message = EndpointMessage("").apply { from = Conference.TRANSCRIBER_ID }

                transport.endpointMessage(message)

                verify(exactly = 1) { conference.sendMessage(message, any(), true) }
                message.from shouldBe "abcdef01"
            }
            should("drop it when the sender's ID is the transcriber ID") {
                val (conference, transport) = setup(Conference.TRANSCRIBER_ID)

                transport.endpointMessage(EndpointMessage(""))

                verify(exactly = 0) { conference.sendMessage(any(), any(), any()) }
            }
        }
        context("Forwarding a 1:1 endpoint message") {
            should("send it to the target with the sender's ID as from") {
                val (conference, transport) = setup("abcdef01")
                val target = mockk<Endpoint>(relaxed = true)
                every { conference.getEndpoint("abcdef02") } returns target
                val message = EndpointMessage("abcdef02")

                transport.endpointMessage(message)

                verify(exactly = 1) { target.sendMessage(message) }
                message.from shouldBe "abcdef01"
            }
            should("drop it when the sender's ID is the transcriber ID") {
                val (conference, transport) = setup(Conference.TRANSCRIBER_ID)
                val target = mockk<Endpoint>(relaxed = true)
                every { conference.getEndpoint("abcdef02") } returns target

                transport.endpointMessage(EndpointMessage("abcdef02"))

                verify(exactly = 0) { target.sendMessage(any()) }
            }
        }
        context("Messages from a visitor endpoint") {
            should("not be forwarded, and be logged once for each kind of message") {
                LogCapture(EndpointMessageTransport::class.java.name).use { log ->
                    val (conference, transport) = setup("abcdef01", visitor = true)
                    val target = mockk<Endpoint>(relaxed = true)
                    every { conference.getEndpoint("abcdef02") } returns target

                    repeat(5) { transport.endpointMessage(EndpointMessage("")) }
                    repeat(5) { transport.endpointMessage(EndpointMessage("abcdef02")) }
                    repeat(5) { transport.endpointStats(EndpointStats()) }

                    verify(exactly = 0) { conference.sendMessage(any(), any(), any()) }
                    verify(exactly = 0) { target.sendMessage(any()) }
                    Regex("Not forwarding endpoint message from visitor endpoint").findAll(log.text).count() shouldBe 1
                    Regex("Not forwarding endpoint stats from visitor endpoint").findAll(log.text).count() shouldBe 1
                }
            }
        }
        context("The rate limits for forwarded messages") {
            val limits = "videobridge.endpoint-message-rate-limit { enabled = true, " +
                "broadcast { rate = 10, burst = 20 }, one-to-one { rate = 10, burst = 30 } }"

            should("drop the broadcast messages above the burst, and allow more at the rate") {
                withNewConfig(limits) {
                    val clock = FakeClock()
                    val (conference, transport) = setup("abcdef01", clock)
                    val metricBefore = VideobridgeMetrics.endpointMessagesRateLimited.get()

                    repeat(25) { transport.endpointMessage(EndpointMessage("")) }
                    verify(exactly = 20) { conference.sendMessage(any(), any(), true) }

                    // 10 messages per second: one more message after 101 ms.
                    clock.elapse(101.ms)
                    repeat(2) { transport.endpointMessage(EndpointMessage("")) }
                    verify(exactly = 21) { conference.sendMessage(any(), any(), true) }

                    transport.rateLimitedSummary() shouldBe
                        "Did not forward messages from this endpoint above the rate limit: broadcast=6, " +
                        "EndpointStats=0, 1:1=0."
                    transport.debugState["rate_limited_broadcast"].asLong() shouldBe 6
                    transport.debugState["rate_limited_endpoint_stats"].asLong() shouldBe 0
                    transport.debugState["rate_limited_one_to_one"].asLong() shouldBe 0
                    VideobridgeMetrics.endpointMessagesRateLimited.get() - metricBefore shouldBe 6
                }
            }
            should("apply the broadcast settings to EndpointStats, in a separate bucket") {
                withNewConfig(limits) {
                    val (conference, transport) = setup("abcdef01", FakeClock())

                    repeat(25) { transport.endpointMessage(EndpointMessage("")) }
                    verify(exactly = 20) { conference.sendMessage(any(), any(), true) }

                    // The broadcast bucket is empty, and the EndpointStats bucket is still full.
                    repeat(25) { transport.endpointStats(EndpointStats()) }
                    verify(exactly = 40) { conference.sendMessage(any(), any(), true) }

                    transport.rateLimitedSummary() shouldBe
                        "Did not forward messages from this endpoint above the rate limit: broadcast=5, " +
                        "EndpointStats=5, 1:1=0."
                    transport.debugState["rate_limited_endpoint_stats"].asLong() shouldBe 5
                }
            }
            should("apply a separate limit to 1:1 messages") {
                withNewConfig(limits) {
                    val clock = FakeClock()
                    val (conference, transport) = setup("abcdef01", clock)
                    val target = mockk<Endpoint>(relaxed = true)
                    every { conference.getEndpoint("abcdef02") } returns target

                    repeat(35) { transport.endpointMessage(EndpointMessage("abcdef02")) }
                    verify(exactly = 30) { target.sendMessage(any()) }

                    // The broadcast bucket is still full.
                    repeat(20) { transport.endpointMessage(EndpointMessage("")) }
                    verify(exactly = 20) { conference.sendMessage(any(), any(), true) }

                    transport.rateLimitedSummary() shouldBe
                        "Did not forward messages from this endpoint above the rate limit: broadcast=0, " +
                        "EndpointStats=0, 1:1=5."
                }
            }
            should("keep the limits of two senders apart") {
                withNewConfig(limits) {
                    val clock = FakeClock()
                    val (conference1, transport1) = setup("abcdef01", clock)
                    val (conference2, transport2) = setup("abcdef02", clock)

                    repeat(25) { transport1.endpointMessage(EndpointMessage("")) }
                    repeat(5) { transport2.endpointMessage(EndpointMessage("")) }

                    verify(exactly = 20) { conference1.sendMessage(any(), any(), true) }
                    verify(exactly = 5) { conference2.sendMessage(any(), any(), true) }
                    transport2.rateLimitedSummary() shouldBe null
                }
            }
            should("log the first message above the limit, then the count at most once a minute") {
                withNewConfig(limits) {
                    LogCapture(EndpointMessageTransport::class.java.name).use { log ->
                        val clock = FakeClock()
                        val (_, transport) = setup("abcdef01", clock)

                        repeat(25) { transport.endpointMessage(EndpointMessage("")) }
                        Regex("above the rate limit").findAll(log.text).count() shouldBe 1
                        log.text shouldContain "Not forwarding broadcast messages from this endpoint above the " +
                            "rate limit (rate=10.0/s, burst=20)."

                        // Less than a minute later: no new line.
                        clock.elapse(59.secs)
                        repeat(25) { transport.endpointMessage(EndpointMessage("")) }
                        Regex("above the rate limit").findAll(log.text).count() shouldBe 1

                        // A minute after the first line: one line with the count since that line.
                        clock.elapse(2.secs)
                        repeat(25) { transport.endpointMessage(EndpointMessage("")) }
                        Regex("above the rate limit").findAll(log.text).count() shouldBe 2
                        log.text shouldContain "Did not forward 10 broadcast messages from this endpoint above the " +
                            "rate limit in the last 61 s (11 in total)."
                    }
                }
            }
            should("still handle the messages for the bridge when a bucket is empty") {
                withNewConfig(limits) {
                    val endpoint = mockk<Endpoint>(relaxed = true)
                    val (_, transport) = setup("abcdef01", FakeClock(), endpoint)

                    repeat(25) { transport.endpointMessage(EndpointMessage("")) }
                    repeat(35) { transport.endpointMessage(EndpointMessage("abcdef02")) }
                    repeat(25) { transport.endpointStats(EndpointStats()) }
                    // Make sure that every bucket is empty.
                    transport.debugState["rate_limited_broadcast"].asLong() shouldBe 5
                    transport.debugState["rate_limited_one_to_one"].asLong() shouldBe 5
                    transport.debugState["rate_limited_endpoint_stats"].asLong() shouldBe 5

                    val constraints = ReceiverVideoConstraintsMessage(lastN = 3)
                    transport.receiverVideoConstraints(constraints)
                    transport.lastN(LastNMessage(5))

                    verify(exactly = 1) { endpoint.setBandwidthAllocationSettings(constraints) }
                    verify(exactly = 1) { endpoint.setLastN(5) }
                }
            }
            should("not drop messages when the limits are disabled") {
                withNewConfig("videobridge.endpoint-message-rate-limit.enabled = false") {
                    val (conference, transport) = setup("abcdef01", FakeClock())

                    repeat(1000) { transport.endpointMessage(EndpointMessage("")) }

                    verify(exactly = 1000) { conference.sendMessage(any(), any(), true) }
                    transport.rateLimitedSummary() shouldBe null
                }
            }
            listOf(
                "broadcast { rate = 0, burst = 20 }, one-to-one { rate = 10, burst = 0 }",
                "broadcast { rate = fast, burst = 20 }, one-to-one { rate = 10, burst = many }"
            ).forEach { settings ->
                should("not limit a kind of message when its configuration is not valid: $settings") {
                    withNewConfig("videobridge.endpoint-message-rate-limit { enabled = true, $settings }") {
                        val (conference, transport) = setup("abcdef01", FakeClock())
                        val target = mockk<Endpoint>(relaxed = true)
                        every { conference.getEndpoint("abcdef02") } returns target

                        repeat(100) { transport.endpointMessage(EndpointMessage("")) }
                        repeat(100) { transport.endpointStats(EndpointStats()) }
                        repeat(100) { transport.endpointMessage(EndpointMessage("abcdef02")) }

                        verify(exactly = 200) { conference.sendMessage(any(), any(), true) }
                        verify(exactly = 100) { target.sendMessage(any()) }
                    }
                }
            }
            should("not limit messages when enabled cannot be read") {
                withNewConfig("videobridge.endpoint-message-rate-limit.enabled = sometimes") {
                    val (conference, transport) = setup("abcdef01", FakeClock())

                    repeat(1000) { transport.endpointMessage(EndpointMessage("")) }

                    verify(exactly = 1000) { conference.sendMessage(any(), any(), true) }
                }
            }
            should("allow the default bursts and rates") {
                val clock = FakeClock()
                val (conference, transport) = setup("abcdef01", clock)
                val target = mockk<Endpoint>(relaxed = true)
                every { conference.getEndpoint("abcdef02") } returns target

                repeat(300) { transport.endpointMessage(EndpointMessage("")) }
                verify(exactly = 250) { conference.sendMessage(any(), any(), true) }
                repeat(1100) { transport.endpointMessage(EndpointMessage("abcdef02")) }
                verify(exactly = 1000) { target.sendMessage(any()) }

                clock.elapse(1.secs)
                repeat(100) { transport.endpointMessage(EndpointMessage("")) }
                verify(exactly = 300) { conference.sendMessage(any(), any(), true) }
                repeat(400) { transport.endpointMessage(EndpointMessage("abcdef02")) }
                verify(exactly = 1300) { target.sendMessage(any()) }
            }
        }
        context("An incoming message that cannot be parsed") {
            should("not be quoted in the log") {
                LogCapture(EndpointMessageTransport::class.java.name).use { log ->
                    val (_, transport) = setup("abcdef01")
                    val secret = "SECRET-WORDS-31415"

                    transport.onMessage(
                        null,
                        """{"colibriClass":"EndpointMessage","msgPayload":{"name":"a","text":"$secret"}}"""
                    )

                    transport.onMessage(null, "$secret and more")

                    log.text shouldContain "Invalid message received"
                    log.text shouldNotContain secret
                }
            }
        }
        context("Messages that the data channel does not accept") {
            val (_, transport) = setup("abcdef01")
            // The transport keeps only a weak reference to the data channel.
            val dataChannel = mockk<DataChannel>(relaxed = true) {
                every { isReady } returns true
                every { sendString(any()) } returns true
            }
            transport.setDataChannel(dataChannel)

            should("not be reported when the data channel accepts every message") {
                transport.sendMessage(ConnectionStats(1000))
                verify(exactly = 1) { dataChannel.sendString(match { it.contains(ConnectionStats.TYPE) }) }
                transport.droppedMessagesSummary() shouldBe null
            }
            should("be counted by type, and not as sent") {
                transport.sendMessage(ConnectionStats(1000))
                every { dataChannel.sendString(any()) } returns false
                repeat(3) { transport.sendMessage(ConnectionStats(1000)) }
                transport.sendMessage(ForwardedSourcesMessage(emptyList()))

                transport.droppedMessagesSummary() shouldBe
                    "The data channel did not accept 4 messages, by type: {ConnectionStats=3, ForwardedSourcesMessage=1}"
                val debugState = transport.debugState
                debugState["data_channel_dropped_counts"]["ConnectionStats"].asLong() shouldBe 3
                debugState["data_channel_dropped_counts"]["ForwardedSourcesMessage"].asLong() shouldBe 1
                debugState["sent_counts"]["ConnectionStats"].asLong() shouldBe 1
                debugState["sent_counts"].has("ForwardedSourcesMessage") shouldBe false
            }
        }
    }

    private fun setup(
        endpointId: String,
        clock: FakeClock = FakeClock(),
        endpoint: Endpoint = mockk(relaxed = true),
        visitor: Boolean = false
    ): Pair<Conference, EndpointMessageTransport> {
        val conference = mockk<Conference>(relaxed = true) {
            every { isExpired } returns false
            every { localEndpoints } returns emptyList()
        }
        every { endpoint.id } returns endpointId
        every { endpoint.visitor } returns visitor
        every { endpoint.conference } returns conference

        return conference to EndpointMessageTransport(endpoint, mockk(relaxed = true), createLogger(), clock)
    }
}
