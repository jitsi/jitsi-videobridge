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

import org.bouncycastle.crypto.util.PrivateKeyFactory
import org.bouncycastle.tls.AlertDescription
import org.bouncycastle.tls.Certificate
import org.bouncycastle.tls.CertificateRequest
import org.bouncycastle.tls.ClientCertificateType
import org.bouncycastle.tls.DefaultTlsServer
import org.bouncycastle.tls.ExporterLabel
import org.bouncycastle.tls.NamedGroup
import org.bouncycastle.tls.ProtocolVersion
import org.bouncycastle.tls.SignatureAndHashAlgorithm
import org.bouncycastle.tls.TlsCredentialedDecryptor
import org.bouncycastle.tls.TlsCredentialedSigner
import org.bouncycastle.tls.TlsCredentials
import org.bouncycastle.tls.TlsFatalAlert
import org.bouncycastle.tls.TlsSRTPUtils
import org.bouncycastle.tls.TlsUtils
import org.bouncycastle.tls.UseSRTPData
import org.bouncycastle.tls.crypto.TlsCryptoParameters
import org.bouncycastle.tls.crypto.impl.bc.BcDefaultTlsCredentialedDecryptor
import org.bouncycastle.tls.crypto.impl.bc.BcDefaultTlsCredentialedSigner
import org.bouncycastle.tls.crypto.impl.bc.BcTlsCrypto
import org.jitsi.nlj.srtp.SrtpConfig
import org.jitsi.nlj.srtp.SrtpUtil
import org.jitsi.utils.logging2.Logger
import org.jitsi.utils.logging2.cinfo
import org.jitsi.utils.logging2.createChildLogger
import java.util.Hashtable
import java.util.Vector

class TlsServerImpl(
    private val certificateInfo: CertificateInfo,
    /**
     * The function to call when the client certificateInfo is available.
     */
    private val notifyClientCertificateReceived: (Certificate?) -> Unit,
    parentLogger: Logger
) : DefaultTlsServer(BC_TLS_CRYPTO) {

    private val logger = createChildLogger(parentLogger)

    /**
     * The SRTP keying material exported from the handshake. Only set from the time the handshake completes until
     * [clearSrtpKeyingMaterial] is called.
     */
    var srtpKeyingMaterial: ByteArray? = null
        private set

    /**
     * Whether the master secret that BouncyCastle keeps in the session is still live. Null before the handshake
     * completes, or if the session has no parameters. Tests use this to check that [notifyHandshakeComplete]
     * destroys the secret.
     */
    internal val sessionMasterSecretAlive: Boolean?
        get() = context?.session?.exportSessionParameters()?.masterSecret?.isAlive

    /**
     * Overwrites [srtpKeyingMaterial] with zeros (this is the array passed to the handshake-complete handler) and
     * drops the reference to it.
     */
    fun clearSrtpKeyingMaterial() {
        srtpKeyingMaterial?.fill(0)
        srtpKeyingMaterial = null
    }

    var chosenSrtpProtectionProfile: Int = 0

    /**
     * The DTLS protocol version negotiated with the client. Only set after a handshake has completed. Volatile
     * because it is written on the handshake thread and read for the debug state.
     */
    @Volatile
    var negotiatedProtocolVersion: ProtocolVersion? = null
        private set

    /**
     * The key exchange group ([NamedGroup]) negotiated with the client. Only set after a (D)TLS 1.3 handshake has
     * completed (BouncyCastle does not record it for DTLS 1.2, where it is -1).
     */
    @Volatile
    var negotiatedGroup: Int? = null
        private set

    /** The algorithm we sign our part of the handshake with. Only set once the handshake has got that far. */
    @Volatile
    var signatureAlgorithm: SignatureAndHashAlgorithm? = null
        private set

    override fun getServerExtensions(): Hashtable<*, *> {
        val extensions = super.getServerExtensions()
            ?: Hashtable<Int, ByteArray>()
        return extensions.also {
            if (TlsSRTPUtils.getUseSRTPExtension(it) == null) {
                TlsSRTPUtils.addUseSRTPExtension(
                    it,
                    UseSRTPData(intArrayOf(chosenSrtpProtectionProfile), TlsUtils.EMPTY_BYTES)
                )
            }
        }
    }

    override fun processClientExtensions(clientExtensions: Hashtable<*, *>?) {
        super.processClientExtensions(clientExtensions)
        // Failures are raised as TlsFatalAlerts: BouncyCastle does not handle the checked DtlsException, and the
        // handshake would be abandoned without an alert to the client.
        val useSRTPData = TlsSRTPUtils.getUseSRTPExtension(clientExtensions)
            ?: throw TlsFatalAlert(AlertDescription.handshake_failure, "No use_srtp extension")
        val protectionProfiles = useSRTPData.protectionProfiles
        chosenSrtpProtectionProfile = try {
            DtlsUtils.chooseSrtpProtectionProfile(SrtpConfig.protectionProfiles, protectionProfiles.asIterable())
        } catch (e: DtlsUtils.DtlsException) {
            throw TlsFatalAlert(AlertDescription.handshake_failure, e.message, e)
        }
    }

    override fun getCipherSuites() = DtlsConfig.config.cipherSuites.toIntArray()

    /**
     * The key exchange groups we support, in order of preference: the post-quantum hybrid (if enabled) first.
     * Only used for DTLS 1.3 key_share selection; for DTLS 1.2 the base class picks a curve from the client's list.
     */
    override fun getSupportedGroups(): IntArray {
        val groups = super.getSupportedGroups()
        return if (DtlsConfig.config.offerPostQuantumKeyExchange) {
            intArrayOf(NamedGroup.X25519MLKEM768) + groups
        } else {
            groups
        }
    }

    /**
     * Select the key exchange group by our preference order rather than the client's, so that the post-quantum
     * hybrid is used whenever the client supports it, wherever the client happens to list it. This costs a
     * HelloRetryRequest round trip when the client lists the hybrid without sending a key share for it; browsers
     * that offer it do send the share.
     */
    override fun preferLocalSupportedGroups(): Boolean = DtlsConfig.config.offerPostQuantumKeyExchange

    override fun getRSAEncryptionCredentials(): TlsCredentialedDecryptor = BcDefaultTlsCredentialedDecryptor(
        (context.crypto as BcTlsCrypto),
        certificateInfo.certificateFor(context),
        PrivateKeyFactory.createKey(certificateInfo.keyPair.private.encoded)
    )

    /**
     * In (D)TLS 1.3 there is no key exchange algorithm to select the credentials by (the base implementation
     * throws for the NULL key exchange), and the server always authenticates with a signature. We only have an
     * ECDSA certificate, so always use it.
     */
    override fun getCredentials(): TlsCredentials = if (TlsUtils.isTLSv13(context)) {
        getECDSASignerCredentials()
    } else {
        super.getCredentials()
    }

    override fun getECDSASignerCredentials(): TlsCredentialedSigner {
        val algorithm = certificateInfo.signatureAlgorithmFor(
            TlsUtils.isTLSv13(context),
            context.securityParametersHandshake.clientSigAlgs
        )
        signatureAlgorithm = algorithm
        return BcDefaultTlsCredentialedSigner(
            TlsCryptoParameters(context),
            (context.crypto as BcTlsCrypto),
            PrivateKeyFactory.createKey(certificateInfo.keyPair.private.encoded),
            certificateInfo.certificateFor(context),
            algorithm
        )
    }

    /**
     * Accept client signatures with any of the ECDSA algorithms we may sign with ourselves. In (D)TLS 1.3 each one
     * implies the curve of the client's key; in (D)TLS 1.2 it only constrains the hash. Browsers use secp256r1 keys.
     */
    override fun getCertificateRequest(): CertificateRequest {
        val signatureAlgorithms = Vector<SignatureAndHashAlgorithm>(CertificateCurve.signatureAlgorithms)
        return if (TlsUtils.isTLSv13(context)) {
            // RFC 8446 4.3.2: the certificate_request_context is empty during the handshake.
            CertificateRequest(TlsUtils.EMPTY_BYTES, signatureAlgorithms, null, null)
        } else {
            CertificateRequest(shortArrayOf(ClientCertificateType.ecdsa_sign), signatureAlgorithms, null)
        }
    }

    /**
     * Reject a (D)TLS 1.2 client that does not negotiate the extended master secret (RFC 7627). RFC 7627 section 5.4
     * does not allow keying material to be exported from such a connection, and BouncyCastle enforces that, so the
     * SRTP keys cannot be exported.
     */
    override fun requiresExtendedMasterSecret(): Boolean = true

    override fun getHandshakeTimeoutMillis(): Int = DtlsConfig.config.handshakeTimeout.toMillis().toInt()

    override fun notifyHandshakeComplete() {
        super.notifyHandshakeComplete()
        negotiatedProtocolVersion = context.securityParameters.negotiatedVersion
        negotiatedGroup = context.securityParameters.negotiatedGroup.takeIf { it >= 0 }
        logger.cinfo {
            "Negotiated DTLS version $negotiatedProtocolVersion" +
                (negotiatedGroup?.let { ", key exchange group ${NamedGroup.getText(it)}" } ?: "") +
                ", certificate curve ${certificateInfo.curve.curveName}" +
                (signatureAlgorithm?.let { ", signed with ${it.displayName()}" } ?: "")
        }
        val srtpProfileInformation =
            SrtpUtil.getSrtpProfileInformationFromSrtpProtectionProfile(chosenSrtpProtectionProfile)
        srtpKeyingMaterial = context.exportKeyingMaterial(
            ExporterLabel.dtls_srtp,
            null,
            2 * (srtpProfileInformation.cipherKeyLength + srtpProfileInformation.cipherSaltLength)
        )
        // BouncyCastle keeps a copy of the master secret in the session, for resumption. We never resume a session,
        // so destroy that copy now that the SRTP keys are exported. exportSessionParameters() returns a copy that
        // references the same TlsSecret, so clear() on it destroys the secret of the session.
        context.session?.exportSessionParameters()?.clear()
    }

    override fun notifyClientCertificate(clientCertificate: Certificate?) {
        notifyClientCertificateReceived(clientCertificate)
    }

    override fun notifyAlertRaised(alertLevel: Short, alertDescription: Short, message: String?, cause: Throwable?) =
        logger.notifyAlertRaised(alertLevel, alertDescription, message, cause)

    override fun notifyAlertReceived(alertLevel: Short, alertDescription: Short) =
        logger.notifyAlertReceived(alertLevel, alertDescription)

    override fun getSupportedVersions(): Array<ProtocolVersion> = DtlsConfig.config.supportedVersions
}
