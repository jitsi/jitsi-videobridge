/*
 * Copyright @ 2020 - present 8x8, Inc.
 * Copyright @ 2021 - Vowel, Inc.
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
package org.jitsi.videobridge.cc.allocation

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.fasterxml.jackson.databind.node.ObjectNode
import org.jitsi.config.JitsiConfig
import org.jitsi.metaconfig.config
import org.jitsi.nlj.util.bps
import org.jitsi.utils.logging2.Logger
import org.jitsi.utils.logging2.LoggerImpl
import org.jitsi.utils.logging2.createChildLogger
import org.jitsi.videobridge.cc.config.BitrateControllerConfig.Companion.config
import org.jitsi.videobridge.message.ReceiverVideoConstraintsMessage

/**
 * This class encapsulates all of the client-controlled settings for bandwidth allocation.
 */
data class AllocationSettings @JvmOverloads constructor(
    @Deprecated("", ReplaceWith("onStageSources"), DeprecationLevel.WARNING)
    val onStageEndpoints: List<String> = emptyList(),
    @Deprecated("", ReplaceWith("selectedSources"), DeprecationLevel.WARNING)
    val selectedEndpoints: List<String> = emptyList(),
    val onStageSources: List<String> = emptyList(),
    val selectedSources: List<String> = emptyList(),
    val videoConstraints: Map<String, VideoConstraints> = emptyMap(),
    val lastN: Int = defaultInitialLastN,
    val defaultConstraints: VideoConstraints,
    /** A non-negative value is assumed as the available bandwidth in bps. A negative value is ignored. */
    val assumedBandwidthBps: Long = -1
) {
    /**
     * The on-stage sources followed by the selected sources, without duplicates, each mapped to its position in this
     * order (on-stage sources are considered selected, with higher priority). Computed once for each instance, so
     * that an allocation does not need to search the lists.
     */
    internal val selectedSourcePriorities: Map<String, Int> by lazy {
        LinkedHashMap<String, Int>().apply {
            onStageSources.forEach { putIfAbsent(it, size) }
            selectedSources.forEach { putIfAbsent(it, size) }
        }
    }

    private val onStageSourceNames: Set<String> by lazy { onStageSources.toHashSet() }

    internal fun isOnStage(sourceName: String) = onStageSourceNames.contains(sourceName)

    internal fun isOnStageOrSelected(sourceName: String) = selectedSourcePriorities.containsKey(sourceName)

    fun toJson(): ObjectNode {
        val mapper = ObjectMapper()
        return JsonNodeFactory.instance.objectNode().apply {
            set<ObjectNode>("on_stage_sources", mapper.valueToTree(onStageSources))
            set<ObjectNode>("selected_sources", mapper.valueToTree(selectedSources))
            set<ObjectNode>("video_constraints", mapper.valueToTree(videoConstraints.mapValues { it.value.toString() }))
            put("last_n", lastN)
            put("default_constraints", defaultConstraints.toString())
            put("assumed_bandwidth_bps", assumedBandwidthBps)
        }
    }

    override fun toString(): String = toJson().toString()

    fun getConstraints(endpointId: String) = videoConstraints.getOrDefault(endpointId, defaultConstraints)

    companion object {
        val defaultInitialLastN: Int by config {
            "videobridge.cc.initial-last-n".from(JitsiConfig.newConfig)
        }
    }
}

/**
 * Maintains an [AllocationSettings] instance and allows fields to be set individually, with an indication of whether
 * the overall state changed.
 */
internal class AllocationSettingsWrapper(
    parentLogger: Logger = LoggerImpl(AllocationSettingsWrapper::class.java.name)
) {
    private val logger = createChildLogger(parentLogger)

    /**
     * The last selected sources set signaled by the receiving endpoint, limited to [MAX_SOURCE_LIST_SIZE] entries.
     */
    private var selectedSources = emptyList<String>()

    /** The fields for which a list longer than [MAX_SOURCE_LIST_SIZE] was logged at WARN level already. */
    private val longListsLogged = mutableSetOf<String>()

    internal var lastN: Int = AllocationSettings.defaultInitialLastN

    private var videoConstraints: Map<String, VideoConstraints> = emptyMap()

    private var defaultConstraints: VideoConstraints = VideoConstraints(config.initialMaxHeightPx)

    private var assumedBandwidthBps: Long = -1

    private var onStageSources: List<String> = emptyList()

    private var allocationSettings = create()

    private var everSet = false

    private fun create(): AllocationSettings = AllocationSettings(
        onStageSources = onStageSources,
        selectedSources = selectedSources,
        videoConstraints = videoConstraints,
        defaultConstraints = defaultConstraints,
        lastN = lastN,
        assumedBandwidthBps = assumedBandwidthBps
    )

    fun get() = allocationSettings

    fun setBandwidthAllocationSettings(message: ReceiverVideoConstraintsMessage): Boolean {
        var changed = false

        message.lastN?.let {
            if (lastN != it) {
                lastN = it
                changed = true
            }
        }
        message.selectedSources?.let { limitSize(it, "selectedSources") }?.let {
            if (selectedSources != it) {
                selectedSources = it
                changed = true
            }
        }
        message.onStageSources?.let { limitSize(it, "onStageSources") }?.let {
            if (onStageSources != it) {
                onStageSources = it
                changed = true
            }
        }
        val newDefaultConstraints = message.defaultConstraints ?: if (!everSet) {
            defaultDefaultConstraints
        } else {
            null
        }
        newDefaultConstraints?.let {
            if (defaultConstraints != it) {
                defaultConstraints = it
                changed = true
            }
        }
        message.constraints?.let {
            if (this.videoConstraints != it) {
                this.videoConstraints = it
                changed = true
            }
        }
        message.assumedBandwidthBps?.let {
            config.assumedBandwidthLimit?.let { limit ->
                val limited = it.coerceAtMost(limit.bps)
                if (assumedBandwidthBps != limited) {
                    logger.warn("Setting assumed bandwidth ${limited.bps} (receiver asked for $it).")
                    this.assumedBandwidthBps = limited
                    changed = true
                }
            } ?: run {
                if (it.bps >= 0.bps) {
                    logger.info("Ignoring assumed-bandwidth-bps, not allowed in config.")
                }
            }
        }

        if (changed) {
            allocationSettings = create()
        }
        everSet = true
        return changed
    }

    /**
     * Return `true` iff the [AllocationSettings] state changed.
     */
    fun setLastN(lastN: Int): Boolean {
        if (this.lastN != lastN) {
            this.lastN = lastN
            allocationSettings = create()
            return true
        }
        return false
    }

    /**
     * Keep only the first [MAX_SOURCE_LIST_SIZE] entries of a list of source names signaled by the receiver. Logs at
     * WARN level the first time it drops entries of a field, and at DEBUG level after that.
     */
    private fun limitSize(sourceNames: List<String>, field: String): List<String> {
        if (sourceNames.size <= MAX_SOURCE_LIST_SIZE) {
            return sourceNames
        }
        val message = "Received $field with ${sourceNames.size} entries, using the first $MAX_SOURCE_LIST_SIZE."
        if (longListsLogged.add(field)) {
            logger.warn(message)
        } else {
            logger.debug { message }
        }
        return sourceNames.take(MAX_SOURCE_LIST_SIZE)
    }

    companion object {
        val defaultDefaultConstraints = VideoConstraints(maxHeight = config.defaultMaxHeightPx)

        /**
         * The maximum number of entries used from each of the selectedSources and onStageSources lists. This is much
         * more than the number of video sources in a typical conference.
         */
        const val MAX_SOURCE_LIST_SIZE = 1000
    }
}
