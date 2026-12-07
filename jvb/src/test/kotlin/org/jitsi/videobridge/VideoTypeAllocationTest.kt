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

import io.kotest.assertions.nondeterministic.eventually
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import org.jitsi.ConfigTest
import org.jitsi.config.withNewConfig
import org.jitsi.nlj.DebugStateMode
import org.jitsi.nlj.MediaSourceDesc
import org.jitsi.nlj.RtpEncodingDesc
import org.jitsi.nlj.RtpLayerDesc
import org.jitsi.nlj.VideoType
import org.jitsi.nlj.rtp.codec.vpx.VpxRtpLayerDesc
import org.jitsi.utils.MediaType
import org.jxmpp.jid.impl.JidCreate
import kotlin.time.Duration.Companion.seconds

/**
 * Tests that a change of the video type of a source re-runs the bandwidth allocation of the receivers, so that the
 * sender is asked to send the source, even when the LastN order of the endpoints does not change.
 */
class VideoTypeAllocationTest : ConfigTest() {
    private val videobridge = mockk<Videobridge>(relaxed = true)
    private val name = JidCreate.entityBareFrom("roomName@somedomain.com")

    init {
        context("A source whose video type changes from NONE to CAMERA") {
            should("be requested from the sender even if the LastN order does not change") {
                // A default constraint above 0, so that the receiver wants the source once it has a video type. The
                // periodic re-allocation is pushed out, so that only the video type change can re-run the allocation.
                withNewConfig(
                    """
                    videobridge.cc.initial-max-height-px = 180
                    videobridge.cc.max-time-between-calculations = 1 hour
                    """.trimIndent()
                ) {
                    val conference = Conference(videobridge, "id", name, null, false)
                    try {
                        val sender =
                            conference.createLocalEndpoint("sender", true, false, false, false, false, false, false)
                        val receiver =
                            conference.createLocalEndpoint("receiver", true, false, false, false, false, false, false)
                        // The sender is the dominant speaker, so it is first in the LastN order whether or not it
                        // has video.
                        conference.speechActivity.activeSpeakerChanged(sender.id)

                        // The source is signaled with its camera off. Clients send "none", which is parsed as NONE.
                        @Suppress("DEPRECATION")
                        sender.setVideoType(SOURCE_NAME, VideoType.NONE)
                        sender.addReceiveSsrc(VIDEO_SSRC, MediaType.VIDEO)
                        sender.mediaSources = arrayOf(videoSource())
                        eventually(5.seconds) {
                            sender.hasReceiverConstraintsFor(SOURCE_NAME) shouldBe true
                            sender.receiverMaxHeight(SOURCE_NAME) shouldBe 0
                        }
                        conference.speechActivity.orderedEndpoints shouldContainExactly listOf(sender, receiver)

                        // The sender turns its camera on. The order stays the same.
                        sender.setVideoType(SOURCE_NAME, VideoType.CAMERA)
                        conference.speechActivity.orderedEndpoints shouldContainExactly listOf(sender, receiver)

                        eventually(5.seconds) {
                            sender.receiverMaxHeight(SOURCE_NAME) shouldBe 180
                        }
                    } finally {
                        conference.expire()
                    }
                }
            }
        }
    }

    private fun Endpoint.receiverConstraints() = debugState(DebugStateMode.FULL)["receiver_video_constraints"]

    private fun Endpoint.hasReceiverConstraintsFor(sourceName: String): Boolean = receiverConstraints().has(sourceName)

    /** The max height that the receivers request for [sourceName], which is what the sender is asked to send. */
    private fun Endpoint.receiverMaxHeight(sourceName: String): Int =
        receiverConstraints()[sourceName]["maxHeight"].asInt()

    private fun videoSource() = MediaSourceDesc(
        arrayOf(RtpEncodingDesc(VIDEO_SSRC, arrayOf<RtpLayerDesc>(VpxRtpLayerDesc(0, 0, -1, 180, 30.0)))),
        "sender",
        SOURCE_NAME
    )

    companion object {
        private const val VIDEO_SSRC = 2222L
        private const val SOURCE_NAME = "sender-v0"
    }
}
