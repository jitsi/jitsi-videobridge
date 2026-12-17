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
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Limits one kind of message that the bridge forwards from one endpoint. It counts the messages above the limit. It
 * logs the first one, and then the count at most once every [LOG_INTERVAL] while it drops messages.
 */
class ForwardedMessageLimiter private constructor(
    /** The kind of message, for the log, for example "broadcast". */
    private val kind: String,
    private val bucket: TokenBucket,
    private val clock: Clock,
    private val logger: Logger
) {
    private val dropped = AtomicLong()

    /**
     * When the interval for the next line about dropped messages started (the last line, or the time when the
     * clock went back), or null if no message was dropped.
     */
    private var lastLog: Instant? = null

    /** The number of messages dropped since [lastLog]. */
    private var droppedSinceLog = 0L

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
        synchronized(this) {
            val total = dropped.incrementAndGet()
            val now = clock.instant()
            val last = lastLog
            if (last == null) {
                logger.warn("Not forwarding $kind messages from this endpoint above the rate limit ($bucket).")
                lastLog = now
            } else {
                droppedSinceLog++
                val elapsed = Duration.between(last, now)
                if (elapsed.isNegative) {
                    // The clock went back. Count the interval again from the new time.
                    lastLog = now
                } else if (elapsed >= LOG_INTERVAL) {
                    logger.warn(
                        "Did not forward $droppedSinceLog $kind messages from this endpoint above the rate limit in " +
                            "the last ${elapsed.seconds} s ($total in total)."
                    )
                    lastLog = now
                    droppedSinceLog = 0
                }
            }
        }
        return false
    }

    companion object {
        /** The minimum time between two log lines about dropped messages, for one limiter. */
        @JvmField
        val LOG_INTERVAL: Duration = Duration.ofMinutes(1)

        private val classLogger = createLogger()

        /** The configuration keys and kinds for which an error was logged, so that each error is logged once. */
        private val loggedErrors = ConcurrentHashMap.newKeySet<String>()

        private fun errorOnce(key: String, message: () -> String) {
            if (loggedErrors.add(key)) {
                classLogger.error(message())
            }
        }

        /** Forget which errors were logged. For tests. */
        internal fun resetLoggedErrors() = loggedErrors.clear()

        /**
         * Reads [EndpointMessageRateLimitConfig.ENABLED].
         * @return the value, or false if the value cannot be read. Then the bridge logs an error once.
         */
        @JvmStatic
        fun enabled(config: EndpointMessageRateLimitConfig): Boolean = try {
            config.enabled
        } catch (e: Exception) {
            errorOnce(EndpointMessageRateLimitConfig.ENABLED) {
                "Cannot read ${EndpointMessageRateLimitConfig.ENABLED}: ${e.message}. Not limiting endpoint messages."
            }
            false
        }

        /**
         * Creates a limiter from the configuration under [configKey].
         * @param kind the kind of message, for the log.
         * @param rate reads the rate from the configuration.
         * @param burst reads the burst from the configuration.
         * @return the limiter, or null if the rate or the burst cannot be read or is not positive. Then the bridge
         * does not limit this kind of message, and logs an error once.
         */
        @JvmStatic
        fun create(
            kind: String,
            configKey: String,
            rate: () -> Double,
            burst: () -> Int,
            clock: Clock,
            logger: Logger
        ): ForwardedMessageLimiter? {
            val rateValue: Double
            val burstValue: Int
            try {
                rateValue = rate()
                burstValue = burst()
            } catch (e: Exception) {
                errorOnce("$configKey/$kind") {
                    "Cannot read $configKey.rate and $configKey.burst: ${e.message}. Not limiting $kind endpoint " +
                        "messages."
                }
                return null
            }
            if (!(rateValue > 0 && rateValue.isFinite()) || burstValue <= 0) {
                errorOnce("$configKey/$kind") {
                    "Invalid rate limit: $configKey.rate=$rateValue, $configKey.burst=$burstValue. Both must be " +
                        "positive. Not limiting $kind endpoint messages."
                }
                return null
            }
            return ForwardedMessageLimiter(kind, TokenBucket(rateValue, burstValue, clock), clock, logger)
        }
    }
}
