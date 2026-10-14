package et.escrow.ussdmanager.sms

import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset

enum class SmsKind { CREDIT, DEBIT, BALANCE }

/**
 * What a Telebirr SMS says. Amounts are plain decimal strings with two decimals ("2206.02"); [balance] is always the
 * e-money wallet, [otherBalance] a savings, incentive or bonus account. A field is null when the message does not
 * carry it. SMS are hints, never evidence: the backend confirms every one with a balance delta.
 */
data class TelebirrSms(
    val kind: SmsKind,
    val amount: String?,
    val balance: String?,
    val otherBalance: String?,
    val transactionId: String?,
    val counterpartyName: String?,
    val counterpartyPhone: String?,
    val serviceFee: String?,
    val vat: String?,
    /** The time written in the body, in East Africa Time. Never trust it alone (one real SMS says the year 2611). */
    val occurredAt: OffsetDateTime?,
) {
    /** Redacted: SMS carry names, phone numbers and balances. */
    override fun toString() = "TelebirrSms($kind, ${transactionId ?: "no transaction id"})"
}

/**
 * Parses Telebirr transaction SMS (fixtures and format notes: `fixtures/telebirr-sms/README.md`).
 *
 * Only sender [SENDER] is accepted. Whitespace is collapsed first, so doubled spaces and line breaks inside phrases
 * do not matter. The message type comes from one anchoring phrase; fields are read by phrase, not by position, because
 * the wording has drifted for years. Anything that is not a recognised credit, debit or balance message (promotions,
 * PIN errors, bonuses, airtime received) yields null.
 */
object TelebirrSmsParser {
    const val SENDER = "127"
    val EAT: ZoneOffset = ZoneOffset.ofHours(3)

    private const val AMOUNT = """([\d,]+(?:\.\d{1,2})?)"""
    private const val TXN = """([A-Z0-9]{10})(?![A-Z0-9])"""
    private val ignoreCase = setOf(RegexOption.IGNORE_CASE)

    private val credit =
        listOf(
            Regex("""You have received ETB $AMOUNT by transaction number""", ignoreCase),
            Regex("""You have received ETB $AMOUNT from (?!telebirr agent)""", ignoreCase),
            Regex("""account has been credited with ETB $AMOUNT""", ignoreCase),
        )
    private val debit =
        listOf(
            Regex("""You have transferred ETB $AMOUNT""", ignoreCase),
            Regex("""You have paid ETB $AMOUNT""", ignoreCase),
            Regex("""You have recharged ETB $AMOUNT airtime""", ignoreCase),
        )
    private val balanceWithAmount =
        listOf(
            Regex("""successfully deposited ETB $AMOUNT""", ignoreCase),
            Regex("""successfully withdraw ETB $AMOUNT""", ignoreCase),
            Regex("""You have got ETB $AMOUNT cash-back""", ignoreCase),
        )
    private val balanceOnly =
        listOf(
            Regex("""is reversed to your account""", ignoreCase),
            Regex("""E-Money Account Balance is : ETB""", ignoreCase),
            Regex("""insufficient balance""", ignoreCase),
        )

    /** In priority order: the bank's own reference and a reversal's receipt number must never be taken. */
    private val transactionId =
        listOf(
            Regex("""Your telebirr transaction number is $TXN"""),
            Regex("""Your transaction number is $TXN"""),
            Regex("""Your transaction number $TXN is"""),
            Regex("""by transaction number $TXN"""),
            Regex("""with transaction number $TXN"""),
        )
    private val walletBalance =
        listOf(
            Regex("""E-Money Account Balance is : ETB $AMOUNT""", ignoreCase),
            Regex("""(?:telebirr|e-money) account balance is ETB $AMOUNT""", ignoreCase),
            Regex("""Your current (?:telebirr )?balance is ETB $AMOUNT""", ignoreCase),
            Regex("""Your account balance is ETB $AMOUNT""", ignoreCase),
        )
    private val otherBalance =
        listOf(
            Regex("""Incentive Account Balance is : ETB $AMOUNT""", ignoreCase),
            Regex("""saving balance is ETB $AMOUNT""", ignoreCase),
        )
    private val serviceFee = Regex("""service fee ?(?:\(including 15% VAT\) )?is ETB $AMOUNT""", ignoreCase)
    private val vat = Regex("""15% VAT on the service fee is ETB $AMOUNT""", ignoreCase)
    private val counterparty = Regex("""\b(?:from|to) ([^()]+?) ?\( ?(\d{12}|2519\*{4}\d{4}|0\d{3}\*{4}\d{2})\)""")
    private val dayFirst = Regex("""(\d{2})/(\d{2})/(\d{4}) (\d{2}):(\d{2}):(\d{2})""")
    private val yearFirst = Regex("""(\d{4})-(\d{2})-(\d{2}) (\d{2}):(\d{2}):(\d{2})""")

    fun parse(
        sender: String,
        body: String,
    ): TelebirrSms? {
        if (sender.trim() != SENDER) return null
        val text = body.replace(Regex("""\s+"""), " ").trim()
        val (kind, amount) = classify(text) ?: return null
        val party = if (kind != SmsKind.BALANCE) counterparty.find(text) else null
        return TelebirrSms(
            kind = kind,
            amount = amount,
            balance = first(walletBalance, text),
            otherBalance = first(otherBalance, text),
            transactionId = transactionId.firstNotNullOfOrNull { it.find(text)?.groupValues?.get(1) },
            counterpartyName = party?.groupValues?.get(1)?.trim(),
            counterpartyPhone = party?.groupValues?.get(2),
            serviceFee = serviceFee.find(text)?.let { decimal(it.groupValues[1]) },
            vat = vat.find(text)?.let { decimal(it.groupValues[1]) },
            occurredAt = occurredAt(text),
        )
    }

    private fun classify(text: String): Pair<SmsKind, String?>? {
        credit.firstNotNullOfOrNull { it.find(text) }?.let { return SmsKind.CREDIT to decimal(it.groupValues[1]) }
        debit.firstNotNullOfOrNull { it.find(text) }?.let { return SmsKind.DEBIT to decimal(it.groupValues[1]) }
        balanceWithAmount.firstNotNullOfOrNull { it.find(text) }?.let { return SmsKind.BALANCE to decimal(it.groupValues[1]) }
        if (balanceOnly.any { it.containsMatchIn(text) }) return SmsKind.BALANCE to null
        return null
    }

    private fun first(
        patterns: List<Regex>,
        text: String,
    ): String? = patterns.firstNotNullOfOrNull { it.find(text) }?.let { decimal(it.groupValues[1]) }

    private fun occurredAt(text: String): OffsetDateTime? {
        val day = dayFirst.find(text)
        val year = yearFirst.find(text)
        val match = listOfNotNull(day, year).minByOrNull { it.range.first } ?: return null
        val g = match.groupValues.drop(1).map(String::toInt)
        val (y, m, d) = if (match === day) Triple(g[2], g[1], g[0]) else Triple(g[0], g[1], g[2])
        return runCatching { LocalDateTime.of(y, m, d, g[3], g[4], g[5]).atOffset(EAT) }.getOrNull()
    }

    /** "2,206.02" → "2206.02"; "5000" → "5000.00"; "8.5" → "8.50". */
    internal fun decimal(text: String): String {
        val plain = text.replace(",", "")
        val whole = plain.substringBefore('.')
        val fraction = plain.substringAfter('.', "").padEnd(2, '0')
        return "$whole.$fraction"
    }
}
