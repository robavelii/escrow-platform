package et.escrow.ussdmanager.ussd

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.telecom.TelecomManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.content.ContextCompat
import et.escrow.ussdmanager.BuildConfig
import et.escrow.ussdmanager.command.CommandVerifier
import et.escrow.ussdmanager.sms.Sms
import java.io.File
import java.time.Duration

/**
 * Lets the app read and answer the USSD dialog of the system phone app (`com.android.phone`), and nothing else: the
 * service is limited to that package, and only the system can bind it (BIND_ACCESSIBILITY_SERVICE, not exported).
 *
 * Accessibility events are deliberately ignored: they can carry the text typed into the dialog, which includes the
 * PIN. The driver reads the dialog's window on demand instead, and never reads the input field's text.
 */
class UssdAccessibilityService : AccessibilityService() {
    override fun onServiceConnected() {
        current = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        current = null
        return super.onUnbind(intent)
    }

    companion object {
        @Volatile
        var current: UssdAccessibilityService? = null
            private set
    }
}

/** [UssdDriver] over [UssdAccessibilityService]: dials through Telecom, then reads and fills the phone app's dialog. */
class AccessibilityUssdDriver(
    private val context: Context,
    private val pollEvery: Duration = Duration.ofMillis(300),
) : UssdDriver {
    private fun service() = UssdAccessibilityService.current ?: throw IllegalStateException("the USSD accessibility service is off")

    override fun dial(code: String) {
        service()
        check(ContextCompat.checkSelfPermission(context, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED) {
            "CALL_PHONE is not granted"
        }
        // The phone's default calling SIM must be the Telebirr SIM: if Android asks which SIM to use, no USSD screen
        // appears, the step times out and the session is cancelled before anything was answered.
        context.getSystemService(TelecomManager::class.java).placeCall(Uri.fromParts("tel", code, null), Bundle())
    }

    override fun awaitScreen(
        previous: UssdScreen?,
        timeout: Duration,
    ): UssdScreen? {
        val deadline = System.nanoTime() + timeout.toNanos()
        while (System.nanoTime() < deadline) {
            val screen = dialog()?.let(::read)
            if (screen != null && (previous == null || screen.message != previous.message)) return screen
            Thread.sleep(pollEvery.toMillis())
        }
        return null
    }

    override fun reply(text: CharSequence) {
        val root = dialog() ?: throw IllegalStateException("no USSD dialog")
        val input = find(root) { it.className == EDIT_TEXT } ?: throw IllegalStateException("the dialog takes no input")
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        try {
            check(input.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) { "could not type into the dialog" }
        } finally {
            args.clear()
        }
        click(root)
    }

    override fun press(button: String) {
        val root = dialog() ?: throw IllegalStateException("no USSD dialog")
        val node = buttons(root).firstOrNull { it.text?.toString().equals(button, ignoreCase = true) } ?: return click(root)
        check(node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) { "could not press $button" }
    }

    override fun cancel() {
        val root = dialog()
        val cancel = root?.let { r -> buttons(r).firstOrNull { it.text?.toString().equals("Cancel", ignoreCase = true) } }
        when {
            cancel != null -> cancel.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            root != null && buttons(root).isNotEmpty() -> click(root)
            else -> service().performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
        }
    }

    /** The phone app's USSD dialog, if it is the active window. */
    private fun dialog(): AccessibilityNodeInfo? = service().rootInActiveWindow?.takeIf { it.packageName == PHONE_APP }

    /** Null while the dialog has no buttons yet ("USSD code running…"). The input's text is never read. */
    private fun read(root: AccessibilityNodeInfo): UssdScreen? {
        val message = find(root) { it.viewIdResourceName?.endsWith(":id/message") == true }?.text?.toString() ?: return null
        val labels = buttons(root).mapNotNull { it.text?.toString() }
        if (labels.isEmpty()) return null
        return UssdScreen(message, acceptsInput = find(root) { it.className == EDIT_TEXT } != null, buttons = labels)
    }

    /** Presses the dialog's positive button (Send or OK). */
    private fun click(root: AccessibilityNodeInfo) {
        val all = buttons(root)
        val node =
            all.firstOrNull { it.viewIdResourceName?.endsWith(":id/button1") == true }
                ?: all.firstOrNull { it.text?.toString()?.uppercase() in setOf("SEND", "OK") }
                ?: throw IllegalStateException("no button to press")
        check(node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) { "could not press ${node.text}" }
    }

    private fun buttons(root: AccessibilityNodeInfo) = all(root) { it.className == BUTTON && it.isEnabled }

    private fun find(
        root: AccessibilityNodeInfo,
        predicate: (AccessibilityNodeInfo) -> Boolean,
    ): AccessibilityNodeInfo? = all(root, predicate).firstOrNull()

    private fun all(
        root: AccessibilityNodeInfo,
        predicate: (AccessibilityNodeInfo) -> Boolean,
    ): List<AccessibilityNodeInfo> {
        val found = mutableListOf<AccessibilityNodeInfo>()
        val queue = ArrayDeque(listOf(root))
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            if (predicate(node)) found += node
            for (i in 0 until node.childCount) node.getChild(i)?.let(queue::addLast)
        }
        return found
    }

    private companion object {
        const val PHONE_APP = "com.android.phone"
        const val EDIT_TEXT = "android.widget.EditText"
        const val BUTTON = "android.widget.Button"
    }
}

/** Accessibility services enabled on the phone other than ours. Any one of them could read the PIN as it is typed. */
fun otherAccessibilityServices(context: Context): List<String> {
    val ours = ComponentName(context, UssdAccessibilityService::class.java)
    return Settings.Secure
        .getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        .orEmpty()
        .split(':')
        .filter { it.isNotBlank() && ComponentName.unflattenFromString(it) != ours }
}

/** The app's USSD pieces, one per process: the PIN vault, the installed menu script and the executor. */
object Ussd {
    @Volatile private var vault: PinVault? = null

    @Volatile private var store: MenuScriptStore? = null

    @Synchronized
    fun pinVault(context: Context): PinVault =
        vault ?: PinVault(File(context.noBackupFilesDir, "pin-vault.bin"), KeystorePinCipher).also { vault = it }

    @Synchronized
    fun scripts(context: Context): MenuScriptStore =
        store
            ?: MenuScriptStore(
                File(context.noBackupFilesDir, "menu-script.json"),
                CommandVerifier.commandKey(BuildConfig.COMMAND_PUBLIC_KEY),
            ).also { store = it }

    fun executor(context: Context): UssdCommandExecutor {
        val app = context.applicationContext
        return UssdCommandExecutor(
            scripts = { scripts(app).current() },
            driver = AccessibilityUssdDriver(app),
            pins = pinVault(app),
            otherAccessibilityServices = { otherAccessibilityServices(app) },
            sms = Sms.ingest(app),
        )
    }
}
