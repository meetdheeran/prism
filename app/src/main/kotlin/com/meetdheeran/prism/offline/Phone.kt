package com.meetdheeran.prism.offline

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Bundle
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.telecom.TelecomManager
import android.telephony.SmsManager
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.content.ContextCompat
import com.meetdheeran.prism.actions.granted
import com.meetdheeran.prism.actions.launch
import com.meetdheeran.prism.agent.AgentAccessibilityService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/*
 * The phone side of the offline commands: the address book, placing and controlling a call, and
 * sending an SMS. None of it touches the network; a call or a text only needs mobile signal.
 *
 * Every function reports what really happened. Without its permission each one falls back to
 * opening the system app pre-filled (the pre-3.1 behaviour) and says so.
 */

internal object Net {
    /** True when a network with working internet is up. Offline commands never need it; the model does. */
    fun isOnline(ctx: Context): Boolean = runCatching {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return false) ?: return false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }.getOrDefault(true)
}

internal data class Person(val name: String, val number: String)

internal sealed interface Lookup {
    /** [sure] is false when the name only nearly matched; the caller must show it before acting. */
    data class Found(val person: Person, val sure: Boolean = true) : Lookup
    /** Several different people fit; [names] is what to read back. */
    data class Ambiguous(val names: List<String>) : Lookup
    data object None : Lookup
    data object NoPermission : Lookup
}

internal object PhoneBook {
    private val DIALABLE = Regex("^\\+?[0-9*#]{3,}$")

    private class Entry(val id: Long, val name: String, val starred: Boolean) {
        /** number to (isDefault, isMobile). */
        val numbers = LinkedHashMap<String, Pair<Boolean, Boolean>>()
        fun bestNumber(): String =
            numbers.entries.firstOrNull { it.value.first }?.key
                ?: numbers.entries.firstOrNull { it.value.second }?.key
                ?: numbers.keys.first()
    }

    /**
     * @param nicknames the user's own names for people (see [Nicknames]); tried before the address book.
     * @param allowNumber false when only a real contact will do (saving a nickname).
     */
    fun find(ctx: Context, said: String, nicknames: String = "", allowNumber: Boolean = true): Lookup {
        val digits = said.replace(Regex("[\\s\\-()]"), "")
        if (allowNumber && DIALABLE.matches(digits)) return Lookup.Found(Person(digits, digits))
        if (!ctx.granted(Manifest.permission.READ_CONTACTS)) return Lookup.NoPermission
        val spoken = Nicknames.resolve(nicknames, said) ?: said

        val entries = LinkedHashMap<Long, Entry>()
        runCatching {
            ctx.contentResolver.query(
                Phone.CONTENT_URI,
                arrayOf(Phone.CONTACT_ID, Phone.DISPLAY_NAME, Phone.NUMBER, Phone.TYPE, Phone.IS_SUPER_PRIMARY, Phone.STARRED),
                null, null, null,
            )?.use { c ->
                while (c.moveToNext()) {
                    val name = c.getString(1)?.takeIf { it.isNotBlank() } ?: continue
                    val number = c.getString(2)?.takeIf { it.isNotBlank() } ?: continue
                    val e = entries.getOrPut(c.getLong(0)) { Entry(c.getLong(0), name, c.getInt(5) != 0) }
                    e.numbers.putIfAbsent(number, (c.getInt(4) != 0) to (c.getInt(3) == Phone.TYPE_MOBILE))
                }
            }
        }
        val all = entries.values.toList()
        var hits = ContactMatcher.best(spoken, all.map { it.name }).map { all[it] }
        if (hits.isEmpty()) return Lookup.None

        // The same person saved twice (SIM + Google) is one person, not a tie.
        hits = hits.distinctBy { digitsOf(it.bestNumber()) }
        if (hits.size > 1) hits.filter { it.starred }.takeIf { it.size == 1 }?.let { hits = it }
        if (hits.size == 1) return hits[0].let {
            // A family word that found "Appa" for "dad" is a deliberate match, not a near-spelling.
            val direct = ContactMatcher.score(spoken, it.name)
            Lookup.Found(Person(it.name, it.bestNumber()), sure = direct == 0 || direct >= ContactMatcher.SURE)
        }

        val sameName = hits.map { it.name }.distinct().size < hits.size
        return Lookup.Ambiguous(hits.take(4).map { if (sameName) "${it.name} (${it.bestNumber()})" else it.name })
    }

    private fun digitsOf(n: String) = n.filter { it.isDigit() }.takeLast(10)
}

internal object PhoneCalls {
    /** Places the call. Null on success, otherwise why not (already user-facing). */
    fun place(ctx: Context, number: String, speaker: Boolean): String? {
        if (!ctx.granted(Manifest.permission.CALL_PHONE)) return "no_permission"
        val telecom = ctx.getSystemService(TelecomManager::class.java) ?: return "This phone has no calling service."
        return try {
            telecom.placeCall(
                Uri.fromParts("tel", number, null),
                Bundle().apply { putBoolean(TelecomManager.EXTRA_START_CALL_WITH_SPEAKERPHONE, speaker) },
            )
            null
        } catch (e: SecurityException) {
            "no_permission"
        } catch (e: Exception) {
            "Android wouldn't start the call: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    /** The old behaviour: the dialer with the number typed in, one tap from calling. */
    fun openDialer(ctx: Context, number: String): String? =
        ctx.launch(Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", number, null)))

    fun inCall(ctx: Context): Boolean {
        val mode = ctx.getSystemService(AudioManager::class.java).mode
        if (mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION) return true
        if (!ctx.granted(Manifest.permission.READ_PHONE_STATE)) return false
        return runCatching { ctx.getSystemService(TelecomManager::class.java).isInCall }.getOrDefault(false)
    }

    /** True/false = done or not; null = Prism lacks the Phone permission. */
    @Suppress("DEPRECATION") // endCall/acceptRingingCall are the only way for an app that is not the dialer.
    fun hangUp(ctx: Context): Boolean? {
        if (!ctx.granted(Manifest.permission.ANSWER_PHONE_CALLS)) return null
        return runCatching { ctx.getSystemService(TelecomManager::class.java).endCall() }.getOrDefault(false)
    }

    @Suppress("DEPRECATION")
    fun answer(ctx: Context): Boolean? {
        if (!ctx.granted(Manifest.permission.ANSWER_PHONE_CALLS)) return null
        val ringing = ctx.getSystemService(AudioManager::class.java).mode == AudioManager.MODE_RINGTONE
        if (!ringing) return false
        return runCatching { ctx.getSystemService(TelecomManager::class.java).acceptRingingCall(); true }.getOrDefault(false)
    }

    enum class SpeakerResult { DONE, ALREADY, NO_CALL, NEEDS_ACCESSIBILITY }

    /**
     * Switches the call between the loudspeaker and the earpiece.
     *
     * WHY two routes: only the dialer may route a phone call's audio. So the reliable way for
     * another app is to press the dialer's own Speaker button through the accessibility switch.
     * Asking the audio system directly is tried too; some phones honour it, and
     * [AudioManager.isSpeakerphoneOn] tells us whether it took, so we never claim it blindly.
     */
    suspend fun setSpeaker(ctx: Context, on: Boolean): SpeakerResult {
        // "Call dad" then "put it on speaker": give the call a few seconds to start.
        val started = withTimeoutOrNull(6_000) { while (!inCall(ctx)) delay(250); true } ?: false
        if (!started) return SpeakerResult.NO_CALL
        val am = ctx.getSystemService(AudioManager::class.java)
        if (am.isSpeakerphoneOn == on) return SpeakerResult.ALREADY

        if (pressSpeakerButton(ctx)) {
            delay(500)
            return SpeakerResult.DONE
        }
        if (routeDirectly(am, on)) return SpeakerResult.DONE
        // The in-call screen may be behind another app: bring it forward and press again.
        if (AgentAccessibilityService.instance != null && ctx.granted(Manifest.permission.READ_PHONE_STATE)) {
            runCatching { ctx.getSystemService(TelecomManager::class.java).showInCallScreen(false) }
            delay(900)
            if (pressSpeakerButton(ctx)) {
                delay(500)
                return SpeakerResult.DONE
            }
        }
        return SpeakerResult.NEEDS_ACCESSIBILITY
    }

    private suspend fun routeDirectly(am: AudioManager, on: Boolean): Boolean {
        runCatching {
            if (on) {
                am.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }?.let { am.setCommunicationDevice(it) }
            } else am.clearCommunicationDevice()
            @Suppress("DEPRECATION")
            am.isSpeakerphoneOn = on
        }
        delay(450)
        val took = am.isSpeakerphoneOn == on
        // A request the system ignored must not linger and hijack audio after the call.
        if (!took && on) runCatching { am.clearCommunicationDevice() }
        return took
    }

    private val SPEAKER_LABEL = Regex("speaker", RegexOption.IGNORE_CASE)

    /** Finds the dialer's Speaker button on screen and clicks it. False when there is none to press. */
    private fun pressSpeakerButton(ctx: Context): Boolean {
        val service = AgentAccessibilityService.instance ?: return false
        val roots = runCatching { service.windows.mapNotNull { it.root } }.getOrDefault(emptyList()) + listOfNotNull(service.activeRoot())
        for (root in roots) {
            if (root.packageName == ctx.packageName) continue
            val button = findSpeaker(root, 0) ?: continue
            var target: AccessibilityNodeInfo? = button
            while (target != null && !target.isClickable) target = target.parent
            if (target?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) return true
        }
        return false
    }

    /** Bluetooth or wired headphones are connected; Android then sends call audio there by itself. */
    fun headsetConnected(ctx: Context): Boolean = runCatching {
        ctx.getSystemService(AudioManager::class.java).getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
            it.type in setOf(
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET,
                AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_USB_HEADSET,
            )
        }
    }.getOrDefault(false)

    private fun findSpeaker(node: AccessibilityNodeInfo, depth: Int): AccessibilityNodeInfo? {
        if (depth > 40) return null
        val label = listOfNotNull(node.text, node.contentDescription).joinToString(" ")
        if (label.length <= 40 && SPEAKER_LABEL.containsMatchIn(label) && node.isVisibleToUser) return node
        for (i in 0 until node.childCount) {
            val hit = node.getChild(i)?.let { findSpeaker(it, depth + 1) }
            if (hit != null) return hit
        }
        return null
    }
}

internal object Sms {
    /** The messaging app with the text typed in, for the user to send. */
    fun openDraft(ctx: Context, number: String, body: String): String? =
        ctx.launch(Intent(Intent.ACTION_SENDTO, Uri.fromParts("smsto", number, null)).putExtra("sms_body", body))

    /** [noSignal] = worth retrying later (see [Outbox]); [error] is user-facing, null when sent. */
    class Result(val error: String?, val noSignal: Boolean = false, val noPermission: Boolean = false) {
        val sent get() = error == null
    }

    /** Sends the text and waits for the radio's verdict, so "Sent" is only said when it was. */
    suspend fun send(ctx: Context, number: String, body: String): Result {
        val noPermission = Result("I need the SMS permission to send texts. Turn it on in Prism > Permissions.", noPermission = true)
        if (!ctx.granted(Manifest.permission.SEND_SMS)) return noPermission
        val sms = ctx.getSystemService(SmsManager::class.java) ?: return Result("This phone can't send texts.")
        val parts = sms.divideMessage(body)
        val action = "${ctx.packageName}.SMS_SENT.${System.nanoTime()}"
        val verdict = CompletableDeferred<Int>()
        var pending = parts.size
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, i: Intent?) {
                if (resultCode != Activity.RESULT_OK) verdict.complete(resultCode)
                else if (--pending <= 0) verdict.complete(Activity.RESULT_OK)
            }
        }
        ContextCompat.registerReceiver(ctx, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
        return try {
            val sent = ArrayList<PendingIntent>(parts.size)
            repeat(parts.size) { n ->
                sent += PendingIntent.getBroadcast(ctx, n, Intent(action).setPackage(ctx.packageName), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT)
            }
            sms.sendMultipartTextMessage(number, null, parts, sent, null)
            when (withTimeoutOrNull(25_000) { verdict.await() }) {
                Activity.RESULT_OK -> Result(null)
                null -> Result("The text is still trying to send; check your messages app.")
                SmsManager.RESULT_ERROR_NO_SERVICE, SmsManager.RESULT_ERROR_RADIO_OFF -> Result("No mobile signal, so the text wasn't sent.", noSignal = true)
                else -> Result("The network refused the text, so it wasn't sent.")
            }
        } catch (e: SecurityException) {
            noPermission
        } catch (e: Exception) {
            Result("Couldn't send the text: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            runCatching { ctx.unregisterReceiver(receiver) }
        }
    }
}
