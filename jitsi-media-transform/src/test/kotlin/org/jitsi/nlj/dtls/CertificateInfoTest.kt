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
import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.shouldBe
import org.bouncycastle.asn1.ASN1ObjectIdentifier
import org.bouncycastle.asn1.x509.Certificate
import org.bouncycastle.asn1.x9.ECNamedCurveTable
import org.bouncycastle.asn1.x9.X9ObjectIdentifiers
import org.bouncycastle.tls.AlertDescription
import org.bouncycastle.tls.HashAlgorithm
import org.bouncycastle.tls.SignatureAlgorithm
import org.bouncycastle.tls.SignatureAndHashAlgorithm
import org.bouncycastle.tls.TlsFatalAlert
import org.jitsi.config.withNewConfig
import java.security.interfaces.ECPublicKey

/**
 * Verifies that the generated certificate has a key on the requested (or configured) curve, and which algorithm
 * [CertificateInfo.signatureAlgorithmFor] signs the handshake with.
 */
class CertificateInfoTest : ShouldSpec() {
    private val sha256 = CertificateCurve.SECP256R1.signatureAlgorithm
    private val sha384 = CertificateCurve.SECP384R1.signatureAlgorithm
    private val sha512 = SignatureAndHashAlgorithm(HashAlgorithm.sha512, SignatureAlgorithm.ecdsa)
    private val rsaSha256 = SignatureAndHashAlgorithm(HashAlgorithm.sha256, SignatureAlgorithm.rsa)

    /** Asserts that the key pair and the certificate of [info] are on [curve], with a field of [bits] bits. */
    private fun assertCurve(info: CertificateInfo, curve: CertificateCurve, bits: Int) {
        info.curve shouldBe curve
        (info.keyPair.public as ECPublicKey).params.curve.field.fieldSize shouldBe bits

        val x509 = Certificate.getInstance(info.certificate.getCertificateAt(0).encoded)
        ASN1ObjectIdentifier.getInstance(x509.subjectPublicKeyInfo.algorithm.parameters) shouldBe
            ECNamedCurveTable.getOID(curve.curveName)
    }

    init {
        context("The generated certificate") {
            should("have a secp256r1 key by default") {
                assertCurve(DtlsUtils.generateCertificateInfo(), CertificateCurve.SECP256R1, 256)
            }
            should("have a key on the requested curve") {
                assertCurve(
                    DtlsUtils.generateCertificateInfo(curve = CertificateCurve.SECP256R1),
                    CertificateCurve.SECP256R1,
                    256
                )
                assertCurve(
                    DtlsUtils.generateCertificateInfo(curve = CertificateCurve.SECP384R1),
                    CertificateCurve.SECP384R1,
                    384
                )
            }
            should("have a key on the configured curve") {
                withNewConfig("jmt.dtls.certificate-curve = secp384r1") {
                    assertCurve(DtlsUtils.generateCertificateInfo(), CertificateCurve.SECP384R1, 384)
                }
            }
            should("be self-signed with SHA-256 whatever the curve") {
                // A libjitsi-based peer may look up the signaled fingerprint by the hash of this signature.
                CertificateCurve.entries.forEach { curve ->
                    val info = DtlsUtils.generateCertificateInfo(unsigned = false, curve = curve)
                    val x509 = Certificate.getInstance(info.certificate.getCertificateAt(0).encoded)
                    x509.signatureAlgorithm.algorithm shouldBe X9ObjectIdentifiers.ecdsa_with_SHA256
                }
            }
        }
        context("The algorithm the handshake is signed with") {
            val p256 = DtlsUtils.generateCertificateInfo(curve = CertificateCurve.SECP256R1)
            val p384 = DtlsUtils.generateCertificateInfo(curve = CertificateCurve.SECP384R1)

            fun assertRefused(info: CertificateInfo, tls13: Boolean, peer: List<SignatureAndHashAlgorithm>) {
                shouldThrow<TlsFatalAlert> { info.signatureAlgorithmFor(tls13, peer) }.alertDescription shouldBe
                    AlertDescription.handshake_failure
            }

            should("match the curve when the peer accepts it") {
                listOf(false, true).forEach { tls13 ->
                    p256.signatureAlgorithmFor(tls13, listOf(sha256)) shouldBe sha256
                    p256.signatureAlgorithmFor(tls13, listOf(sha384, sha256)) shouldBe sha256
                    p384.signatureAlgorithmFor(tls13, listOf(sha384)) shouldBe sha384
                    // Whatever the order of the peer's list.
                    p384.signatureAlgorithmFor(tls13, listOf(sha256, sha384)) shouldBe sha384
                }
            }
            should("match the curve when the peer gave no list") {
                listOf(false, true).forEach { tls13 ->
                    p256.signatureAlgorithmFor(tls13, null) shouldBe sha256
                    p384.signatureAlgorithmFor(tls13, null) shouldBe sha384
                }
            }
            should("fall back to SHA-256 with DTLS 1.2 when the peer doesn't accept the matching hash") {
                p384.signatureAlgorithmFor(false, listOf(sha256)) shouldBe sha256
                p384.signatureAlgorithmFor(false, listOf(sha512, sha256)) shouldBe sha256
            }
            should("not fall back to SHA-256 with DTLS 1.3, which ties the hash to the curve") {
                assertRefused(p384, true, listOf(sha256))
            }
            should("be refused when the peer accepts neither hash") {
                listOf(false, true).forEach { tls13 ->
                    assertRefused(p384, tls13, listOf(sha512))
                    assertRefused(p384, tls13, listOf(rsaSha256))
                    assertRefused(p384, tls13, emptyList())
                    assertRefused(p256, tls13, listOf(sha384))
                    assertRefused(p256, tls13, emptyList())
                }
            }
        }
        context("The name of a signature algorithm") {
            should("give the signature and the hash") {
                sha384.displayName() shouldBe "ecdsa-sha384"
            }
        }
    }
}
