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

import org.bouncycastle.asn1.ASN1Encoding
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x500.X500NameBuilder
import org.bouncycastle.asn1.x500.style.BCStyle
import org.bouncycastle.asn1.x509.Certificate
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.jce.ECNamedCurveTable
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.operator.DefaultDigestAlgorithmIdentifierFinder
import org.bouncycastle.operator.NoSignatureContentSigner
import org.bouncycastle.operator.bc.BcDefaultDigestProvider
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.bouncycastle.tls.AlertDescription
import org.bouncycastle.tls.AlertLevel
import org.bouncycastle.tls.crypto.impl.bc.BcTlsCertificate
import org.bouncycastle.tls.crypto.impl.bc.BcTlsCrypto
import org.jitsi.utils.logging2.Logger
import org.jitsi.utils.logging2.cdebug
import org.jitsi.utils.logging2.cerror
import org.jitsi.utils.logging2.cinfo
import org.jitsi.utils.logging2.cwarn
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.Security
import java.time.Duration
import java.util.Date
import java.util.NoSuchElementException

private val SECURE_RANDOM = SecureRandom()
val BC_TLS_CRYPTO = BcTlsCrypto(SECURE_RANDOM)

/**
 * Various helper utilities for DTLS
 *
 * https://tools.ietf.org/html/draft-ietf-rtcweb-security-arch-18
 */
class DtlsUtils {
    companion object {
        init {
            Security.addProvider(BouncyCastleProvider())
        }

        /**
         * Generates a new certificate and key pair; the certificate is unsigned (RFC 9925) if [unsigned], and the
         * key is on [curve]. Both default to the configured values.
         */
        fun generateCertificateInfo(
            unsigned: Boolean = DtlsConfig.config.useAlgUnsigned,
            curve: CertificateCurve = DtlsConfig.config.certificateCurve
        ): CertificateInfo {
            val cn = generateCN("TODO-APP-NAME", "TODO-APP-VERSION")
            val keyPair = generateEcKeyPair(curve)
            val x509certificate = generateCertificate(cn, keyPair, unsigned)
            val localFingerprintHashFunction = DtlsConfig.config.localFingerprintHashFunction
            val localFingerprint = x509certificate.getFingerprint(localFingerprintHashFunction)

            val certificate = org.bouncycastle.tls.Certificate(
                arrayOf(BcTlsCertificate(BC_TLS_CRYPTO, x509certificate))
            )
            return CertificateInfo(
                keyPair,
                certificate,
                localFingerprintHashFunction,
                localFingerprint,
                System.currentTimeMillis(),
                curve
            )
        }

        /**
         * A helper which finds an SRTP protection profile present in both
         * [ours] and [theirs].  Throws [DtlsException] if no common profile is found.
         */
        fun chooseSrtpProtectionProfile(ours: Iterable<Int>, theirs: Iterable<Int>): Int = try {
            ours.first(theirs::contains)
        } catch (e: NoSuchElementException) {
            throw DtlsException(
                "No common SRTP protection profile found.  Ours: ${ours.joinToString()} " +
                    "Theirs: ${theirs.joinToString()}"
            )
        }

        /**
         * Generate an x509 certificate valid from 1 day ago until 7 days from now, either self-signed or [unsigned]
         * (RFC 9925). The self-signature is SHA256withECDSA whatever the curve of the key. It is independent of the
         * algorithm the handshake is signed with. A libjitsi-based peer without jitsi/libjitsi#594 looks up the
         * signaled fingerprint by the hash of this signature, so the hash must stay the one of
         * `local-fingerprint-hash-function` (SHA-256 by default).
         */
        private fun generateCertificate(subject: X500Name, keyPair: KeyPair, unsigned: Boolean): Certificate {
            val now = System.currentTimeMillis()
            val startDate = Date(now - Duration.ofDays(1).toMillis())
            val expiryDate = Date(now + Duration.ofDays(7).toMillis())
            val serialNumber = BigInteger.valueOf(now)

            val certBuilder = JcaX509v3CertificateBuilder(
                subject,
                serialNumber,
                startDate,
                expiryDate,
                subject,
                keyPair.public
            )
            val signer = if (unsigned) {
                // RFC 9925: an "unsigned" certificate, with the id-alg-unsigned algorithm and an empty signature.
                NoSignatureContentSigner()
            } else {
                JcaContentSignerBuilder("SHA256withECDSA").build(keyPair.private)
            }

            return certBuilder.build(signer).toASN1Structure()
        }

        /**
         * Generate an elliptic-curve keypair on [curve]. The configured default (`jmt.dtls.certificate-curve`) is
         * the secp256r1 named curve, which WebRTC requires:
         * "All Implementations MUST implement DTLS 1.2 with the
         * TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256 cipher suite and the P-256
         * curve"
         *
         * --https://tools.ietf.org/html/draft-ietf-rtcweb-security-arch-18#section-6.5
         *
         * NOTE(brian): I used 'secp256r1' specifically because it's what I saw in wireshark traces from chrome
         */
        private fun generateEcKeyPair(curve: CertificateCurve): KeyPair {
            val keyGen = KeyPairGenerator.getInstance("EC", "BC")
            val ecCurveSpec = ECNamedCurveTable.getParameterSpec(curve.curveName)

            keyGen.initialize(ecCurveSpec)

            return keyGen.generateKeyPair()
        }

        /**
         * Generate an [X500Name] using the given [appName] and [appVersion]
         */
        private fun generateCN(appName: String, appVersion: String): X500Name {
            val builder = X500NameBuilder(BCStyle.INSTANCE)
            val rdn = "$appName $appVersion"
            builder.addRDN(BCStyle.CN, rdn)
            return builder.build()
        }

        /**
         * Verifies and validates a specific certificate against the fingerprints
         * presented by the remote endpoint via the signaling path.
         *
         * @param certificateInfo the certificate to be verified and validated against
         * the fingerprints presented by the remote endpoint via the signaling path
         * @throws [DtlsException] if [certificateInfo] fails validation
         */
        fun verifyAndValidateCertificate(
            certificateInfo: org.bouncycastle.tls.Certificate,
            remoteFingerprints: Map<String, List<String>>
        ) {
            if (certificateInfo.certificateList.isEmpty()) {
                throw DtlsException("The remote certificate chain is empty.")
            }
            for (currCertificate in certificateInfo.certificateList) {
                val x509Cert = Certificate.getInstance(currCertificate.encoded)
                verifyAndValidateCertificate(x509Cert, remoteFingerprints)
            }
        }

        /**
         * Verifies and validates a specific certificate against the fingerprints
         * presented by the remote endpoint via the signaling path.
         *
         * @param certificate the certificate to be verified and validated against
         * the fingerprints presented by the remote endpoint via the signaling path.
         * @throws DtlsException if the specified [certificate] failed to verify
         * and validate against the fingerprints presented by the remote endpoint
         * via the signaling path.
         */
        private fun verifyAndValidateCertificate(
            certificate: Certificate,
            remoteFingerprints: Map<String, List<String>>
        ) {
            /* RFC 8122:
             *    An endpoint MUST select the set of fingerprints that use its most
             *    preferred hash function (out of those offered by the peer) and verify
             *    that each certificate used matches one fingerprint out of that set.
             */
            DtlsConfig.config.acceptedFingerprintHashFunctions.forEach { hashFunction ->
                val fingerprints = remoteFingerprints[hashFunction] ?: return@forEach

                val certificateFingerprint = certificate.getFingerprint(hashFunction)

                if (fingerprints.none { it == certificateFingerprint }) {
                    throw DtlsException(
                        "None of the fingerprints ${fingerprints.joinToString()} match the $hashFunction-hashed " +
                            "certificate $certificateFingerprint"
                    )
                }
                return@verifyAndValidateCertificate
            }
            /* If we got here none of our accepted fingerprint functions were listed. */
            throw DtlsException(
                "No fingerprint declared over the signaling path with any of the accepted hash functions: " +
                    DtlsConfig.config.acceptedFingerprintHashFunctions.joinToString()
            )
        }

        /**
         * Computes the fingerprint of a [org.bouncycastle.asn1.x509.Certificate] using [hashFunction] and returns it
         * as a [String]
         */
        private fun Certificate.getFingerprint(hashFunction: String): String {
            val digAlgId = DefaultDigestAlgorithmIdentifierFinder().find(hashFunction.uppercase())
            val digest = BcDefaultDigestProvider.INSTANCE.get(digAlgId)
            val input: ByteArray = getEncoded(ASN1Encoding.DER)
            val output = ByteArray(digest.digestSize)

            digest.update(input, 0, input.size)
            digest.doFinal(output, 0)

            return output.toFingerprint()
        }

        private val HEX_CHARS = "0123456789ABCDEF".toCharArray()

        /**
         * Helper function to convert a [ByteArray] to a colon-delimited hex string
         */
        private fun ByteArray.toFingerprint(): String {
            val buf = StringBuffer()
            for (i in 0 until size) {
                val octet = get(i).toInt()
                val firstIndex = (octet and 0xF0).ushr(4)
                val secondIndex = octet and 0x0F
                buf.append(HEX_CHARS[firstIndex])
                buf.append(HEX_CHARS[secondIndex])
                if (i < size - 1) {
                    buf.append(":")
                }
            }
            return buf.toString()
        }
    }

    class DtlsException(msg: String) : Exception(msg)
}

@Suppress("NOTHING_TO_INLINE") // Avoid adding to the trace in the log file
inline fun Logger.notifyAlertRaised(alertLevel: Short, alertDescription: Short, message: String?, cause: Throwable?) {
    val detail = (message?.let { ": $it" } ?: "") + (cause?.let { " (caused by $it)" } ?: "")
    when {
        alertDescription == AlertDescription.close_notify -> cdebug { "close_notify raised, connection closing" }

        // In DTLS, BouncyCastle raises every fatal alert with no message and no cause (DTLSRecordLayer.fail), then
        // throws the exception that caused it. The caller logs that exception, so this line adds only the alert
        // name, and warn is enough.
        alertLevel == AlertLevel.fatal -> cwarn {
            "Fatal alert raised: ${AlertDescription.getName(alertDescription)}$detail"
        }

        else -> cinfo {
            "Alert raised: level=$alertLevel, description=${AlertDescription.getName(alertDescription)}$detail"
        }
    }
}

inline fun Logger.notifyAlertReceived(alertLevel: Short, alertDescription: Short) {
    when (alertDescription) {
        AlertDescription.close_notify -> cinfo { "close_notify received, connection closing" }

        else -> cerror {
            "Alert received: level=$alertLevel, description=$alertDescription " +
                "(${AlertDescription.getName(alertDescription)})"
        }
    }
}
