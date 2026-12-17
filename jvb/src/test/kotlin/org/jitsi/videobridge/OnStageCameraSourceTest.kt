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
package org.jitsi.videobridge

import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.shouldBe
import org.jitsi.nlj.VideoType
import org.jitsi.videobridge.cc.allocation.createSourceDesc

class OnStageCameraSourceTest : ShouldSpec() {
    init {
        val camera = createSourceDesc(1, 2, 3, "A-v0", "A")
        val desktop = createSourceDesc(4, 5, 6, "B-v1", "B").apply { videoType = VideoType.DESKTOP }
        val disabled = createSourceDesc(7, 8, 9, "C-v0", "C").apply { videoType = VideoType.DISABLED }
        val sources = listOf(camera, desktop, disabled)
        val unknownNames = List(1000) { "unknown-$it" }

        context("anyOnStageSourceIsCamera") {
            should("be true when an endpoint has a camera source on stage") {
                Conference.anyOnStageSourceIsCamera(sources, listOf(listOf("B-v1"), unknownNames + "A-v0")) shouldBe
                    true
            }
            should("be false when the on-stage sources are not camera sources") {
                Conference.anyOnStageSourceIsCamera(sources, listOf(listOf("B-v1", "C-v0"), unknownNames)) shouldBe
                    false
            }
            should("be false when no endpoint has a source on stage") {
                Conference.anyOnStageSourceIsCamera(sources, listOf(emptyList(), emptyList())) shouldBe false
            }
            should("be false when the conference has no camera source") {
                Conference.anyOnStageSourceIsCamera(listOf(desktop), listOf(listOf("A-v0", "B-v1"))) shouldBe false
            }
        }
    }
}
