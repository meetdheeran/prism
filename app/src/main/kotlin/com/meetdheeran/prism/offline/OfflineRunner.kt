package com.meetdheeran.prism.offline

import android.Manifest
import android.os.SystemClock
import com.meetdheeran.prism.actions.DeviceTools
import com.meetdheeran.prism.actions.granted
import com.meetdheeran.prism.ai.ToolContext
import com.meetdheeran.prism.core.AppGraph
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.Calendar

/** Shows (or reads out) what is about to happen and returns the user's answer. */
typealias Confirm = suspend (String) -> Boolean

/**
 * Carries out an [OfflineCommand] on the phone. No model, no key, no connection.
 *
 * Calls are placed straight away when exactly one contact fits (that is the point of saying
 * "call dad"). Messages ask first unless the user switched that off, because a misheard sentence
 * sent to the wrong person cannot be taken back.
 */
class OfflineRunner(private val graph: AppGraph) {

    sealed interface Outcome {
        /**
         * [reply] is shown (and spoken when [speak]); [chip] is the one-line status under it.
         * Call controls stay silent: speaking over a call that is connecting talks into it.
         * A reply that ends in "?" is a question; the next thing the user says answers it.
         */
        data class Handled(val reply: String, val chip: String, val speak: Boolean = true) : Outcome
        /** Understood the shape but could not ground it (unknown name or app): let the model try. */
        data object Pass : Outcome
    }

    /** A question Prism asked ("What should I say to Amma?") and what to do with the answer. */
    private class Pending(val at: Long, val resume: suspend (String, Confirm?) -> Outcome)

    @Volatile private var pending: Pending? = null

    private val app get() = graph.app

    private fun ask(question: String, chip: String, resume: suspend (String, Confirm?) -> Outcome): Outcome {
        pending = Pending(SystemClock.elapsedRealtime(), resume)
        return Outcome.Handled(question, chip)
    }

    /**
     * If Prism just asked something, [said] is the answer. Null = there was no open question (or
     * the user moved on to a new command), so treat [said] as a fresh request.
     */
    suspend fun followUp(said: String, confirm: Confirm?): Outcome? {
        val p = pending ?: return null
        pending = null
        if (SystemClock.elapsedRealtime() - p.at > QUESTION_OPEN_MS) return null
        if (OfflineCommands.isCancel(said)) return Outcome.Handled("Okay, cancelled.", "Cancelled")
        val fresh = OfflineCommands.parse(said)
        if (fresh != null && fresh !is OfflineCommand.Nickname) return null
        return p.resume(said.trim().trimEnd('.'), confirm)
    }

    /**
     * @param canPass whether the cloud model is reachable; when it is not, an ungrounded command
     *   gets an honest "couldn't find" instead of [Outcome.Pass].
     * @param confirm null where there is no way to ask (the island), in which case a message is
     *   opened as a draft instead of being sent.
     */
    suspend fun run(cmd: OfflineCommand, canPass: Boolean, confirm: Confirm?): Outcome {
        pending = null
        return when (cmd) {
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
            is OfflineCommand.Nickname -> nickname(cmd)
            is OfflineCommand.ForgetNickname -> {
                val stored = graph.prefs.current().nicknames
                if (Nicknames.resolve(stored, cmd.nick) == null) Outcome.Handled("I don't have a nickname \"${cmd.nick}\".", "No such nickname")
                else {
                    graph.prefs.update { it.copy(nicknames = Nicknames.without(it.nicknames, cmd.nick)) }
                    Outcome.Handled("Forgotten: \"${cmd.nick}\".", "Nickname removed")
                }
            }
            OfflineCommand.ListNicknames -> {
                val all = Nicknames.parse(graph.prefs.current().nicknames)
                if (all.isEmpty()) Outcome.Handled("No nicknames yet. Say something like: macha is saved as Karthik.", "No nicknames")
                else Outcome.Handled(all.entries.joinToString(". ") { "${it.key} is ${it.value}" } + ".", "${all.size} nickname(s)")
            }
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
            is OfflineCommand.Play -> tool("play_music", buildJsonObject { put("query", cmd.query); cmd.app?.let { put("app", it) } })
            is OfflineCommand.Volume -> tool("set_volume", buildJsonObject { cmd.level?.let { put("level", it) }; cmd.delta?.let { put("delta", it) } })
            is OfflineCommand.Toggle -> tool(cmd.tool, buildJsonObject { put("on", cmd.on) })
            is OfflineCommand.ConnectBluetooth -> connectBluetooth(cmd.device)
        }
    }

    fun resumeOutbox() = Outbox.resume(graph)

    private suspend fun lookup(who: String, allowNumber: Boolean = true): Lookup =
        PhoneBook.find(app, who, graph.prefs.current().nicknames, allowNumber)

    private fun listed(names: List<String>): String =
        if (names.size <= 1) names.joinToString() else names.dropLast(1).joinToString(", ") + " and " + names.last()

    // ------------------------------------------------------------------ call

    private suspend fun call(cmd: OfflineCommand.Call, canPass: Boolean, confirm: Confirm?): Outcome {
        val person = when (val found = lookup(cmd.who)) {
            is Lookup.Found -> {
                // Heard "mark", the book says "Mary": never ring someone on a near-spelling without a yes.
                if (!found.sure) {
                    val p = found.person
                    if (confirm == null) {
                        return PhoneCalls.openDialer(app, p.number)?.let { Outcome.Handled(it, "Couldn't open the dialer") }
                            ?: Outcome.Handled("I heard \"${cmd.who}\" and found ${p.name}. The dialer is open; tap call if that's right.", "Dialer opened: ${p.name}")
                    }
                    if (!confirm("I heard \"${cmd.who}\". Call ${p.name}?")) return Outcome.Handled("Okay, I didn't call.", "Not called")
                }
                found.person
            }
            is Lookup.Ambiguous -> return ask("I found ${listed(found.names)}. Which one?", "${found.names.size} contacts match") { said, c ->
                call(cmd.copy(who = said), canPass = false, confirm = c)
            }
            Lookup.NoPermission -> return needsContacts()
            Lookup.None -> return if (canPass) Outcome.Pass else notFound(cmd.who)
        }
        return when (val error = PhoneCalls.place(app, person.number, cmd.speaker)) {
            null -> {
                val where = when {
                    cmd.speaker -> " on speaker."
                    cmd.headset && PhoneCalls.headsetConnected(app) -> " on your headphones."
                    cmd.headset -> ". Your headphones aren't connected, so it's on the phone; it moves over when they connect."
                    else -> "."
                }
                Outcome.Handled("Calling ${person.name}$where", "Calling ${person.name}", speak = false)
            }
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

    // ------------------------------------------------------------------ messages

    private suspend fun text(cmd: OfflineCommand.Text, canPass: Boolean, confirm: Confirm?): Outcome {
        var tie: Lookup.Ambiguous? = null
        var hit: Pair<Lookup.Found, String>? = null
        for (split in cmd.splits) {
            when (val found = lookup(split.who)) {
                is Lookup.Found -> { hit = found to split.body; break }
                is Lookup.Ambiguous -> if (tie == null) tie = found
                Lookup.NoPermission -> return needsContacts()
                Lookup.None -> Unit
            }
        }
        if (hit == null) {
            val t = tie ?: return if (canPass) Outcome.Pass else notFound(cmd.splits.last().who)
            val body = cmd.splits.first().body
            return ask("I found ${listed(t.names)}. Which one?", "${t.names.size} contacts match") { said, c ->
                text(cmd.copy(splits = listOf(OfflineCommand.Text.Split(said, body))), canPass = false, confirm = c)
            }
        }
        val (found, rawBody) = hit
        val person = found.person
        val via = cmd.via ?: if (graph.prefs.current().preferWhatsApp) OfflineCommand.Channel.WHATSAPP else OfflineCommand.Channel.SMS
        if (rawBody.isBlank()) {
            val question = if (cmd.title != null) "What's on the ${cmd.title}?" else "What should I say to ${person.name}?"
            return ask(question, "Waiting for the message") { said, c -> send(person, compose(cmd.title, said), via, found.sure, c) }
        }
        return send(person, compose(cmd.title, rawBody), via, found.sure, confirm)
    }

    private fun compose(title: String?, body: String): String {
        val b = body.trim().replaceFirstChar { it.uppercase() }
        return if (title == null) b else "${title.replaceFirstChar { it.uppercase() }}: $b"
    }

    private suspend fun send(person: Person, body: String, via: OfflineCommand.Channel, sure: Boolean, confirm: Confirm?): Outcome {
        val settings = graph.prefs.current()
        // A nearly-matched name is always checked first, whatever the setting says.
        val mustAsk = settings.confirmTexts || !sure
        val whatsApp = via == OfflineCommand.Channel.WHATSAPP
        val label = if (whatsApp) "WhatsApp message" else "text"
        val canSendAlone = if (whatsApp) true else app.granted(Manifest.permission.SEND_SMS)

        // Nowhere to ask, or no permission to send: leave it typed in, one tap from sent.
        if (!canSendAlone || (mustAsk && confirm == null)) {
            val why = if (canSendAlone) "" else " To have me send texts myself, turn on SMS in Prism > Permissions."
            val error = if (whatsApp) WhatsApp.send(app, person.number, body, mayUnlock = false, press = false) else Sms.openDraft(app, person.number, body)
            return error?.let { Outcome.Handled(it, "Couldn't open the draft") }
                ?: Outcome.Handled("Your $label to ${person.name} is ready. Tap send.$why", "Draft opened: ${person.name}")
        }
        if (mustAsk && confirm != null) {
            if (!confirm("Send this $label to ${person.name}?\n\n$body")) return Outcome.Handled("Okay, I didn't send it.", "Not sent")
        }

        if (whatsApp) {
            val error = WhatsApp.send(app, person.number, body, mayUnlock = settings.autoUnlock)
            if (error != null) return Outcome.Handled(error, "WhatsApp message not sent")
            val later = if (Net.isOnline(app)) "" else " WhatsApp will deliver it when you're back online."
            return Outcome.Handled("Sent to ${person.name} on WhatsApp: \"$body\".$later", "WhatsApp sent to ${person.name}")
        }
        val result = Sms.send(app, person.number, body)
        return when {
            result.sent -> Outcome.Handled("Sent to ${person.name}: \"$body\"", "Text sent to ${person.name}")
            result.noSignal -> {
                Outbox.add(graph, person.number, person.name, body)
                Outcome.Handled("There's no signal right now. I'll send it to ${person.name} as soon as there is.", "Text waiting for signal")
            }
            else -> Outcome.Handled(result.error ?: "The text wasn't sent.", if (result.noPermission) "Needs SMS permission" else "Text not sent")
        }
    }

    // ------------------------------------------------------------------ bluetooth

    private suspend fun connectBluetooth(spoken: String): Outcome {
        val settings = graph.prefs.current()
        return when (val r = BluetoothLink.connect(app, spoken, mayUnlock = settings.autoUnlock)) {
            is BluetoothLink.Result.Done -> Outcome.Handled(r.message, r.message.trimEnd('.'))
            is BluetoothLink.Result.Failed -> Outcome.Handled(r.message, "Bluetooth not connected")
            is BluetoothLink.Result.Choose -> ask("I know ${listed(r.names)}. Which one?", "${r.names.size} devices") { said, _ -> connectBluetooth(said) }
        }
    }

    // ------------------------------------------------------------------ nicknames

    private suspend fun nickname(cmd: OfflineCommand.Nickname): Outcome = when (val found = lookup(cmd.contact, allowNumber = false)) {
        is Lookup.Found -> if (!found.sure && !cmd.sure) Outcome.Pass else {
            graph.prefs.update { it.copy(nicknames = Nicknames.with(it.nicknames, cmd.nick, found.person.name)) }
            Outcome.Handled("Got it. \"${cmd.nick}\" is ${found.person.name}.", "Nickname saved")
        }
        is Lookup.Ambiguous -> if (!cmd.sure) Outcome.Pass else ask("I found ${listed(found.names)}. Which one is \"${cmd.nick}\"?", "${found.names.size} contacts match") { said, _ ->
            nickname(cmd.copy(contact = said, sure = true))
        }
        Lookup.NoPermission -> if (cmd.sure) needsContacts() else Outcome.Pass
        // "Rust is fast" also looks like a nickname; with no such contact it is a sentence for the model.
        Lookup.None -> if (cmd.sure) notFound(cmd.contact) else Outcome.Pass
    }

    // ------------------------------------------------------------------ helpers

    private fun needsContacts() = Outcome.Handled(
        "I need the Contacts permission to look up names. Turn it on in Prism > Permissions.",
        "Needs contacts permission",
    )

    private fun notFound(who: String) = Outcome.Handled(
        "I couldn't find \"$who\" in your contacts. If you call them something else, tell me: \"$who is saved as\" and their name.",
        "No contact found",
    )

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

    private companion object {
        const val QUESTION_OPEN_MS = 90_000L
    }
}
