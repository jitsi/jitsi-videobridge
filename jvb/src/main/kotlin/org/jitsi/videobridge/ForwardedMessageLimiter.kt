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

import org.jitsi.utils.logging2.Logger
import org.jitsi.utils.logging2.createLogger
import org.jitsi.videobridge.metrics.VideobridgeMetrics
import org.jitsi.videobridge.util.TokenBucket
import java.time.Clock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Limits one kind of message that the bridge forwards from one endpoint. It counts the messages above the limit,
 * and logs the first one.
 */
class ForwardedMessageLimiter private constructor(
    /** The kind of message, for the log, for example "broadcast". */
    private val kind: String,
    private val bucket: TokenBucket,
    private val logger: Logger
) {
    private val dropped = AtomicLong()

    /** The number of messages above the limit. */
    val droppedCount: Long
        get() = dropped.get()

    /**
     * Takes one token for a message.
     * @return true if the message is within the limit and the bridge can forward it.
     */
    fun allow(): Boolean {
        if (bucket.tryTake()) {
            return true
        }
        VideobridgeMetrics.endpointMessagesRateLimited.inc()
        if (dropped.incrementAndGet() == 1L) {
            logger.warn("Not forwarding $kind messages from this endpoint above the rate limit ($bucket).")
        }
        return false
    }

    companion object {
        private val classLogger = createLogger()

        /** The kinds for which an invalid configuration was logged, so that it is logged once. */
        private val loggedInvalid = ConcurrentHashMap.newKeySet<String>()

        /**
         * Creates a limiter.
         * @return the limiter, or null if [rate] or [burst] is not positive. Then the bridge does not limit this
         * kind of message, and logs an error once.
         */
        @JvmStatic
        fun create(kind: String, rate: Double, burst: Int, clock: Clock, logger: Logger): ForwardedMessageLimiter? {
            if (!(rate > 0 && rate.isFinite()) || burst <= 0) {
                if (loggedInvalid.add(kind)) {
                    classLogger.error(
                        "Invalid rate limit for $kind endpoint messages (rate=$rate, burst=$burst). Both must be " +
                            "positive. Not limiting $kind endpoint messages."
                    )
                }
                return null
            }
            return ForwardedMessageLimiter(kind, TokenBucket(rate, burst, clock), logger)
        }
    }
}
