package et.escrow.ussdmanager.ussd

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import et.escrow.ussdmanager.journal.AesGcmCipher
import et.escrow.ussdmanager.journal.RecordCipher
import java.io.File
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * The wallet PIN, encrypted at rest (DEVICE_GATEWAY_PLAN §4, `PinVault`). It is decrypted only for the PIN step of a
 * USSD session, handed to the caller as a char array that is wiped as soon as the step returns, and never logged,
 * sent, shown or written anywhere else.
 */
class PinVault(
    private val file: File,
    private val cipher: RecordCipher,
) {
    fun isSet(): Boolean = file.exists()

    /** Seals [pin] (4 to 8 digits) and wipes the caller's array. */
    @Synchronized
    fun store(pin: CharArray) {
        val bytes = ByteArray(pin.size) { pin[it].code.toByte() }
        try {
            require(pin.size in 4..8 && pin.all { it in '0'..'9' }) { "a PIN is 4 to 8 digits" }
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeBytes(cipher.seal(bytes))
            check(tmp.renameTo(file)) { "could not store the PIN" }
        } finally {
            bytes.fill(0)
            pin.fill('\u0000')
        }
    }

    /** Runs [block] with the PIN; the array is wiped when [block] returns or throws. */
    @Synchronized
    fun withPin(block: (CharArray) -> Unit) {
        check(isSet()) { "no PIN in the vault" }
        val bytes = cipher.open(file.readBytes())
        val pin = CharArray(bytes.size) { bytes[it].toInt().toChar() }
        bytes.fill(0)
        try {
            block(pin)
        } finally {
            pin.fill('\u0000')
        }
    }

    @Synchronized
    fun clear() {
        file.delete()
    }

    override fun toString() = "PinVault(set=${isSet()})"
}

/**
 * The PIN's key: its own Android Keystore key, separate from the journal's, usable only while the phone is unlocked.
 * A stolen locked phone cannot decrypt the PIN even with the vault file.
 */
object KeystorePinCipher : AesGcmCipher(::pinKey)

private const val PIN_KEY_ALIAS = "pin-vault-key"

private fun pinKey(): SecretKey {
    val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    (keyStore.getKey(PIN_KEY_ALIAS, null) as? SecretKey)?.let { return it }
    val spec =
        KeyGenParameterSpec
            .Builder(PIN_KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setUnlockedDeviceRequired(true)
            .build()
    return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply { init(spec) }.generateKey()
}
