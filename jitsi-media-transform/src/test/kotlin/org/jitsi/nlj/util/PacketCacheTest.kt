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
package org.jitsi.nlj.util

import io.kotest.core.spec.IsolationMode
import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.jitsi.nlj.rtp.VideoRtpPacket
import org.jitsi.utils.ms
import org.jitsi.utils.secs
import org.jitsi.utils.time.FakeClock

/**
 * Tests the lookup functions of [PacketCache]:
 * - Only [PacketCache.insert] creates the cache of an SSRC. A lookup with an SSRC for which no packet was inserted (for
 *   example the SSRC of a NACK from a remote endpoint) must not create a cache.
 * - A lookup removes the caches that were not used for [PacketCache.MAX_CACHE_LIFETIME_MILLIS], and keeps the cache
 *   that it finds.
 */
class PacketCacheTest : ShouldSpec() {
    override fun isolationMode(): IsolationMode = IsolationMode.InstancePerLeaf

    private val clock = FakeClock()
    private val packetCache = PacketCache(size = CACHE_SIZE, clock = clock)

    /** Each cache adds its size to the aggregated "size" stat. */
    private fun numCaches(): Long = (packetCache.getNodeStats().getNumber("size")?.toLong() ?: 0L) / CACHE_SIZE

    private fun lookUpEverything(ssrc: Long) {
        packetCache.get(ssrc, 0)
        packetCache.getPacketInfo(ssrc, 0)
        packetCache.getMany(ssrc, 10_000)
        packetCache.updateTimestamp(ssrc, 0, clock.millis())
    }

    init {
        context("Lookups with SSRCs for which no packet was inserted") {
            for (ssrc in 1L..1000L) {
                lookUpEverything(ssrc)
            }
            should("find nothing") {
                packetCache.get(1, 0).shouldBeNull()
                packetCache.getPacketInfo(1, 0).shouldBeNull()
                packetCache.getMany(1, 10_000).shouldBeEmpty()
            }
            should("create no cache") {
                numCaches() shouldBe 0
            }
        }
        context("Lookups with unknown SSRCs, after packets of another SSRC were inserted") {
            // getMany does not return the packet with index 0, so start with sequence number 1.
            for (seq in 1..10) {
                packetCache.insert(videoPacket(1, seq))
            }
            for (ssrc in 2L..1000L) {
                lookUpEverything(ssrc)
            }
            should("create no cache for the unknown SSRCs") {
                numCaches() shouldBe 1
            }
            should("still find the packets of the known SSRC") {
                packetCache.get(1, 5).shouldNotBeNull().item!!.sequenceNumber shouldBe 5
                packetCache.getPacketInfo(1, 5).shouldNotBeNull().length shouldBe PACKET_LENGTH
                packetCache.getMany(1, 10 * PACKET_LENGTH) shouldHaveSize 10
            }
        }
        context("A cache that is not used for 15 seconds") {
            packetCache.insert(videoPacket(1, 0))
            clock.elapse(15.secs)
            context("And a lookup with an unknown SSRC") {
                packetCache.get(2, 0)
                should("be removed") {
                    numCaches() shouldBe 0
                }
            }
            context("And a lookup with its own SSRC") {
                packetCache.get(1, 0).shouldNotBeNull()
                should("not be removed") {
                    numCaches() shouldBe 1
                }
            }
        }
        context("A cache that was used less than 15 seconds ago") {
            packetCache.insert(videoPacket(1, 0))
            clock.elapse(10.secs)
            packetCache.getPacketInfo(1, 0).shouldNotBeNull()
            clock.elapse(10.secs)
            packetCache.get(2, 0)
            should("not be removed") {
                numCaches() shouldBe 1
            }
        }
        context("A lookup moves its cache to the end of the expiry order") {
            packetCache.insert(videoPacket(1, 0))
            clock.elapse(5.secs)
            packetCache.insert(videoPacket(2, 0))
            clock.elapse(5.secs)
            // The cache of SSRC 1 was used at 10 s, the cache of SSRC 2 at 5 s.
            packetCache.getPacketInfo(1, 0).shouldNotBeNull()
            clock.elapse(11.secs)
            // At 21 s, only the cache of SSRC 2 was not used for 15 s.
            packetCache.get(3, 0)
            should("remove the cache that was not used, and keep the cache that the lookup used") {
                numCaches() shouldBe 1
                packetCache.getPacketInfo(1, 0).shouldNotBeNull()
            }
        }
        context("A max age") {
            packetCache.maxAgeMs = 3000
            // One packet per second, so at the end the ages are 5 s for sequence number 1 to 0 s for 6. 4 is lost.
            for (seq in listOf(1, 2, 3, 5, 6)) {
                packetCache.insert(videoPacket(1, seq))
                if (seq < 6) clock.elapse(if (seq == 3) 2.secs else 1.secs)
            }
            should("discard only the packets that are older") {
                (1..6).filter { packetCache.get(1, it) != null } shouldBe listOf(3, 5, 6)
                packetCache.getMany(1, 10 * PACKET_LENGTH) shouldHaveSize 3
            }
            should("not discard anything without a new packet") {
                clock.elapse(10.secs)
                packetCache.get(1, 3).shouldNotBeNull()
            }
            should("keep only a new packet that comes after a long pause") {
                clock.elapse(10.secs)
                packetCache.insert(videoPacket(1, 7))
                (1..7).filter { packetCache.get(1, it) != null } shouldBe listOf(7)
            }
            should("discard a reordered packet when it gets old") {
                packetCache.insert(videoPacket(1, 4))
                packetCache.get(1, 4).shouldNotBeNull()
                clock.elapse(4.secs)
                packetCache.insert(videoPacket(1, 7))
                (1..7).filter { packetCache.get(1, it) != null } shouldBe listOf(7)
            }
            should("discard a reordered packet that is below the packets that were already discarded") {
                packetCache.insert(videoPacket(1, 10))
                clock.elapse(4.secs)
                packetCache.insert(videoPacket(1, 12))
                packetCache.insert(videoPacket(1, 11))
                packetCache.get(1, 11).shouldNotBeNull()
                clock.elapse(4.secs)
                packetCache.insert(videoPacket(1, 13))
                (10..13).filter { packetCache.get(1, it) != null } shouldBe listOf(13)
            }
            should("still work after a jump that is larger than the cache") {
                packetCache.insert(videoPacket(1, 6 + 3 * CACHE_SIZE))
                clock.elapse(4.secs)
                packetCache.insert(videoPacket(1, 7 + 3 * CACHE_SIZE))
                packetCache.get(1, 6 + 3 * CACHE_SIZE).shouldBeNull()
                packetCache.get(1, 7 + 3 * CACHE_SIZE).shouldNotBeNull()
            }
        }
        context("updateTimestamp for a known SSRC") {
            packetCache.insert(videoPacket(1, 0))
            clock.elapse(100.ms)
            packetCache.updateTimestamp(1, 0, clock.millis())
            should("update the timestamp") {
                val info = packetCache.getPacketInfo(1, 0).shouldNotBeNull()
                info.timestampUpdated shouldBe true
                info.timeAdded shouldBe info.timeInserted + 100
            }
        }
    }

    private fun videoPacket(ssrc: Long, seq: Int): VideoRtpPacket = VideoRtpPacket(
        ByteArray(PACKET_LENGTH).also {
            it[0] = 0x80.toByte()
        },
        0,
        PACKET_LENGTH
    ).apply {
        this.ssrc = ssrc
        this.sequenceNumber = seq
    }

    companion object {
        private const val CACHE_SIZE = 500
        private const val PACKET_LENGTH = 1000
    }
}
