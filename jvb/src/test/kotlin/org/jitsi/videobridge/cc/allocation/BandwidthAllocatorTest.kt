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
package org.jitsi.videobridge.cc.allocation

import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import org.jitsi.utils.concurrent.FakeScheduledExecutorService
import org.jitsi.utils.logging.DiagnosticContext
import org.jitsi.utils.logging2.createLogger
import org.jitsi.utils.time.FakeClock
import java.util.function.Supplier
import kotlin.system.measureTimeMillis

class BandwidthAllocatorTest : ShouldSpec() {
    init {
        context("With long lists of selected and on-stage sources") {
            val endpoints = createEndpoints("A", "B", "C")
            val allocator = BandwidthAllocator(
                object : BandwidthAllocator.EventHandler {
                    override fun allocationChanged(allocation: BandwidthAllocation) {}
                    override fun effectiveVideoConstraintsChanged(
                        oldEffectiveConstraints: EffectiveConstraintsMap,
                        newEffectiveConstraints: EffectiveConstraintsMap
                    ) {}
                },
                Supplier { endpoints.toList() },
                // Do not trust the BWE (assume infinite bandwidth), so only lastN limits the forwarded sources.
                Supplier { false },
                createLogger(),
                DiagnosticContext(),
                FakeClock(),
                FakeScheduledExecutorService()
            )
            // Distinct names, which are not the names of sources in the conference.
            val unknownSources = List(50_000) { "unknown-$it" }
            val settings = AllocationSettings(
                onStageSources = unknownSources + "B-v0",
                selectedSources = unknownSources.reversed() + "C-v0" + "B-v0",
                lastN = 2,
                defaultConstraints = VideoConstraints(720)
            )

            should("run 5 updates with lists of 50,000 names in less than 3 seconds") {
                val elapsedMs = measureTimeMillis {
                    // A new instance each time, as for each changed message from a receiver.
                    repeat(5) { allocator.update(settings.copy()) }
                }
                elapsedMs shouldBeLessThan 3000
            }
            should("forward the on-stage source and the selected source, and not the other source") {
                allocator.update(settings)
                allocator.forwardedEndpoints() shouldBe setOf("B", "C")
            }
            should("forward the on-stage source before the selected source") {
                allocator.update(settings.copy(lastN = 1))
                allocator.forwardedEndpoints() shouldBe setOf("B")
            }
        }
    }

    private fun BandwidthAllocator<*>.forwardedEndpoints() =
        allocation.allocations.filter { it.targetLayer != null }.map { it.endpointId }.toSet()
}
