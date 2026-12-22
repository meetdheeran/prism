package com.meetdheeran.prism.island

import android.media.AudioDeviceInfo
import android.media.AudioManager
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.CallEnd
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.HourglassBottom
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.Navigation
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.meetdheeran.prism.ui.motion.pressable
import com.meetdheeran.prism.ui.theme.Appearance
import com.meetdheeran.prism.ui.theme.NothingPalette
import com.meetdheeran.prism.ui.theme.PrismTypography

/** What the buttons on the island's cards do; the service carries them out. */
interface IslandCardActions {
    fun hangUp(a: LiveActivity) = Unit
    fun answer(a: LiveActivity) = Unit
    fun mute(a: LiveActivity) = Unit
    fun speaker(a: LiveActivity) = Unit
    /** One of the notification's own buttons (a timer's Pause, +1 min). */
    fun press(a: LiveActivity, action: NoteAction) = Unit
    fun closeLive() = Unit
    fun output(np: NowPlaying) = Unit
    fun reply(n: ShadeItem) = Unit
    /** A quick reply: sent on the tap. */
    fun replyWith(text: String) = Unit
    fun replySpeak() = Unit
    /** Send what was heard. */
    fun replySend() = Unit
    fun replyClose() = Unit
    fun confirm(q: IslandConfirm.Question, yes: Boolean) = Unit

    companion object { val None = object : IslandCardActions {} }
}

/** The Nothing look writes its labels in capitals. */
private fun label(s: String) = if (Appearance.nothing) s.uppercase() else s

/** How tall each open card is, below the camera. */
internal fun liveCardHeight(a: LiveActivity, call: CallUi): Dp = when (a.kind) {
    LiveActivity.Kind.CALL -> if (call.note.isBlank()) 126.dp else 146.dp
    LiveActivity.Kind.TIMER -> if (timerButtons(a).isEmpty()) 68.dp else 116.dp
    else -> 88.dp
}

internal fun replyCardHeight(r: Reply): Dp = if (r.phase == Reply.Phase.CHOOSE || r.phase == Reply.Phase.REVIEW) 132.dp else 92.dp

internal fun confirmCardHeight(q: IslandConfirm.Question): Dp =
    if (q.body.isBlank()) 116.dp else 122.dp + 18.dp * (q.body.lines().sumOf { 1 + it.length / 42 }).coerceIn(1, 4)

private fun timerButtons(a: LiveActivity) = a.actions.take(3)

@Composable
internal fun LiveCard(a: LiveActivity, call: CallUi, on: IslandCardActions) = when (a.kind) {
    LiveActivity.Kind.CALL -> CallCard(a, call, on)
    LiveActivity.Kind.TIMER -> TimerCard(a, on)
    else -> NavCard(a)
}

/** A round or wide pill button. [filled]: its colour; otherwise an outline. [message]: shown as it will be sent. */
@Composable
private fun CardButton(text: String, modifier: Modifier = Modifier, filled: Color? = null, message: Boolean = false, onClick: () -> Unit) {
    val shape = RoundedCornerShape(50)
    Box(
        modifier.height(38.dp).clip(shape)
            .then(if (filled != null) Modifier.background(filled) else Modifier.border(1.dp, Color.White.copy(alpha = 0.3f), shape))
            .pressable(onClick = onClick).padding(horizontal = 6.dp),
        contentAlignment = Alignment.Center,
    ) { Text(if (message) text else label(text), style = if (message) PrismTypography.labelMedium else PrismTypography.labelLarge, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis) }
}

@Composable
private fun CallKey(icon: ImageVector, name: String, modifier: Modifier, fill: Color, ink: Color = Color.White, onClick: () -> Unit) {
    Box(modifier.height(48.dp).clip(RoundedCornerShape(50)).background(fill).pressable(onClick = onClick), contentAlignment = Alignment.Center) {
        Icon(icon, name, tint = ink, modifier = Modifier.size(23.dp))
    }
}

/** A call: who, how long, and Mute, Speaker and Hang up — or Decline and Answer while it rings. */
@Composable
private fun CallCard(a: LiveActivity, c: CallUi, on: IslandCardActions) {
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(38.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.12f)), contentAlignment = Alignment.Center) {
                val photo = a.picture
                if (photo != null) Image(photo.asImageBitmap(), null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                else Icon(Icons.Rounded.Call, null, tint = Ink.good, modifier = Modifier.size(19.dp))
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(a.title.ifBlank { "Call" }, style = PrismTypography.titleSmall, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val line = a.text.ifBlank { if (c.ringing) "Incoming call" else "On a call" }
                Text(line, style = PrismTypography.bodySmall, color = Ink.secondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (!c.ringing && a.whenMs > 0) { Spacer(Modifier.width(8.dp)); Elapsed(a.whenMs) }
        }
        if (c.note.isNotBlank()) {
            Spacer(Modifier.height(4.dp))
            Text(c.note, style = PrismTypography.labelSmall, color = Ink.bad, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Spacer(Modifier.weight(1f))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            val quiet = Color.White.copy(alpha = 0.14f)
            val red = if (Appearance.nothing) NothingPalette.Red else Color(0xFFFF453A)
            if (c.ringing) {
                CallKey(Icons.Rounded.CallEnd, "Decline", Modifier.weight(1f), red) { on.hangUp(a) }
                if (Appearance.nothing) CallKey(Icons.Rounded.Call, "Answer", Modifier.weight(1f), Color.White, Color.Black) { on.answer(a) }
                else CallKey(Icons.Rounded.Call, "Answer", Modifier.weight(1f), Color(0xFF30D158)) { on.answer(a) }
            } else {
                // On is white, like the iPhone's call buttons.
                CallKey(if (c.muted) Icons.Rounded.MicOff else Icons.Rounded.Mic, if (c.muted) "Unmute" else "Mute", Modifier.weight(1f), if (c.muted) Color.White else quiet, if (c.muted) Color.Black else Color.White) { on.mute(a) }
                CallKey(Icons.AutoMirrored.Rounded.VolumeUp, if (c.speaker) "Speaker off" else "Speaker on", Modifier.weight(1f), if (c.speaker) Color.White else quiet, if (c.speaker) Color.Black else Color.White) { on.speaker(a) }
                CallKey(Icons.Rounded.CallEnd, "Hang up", Modifier.weight(1f), red) { on.hangUp(a) }
            }
        }
    }
}

/** A timer or stopwatch: its time, large, and the clock app's own buttons (Pause, +1 min, Stop). */
@Composable
private fun TimerCard(a: LiveActivity, on: IslandCardActions) {
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 12.dp)) {
        Row(Modifier.height(44.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.HourglassBottom, null, tint = Ink.warm, modifier = Modifier.size(22.dp))
            Spacer(Modifier.width(12.dp))
            val running = a.chronometerBase > 0
            val name = a.title.ifBlank { a.text }.ifBlank { if (a.countDown) "Timer" else "Clock" }
            Column(Modifier.weight(1f)) {
                Text(name, style = PrismTypography.titleSmall, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val more = if (running) a.text.takeIf { it != name }.orEmpty() else "Paused"
                if (more.isNotBlank()) Text(more, style = PrismTypography.bodySmall, color = Ink.secondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (running) { Spacer(Modifier.width(8.dp)); Chrono(a.chronometerBase, a.countDown, PrismTypography.headlineMedium) }
        }
        val buttons = timerButtons(a)
        if (buttons.isNotEmpty()) {
            Spacer(Modifier.weight(1f))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                buttons.forEach { b -> CardButton(b.title, Modifier.weight(1f)) { on.press(a, b) } }
            }
        }
    }
}

/** The next turn: its arrow, how far, what to do, and when you'll be there. */
@Composable
private fun NavCard(a: LiveActivity) {
    val nav = remember(a.title, a.text, a.subText) { NavInfo.parse(a.title, a.text, a.subText) }
    Row(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(54.dp).clip(RoundedCornerShape(16.dp)).background(Color.White.copy(alpha = 0.12f)), contentAlignment = Alignment.Center) { TurnArrow(a, 38.dp) }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            if (nav.distance.isNotBlank()) Text(nav.distance, style = PrismTypography.titleLarge, color = Color.White, maxLines = 1)
            Text(
                nav.instruction.ifBlank { "Navigating" }, style = PrismTypography.bodyMedium, color = if (nav.distance.isBlank()) Color.White else Ink.secondary,
                maxLines = if (nav.distance.isBlank()) 2 else 1, overflow = TextOverflow.Ellipsis,
            )
            if (nav.arrival.isNotBlank()) Text(nav.arrival, style = PrismTypography.labelSmall, color = Ink.good, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** The map app's own arrow for the next turn, or a plain one when it doesn't give any. */
@Composable
internal fun TurnArrow(a: LiveActivity, size: Dp) {
    val arrow = a.picture
    if (arrow != null) Image(arrow.asImageBitmap(), null, contentScale = ContentScale.Fit, modifier = Modifier.size(size))
    else Icon(Icons.Rounded.Navigation, null, tint = Ink.warm, modifier = Modifier.size(size * 0.8f))
}

/** Answering a message: quick replies and a microphone; what was said is shown before it goes. */
@Composable
internal fun ReplyCard(r: Reply, on: IslandCardActions) {
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 12.dp)) {
        val who = r.item.title.ifBlank { r.item.appLabel }
        Text(label("Reply to $who \u00B7 ${r.item.appLabel}"), style = PrismTypography.labelSmall, color = Ink.secondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.height(4.dp))
        when (r.phase) {
            Reply.Phase.CHOOSE, Reply.Phase.REVIEW -> {
                val review = r.phase == Reply.Phase.REVIEW
                Text(
                    if (review) r.text else r.item.text, style = PrismTypography.bodyMedium, color = Color.White,
                    maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (review) {
                        CardButton("Say again", Modifier.weight(1f)) { on.replySpeak() }
                        CardButton("Send", Modifier.weight(1f), if (Appearance.nothing) NothingPalette.Red else Color(0xFF30D158)) { on.replySend() }
                    } else {
                        // Wider for longer words, so "Call you later" isn't cut while "OK" has room to spare.
                        r.choices.forEach { c -> CardButton(c, Modifier.weight(c.length + 4f), message = true) { on.replyWith(c) } }
                        Box(
                            Modifier.size(38.dp).clip(CircleShape).background(if (Appearance.nothing) NothingPalette.Red else Color(0xFF0A84FF)).pressable { on.replySpeak() },
                            contentAlignment = Alignment.Center,
                        ) { Icon(Icons.Rounded.Mic, "Say a reply", tint = Color.White, modifier = Modifier.size(20.dp)) }
                    }
                }
            }
            Reply.Phase.LISTENING, Reply.Phase.WORKING -> {
                val hint = if (r.phase == Reply.Phase.LISTENING) "Listening" else "Writing it down"
                Text(r.text.ifBlank { label(hint) }, style = PrismTypography.bodyMedium, color = if (r.text.isBlank()) Ink.secondary else Color.White, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                DotBar(null, Ink.cyan, Modifier.width(70.dp))
            }
            Reply.Phase.SENT -> Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Check, null, tint = Ink.good, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(r.text, style = PrismTypography.bodyMedium, color = Color.White, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            Reply.Phase.FAILED -> Text(r.text, style = PrismTypography.bodyMedium, color = Ink.bad, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** "Send this text to Mom?" with the message itself. Nothing goes without the tap. */
@Composable
internal fun ConfirmCard(q: IslandConfirm.Question, on: IslandCardActions) {
    Column(Modifier.fillMaxSize().padding(horizontal = 18.dp, vertical = 14.dp)) {
        Text(q.title, style = PrismTypography.titleSmall, color = Color.White, maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (q.body.isNotBlank()) {
            Spacer(Modifier.height(4.dp))
            Text(q.body, style = PrismTypography.bodyMedium, color = Ink.secondary, maxLines = 4, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        } else Spacer(Modifier.weight(1f))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            CardButton("No", Modifier.weight(1f)) { on.confirm(q, false) }
            CardButton(q.yesLabel, Modifier.weight(1f), if (Appearance.nothing) NothingPalette.Red else Color(0xFF30D158)) { on.confirm(q, true) }
        }
    }
}

/** On the music card: where it plays (headphones or the phone). Tap to change it. */
@Composable
internal fun OutputKey(np: NowPlaying, on: IslandCardActions) {
    val ctx = LocalContext.current
    val away = remember(np) {
        runCatching {
            ctx.getSystemService(AudioManager::class.java).getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
                it.type in setOf(
                    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER,
                    AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_USB_HEADSET,
                )
            }
        }.getOrDefault(false)
    }
    Box(Modifier.size(28.dp).pressable { on.output(np) }, contentAlignment = Alignment.Center) {
        Icon(if (away) Icons.Rounded.Headphones else Icons.Rounded.Smartphone, "Change where it plays", tint = Color.White.copy(alpha = 0.8f), modifier = Modifier.size(17.dp))
    }
}

/** The dots at the island's end; see [Dots]. */
@Composable
internal fun DotRow(d: Dots) {
    Row(horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.CenterVertically) {
        // Fixed colours in every look: they mean what Android's and the iPhone's own dots mean.
        if (d.camera) Dot(Color(0xFF30D158), 6.dp)
        if (d.mic) Dot(Color(0xFFFF9F0A), 6.dp)
        if (d.wake && !d.mic) Dot(Color.White.copy(alpha = 0.45f), 4.dp)
    }
}

@Composable
private fun Dot(c: Color, size: Dp) = Canvas(Modifier.size(size)) { drawCircle(c) }
