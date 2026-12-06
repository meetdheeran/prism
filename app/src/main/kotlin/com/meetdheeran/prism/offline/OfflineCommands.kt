package com.meetdheeran.prism.offline

/**
 * What Prism can understand without a model, a key or a connection. Pure Kotlin (no Android) so
 * the rules are unit-tested; [OfflineRunner] turns a command into the real action.
 *
 * WHY regexes and not a small on-device model: the OnePlus 7 has no NPU worth the name, and
 * "call dad" must work in a lift. The grammar is deliberately narrow: anything it does not
 * recognise with confidence returns null and goes to the cloud model as before.
 */
sealed interface OfflineCommand {
    /** [who] is a spoken contact name ("dad", "rahul sharma") or a phone number. */
    data class Call(val who: String, val speaker: Boolean, val headset: Boolean = false) : OfflineCommand
    data class Speaker(val on: Boolean) : OfflineCommand
    data object HangUp : OfflineCommand
    data object Answer : OfflineCommand

    /**
     * A text message. Speech has no punctuation, so "text saying see you at the party to rahul"
     * can be cut in more than one place; [splits] lists every reading, best first, and the runner
     * takes the first whose name is a real contact.
     */
    data class Text(
        val splits: List<Split>,
        /** SMS or WhatsApp when the user named one; null = their default in Settings. */
        val via: Channel? = null,
        /** "send mom the grocery list": the message starts with this, and Prism asks for the rest. */
        val title: String? = null,
    ) : OfflineCommand {
        data class Split(val who: String, val body: String)
    }

    enum class Channel { SMS, WHATSAPP }

    /**
     * "Macha is saved as Karthik". [sure] is false for the bare "macha is karthik", which is only
     * a nickname if the right-hand side really is a contact; otherwise it is a sentence for the model.
     */
    data class Nickname(val nick: String, val contact: String, val sure: Boolean) : OfflineCommand
    data class ForgetNickname(val nick: String) : OfflineCommand
    data object ListNicknames : OfflineCommand

    data class OpenApp(val name: String) : OfflineCommand
    data class Flashlight(val on: Boolean) : OfflineCommand
    data class Timer(val seconds: Int) : OfflineCommand
    /** [pm] is null when the user gave no am/pm and the hour is ambiguous. */
    data class Alarm(val hour: Int, val minute: Int, val pm: Boolean?) : OfflineCommand
    /** play, pause, next, previous. */
    data class Media(val action: String) : OfflineCommand
    /** "play despacito on spotify": [app] is null when none was named. */
    data class Play(val query: String, val app: String?) : OfflineCommand
    /** [tool] is the phone tool that owns the switch: bluetooth, wifi, mobile_data, airplane_mode, do_not_disturb, dark_mode, location, battery_saver. */
    data class Toggle(val tool: String, val label: String, val on: Boolean) : OfflineCommand
    /** "connect to my headphones" / "connect to JBL Flip". [device] is empty for "connect bluetooth". */
    data class ConnectBluetooth(val device: String) : OfflineCommand
    /** Media volume: an absolute [level] 0-100, or a [delta] in percent. */
    data class Volume(val level: Int?, val delta: Int?) : OfflineCommand
}

object OfflineCommands {
    private val I = RegexOption.IGNORE_CASE

    /** The examples shown when Prism is offline and did not understand. */
    const val HELP = "call dad · call dad on speaker · put it on speaker · hang up · " +
        "text Rahul saying I'm on my way · send mom the grocery list · macha is saved as Karthik · open Spotify · play a song · " +
        "connect to my headphones · bluetooth on · volume up · set a timer for 5 minutes · set an alarm for 7 am · flashlight on · pause the music"

    fun parse(raw: String): OfflineCommand? {
        val t = clean(raw)
        if (t.isEmpty() || t.length > 300) return null
        return speaker(t) ?: callControl(t) ?: nicknames(t) ?: text(t) ?: call(t) ?: flashlight(t) ?: toggle(t) ?: bluetooth(t) ?: volume(t)
            ?: timer(t) ?: alarm(t) ?: media(t) ?: play(t) ?: openApp(t)
            ?: bareNickname(t)
    }

    /** For a spoken yes/no question ("Send this text to Amma?"). Null = neither. */
    fun yesNo(raw: String): Boolean? {
        val t = raw.trim().lowercase().trimEnd('.', '!', '?', ',')
        return when {
            Regex("^(?:yes|yeah|yep|yup|ya|sure|ok|okay|do it|send|send it|go ahead|go|confirm|correct|right|please do|call|haan|aama)(?:\\s+(?:please|send it|do it|go ahead))?$").matches(t) -> true
            Regex("^(?:no|nope|nah|don'?t|do not|cancel|stop|never ?mind|wait|wrong|not now|leave it|illa|nahi)(?:\\s+.*)?$").matches(t) -> false
            else -> null
        }
    }

    /** "Cancel", "never mind": drops a question Prism asked ("What should I say to Amma?"). */
    fun isCancel(raw: String): Boolean =
        Regex("^(?:cancel|cancel it|never ?mind|forget it|nothing|stop|leave it|no|don'?t send(?: it)?)$", I).matches(raw.trim().trimEnd('.', '!', '?', ','))

    // ------------------------------------------------------------------ cleaning

    private val LEAD = Regex(
        "^(?:(?:hey|hi|ok|okay|yo)\\s+)?(?:prism[,\\s]+)?(?:(?:can|could|would|will)\\s+you\\s+)?(?:please\\s+)?(?:i\\s+(?:want|need)\\s+(?:you\\s+)?to\\s+)?(?:just\\s+)?",
        I,
    )
    private val TRAIL = Regex("(?:[,\\s]+(?:please|now|for me|right now|thanks|thank you))+$", I)

    internal fun clean(raw: String): String {
        var t = raw.trim().replace(Regex("\\s+"), " ").trimEnd('.', '!', '?', ',', ' ')
        t = LEAD.replaceFirst(t, "")
        t = TRAIL.replace(t, "")
        return t.trim()
    }

    /** "my friend Rahul" -> "Rahul", "my dad's mobile" -> "dad". */
    internal fun cleanName(raw: String): String {
        var n = raw.trim().trimEnd('.', ',', '!', '?')
        n = Regex("^(?:to\\s+)?(?:my\\s+)?(?:(?:best\\s+)?friend\\s+|buddy\\s+|colleague\\s+|brother\\s+(?=\\S)|sister\\s+(?=\\S))?", I).replaceFirst(n, "")
        n = Regex("(?:'s)?\\s+(?:mobile|cell|cell ?phone|phone|number|mobile number|phone number)$", I).replace(n, "")
        return n.trim()
    }

    // ------------------------------------------------------------------ calls

    private const val SPK = "(?:loud\\s*)?speaker(?:\\s*phone)?(?:\\s+mode)?"
    private val ON_SPEAKER_TAIL = Regex("\\s+(?:and\\s+)?(?:put\\s+(?:it|him|her|them)\\s+)?on\\s+(?:the\\s+)?$SPK$", I)

    private val HEADSET_TAIL = Regex(
        "\\s+(?:and\\s+)?(?:(?:connect|put|route|send|switch|play)\\s+(?:it\\s+|the call\\s+)?)?(?:to|on|through|in|with|via|using|over)\\s+(?:my\\s+|the\\s+)?" +
            "(?:bluetooth\\s+)?(?:head\\s?phones?|ear\\s?phones?|ear\\s?buds?|head\\s?set|buds|airpods|bluetooth)$",
        I,
    )

    private val CALL_FORMS = listOf(
        Regex("^(?:call|phone|ring|dial|telephone)\\s+(?:up\\s+)?(.+)$", I),
        Regex("^(?:make|place|start)\\s+a\\s+(?:phone\\s+)?call\\s+(?:to|with)\\s+(.+)$", I),
        Regex("^give\\s+(.+?)\\s+a\\s+(?:call|ring)$", I),
    )

    /** Words that start a request for the model, not a contact: "call me a taxi", "call it off". */
    private val NOT_A_PERSON = Regex("^(?:me|it|us|this|that|a|an|the|back|off|out|for|in|on|someone|somebody|anyone)\\b", I)

    private fun call(t: String): OfflineCommand? {
        for (form in CALL_FORMS) {
            var who = form.matchEntire(t)?.groupValues?.get(1) ?: continue
            val speaker = ON_SPEAKER_TAIL.containsMatchIn(who)
            if (speaker) who = ON_SPEAKER_TAIL.replace(who, "")
            val headset = HEADSET_TAIL.containsMatchIn(who)
            if (headset) who = HEADSET_TAIL.replace(who, "")
            who = cleanName(who)
            if (who.isEmpty() || NOT_A_PERSON.containsMatchIn(who)) return null
            if (who.split(' ').size > 5) return null
            return OfflineCommand.Call(who, speaker, headset)
        }
        return null
    }

    private val SPEAKER_OFF = listOf(
        Regex("^(?:turn|switch|put|take)\\s+(?:it\\s+|the call\\s+|the phone\\s+|me\\s+)?off\\s+(?:the\\s+)?$SPK$", I),
        Regex("^(?:turn|switch)\\s+(?:the\\s+)?$SPK\\s+off$", I),
        Regex("^$SPK\\s+off$", I),
        Regex("^(?:disable|stop|no)\\s+(?:the\\s+)?$SPK$", I),
        Regex("^(?:use|switch to|put it on|back to|go back to)\\s+(?:the\\s+)?(?:earpiece|ear piece|phone speaker|normal)$", I),
    )
    private val SPEAKER_ON = listOf(
        Regex("^(?:put|turn|switch|set|get)\\s+(?:it|this|the call|the phone|me|him|her|them|call)?\\s*(?:on|to|onto|on to|in|into)\\s+(?:the\\s+)?$SPK$", I),
        Regex("^(?:turn|switch|put)\\s+(?:on\\s+)?(?:the\\s+)?$SPK(?:\\s+on)?$", I),
        Regex("^(?:on\\s+)?$SPK(?:\\s+on)?$", I),
        Regex("^(?:enable|use)\\s+(?:the\\s+)?$SPK$", I),
    )

    private fun speaker(t: String): OfflineCommand? = when {
        SPEAKER_OFF.any { it.matches(t) } -> OfflineCommand.Speaker(false)
        SPEAKER_ON.any { it.matches(t) } -> OfflineCommand.Speaker(true)
        else -> null
    }

    private val HANG_UP = Regex("^(?:hang\\s?up|(?:end|cut|drop|disconnect|finish|stop)(?:\\s+(?:the|this))?\\s+call|disconnect)(?:\\s+the\\s+(?:call|phone))?$", I)
    private val ANSWER = Regex("^(?:answer|pick\\s?up)(?:\\s+(?:it|the|this))?(?:\\s+(?:call|phone))?$|^accept\\s+(?:the\\s+|this\\s+)?call$", I)

    private fun callControl(t: String): OfflineCommand? = when {
        HANG_UP.matches(t) -> OfflineCommand.HangUp
        ANSWER.matches(t) -> OfflineCommand.Answer
        else -> null
    }

    // ------------------------------------------------------------------ texts

    private const val MSG = "(?:text|sms|message|msg)(?:\\s+message)?"
    private const val SAYING = "(?:saying|that says|which says|and say|and tell (?:him|her|them)|telling (?:him|her|them)(?: that)?)"

    private val TEXT_TO_NAME_SAYING = Regex("^(?:send\\s+)?(?:a\\s+|an\\s+)?$MSG\\s+to\\s+(.+?)\\s+$SAYING\\s+(.+)$", I)
    private val TEXT_SAYING_REST = Regex("^(?:send\\s+)?(?:a\\s+|an\\s+)?$MSG\\s+$SAYING\\s+(.+)$", I)
    private val SEND_NAME_A_TEXT = Regex("^send\\s+(.+?)\\s+(?:a\\s+|an\\s+)$MSG(?:\\s+$SAYING\\s+(.+))?$", I)
    private val TEXT_TO_NAME = Regex("^(?:send\\s+)?(?:a\\s+|an\\s+)?$MSG\\s+to\\s+(.+)$", I)
    private val TEXT_REST = Regex("^(?:text|sms|message|msg)\\s+(.+)$", I)
    private val TELL_THAT = Regex("^(?:tell|inform)\\s+(.+?)\\s+that\\s+(.+)$", I)
    private val SAYING_INSIDE = Regex("\\s+(?:$SAYING|that)\\s+", I)

    private fun split(who: String, body: String) = OfflineCommand.Text.Split(cleanName(who), body.trim())

    private val VIA_WHATSAPP_TAIL = Regex("\\s+(?:on|via|through|in|using|over|by)\\s+whats\\s?app$", I)
    private val VIA_SMS_TAIL = Regex("\\s+(?:on|via|through|using|over|by|as an?)\\s+(?:sms|text message|text|normal message)$", I)
    private val WHATSAPP_LEAD = Regex("^(send\\s+)?(?:(?:a|an)\\s+)?whats\\s?app(?:\\s+message)?\\s+", I)
    private val SEND_NAME_THE_LIST = Regex("^send\\s+(.+?)\\s+(?:the|a|my|our)\\s+(.+?\\blist)$", I)
    private val SEND_THE_LIST_TO_NAME = Regex("^send\\s+(?:the|a|my|our)\\s+(.+?\\blist)\\s+to\\s+(.+)$", I)

    /** Works out SMS / WhatsApp from the sentence, then parses what is left as an ordinary text. */
    private fun text(raw: String): OfflineCommand? {
        var t = raw
        var via: OfflineCommand.Channel? = null
        when {
            VIA_WHATSAPP_TAIL.containsMatchIn(t) -> { via = OfflineCommand.Channel.WHATSAPP; t = VIA_WHATSAPP_TAIL.replace(t, "") }
            VIA_SMS_TAIL.containsMatchIn(t) -> { via = OfflineCommand.Channel.SMS; t = VIA_SMS_TAIL.replace(t, "") }
        }
        WHATSAPP_LEAD.find(t)?.let { m ->
            via = OfflineCommand.Channel.WHATSAPP
            t = (if (m.groupValues[1].isNotEmpty()) "send a message " else "message ") + t.substring(m.range.last + 1)
        }
        SEND_NAME_THE_LIST.matchEntire(t)?.let { m ->
            return (textOf(listOf(split(m.groupValues[1], ""))) as? OfflineCommand.Text)?.copy(via = via, title = m.groupValues[2].trim())
        }
        SEND_THE_LIST_TO_NAME.matchEntire(t)?.let { m ->
            return (textOf(listOf(split(m.groupValues[2], ""))) as? OfflineCommand.Text)?.copy(via = via, title = m.groupValues[1].trim())
        }
        return (plainText(t) as? OfflineCommand.Text)?.copy(via = via)
    }

    private fun plainText(t: String): OfflineCommand? {
        TEXT_TO_NAME_SAYING.matchEntire(t)?.let { m -> return textOf(listOf(split(m.groupValues[1], m.groupValues[2]))) }

        // "text saying <body> to <name>": the body may itself contain " to ", so try the last one first.
        TEXT_SAYING_REST.matchEntire(t)?.let { m ->
            val rest = m.groupValues[1]
            val cuts = Regex("\\s+to\\s+", I).findAll(rest).toList().asReversed()
            return textOf(cuts.map { c -> split(rest.substring(c.range.last + 1), rest.substring(0, c.range.first)) })
        }

        SEND_NAME_A_TEXT.matchEntire(t)?.let { m -> return textOf(listOf(split(m.groupValues[1], m.groupValues[2]))) }

        // "text to <name>" with nothing to say yet, or "message to rahul i'm late".
        TEXT_TO_NAME.matchEntire(t)?.let { m -> return textOf(leadingNameSplits(m.groupValues[1])) }

        TEXT_REST.matchEntire(t)?.let { m ->
            val rest = m.groupValues[1]
            SAYING_INSIDE.find(rest)?.let { s ->
                // A bare "that" may be part of the message ("text rahul i love that movie"), so keep the other readings.
                return textOf(listOf(split(rest.substring(0, s.range.first), rest.substring(s.range.last + 1))) + leadingNameSplits(rest))
            }
            return textOf(leadingNameSplits(rest))
        }

        TELL_THAT.matchEntire(t)?.let { m -> return textOf(listOf(split(m.groupValues[1], m.groupValues[2]))) }
        return null
    }

    /** "rahul sharma i'm on my way": the name is the first one, two or three words; longest first. */
    private fun leadingNameSplits(rest: String): List<OfflineCommand.Text.Split> {
        val stripped = Regex("^(?:my\\s+)?(?:(?:best\\s+)?friend\\s+)?", I).replaceFirst(rest.trim(), "")
        val words = stripped.split(' ').filter { it.isNotEmpty() }
        return (minOf(3, words.size) downTo 1).map { n ->
            split(words.take(n).joinToString(" "), words.drop(n).joinToString(" "))
        }
    }

    private fun textOf(splits: List<OfflineCommand.Text.Split>): OfflineCommand? {
        val usable = splits.filter { it.who.isNotEmpty() && !NOT_A_PERSON.containsMatchIn(it.who) && it.who.split(' ').size <= 5 }
        return if (usable.isEmpty()) null else OfflineCommand.Text(usable)
    }

    // ------------------------------------------------------------------ nicknames

    private val NICK_SAVED_AS = Regex("^(?:remember\\s+(?:that\\s+)?)?(.+?)\\s+is\\s+saved\\s+as\\s+(.+)$", I)
    private val NICK_FOR = Regex("^(?:(?:add|set|save|make|use)\\s+)?(?:a\\s+|the\\s+)?nickname\\s+(.+?)\\s+(?:for|to|as|is)\\s+(.+)$", I)
    private val NICK_REMEMBER_IS = Regex("^remember\\s+(?:that\\s+)?(.+?)\\s+is\\s+(.+)$", I)
    private val NICK_BARE_IS = Regex("^(\\S+(?:\\s+\\S+)?)\\s+is\\s+(\\S+(?:\\s+\\S+){0,2})$", I)
    private val NICK_FORGET = Regex("^(?:forget|remove|delete|drop)\\s+(?:the\\s+)?nickname\\s+(.+)$", I)
    private val NICK_LIST = Regex("^(?:what|which|list|show|tell)(?:\\s+(?:are|me))?\\s+(?:my\\s+|the\\s+|all\\s+)*nicknames(?:\\s+(?:do\\s+)?you\\s+(?:know|have|remember))?$", I)
    /** Starts of sentences that are statements or questions, never a nickname: "it is raining", "what is rust". */
    private val NOT_A_NICK = Regex("^(?:it|this|that|there|here|he|she|they|we|i|you|what|who|where|when|why|how|which|today|tomorrow|now|time|everything|something|nothing)\\b", I)

    private fun nick(n: String, c: String, sure: Boolean): OfflineCommand? {
        val name = Regex("^(?:my\\s+)?", I).replaceFirst(n.trim(), "").trim()
        val contact = cleanName(c)
        if (name.isEmpty() || contact.isEmpty() || name.split(' ').size > 3 || NOT_A_NICK.containsMatchIn(name)) return null
        return OfflineCommand.Nickname(name, contact, sure)
    }

    private fun nicknames(t: String): OfflineCommand? {
        if (NICK_LIST.matches(t)) return OfflineCommand.ListNicknames
        NICK_FORGET.matchEntire(t)?.let { return OfflineCommand.ForgetNickname(it.groupValues[1].trim()) }
        NICK_SAVED_AS.matchEntire(t)?.let { return nick(it.groupValues[1], it.groupValues[2], sure = true) }
        NICK_FOR.matchEntire(t)?.let { return nick(it.groupValues[1], it.groupValues[2], sure = true) }
        NICK_REMEMBER_IS.matchEntire(t)?.let { return nick(it.groupValues[1], it.groupValues[2], sure = false) }
        return null
    }

    /** Last resort, after every real command: "macha is karthik". Only kept if Karthik is a contact. */
    private fun bareNickname(t: String): OfflineCommand? =
        NICK_BARE_IS.matchEntire(t)?.let { nick(it.groupValues[1], it.groupValues[2], sure = false) }

    // ------------------------------------------------------------------ small device commands

    private const val TORCH = "(?:flash\\s*light|torch|flash)"
    private val TORCH_FORMS = listOf(
        Regex("^(?:turn|switch|put)\\s+(on|off)\\s+(?:the\\s+|my\\s+)?$TORCH$", I),
        Regex("^(?:turn|switch)\\s+(?:the\\s+|my\\s+)?$TORCH\\s+(on|off)$", I),
        Regex("^(?:the\\s+)?(?:flash\\s*light|torch)(?:\\s+(on|off))?$", I),
    )

    private fun flashlight(t: String): OfflineCommand? {
        for (f in TORCH_FORMS) {
            val m = f.matchEntire(t) ?: continue
            return OfflineCommand.Flashlight(!m.groupValues[1].equals("off", true))
        }
        return null
    }

    private val TIMER_FORMS = listOf(
        Regex("^(?:(?:set|start|put|make|create)\\s+)?(?:a\\s+|an\\s+|the\\s+)?timer\\s+(?:for|of)\\s+(.+)$", I),
        Regex("^(?:set|start|put|make|create)\\s+(?:a\\s+|an\\s+)?(.+?)\\s+timer$", I),
    )
    private val NUMBER_WORDS = mapOf(
        "a" to 1, "an" to 1, "one" to 1, "two" to 2, "three" to 3, "four" to 4, "five" to 5, "six" to 6, "seven" to 7,
        "eight" to 8, "nine" to 9, "ten" to 10, "fifteen" to 15, "twenty" to 20, "thirty" to 30, "forty" to 40,
        "forty five" to 45, "fifty" to 50, "sixty" to 60, "ninety" to 90,
    )
    private val DURATION_PART = Regex(
        "(\\d+(?:\\.\\d+)?|forty five|[a-z]+)[\\s-]*(hours?|hrs?|h|minutes?|mins?|m|seconds?|secs?|s)\\b",
        I,
    )

    internal fun parseDuration(raw: String): Int? {
        var s = raw.lowercase().trim()
        var total = 0.0
        if (Regex("\\bhalf an hour\\b").containsMatchIn(s)) { total += 1800; s = s.replace("half an hour", " ") }
        if (Regex("\\band a half\\b").containsMatchIn(s)) {
            // "an hour and a half" / "two and a half minutes": half of whichever unit is named.
            val unit = Regex("(hour|minute|min)").find(s)?.value
            total += if (unit == "hour") 1800 else 30
            s = s.replace("and a half", " ")
        }
        var matchedAll = s.replace(Regex("\\band\\b"), " ")
        for (m in DURATION_PART.findAll(s)) {
            val n = m.groupValues[1].toDoubleOrNull() ?: NUMBER_WORDS[m.groupValues[1].lowercase()]?.toDouble() ?: return null
            val u = m.groupValues[2].lowercase()
            total += n * when { u.startsWith("h") -> 3600; u.startsWith("m") -> 60; else -> 1 }
            matchedAll = matchedAll.replace(m.value, " ")
        }
        // Anything left over means we did not really understand the sentence.
        if (matchedAll.isNotBlank()) return null
        val secs = total.toInt()
        return secs.takeIf { it in 1..(24 * 3600) }
    }

    private fun timer(t: String): OfflineCommand? {
        for (f in TIMER_FORMS) {
            val m = f.matchEntire(t) ?: continue
            return parseDuration(m.groupValues[1])?.let { OfflineCommand.Timer(it) }
        }
        return null
    }

    private val ALARM_FORMS = listOf(
        Regex("^(?:set|create|make|put|add)\\s+(?:an?\\s+|the\\s+)?alarm\\s+(?:for|at)\\s+(.+)$", I),
        Regex("^wake\\s+me\\s+(?:up\\s+)?at\\s+(.+)$", I),
        Regex("^alarm\\s+(?:for|at)\\s+(.+)$", I),
    )
    private val CLOCK = Regex(
        "^(\\d{1,2})(?:\\s*[:.]\\s*(\\d{2})|\\s+(\\d{2}))?\\s*(a\\.?\\s?m\\.?|p\\.?\\s?m\\.?|o'?clock)?" +
            "(?:\\s+(?:in the\\s+|at\\s+)?(morning|afternoon|evening|night|tonight))?$",
        I,
    )

    internal fun parseClock(raw: String): OfflineCommand.Alarm? {
        val m = CLOCK.matchEntire(raw.trim()) ?: return null
        val hour = m.groupValues[1].toInt()
        val minute = (m.groupValues[2].ifEmpty { m.groupValues[3] }).ifEmpty { "0" }.toInt()
        if (minute > 59 || hour > 23) return null
        val mer = m.groupValues[4].lowercase().replace(".", "").replace(" ", "")
        val part = m.groupValues[5].lowercase()
        val pm: Boolean? = when {
            hour > 12 || hour == 0 -> null // already 24-hour
            mer == "am" || part == "morning" -> false
            mer == "pm" || part in setOf("afternoon", "evening", "night", "tonight") -> true
            else -> null
        }
        val hour24 = when {
            hour > 12 || hour == 0 -> hour
            pm == true -> if (hour == 12) 12 else hour + 12
            pm == false -> if (hour == 12) 0 else hour
            else -> hour
        }
        val ambiguous = pm == null && hour in 1..12
        return OfflineCommand.Alarm(hour24, minute, if (ambiguous) null else hour24 >= 12)
    }

    private fun alarm(t: String): OfflineCommand? {
        for (f in ALARM_FORMS) {
            val m = f.matchEntire(t) ?: continue
            return parseClock(m.groupValues[1])
        }
        return null
    }

    private const val TRACK = "(?:\\s+(?:the|this|that))?(?:\\s+(?:music|song|track|playback|video|audio))?"
    private val MEDIA_FORMS = listOf(
        Regex("^(?:pause|stop)$TRACK$", I) to "pause",
        Regex("^(?:play|resume|continue|unpause)$TRACK$", I) to "play",
        Regex("^(?:next|skip)$TRACK$", I) to "next",
        Regex("^(?:play\\s+)?(?:the\\s+)?next(?:\\s+(?:song|track|one))$", I) to "next",
        Regex("^(?:previous|last)$TRACK$", I) to "previous",
        Regex("^(?:play\\s+)?(?:the\\s+)?(?:previous|last)(?:\\s+(?:song|track|one))$", I) to "previous",
        Regex("^go\\s+back(?:\\s+a\\s+(?:song|track))?$", I) to "previous",
    )

    private fun media(t: String): OfflineCommand? =
        MEDIA_FORMS.firstOrNull { it.first.matches(t) }?.let { OfflineCommand.Media(it.second) }

    private val PLAY = Regex("^(?:play|put on|listen to)\\s+(.+?)(?:\\s+(?:on|in|with|using|from)\\s+(spotify|youtube music|youtube|yt music|echo|gaana|jiosaavn|saavn|wynk|apple music|amazon music))?$", I)

    private fun play(t: String): OfflineCommand? {
        val m = PLAY.matchEntire(t) ?: return null
        val query = Regex("^(?:the\\s+song\\s+|the\\s+album\\s+|some\\s+|a\\s+song\\s+(?:called\\s+)?|songs\\s+(?:by|from)\\s+)", I).replaceFirst(m.groupValues[1].trim(), "").trim()
        if (query.isEmpty() || query.split(' ').size > 10) return null
        // "play a game with me", "play it again": requests for the model, not the music app.
        if (Regex("^(?:a game|games?|with|it|that|this|along|the role|chess|a (?:quiz|trick))\\b", I).containsMatchIn(query)) return null
        return OfflineCommand.Play(query, m.groupValues[2].lowercase().ifEmpty { null })
    }

    private val SWITCHES = listOf(
        Triple(Regex("blue\\s?tooth", I), "bluetooth", "Bluetooth"),
        Triple(Regex("wi-?\\s?fi", I), "wifi", "Wi-Fi"),
        Triple(Regex("(?:mobile |cellular )?data|internet", I), "mobile_data", "Mobile data"),
        Triple(Regex("(?:air\\s?plane|flight)(?: mode)?", I), "airplane_mode", "Airplane mode"),
        Triple(Regex("do not disturb|dnd|silent mode", I), "do_not_disturb", "Do Not Disturb"),
        Triple(Regex("dark (?:mode|theme)|night mode", I), "dark_mode", "Dark theme"),
        Triple(Regex("location|gps", I), "location", "Location"),
        Triple(Regex("battery saver|power sav(?:er|ing)(?: mode)?", I), "battery_saver", "Battery saver"),
    )
    private val SWITCH_FORMS = listOf(
        Regex("^(?:turn|switch|put)\\s+(on|off)\\s+(?:the\\s+|my\\s+)?(.+)$", I) to (1 to 2),
        Regex("^(?:turn|switch|put)\\s+(?:the\\s+|my\\s+)?(.+?)\\s+(on|off)$", I) to (2 to 1),
        Regex("^(enable|disable)\\s+(?:the\\s+|my\\s+)?(.+)$", I) to (1 to 2),
        Regex("^(.+?)\\s+(on|off)$", I) to (2 to 1),
    )

    private fun toggle(t: String): OfflineCommand? {
        for ((form, groups) in SWITCH_FORMS) {
            val m = form.matchEntire(t) ?: continue
            val word = m.groupValues[groups.first].lowercase()
            val what = m.groupValues[groups.second].trim()
            val hit = SWITCHES.firstOrNull { it.first.matches(what) } ?: continue
            return OfflineCommand.Toggle(hit.second, hit.third, word == "on" || word == "enable")
        }
        return null
    }

    private val CONNECT = Regex("^(?:connect|pair)(?:\\s+(?:to|with|up))?\\s+(?:my\\s+|the\\s+)?(.+)$", I)

    private fun bluetooth(t: String): OfflineCommand? {
        val what = CONNECT.matchEntire(t)?.groupValues?.get(1)?.trim() ?: return null
        // "connect to the wifi" / "connect me to support" are not Bluetooth devices.
        if (Regex("^(?:wi-?\\s?fi|the internet|internet|vpn|hotspot|me\\b|us\\b)", I).containsMatchIn(what) || what.split(' ').size > 5) return null
        val device = Regex("^(?:blue\\s?tooth)$|^(?:blue\\s?tooth\\s+)", I).replace(what, "").trim()
        return OfflineCommand.ConnectBluetooth(device)
    }

    private val VOLUME_SET = Regex("^(?:set|turn|put|make)\\s+(?:the\\s+)?volume\\s+(?:to|at)\\s+(\\d{1,3})(?:\\s*(?:%|percent))?$|^volume\\s+(?:to\\s+)?(\\d{1,3})(?:\\s*(?:%|percent))?$", I)
    private val VOLUME_UP = Regex("^(?:(?:turn|put)\\s+)?(?:the\\s+)?volume\\s+up$|^(?:turn|put)\\s+(?:it|the volume|the music)\\s+up$|^turn\\s+up\\s+(?:the\\s+)?(?:volume|music)$|^(?:louder|increase (?:the )?volume|raise (?:the )?volume)$", I)
    private val VOLUME_DOWN = Regex("^(?:(?:turn|put)\\s+)?(?:the\\s+)?volume\\s+down$|^(?:turn|put)\\s+(?:it|the volume|the music)\\s+down$|^turn\\s+down\\s+(?:the\\s+)?(?:volume|music)$|^(?:quieter|softer|lower (?:the )?volume|reduce (?:the )?volume|decrease (?:the )?volume)$", I)
    private val VOLUME_MUTE = Regex("^(?:mute|mute (?:the )?(?:volume|music|sound|phone)|volume (?:off|zero))$", I)
    private val VOLUME_MAX = Regex("^(?:(?:full|max|maximum) volume|volume (?:full|max|maximum)|(?:turn|put) (?:the )?volume (?:all the way|to (?:the )?max(?:imum)?|full))$", I)

    private fun volume(t: String): OfflineCommand? {
        VOLUME_SET.matchEntire(t)?.let { m ->
            val level = (m.groupValues[1].ifEmpty { m.groupValues[2] }).toIntOrNull() ?: return null
            return if (level in 0..100) OfflineCommand.Volume(level, null) else null
        }
        return when {
            VOLUME_UP.matches(t) -> OfflineCommand.Volume(null, 15)
            VOLUME_DOWN.matches(t) -> OfflineCommand.Volume(null, -15)
            VOLUME_MUTE.matches(t) -> OfflineCommand.Volume(0, null)
            VOLUME_MAX.matches(t) -> OfflineCommand.Volume(100, null)
            else -> null
        }
    }

    private val OPEN = Regex("^(?:open|launch|start|go to)\\s+(?:up\\s+)?(?:the\\s+|my\\s+)?(.+?)(?:\\s+app(?:lication)?)?$", I)

    private fun openApp(t: String): OfflineCommand? {
        val name = OPEN.matchEntire(t)?.groupValues?.get(1)?.trim() ?: return null
        // An app name is short; a long tail ("open the door for the delivery guy") is a sentence for the model.
        if (name.isEmpty() || name.split(' ').size > 3) return null
        return OfflineCommand.OpenApp(name)
    }
}

/**
 * Picks the contact the user meant from the names in the address book. Pure, so it is tested.
 * Speech gives "dad" where the book says "Dad ❤️" or "Appa", and "rahul" where it says
 * "Rahul Sharma (office)"; a wrong pick places a real call, so ties are reported, not guessed.
 */
object ContactMatcher {
    /** Family words people say versus what they saved. Only tried when the plain word finds nobody. */
    private val RELATIVES = listOf(
        setOf("dad", "daddy", "father", "papa", "pappa", "appa", "baba", "abba", "pa", "pop", "pops", "nanna", "achan", "bapu"),
        setOf("mom", "mum", "mommy", "mummy", "mother", "mama", "mamma", "amma", "ma", "ammi", "aai", "maa"),
        setOf("wife", "wifey", "missus"),
        setOf("husband", "hubby"),
        setOf("grandma", "grandmother", "granny", "nana", "nani", "dadi", "paati", "ammamma"),
        setOf("grandpa", "grandfather", "granddad", "thatha", "dada", "nanaji"),
        setOf("brother", "bro", "anna", "bhai", "bhaiya"),
        setOf("sister", "sis", "akka", "didi"),
    )

    fun normalize(s: String): String =
        java.text.Normalizer.normalize(s.lowercase(), java.text.Normalizer.Form.NFD)
            .replace(Regex("\\p{M}+"), "")
            .replace(Regex("[^\\p{L}\\p{Nd} ]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

    /** 0 = no match. Higher is better: 100 exact, 80 every word present, 60 word prefixes, 40 one typo per word. */
    fun score(spoken: String, contactName: String): Int {
        val q = normalize(spoken)
        val c = normalize(contactName)
        if (q.isEmpty() || c.isEmpty()) return 0
        if (q == c) return 100
        val qt = q.split(' ')
        val ct = c.split(' ')
        // Fewer leftover words in the contact's name = closer ("rahul" prefers "Rahul" over "Rahul Sharma Office").
        val extra = (ct.size - qt.size).coerceIn(0, 9)
        if (qt.all { it in ct }) return 80 - extra
        if (qt.all { w -> ct.any { it.startsWith(w) } } && qt.all { it.length >= 3 }) return 60 - extra
        if (qt.all { w -> ct.any { near(w, it) } }) return 40 - extra
        return 0
    }

    /** Below this a match rests on a near-spelling ("mark" ~ "Mary"): good enough to offer, not to act on unasked. */
    const val SURE = 50

    /** Indices of the best-scoring names (several = a tie the user must settle). */
    fun best(spoken: String, names: List<String>): List<Int> {
        val direct = pick(listOf(spoken), names)
        if (direct.isNotEmpty()) return direct
        val word = normalize(spoken)
        val family = RELATIVES.firstOrNull { word in it } ?: return emptyList()
        return pick(family.toList(), names)
    }

    private fun pick(spoken: List<String>, names: List<String>): List<Int> {
        val scores = names.map { n -> spoken.maxOf { score(it, n) } }
        val top = scores.maxOrNull() ?: 0
        if (top == 0) return emptyList()
        return scores.indices.filter { scores[it] == top }
    }

    /** One edit apart, for words long enough that one edit is a slip and not another name. */
    private fun near(a: String, b: String): Boolean {
        if (a == b) return true
        if (a.length < 4 || b.length < 4 || kotlin.math.abs(a.length - b.length) > 1) return false
        var i = 0
        var j = 0
        var edits = 0
        while (i < a.length && j < b.length) {
            if (a[i] == b[j]) { i++; j++; continue }
            if (++edits > 1) return false
            when {
                a.length > b.length -> i++
                a.length < b.length -> j++
                else -> { i++; j++ }
            }
        }
        return edits + (a.length - i) + (b.length - j) <= 1
    }
}

/** The user's own names for people ("macha" -> "Karthik R"), kept as one small string in Prefs. Pure. */
object Nicknames {
    fun parse(stored: String): Map<String, String> =
        stored.lineSequence().mapNotNull { line ->
            val (nick, contact) = line.split('\t').takeIf { it.size == 2 } ?: return@mapNotNull null
            if (nick.isBlank() || contact.isBlank()) null else nick to contact
        }.toMap(LinkedHashMap())

    fun with(stored: String, nick: String, contact: String): String =
        format(parse(stored).toMutableMap().also { it[ContactMatcher.normalize(nick)] = contact.trim() })

    fun without(stored: String, nick: String): String =
        format(parse(stored).toMutableMap().also { it.remove(ContactMatcher.normalize(nick)) })

    /** The saved contact name for a spoken nickname, or null. */
    fun resolve(stored: String, spoken: String): String? = parse(stored)[ContactMatcher.normalize(spoken)]

    private fun format(m: Map<String, String>) = m.entries.joinToString("\n") { "${it.key}\t${it.value}" }
}
