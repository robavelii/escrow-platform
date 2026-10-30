package et.escrow.api

import java.util.UUID

/**
 * What an operator typed into the escrow search, read every way it could be meant (GET /admin/v1/escrows): a reference
 * typed any way, a full id, a Telebirr number in any of its usual forms, a Telebirr transaction number, or words of
 * the description. Each reading that does not apply is null; a search matches an escrow on any reading that does.
 */
data class EscrowSearch(
    val id: UUID?,
    val reference: String?,
    /** `telebirr:09…`, as agreements store payout and refund destinations. */
    val destination: String?,
    val transactionId: String?,
    /** An ILIKE pattern, its wildcards escaped. */
    val words: String?,
) {
    val everything get() = listOf(id, reference, destination, transactionId, words).all { it == null }

    companion object {
        private const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
        private val PHONE = Regex("^[0-9+\\s-]+$")
        private val TRANSACTION = Regex("^[A-Z0-9]{6,20}$")

        fun of(query: String?): EscrowSearch {
            val q = query?.trim().orEmpty()
            if (q.isEmpty()) return EscrowSearch(null, null, null, null, null)
            return EscrowSearch(
                id = runCatching { UUID.fromString(q) }.getOrNull(),
                reference = reference(q),
                destination = telebirr(q)?.let { "telebirr:$it" },
                transactionId = q.uppercase().takeIf { TRANSACTION.matches(it) },
                words = q.takeIf { it.length >= 3 }?.let { "%" + it.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%" },
            )
        }

        /** `ESC-7K3Q-X9MZ` from `esc-7k3q-x9mz`, `ESC7K3QX9MZ` or `7K3QX9MZ`; I and L read as 1, O as 0 (Crockford). */
        internal fun reference(q: String): String? {
            var code = q.uppercase().filter(Char::isLetterOrDigit)
            if (code.length == 11 && code.startsWith("ESC")) code = code.drop(3)
            code = code.map(::crockford).joinToString("")
            if (code.length != 8 || code.any { it !in ALPHABET }) return null
            return "ESC-${code.take(4)}-${code.drop(4)}"
        }

        private fun crockford(c: Char) =
            when (c) {
                'I', 'L' -> '1'
                'O' -> '0'
                else -> c
            }

        /** `0911223344` from `0911 22 33 44`, `911223344` or `+251911223344`. */
        internal fun telebirr(q: String): String? {
            if (!PHONE.matches(q)) return null
            val digits = q.filter(Char::isDigit)
            return when {
                digits.length == 10 && (digits.startsWith("09") || digits.startsWith("07")) -> digits
                digits.length == 9 && (digits.startsWith("9") || digits.startsWith("7")) -> "0$digits"
                digits.length == 12 && (digits.startsWith("2519") || digits.startsWith("2517")) -> "0" + digits.drop(3)
                else -> null
            }
        }
    }
}
