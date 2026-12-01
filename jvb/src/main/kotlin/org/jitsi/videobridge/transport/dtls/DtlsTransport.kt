/*
 * Copyright @ 2018 - present 8x8, Inc.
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

package org.jitsi.videobridge.transport.dtls

import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.fasterxml.jackson.databind.node.ObjectNode
import org.bouncycastle.tls.NamedGroup
import org.bouncycastle.tls.TlsFatalAlert
import org.bouncycastle.tls.TlsFatalAlertReceived
import org.bouncycastle.tls.TlsTimeoutException
import org.ice4j.util.Buffer
import org.jitsi.nlj.dtls.DtlsClient
import org.jitsi.nlj.dtls.DtlsConfig
import org.jitsi.nlj.dtls.DtlsServer
import org.jitsi.nlj.dtls.DtlsStack
import org.jitsi.nlj.srtp.TlsRole
import org.jitsi.nlj.util.BufferPool
import org.jitsi.utils.logging2.Logger
import org.jitsi.utils.logging2.createChildLogger
import org.jitsi.utils.queue.PacketQueue
import org.jitsi.videobridge.util.TaskPools
import org.jitsi.xmpp.extensions.jingle.DtlsFingerprintPacketExtension
import org.jitsi.xmpp.extensions.jingle.IceUdpTransportPacketExtension
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Transport layer which negotiates a DTLS connection and supports
 * decrypting and encrypting data.
 *
 * Incoming DTLS data should be fed into this layer via [dtlsDataReceived],
 * and decrypted DTLS application data will be passed to the
 * [incomingDataHandler], which should be set by an interested party.
 *
 * Outgoing data can be sent via [sendDtlsData] and the encrypted data will
 * be passed to the [outgoingDataHandler], which should be set by an
 * interested party.
 */
class DtlsTransport(parentLogger: Logger, id: String) {
    private val logger = createChildLogger(parentLogger)

    private val running = AtomicBoolean(true)

    @JvmField
    var incomingDataHandler: IncomingDataHandler? = null

    @JvmField
    var outgoingDataHandler: OutgoingDataHandler? = null

    @JvmField
    var eventHandler: EventHandler? = null
    private var dtlsHandshakeComplete = false

    /**
     * Whether the DTLS connection failed with a fatal alert after the handshake, in which case no further DTLS data
     * (SCTP) can be exchanged over it even though SRTP, with the keys already exported, keeps flowing.
     */
    @Volatile
    private var dtlsFailed = false

    val isConnected: Boolean
        get() = dtlsHandshakeComplete

    private val stats = Stats()

    /** Whether to advertise cryptex to peers. */
    var cryptex = false

    val dtlsQueue = object : PacketQueue<Buffer>(
        128,
        null,
        "dtls-queue-$id",
        { buffer: Buffer ->
            try {
                dtlsDataReceived(buffer.buffer, buffer.offset, buffer.length)
                true
            } catch (e: Exception) {
                if (e is TlsFatalAlert || e is TlsFatalAlertReceived) {
                    if (!dtlsFailed) {
                        dtlsFailed = true
                        val message = "The DTLS connection failed, no more DTLS data can be exchanged over it"
                        // An alert we raised was already logged with its cause at error level (DtlsUtils); the peer's
                        // reason for an alert it sent is its own, and often a routine teardown.
                        if (e is TlsFatalAlertReceived) logger.warn(message, e) else logger.error(message, e)
                    }
                } else {
                    logger.warn("Failed to handle DTLS data", e)
                }
                false
            } finally {
                // The DTLS stack copies the data, and the buffer came from the pool (see IceTransport).
                BufferPool.returnBuffer(buffer.buffer)
            }
        },
        TaskPools.IO_POOL,
    ) {
        override fun releasePacket(buffer: Buffer) {
            BufferPool.returnBuffer(buffer.buffer)
        }

        /** Takes ownership of the buffer even when the queue is closed (it is returned to the pool). */
        override fun tryAdd(buffer: Buffer): Boolean = super.tryAdd(buffer).also { accepted ->
            if (!accepted) {
                releasePacket(buffer)
            }
        }
    }

    /**
     * The DTLS stack instance
     */
    private val dtlsStack = DtlsStack(logger).also {
        // Install a handler for when the DTLS stack has decrypted application data available
        it.incomingDataHandler = object : DtlsStack.IncomingDataHandler {
            override fun dataReceived(data: ByteArray, off: Int, len: Int) {
                stats.numPacketsReceived++
                incomingDataHandler?.dtlsAppDataReceived(data, off, len) ?: run {
                    stats.numIncomingPacketsDroppedNoHandler++
                }
            }
        }

        // Install a handler to allow the DTLS stack to send out encrypted data
        it.outgoingDataHandler = object : DtlsStack.OutgoingDataHandler {
            override fun sendData(data: ByteArray, off: Int, len: Int) {
                outgoingDataHandler?.sendData(data, off, len)?.also {
                    stats.numPacketsSent++
                } ?: run {
                    stats.numOutgoingPacketsDroppedNoHandler++
                }
            }
        }

        // Handle DTLS stack events
        it.eventHandler = object : DtlsStack.EventHandler {
            override fun handshakeComplete(
                chosenSrtpProtectionProfile: Int,
                tlsRole: TlsRole,
                keyingMaterial: ByteArray
            ) {
                dtlsHandshakeComplete = true
                eventHandler?.handshakeComplete(chosenSrtpProtectionProfile, tlsRole, keyingMaterial)
            }
        }
    }

    /**
     * Start a DTLS handshake.  The 'role' should have been set before calling this
     * (via [setSetupAttribute]
     */
    fun startDtlsHandshake() {
        logger.info("Starting DTLS handshake, role=${dtlsStack.role?.javaClass?.simpleName}")
        if (dtlsStack.role == null) {
            logger.warn("Starting the DTLS stack before it knows its role")
        }
        try {
            dtlsStack.start()
        } catch (t: TlsTimeoutException) {
            // The remote side did not complete the handshake in time (e.g. it went away). This is not a failure of the
            // bridge.
            logger.warn(
                "DTLS handshake timed out (role=${dtlsStack.role?.javaClass?.simpleName}, " +
                    "versions=${DtlsConfig.config.supportedVersions.joinToString()}, " +
                    "post-quantum=${DtlsConfig.config.offerPostQuantumKeyExchange}, mtu=${DtlsConfig.config.mtu}, " +
                    "packets received=${stats.numPacketsReceived})."
            )
        } catch (t: Throwable) {
            // TODO: we're not doing anything here, should we? or change the log?
            logger.error("Error during DTLS negotiation, closing this transport manager", t)
        }
    }

    /**
     * Applies the peer's `setup` attribute. This is called for every transport update that carries a fingerprint,
     * including the ones that have nothing to do with DTLS (an ICE restart, a trickled candidate), so re-applying
     * the role we already have does nothing and is not logged.
     */
    fun setSetupAttribute(setupAttr: String?) {
        if (setupAttr.isNullOrEmpty()) {
            return
        }
        when (setupAttr.lowercase()) {
            "active" -> {
                if (dtlsStack.actAsServer()) {
                    logger.info("The remote side is acting as DTLS client, we'll act as server")
                }
            }

            "passive" -> {
                if (dtlsStack.actAsClient()) {
                    logger.info("The remote side is acting as DTLS server, we'll act as client")
                }
            }

            else -> {
                logger.error(
                    "The remote side sent an unrecognized DTLS setup value: " +
                        setupAttr
                )
            }
        }
    }

    fun setRemoteFingerprints(remoteFingerprints: Map<String, List<String>>) {
        // Don't pass an empty list to the stack in order to avoid wiping
        // certificates that were contained in a previous request.
        if (remoteFingerprints.isEmpty()) {
            return
        }

        dtlsStack.remoteFingerprints = remoteFingerprints
    }

    /**
     * Describe the properties of this [DtlsTransport] into the given
     * [IceUdpTransportPacketExtension]
     */
    fun describe(iceUdpTransportPe: IceUdpTransportPacketExtension) {
        val fingerprintPE = iceUdpTransportPe.getFirstChildOfType(DtlsFingerprintPacketExtension::class.java) ?: run {
            DtlsFingerprintPacketExtension().also { iceUdpTransportPe.addChildExtension(it) }
        }
        fingerprintPE.setup = when (dtlsStack.role) {
            is DtlsServer -> "passive"
            is DtlsClient -> "active"
            null -> "actpass"
            else -> throw IllegalStateException("Cannot describe role ${dtlsStack.role}")
        }
        fingerprintPE.fingerprint = dtlsStack.localFingerprint
        fingerprintPE.hash = dtlsStack.localFingerprintHashFunction
        if (cryptex) {
            fingerprintPE.cryptex = true
        }
    }

    fun enqueueBuffer(buffer: Buffer) = dtlsQueue.add(buffer)

    /**
     * Notify this layer that DTLS data has been received from the network
     */
    private fun dtlsDataReceived(data: ByteArray, off: Int, len: Int) =
        dtlsStack.processIncomingProtocolData(data, off, len)

    /**
     * Send out DTLS data
     */
    fun sendDtlsData(data: ByteArray, off: Int, len: Int) = dtlsStack.sendApplicationData(data, off, len)

    fun stop() {
        if (running.compareAndSet(true, false)) {
            logger.info("Stopping")
            dtlsStack.close()
        }
    }

    fun getDebugState(): ObjectNode = stats.toJson().apply {
        put("running", running.get())
        put("role", dtlsStack.role?.javaClass?.simpleName ?: "null")
        put("negotiated_protocol_version", dtlsStack.negotiatedProtocolVersion?.toString() ?: "null")
        put("negotiated_group", dtlsStack.negotiatedGroup?.let { NamedGroup.getText(it) } ?: "null")
        put("is_connected", isConnected)
        put("failed", dtlsFailed)
    }

    private data class Stats(
        var numPacketsReceived: Int = 0,
        var numIncomingPacketsDroppedNoHandler: Int = 0,
        var numPacketsSent: Int = 0,
        var numOutgoingPacketsDroppedNoHandler: Int = 0
    ) {
        fun toJson(): ObjectNode = JsonNodeFactory.instance.objectNode().apply {
            put("num_packets_received", numPacketsReceived)
            put("num_incoming_packets_dropped_no_handler", numIncomingPacketsDroppedNoHandler)
            put("num_packets_sent", numPacketsSent)
            put("num_outgoing_packets_dropped_no_handler", numOutgoingPacketsDroppedNoHandler)
        }
    }

    /**
     * A handler for when [DtlsTransport] wants to send data out
     * onto the network
     */
    interface OutgoingDataHandler {
        fun sendData(buf: ByteArray, off: Int, len: Int)
    }

    /**
     * A handler for when [DtlsTransport] has received DTLS application
     * data
     */
    interface IncomingDataHandler {
        fun dtlsAppDataReceived(buf: ByteArray, off: Int, len: Int)
    }

    /**
     * A handler for [DtlsTransport] events
     */
    interface EventHandler {
        /**
         * See [DtlsStack.EventHandler.handshakeComplete]. The same [keyingMaterial] array is passed through, so it
         * is only valid for the duration of the call.
         */
        fun handshakeComplete(chosenSrtpProtectionProfile: Int, tlsRole: TlsRole, keyingMaterial: ByteArray)
    }
}
