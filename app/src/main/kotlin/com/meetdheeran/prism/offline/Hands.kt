package com.meetdheeran.prism.offline

import android.Manifest
import android.app.KeyguardManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import com.meetdheeran.prism.actions.granted
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.net.Uri
import android.os.PowerManager
import android.telephony.PhoneNumberUtils
import android.telephony.TelephonyManager
import android.view.accessibility.AccessibilityNodeInfo
import com.meetdheeran.prism.agent.AgentAccessibilityService
import com.meetdheeran.prism.core.AppGraph
import com.meetdheeran.prism.core.SecureStore
import com.meetdheeran.prism.shizuku.ShizukuBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.util.Locale

/*
 * Things Prism does with "hands": waking and unlocking the phone, pressing WhatsApp's Send
 * button, and keeping a text until there is signal. All of it is opt-in and none of it needs
 * the network. NOT yet verified on the OnePlus 7: lock screens and WhatsApp differ per build.
 */

/** Every accessibility window's root, front-most first, minus Prism's own. */
private fun AgentAccessibilityService.roots(): List<AccessibilityNodeInfo> =
    (runCatching { windows.mapNotNull { it.root } }.getOrDefault(emptyList()) + listOfNotNull(activeRoot()))
        .filter { it.packageName != packageName }

private fun AccessibilityNodeInfo.walk(depth: Int = 0, visit: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
    if (depth > 50) return null
    if (visit(this)) return this
    for (i in 0 until childCount) getChild(i)?.walk(depth + 1, visit)?.let { return it }
    return null
}

private suspend fun AgentAccessibilityService.press(node: AccessibilityNodeInfo): Boolean {
    var target: AccessibilityNodeInfo? = node
    while (target != null && !target.isClickable) target = target.parent
    if (target?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) return true
    val r = Rect().also { node.getBoundsInScreen(it) }
    return !r.isEmpty && tapAt(r.exactCenterX(), r.exactCenterY())
}

internal object Unlocker {
    enum class State {
        /** The phone was already awake and unlocked. */
        READY,
        /** Prism woke/unlocked it; call [relock] when the job is done. */
        UNLOCKED_BY_US,
        /** Locked, and Prism may not or could not open it. */
        LOCKED,
    }

    private val PIN = Regex("^\\d{4,16}$")

    fun validPin(pin: String) = PIN.matches(pin)

    /**
     * Makes the phone usable for an on-screen task. With [allowed] off it only reports.
     *
     * WHY a stored PIN: Android has no API for an app to unlock a secured phone, so Prism types
     * the PIN like a finger would: through Shizuku's `input` when it runs, else by pressing the
     * lock screen's own keys with the accessibility switch. PIN locks only (no pattern).
     */
    suspend fun ensure(ctx: Context, allowed: Boolean): State {
        val km = ctx.getSystemService(KeyguardManager::class.java)
        val pm = ctx.getSystemService(PowerManager::class.java)
        if (!km.isKeyguardLocked && pm.isInteractive) return State.READY
        if (!allowed) return State.LOCKED

        val shizuku = ShizukuBridge.isReady()
        val service = AgentAccessibilityService.instance
        if (!shizuku && service == null) return State.LOCKED

        if (!pm.isInteractive) {
            if (shizuku) ShizukuBridge.exec("input keyevent 224") else wake(ctx, pm)
            delay(500)
        }
        if (!km.isKeyguardLocked) return State.UNLOCKED_BY_US

        // Slide the lock screen away. With Smart Lock holding the phone open this is all it takes.
        if (shizuku) ShizukuBridge.exec("wm dismiss-keyguard") else swipeUp(ctx, service!!)
        delay(800)
        if (km.isKeyguardLocked) {
            val pin = SecureStore.get(ctx, SecureStore.KEY_UNLOCK_PIN)?.takeIf { validPin(it) } ?: return State.LOCKED
            if (shizuku) {
                ShizukuBridge.exec("input text $pin")
                ShizukuBridge.exec("input keyevent 66")
            } else if (!typePin(service!!, pin)) return State.LOCKED
        }
        repeat(16) {
            if (!km.isKeyguardLocked) return State.UNLOCKED_BY_US
            delay(250)
        }
        return State.LOCKED
    }

    /** Puts the phone back the way it was found. */
    suspend fun relock() {
        val service = AgentAccessibilityService.instance
        if (service?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN) == true) return
        if (ShizukuBridge.isReady()) ShizukuBridge.exec("input keyevent 223")
    }

    @Suppress("DEPRECATION") // The only way to turn the screen on from the background without a window.
    private fun wake(ctx: Context, pm: PowerManager) {
        runCatching {
            pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP, "${ctx.packageName}:unlock").acquire(4_000)
        }
    }

    private suspend fun swipeUp(ctx: Context, service: AgentAccessibilityService) {
        val dm = ctx.resources.displayMetrics
        service.swipe(dm.widthPixels / 2f, dm.heightPixels * 0.88f, dm.widthPixels / 2f, dm.heightPixels * 0.25f, 220)
    }

    private suspend fun typePin(service: AgentAccessibilityService, pin: String): Boolean {
        for (digit in pin) {
            val d = digit.toString()
            val key = service.roots().firstNotNullOfOrNull { root ->
                root.walk { n ->
                    n.isVisibleToUser && (n.text?.toString() == d || n.viewIdResourceName?.endsWith("/key$d") == true || n.contentDescription?.toString() == d)
                }
            } ?: return false
            if (!service.press(key)) return false
            delay(120)
        }
        // Many lock screens open on the last digit; the rest want Enter.
        delay(350)
        service.roots().firstNotNullOfOrNull { root ->
            root.walk { n ->
                n.isVisibleToUser && (n.viewIdResourceName?.endsWith("/key_enter") == true ||
                    n.contentDescription?.toString()?.lowercase(Locale.ROOT) in setOf("enter", "ok", "confirm", "done"))
            }
        }?.let { service.press(it) }
        return true
    }
}

/**
 * "Connect to my headphones". Android does not let an ordinary app connect a Bluetooth device,
 * so Prism switches Bluetooth on (most headphones then connect by themselves) and, if they do
 * not, opens the Bluetooth page and taps the device in the paired list.
 */
internal object BluetoothLink {
    sealed interface Result {
        data class Done(val message: String) : Result
        data class Failed(val message: String) : Result
        /** Several paired devices fit; ask which. */
        data class Choose(val names: List<String>) : Result
    }

    private val GENERIC = Regex("^(?:(?:head|ear)\\s?(?:phones?|buds?|set)|buds|airpods|speakers?|audio|device|it)?$", RegexOption.IGNORE_CASE)

    @Suppress("DEPRECATION", "MissingPermission")
    suspend fun connect(ctx: Context, spoken: String, mayUnlock: Boolean): Result {
        if (!ctx.granted(Manifest.permission.BLUETOOTH_CONNECT)) {
            return Result.Failed("I need the Bluetooth permission for that. Turn it on in Prism > Permissions.")
        }
        val adapter = BluetoothAdapter.getDefaultAdapter() ?: return Result.Failed("This phone has no Bluetooth.")
        if (!adapter.isEnabled) {
            val on = runCatching { adapter.enable() }.getOrDefault(false) ||
                (ShizukuBridge.isReady() && ShizukuBridge.exec("svc bluetooth enable").isSuccess)
            if (!on) return Result.Failed("I couldn't switch Bluetooth on. Turn it on once and ask again.")
            repeat(20) { if (!adapter.isEnabled) delay(250) }
        }
        val paired = runCatching { adapter.bondedDevices.orEmpty().toList() }.getOrDefault(emptyList())
        if (paired.isEmpty()) return Result.Failed("Bluetooth is on, but no device is paired with this phone yet. Pair it once in Settings.")

        fun label(d: BluetoothDevice) = runCatching { d.alias ?: d.name }.getOrNull().orEmpty()
        val wanted: List<BluetoothDevice> = if (GENERIC.matches(spoken.trim())) {
            // "my headphones": the paired audio devices; with only one there is nothing to ask.
            paired.filter { it.bluetoothClass?.majorDeviceClass == BluetoothClass.Device.Major.AUDIO_VIDEO }.ifEmpty { paired }
        } else {
            val names = paired.map { label(it) }
            ContactMatcher.best(spoken, names).map { paired[it] }
        }
        if (wanted.isEmpty()) return Result.Failed("No paired device is called \"$spoken\". I know ${paired.map { label(it) }.filter { it.isNotBlank() }.joinToString(", ")}.")

        // Give a device that was just switched on a moment to connect by itself.
        repeat(12) {
            if (PhoneCalls.headsetConnected(ctx)) return Result.Done("Bluetooth is on and your audio device is connected.")
            delay(500)
        }
        if (wanted.size > 1) return Result.Choose(wanted.map { label(it) }.filter { it.isNotBlank() }.take(5))
        val name = label(wanted[0])

        val service = AgentAccessibilityService.instance
            ?: return Result.Failed("Bluetooth is on, but $name didn't connect by itself. To tap it for you I need Prism turned on in Settings > Accessibility.")
        val state = Unlocker.ensure(ctx, mayUnlock)
        if (state == Unlocker.State.LOCKED) return Result.Failed("Bluetooth is on, but $name didn't connect by itself and the phone is locked, so I can't tap it.")
        try {
            runCatching { service.startActivity(Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)) }
                .onFailure { return Result.Failed("I couldn't open the Bluetooth page.") }
            var row: AccessibilityNodeInfo? = null
            for (attempt in 0 until 24) {
                delay(250)
                row = service.roots().firstNotNullOfOrNull { root -> root.walk { n -> n.isVisibleToUser && n.text?.toString().equals(name, ignoreCase = true) } }
                if (row != null) break
            }
            if (row == null || !service.press(row)) {
                return Result.Failed("I opened the Bluetooth page but couldn't find $name in the list. Make sure it is switched on.")
            }
            repeat(20) {
                if (PhoneCalls.headsetConnected(ctx)) { service.home(); return Result.Done("Connected to $name.") }
                delay(500)
            }
            service.home()
            return Result.Failed("I tapped $name but it hasn't connected. Is it switched on and nearby?")
        } finally {
            if (state == Unlocker.State.UNLOCKED_BY_US) { delay(400); Unlocker.relock() }
        }
    }
}

internal object WhatsApp {
    private val PACKAGES = listOf("com.whatsapp", "com.whatsapp.w4b")

    fun installed(ctx: Context): String? =
        PACKAGES.firstOrNull { pkg -> runCatching { ctx.packageManager.getPackageInfo(pkg, 0); true }.getOrDefault(false) }

    /** WhatsApp addresses people by full international number, digits only. */
    fun international(ctx: Context, number: String): String? {
        val trimmed = number.trim()
        if (trimmed.startsWith("+")) return trimmed.filter { it.isDigit() }.takeIf { it.length >= 8 }
        if (trimmed.startsWith("00")) return trimmed.filter { it.isDigit() }.drop(2).takeIf { it.length >= 8 }
        val tm = ctx.getSystemService(TelephonyManager::class.java)
        val iso = listOf(tm?.simCountryIso, tm?.networkCountryIso, Locale.getDefault().country).firstOrNull { !it.isNullOrBlank() } ?: return null
        return PhoneNumberUtils.formatNumberToE164(trimmed, iso.uppercase(Locale.ROOT))?.filter { it.isDigit() }
    }

    /**
     * Opens the chat with the message typed in and, when [press], taps Send. WhatsApp has no way
     * for another app to send quietly, so this is done on screen (which is why the phone must be
     * unlocked); once sent, WhatsApp itself holds the message until it is back online.
     * Null on success, otherwise a user-facing reason.
     */
    suspend fun send(ctx: Context, number: String, body: String, mayUnlock: Boolean, press: Boolean = true): String? {
        val pkg = installed(ctx) ?: return "WhatsApp isn't installed on this phone."
        val service = AgentAccessibilityService.instance
        if (press && service == null) {
            return "To send on WhatsApp I have to press its Send button for you. Turn on Prism in Settings > Accessibility, or say \"by SMS\"."
        }
        val phone = international(ctx, number)
            ?: return "I couldn't work out the country code for that number. Save it in your contacts with the code in front, like +91."
        val state = Unlocker.ensure(ctx, mayUnlock)
        if (state == Unlocker.State.LOCKED) {
            return "Your phone is locked and WhatsApp only works unlocked. Turn on \"Unlock by itself\" in Prism's settings, or say \"by SMS\"."
        }
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://api.whatsapp.com/send?phone=$phone&text=${Uri.encode(body)}"))
                .setPackage(pkg)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            runCatching { (service ?: ctx).startActivity(intent) }.onFailure { return "I couldn't open WhatsApp: ${it.message ?: "blocked by Android"}" }
            if (!press || service == null) return null

            var sendButton: AccessibilityNodeInfo? = null
            for (attempt in 0 until 48) {
                delay(250)
                val roots = service.roots().filter { it.packageName == pkg }
                sendButton = roots.firstNotNullOfOrNull { root ->
                    root.findAccessibilityNodeInfosByViewId("$pkg:id/send").firstOrNull { it.isVisibleToUser }
                        ?: root.walk { n -> n.isVisibleToUser && n.isClickable && n.contentDescription?.toString().equals("Send", ignoreCase = true) }
                }
                if (sendButton != null) break
                val refused = roots.any { root -> root.walk { n -> n.text?.toString()?.contains("on WhatsApp", ignoreCase = true) == true && n.text.toString().contains("n't") } != null }
                if (refused) {
                    service.back()
                    return "That number isn't on WhatsApp."
                }
            }
            val button = sendButton ?: run {
                service.home()
                return "WhatsApp opened but I couldn't find its Send button, so nothing was sent."
            }
            if (!service.press(button)) return "I couldn't press Send in WhatsApp, so nothing was sent."
            delay(900)
            service.home()
            return null
        } finally {
            if (state == Unlocker.State.UNLOCKED_BY_US && press) {
                delay(400)
                Unlocker.relock()
            }
        }
    }
}

/**
 * Texts that could not go out because there was no mobile signal. They are retried every minute
 * while Prism is alive (and when it next starts) for a day, then dropped with a notification.
 */
internal object Outbox {
    private const val FILE = "sms_outbox.json"
    private const val KEEP_MS = 24 * 60 * 60 * 1000L
    private const val CHANNEL = "outbox"
    private val lock = Mutex()
    private val json = Json { ignoreUnknownKeys = true }
    private var loop: Job? = null

    private class Item(val number: String, val name: String, val body: String, val at: Long)

    suspend fun add(graph: AppGraph, number: String, name: String, body: String) {
        lock.withLock { write(graph.app, read(graph.app) + Item(number, name, body, System.currentTimeMillis())) }
        resume(graph)
    }

    /** Starts the retry loop if anything is waiting. Safe to call often (app start, after [add]). */
    fun resume(graph: AppGraph) {
        synchronized(this) {
            if (loop?.isActive == true) return
            loop = graph.scope.launch(Dispatchers.IO) {
                while (flush(graph.app) > 0) delay(60_000)
            }
        }
    }

    /** Tries everything once; returns how many are still waiting. */
    private suspend fun flush(ctx: Context): Int = lock.withLock {
        val left = ArrayList<Item>()
        for (item in read(ctx)) {
            if (System.currentTimeMillis() - item.at > KEEP_MS) {
                notify(ctx, "Text to ${item.name} was not sent", "No signal for a day: \"${item.body}\"")
                continue
            }
            val result = Sms.send(ctx, item.number, item.body)
            when {
                result.sent -> notify(ctx, "Text sent to ${item.name}", item.body)
                result.noSignal -> left += item
                else -> notify(ctx, "Text to ${item.name} was not sent", result.error ?: "")
            }
        }
        write(ctx, left)
        left.size
    }

    private fun read(ctx: Context): List<Item> = runCatching {
        json.parseToJsonElement(File(ctx.filesDir, FILE).readText()).jsonArray.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            Item(
                o["number"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null,
                o["name"]?.jsonPrimitive?.contentOrNull ?: "",
                o["body"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null,
                o["at"]?.jsonPrimitive?.longOrNull ?: 0L,
            )
        }
    }.getOrDefault(emptyList())

    private fun write(ctx: Context, items: List<Item>) {
        val file = File(ctx.filesDir, FILE)
        if (items.isEmpty()) { file.delete(); return }
        file.writeText(buildJsonArray {
            items.forEach { add(buildJsonObject { put("number", it.number); put("name", it.name); put("body", it.body); put("at", it.at) }) }
        }.toString())
    }

    private fun notify(ctx: Context, title: String, text: String) {
        runCatching {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Texts sent later", NotificationManager.IMPORTANCE_DEFAULT))
            nm.notify(
                (System.nanoTime() and 0xFFFFFF).toInt(),
                Notification.Builder(ctx, CHANNEL).setSmallIcon(android.R.drawable.stat_notify_chat).setContentTitle(title).setContentText(text).setAutoCancel(true).build(),
            )
        }
    }
}
