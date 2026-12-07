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

import org.jetbrains.annotations.*;
import org.jitsi.nlj.*;
import org.jitsi.utils.dsi.*;
import org.jitsi.utils.logging2.*;
import org.jitsi.videobridge.util.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.*;
import java.util.stream.*;

/**
 * Represents the speech activity of the <tt>Endpoint</tt>s in a
 * <tt>Conference</tt>. Identifies the dominant speaker <tt>Endpoint</tt> in the
 * <tt>Conference</tt> and maintains an ordered list of the <tt>Endpoint</tt>s
 * in the <tt>Conference</tt> sorted by recentness of speaker domination and/or
 * speech activity.
 *
 * @author Lyubomir Marinov
 */
public class ConferenceSpeechActivity
{
    /**
     * The <tt>Logger</tt> used by the <tt>ConferenceSpeechActivity</tt> class
     * and its instances to print debug information.
     */
    private final Logger logger;

    /**
     * The <tt>ActiveSpeakerChangedListener</tt> which listens to
     * {@link #dominantSpeakerIdentification} about changes in the
     * active/dominant speaker in this multipoint conference.
     */
    private final ActiveSpeakerChangedListener<String> activeSpeakerChangedListener
        = ConferenceSpeechActivity.this::activeSpeakerChanged;

    /**
     * The <tt>DominantSpeakerIdentification</tt> instance which detects/identifies the active/dominant speaker in a
     * conference.
     */
    private DominantSpeakerIdentification<String> dominantSpeakerIdentification;

    /**
     * The listener to be notified when the dominant speaker or endpoint order changes.
     */
    private Listener listener;

    /**
     * The list of endpoints ordered by speech activity alone with the dominant speaker at the beginning of the list
     * i.e. the dominant speaker history. This contains all endpoints in the conference, including those that have
     * never been the dominant speaker. Such endpoints are listed after endpoints which have been the dominant speaker,
     * but the order among themselves is not specified.
     * This is used internally when the list of all endpoints is required (e.g. for bandwidth allocation decisions).
     */
    private final List<AbstractEndpoint> endpointsBySpeechActivity = new ArrayList<>();

    /**
     * The list of endpoints in "LastN" order. That is, endpoints currently sending video are at the top of the list,
     * ordered by speech activity, followed by the rest of the endpoints (again in speech activity order).
     */
    private @NotNull List<AbstractEndpoint> endpointsInLastNOrder = new ArrayList<>();

    /**
     * The list of endpoints which have been "dominant speaker" ordered by speech activity (with the current dominant
     * speaker at the beginning). This differs from {@link #endpointsBySpeechActivity} in that it does not necessarily
     * contain all endpoints in the conference.
     *
     * This is used when signaling "recent speakers" to endpoints.
     *
     * We add 1 to the configured number of recent speakers to account for the dominant speaker.
     */
    @NotNull
    private final RecentSpeakersList<AbstractEndpoint> recentSpeakers
            = new RecentSpeakersList<>(ConferenceSpeechActivityConfig.config.getRecentSpeakersCount() + 1);

    /**
     * Whether we're currently in a period of silence. With silence detection enabled we initialize to `true` because
     * (the {@link #dominantSpeakerIdentification} will fire an initial "silence" event and we don't want to act on it.
     */
    private boolean inSilence = ConferenceSpeechActivityConfig.config.getEnableSilenceDetection();

    /**
     * The <tt>Object</tt> used to synchronize the access to the state of this
     * instance.
     */
    private final Object syncRoot = new Object();

    public ConferenceSpeechActivity(@NotNull Listener listener)
    {
        this(listener, null);
    }

    /**
     * Initializes a new <tt>ConferenceSpeechActivity</tt> instance.
     *
     * @param listener the listener to be notified when the dominant speaker or endpoint order change.
     */
    public ConferenceSpeechActivity(@NotNull Listener listener, Logger parentLogger)
    {
        this.listener = Objects.requireNonNull(listener, "listener");
        logger =
                parentLogger == null ?
                        new LoggerImpl(ConferenceSpeechActivity.class.getName()) :
                        parentLogger.createChildLogger(ConferenceSpeechActivity.class.getName());

        long silenceTimeoutMs = -1;
        if (ConferenceSpeechActivityConfig.config.getEnableSilenceDetection())
        {
            silenceTimeoutMs = ConferenceSpeechActivityConfig.config.getSilenceDetectionTimeout().toMillis();

        }
        dominantSpeakerIdentification = new DominantSpeakerIdentification<>(silenceTimeoutMs);

        dominantSpeakerIdentification.addActiveSpeakerChangedListener(activeSpeakerChangedListener);
        int numLoudestToTrack = LoudestConfig.Companion.getRouteLoudestOnly() ?
                LoudestConfig.Companion.getNumLoudest() : 0;
        dominantSpeakerIdentification.setLoudestConfig(numLoudestToTrack,
                (int)(LoudestConfig.Companion.getEnergyExpireTime().toMillis()),
                LoudestConfig.Companion.getEnergyAlphaPct());
    }

    boolean isInSilence()
    {
        return inSilence;
    }

    /**
     * Notifies this instance that the underlying {@code dominant speaker identification} has elected a new
     * active/dominant speaker.
     *
     * @param id the ID of the new active/dominant speaker or null if a period of silence began.
     */
    protected void activeSpeakerChanged(@Nullable String id)
    {
        final Listener listener = this.listener;
        if (listener == null)
        {
            return;
        }

        logger.trace(() -> "The dominant speaker is now " + id + ".");

        boolean endpointListChanged;
        boolean dominantSpeakerChanged;
        synchronized (syncRoot)
        {
            if (id == null)
            {
                endpointListChanged = false;
                dominantSpeakerChanged = false;
                if (!inSilence)
                {
                    inSilence = true;
                }
            }
            else
            {
                dominantSpeakerChanged = true;
                if (inSilence)
                {
                    inSilence = false;
                }

                AbstractEndpoint endpoint
                        = endpointsBySpeechActivity.stream()
                        .filter(e -> id.equals(e.getId()))
                        .findFirst().orElse(null);
                // Move this endpoint to the top of our sorted list
                if (!endpointsBySpeechActivity.remove(endpoint))
                {
                    logger.warn("Got active speaker notification for an unknown endpoint: " + id + ", ignoring");
                    return;
                }
                endpointsBySpeechActivity.add(0, endpoint);

                recentSpeakers.promote(endpoint);

                endpointListChanged = updateLastNEndpoints();
            }
        }

        TaskPools.IO_POOL.execute(() -> {
            listener.recentSpeakersChanged(recentSpeakers.getRecentSpeakers(), dominantSpeakerChanged, inSilence);
            if (endpointListChanged)
            {
                listener.lastNEndpointsChanged();
            }
        });
    }

    /**
     * Re-calculates the list of endpoints in LastN order ({@link #endpointsInLastNOrder}) based on the speech activity
     * and video availability.
     *
     * @return {@code true} if the call resulted in a change of the ordered list of endpoints, and {@code false}
     * otherwise.
     */
    boolean updateLastNEndpoints()
    {
        synchronized (syncRoot)
        {
            Map<Boolean, List<AbstractEndpoint>> byVideoAvailable
                    = endpointsBySpeechActivity.stream()
                        .collect(Collectors.groupingBy(AbstractEndpoint::hasVideoAvailable));

            List<AbstractEndpoint> newEndpointsInLastNOrder = new ArrayList<>(endpointsBySpeechActivity.size());
            newEndpointsInLastNOrder.addAll(byVideoAvailable.getOrDefault(true, Collections.emptyList()));
            newEndpointsInLastNOrder.addAll(byVideoAvailable.getOrDefault(false, Collections.emptyList()));

            if (!newEndpointsInLastNOrder.equals(endpointsInLastNOrder))
            {
                endpointsInLastNOrder = Collections.unmodifiableList(newEndpointsInLastNOrder);
                return true;
            }

            return false;
        }
    }

    void expire()
    {
        synchronized (syncRoot)
        {
            if (dominantSpeakerIdentification != null)
            {
                dominantSpeakerIdentification.removeActiveSpeakerChangedListener(activeSpeakerChangedListener);
            }
            this.listener = null;
            this.dominantSpeakerIdentification = null;
            endpointsBySpeechActivity.clear();
            endpointsInLastNOrder = Collections.emptyList();
        }
    }

    /**
     * Gets the <tt>Endpoint</tt> which is the dominant speaker in the
     * multipoint conference represented by this instance.
     *
     * @return the <tt>Endpoint</tt> which is the dominant speaker in the
     * multipoint conference represented by this instance or <tt>null</tt>
     */
    public AbstractEndpoint getDominantEndpoint()
    {
        synchronized (syncRoot)
        {
            return recentSpeakers.getRecentSpeakers().stream().findFirst().orElse(null);
        }
    }

    /**
     * Gets a read-only list of endpoints in "LastN" order.
     *
     * @return a read-only list of endpoints in "LastN" order.
     */
    public List<AbstractEndpoint> getOrderedEndpoints()
    {
        return endpointsInLastNOrder;
    }

    /**
     * Get a list of recent speakers (including the current dominant one at the top of the list).
     */
    @NotNull
    public List<String> getRecentSpeakers()
    {
        return recentSpeakers.getRecentSpeakers().stream()
                .map(AbstractEndpoint::getId).collect(Collectors.toList());
    }

    /**
     * Query whether an endpoint is a recent speaker.
     */
    public boolean isRecentSpeaker(AbstractEndpoint endpoint)
    {
        return recentSpeakers.isRecentSpeaker(endpoint);
    }

    public boolean isAmongLoudest(String endpointId)
    {
        return dominantSpeakerIdentification.isAmongLoudest(endpointId);
    }

    /**
     * Notifies this instance that a new audio level was received or measured by an <tt>Endpoint</tt>.
     *
     * @param endpoint the endpoint for which a new audio level was received or measured
     * @param level the new audio level which was received or measured
     * @return The current energy rank and related data.
     */
    public SpeakerRanking levelChanged(@NotNull AbstractEndpoint endpoint, long level)
    {
        DominantSpeakerIdentification<String> dsi = this.dominantSpeakerIdentification;
        return dsi != null ? dsi.levelChanged(endpoint.getId(), (int) level) : null;
    }

    /**
     * Notifies this instance that the list of endpoints changed.
     */
    public void endpointsChanged(List<AbstractEndpoint> conferenceEndpoints)
    {
        boolean endpointsListChanged;
        boolean dominantSpeakerChanged;
        boolean recentSpeakersChanged;
        // The list of endpoints may have changed, sync our list to make sure it matches.
        synchronized (syncRoot)
        {
            // Remove any endpoints we have that are no longer in the conference
            AbstractEndpoint previousDominantSpeaker
                    = endpointsBySpeechActivity.isEmpty() ? null : endpointsBySpeechActivity.get(0);
            endpointsListChanged = endpointsBySpeechActivity.removeIf(ep -> !conferenceEndpoints.contains(ep));
            recentSpeakersChanged = recentSpeakers.removeAllExcept(conferenceEndpoints);
            // Add any endpoints from the conf we don't have to the end of our list
            for (AbstractEndpoint conferenceEndpoint : conferenceEndpoints)
            {
                if (!endpointsBySpeechActivity.contains(conferenceEndpoint))
                {
                    endpointsBySpeechActivity.add(conferenceEndpoint);
                    endpointsListChanged = true;
                }
            }
            AbstractEndpoint newDominantSpeaker
                    = endpointsBySpeechActivity.isEmpty() ? null : endpointsBySpeechActivity.get(0);
            dominantSpeakerChanged = !Objects.equals(previousDominantSpeaker, newDominantSpeaker);
            recentSpeakersChanged |= dominantSpeakerChanged;

            if (endpointsListChanged)
            {
                endpointsListChanged = updateLastNEndpoints();
            }
        }

        if (recentSpeakersChanged || endpointsListChanged)
        {
            final boolean finalRecentSpeakersChanged = recentSpeakersChanged;
            final boolean finalEndpointsChanged = endpointsListChanged;
            final Listener listener = this.listener;
            if (listener == null)
            {
                return;
            }
            TaskPools.IO_POOL.execute(() -> {
                if (finalRecentSpeakersChanged)
                {
                    listener.recentSpeakersChanged(
                            recentSpeakers.getRecentSpeakers(), dominantSpeakerChanged, inSilence);
                }
                if (finalEndpointsChanged)
                {
                    listener.lastNEndpointsChanged();
                }
            });
        }
    }

    /**
     * Notifies this instance that the video type of a source changed. Fires {@link Listener#lastNEndpointsChanged()}
     * even when the LastN order stays the same, because the bitrate controllers use the video type to compute the
     * effective constraints of a source. For example, when the dominant speaker turns on its camera while nobody else
     * has video, the order does not change, but the source must start being allocated.
     */
    public void endpointVideoAvailabilityChanged()
    {
        synchronized (syncRoot)
        {
            updateLastNEndpoints();
        }
        TaskPools.IO_POOL.execute(() -> {
            try
            {
                listener.lastNEndpointsChanged();
            }
            catch (Throwable e)
            {
                logger.warn("Failed to fire event", e);
            }
        });
    }

    /**
     * Gets a JSON representation of the parts of this object's state that
     * are deemed useful for debugging.
     */
    public ObjectNode getDebugState(@NotNull DebugStateMode mode)
    {
        ObjectMapper mapper = new ObjectMapper();
        ObjectNode debugState = JsonNodeFactory.instance.objectNode();

        AbstractEndpoint dominantEndpoint = getDominantEndpoint();
        debugState.put("dominantEndpoint", dominantEndpoint == null ? "null" : dominantEndpoint.getId());
        if (mode != DebugStateMode.FULL)
        {
            return debugState;
        }

        DominantSpeakerIdentification<String> dsi = this.dominantSpeakerIdentification;
        if (dsi != null)
        {
            debugState.set("dominantSpeakerIdentification", dsi.doGetJSON());
        }
        else
        {
            debugState.putNull("dominantSpeakerIdentification");
        }
        synchronized (syncRoot)
        {
            debugState.set("endpointsBySpeechActivity",
                mapper.valueToTree(endpointsBySpeechActivity.stream().map(AbstractEndpoint::getId)
                    .collect(Collectors.toList())));
            debugState.set("endpointsInLastNOrder",
                mapper.valueToTree(endpointsInLastNOrder.stream().map(AbstractEndpoint::getId)
                    .collect(Collectors.toList())));
        }

        return debugState;
    }

    interface Listener
    {
        /**
         * The list of recent speakers changed (either because a new dominant speaker was promoted, or because an
         * endpoint was removed).
         * @param recentSpeakers the new list of recent speakers (including the dominant speaker at index 0).
         * @param dominantSpeakerChanged whether the dominant speaker changed.
         * @param silence whether we're in a period of silence
         */
        void recentSpeakersChanged(
                List<AbstractEndpoint> recentSpeakers,
                boolean dominantSpeakerChanged,
                boolean silence);
        void lastNEndpointsChanged();
    }
}
