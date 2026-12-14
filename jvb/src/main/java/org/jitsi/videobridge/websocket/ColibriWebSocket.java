/*
 * Copyright @ 2017 Atlassian Pty Ltd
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
package org.jitsi.videobridge.websocket;

import org.eclipse.jetty.websocket.api.Callback;
import org.eclipse.jetty.websocket.api.Session;
import org.jitsi.utils.logging2.*;
import org.jitsi.videobridge.*;
import org.jitsi.videobridge.util.*;
import org.jitsi.videobridge.websocket.config.*;

import java.nio.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;

/**
 * @author Boris Grozev
 */
public class ColibriWebSocket implements Session.Listener.AutoDemanding
{
    /**
     * The logger instance used by this {@link ColibriWebSocket}.
     */
    private final Logger logger;

    /**
     * The {@link EventHandler}, if any, associated with this web socket.
     */
    private final EventHandler eventHandler;

    /**
     * The clock used to compute lastSendTime.
     */
    private final Clock clock;

    /** The last time a message was sent on this web socket. Keepalive pings do not count. */
    private Instant lastSendTime = Instant.MIN;

    /** The recurring task to send pings on the connection, if needed. */
    private ScheduledFuture<?> pinger = null;

    /** The {@link Session} associated with this socket, set once the upgrade completes. */
    private volatile Session session;

    /**
     * Initializes a new {@link ColibriWebSocket} instance.
     */
    public ColibriWebSocket(
        String id,
        EventHandler eventHandler
    )
    {
        this(id, eventHandler, Clock.systemUTC());
    }

    /**
     * Initializes a new {@link ColibriWebSocket} instance which uses a specific clock.
     */
    ColibriWebSocket(
        String id,
        EventHandler eventHandler,
        Clock clock
    )
    {
        this.logger = new LoggerImpl(getClass().getName(), new LogContext(Map.of("id", id)));
        this.eventHandler = Objects.requireNonNull(eventHandler, "eventHandler");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public Session getSession()
    {
        return session;
    }

    /**
     * Handles an a text message received on this web socket.
     * @param message the message.
     */
    @Override
    public void onWebSocketText(String message)
    {
        logger.debug(() -> "Received text: " + message);
        eventHandler.webSocketTextReceived(this, message);
    }

    /**
     * Handles the event of this web socket being connected. Finds the
     * destination COLIBRI {@link Endpoint} and authenticates the request
     * based on the password.
     */
    @Override
    public void onWebSocketOpen(Session sess)
    {
        this.session = sess;

        if (WebsocketServiceConfig.config.getSendKeepalivePings())
        {
            pinger = TaskPools.SCHEDULED_POOL.scheduleAtFixedRate(this::maybeSendPing,
                WebsocketServiceConfig.config.getKeepalivePingInterval().toMillis(),
                WebsocketServiceConfig.config.getKeepalivePingInterval().toMillis(),
                TimeUnit.MILLISECONDS);
        }

        eventHandler.webSocketConnected(this);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void onWebSocketClose(int statusCode, String reason)
    {
        session = null;
        eventHandler.webSocketClosed(this, statusCode, reason);
        if (pinger != null)
        {
            pinger.cancel(true);
        }
    }

    public void sendString(String message)
    {
        Session s = session;
        if (s != null)
        {
            // We'll use the async version of sendText since this may be called
            // from multiple threads.  It's just fire-and-forget though, so we
            // don't wait on the result.
            s.sendText(message, Callback.NOOP);
            synchronized (this)
            {
                lastSendTime = clock.instant();
            }
        }
    }

    /**
     * Sends a keepalive ping if no message was sent in the last keepalive ping interval, so that an idle web socket
     * is not closed by the idle timeout.
     */
    void maybeSendPing()
    {
        try
        {
            Instant now = clock.instant();
            synchronized (this)
            {
                // A ping does not update lastSendTime. Otherwise a tick of the pinger that runs a little earlier than
                // a full interval after the previous ping would skip the ping.
                if (Duration.between(lastSendTime, now).
                    compareTo(WebsocketServiceConfig.config.getKeepalivePingInterval()) >= 0)
                {
                    Session s = session;
                    if (s != null)
                    {
                        s.sendPing(ByteBuffer.allocate(0), Callback.NOOP);
                    }
                }
            }
        }
        catch (Exception e)
        {
            logger.error("Error sending websocket ping", e);
        }
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void onWebSocketError(Throwable cause)
    {
        eventHandler.webSocketError(this, cause);
        if (pinger != null)
        {
            pinger.cancel(true);
        }
    }

    public interface EventHandler
    {
        /**
         * Notifies that a specific {@link ColibriWebSocket}
         * instance associated with it has been closed.
         * @param ws the {@link ColibriWebSocket} which has been closed.
         */
        void webSocketClosed(ColibriWebSocket ws, int statusCode, String reason);
        /**
         * Notifies that a specific {@link ColibriWebSocket}
         * instance associated with it has connected.
         * @param ws the {@link ColibriWebSocket} which has connected.
         */
        void webSocketConnected(ColibriWebSocket ws);
        /**
         * Notifies that a message has been received from a
         * specific {@link ColibriWebSocket} instance associated with it.
         * @param ws the {@link ColibriWebSocket} from which a message was received.
         */
        void webSocketTextReceived(ColibriWebSocket ws, String message);

        /**
         * An error occurred for a specific websocket.
         * @param ws the websocket.
         * @param cause the cause of the error.
         */
        void webSocketError(ColibriWebSocket ws, Throwable cause);
    }
}
