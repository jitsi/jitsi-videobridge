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

package org.jitsi.nlj.dtls

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.core.spec.IsolationMode
import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.shouldBe
import org.bouncycastle.crypto.util.PrivateKeyFactory
import org.bouncycastle.tls.AlertDescription
import org.bouncycastle.tls.Certificate
import org.bouncycastle.tls.CertificateRequest
import org.bouncycastle.tls.ClientCertificateType
import org.bouncycastle.tls.DTLSClientProtocol
import org.bouncycastle.tls.DTLSServerProtocol
import org.bouncycastle.tls.DatagramTransport
import org.bouncycastle.tls.DefaultTlsClient
import org.bouncycastle.tls.DefaultTlsServer
import org.bouncycastle.tls.ExporterLabel
import org.bouncycastle.tls.NamedGroup
import org.bouncycastle.tls.ProtocolVersion
import org.bouncycastle.tls.SignatureAndHashAlgorithm
import org.bouncycastle.tls.TlsAuthentication
import org.bouncycastle.tls.TlsContext
import org.bouncycastle.tls.TlsCredentialedSigner
import org.bouncycastle.tls.TlsCredentials
import org.bouncycastle.tls.TlsFatalAlert
import org.bouncycastle.tls.TlsSRTPUtils
import org.bouncycastle.tls.TlsServerCertificate
import org.bouncycastle.tls.TlsUtils
import org.bouncycastle.tls.UseSRTPData
import org.bouncycastle.tls.crypto.TlsCryptoParameters
import org.bouncycastle.tls.crypto.impl.bc.BcDefaultTlsCredentialedSigner
import org.bouncycastle.tls.crypto.impl.bc.BcTlsCrypto
import org.jitsi.nlj.resources.logging.StdoutLogger
import org.jitsi.nlj.srtp.SrtpConfig
import org.jitsi.nlj.srtp.SrtpUtil
import org.jitsi.nlj.srtp.TlsRole
import java.io.IOException
import java.util.Hashtable
import java.util.Vector
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Level
import kotlin.concurrent.thread

/**
 * Verifies that a [DtlsStack] with DTLS 1.3 and the post-quantum key exchange enabled (the defaults) negotiates
 * correctly with a remote endpoint which supports less, in both the client and the server role, and that the two
 * sides still agree on the SRTP keying material:
 * - Falls back to DTLS 1.2 when the remote endpoint only supports DTLS 1.2.
 * - Falls back to a classical key exchange (X25519) when the remote endpoint supports DTLS 1.3 but not the
 *   X25519MLKEM768 hybrid.
 *
 * Also verifies that the stack rejects the peer's certificate when it does not match the signaled fingerprint, in
 * both roles and with both DTLS versions (DTLS 1.3 routes the certificates through different code than DTLS 1.2),
 * and that unsigned (RFC 9925) certificates on both sides, as `use-alg-unsigned` produces, handshake in both roles
 * and with both versions. The same goes for a certificate with a secp384r1 key, as `certificate-curve` produces,
 * on either side, including the choice of the signature hash (SHA-384, or SHA-256 for a DTLS 1.2 peer that does not
 * accept SHA-384).
 *
 * The remote endpoint is a plain BouncyCastle DTLS peer (whose default supported groups do not include the hybrid),
 * standing in for e.g. a browser. It can't be another [DtlsStack], because the DTLS versions and groups are
 * configured globally, so two stacks in the same JVM always agree on them.
 */
class DtlsVersionNegotiationTest : ShouldSpec() {
    override fun isolationMode(): IsolationMode = IsolationMode.InstancePerLeaf

    private val logger = StdoutLogger(_level = Level.OFF)

    /** The result of a handshake on one side of the connection. */
    private class HandshakeResult(
        val protocolVersion: ProtocolVersion?,
        val group: Int?,
        val srtpProtectionProfile: Int,
        val srtpKeyingMaterial: ByteArray,
        /** The array a [DtlsStack] passed to its handler, which it overwrites when the handler returns. */
        val handlerKeyingMaterial: ByteArray? = null,
        /** Whether a [DtlsStack]'s BouncyCastle session still had a live master secret after the handshake. */
        val sessionMasterSecretAlive: Boolean? = null
    )

    /** See [TlsServerImpl.sessionMasterSecretAlive]. Fails if the stack has no session with a master secret. */
    private fun DtlsStack.sessionMasterSecretAlive(): Boolean = when (val role = role) {
        is DtlsServer -> role.sessionMasterSecretAlive
        is DtlsClient -> role.sessionMasterSecretAlive
        else -> null
    } ?: throw IllegalStateException("The stack has no session with a master secret")

    /**
     * Runs a handshake between a [DtlsStack] in the server role and a BouncyCastle peer supporting [peerVersions].
     * Both use unsigned certificates if [unsigned]. The peer sends the extended master secret extension (RFC 7627)
     * if [peerExtendedMasterSecret]. The key of the stack's certificate is on [curve] and the one of the peer's on
     * [peerCurve]. The peer only accepts signatures with [peerAccepts], if set.
     */
    private fun stackAsServer(
        peerVersions: Array<ProtocolVersion>,
        unsigned: Boolean = false,
        peerExtendedMasterSecret: Boolean = true,
        curve: CertificateCurve = CertificateCurve.SECP256R1,
        peerCurve: CertificateCurve = CertificateCurve.SECP256R1,
        peerAccepts: List<SignatureAndHashAlgorithm>? = null
    ): Pair<HandshakeResult, HandshakeResult> {
        val stack = DtlsStack(logger, DtlsUtils.generateCertificateInfo(unsigned, curve)).apply { actAsServer() }
        val peer = BcPeer(stack, peerVersions, unsigned, peerExtendedMasterSecret, peerCurve, peerAccepts)

        val stackResult = CompletableFuture<HandshakeResult>()
        stack.eventHandler = object : DtlsStack.EventHandler {
            override fun handshakeComplete(
                chosenSrtpProtectionProfile: Int,
                tlsRole: TlsRole,
                keyingMaterial: ByteArray
            ) {
                tlsRole shouldBe TlsRole.SERVER
                stackResult.complete(
                    HandshakeResult(
                        stack.negotiatedProtocolVersion,
                        stack.negotiatedGroup,
                        chosenSrtpProtectionProfile,
                        keyingMaterial.clone(),
                        keyingMaterial,
                        stack.sessionMasterSecretAlive()
                    )
                )
            }
        }

        val peerFuture = CompletableFuture<HandshakeResult>()
        val clientThread = thread {
            try {
                peerFuture.complete(peer.connect())
            } catch (t: Throwable) {
                peerFuture.completeExceptionally(t)
            }
        }
        stack.start()
        clientThread.join(10_000)

        peer.oversizedDatagrams.get() shouldBe 0
        return Pair(stackResult.get(5, TimeUnit.SECONDS), peerFuture.get(5, TimeUnit.SECONDS))
    }

    /**
     * Runs a handshake between a [DtlsStack] in the client role and a BouncyCastle peer supporting [peerVersions].
     * Both use unsigned certificates if [unsigned]. The key of the stack's certificate is on [curve] and the one of
     * the peer's on [peerCurve]. The peer only accepts signatures with [peerAccepts], if set.
     */
    private fun stackAsClient(
        peerVersions: Array<ProtocolVersion>,
        unsigned: Boolean = false,
        curve: CertificateCurve = CertificateCurve.SECP256R1,
        peerCurve: CertificateCurve = CertificateCurve.SECP256R1,
        peerAccepts: List<SignatureAndHashAlgorithm>? = null
    ): Pair<HandshakeResult, HandshakeResult> {
        val stack = DtlsStack(logger, DtlsUtils.generateCertificateInfo(unsigned, curve)).apply { actAsClient() }
        val peer = BcPeer(stack, peerVersions, unsigned, curve = peerCurve, accepts = peerAccepts)

        val stackResult = CompletableFuture<HandshakeResult>()
        stack.eventHandler = object : DtlsStack.EventHandler {
            override fun handshakeComplete(
                chosenSrtpProtectionProfile: Int,
                tlsRole: TlsRole,
                keyingMaterial: ByteArray
            ) {
                tlsRole shouldBe TlsRole.CLIENT
                stackResult.complete(
                    HandshakeResult(
                        stack.negotiatedProtocolVersion,
                        stack.negotiatedGroup,
                        chosenSrtpProtectionProfile,
                        keyingMaterial.clone(),
                        keyingMaterial,
                        stack.sessionMasterSecretAlive()
                    )
                )
            }
        }

        val peerFuture = CompletableFuture<HandshakeResult>()
        val serverThread = thread {
            try {
                peerFuture.complete(peer.accept())
            } catch (t: Throwable) {
                peerFuture.completeExceptionally(t)
            }
        }
        stack.start()
        serverThread.join(10_000)

        peer.oversizedDatagrams.get() shouldBe 0
        return Pair(stackResult.get(5, TimeUnit.SECONDS), peerFuture.get(5, TimeUnit.SECONDS))
    }

    /**
     * Runs a handshake between a [DtlsStack] (as server if [asServer], else as client) and a BouncyCastle peer, and
     * asserts that the stack aborts the handshake without ever completing it. The stack has a wrong fingerprint for
     * the peer if [wrongFingerprint], and the peer uses the extended master secret extension (RFC 7627) if
     * [peerExtendedMasterSecret]. If [expectedAlert] is set, the stack must fail with that [AlertDescription]. The
     * key of the stack's certificate is on [curve], and the peer only accepts signatures with [peerAccepts], if set.
     */
    private fun assertRejected(
        asServer: Boolean,
        peerVersions: Array<ProtocolVersion>,
        wrongFingerprint: Boolean = true,
        peerExtendedMasterSecret: Boolean = true,
        expectedAlert: Short? = null,
        curve: CertificateCurve = CertificateCurve.SECP256R1,
        peerAccepts: List<SignatureAndHashAlgorithm>? = null
    ) {
        val stack = DtlsStack(logger, DtlsUtils.generateCertificateInfo(false, curve))
            .apply { if (asServer) actAsServer() else actAsClient() }
        val peer = BcPeer(stack, peerVersions, extendedMasterSecret = peerExtendedMasterSecret, accepts = peerAccepts)
        if (wrongFingerprint) {
            stack.remoteFingerprints = mapOf("sha-256" to listOf(List(32) { "00" }.joinToString(":")))
        }

        val completed = AtomicBoolean()
        stack.eventHandler = object : DtlsStack.EventHandler {
            override fun handshakeComplete(
                chosenSrtpProtectionProfile: Int,
                tlsRole: TlsRole,
                keyingMaterial: ByteArray
            ) {
                completed.set(true)
            }
        }

        val peerThread = thread {
            try {
                if (asServer) peer.connect() else peer.accept()
            } catch (t: Throwable) {
                // Expected: the stack aborted the handshake, or the peer was closed below.
            }
        }
        if (expectedAlert != null) {
            shouldThrow<TlsFatalAlert> { stack.start() }.alertDescription shouldBe expectedAlert
        } else {
            shouldThrowAny { stack.start() }
        }
        peer.close()
        peerThread.join(10_000)

        completed.get() shouldBe false
    }

    /**
     * Runs a handshake between a [DtlsStack] (as server if [asServer], else as client), whose handshake-complete
     * handler throws, and a BouncyCastle peer. Asserts that the keying material passed to the handler is overwritten
     * anyway.
     */
    private fun assertOverwrittenWhenHandlerThrows(asServer: Boolean, peerVersions: Array<ProtocolVersion>) {
        val stack = DtlsStack(logger, DtlsUtils.generateCertificateInfo(false))
            .apply { if (asServer) actAsServer() else actAsClient() }
        val peer = BcPeer(stack, peerVersions)

        var handlerKeyingMaterial: ByteArray? = null
        var nonZeroInHandler = false
        stack.eventHandler = object : DtlsStack.EventHandler {
            override fun handshakeComplete(
                chosenSrtpProtectionProfile: Int,
                tlsRole: TlsRole,
                keyingMaterial: ByteArray
            ) {
                handlerKeyingMaterial = keyingMaterial
                nonZeroInHandler = keyingMaterial.any { it != 0.toByte() }
                throw IllegalStateException("The handler failed")
            }
        }

        val peerThread = thread {
            try {
                if (asServer) peer.connect() else peer.accept()
            } catch (t: Throwable) {
                // The handshake completes on the peer's side; a failure here shows up in the assertions below.
            }
        }
        shouldThrow<IllegalStateException> { stack.start() }
        peer.close()
        peerThread.join(10_000)

        nonZeroInHandler shouldBe true
        handlerKeyingMaterial!!.all { it == 0.toByte() } shouldBe true
    }

    private fun assertNegotiated(
        results: Pair<HandshakeResult, HandshakeResult>,
        version: ProtocolVersion,
        group: Int?
    ) {
        val (stackResult, peerResult) = results
        stackResult.protocolVersion shouldBe version
        peerResult.protocolVersion shouldBe version
        stackResult.group shouldBe group
        peerResult.group shouldBe group
        stackResult.srtpProtectionProfile shouldBe peerResult.srtpProtectionProfile
        stackResult.srtpKeyingMaterial.contentEquals(peerResult.srtpKeyingMaterial) shouldBe true
        stackResult.srtpKeyingMaterial.all { it == 0.toByte() } shouldBe false
        // The stack does not keep the keying material once the handler has returned.
        stackResult.handlerKeyingMaterial!!.all { it == 0.toByte() } shouldBe true
        // The session had a master secret, and it has been destroyed.
        stackResult.sessionMasterSecretAlive shouldBe false
    }

    init {
        DtlsConfig.config.dtls13Enabled shouldBe true
        DtlsConfig.config.offerPostQuantumKeyExchange shouldBe true

        val dtls12Only = ProtocolVersion.DTLSv12.only()
        val dtls13 = ProtocolVersion.DTLSv13.downTo(ProtocolVersion.DTLSv12)

        context("A DTLS server with a client that only supports DTLS 1.2") {
            should("negotiate DTLS 1.2 and agree on the SRTP keying material") {
                // The named group is only recorded for DTLS 1.3 handshakes.
                assertNegotiated(stackAsServer(dtls12Only), ProtocolVersion.DTLSv12, null)
            }
        }
        context("A DTLS client with a server that only supports DTLS 1.2") {
            should("negotiate DTLS 1.2 and agree on the SRTP keying material") {
                assertNegotiated(stackAsClient(dtls12Only), ProtocolVersion.DTLSv12, null)
            }
        }
        context("A DTLS 1.3 client that doesn't send the extended master secret extension") {
            // The extension only applies up to DTLS 1.2, so requiring it must not reject this client.
            should("negotiate DTLS 1.3 with a server") {
                assertNegotiated(
                    stackAsServer(dtls13, peerExtendedMasterSecret = false),
                    ProtocolVersion.DTLSv13,
                    NamedGroup.x25519
                )
            }
        }
        context("A DTLS 1.2 peer that doesn't use the extended master secret") {
            should("be rejected by a server") {
                assertRejected(
                    asServer = true,
                    peerVersions = dtls12Only,
                    wrongFingerprint = false,
                    peerExtendedMasterSecret = false,
                    expectedAlert = AlertDescription.handshake_failure
                )
            }
            should("be rejected by a client") {
                assertRejected(
                    asServer = false,
                    peerVersions = dtls12Only,
                    wrongFingerprint = false,
                    peerExtendedMasterSecret = false,
                    expectedAlert = AlertDescription.handshake_failure
                )
            }
        }
        context("A DTLS server with a DTLS 1.3 client that doesn't support the post-quantum key exchange") {
            should("negotiate DTLS 1.3 with X25519 and agree on the SRTP keying material") {
                assertNegotiated(stackAsServer(dtls13), ProtocolVersion.DTLSv13, NamedGroup.x25519)
            }
        }
        context("A DTLS client with a DTLS 1.3 server that doesn't support the post-quantum key exchange") {
            should("negotiate DTLS 1.3 with X25519 and agree on the SRTP keying material") {
                assertNegotiated(stackAsClient(dtls13), ProtocolVersion.DTLSv13, NamedGroup.x25519)
            }
        }
        context("Unsigned (RFC 9925) certificates on both sides") {
            // The peer's certificate is verified by its fingerprint alone; the stack's own one must get through
            // BouncyCastle's handshake code in both roles.
            should("handshake with DTLS 1.3 as the server") {
                assertNegotiated(stackAsServer(dtls13, unsigned = true), ProtocolVersion.DTLSv13, NamedGroup.x25519)
            }
            should("handshake with DTLS 1.3 as the client") {
                assertNegotiated(stackAsClient(dtls13, unsigned = true), ProtocolVersion.DTLSv13, NamedGroup.x25519)
            }
            should("handshake with DTLS 1.2 as the server") {
                assertNegotiated(stackAsServer(dtls12Only, unsigned = true), ProtocolVersion.DTLSv12, null)
            }
            should("handshake with DTLS 1.2 as the client") {
                assertNegotiated(stackAsClient(dtls12Only, unsigned = true), ProtocolVersion.DTLSv12, null)
            }
        }
        context("A certificate with a secp384r1 key") {
            val p384 = CertificateCurve.SECP384R1
            val sha256Only = listOf(CertificateCurve.SECP256R1.signatureAlgorithm)
            val sha384Only = listOf(CertificateCurve.SECP384R1.signatureAlgorithm)
            // DTLS 1.3 ties the signature scheme to the curve, so the stack must sign with ECDSA/SHA-384.
            should("handshake with DTLS 1.3 as the server") {
                assertNegotiated(
                    stackAsServer(dtls13, curve = p384, peerAccepts = sha384Only),
                    ProtocolVersion.DTLSv13,
                    NamedGroup.x25519
                )
            }
            should("handshake with DTLS 1.3 as the client") {
                assertNegotiated(
                    stackAsClient(dtls13, curve = p384, peerAccepts = sha384Only),
                    ProtocolVersion.DTLSv13,
                    NamedGroup.x25519
                )
            }
            should("handshake with DTLS 1.2 as the server with a peer that only accepts SHA-384") {
                assertNegotiated(
                    stackAsServer(dtls12Only, curve = p384, peerAccepts = sha384Only),
                    ProtocolVersion.DTLSv12,
                    null
                )
            }
            should("handshake with DTLS 1.2 as the client with a peer that only accepts SHA-384") {
                assertNegotiated(
                    stackAsClient(dtls12Only, curve = p384, peerAccepts = sha384Only),
                    ProtocolVersion.DTLSv12,
                    null
                )
            }
            // DTLS 1.2 does not tie the hash to the curve, so the stack falls back to the hash the peer accepts.
            should("handshake with DTLS 1.2 as the server with a peer that only accepts SHA-256") {
                assertNegotiated(
                    stackAsServer(dtls12Only, curve = p384, peerAccepts = sha256Only),
                    ProtocolVersion.DTLSv12,
                    null
                )
            }
            should("handshake with DTLS 1.2 as the client with a peer that only accepts SHA-256") {
                assertNegotiated(
                    stackAsClient(dtls12Only, curve = p384, peerAccepts = sha256Only),
                    ProtocolVersion.DTLSv12,
                    null
                )
            }
            // DTLS 1.3 ties the hash to the curve, so there is no algorithm the stack can sign with. It says so
            // with an alert rather than signing with an algorithm the peer did not list.
            should("be refused as the server with a DTLS 1.3 peer that only accepts SHA-256") {
                assertRejected(
                    asServer = true,
                    peerVersions = dtls13,
                    wrongFingerprint = false,
                    expectedAlert = AlertDescription.handshake_failure,
                    curve = p384,
                    peerAccepts = sha256Only
                )
            }
            should("be refused as the client with a DTLS 1.3 peer that only accepts SHA-256") {
                assertRejected(
                    asServer = false,
                    peerVersions = dtls13,
                    wrongFingerprint = false,
                    expectedAlert = AlertDescription.handshake_failure,
                    curve = p384,
                    peerAccepts = sha256Only
                )
            }
            // The peer signs with ECDSA/SHA-384, which the stack must accept and, as the server, request.
            should("be accepted from the peer with DTLS 1.3 as the server") {
                assertNegotiated(stackAsServer(dtls13, peerCurve = p384), ProtocolVersion.DTLSv13, NamedGroup.x25519)
            }
            should("be accepted from the peer with DTLS 1.3 as the client") {
                assertNegotiated(stackAsClient(dtls13, peerCurve = p384), ProtocolVersion.DTLSv13, NamedGroup.x25519)
            }
            should("be accepted from the peer with DTLS 1.2 as the server") {
                assertNegotiated(stackAsServer(dtls12Only, peerCurve = p384), ProtocolVersion.DTLSv12, null)
            }
            should("be accepted from the peer with DTLS 1.2 as the client") {
                assertNegotiated(stackAsClient(dtls12Only, peerCurve = p384), ProtocolVersion.DTLSv12, null)
            }
        }
        context("A handshake-complete handler that throws") {
            should("still have its keying material overwritten as the server") {
                assertOverwrittenWhenHandlerThrows(asServer = true, peerVersions = dtls13)
            }
            should("still have its keying material overwritten as the client") {
                assertOverwrittenWhenHandlerThrows(asServer = false, peerVersions = dtls13)
            }
        }
        context("A peer whose certificate doesn't match the signaled fingerprint") {
            should("be rejected by a DTLS 1.3 server") {
                assertRejected(asServer = true, peerVersions = dtls13)
            }
            should("be rejected by a DTLS 1.3 client") {
                assertRejected(asServer = false, peerVersions = dtls13)
            }
            should("be rejected by a DTLS 1.2 server") {
                assertRejected(asServer = true, peerVersions = dtls12Only)
            }
            should("be rejected by a DTLS 1.2 client") {
                assertRejected(asServer = false, peerVersions = dtls12Only)
            }
        }
    }

    /**
     * A plain BouncyCastle DTLS-SRTP peer supporting [versions] (and BouncyCastle's default key exchange groups,
     * which do not include the post-quantum hybrid), wired directly to a [DtlsStack]. It uses its own certificate
     * (unsigned per RFC 9925 if [unsigned], with a key on [curve]) and signs with the algorithm that matches the
     * curve. The stack is told the peer's fingerprint (the peer itself verifies nothing, this is a test). The peer
     * accepts only the [accepts] signature algorithms. If [accepts] is null it accepts BouncyCastle's defaults as a
     * client, and only ECDSA with SHA-256 as a server.
     *
     * The "network" between the two has the configured MTU: datagrams which would not fit in it are counted in
     * [oversizedDatagrams] (the handshake flights, in particular the ones carrying a post-quantum key share, must
     * be fragmented to fit).
     */
    private class BcPeer(
        private val stack: DtlsStack,
        private val versions: Array<ProtocolVersion>,
        unsigned: Boolean = false,
        private val extendedMasterSecret: Boolean = true,
        curve: CertificateCurve = CertificateCurve.SECP256R1,
        private val accepts: List<SignatureAndHashAlgorithm>? = null
    ) {
        private val certificateInfo = DtlsUtils.generateCertificateInfo(unsigned, curve)
        private val incoming = LinkedBlockingQueue<ByteArray>()

        /** The largest UDP payload that fits in the configured MTU with IPv4 and UDP headers. */
        private val maxPayload = DtlsConfig.config.mtu - 20 - 8

        /** The number of datagrams, in either direction, which would not have fit in the configured MTU. */
        val oversizedDatagrams = AtomicInteger()

        @Volatile
        private var closed = false

        /** Makes the peer's pending and future receives fail, so that a handshake it is still waiting on aborts. */
        fun close() {
            closed = true
            incoming.add(ByteArray(0))
        }

        private fun checkSize(len: Int) {
            if (len > maxPayload) {
                oversizedDatagrams.incrementAndGet()
            }
        }

        init {
            stack.remoteFingerprints = mapOf(
                certificateInfo.localFingerprintHashFunction to listOf(certificateInfo.localFingerprint)
            )
            stack.outgoingDataHandler = object : DtlsStack.OutgoingDataHandler {
                override fun sendData(data: ByteArray, off: Int, len: Int) {
                    checkSize(len)
                    incoming.add(data.copyOfRange(off, off + len))
                }
            }
        }

        /** The peer's end of the "network": receives what the stack sent, and feeds what it sends into the stack. */
        private val transport = object : DatagramTransport {
            override fun getReceiveLimit(): Int = 1500 - 20 - 8
            override fun getSendLimit(): Int = DtlsConfig.config.mtu - 84 - 8
            override fun receive(buf: ByteArray, off: Int, len: Int, waitMillis: Int): Int {
                val data = incoming.poll(waitMillis.toLong(), TimeUnit.MILLISECONDS) ?: return -1
                if (closed) {
                    throw IOException("closed")
                }
                val length = minOf(len, data.size)
                System.arraycopy(data, 0, buf, off, length)
                return length
            }
            override fun send(buf: ByteArray, off: Int, len: Int) {
                checkSize(len)
                stack.processIncomingProtocolData(buf, off, len)
            }
            override fun close() {}
        }

        private fun signerCredentials(
            context: TlsContext,
            certificateRequestContext: ByteArray? = null
        ): TlsCredentialedSigner = BcDefaultTlsCredentialedSigner(
            TlsCryptoParameters(context),
            context.crypto as BcTlsCrypto,
            PrivateKeyFactory.createKey(certificateInfo.keyPair.private.encoded),
            certificateInfo.certificateFor(context, certificateRequestContext),
            certificateInfo.curve.signatureAlgorithm
        )

        private fun result(context: TlsContext, profile: Int): HandshakeResult {
            val info = SrtpUtil.getSrtpProfileInformationFromSrtpProtectionProfile(profile)
            val length = 2 * (info.cipherKeyLength + info.cipherSaltLength)
            val sp = context.securityParameters
            val keyingMaterial = context.exportKeyingMaterial(ExporterLabel.dtls_srtp, null, length)
            return HandshakeResult(
                sp.negotiatedVersion,
                sp.negotiatedGroup.takeIf { it >= 0 },
                profile,
                keyingMaterial
            )
        }

        fun connect(): HandshakeResult {
            var result: HandshakeResult? = null
            val client = object : DefaultTlsClient(BC_TLS_CRYPTO) {
                private var chosenProfile = 0

                // Fail rather than retransmit forever if the stack side aborts the handshake.
                override fun getHandshakeTimeoutMillis(): Int = 10_000
                override fun getSupportedVersions(): Array<ProtocolVersion> = versions
                override fun shouldUseExtendedMasterSecret(): Boolean = extendedMasterSecret
                override fun getCipherSuites() = DtlsConfig.config.cipherSuites.toIntArray()
                override fun getSupportedSignatureAlgorithms(): Vector<*> =
                    accepts?.let { Vector(it) } ?: super.getSupportedSignatureAlgorithms()
                override fun getClientExtensions(): Hashtable<*, *> {
                    val extensions = super.getClientExtensions() ?: Hashtable<Int, ByteArray>()
                    TlsSRTPUtils.addUseSRTPExtension(
                        extensions,
                        UseSRTPData(SrtpConfig.protectionProfiles.toIntArray(), TlsUtils.EMPTY_BYTES)
                    )
                    return extensions
                }
                override fun processServerExtensions(serverExtensions: Hashtable<*, *>?) {
                    super.processServerExtensions(serverExtensions)
                    chosenProfile = TlsSRTPUtils.getUseSRTPExtension(serverExtensions).protectionProfiles.single()
                }
                override fun getAuthentication() = object : TlsAuthentication {
                    override fun notifyServerCertificate(serverCertificate: TlsServerCertificate) {}
                    override fun getClientCredentials(certificateRequest: CertificateRequest): TlsCredentials =
                        signerCredentials(context, certificateRequest.certificateRequestContext)
                }
                override fun notifyHandshakeComplete() {
                    super.notifyHandshakeComplete()
                    result = result(context, chosenProfile)
                }
            }
            DTLSClientProtocol().connect(client, transport)
            return result!!
        }

        fun accept(): HandshakeResult {
            var result: HandshakeResult? = null
            val server = object : DefaultTlsServer(BC_TLS_CRYPTO) {
                private var chosenProfile = 0

                // Fail rather than retransmit forever if the stack side aborts the handshake.
                override fun getHandshakeTimeoutMillis(): Int = 10_000
                override fun getSupportedVersions(): Array<ProtocolVersion> = versions
                override fun shouldUseExtendedMasterSecret(): Boolean = extendedMasterSecret
                override fun getCipherSuites() = DtlsConfig.config.cipherSuites.toIntArray()
                override fun getECDSASignerCredentials(): TlsCredentialedSigner = signerCredentials(context)
                override fun getCredentials(): TlsCredentials =
                    if (TlsUtils.isTLSv13(context)) getECDSASignerCredentials() else super.getCredentials()
                override fun processClientExtensions(clientExtensions: Hashtable<*, *>?) {
                    super.processClientExtensions(clientExtensions)
                    chosenProfile = DtlsUtils.chooseSrtpProtectionProfile(
                        SrtpConfig.protectionProfiles,
                        TlsSRTPUtils.getUseSRTPExtension(clientExtensions).protectionProfiles.asIterable()
                    )
                }
                override fun getServerExtensions(): Hashtable<*, *> {
                    val extensions = super.getServerExtensions() ?: Hashtable<Int, ByteArray>()
                    TlsSRTPUtils.addUseSRTPExtension(
                        extensions,
                        UseSRTPData(intArrayOf(chosenProfile), TlsUtils.EMPTY_BYTES)
                    )
                    return extensions
                }
                override fun getCertificateRequest(): CertificateRequest {
                    val sigAlgs = Vector(accepts ?: listOf(CertificateCurve.SECP256R1.signatureAlgorithm))
                    return if (TlsUtils.isTLSv13(context)) {
                        CertificateRequest(TlsUtils.EMPTY_BYTES, sigAlgs, null, null)
                    } else {
                        CertificateRequest(shortArrayOf(ClientCertificateType.ecdsa_sign), sigAlgs, null)
                    }
                }
                override fun notifyClientCertificate(clientCertificate: Certificate?) {}
                override fun notifyHandshakeComplete() {
                    super.notifyHandshakeComplete()
                    result = result(context, chosenProfile)
                }
            }
            DTLSServerProtocol().accept(server, transport)
            return result!!
        }
    }
}
