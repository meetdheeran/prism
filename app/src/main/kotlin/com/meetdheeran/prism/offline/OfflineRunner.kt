package com.meetdheeran.prism.offline

import com.meetdheeran.prism.actions.DeviceTools
import com.meetdheeran.prism.ai.ToolContext
import com.meetdheeran.prism.core.AppGraph
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.Calendar

/**
 * Carries out an [OfflineCommand] on the phone. No model, no key, no connection.
 *
 * Calls are placed straight away when exactly one contact fits (that is the point of saying
 * "call dad"). Texts ask first unless the user switched that off, because a misheard sentence
 * sent to the wrong person cannot be taken back.
 */
class OfflineRunner(private val graph: AppGraph) {

    sealed interface Outcome {
        /**
         * [reply] is shown (and spoken when [speak]); [chip] is the one-line status under it.
         * Call controls stay silent: speaking over a call that is connecting talks into it.
         */
        data class Handled(val reply: String, val chip: String, val speak: Boolean = true) : Outcome
        /** Understood the shape but could not ground it (unknown name or app): let the model try. */
        data object Pass : Outcome
    }

    /**
     * @param canPass whether the cloud model is reachable; when it is not, an ungrounded command
     *   gets an honest "couldn't find" instead of [Outcome.Pass].
     * @param confirm shows the user what is about to be sent and returns their answer; null where
     *   there is no place to ask (the island), in which case a text is opened as a draft instead.
     */
    suspend fun run(cmd: OfflineCommand, canPass: Boolean, confirm: (suspend (String) -> Boolean)?): Outcome = when (cmd) {
        is OfflineCommand.Call -> call(cmd, canPass, confirm)
        is OfflineCommand.Speaker -> speaker(cmd.on)
        OfflineCommand.HangUp -> when (PhoneCalls.hangUp(app)) {
            true -> Outcome.Handled("Call ended.", "Call ended", speak = false)
            false -> Outcome.Handled("There's no call to end.", "No call")
            null -> Outcome.Handled("I need the Phone permission to end calls. Turn it on in Prism > Permissions.", "Needs phone permission")
        }
        OfflineCommand.Answer -> when (PhoneCalls.answer(app)) {
            true -> Outcome.Handled("Answered.", "Call answered", speak = false)
            false -> Outcome.Handled("Nothing is ringing right now.", "No incoming call")
            null -> Outcome.Handled("I need the Phone permission to answer calls. Turn it on in Prism > Permissions.", "Needs phone permission")
        }
        is OfflineCommand.Text -> text(cmd, canPass, confirm)
        is OfflineCommand.OpenApp -> {
            val best = graph.appIndex.find(cmd.name).firstOrNull()
            when {
                best == null && canPass -> Outcome.Pass
                best == null -> Outcome.Handled("I couldn't find an app called \"${cmd.name}\".", "No app found")
                else -> graph.appIndex.launch(best)?.let { Outcome.Handled(it, "Couldn't open ${best.label}") }
                    ?: Outcome.Handled("Opening ${best.label}.", "Opened ${best.label}")
            }
        }
        is OfflineCommand.Flashlight -> DeviceTools.torch.set(app, cmd.on)?.let { Outcome.Handled(it, "Flashlight failed") }
            ?: (if (cmd.on) "Flashlight on" else "Flashlight off").let { Outcome.Handled("$it.", it) }
        is OfflineCommand.Timer -> tool("set_timer", buildJsonObject { put("seconds", cmd.seconds) })
        is OfflineCommand.Alarm -> {
            val hour = if (cmd.pm == null) nextOccurrence(cmd.hour, cmd.minute) else cmd.hour
            tool("set_alarm", buildJsonObject { put("hour", hour); put("minute", cmd.minute) })
        }
        is OfflineCommand.Media -> tool("media_control", buildJsonObject { put("action", cmd.action) })
    }

    private val app get() = graph.app

    // ------------------------------------------------------------------ call

    private suspend fun call(cmd: OfflineCommand.Call, canPass: Boolean, confirm: (suspend (String) -> Boolean)?): Outcome {
        val person = when (val found = PhoneBook.find(app, cmd.who)) {
            is Lookup.Found -> {
                // Heard "mark", the book says "Mary": never ring someone on a near-spelling without a tap.
                if (!found.sure) {
                    val p = found.person
                    if (confirm == null) {
                        return PhoneCalls.openDialer(app, p.number)?.let { Outcome.Handled(it, "Couldn't open the dialer") }
                            ?: Outcome.Handled("I heard \"${cmd.who}\" and found ${p.name}. The dialer is open; tap call if that's right.", "Dialer opened: ${p.name}")
                    }
                    if (!confirm("I heard \"${cmd.who}\". Call ${p.name} (${p.number})?")) return Outcome.Handled("Okay, I didn't call.", "Not called")
                }
                found.person
            }
            is Lookup.Ambiguous -> return Outcome.Handled("Which one? I found ${found.names.joinToString(", ")}. Say the full name.", "${found.names.size} contacts match")
            Lookup.NoPermission -> return needsContacts()
            Lookup.None -> return if (canPass) Outcome.Pass else notFound(cmd.who)
        }
        return when (val error = PhoneCalls.place(app, person.number, cmd.speaker)) {
            null -> Outcome.Handled(
                "Calling ${person.name}" + if (cmd.speaker) " on speaker." else ".",
                "Calling ${person.name}",
                speak = false,
            )
            "no_permission" -> PhoneCalls.openDialer(app, person.number)?.let { Outcome.Handled(it, "Couldn't open the dialer") }
                ?: Outcome.Handled(
                    "I've opened the dialer for ${person.name}. To have me place calls myself, turn on Phone in Prism > Permissions.",
                    "Dialer opened: ${person.name}",
                )
            else -> Outcome.Handled(error, "Call failed")
        }
    }

    private suspend fun speaker(on: Boolean): Outcome = when (PhoneCalls.setSpeaker(app, on)) {
        PhoneCalls.SpeakerResult.DONE -> (if (on) "Speaker on" else "Speaker off").let { Outcome.Handled("$it.", it, speak = false) }
        PhoneCalls.SpeakerResult.ALREADY -> (if (on) "Already on speaker" else "Speaker is already off").let { Outcome.Handled("$it.", it, speak = false) }
        PhoneCalls.SpeakerResult.NO_CALL -> Outcome.Handled("There's no call right now. Say \"call dad on speaker\" to start one on speaker.", "No call")
        PhoneCalls.SpeakerResult.NEEDS_ACCESSIBILITY -> Outcome.Handled(
            "Android only lets the phone app switch the speaker, so I press its Speaker button for you. " +
                "Turn on Prism in Settings > Accessibility and keep the call screen open, then ask again.",
            "Needs the accessibility switch",
            speak = false,
        )
    }

    // ------------------------------------------------------------------ text

    private suspend fun text(cmd: OfflineCommand.Text, canPass: Boolean, confirm: (suspend (String) -> Boolean)?): Outcome {
        var tie: Lookup.Ambiguous? = null
        var hit: Pair<Person, String>? = null
        var sure = true
        for (split in cmd.splits) {
            when (val found = PhoneBook.find(app, split.who)) {
                is Lookup.Found -> { hit = found.person to split.body; sure = found.sure; break }
                is Lookup.Ambiguous -> if (tie == null) tie = found
                Lookup.NoPermission -> return needsContacts()
                Lookup.None -> Unit
            }
        }
        if (hit == null) {
            tie?.let { return Outcome.Handled("Who should I text? I found ${it.names.joinToString(", ")}. Say the full name.", "${it.names.size} contacts match") }
            return if (canPass) Outcome.Pass else notFound(cmd.splits.last().who)
        }
        val (person, rawBody) = hit
        val body = rawBody.trim().replaceFirstChar { it.uppercase() }
        if (body.isEmpty()) {
            return Outcome.Handled("What should I say to ${person.name}? Try: text ${person.name} saying I'm on my way.", "No message yet")
        }

        val settings = graph.prefs.current()
        val mayAsk = confirm != null
        // A nearly-matched name is always shown first, whatever the setting says.
        val mustAsk = settings.confirmTexts || !sure
        if (!app.hasSmsPermission() || (mustAsk && !mayAsk)) {
            val why = if (app.hasSmsPermission()) "" else " To have me send texts myself, turn on SMS in Prism > Permissions."
            return Sms.openDraft(app, person.number, body)?.let { Outcome.Handled(it, "Couldn't open messages") }
                ?: Outcome.Handled("Your text to ${person.name} is ready. Tap send.$why", "Draft opened: ${person.name}")
        }
        if (mustAsk && confirm != null) {
            val number = if (person.number == person.name) "" else " (${person.number})"
            if (!confirm("Send this text to ${person.name}$number?\n\n$body")) return Outcome.Handled("Okay, I didn't send it.", "Not sent")
        }
        return when (val error = Sms.send(app, person.number, body)) {
            null -> Outcome.Handled("Sent to ${person.name}: \"$body\"", "Text sent to ${person.name}")
            "no_permission" -> Outcome.Handled("I need the SMS permission to send texts. Turn it on in Prism > Permissions.", "Needs SMS permission")
            else -> Outcome.Handled(error, "Text not sent")
        }
    }

    private fun android.content.Context.hasSmsPermission() =
        checkSelfPermission(android.Manifest.permission.SEND_SMS) == android.content.pm.PackageManager.PERMISSION_GRANTED

    // ------------------------------------------------------------------ helpers

    private fun needsContacts() = Outcome.Handled(
        "I need the Contacts permission to look up names. Turn it on in Prism > Permissions.",
        "Needs contacts permission",
    )

    private fun notFound(who: String) = Outcome.Handled("I couldn't find \"$who\" in your contacts.", "No contact found")

    /** Runs one of the existing phone tools (they are plain Android intents, so they work offline too). */
    private suspend fun tool(name: String, args: JsonObject): Outcome {
        val handler = graph.tools[name] ?: return Outcome.Pass
        val result = runCatching { handler.execute(args, ToolContext(app) { }) }.getOrElse {
            return Outcome.Handled(it.message ?: "That didn't work.", "Failed")
        }
        val line = result.userVisible ?: "Done"
        return Outcome.Handled("$line.", line)
    }

    /** "Alarm for 7" with no am/pm: whichever 7 o'clock comes next. */
    private fun nextOccurrence(hour12: Int, minute: Int): Int {
        val now = Calendar.getInstance()
        val nowMin = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
        val am = (hour12 % 12) * 60 + minute
        val pm = am + 12 * 60
        return when {
            nowMin < am -> am / 60
            nowMin < pm -> pm / 60
            else -> am / 60
        }
    }
}
