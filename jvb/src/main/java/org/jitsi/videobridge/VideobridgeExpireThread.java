/*
 * Copyright @ 2015 - Present, 8x8 Inc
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
package org.jitsi.videobridge;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;

import org.jitsi.utils.concurrent.*;
import org.jitsi.utils.logging2.*;
import org.jitsi.videobridge.metrics.*;
import org.jitsi.videobridge.relay.*;

import static org.jitsi.videobridge.VideobridgeExpireThreadConfig.config;

/**
 * Implements a <tt>Thread</tt> which expires the {@link AbstractEndpoint}s and
 * {@link Conference}s of a specific <tt>Videobridge</tt>.
 *
 * @author Lyubomir Marinov
 */
public class VideobridgeExpireThread
{
    /**
     * The <tt>Logger</tt> used by the <tt>VideobridgeExpireThread</tt> class
     * and its instances to print debug information.
     */
    private static final Logger logger =
        new LoggerImpl(VideobridgeExpireThread.class.getName());

    /**
     * The executor which periodically calls {@link #expire(Videobridge)} (if
     * this {@link VideobridgeExpireThread} has been started).
     */
    private static final RecurringRunnableExecutor EXECUTOR
        = new RecurringRunnableExecutor(
            VideobridgeExpireThread.class.getSimpleName());

    /**
     * The executor used to expire the individual {@link AbstractEndpoint}s,
     * {@link Relay}s or {@link Conference}s.
     */
    private static final Executor EXPIRE_EXECUTOR
        = ExecutorUtils.newCachedThreadPool(
            true, VideobridgeExpireThread.class.getSimpleName() + "-channel");

    /**
     * The {@link PeriodicRunnable} registered with {@link #EXECUTOR} which is
     * to run the expire task for this {@link VideobridgeExpireThread} instance.
     */
    private PeriodicRunnable expireRunnable;

    /**
     * The {@link Videobridge} which has its {@link Conference}s expired by this
     * instance.
     */
    private Videobridge videobridge;

    /**
     * Initializes a new {@link VideobridgeExpireThread} instance which is to
     * expire the {@link Conference}s of a specific {@link Videobridge}.
     *
     * @param videobridge the {@link Videobridge} which is to have its
     * {@link Conference}s expired by the new instance.
     */
    public VideobridgeExpireThread(Videobridge videobridge)
    {
        this.videobridge = Objects.requireNonNull(videobridge);
    }

    /**
     * Starts this {@link VideobridgeExpireThread}
     */
    void start()
    {
        Duration expireCheckSleepDuration = config.getInterval();
        logger.info(
            "Starting with " + expireCheckSleepDuration.getSeconds() + " second interval.");

        expireRunnable = new PeriodicRunnable(expireCheckSleepDuration.toMillis())
        {
            @Override
            public void run()
            {
                super.run();

                Videobridge videobridge
                    = VideobridgeExpireThread.this.videobridge;
                if (videobridge != null)
                {
                    expire(videobridge);
                }

                // The current implementation of the executor fails with a
                // concurrent modification exception if we de-register from
                // the thread running run(). So we can not de-register here
                // if videobridge==null, and we will keep running until we get
                // explicitly stop()ed, which is fine.
            }
        };
        EXECUTOR.registerRecurringRunnable(expireRunnable);
    }

    /**
     * Stops this {@link VideobridgeExpireThread}.
     */
    void stop()
    {
        logger.info("Stopping.");
        if (expireRunnable != null)
        {
            EXECUTOR.deRegisterRecurringRunnable(expireRunnable);
        }
        expireRunnable = null;
        videobridge = null;
    }

    /**
     * Expires the {@link Conference}s of a specific {@link Videobridge} which report that they should expire
     * ({@link Conference#shouldExpire()}), and otherwise the endpoints and relays of each conference which report
     * that they should ({@link AbstractEndpoint#shouldExpire()}, {@link Relay#shouldExpire()}). Normally jicofo
     * expires all of these explicitly; this is the backstop for when it does not.
     *
     * @param videobridge the {@link Videobridge} whose conferences, endpoints and relays are to be checked.
     */
    void expire(Videobridge videobridge)
    {
        logger.debug("Running expire()");
        for (Conference conference : videobridge.getConferences())
        {
            // A conference is checked as a whole first. Its endpoints and relays are only checked while it stays,
            // so they live one iteration longer than it would.
            if (conference.shouldExpire())
            {
                logger.info("Conference "
                        + conference.getID() + " should expire, expiring it");
                EXPIRE_EXECUTOR.execute(
                        () -> videobridge.expireConference(conference));
            }
            else
            {
                for (AbstractEndpoint endpoint : conference.getEndpoints())
                {
                    if (endpoint.shouldExpire())
                    {
                        logger.info("Expiring endpoint " + endpoint.getId());
                        EXPIRE_EXECUTOR.execute(endpoint::expire);
                    }
                }
                for (Relay relay : conference.getRelays())
                {
                    if (relay.shouldExpire())
                    {
                        logger.info("Expiring relay " + relay.getId());
                        EXPIRE_EXECUTOR.execute(() -> {
                            if (relay.expire())
                            {
                                VideobridgeMetrics.relaysExpired.inc();
                            }
                        });
                    }
                }
            }
        }
    }
}
