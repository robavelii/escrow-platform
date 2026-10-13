package et.escrow.devices

import org.bouncycastle.asn1.ASN1Boolean
import org.bouncycastle.asn1.ASN1Encodable
import org.bouncycastle.asn1.ASN1Enumerated
import org.bouncycastle.asn1.ASN1Integer
import org.bouncycastle.asn1.ASN1ObjectIdentifier
import org.bouncycastle.asn1.DEROctetString
import org.bouncycastle.asn1.DERSequence
import org.bouncycastle.asn1.DERSet
import org.bouncycastle.asn1.DERTaggedObject
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.Date
import kotlin.random.Random

/**
 * Builds Android Key Attestation chains (leaf, intermediate, root) signed by a test root, with a KeyDescription whose
 * every field can be set, so verifier and enrolment tests run against real certificates rather than mocks.
 * All values are synthetic.
 */
class TestAttestation {
    val root: KeyPair = ecKeys()
    val rootCert: X509Certificate =
        certificate("CN=Test Attestation Root", root.public, "CN=Test Attestation Root", root.private, ca = true)
    private val intermediate: KeyPair = ecKeys()

    data class Options(
        val challenge: ByteArray,
        val leaf: KeyPair = ecKeys(),
        val attestationLevel: Int = 1,
        val keyMintLevel: Int = 1,
        val deviceLocked: Boolean = true,
        val bootState: Int = 0,
        val bootKey: ByteArray = BOOT_KEY,
        val rootOfTrustInHardware: Boolean = true,
        val patchLevel: Int? = 202609,
        val packages: List<String> = listOf("et.escrow.ussdmanager"),
        val digests: List<String> = listOf(SIGNING_DIGEST),
        val extension: Boolean = true,
        val rawExtension: ByteArray? = null,
        val intermediateSerial: BigInteger = BigInteger.valueOf(Random.nextLong(1, Long.MAX_VALUE)),
        val intermediateExpired: Boolean = false,
        val signedByIntermediate: Boolean = true,
    )

    fun rootPem(): String = pem(rootCert)

    fun chain(options: Options): List<X509Certificate> {
        val notAfter =
            if (options.intermediateExpired) {
                Instant.now().minus(
                    Duration.ofDays(1),
                )
            } else {
                Instant.now().plus(Duration.ofDays(3650))
            }
        val intermediateCert =
            certificate(
                "CN=Test Attestation Intermediate",
                intermediate.public,
                "CN=Test Attestation Root",
                root.private,
                ca = true,
                serial = options.intermediateSerial,
                notBefore = Instant.now().minus(Duration.ofDays(30)),
                notAfter = notAfter,
            )
        val extension =
            when {
                options.rawExtension != null -> options.rawExtension
                options.extension -> keyDescription(options)
                else -> null
            }
        val leafSigner = if (options.signedByIntermediate) intermediate.private else ecKeys().private
        val leaf =
            certificate(
                "CN=Android Keystore Key",
                options.leaf.public,
                "CN=Test Attestation Intermediate",
                leafSigner,
                attestation = extension,
            )
        return listOf(leaf, intermediateCert, rootCert)
    }

    fun encoded(options: Options): List<ByteArray> = chain(options).map { it.encoded }

    private fun keyDescription(o: Options): ByteArray {
        val rootOfTrust =
            DERSequence(
                arrayOf<ASN1Encodable>(
                    DEROctetString(o.bootKey),
                    ASN1Boolean.getInstance(o.deviceLocked),
                    ASN1Enumerated(o.bootState),
                    DEROctetString(ByteArray(32) { 7 }),
                ),
            )
        val applicationId =
            DERSequence(
                arrayOf<ASN1Encodable>(
                    DERSet(
                        o.packages
                            .map {
                                DERSequence(
                                    arrayOf<ASN1Encodable>(DEROctetString(it.toByteArray()), ASN1Integer(1)),
                                )
                            }.toTypedArray(),
                    ),
                    DERSet(o.digests.map { DEROctetString(hex(it)) }.toTypedArray()),
                ),
            )
        val software = mutableListOf<ASN1Encodable>(DERTaggedObject(true, 709, DEROctetString(applicationId.encoded)))
        val hardware = mutableListOf<ASN1Encodable>()
        (if (o.rootOfTrustInHardware) hardware else software).add(0, DERTaggedObject(true, 704, rootOfTrust))
        o.patchLevel?.let { hardware.add(DERTaggedObject(true, 706, ASN1Integer(it.toLong()))) }
        return DERSequence(
            arrayOf<ASN1Encodable>(
                ASN1Integer(200),
                ASN1Enumerated(o.attestationLevel),
                ASN1Integer(200),
                ASN1Enumerated(o.keyMintLevel),
                DEROctetString(o.challenge),
                DEROctetString(ByteArray(0)),
                DERSequence(software.toTypedArray()),
                DERSequence(hardware.toTypedArray()),
            ),
        ).encoded
    }

    companion object {
        /** Synthetic stand-in for the release certificate's SHA-256. */
        val SIGNING_DIGEST = "ab".repeat(32)
        val BOOT_KEY = ByteArray(32) { (it * 3).toByte() }

        fun ecKeys(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

        fun sign(
            key: PrivateKey,
            data: ByteArray,
        ): ByteArray =
            Signature.getInstance("SHA256withECDSA").run {
                initSign(key)
                update(data)
                sign()
            }

        fun pem(cert: X509Certificate) =
            "-----BEGIN CERTIFICATE-----\n" + Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(cert.encoded) +
                "\n-----END CERTIFICATE-----\n"

        private fun hex(text: String) = ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

        private fun certificate(
            subject: String,
            key: PublicKey,
            issuer: String,
            signer: PrivateKey,
            ca: Boolean = false,
            serial: BigInteger = BigInteger.valueOf(Random.nextLong(1, Long.MAX_VALUE)),
            notBefore: Instant = Instant.now().minus(Duration.ofDays(1)),
            notAfter: Instant = Instant.now().plus(Duration.ofDays(3650)),
            attestation: ByteArray? = null,
        ): X509Certificate {
            val builder =
                JcaX509v3CertificateBuilder(X500Name(issuer), serial, Date.from(notBefore), Date.from(notAfter), X500Name(subject), key)
            if (ca) builder.addExtension(Extension.basicConstraints, true, BasicConstraints(true))
            attestation?.let { builder.addExtension(ASN1ObjectIdentifier(KeyDescription.OID), false, it) }
            val holder = builder.build(JcaContentSignerBuilder("SHA256withECDSA").build(signer))
            return JcaX509CertificateConverter().getCertificate(holder)
        }
    }
}
