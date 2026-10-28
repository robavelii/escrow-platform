package et.escrow.ussdmanager.sms

import et.escrow.ussdmanager.api.DeviceApi
import et.escrow.ussdmanager.api.RequestSigner
import et.escrow.ussdmanager.journal.JournalCorruptException
import et.escrow.ussdmanager.journal.RecordCipher
import et.escrow.ussdmanager.journal.SealedLog
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList

/** Where an SMS came from: the live broadcast, or a re-scan of the inbox that catches broadcasts the app missed. */
enum class SmsSource { BROADCAST, RESCAN }

/** A Telebirr SMS waiting to go to the backend (DEVICE_API.md, "SMS events"). */
data class SmsEvent(
    /** The Telebirr transaction id, or a hash of the body when the SMS has none. Deduplicates redeliveries. */
    val dedupeKey: String,
    val sender: String,
    val receivedAt: Instant,
    val body: String,
    val parsed: TelebirrSms,
    /** The time in the body is not within minutes of when the phone received it: don't trust it. */
    val timeSuspect: Boolean,
    val source: SmsSource,
) {
    override fun toString() = "SmsEvent($dedupeKey, ${parsed.kind}, $source)"
}

sealed interface IngestResult {
    data class Stored(
        val event: SmsEvent,
    ) : IngestResult

    data object Duplicate : IngestResult

    /** Not from Telebirr's sender, or not a credit, debit or balance message. */
    data object Ignored : IngestResult
}

/**
 * The SMS outbox: every Telebirr SMS the phone accepts is stored once (encrypted, in a [SealedLog]) and stays until the
 * backend has it. Stored events survive restarts; sent ones are remembered so a re-scan never sends them again.
 */
class SmsOutbox(
    file: File,
    cipher: RecordCipher,
) {
    private val log = SealedLog(file, cipher)
    private val events = LinkedHashMap<String, SmsEvent>()
    private val sent = HashSet<String>()

    init {
        for (record in log.replay()) {
            val json =
                try {
                    JSONObject(String(record, Charsets.UTF_8))
                } catch (e: Exception) {
                    throw JournalCorruptException("an SMS outbox record cannot be read")
                }
            val key = json.getString("key")
            if (json.optBoolean("sent")) sent += key else events[key] = decode(json)
        }
        events.keys.removeAll(sent)
    }

    @Synchronized
    fun contains(key: String) = key in events || key in sent

    @Synchronized
    fun add(event: SmsEvent): Boolean {
        if (contains(event.dedupeKey)) return false
        log.append(encode(event).toString().toByteArray(Charsets.UTF_8))
        events[event.dedupeKey] = event
        return true
    }

    @Synchronized
    fun markSent(key: String) {
        if (key in sent) return
        log.append(
            JSONObject()
                .put("key", key)
                .put("sent", true)
                .toString()
                .toByteArray(Charsets.UTF_8),
        )
        events.remove(key)
        sent += key
    }

    /** Events not yet acknowledged by the backend, oldest first. */
    @Synchronized
    fun pending(): List<SmsEvent> = events.values.toList()

    private fun encode(event: SmsEvent) =
        JSONObject()
            .put("key", event.dedupeKey)
            .put("sender", event.sender)
            .put("receivedAt", event.receivedAt.toString())
            .put("body", event.body)
            .put("timeSuspect", event.timeSuspect)
            .put("source", event.source.name)

    private fun decode(json: JSONObject): SmsEvent {
        val sender = json.getString("sender")
        val body = json.getString("body")
        return SmsEvent(
            dedupeKey = json.getString("key"),
            sender = sender,
            receivedAt = Instant.parse(json.getString("receivedAt")),
            body = body,
            parsed = TelebirrSmsParser.parse(sender, body) ?: throw JournalCorruptException("a stored SMS no longer parses"),
            timeSuspect = json.getBoolean("timeSuspect"),
            source = SmsSource.valueOf(json.getString("source")),
        )
    }
}

/**
 * Accepts an incoming SMS: only sender `127`, only messages the parser recognises, each transaction once however many
 * times it is delivered or re-scanned.
 */
class SmsIngest(
    private val outbox: SmsOutbox,
    private val plausibleDelay: Duration = Duration.ofMinutes(30),
) {
    fun accept(
        sender: String,
        body: String,
        receivedAt: Instant,
        source: SmsSource,
    ): IngestResult {
        val parsed = TelebirrSmsParser.parse(sender, body) ?: return IngestResult.Ignored
        val key = parsed.transactionId ?: ("sha256:" + sha256(body))
        val written = parsed.occurredAt?.toInstant()
        // The SMS arrives 0-3 minutes after the time in its body; anything far outside that is not to be trusted.
        val suspect =
            written != null &&
                (written.isAfter(receivedAt.plus(Duration.ofMinutes(5))) || written.isBefore(receivedAt.minus(plausibleDelay)))
        val event = SmsEvent(key, sender.trim(), receivedAt, body, parsed, suspect, source)
        if (outbox.contains(key) || !outbox.add(event)) {
            // A balance answer carries no transaction id, so the same balance twice reads as one message. It is still
            // a new reading: listeners (a balance check waiting for its answer) hear it, and it is not uploaded again.
            if (parsed.kind == SmsKind.BALANCE) notify(event)
            return IngestResult.Duplicate
        }
        notify(event)
        return IngestResult.Stored(event)
    }

    private val listeners = CopyOnWriteArrayList<(SmsEvent) -> Unit>()

    private fun notify(event: SmsEvent) {
        for (listener in listeners) runCatching { listener(event) }
    }

    /** Calls [listener] with every SMS stored from now on (e.g. a payout waiting for its debit SMS) until closed. */
    fun subscribe(listener: (SmsEvent) -> Unit): AutoCloseable {
        listeners += listener
        return AutoCloseable { listeners -= listener }
    }

    private fun sha256(text: String) =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
}

/** Sends pending SMS events to the backend, oldest first; stops at the first failure and retries on the next run. */
class SmsUploader(
    private val outbox: SmsOutbox,
    private val api: DeviceApi,
    private val signer: RequestSigner,
) {
    fun upload(): Int = uploadAll().size

    /** Posts every pending SMS, oldest first, until one fails. The ones the backend now has. */
    fun uploadAll(): List<SmsEvent> {
        val sent = mutableListOf<SmsEvent>()
        for (event in outbox.pending()) {
            try {
                api.smsEvent(signer, event)
            } catch (e: IOException) {
                break
            }
            outbox.markSent(event.dedupeKey)
            sent += event
        }
        return sent
    }
}
