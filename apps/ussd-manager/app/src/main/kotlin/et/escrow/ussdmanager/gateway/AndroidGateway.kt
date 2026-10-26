package et.escrow.ussdmanager.gateway

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.ServiceCompat
import et.escrow.ussdmanager.BuildConfig
import et.escrow.ussdmanager.api.ApiConfig
import et.escrow.ussdmanager.api.DeviceApi
import et.escrow.ussdmanager.api.RequestSigner
import et.escrow.ussdmanager.api.Ticket
import et.escrow.ussdmanager.command.CommandProcessor
import et.escrow.ussdmanager.command.CommandVerifier
import et.escrow.ussdmanager.command.TicketManager
import et.escrow.ussdmanager.device.AndroidKeystore
import et.escrow.ussdmanager.device.DeviceState
import et.escrow.ussdmanager.device.Enroller
import et.escrow.ussdmanager.integrity.AndroidIntegrity
import et.escrow.ussdmanager.integrity.GateDecision
import et.escrow.ussdmanager.journal.Journal
import et.escrow.ussdmanager.journal.KeystoreJournalCipher
import et.escrow.ussdmanager.sms.Sms
import et.escrow.ussdmanager.sms.SmsUploader
import et.escrow.ussdmanager.ussd.AccessibilityUssdDriver
import et.escrow.ussdmanager.ussd.Ussd
import et.escrow.ussdmanager.ussd.UssdBalanceChecker
import et.escrow.ussdmanager.ussd.otherAccessibilityServices
import java.io.File
import java.io.IOException
import java.time.Instant
import kotlin.concurrent.thread

/** The one gateway per process: what the screens show, and how the service builds its loop. */
object Gateway {
    /** What the gateway is doing, in a line the main screen shows. */
    @Volatile var status: String = "Not running"
        internal set

    @Volatile var lastContactAt: Instant? = null
        internal set

    /** The ticket enrolment returned, handed to the first loop so it need not re-attest at once. */
    @Volatile internal var enrolmentTicket: Ticket? = null

    fun state(context: Context) = DeviceState(File(context.noBackupFilesDir, "enrolment.json"))

    /** The device API from build configuration; null when this build talks to no server. */
    fun api(): DeviceApi? = ApiConfig.from(BuildConfig.DEVICE_API_BASE_URL, BuildConfig.DEVICE_API_PINS)?.let(::DeviceApi)

    fun enroller(context: Context): Enroller? = api()?.let { Enroller(it, AndroidKeystore, state(context)) }

    fun start(context: Context) {
        context.startForegroundService(Intent(context, GatewayService::class.java))
    }

    fun stop(context: Context) {
        context.stopService(Intent(context, GatewayService::class.java))
    }

    internal fun loop(context: Context): GatewayLoop? {
        val app = context.applicationContext
        val enrolled = state(app).current() ?: return null
        val api = api() ?: return null
        val key = AndroidKeystore.deviceKey() ?: return null
        val signer = RequestSigner(enrolled.deviceId, key)
        val tickets = TicketManager(api, signer, AndroidKeystore).also { manager -> enrolmentTicket?.let(manager::seed) }
        enrolmentTicket = null
        val processor =
            CommandProcessor(
                api,
                signer,
                tickets,
                CommandVerifier(CommandVerifier.commandKey(BuildConfig.COMMAND_PUBLIC_KEY), enrolled.deviceId),
                Journal(File(app.noBackupFilesDir, "command-journal.bin"), KeystoreJournalCipher),
                Ussd.executor(app),
            )
        val gate = AndroidIntegrity.gate(app)
        return GatewayLoop(
            api = api,
            signer = signer,
            tickets = tickets,
            processor = processor,
            uploader = SmsUploader(Sms.outbox(app), api, signer),
            scripts = Ussd.scripts(app),
            balances =
                UssdBalanceChecker(
                    scripts = { Ussd.scripts(app).current() },
                    driver = AccessibilityUssdDriver(app),
                    pins = Ussd.pinVault(app),
                    otherAccessibilityServices = { otherAccessibilityServices(app) },
                    sms = Sms.ingest(app),
                ),
            integrity = {
                when (val decision = gate.evaluate()) {
                    GateDecision.Allowed -> null
                    is GateDecision.Denied -> decision.failures.joinToString("; ")
                }
            },
        )
    }
}

/**
 * Keeps the gateway running while the screen is off (a foreground service, so Android does not stop it): one thread
 * ticking the [GatewayLoop]. Not exported; started only from this app's own screen. It stops for good when integrity
 * fails, and after a reboot it waits for an operator to open the app (the PIN vault needs the phone unlocked anyway).
 */
class GatewayService : Service() {
    @Volatile private var worker: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        ServiceCompat.startForeground(this, NOTIFICATION, notification(), type)
        if (worker?.isAlive != true) worker = thread(name = "escrow-gateway", isDaemon = true) { run() }
        return START_STICKY
    }

    override fun onDestroy() {
        worker?.interrupt()
        Gateway.status = "Stopped"
        super.onDestroy()
    }

    private fun run() {
        val loop = Gateway.loop(applicationContext)
        if (loop == null) {
            Gateway.status = "Not enrolled, or this build talks to no server"
            stopSelf()
            return
        }
        runCatching { loop.recover() }
        while (!Thread.currentThread().isInterrupted) {
            val tick =
                try {
                    loop.tick()
                } catch (e: IOException) {
                    Gateway.status = "Offline: ${e.message}"
                    if (!pause(BACKOFF_MS)) return
                    continue
                } catch (e: RuntimeException) {
                    Log.e(TAG, "gateway tick failed", e)
                    Gateway.status = "Error: ${e.javaClass.simpleName}"
                    if (!pause(BACKOFF_MS)) return
                    continue
                }
            when (tick) {
                is GatewayLoop.Tick.Stopped -> {
                    Gateway.status = "Stopped: integrity failed (${tick.reason})"
                    stopSelf()
                    return
                }
                GatewayLoop.Tick.NoTicket -> {
                    Gateway.status = "Waiting for a ticket (attestation refused or server unreachable)"
                    if (!pause(BACKOFF_MS)) return
                }
                is GatewayLoop.Tick.Ran -> {
                    Gateway.lastContactAt = Instant.now()
                    Gateway.status = "Running: ${tick.step}"
                }
            }
        }
    }

    private fun pause(millis: Long): Boolean =
        try {
            Thread.sleep(millis)
            true
        } catch (e: InterruptedException) {
            false
        }

    private fun notification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Payment gateway", NotificationManager.IMPORTANCE_LOW))
        return Notification
            .Builder(this, CHANNEL)
            .setContentTitle("Escrow payment phone")
            .setContentText("Connected to the escrow backend")
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setOngoing(true)
            .build()
    }

    private companion object {
        const val TAG = "EscrowGateway"
        const val CHANNEL = "gateway"
        const val NOTIFICATION = 1
        const val BACKOFF_MS = 30_000L
    }
}
