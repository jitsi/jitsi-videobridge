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
import org.bouncycastle.tls.DTLSServerProtocol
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

class DtlsServer(
    private val datagramTransport: DatagramTransport,
    certificateInfo: CertificateInfo,
    private val handshakeCompleteHandler: (Int, TlsRole, ByteArray) -> Unit = { _, _, _ -> },
    verifyAndValidateRemoteCertificate: (Certificate?) -> Unit = {},
    parentLogger: Logger,
    private val dtlsServerProtocol: DTLSServerProtocol = DTLSServerProtocol()
) : DtlsRole {
    private val logger = createChildLogger(parentLogger)

    private val tlsServer: TlsServerImpl = TlsServerImpl(certificateInfo, verifyAndValidateRemoteCertificate, logger)

    override val negotiatedProtocolVersion: ProtocolVersion?
        get() = tlsServer.negotiatedProtocolVersion

    override val negotiatedGroup: Int?
        get() = tlsServer.negotiatedGroup

    override val signatureAlgorithm: SignatureAndHashAlgorithm?
        get() = tlsServer.signatureAlgorithm

    /** See [TlsServerImpl.sessionMasterSecretAlive]. */
    internal val sessionMasterSecretAlive: Boolean?
        get() = tlsServer.sessionMasterSecretAlive

    override fun start(): DTLSTransport = accept()

    fun accept(): DTLSTransport {
        try {
            return dtlsServerProtocol.accept(tlsServer, datagramTransport).also {
                logger.cdebug { "DTLS handshake finished" }
                handshakeCompleteHandler(
                    tlsServer.chosenSrtpProtectionProfile,
                    TlsRole.SERVER,
                    checkNotNull(tlsServer.srtpKeyingMaterial) { "No SRTP keying material after the handshake" }
                )
            }
        } catch (t: Throwable) {
            // A handshake timeout is logged by the caller, which handles it.
            if (t !is TlsTimeoutException) {
                logger.cerror { "Error during DTLS connection: $t" + (t.cause?.let { " (caused by $it)" } ?: "") }
            }
            throw t
        } finally {
            // The handler has returned or thrown, or the handshake failed. The material is not needed after this.
            tlsServer.clearSrtpKeyingMaterial()
        }
    }
}
