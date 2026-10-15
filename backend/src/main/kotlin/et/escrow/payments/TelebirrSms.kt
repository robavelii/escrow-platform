package et.escrow.payments

import et.escrow.shared.Money
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset

enum class TelebirrSmsKind { CREDIT, DEBIT, BALANCE }

/**
 * What a Telebirr SMS says. [balance] is always the e-money wallet, [otherBalance] a savings, incentive or bonus
 * account. A field is null when the message does not carry it. SMS are hints, never evidence: funding needs a balance
 * delta as well (DEVICE_GATEWAY_PLAN §2).
 *
 * The same parser as the USSD Manager's, re-run here on the raw body: the backend never trusts the phone's parse.
 */
data class TelebirrSms(
    val kind: TelebirrSmsKind,
    val amount: Money?,
    val balance: Money?,
    val otherBalance: Money?,
    val transactionId: String?,
    val counterpartyName: String?,
    val counterpartyPhone: String?,
    val serviceFee: Money?,
    val vat: Money?,
    /** The time written in the body, in East Africa Time. Never trust it alone (one real SMS says the year 2611). */
    val occurredAt: OffsetDateTime?,
) {
    /** Redacted: SMS carry names, phone numbers and balances. */
    override fun toString() = "TelebirrSms($kind, ${transactionId ?: "no transaction id"})"
}

/**
 * Parses Telebirr transaction SMS (fixtures and format notes: `fixtures/telebirr-sms/README.md`). A port of the USSD
 * Manager's parser; both are tested against the same fixtures.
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
        val party = if (kind != TelebirrSmsKind.BALANCE) counterparty.find(text) else null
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

    private fun classify(text: String): Pair<TelebirrSmsKind, Money?>? {
        credit.firstNotNullOfOrNull { it.find(text) }?.let { return TelebirrSmsKind.CREDIT to decimal(it.groupValues[1]) }
        debit.firstNotNullOfOrNull { it.find(text) }?.let { return TelebirrSmsKind.DEBIT to decimal(it.groupValues[1]) }
        balanceWithAmount.firstNotNullOfOrNull { it.find(text) }?.let { return TelebirrSmsKind.BALANCE to decimal(it.groupValues[1]) }
        if (balanceOnly.any { it.containsMatchIn(text) }) return TelebirrSmsKind.BALANCE to null
        return null
    }

    private fun first(
        patterns: List<Regex>,
        text: String,
    ): Money? = patterns.firstNotNullOfOrNull { it.find(text) }?.let { decimal(it.groupValues[1]) }

    private fun occurredAt(text: String): OffsetDateTime? {
        val day = dayFirst.find(text)
        val year = yearFirst.find(text)
        val match = listOfNotNull(day, year).minByOrNull { it.range.first } ?: return null
        val g = match.groupValues.drop(1).map(String::toInt)
        val (y, m, d) = if (match === day) Triple(g[2], g[1], g[0]) else Triple(g[0], g[1], g[2])
        return runCatching { LocalDateTime.of(y, m, d, g[3], g[4], g[5]).atOffset(EAT) }.getOrNull()
    }

    /** "2,206.02" → 2206.02 ETB. */
    internal fun decimal(text: String): Money = Money.parse(text.replace(",", ""))
}

/** Ethio telecom mobile numbers as Telebirr shows them. */
object TelebirrNumbers {
    private val LOCAL = Regex("^09\\d{8}$")

    /** `2519…` → `09…`; anything else unchanged. */
    fun local(msisdn: String): String = if (msisdn.startsWith("251") && msisdn.length == 12) "0" + msisdn.drop(3) else msisdn

    /** The local `09…` number in [destination] (`telebirr:09…` or `telebirr:2519…`), or null when it holds none. */
    fun fromDestination(destination: String?): String? =
        destination
            ?.removePrefix("telebirr:")
            ?.takeIf { destination.startsWith("telebirr:") }
            ?.let(::local)
            ?.takeIf { LOCAL.matches(it) }

    /**
     * Whether an SMS's counterparty number fits [local] (`09…`): shown in full (`2519…`), masked internationally
     * (`2519****1234`) or masked locally (`0944****97`). No number is no match.
     */
    fun matches(
        shown: String?,
        local: String,
    ): Boolean {
        if (shown == null) return false
        val forms = listOf(local, "251" + local.drop(1))
        return forms.any { form -> form.length == shown.length && shown.indices.all { shown[it] == '*' || shown[it] == form[it] } }
    }
}
