/*
 * Copyright @ 2018 - present 8x8, Inc.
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

import org.jitsi.nlj.rtp.VideoRtpPacket
import org.jitsi.nlj.stats.NodeStatsBlock
import org.jitsi.nlj.transform.NodeStatsProducer
import org.jitsi.rtp.rtp.RtpPacket
import java.time.Clock
import java.util.Collections

/**
 * Creates a packet cache for packets by SSRC
 */
class PacketCache(
    /**
     * A function which dictates which packets to cache.
     */
    val packetPredicate: (RtpPacket) -> Boolean = { it is VideoRtpPacket },
    /**
     * The max number of packets to cache per SSRC.
     */
    val size: Int = 500,
    private val clock: Clock = Clock.systemUTC()
) : NodeStatsProducer {
    private val packetCaches = Collections.synchronizedMap(
        LinkedHashMap<Long, RtpPacketCache>(
            // These are the default values of initialCapacity and loadFactor - we have to set them to be able to set
            // accessOrder
            // initialCapacity
            16,
            // loadFactor
            0.75F,
            // accessOrder
            true
        )
    )

    private var stopped = false

    /**
     * The max age of the packets to keep, in milliseconds. Older packets of an SSRC are discarded when a new packet
     * with this SSRC is inserted.
     */
    @Volatile
    var maxAgeMs: Long = Long.MAX_VALUE

    /**
     * Gets the cache for [ssrc], and creates it if it does not exist. Call this only from [insert]. A lookup must use
     * [findCache].
     */
    private fun getOrCreateCache(ssrc: Long): RtpPacketCache = packetCaches.computeIfAbsent(ssrc) {
        RtpPacketCache(size, clock = clock)
    }.also { it.setLastAccess() }
        .also { expireCaches(it.lastAccessMillis) }

    /**
     * Gets the cache for [ssrc], or null if it does not exist. This does not create a cache, because the SSRC of a
     * lookup can come from a remote endpoint (for example the media source SSRC of a NACK).
     *
     * If the cache exists, this updates its last access time, and the access order of [packetCaches] moves it to the
     * end. In all cases, this removes the caches that were not used for [MAX_CACHE_LIFETIME_MILLIS].
     */
    private fun findCache(ssrc: Long): RtpPacketCache? = packetCaches[ssrc]
        .also { it?.setLastAccess() }
        .also { expireCaches(it?.lastAccessMillis ?: clock.millis()) }

    private fun expireCaches(now: Long) {
        synchronized(packetCaches) {
            val i = packetCaches.iterator()
            while (i.hasNext()) {
                val cache = i.next().value
                if (now - cache.lastAccessMillis >= MAX_CACHE_LIFETIME_MILLIS) {
                    cache.flush()
                    i.remove()
                } else {
                    break
                }
            }
        }
    }

    /**
     * Stores a copy of the given packet in the cache.
     */
    fun insert(packet: RtpPacket) = !stopped && packetPredicate(packet) &&
        getOrCreateCache(packet.ssrc).insert(packet, maxAgeMs)

    /**
     * Gets a copy of the packet in the cache with the given SSRC and sequence number, if the cache contains it.
     * The instance is wrapped in a [ArrayCache.Container].
     */
    fun get(ssrc: Long, seqNum: Int): ArrayCache<RtpPacket>.Container? = findCache(ssrc)?.get(seqNum)

    /**
     * Gets the timestamps and the length of the packet in the cache with the given SSRC and sequence number, if the
     * cache contains it. This does not copy the packet, and it does not give access to the packet.
     */
    fun getPacketInfo(ssrc: Long, seqNum: Int): CachedPacketInfo? = findCache(ssrc)?.peek(seqNum)?.let {
        // The cache returns a null container on failure, never a container with a null packet.
        CachedPacketInfo(it.timeInserted, it.timeAdded, it.timeAddedUpdated, it.item!!.length)
    }

    /**
     * Gets copies of the latest packets in the cache. Returns packets which add up to no more than
     * [numBytes] bytes.
     */
    fun getMany(ssrc: Long, numBytes: Int): Set<RtpPacket> = findCache(ssrc)?.getMany(numBytes) ?: emptySet()

    /**
     * Updates the timestamp of a packet in the cache (if it is in the cache). This is used when we re-transmit a
     * packet in order to update the timestamp without re-adding the packet to the cache (which is expensive).
     * This changes [ArrayCache.Container.timeAdded], but not [ArrayCache.Container.timeInserted].
     */
    fun updateTimestamp(ssrc: Long, seqNum: Int, timeAdded: Long) {
        findCache(ssrc)?.updateTimestamp(seqNum, timeAdded)
    }

    fun stop() {
        stopped = true
        synchronized(packetCaches) {
            packetCaches.forEach { (_, cache) -> cache.flush() }
        }
    }

    override fun getNodeStats(): NodeStatsBlock = NodeStatsBlock("PacketCache").apply {
        synchronized(packetCaches) {
            packetCaches.values.forEach {
                aggregate(it.getNodeStats())
            }
        }
    }

    companion object {
        val MAX_CACHE_LIFETIME_MILLIS = 15000
    }
}

/**
 * The timestamps and the length of a packet in a [PacketCache].
 */
class CachedPacketInfo(
    /** The time the packet was added to the cache. [PacketCache.updateTimestamp] does not change it. */
    val timeInserted: Long,
    /** The time the packet was added to the cache, or the last time that [PacketCache.updateTimestamp] set. */
    val timeAdded: Long,
    /** Whether [PacketCache.updateTimestamp] set [timeAdded] after the packet was added to the cache. */
    val timestampUpdated: Boolean,
    /** The length of the packet in bytes. */
    val length: Int
)

/**
 * Implements a cache for RTP packets.
 */
class RtpPacketCache(
    size: Int,
    synchronize: Boolean = true,
    clock: Clock = Clock.systemUTC()
) : ArrayCache<RtpPacket>(
    size = size,
    cloneItem = RtpPacket::clone,
    synchronize = synchronize,
    clock = clock
) {
    var lastAccessMillis: Long = 0
        private set

    private val rtpSequenceIndexTracker = RtpSequenceIndexTracker()

    override fun discardItem(item: RtpPacket) {
        BufferPool.returnBuffer(item.buffer)
    }

    fun setLastAccess() {
        if (synchronize) {
            synchronized(syncRoot) {
                doSetLastAccess()
            }
        } else {
            doSetLastAccess()
        }
    }

    private fun doSetLastAccess() {
        val t = clock.millis()
        if (lastAccessMillis < t) {
            lastAccessMillis = t
        }
    }

    /**
     * Gets a packet with a given RTP sequence number from the cache (clones the packet).
     */
    fun get(sequenceNumber: Int): Container? = doGet(sequenceNumber, true)

    fun doGet(sequenceNumber: Int, shouldCloneItem: Boolean): Container? {
        // Note that we use [interpret] because we don't want the ROC to get out of sync because of funny requests
        // (NACKs)
        val index = rtpSequenceIndexTracker.interpret(sequenceNumber)
        // The RFC3711 tracker may produce negative numbers (example, if it is initialized with 0,
        // then 65535 is interpreted). These are invalid indexes.
        return if (index < 0) null else super.getContainer(index, shouldCloneItem)
    }

    /**
     * Gets a packet with a given RTP sequence number from the cache (does not clone the packet).
     */
    fun peek(sequenceNumber: Int): Container? = doGet(sequenceNumber, false)

    fun contains(sequenceNumber: Int): Boolean {
        // Note that we use [interpret] because we don't want the ROC to get out of sync because of funny requests
        // (NACKs)
        val index = rtpSequenceIndexTracker.interpret(sequenceNumber)
        return super.containsIndex(index)
    }

    /**
     * Stores a copy of the packet, and discards the packets that are older than [maxAgeMs].
     */
    fun insert(rtpPacket: RtpPacket, maxAgeMs: Long = Long.MAX_VALUE): Boolean {
        val index = rtpSequenceIndexTracker.update(rtpPacket.sequenceNumber)
        return super.insertItem(rtpPacket, index).also {
            if (maxAgeMs != Long.MAX_VALUE) {
                discardAddedBefore(clock.millis() - maxAgeMs)
            }
        }
    }

    fun updateTimestamp(seqNum: Int, timeAdded: Long) {
        val index = rtpSequenceIndexTracker.interpret(seqNum)
        super.updateTimeAdded(index, timeAdded)
    }

    fun getMany(numBytes: Int): Set<RtpPacket> {
        var bytesRemaining = numBytes
        val packets = mutableSetOf<RtpPacket>()

        forEachDescending {
            if (it.length <= bytesRemaining) {
                packets.add(it.clone())
                bytesRemaining -= it.length
                true
            } else {
                false
            }
        }

        return packets
    }
}
