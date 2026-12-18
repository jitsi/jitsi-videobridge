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

import io.kotest.core.spec.IsolationMode
import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.jitsi.utils.logging2.createLogger
import org.jitsi.utils.time.FakeClock
import org.jitsi.videobridge.util.LogCapture

class ForwardedMessageLimiterTest : ShouldSpec() {
    override fun isolationMode() = IsolationMode.InstancePerLeaf

    private val logger = createLogger()

    private fun create(key: String, rate: () -> Double, burst: () -> Int) =
        ForwardedMessageLimiter.create("broadcast", key, rate, burst, FakeClock(), logger)

    init {
        ForwardedMessageLimiter.resetLoggedErrors()

        context("Creating a limiter") {
            should("succeed with positive values") {
                create("test.valid", { 10.0 }, { 20 }).shouldNotBeNull()
            }
            listOf(
                0.0 to 20,
                -1.0 to 20,
                Double.NaN to 20,
                Double.POSITIVE_INFINITY to 20,
                10.0 to 0,
                10.0 to -5
            ).forEach { (rate, burst) ->
                should("return null and log one error for rate=$rate, burst=$burst") {
                    LogCapture(ForwardedMessageLimiter::class.java.name).use { log ->
                        create("test.invalid", { rate }, { burst }).shouldBeNull()
                        create("test.invalid", { rate }, { burst }).shouldBeNull()

                        Regex("Invalid rate limit").findAll(log.text).count() shouldBe 1
                        log.text shouldContain "test.invalid.rate=$rate, test.invalid.burst=$burst"
                    }
                }
            }
            should("log one error for each kind that uses the same invalid settings") {
                LogCapture(ForwardedMessageLimiter::class.java.name).use { log ->
                    ForwardedMessageLimiter.create("broadcast", "test.shared", { 0.0 }, { 20 }, FakeClock(), logger)
                        .shouldBeNull()
                    ForwardedMessageLimiter.create("EndpointStats", "test.shared", { 0.0 }, { 20 }, FakeClock(), logger)
                        .shouldBeNull()

                    Regex("Invalid rate limit").findAll(log.text).count() shouldBe 2
                    log.text shouldContain "Not limiting broadcast endpoint messages."
                    log.text shouldContain "Not limiting EndpointStats endpoint messages."
                }
            }
            should("return null and log one error that names the key when a value cannot be read") {
                LogCapture(ForwardedMessageLimiter::class.java.name).use { log ->
                    val rate: () -> Double = { throw IllegalStateException("wrong type") }
                    create("test.unreadable", rate, { 20 }).shouldBeNull()
                    create("test.unreadable", rate, { 20 }).shouldBeNull()

                    Regex("Cannot read").findAll(log.text).count() shouldBe 1
                    log.text shouldContain "Cannot read test.unreadable.rate and test.unreadable.burst: wrong type."
                }
            }
        }
    }
}
