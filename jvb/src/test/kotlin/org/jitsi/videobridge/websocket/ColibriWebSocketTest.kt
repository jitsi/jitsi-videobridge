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
import io.mockk.mockk
import io.mockk.verify
import org.eclipse.jetty.websocket.api.Session
import org.jitsi.utils.ms
import org.jitsi.utils.secs
import org.jitsi.utils.time.FakeClock

class ColibriWebSocketTest : ShouldSpec() {
    override fun isolationMode() = IsolationMode.InstancePerLeaf

    init {
        // The default keepalive-ping-interval is 15 seconds.
        context("Keepalive pings") {
            val clock = FakeClock()
            val session = mockk<Session>(relaxed = true)
            val ws = ColibriWebSocket("id", mockk(relaxed = true), clock)
            ws.onWebSocketOpen(session)

            should("be sent on a web socket that never sent a message") {
                try {
                    clock.elapse(15.secs)
                    ws.maybeSendPing()
                    verify(exactly = 1) { session.sendPing(any(), any()) }

                    clock.elapse(15.secs)
                    ws.maybeSendPing()
                    verify(exactly = 2) { session.sendPing(any(), any()) }
                } finally {
                    ws.onWebSocketClose(1000, "test")
                }
            }
            should("be sent at every interval while the web socket stays idle") {
                try {
                    ws.sendString("message")
                    repeat(4) {
                        clock.elapse(15.secs)
                        ws.maybeSendPing()
                    }
                    verify(exactly = 4) { session.sendPing(any(), any()) }
                } finally {
                    ws.onWebSocketClose(1000, "test")
                }
            }
            should("be sent at every interval even when a tick of the pinger runs early") {
                try {
                    clock.elapse(15.secs)
                    ws.maybeSendPing()
                    // The pinger runs at a fixed rate, so the next tick can come a little sooner than a full interval
                    // after the previous ping.
                    clock.elapse(14_999.ms)
                    ws.maybeSendPing()
                    verify(exactly = 2) { session.sendPing(any(), any()) }
                } finally {
                    ws.onWebSocketClose(1000, "test")
                }
            }
            should("not be sent while messages are sent") {
                try {
                    repeat(4) {
                        clock.elapse(5.secs)
                        ws.sendString("message")
                        clock.elapse(5.secs)
                        ws.maybeSendPing()
                    }
                    verify(exactly = 0) { session.sendPing(any(), any()) }

                    clock.elapse(10.secs)
                    ws.maybeSendPing()
                    verify(exactly = 1) { session.sendPing(any(), any()) }
                } finally {
                    ws.onWebSocketClose(1000, "test")
                }
            }
            should("not be sent after the web socket is closed") {
                ws.onWebSocketClose(1000, "test")
                clock.elapse(15.secs)
                ws.maybeSendPing()
                verify(exactly = 0) { session.sendPing(any(), any()) }
            }
        }
    }
}
