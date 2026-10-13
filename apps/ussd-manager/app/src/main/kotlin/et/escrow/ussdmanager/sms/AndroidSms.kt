package et.escrow.ussdmanager.sms

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import et.escrow.ussdmanager.journal.KeystoreJournalCipher
import java.io.File
import java.time.Duration
import java.time.Instant

/** The one SMS ingest per process, with its outbox in no-backup storage, encrypted under the Keystore journal key. */
object Sms {
    @Volatile private var ingest: SmsIngest? = null

    @Volatile private var outbox: SmsOutbox? = null

    @Synchronized
    fun outbox(context: Context): SmsOutbox =
        outbox ?: SmsOutbox(File(context.noBackupFilesDir, "sms-outbox.bin"), KeystoreJournalCipher).also { outbox = it }

    @Synchronized
    fun ingest(context: Context): SmsIngest = ingest ?: SmsIngest(outbox(context)).also { ingest = it }
}

/**
 * Receives SMS as they arrive. Only the system can deliver to it (BROADCAST_SMS). Multi-part messages are joined per
 * sender; the work runs off the main thread, and each delivery also re-scans the inbox for anything missed earlier.
 */
class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val messages =
            Telephony.Sms.Intents
                .getMessagesFromIntent(intent)
                ?.filterNotNull()
                .orEmpty()
        if (messages.isEmpty()) return
        val appContext = context.applicationContext
        val pending = goAsync()
        Thread {
            try {
                val ingest = Sms.ingest(appContext)
                for ((sender, parts) in messages.groupBy { it.originatingAddress.orEmpty() }) {
                    val body = parts.joinToString("") { it.messageBody.orEmpty() }
                    ingest.accept(sender, body, Instant.ofEpochMilli(parts.first().timestampMillis), SmsSource.BROADCAST)
                }
                InboxScanner(appContext, ingest).rescan()
            } finally {
                pending.finish()
            }
        }.start()
    }
}

/**
 * Re-reads the inbox for Telebirr SMS from the last [window], so a broadcast missed while the phone was busy or the app
 * was being updated still gets ingested. Deduplication makes repeated scans harmless.
 */
class InboxScanner(
    private val context: Context,
    private val ingest: SmsIngest,
    private val window: Duration = Duration.ofDays(3),
) {
    fun rescan(now: Instant = Instant.now()): Int {
        var stored = 0
        val since = now.minus(window).toEpochMilli().toString()
        context.contentResolver
            .query(
                Telephony.Sms.Inbox.CONTENT_URI,
                arrayOf(Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE),
                "${Telephony.Sms.ADDRESS} = ? AND ${Telephony.Sms.DATE} >= ?",
                arrayOf(TelebirrSmsParser.SENDER, since),
                "${Telephony.Sms.DATE} ASC",
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val result =
                        ingest.accept(
                            cursor.getString(0).orEmpty(),
                            cursor.getString(1).orEmpty(),
                            Instant.ofEpochMilli(cursor.getLong(2)),
                            SmsSource.RESCAN,
                        )
                    if (result is IngestResult.Stored) stored++
                }
            }
        return stored
    }
}
