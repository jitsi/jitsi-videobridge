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

package org.jitsi.nlj.dtls

import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.fasterxml.jackson.databind.node.ObjectNode
import org.bouncycastle.tls.AlertDescription
import org.bouncycastle.tls.Certificate
import org.bouncycastle.tls.DTLSTransport
import org.bouncycastle.tls.DatagramTransport
import org.bouncycastle.tls.NamedGroup
import org.bouncycastle.tls.ProtocolVersion
import org.bouncycastle.tls.TlsFatalAlert
import org.jitsi.nlj.srtp.TlsRole
import org.jitsi.nlj.util.BufferPool
import org.jitsi.utils.concurrent.ArrayBlockingQueueWithShutdown
import org.jitsi.utils.logging2.Logger
import org.jitsi.utils.logging2.LoggerImpl
import org.jitsi.utils.logging2.cdebug
import org.jitsi.utils.logging2.createChildLogger
import java.nio.ByteBuffer
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.min

/**
 * A DTLS stack implementation, which can act as either the DTLS server or DTLS client, and can be used
 * for negotiating the DTLS connection and sending and receiving data over that connection.
 *
 * This class does not directly communicate with the network in any way.  Raw DTLS packets must be fed into
 * this stack via the [processIncomingProtocolData] method.  [incomingDataHandler] will be invoked with the
 * decrypted, application data sent over the connection.
 *
 * Data can be sent through the DTLS connection via [sendApplicationData]; it will be encrypted by the stack and
 * then sent out via the [outgoingDataHandler], which must be set to have the data go anywhere interesting :)
 *
 * [eventHandler] will be invoked when any events occur.
 *
 * After wiring up all the handlers, to start a connection the stack must be told which role to fullfil: client
 * or server.  This can be done by calling either the [actAsClient] or [actAsServer] methods.  Once the role has
 * been set, [start] can be called to start the negotiation.
 */
class DtlsStack(
    parentLogger: Logger,
    /**
     * The certificate info for this particular [DtlsStack] instance. It is saved per instance because the global one
     * might be refreshed. Tests pass their own.
     */
    private val certificateInfo: CertificateInfo = DtlsStack.certificateInfo
) {
    private val logger = createChildLogger(parentLogger)
    private val roleSet = CountDownLatch(1)

    /**
     * The configured MTU, read once so that an invalid value fails when the stack is created rather than inside
     * BouncyCastle's send path during the handshake.
     */
    private val mtu = DtlsConfig.config.mtu

    val localFingerprintHashFunction: String
        get() = certificateInfo.localFingerprintHashFunction

    val localFingerprint: String
        get() = certificateInfo.localFingerprint

    /**
     * The remote fingerprints sent to us over the signaling path.
     */
    var remoteFingerprints: Map<String, List<String>> = mapOf()

    /**
     * A handler which will be invoked when DTLS application data is received
     */
    var incomingDataHandler: IncomingDataHandler? = null

    /**
     * The method [DtlsStack] will invoke when it wants to send DTLS data out onto the network.
     */
    var outgoingDataHandler: OutgoingDataHandler? = null

    /**
     * Handle to be invoked when events occur
     */
    var eventHandler: EventHandler? = null

    private val incomingProtocolData = ArrayBlockingQueueWithShutdown<ByteBuffer>(QUEUE_SIZE, true)
    private var numPacketDropsQueueFull = 0

    /**
     * The [DtlsRole] 'plugin' that will determine how this stack operates (as a client
     * or a server).  A call to [actAsClient] or [actAsServer] must be made to fill out
     * this role and successfully call [start]
     */
    var role: DtlsRole? = null
        private set

    /**
     * The DTLS protocol version that was negotiated, or null if the handshake has not completed.
     */
    val negotiatedProtocolVersion: ProtocolVersion?
        get() = role?.negotiatedProtocolVersion

    /**
     * The key exchange group ([NamedGroup]) that was negotiated, or null if the handshake has not completed or was
     * not a DTLS 1.3 handshake (the group is not recorded for DTLS 1.2).
     */
    val negotiatedGroup: Int?
        get() = role?.negotiatedGroup

    /**
     * A buffer we'll use to receive data from [dtlsTransport].
     */
    private val dtlsAppDataBuf = ByteArray(1500)

    /**
     * The negotiated DTLS transport.  This is used to read and write DTLS application data.
     */
    private var dtlsTransport: DTLSTransport? = null

    /**
     * The [DatagramTransport] implementation we use for this stack.
     */
    private val datagramTransport: DatagramTransport = DatagramTransportImpl(logger)

    /**
     * Set the role to server, unless it already is one.
     *
     * The role is re-applied whenever the peer signals its `setup` attribute again, which it does on every
     * transport update and not only when something about DTLS changed. Building a new [DtlsRole] each time would
     * replace the one that has already negotiated the connection with one that never will, so repeating the role
     * we already have is a no-op.
     *
     * @return true if the role changed.
     */
    fun actAsServer(): Boolean {
        if (role is DtlsServer) {
            return false
        }
        warnIfRoleChangesAfterStart("server")
        role = DtlsServer(
            datagramTransport,
            certificateInfo,
            { chosenSrtpProfile, tlsRole, keyingMaterial ->
                eventHandler?.handshakeComplete(chosenSrtpProfile, tlsRole, keyingMaterial)
            },
            this::verifyAndValidateRemoteCertificate,
            logger
        )
        roleSet.countDown()
        return true
    }

    /** Set the role to client, unless it already is one. See [actAsServer]. */
    fun actAsClient(): Boolean {
        if (role is DtlsClient) {
            return false
        }
        warnIfRoleChangesAfterStart("client")
        role = DtlsClient(
            datagramTransport,
            certificateInfo,
            { chosenSrtpProfile, tlsRole, keyingMaterial ->
                eventHandler?.handshakeComplete(chosenSrtpProfile, tlsRole, keyingMaterial)
            },
            this::verifyAndValidateRemoteCertificate,
            logger
        )
        roleSet.countDown()
        return true
    }

    /**
     * The stack has been started with the role it has now, so replacing that role leaves it with one that was
     * never started while [dtlsTransport] keeps running the old one. Nothing in the stack does this today, and
     * the peer is not supposed to change its `setup` after the handshake, so log loudly if it happens.
     */
    private fun warnIfRoleChangesAfterStart(newRole: String) {
        if (dtlsTransport != null) {
            logger.warn("Changing the DTLS role to $newRole after the stack was started with ${role?.javaClass}.")
        }
    }

    /**
     * 'start' this stack, in whatever role it has been told to operate (client or server).  If a role
     * has not yet been yet (via [actAsServer] or [actAsClient]), then it will block until the role
     * has been set.
     */
    fun start() {
        roleSet.await()

        dtlsTransport = role?.start()
        // There is a bit of a race here: It's technically possible the
        // far side could finish the handshake and send a message before
        // this side assigns dtlsTransport here.  If so, that message
        // would be passed to #processIncomingProtocolData and put in
        // incomingProtocolData, but, since dtlsTransport won't be set
        // yet, we won't 'receive' it yet.  Check for any incoming packets
        // here, to handle this case.
        processIncomingProtocolData()
    }

    fun close() {
        datagramTransport.close()

        incomingProtocolData.shutdown()
        incomingProtocolData.forEach {
            BufferPool.returnBuffer(it.array())
        }
        incomingProtocolData.clear()
    }

    /**
     * Checks that a specific [Certificate] matches the remote fingerprints sent to us over the signaling path.
     *
     * A failure is reported as a [TlsFatalAlert]: `bad_certificate` when the certificate does not match or cannot
     * be parsed, `internal_error` for anything else. BouncyCastle only handles its own [TlsFatalAlert],
     * [java.io.IOException] and [RuntimeException]: a checked exception such as [DtlsUtils.DtlsException] or a
     * [org.jitsi.metaconfig.ConfigException] would escape its handshake code without aborting the handshake, so no
     * alert would be sent to the peer, which would then keep retransmitting until its own handshake timeout.
     */
    private fun verifyAndValidateRemoteCertificate(remoteCertificate: Certificate?) {
        if (remoteCertificate == null) {
            // BouncyCastle passes an empty chain rather than null, so this is only a guard.
            throw TlsFatalAlert(AlertDescription.bad_certificate, "Remote certificate was null")
        }
        try {
            DtlsUtils.verifyAndValidateCertificate(remoteCertificate, remoteFingerprints)
        } catch (e: DtlsUtils.DtlsException) {
            throw TlsFatalAlert(AlertDescription.bad_certificate, e.message, e)
        } catch (e: IllegalArgumentException) {
            // A certificate in the chain is not valid DER.
            throw TlsFatalAlert(AlertDescription.bad_certificate, e.message, e)
        } catch (e: TlsFatalAlert) {
            throw e
        } catch (e: Exception) {
            throw TlsFatalAlert(AlertDescription.internal_error, e.message, e)
        }
        logger.cdebug { "Fingerprints verified." }
    }

    fun sendApplicationData(data: ByteArray, off: Int, len: Int) {
        dtlsTransport?.send(data, off, len)
    }

    private fun processIncomingProtocolData() {
        var bytesReceived: Int
        do {
            val bufCopy2: ByteArray? = synchronized(dtlsAppDataBuf) {
                bytesReceived = dtlsTransport?.receive(dtlsAppDataBuf, 0, 1500, 1) ?: -1

                if (bytesReceived > 0) {
                    // Copy again to copy out of dtlsAppDataBuf, which we re-use.
                    BufferPool.getBuffer(bytesReceived).apply {
                        System.arraycopy(dtlsAppDataBuf, 0, this, 0, bytesReceived)
                    }
                } else {
                    null
                }
            }
            if (bufCopy2 != null) {
                incomingDataHandler?.dataReceived(bufCopy2, 0, bytesReceived)
            }
        } while (bytesReceived > 0)
    }

    /**
     * We get 'pushed' the data from a lower transport layer, but bouncycastle wants to 'pull' the data
     * itself.  To mimic this, we put the received data into a queue, and then 'pull' it through ourselves by
     * calling 'receive' on the negotiated [DTLSTransport].
     *
     * Note: the data we get here may be a DTLS protocol packet and therefore won't generate anything
     * to be received by [dtlsTransport] or a DTLS app packet (data sent over DTLS after the handshake has
     * completed) and will result in data being received through [dtlsTransport].  It's possible, though,
     * that the handshake has finished and the far end has sent application data but we've not yet set
     * [dtlsTransport], so we "miss" it.  We don't lose this data, but it will sit inside of [incomingProtocolData]
     * until the next packet comes through.  This means that we must make a copy of the buffer we receive, as we
     * won't necessarily be done with it by the time this method completes.
     */
    fun processIncomingProtocolData(data: ByteArray, off: Int, len: Int) {
        val bufCopy = BufferPool.getBuffer(len).apply {
            System.arraycopy(data, off, this, 0, len)
        }
        if (!incomingProtocolData.offer(ByteBuffer.wrap(bufCopy, 0, len))) {
            BufferPool.returnBuffer(bufCopy)
            if (!incomingProtocolData.isShutdown) {
                logger.warn("DTLS stack queue full, dropping packet")
                numPacketDropsQueueFull++
            }
        }

        processIncomingProtocolData()
    }

    fun getDebugState(): ObjectNode = JsonNodeFactory.instance.objectNode().apply {
        put("localFingerprintHashFunction", certificateInfo.localFingerprintHashFunction)
        put("localFingerprint", certificateInfo.localFingerprint)
        put("remoteFingerprints", remoteFingerprints.map { (hash, fp) -> "$hash: $fp" }.joinToString())
        put("role", (role?.javaClass ?: "null").toString())
        put("negotiated_protocol_version", negotiatedProtocolVersion?.toString() ?: "null")
        put("negotiated_group", negotiatedGroup?.let { NamedGroup.getText(it) } ?: "null")
        put("certificate_curve", certificateInfo.curve.curveName)
        put("signature_algorithm", role?.signatureAlgorithm?.displayName() ?: "null")
        put("num_packet_drops_queue_full", numPacketDropsQueueFull)
    }

    companion object {
        private const val QUEUE_SIZE = 50

        /** IP/UDP overhead constants, as in [org.bouncycastle.tls.UDPTransport]. */
        private const val MIN_IP_OVERHEAD = 20
        private const val MAX_IP_OVERHEAD = MIN_IP_OVERHEAD + 64
        private const val UDP_OVERHEAD = 8
        private val companionLogger = LoggerImpl(DtlsStack::class.java.name)

        /**
         * Because generating the certificateInfo can be expensive, we generate a single
         * one to be used everywhere which expires in 24 hours (when we'll generate
         * another one).
         */
        private val syncRoot: Any = Any()

        /** When the last attempt to generate a new certificate was started; refreshes are at most one per minute. */
        private var lastRefreshAttemptMs = 0L

        private var certificateInfo: CertificateInfo = DtlsUtils.generateCertificateInfo()
            get() = synchronized(syncRoot) {
                val expirationPeriodMs = Duration.ofDays(1).toMillis()
                val now = System.currentTimeMillis()
                if (field.creationTimestampMs + expirationPeriodMs < now &&
                    lastRefreshAttemptMs + Duration.ofMinutes(1).toMillis() < now
                ) {
                    lastRefreshAttemptMs = now
                    // TODO: avoid creating our own thread
                    thread {
                        try {
                            val newCertificateInfo = DtlsUtils.generateCertificateInfo()
                            synchronized(syncRoot) { field = newCertificateInfo }
                        } catch (t: Throwable) {
                            // Keep the old certificate, which is valid for 7 days from its generation. Retried on
                            // the next access after a minute.
                            companionLogger.error("Failed to generate a new DTLS certificate", t)
                        }
                    }
                }
                return field
            }
    }

    /**
     * An implementation of [DatagramTransport] which 'receives' from the queue in [DtlsStack] and sends out
     * via [DtlsStack]'s [outgoingDataHandler]
     */
    inner class DatagramTransportImpl(parentLogger: Logger) : DatagramTransport {
        private val logger = createChildLogger(parentLogger)

        override fun receive(buf: ByteArray, off: Int, len: Int, waitMillis: Int): Int {
            val data = try {
                incomingProtocolData.poll(waitMillis.toLong(), TimeUnit.MILLISECONDS) ?: return -1
            } catch (ie: InterruptedException) {
                return -1
            }
            val length = min(len, data.limit())
            if (length < data.limit()) {
                logger.warn(
                    "Passed buffer size ($len) was too small to hold incoming data size (${data.limit()}); " +
                        "data was truncated"
                )
            }
            System.arraycopy(data.array(), data.arrayOffset(), buf, off, length)
            BufferPool.returnBuffer(data.array())
            return length
        }

        override fun send(buf: ByteArray, off: Int, len: Int) {
            outgoingDataHandler?.sendData(buf, off, len)
        }

        /**
         * Receive limit computation copied from [org.bouncycastle.tls.UDPTransport]. We are prepared to receive
         * anything up to a full Ethernet-sized datagram, whatever we assume about the path MTU for sending.
         */
        override fun getReceiveLimit(): Int = 1500 - MIN_IP_OVERHEAD - UDP_OVERHEAD

        /**
         * Send limit computed as in [org.bouncycastle.tls.UDPTransport], but from the configured MTU rather than
         * the interface MTU. BouncyCastle fragments handshake flights to fit it (application data records are
         * bounded separately). A datagram larger than the path MTU is lost, dropped if DF is set or fragmented and
         * then likely dropped, which stalls the handshake until it is retransmitted.
         */
        override fun getSendLimit(): Int = mtu - MAX_IP_OVERHEAD - UDP_OVERHEAD

        override fun close() {}
    }

    interface IncomingDataHandler {
        /**
         * Notify the handler that data has been received.  The handler takes ownership of the passed
         * buffer, and it should be returned to the buffer pool when done with it.
         */
        fun dataReceived(data: ByteArray, off: Int, len: Int)
    }

    interface OutgoingDataHandler {
        fun sendData(data: ByteArray, off: Int, len: Int)
    }

    interface EventHandler {
        /**
         * Notify the handler that the handshake completed. [keyingMaterial] is only valid for the duration of the
         * call: it is overwritten with zeros after the call, so a handler that needs it later must copy it.
         */
        fun handshakeComplete(chosenSrtpProtectionProfile: Int, tlsRole: TlsRole, keyingMaterial: ByteArray)
    }
}
