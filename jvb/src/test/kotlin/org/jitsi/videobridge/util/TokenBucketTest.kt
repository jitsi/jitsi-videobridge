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

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.IsolationMode
import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.shouldBe
import org.jitsi.utils.ms
import org.jitsi.utils.secs
import org.jitsi.utils.time.FakeClock

class TokenBucketTest : ShouldSpec() {
    override fun isolationMode() = IsolationMode.InstancePerLeaf

    init {
        context("A token bucket") {
            val clock = FakeClock()
            val bucket = TokenBucket(ratePerSecond = 10.0, capacity = 5, clock = clock)

            should("start full and then refuse") {
                repeat(5) { bucket.tryTake() shouldBe true }
                bucket.tryTake() shouldBe false
            }
            should("refill at the rate") {
                repeat(5) { bucket.tryTake() }
                clock.elapse(99.ms)
                bucket.tryTake() shouldBe false
                clock.elapse(2.ms)
                bucket.tryTake() shouldBe true
                bucket.tryTake() shouldBe false
            }
            should("not hold more than the capacity") {
                clock.elapse(10.secs)
                repeat(5) { bucket.tryTake() shouldBe true }
                bucket.tryTake() shouldBe false
            }
            should("keep its tokens and add none when the clock goes back") {
                repeat(2) { bucket.tryTake() }
                clock.elapse((-1).secs)
                repeat(3) { bucket.tryTake() shouldBe true }
                bucket.tryTake() shouldBe false
                clock.elapse(101.ms)
                bucket.tryTake() shouldBe true
            }
            should("describe its rate and capacity") {
                bucket.toString() shouldBe "rate=10.0/s, burst=5"
            }
        }
        context("Invalid parameters") {
            should("be rejected") {
                val clock = FakeClock()
                shouldThrow<IllegalArgumentException> { TokenBucket(0.0, 5, clock) }
                shouldThrow<IllegalArgumentException> { TokenBucket(Double.POSITIVE_INFINITY, 5, clock) }
                shouldThrow<IllegalArgumentException> { TokenBucket(1.0, 0, clock) }
            }
        }
    }
}
