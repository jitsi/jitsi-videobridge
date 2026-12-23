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
package org.jitsi.videobridge.websocket

import io.kotest.core.spec.IsolationMode
import io.kotest.core.spec.style.ShouldSpec
import io.mockk.clearMocks
import io.mockk.mockk
import io.mockk.verify
import org.eclipse.jetty.websocket.api.Session
import org.jitsi.utils.ms
import org.jitsi.utils.secs
import org.jitsi.utils.time.FakeClock

class ColibriWebSocketTest : ShouldSpec() {
    override fun isolationMode() = IsolationMode.InstancePerLeaf

    init {
        // The keepalive ping interval is 15 seconds by default.
        context("Keepalive pings") {
            val clock = FakeClock()
            val session = mockk<Session>(relaxed = true)
            val webSocket = ColibriWebSocket("id", mockk(relaxed = true), clock)
            webSocket.onWebSocketOpen(session)

            should("be sent every interval on an idle socket") {
                try {
                    repeat(4) {
                        clock.elapse(15.secs)
                        webSocket.maybeSendPing()
                    }
                    verify(exactly = 4) { session.sendPing(any(), any()) }
                } finally {
                    webSocket.onWebSocketClose(1000, "done")
                }
            }
            should("not be sent when something was sent within the interval") {
                try {
                    clock.elapse(15.secs)
                    webSocket.sendString("message")
                    clock.elapse(10.secs)
                    webSocket.maybeSendPing()
                    verify(exactly = 0) { session.sendPing(any(), any()) }

                    clock.elapse(5.secs)
                    webSocket.maybeSendPing()
                    verify(exactly = 1) { session.sendPing(any(), any()) }
                } finally {
                    webSocket.onWebSocketClose(1000, "done")
                }
            }
            should("be sent again on the next run after a ping, even if it runs a little early") {
                try {
                    clock.elapse(15.secs)
                    webSocket.maybeSendPing()
                    clearMocks(session, answers = false)
                    clock.elapse(14900.ms)
                    webSocket.maybeSendPing()
                    verify(exactly = 1) { session.sendPing(any(), any()) }
                } finally {
                    webSocket.onWebSocketClose(1000, "done")
                }
            }
        }
    }
}
