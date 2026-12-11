/*
 * Copyright @ 2018 - Present, 8x8 Inc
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

import org.bouncycastle.tls.AlertDescription
import org.bouncycastle.tls.Certificate
import org.bouncycastle.tls.HashAlgorithm
import org.bouncycastle.tls.SignatureAlgorithm
import org.bouncycastle.tls.SignatureAndHashAlgorithm
import org.bouncycastle.tls.TlsContext
import org.bouncycastle.tls.TlsFatalAlert
import org.bouncycastle.tls.TlsUtils
import java.security.KeyPair

/**
 * The elliptic curves supported for the key of the local certificate. Each one is created with the hash of the ECDSA
 * signature scheme that (D)TLS 1.3 ties to the curve (RFC 8446 4.2.3).
 */
enum class CertificateCurve(
    /** The name of the curve, as used in the configuration (where case is ignored) and by BouncyCastle. */
    val curveName: String,
    hashAlgorithm: Short
) {
    SECP256R1("secp256r1", HashAlgorithm.sha256),
    SECP384R1("secp384r1", HashAlgorithm.sha384);

    /** The ECDSA signature algorithm whose hash matches the curve. */
    val signatureAlgorithm = SignatureAndHashAlgorithm(hashAlgorithm, SignatureAlgorithm.ecdsa)

    companion object {
        /**
         * The ECDSA signature algorithms we sign with and request from a client: one per supported curve, in
         * declaration order (which is the preference order in a CertificateRequest).
         */
        val signatureAlgorithms: List<SignatureAndHashAlgorithm> = entries.map { it.signatureAlgorithm }

        fun fromName(name: String): CertificateCurve? = entries.find { it.curveName.equals(name, ignoreCase = true) }
    }
}

/**
 * Store various information about a generated Certificate, including:
 * The [KeyPair] used to build and sign it, as well as the fingerprint
 * hash function and the calculated fingerprint we use (which is transmitted
 * over the signaling channel so the certificate can be verified).  We also
 * store the time at which this certificate was created so we can refresh it
 * appropriately. [curve] is the curve of [keyPair]; it selects the algorithm the handshake is signed with (see
 * [signatureAlgorithmFor]).
 */
data class CertificateInfo(
    val keyPair: KeyPair,
    val certificate: org.bouncycastle.tls.Certificate,
    val localFingerprintHashFunction: String,
    val localFingerprint: String,
    val creationTimestampMs: Long,
    val curve: CertificateCurve
) {
    /**
     * The algorithm to sign our part of a handshake with, (D)TLS 1.3 if [tls13], given the algorithms the peer
     * accepts ([peerSignatureAlgorithms]: its signature_algorithms extension, or its CertificateRequest; null if it
     * gave no list, and then nothing is checked).
     *
     * (D)TLS 1.3 ties each ECDSA signature scheme to a curve, so there the hash always matches the curve of the key.
     * In (D)TLS 1.2 the hash is independent of the curve: the matching hash is used, unless the peer's list does not
     * contain it and does contain ECDSA with SHA-256, in which case SHA-256 is used.
     *
     * @throws TlsFatalAlert `handshake_failure` if the peer's list does not contain the algorithm. A peer must
     * reject a signature with an algorithm it did not list, so the handshake could not complete anyway; failing here
     * says why, and sends the peer an alert.
     */
    fun signatureAlgorithmFor(tls13: Boolean, peerSignatureAlgorithms: List<*>?): SignatureAndHashAlgorithm {
        val matching = curve.signatureAlgorithm
        if (peerSignatureAlgorithms == null || matching in peerSignatureAlgorithms) {
            return matching
        }
        val sha256 = CertificateCurve.SECP256R1.signatureAlgorithm
        if (!tls13 && sha256 in peerSignatureAlgorithms) {
            return sha256
        }
        throw TlsFatalAlert(
            AlertDescription.handshake_failure,
            "The peer accepts no signature algorithm usable with a ${curve.curveName} key in " +
                "${if (tls13) "DTLS 1.3" else "DTLS 1.2"}: ${peerSignatureAlgorithms.joinToString()}"
        )
    }

    /**
     * The [certificate] in the form required by the (D)TLS version negotiated in [context]. A (D)TLS 1.3 Certificate
     * message carries a certificate_request_context (RFC 8446 4.4.2): empty for a server, and for a client the one
     * from the CertificateRequest ([certificateRequestContext]). It is absent in (D)TLS 1.2, and BouncyCastle
     * refuses to encode a certificate whose form doesn't match the negotiated version.
     */
    fun certificateFor(context: TlsContext, certificateRequestContext: ByteArray? = null): Certificate =
        if (TlsUtils.isTLSv13(context)) {
            Certificate(certificateRequestContext ?: TlsUtils.EMPTY_BYTES, certificate.certificateEntryList)
        } else {
            certificate
        }
}

/** A short name for a signature algorithm, for logs and the debug state: for example "ecdsa-sha384". */
fun SignatureAndHashAlgorithm.displayName(): String =
    "${SignatureAlgorithm.getName(signature)}-${HashAlgorithm.getName(hash)}"
