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

import org.bouncycastle.tls.Certificate
import org.bouncycastle.tls.DTLSClientProtocol
import org.bouncycastle.tls.DTLSTransport
import org.bouncycastle.tls.DatagramTransport
import org.bouncycastle.tls.ProtocolVersion
import org.bouncycastle.tls.SignatureAndHashAlgorithm
import org.bouncycastle.tls.TlsTimeoutException
import org.jitsi.nlj.srtp.TlsRole
import org.jitsi.utils.logging2.Logger
import org.jitsi.utils.logging2.cdebug
import org.jitsi.utils.logging2.cerror
import org.jitsi.utils.logging2.createChildLogger

class DtlsClient(
    private val datagramTransport: DatagramTransport,
    certificateInfo: CertificateInfo,
    private val handshakeCompleteHandler: (Int, TlsRole, ByteArray) -> Unit = { _, _, _ -> },
    verifyAndValidateRemoteCertificate: (Certificate?) -> Unit = {},
    parentLogger: Logger,
    private val dtlsClientProtocol: DTLSClientProtocol = DTLSClientProtocol()
) : DtlsRole {
    private val logger = createChildLogger(parentLogger)

    private val tlsClient: TlsClientImpl = TlsClientImpl(certificateInfo, verifyAndValidateRemoteCertificate, logger)

    override val negotiatedProtocolVersion: ProtocolVersion?
        get() = tlsClient.negotiatedProtocolVersion

    override val negotiatedGroup: Int?
        get() = tlsClient.negotiatedGroup

    override val signatureAlgorithm: SignatureAndHashAlgorithm?
        get() = tlsClient.signatureAlgorithm

    /** See [TlsClientImpl.sessionMasterSecretAlive]. */
    internal val sessionMasterSecretAlive: Boolean?
        get() = tlsClient.sessionMasterSecretAlive

    override fun start(): DTLSTransport = connect()

    fun connect(): DTLSTransport {
        try {
            return dtlsClientProtocol.connect(this.tlsClient, datagramTransport).also {
                logger.cdebug { "DTLS handshake finished" }
                handshakeCompleteHandler(
                    tlsClient.chosenSrtpProtectionProfile,
                    TlsRole.CLIENT,
                    checkNotNull(tlsClient.srtpKeyingMaterial) { "No SRTP keying material after the handshake" }
                )
            }
        } catch (e: Exception) {
            // A handshake timeout is logged by the caller, which handles it.
            if (e !is TlsTimeoutException) {
                logger.cerror { "Error during DTLS connection: $e" + (e.cause?.let { " (caused by $it)" } ?: "") }
            }
            throw e
        } finally {
            // The handler has returned or thrown, or the handshake failed. The material is not needed after this.
            tlsClient.clearSrtpKeyingMaterial()
        }
    }
}
