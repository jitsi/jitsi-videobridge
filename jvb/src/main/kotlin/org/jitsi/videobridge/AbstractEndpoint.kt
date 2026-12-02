/*
 * Copyright @ 2015 - Present, 8x8 Inc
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

import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.fasterxml.jackson.databind.node.ObjectNode
import org.jitsi.nlj.DebugStateMode
import org.jitsi.nlj.MediaSourceDesc
import org.jitsi.nlj.VideoType
import org.jitsi.nlj.format.PayloadType
import org.jitsi.nlj.rtp.RtpExtension
import org.jitsi.utils.NEVER
import org.jitsi.utils.event.EventEmitter
import org.jitsi.utils.event.SyncEventEmitter
import org.jitsi.utils.logging2.Logger
import org.jitsi.utils.queue.PacketQueue
import org.jitsi.videobridge.cc.allocation.MediaSourceContainer
import org.jitsi.videobridge.cc.allocation.ReceiverConstraintsMap
import org.jitsi.videobridge.cc.allocation.VideoConstraints
import org.jitsi.videobridge.relay.AudioSourceDesc
import org.jitsi.videobridge.util.TaskPools
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * Represents an endpoint in a conference (i.e. the entity associated with
 * a participant in the conference, which connects the participant's audio
 * and video channel). This might be an endpoint connected to this instance of
 * jitsi-videobridge, or a relayed endpoint connected to another bridge in the
 * same conference.
 *
 * @author Boris Grozev
 * @author Brian Baldino
 */
abstract class AbstractEndpoint protected constructor(
    /**
     * The [Conference] which this endpoint is to be part of.
     */
    val conference: Conference,
    /**
     * The ID of the endpoint.
     */
    final override val id: String,
    parentLogger: Logger
) : MediaSourceContainer {

    /**
     * The [Logger] used by the [AbstractEndpoint] class to print debug
     * information.
     */
    protected val logger: Logger = parentLogger.createChildLogger(this.javaClass.name, mapOf("epId" to id))

    /**
     * The map of source name -> ReceiverConstraintsMap.
     */
    private val receiverVideoConstraints = ConcurrentHashMap<String, ReceiverConstraintsMap>()

    private data class SourceAndHeight(
        val sourceName: String,
        val maxHeight: Int
    )

    private val receiverVideoConstraintsQueue = PacketQueue<SourceAndHeight>(
        128,
        null,
        "receiver-constraints-$id",
        { (sourceName, newMaxHeight) ->
            receiverVideoConstraintsChanged(sourceName, newMaxHeight)
            true
        },
        TaskPools.IO_POOL
    )

    /**
     * The statistics id of this <tt>Endpoint</tt>.
     */
    var statsId: String? = null
        set(value) {
            field = value
            if (value != null) {
                logger.addContext("stats_id", value)
            }
        }

    /**
     * The indicator which determines whether [.expire] has been called
     * on this <tt>Endpoint</tt>.
     */
    var isExpired = false
        private set

    /**
     * A map of source name -> VideoConstraints.
     *
     * Stores the maximum set of constraints applied by all receivers for each media source sent by this endpoint.
     * The client needs to send _at least_ this for a media source to satisfy all its receivers.
     *
     * Updates to this map ([receiverVideoConstraintsChanged]) and re-sends of its contents
     * ([sendAllVideoConstraints]) each hold the map's monitor across both the read or write and the send, so that
     * the messages sent to the endpoint are ordered consistently with the map: a re-send that runs concurrently with
     * an update can not send a stale value after the update sent the new one.
     */
    private val maxReceiverVideoConstraints = mutableMapOf<String, VideoConstraints>()

    protected val eventEmitter: EventEmitter<EventHandler> = SyncEventEmitter()

    private val videoTypeCache = mutableMapOf<String, VideoType>()

    /** Whether this endpoint has logged that [videoTypeCache] reached [MAX_CACHED_VIDEO_TYPES]. */
    private var videoTypeCacheLimitLogged = false

    fun hasVideoAvailable(): Boolean {
        for (source in mediaSources) {
            if (source.videoType !== VideoType.NONE) {
                return true
            }
        }
        return videoTypeCache.values.any { it !== VideoType.NONE }
    }

    fun setVideoType(sourceName: String, videoType: VideoType) {
        val mediaSourceDesc = findMediaSourceDesc(sourceName)
        if (mediaSourceDesc != null) {
            if (mediaSourceDesc.videoType !== videoType) {
                if (mediaSourceDesc.videoType.isEnabled() && videoType.isEnabled()) {
                    logger.warn(
                        "Changing video type from ${mediaSourceDesc.videoType} to $videoType for $sourceName. " +
                            "This will not trigger re-signaling the mapping."
                    )
                }
                mediaSourceDesc.videoType = videoType
                conference.speechActivity.endpointVideoAvailabilityChanged()
            }
        } else if (videoTypeCache.size >= MAX_CACHED_VIDEO_TYPES && !videoTypeCache.containsKey(sourceName)) {
            // The source is not signaled (yet) and the cache is full. The cache only bridges the time until the
            // source is signaled over Colibri, so an endpoint does not need more entries than it can have sources.
            if (!videoTypeCacheLimitLogged) {
                videoTypeCacheLimitLogged = true
                logger.warn("Not caching more than $MAX_CACHED_VIDEO_TYPES video types for sources not signaled.")
            }
            return
        }
        videoTypeCache[sourceName] = videoType
    }

    protected fun applyVideoTypeCache(mediaSourceDescs: Array<MediaSourceDesc>) {
        // Video types are signaled over JVB data channel while MediaStreamDesc over Colibri. The two channels need
        // to be synchronized.
        for (mediaSourceDesc in mediaSourceDescs) {
            val videoType = videoTypeCache[mediaSourceDesc.sourceName]
            if (videoType != null) {
                mediaSourceDesc.videoType = videoType
                videoTypeCache.remove(mediaSourceDesc.sourceName)
            }
        }
    }

    /**
     * Checks whether a specific SSRC belongs to this endpoint.
     * @param ssrc
     * @return
     */
    abstract fun receivesSsrc(ssrc: Long): Boolean

    /**
     * The set of SSRCs received from this endpoint.
     * @return
     */
    abstract val ssrcs: Set<Long>

    /**
     * The [AbstractEndpointMessageTransport] associated with
     * this endpoint.
     */
    open val messageTransport: AbstractEndpointMessageTransport?
        get() = null

    /** Whether this endpoint represents a visitor. */
    abstract val visitor: Boolean

    /**
     * Whether diarization is requested for this endpoint's audio, as signaled via the colibri2 `diarize` attribute.
     * Propagated to the transcriber via the mediajson start event. Defaults to false for endpoint types that don't
     * signal it (e.g. relayed endpoints).
     */
    open val diarize: Boolean
        get() = false

    /**
     * Whether this is a synthetic endpoint: a bridge-side entity that owns synthetic (injected) sources, e.g. a
     * voice agent, and has no media transport of its own. Defaults to false for endpoint types that don't signal it.
     */
    open val synthetic: Boolean
        get() = false

    /**
     * Gets the description of the video [MediaSourceDesc] that this endpoint has advertised, or `null` if
     * it hasn't advertised any video sources.
     */
    protected val mediaSource: MediaSourceDesc?
        get() = mediaSources.firstOrNull()

    fun findMediaSourceDesc(sourceName: String): MediaSourceDesc? = mediaSources.firstOrNull {
        sourceName == it.sourceName
    }

    fun addEventHandler(eventHandler: EventHandler) {
        eventEmitter.addHandler(eventHandler)
    }

    fun removeEventHandler(eventHandler: EventHandler) {
        eventEmitter.removeHandler(eventHandler)
    }

    override fun toString() = "${javaClass.name} $id"

    /**
     * Expires this [AbstractEndpoint].
     */
    open fun expire() {
        logger.debug("Expiring.")
        isExpired = true
        conference.endpointExpired(this)
    }

    /**
     * Return true if this endpoint should expire (based on whatever logic is
     * appropriate for that endpoint implementation.
     *
     * @return true if this endpoint should expire, false otherwise
     */
    abstract fun shouldExpire(): Boolean

    /**
     * Get the last 'incoming activity' (packets received) this endpoint has seen
     * @return the timestamp, in milliseconds, of the last activity of this endpoint
     */
    open val lastIncomingActivity: Instant?
        get() = NEVER

    /**
     * Requests a keyframe from this endpoint for the specified media SSRC.
     *
     * @param mediaSsrc the media SSRC to request a keyframe from.
     */
    abstract fun requestKeyframe(requesterID: String, mediaSsrc: Long)

    /**
     * Requests a keyframe from this endpoint on the first video SSRC
     * it finds.  Being able to request a  keyframe without passing a specific
     * SSRC is useful for things like requesting a pre-emptive keyframes when a new
     * active speaker is detected (where it isn't convenient to try and look up
     * a particular SSRC).
     */
    abstract fun requestKeyframe()

    /** A JSON representation of the parts of this object's state that are deemed useful for debugging. */
    open fun debugState(mode: DebugStateMode): ObjectNode = JsonNodeFactory.instance.objectNode().apply {
        val receiverVideoConstraints = JsonNodeFactory.instance.objectNode()
        this@AbstractEndpoint.receiverVideoConstraints.forEach { (sourceName, receiverConstraints) ->
            receiverVideoConstraints.set<ObjectNode>(sourceName, receiverConstraints.getDebugState())
        }
        set<ObjectNode>("receiver_video_constraints", receiverVideoConstraints)
        put(
            "max_receiver_video_constraints",
            synchronized(maxReceiverVideoConstraints) { HashMap(maxReceiverVideoConstraints) }.toString()
        )
        put("expired", isExpired)
        put("stats_id", statsId)
    }

    /**
     * Enqueues a call to send a receiver video constrains message.
     * We use a queue to prevent races in sending these constraint messages.
     */
    private fun sendReceiverVideoConstraintsChanged(sourceName: String, newMaxHeight: Int) {
        receiverVideoConstraintsQueue.add(SourceAndHeight(sourceName, newMaxHeight))
    }

    /**
     * Computes and sets the [.maxReceiverVideoConstraints] from the specified video constraints of the media
     * source identified by the given source name.
     *
     * @param sourceName the name of the media source for which the constraints have changed.
     * @param newMaxHeight the maximum height resulting from the current set of constraints.
     * (Currently we only support constraining the height, and not frame rate.)
     */
    private fun receiverVideoConstraintsChanged(sourceName: String, newMaxHeight: Int) {
        val newReceiverMaxVideoConstraints = VideoConstraints(newMaxHeight, -1.0)
        synchronized(maxReceiverVideoConstraints) {
            val oldReceiverMaxVideoConstraints = maxReceiverVideoConstraints[sourceName]
            if (newReceiverMaxVideoConstraints != oldReceiverMaxVideoConstraints) {
                maxReceiverVideoConstraints[sourceName] = newReceiverMaxVideoConstraints
                sendVideoConstraints(sourceName, newReceiverMaxVideoConstraints)
            }
        }
    }

    /**
     * Sends the current max video constraints for every source of this endpoint. A send with no transport channel
     * open is dropped, so this is called when the transport (re)connects to deliver what was dropped. [Endpoint]
     * also drops a send for a source it has not signaled yet, so it calls this when its first sources are signaled
     * as well.
     */
    protected fun sendAllVideoConstraints() {
        synchronized(maxReceiverVideoConstraints) {
            maxReceiverVideoConstraints.forEach { (sourceName, constraints) ->
                sendVideoConstraints(sourceName, constraints)
            }
        }
    }

    /**
     * Whether the remote endpoint is currently sending (non-silence) audio.
     */
    abstract val isSendingAudio: Boolean

    /**
     * Whether the remote endpoint is currently sending video.
     */
    abstract val isSendingVideo: Boolean

    /**
     * The set of [AudioSourceDesc]s that this endpoint has advertised.
     */
    abstract var audioSources: List<AudioSourceDesc>

    /**
     * Index of this endpoint's audio sources by SSRC, for O(1) lookup on the per-packet audio path (e.g.
     * [Conference.levelChanged]). Rebuilt only when [audioSources] changes; subclasses must call
     * [audioSourcesChanged] from their [audioSources] setter to keep it current.
     */
    @Volatile
    private var audioSourcesBySsrc: Map<Long, AudioSourceDesc> = emptyMap()

    /** Returns the advertised audio source with the given [ssrc], or null if there is none. */
    fun getAudioSource(ssrc: Long): AudioSourceDesc? = audioSourcesBySsrc[ssrc]

    /** Keeps the [getAudioSource] index in sync; call from the [audioSources] setter whenever it changes. */
    protected fun audioSourcesChanged(sources: List<AudioSourceDesc>) {
        audioSourcesBySsrc = sources.associateBy { it.ssrc }
    }

    /**
     * Adds a payload type to this endpoint.
     */
    abstract fun addPayloadType(payloadType: PayloadType)

    /**
     * Adds an RTP extension to this endpoint
     */
    abstract fun addRtpExtension(rtpExtension: RtpExtension)

    /**
     * Sets extmap-allow-mixed for this endpoint
     */
    abstract fun setExtmapAllowMixed(allow: Boolean)

    /**
     * Notifies this instance that the max video constraints that the bridge needs to receive from a source of this
     * endpoint has changed. Each implementation handles this notification differently.
     *
     * Called with the monitor of the max receiver video constraints map held, so that sends stay ordered with
     * updates (see [receiverVideoConstraintsChanged]). Implementations must not block, and must not take a lock
     * that another thread could hold while calling into this endpoint's constraints (for example a transport lock
     * held across its connected callback).
     *
     * @param sourceName the name of the media source
     * @param maxVideoConstraints the max video constraints that the bridge needs to receive from the source
     */
    protected abstract fun sendVideoConstraints(sourceName: String, maxVideoConstraints: VideoConstraints)

    /**
     * Notifies this instance that a specified received wants to receive the specified video constraints from the media
     * source with the given source name.
     *
     * The receiver can be either another endpoint, or a remote bridge.
     *
     * @param receiverId the id that specifies the receiver endpoint.
     * @param sourceName the name of the media source for which the constraints are to be applied.
     * @param newVideoConstraints the video constraints that the receiver wishes to receive.
     */
    fun addReceiver(receiverId: String, sourceName: String, newVideoConstraints: VideoConstraints) {
        val sourceConstraints = receiverVideoConstraints.computeIfAbsent(sourceName) { ReceiverConstraintsMap() }
        synchronized(sourceConstraints) {
            val oldVideoConstraints = sourceConstraints.put(receiverId, newVideoConstraints)
            if (oldVideoConstraints == null || oldVideoConstraints != newVideoConstraints) {
                logger.debug {
                    "Changed receiver constraints: $receiverId->$sourceName: ${newVideoConstraints.maxHeight}"
                }
                sendReceiverVideoConstraintsChanged(sourceName, sourceConstraints.maxHeight)
            }
        }
    }

    /** Notify this endpoint that another endpoint expired */
    open fun otherEndpointExpired(expired: AbstractEndpoint) {
        removeReceiver(expired.id)
    }

    /**
     * Notifies this instance that the specified receiver no longer wants or
     * needs to receive anything from the endpoint attached to this
     * instance (the sender).
     *
     * @param receiverId the id that specifies the receiver endpoint
     */
    fun removeReceiver(receiverId: String) {
        for ((sourceName, sourceConstraints) in receiverVideoConstraints) {
            synchronized(sourceConstraints) {
                if (sourceConstraints.remove(receiverId) != null) {
                    logger.debug { "Removed receiver $receiverId for $sourceName" }
                    sendReceiverVideoConstraintsChanged(sourceName, sourceConstraints.maxHeight)
                }
            }
        }
    }

    /**
     * Notifies this instance that the specified receiver no longer wants or needs to receive anything from the media
     * source attached to this instance (the sender).
     *
     * @param receiverId the id that specifies the receiver endpoint
     * @param sourceName the media source name
     */
    fun removeSourceReceiver(receiverId: String, sourceName: String) {
        val sourceConstraints = receiverVideoConstraints[sourceName]
        if (sourceConstraints != null) {
            synchronized(sourceConstraints) {
                if (sourceConstraints.remove(receiverId) != null) {
                    logger.debug { "Removed receiver $receiverId for $sourceName" }
                    sendReceiverVideoConstraintsChanged(sourceName, sourceConstraints.maxHeight)
                }
            }
        }
    }

    interface EventHandler {
        fun sourcesChanged()
    }

    companion object {
        /**
         * The most video types that an endpoint caches for sources that are not signaled. Jicofo signals at most 20
         * SSRCs for an endpoint by default (`jicofo.conference.max-ssrcs-per-user`).
         */
        internal const val MAX_CACHED_VIDEO_TYPES = 20
    }
}

/** All SSRCs (of all encodings, including secondary SSRCs) of these sources. */
internal fun Array<MediaSourceDesc>.ssrcs(): Set<Long> =
    flatMap { source -> source.rtpEncodings.flatMap { it.ssrcs } }.toSet()
