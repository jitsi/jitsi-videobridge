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
package org.jitsi.videobridge.util

import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * A token bucket. It holds at most [capacity] tokens and refills continuously at [ratePerSecond] tokens per second.
 * It starts full. Thread safe.
 */
class TokenBucket(
    val ratePerSecond: Double,
    val capacity: Int,
    private val clock: Clock
) {
    init {
        require(ratePerSecond > 0 && ratePerSecond.isFinite()) {
            "ratePerSecond must be positive and finite: $ratePerSecond"
        }
        require(capacity > 0) { "capacity must be positive: $capacity" }
    }

    private var tokens = capacity.toDouble()
    private var lastRefill: Instant = clock.instant()

    /**
     * Takes one token.
     * @return true if the bucket held at least one token, false otherwise.
     */
    @Synchronized
    fun tryTake(): Boolean {
        val now = clock.instant()
        val elapsed = Duration.between(lastRefill, now)
        // A clock that goes back adds no tokens. The refill starts again from the new time.
        if (!elapsed.isNegative) {
            tokens = minOf(capacity.toDouble(), tokens + elapsed.toNanos() * ratePerSecond / 1e9)
        }
        lastRefill = now
        if (tokens >= 1) {
            tokens -= 1
            return true
        }
        return false
    }

    override fun toString() = "rate=$ratePerSecond/s, burst=$capacity"
}
