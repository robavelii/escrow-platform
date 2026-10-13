package et.escrow.ussdmanager.device

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec

/** The device's long-lived identity key. It never leaves the hardware; only signatures do. */
interface DeviceKey {
    /** SubjectPublicKeyInfo, DER. */
    val publicKey: ByteArray

    /** ECDSA P-256 with SHA-256, DER. */
    fun sign(data: ByteArray): ByteArray
}

/** Hardware-backed keys with Android Key Attestation (DEVICE_API.md, "Keys"). */
interface Attestor {
    /** Creates (or replaces) the device key, attested with [challenge]. Returns the chain, leaf first, DER. */
    fun createDeviceKey(challenge: ByteArray): List<ByteArray>

    /** Creates a throwaway key attested with [challenge] and returns its chain; the key itself is deleted. */
    fun attest(challenge: ByteArray): List<ByteArray>

    /** The device key, or null before enrolment. */
    fun deviceKey(): DeviceKey?
}

/** [Attestor] backed by Android Keystore: EC P-256, StrongBox when the phone has it, never exportable. */
object AndroidKeystore : Attestor {
    private const val PROVIDER = "AndroidKeyStore"
    private const val DEVICE_KEY = "device-key"
    private const val ATTESTATION_KEY = "attestation-key"

    override fun createDeviceKey(challenge: ByteArray): List<ByteArray> {
        generate(DEVICE_KEY, challenge)
        return chain(DEVICE_KEY)
    }

    override fun attest(challenge: ByteArray): List<ByteArray> {
        try {
            generate(ATTESTATION_KEY, challenge)
            return chain(ATTESTATION_KEY)
        } finally {
            keyStore().deleteEntry(ATTESTATION_KEY)
        }
    }

    override fun deviceKey(): DeviceKey? = if (keyStore().containsAlias(DEVICE_KEY)) KeystoreDeviceKey(DEVICE_KEY) else null

    private fun generate(
        alias: String,
        challenge: ByteArray,
    ) {
        fun spec(strongBox: Boolean) =
            KeyGenParameterSpec
                .Builder(alias, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256)
                .setAttestationChallenge(challenge)
                .setIsStrongBoxBacked(strongBox)
                .build()
        val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, PROVIDER)
        try {
            generator.initialize(spec(strongBox = true))
            generator.generateKeyPair()
        } catch (e: StrongBoxUnavailableException) {
            generator.initialize(spec(strongBox = false))
            generator.generateKeyPair()
        }
    }

    private fun chain(alias: String): List<ByteArray> =
        keyStore().getCertificateChain(alias)?.map { it.encoded }?.takeIf { it.isNotEmpty() } ?: error("no attestation chain for $alias")

    private fun keyStore(): KeyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }

    private class KeystoreDeviceKey(
        private val alias: String,
    ) : DeviceKey {
        override val publicKey: ByteArray get() = keyStore().getCertificate(alias).publicKey.encoded

        override fun sign(data: ByteArray): ByteArray =
            Signature.getInstance("SHA256withECDSA").run {
                initSign(keyStore().getKey(alias, null) as PrivateKey)
                update(data)
                sign()
            }
    }
}
