package com.meetdheeran.prism.island

import android.app.ActivityOptions
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withTimeoutOrNull

/** One of a notification's own buttons ("Pause", "+1 min", "Hang up"), pressed by sending its [intent]. */
data class NoteAction(val title: String, val intent: PendingIntent)

/** Fires a notification's intent as if it was tapped in the shade. False when the app has withdrawn it. */
internal fun PendingIntent.press(ctx: Context, fill: Intent? = null): Boolean = runCatching {
    if (Build.VERSION.SDK_INT >= 34) {
        // From Android 14 the sender has to say that the tap may open an activity.
        val opts = ActivityOptions.makeBasic().setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
        send(ctx, 0, fill, null, null, null, opts.toBundle())
    } else send(ctx, 0, fill)
}.isSuccess

// ------------------------------------------------------------------ calls

/** What the open call card shows. */
data class CallUi(
    val ringing: Boolean = false,
    val muted: Boolean = false,
    val speaker: Boolean = false,
    /** Why the last button didn't work, if it didn't. */
    val note: String = "",
)

/** Finds a call button among the notification's own, by its label. */
internal object CallButtons {
    private val HANG_UP = Regex("\\b(hang ?up|end( call)?|disconnect|leave|decline|reject|dismiss)\\b", RegexOption.IGNORE_CASE)
    private val ANSWER = Regex("\\b(answer|accept)\\b", RegexOption.IGNORE_CASE)
    private val MUTE = Regex("\\b(un)?mute\\b", RegexOption.IGNORE_CASE)
    private val SPEAKER = Regex("\\bspeaker(phone)?\\b", RegexOption.IGNORE_CASE)

    fun hangUp(titles: List<String>) = titles.indexOfFirst { HANG_UP.containsMatchIn(it) }
    fun answer(titles: List<String>) = titles.indexOfFirst { ANSWER.containsMatchIn(it) }
    fun mute(titles: List<String>) = titles.indexOfFirst { MUTE.containsMatchIn(it) }
    fun speaker(titles: List<String>) = titles.indexOfFirst { SPEAKER.containsMatchIn(it) }
}

// ------------------------------------------------------------------ navigation

/** A navigation notification, taken apart. Anything the app didn't say is blank. */
data class NavInfo(val distance: String, val instruction: String, val arrival: String) {
    companion object {
        // "200 m", "1.2 km", "0,5 mi", "500 ft": the unit must end there, so "5 min" is not five metres.
        private val DISTANCE = Regex("(?<![\\d.,])\\d+(?:[.,]\\d+)?\\s?(?:km|mi|m|ft|yd)\\b(?!\\s*/)", RegexOption.IGNORE_CASE)
        private val CLOCK = Regex("\\b\\d{1,2}[:.]\\d{2}(?:\\s?[ap]\\.?m\\.?)?", RegexOption.IGNORE_CASE)
        private val DURATION = Regex("\\b\\d+\\s?(?:min|hr|h)\\b", RegexOption.IGNORE_CASE)
        private val EDGES = charArrayOf(' ', '-', '\u2013', '\u2014', '\u00B7', ',', ':')

        /** Maps apps put the next turn in the title and text, and the trip ("12 min · 5 km · 14:32 ETA") in the sub text. */
        fun parse(title: String, text: String, sub: String): NavInfo {
            fun isTrip(s: String) = DURATION.containsMatchIn(s) || CLOCK.containsMatchIn(s)
            val trip = listOf(sub, text, title).firstOrNull { it.isNotBlank() && isTrip(it) }.orEmpty()
            val turn = listOf(title, text).filter { it.isNotBlank() && it != trip }
            val distance = turn.firstNotNullOfOrNull { DISTANCE.find(it)?.value }.orEmpty()
            val said = turn.map { (if (distance.isEmpty()) it else it.replaceFirst(distance, "")).trim(*EDGES) }.filter { it.isNotBlank() }
            return NavInfo(distance, said.joinToString(" \u00B7 "), trip.trim(*EDGES))
        }
    }
}

// ------------------------------------------------------------------ replies

/** How to answer a notification: its reply button and what the app suggests saying. */
class ReplyTo(val intent: PendingIntent, val inputs: Array<android.app.RemoteInput>, val choices: List<String>)

/** Answering a notification in the island. Voice is always shown before it goes; a quick reply goes on its tap. */
data class Reply(val item: ShadeItem, val phase: Phase = Phase.CHOOSE, val text: String = "", val level: Float = 0f) {
    enum class Phase { CHOOSE, LISTENING, WORKING, REVIEW, SENT, FAILED }

    val choices: List<String> get() = quickReplies(item.reply?.choices.orEmpty())

    companion object {
        private val DEFAULTS = listOf("OK", "On my way", "Call you later")

        /** The app's own suggestions first, topped up to three with everyday ones. */
        fun quickReplies(suggested: List<String>): List<String> =
            (suggested.map { it.trim() }.filter { it.isNotEmpty() && it.length <= 24 } + DEFAULTS).distinctBy { it.lowercase() }.take(3)
    }
}

// ------------------------------------------------------------------ yes or no

/**
 * A yes/no question on the island ("Send this text to Mom?"), for commands that must not go out unseen. Whoever asks
 * waits in [ask]; being cancelled, timing out or a newer question all count as no.
 */
object IslandConfirm {
    class Question(val text: String, internal val gate: CompletableDeferred<Boolean>) {
        /** "Send this text to Mom?" and, under it, the message itself. */
        val title: String get() = text.substringBefore("\n\n").trim()
        val body: String get() = text.substringAfter("\n\n", "").trim()
        val yesLabel: String get() = yesLabel(title)
    }

    private val _question = MutableStateFlow<Question?>(null)
    val question: StateFlow<Question?> = _question

    /** The island is running, so a question would be seen. */
    @Volatile var available = false
        internal set

    suspend fun ask(text: String, timeoutMs: Long = 60_000): Boolean {
        val q = Question(text, CompletableDeferred())
        _question.value?.gate?.complete(false)
        _question.value = q
        return try {
            withTimeoutOrNull(timeoutMs) { q.gate.await() } ?: false
        } finally {
            _question.compareAndSet(q, null)
        }
    }

    /** Answers [q] itself, never a newer question that took its place under the finger. */
    fun answer(q: Question, yes: Boolean) { q.gate.complete(yes) }

    /** The button says what it does. */
    internal fun yesLabel(title: String): String {
        val last = title.split(Regex("(?<=[.!?])\\s+")).last()
        val verb = last.substringBefore(' ').lowercase().replaceFirstChar { it.uppercase() }
        return if (verb in setOf("Send", "Call", "Delete", "Share", "Reply", "Post")) verb else "Yes"
    }
}

// ------------------------------------------------------------------ silent, vibrate, do not disturb

internal enum class Ringer { SILENT, VIBRATE, NORMAL }

internal data class SoundMode(val ringer: Ringer, val dnd: Boolean) {
    /** What to say about going from this mode to [now]; Do Not Disturb wins, since it moves the ringer along with it. */
    fun popFor(now: SoundMode): Pair<IslandEvent.Kind, String>? = when {
        now.dnd != dnd -> IslandEvent.Kind.DND to (if (now.dnd) "Do Not Disturb on" else "Do Not Disturb off")
        now.ringer != ringer -> when (now.ringer) {
            Ringer.SILENT -> IslandEvent.Kind.SILENT to "Silent"
            Ringer.VIBRATE -> IslandEvent.Kind.VIBRATE to "Vibrate"
            Ringer.NORMAL -> IslandEvent.Kind.RING to "Ring"
        }
        else -> null
    }
}
