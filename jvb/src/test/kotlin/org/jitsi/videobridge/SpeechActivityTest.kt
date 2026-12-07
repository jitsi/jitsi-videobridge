/*
 * Copyright @ 2020 - present 8x8, Inc.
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
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainInOrder
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

class SpeechActivityTest : ShouldSpec() {
    override fun isolationMode(): IsolationMode? = IsolationMode.InstancePerLeaf

    private val a = mockEndpoint("a")
    private val b = mockEndpoint("b")
    private val c = mockEndpoint("c")
    private val d = mockEndpoint("d")
    private val lastNEndpointsChangedCalls = Semaphore(0)
    private val conferenceSpeechActivity = ConferenceSpeechActivity(object : ConferenceSpeechActivity.Listener {
        override fun lastNEndpointsChanged() = lastNEndpointsChangedCalls.release()
        override fun recentSpeakersChanged(
            recentSpeakers: List<AbstractEndpoint>,
            dominantSpeakerChanged: Boolean,
            silence: Boolean
        ) {}
    })

    init {
        context("Should maintain correct order when everyone has video") {
            conferenceSpeechActivity.endpointsChanged(listOf(a, b, c))
            conferenceSpeechActivity.orderedEndpoints shouldContainExactly listOf(a, b, c)

            conferenceSpeechActivity.activeSpeakerChanged(b.id)
            conferenceSpeechActivity.dominantEndpoint shouldBe b

            conferenceSpeechActivity.activeSpeakerChanged(c.id)
            conferenceSpeechActivity.dominantEndpoint shouldBe c

            conferenceSpeechActivity.activeSpeakerChanged(a.id)
            conferenceSpeechActivity.dominantEndpoint shouldBe a

            conferenceSpeechActivity.orderedEndpoints shouldContainInOrder listOf(a, c, b)

            conferenceSpeechActivity.endpointsChanged(listOf(b, c))
            conferenceSpeechActivity.orderedEndpoints shouldContainInOrder listOf(c, b)

            conferenceSpeechActivity.activeSpeakerChanged(c.id)
            conferenceSpeechActivity.dominantEndpoint shouldBe c

            conferenceSpeechActivity.activeSpeakerChanged(b.id)
            conferenceSpeechActivity.dominantEndpoint shouldBe b

            conferenceSpeechActivity.endpointsChanged(listOf(d, b, c))
            conferenceSpeechActivity.dominantEndpoint shouldBe b

            conferenceSpeechActivity.activeSpeakerChanged(d.id)
            conferenceSpeechActivity.dominantEndpoint shouldBe d
            conferenceSpeechActivity.orderedEndpoints shouldContainInOrder listOf(d, b, c)
        }

        context("Should maintain correct order when endpoints disable/enable video") {
            conferenceSpeechActivity.endpointsChanged(listOf(a, b, c, d))
            conferenceSpeechActivity.activeSpeakerChanged(d.id)
            conferenceSpeechActivity.activeSpeakerChanged(c.id)
            conferenceSpeechActivity.activeSpeakerChanged(b.id)
            conferenceSpeechActivity.activeSpeakerChanged(a.id)

            conferenceSpeechActivity.orderedEndpoints shouldContainExactly listOf(a, b, c, d)

            every { a.hasVideoAvailable() } returns false
            conferenceSpeechActivity.updateLastNEndpoints()
            conferenceSpeechActivity.dominantEndpoint shouldBe a
            conferenceSpeechActivity.orderedEndpoints shouldContainExactly listOf(b, c, d, a)

            every { a.hasVideoAvailable() } returns true
            conferenceSpeechActivity.updateLastNEndpoints()
            conferenceSpeechActivity.dominantEndpoint shouldBe a
            conferenceSpeechActivity.orderedEndpoints shouldContainExactly listOf(a, b, c, d)

            every { b.hasVideoAvailable() } returns false
            conferenceSpeechActivity.updateLastNEndpoints()
            conferenceSpeechActivity.dominantEndpoint shouldBe a
            conferenceSpeechActivity.orderedEndpoints shouldContainExactly listOf(a, c, d, b)

            conferenceSpeechActivity.activeSpeakerChanged(b.id)
            conferenceSpeechActivity.dominantEndpoint shouldBe b
            conferenceSpeechActivity.orderedEndpoints shouldContainExactly listOf(a, c, d, b)

            every { b.hasVideoAvailable() } returns true
            conferenceSpeechActivity.updateLastNEndpoints()
            conferenceSpeechActivity.dominantEndpoint shouldBe b
            conferenceSpeechActivity.orderedEndpoints shouldContainExactly listOf(b, a, c, d)

            every { a.hasVideoAvailable() } returns false
            every { b.hasVideoAvailable() } returns false
            every { c.hasVideoAvailable() } returns false
            every { d.hasVideoAvailable() } returns false
            conferenceSpeechActivity.updateLastNEndpoints()
            conferenceSpeechActivity.activeSpeakerChanged(a.id)
            conferenceSpeechActivity.dominantEndpoint shouldBe a
            conferenceSpeechActivity.orderedEndpoints shouldContainExactly listOf(a, b, c, d)
        }

        context("Should fire lastNEndpointsChanged when video becomes available without changing the order") {
            every { a.hasVideoAvailable() } returns false
            every { b.hasVideoAvailable() } returns false
            every { c.hasVideoAvailable() } returns false
            // Fires lastNEndpointsChanged once: the order changes from empty to [a, b, c].
            conferenceSpeechActivity.endpointsChanged(listOf(a, b, c))
            // a is already first, so the order does not change.
            conferenceSpeechActivity.activeSpeakerChanged(a.id)
            conferenceSpeechActivity.dominantEndpoint shouldBe a

            // The dominant speaker turns on its camera while nobody else has video. a stays first.
            every { a.hasVideoAvailable() } returns true
            conferenceSpeechActivity.endpointVideoAvailabilityChanged()
            conferenceSpeechActivity.orderedEndpoints shouldContainExactly listOf(a, b, c)

            lastNEndpointsChangedCalls.tryAcquire(2, 5, TimeUnit.SECONDS) shouldBe true
        }
    }

    companion object {
        fun mockEndpoint(endpointId: String) = mockk<AbstractEndpoint>().apply {
            every { id } returns endpointId
            every { hasVideoAvailable() } returns true
        }
    }
}
