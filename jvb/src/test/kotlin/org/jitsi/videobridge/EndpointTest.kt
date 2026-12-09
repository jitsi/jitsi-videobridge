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

import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.mockk
import org.jitsi.ConfigTest
import org.jitsi.nlj.MediaSourceDesc
import org.jitsi.nlj.PacketInfo
import org.jitsi.nlj.RtpEncodingDesc
import org.jitsi.nlj.VideoType
import org.jitsi.nlj.rtp.AudioRtpPacket
import org.jitsi.utils.MediaType
import org.jitsi.videobridge.relay.AudioSourceDesc
import org.jxmpp.jid.impl.JidCreate

class EndpointTest : ConfigTest() {
    private val videobridge = mockk<Videobridge>(relaxed = true)
    private val name = JidCreate.entityBareFrom("roomName@somedomain.com")

    init {
        context("Audio SSRC rewriting in the send pre-processor") {
            should("rewrite audio from a signaled source") {
                withEndpoints { preProcess ->
                    val packetInfo = preProcess(audioPacketInfo(NAMED_SSRC))
                    packetInfo.shouldNotBeNull()
                    (packetInfo.packet as AudioRtpPacket).ssrc shouldNotBe NAMED_SSRC
                }
            }
            should("drop audio from a source with no name") {
                withEndpoints { preProcess ->
                    preProcess(audioPacketInfo(UNNAMED_SSRC)).shouldBeNull()
                }
            }
            should("drop audio from an SSRC that was not signaled") {
                withEndpoints { preProcess ->
                    preProcess(audioPacketInfo(UNKNOWN_SSRC)).shouldBeNull()
                }
            }
        }
        context("Video types of sources that are not signaled") {
            should("be cached") {
                withSender { sender ->
                    sender.setVideoType("sender-v0", VideoType.CAMERA)
                    sender.hasVideoAvailable() shouldBe true
                }
            }
            should("evict the oldest name and cache the new one at the limit") {
                withSender { sender ->
                    repeat(AbstractEndpoint.MAX_CACHED_VIDEO_TYPES) {
                        sender.setVideoType("sender-x$it", VideoType.DESKTOP)
                    }
                    sender.setVideoType("sender-new", VideoType.NONE)
                    sender.mediaSources = arrayOf(
                        videoSource("sender-x0", 5000L),
                        videoSource("sender-x1", 5001L),
                        videoSource("sender-new", 5002L)
                    )
                    sender.mediaSources.map { it.videoType } shouldBe
                        listOf(VideoType.CAMERA, VideoType.DESKTOP, VideoType.NONE)
                }
            }
            should("still be updated for a cached name when the limit is reached") {
                withSender { sender ->
                    repeat(AbstractEndpoint.MAX_CACHED_VIDEO_TYPES) {
                        sender.setVideoType("sender-x$it", VideoType.NONE)
                    }
                    sender.setVideoType("sender-x0", VideoType.CAMERA)
                    sender.hasVideoAvailable() shouldBe true
                }
            }
        }
        context("Video types of signaled sources") {
            should("evict the oldest type when signaled sources fill the cache") {
                withSender { sender ->
                    repeat(AbstractEndpoint.MAX_CACHED_VIDEO_TYPES + 1) {
                        val source = videoSource("sender-s$it", 5000L + it)
                        sender.mediaSources = arrayOf(source)
                        sender.setVideoType(source.sourceName, VideoType.NONE)
                        sender.mediaSources = emptyArray()
                    }
                    sender.mediaSources = arrayOf(videoSource("sender-s0", 6000L))
                    sender.mediaSources.single().videoType shouldBe VideoType.CAMERA
                    sender.mediaSources = emptyArray()
                    sender.setVideoType("sender-v0", VideoType.CAMERA)
                    sender.hasVideoAvailable() shouldBe true
                }
            }
            should("carry the type over when a source changes its primary SSRC") {
                withSender { sender ->
                    sender.mediaSources = arrayOf(videoSource("sender-v0", 5000L))
                    sender.setVideoType("sender-v0", VideoType.DESKTOP)
                    sender.mediaSources = arrayOf(videoSource("sender-v0", 5001L))
                    sender.mediaSources.single().videoType shouldBe VideoType.DESKTOP
                }
            }
            should("keep the type when a source is removed and added again") {
                withSender { sender ->
                    sender.mediaSources = arrayOf(videoSource("sender-v1", 5000L))
                    sender.setVideoType("sender-v1", VideoType.DESKTOP)
                    sender.mediaSources = emptyArray()
                    sender.mediaSources = arrayOf(videoSource("sender-v1", 5001L))
                    sender.mediaSources.single().videoType shouldBe VideoType.DESKTOP
                }
            }
            should("preserve a pending video type when another source is removed") {
                withSender { sender ->
                    sender.mediaSources = arrayOf(videoSource("sender-v0", 5000L))
                    sender.setVideoType("sender-v0", VideoType.NONE)
                    sender.setVideoType("sender-v1", VideoType.DESKTOP)
                    sender.mediaSources = emptyArray()
                    sender.mediaSources = arrayOf(videoSource("sender-v1", 5001L))
                    sender.mediaSources.single().videoType shouldBe VideoType.DESKTOP
                }
            }
        }
    }

    /**
     * Creates a conference with a sender and a receiver that uses SSRC rewriting, and calls [block] with the
     * receiver's send pre-processor.
     */
    private fun withEndpoints(block: ((PacketInfo) -> PacketInfo?) -> Unit) {
        val conference = Conference(videobridge, "id", name, null, false)
        try {
            val sender = conference.createLocalEndpoint("sender", true, false, false, false, false, false, false)
            val receiver = conference.createLocalEndpoint("receiver", true, true, false, false, false, false, false)

            sender.addReceiveSsrc(NAMED_SSRC, MediaType.AUDIO)
            sender.addReceiveSsrc(UNNAMED_SSRC, MediaType.AUDIO)
            sender.audioSources = listOf(
                AudioSourceDesc(NAMED_SSRC, "sender", "sender-a0"),
                AudioSourceDesc(UNNAMED_SSRC, "sender", null)
            )

            block(receiver.transceiver.rtpSender.preProcesor!!)
        } finally {
            conference.expire()
        }
    }

    /** Creates a conference with one endpoint that has no sources signaled, and calls [block] with it. */
    private fun withSender(block: (Endpoint) -> Unit) {
        val conference = Conference(videobridge, "id", name, null, false)
        try {
            block(conference.createLocalEndpoint("sender", true, false, false, false, false, false, false))
        } finally {
            conference.expire()
        }
    }

    private fun videoSource(name: String, ssrc: Long) =
        MediaSourceDesc(arrayOf(RtpEncodingDesc(ssrc, 0)), "sender", name)

    private fun audioPacketInfo(ssrc: Long): PacketInfo {
        val buffer = ByteArray(28)
        val packet = AudioRtpPacket(buffer, 0, buffer.size).apply {
            version = 2
            this.ssrc = ssrc
            sequenceNumber = 1
            timestamp = 960
        }
        return PacketInfo(packet)
    }

    companion object {
        private const val NAMED_SSRC = 1111L
        private const val UNNAMED_SSRC = 2222L
        private const val UNKNOWN_SSRC = 3333L
    }
}
