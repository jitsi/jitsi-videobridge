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

import org.jitsi.config.JitsiConfig
import org.jitsi.metaconfig.config

/**
 * The limits on the messages that the bridge forwards from one endpoint. The broadcast settings apply to broadcast
 * EndpointMessage, and separately to EndpointStats. The 1:1 settings apply to 1:1 EndpointMessage.
 */
class EndpointMessageRateLimitConfig private constructor() {
    val enabled: Boolean by config {
        ENABLED.from(JitsiConfig.newConfig)
    }

    /** The number of broadcast messages per second that the bucket refills (the sustained limit). */
    val broadcastRate: Double by config {
        "$BROADCAST.rate".from(JitsiConfig.newConfig)
    }

    /** The maximum number of broadcast messages that an endpoint can send at once (the capacity of the bucket). */
    val broadcastBurst: Int by config {
        "$BROADCAST.burst".from(JitsiConfig.newConfig)
    }

    /** The number of 1:1 messages per second that the bucket refills (the sustained limit). */
    val oneToOneRate: Double by config {
        "$ONE_TO_ONE.rate".from(JitsiConfig.newConfig)
    }

    /** The maximum number of 1:1 messages that an endpoint can send at once (the capacity of the bucket). */
    val oneToOneBurst: Int by config {
        "$ONE_TO_ONE.burst".from(JitsiConfig.newConfig)
    }

    companion object {
        private const val PREFIX = "videobridge.endpoint-message-rate-limit"
        const val ENABLED = "$PREFIX.enabled"
        const val BROADCAST = "$PREFIX.broadcast"
        const val ONE_TO_ONE = "$PREFIX.one-to-one"

        @JvmField
        val config = EndpointMessageRateLimitConfig()
    }
}
