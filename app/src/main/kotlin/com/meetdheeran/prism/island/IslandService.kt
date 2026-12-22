package com.meetdheeran.prism.island

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.IBinder
import android.os.SystemClock
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.ui.geometry.Rect
import kotlin.math.roundToInt
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Box
import com.meetdheeran.prism.core.IslandStyle
import com.meetdheeran.prism.shizuku.ShizukuBridge
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.Color
import androidx.core.content.ContextCompat
import com.meetdheeran.prism.MainActivity
import com.meetdheeran.prism.core.AppGraph
import com.meetdheeran.prism.core.Settings
import com.meetdheeran.prism.overlay.BackgroundNotice
import com.meetdheeran.prism.overlay.OverlayHost
import com.meetdheeran.prism.assistant.AssistantLauncher
import com.meetdheeran.prism.ai.Prompts
import com.meetdheeran.prism.ai.Providers
import com.meetdheeran.prism.core.VoiceInputMode
import com.meetdheeran.prism.assistant.Haptics
import com.meetdheeran.prism.assistant.SpeechOutput
import com.meetdheeran.prism.assistant.SpeechState
import com.meetdheeran.prism.assistant.SpeechInput
import com.meetdheeran.prism.ui.motion.LocalTilt
import com.meetdheeran.prism.ui.motion.rememberDeviceTilt
import com.meetdheeran.prism.ui.theme.PrismTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import com.meetdheeran.prism.assistant.AssistantPulse
import com.meetdheeran.prism.agent.Agent
import com.meetdheeran.prism.agent.AgentAccessibilityService
import com.meetdheeran.prism.ui.siri.Phase
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.ensureActive
import android.app.KeyguardManager
import android.app.RemoteInput
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.telecom.TelecomManager
import com.meetdheeran.prism.offline.PhoneCalls
import kotlinx.coroutines.launch

data class BatteryInfo(val percent: Int = -1, val charging: Boolean = false)

/**
 * A face check running in another app (Morse's face unlock), shown on the island without words: scanning, then
 * it's you (ok) or it isn't (fail). Sent as a broadcast: [ACTION_FACE] with extra "state" = scan / ok / fail / off.
 */
enum class FaceScan { OFF, SCANNING, OK, FAIL }

const val ACTION_FACE = "com.meetdheeran.prism.ISLAND_FACE"

/** Where the island is (left, right, bottom in px; all 0 when it isn't over the status bar), sent to Morse. */
const val ACTION_ISLAND_BOUNDS = "com.meetdheeran.prism.ISLAND_BOUNDS"
const val ACTION_ISLAND_BOUNDS_ASK = "com.meetdheeran.prism.ISLAND_BOUNDS_ASK"

private const val MORSE = "com.meetdheeran.morse"

/** In the notch, how far down the island's window reaches below the camera: its tallest card, with room to spare. */
private const val STAGE_DP = 320f
private const val MORSE_KNOCK_TAP = "com.meetdheeran.morse.KNOCK_TAP"

/** A question asked by holding the island, answered right there: listening, thinking, then the answer. */
data class Ask(
    val question: String = "",
    val answer: String = "",
    val phase: Phase = Phase.Listening,
    val level: Float = 0f,
    val error: Boolean = false,
    /** elapsedRealtime when the answer finished (0 while it's still coming). */
    val doneAt: Long = 0L,
)

/** A 3-second pop: low battery, Wi-Fi or Bluetooth connected, a new sound mode. */
data class IslandEvent(val kind: Kind, val text: String, val at: Long) {
    enum class Kind { BATTERY_LOW, WIFI, BLUETOOTH, SILENT, VIBRATE, RING, DND }
}

/** What the island is showing. One "focus" at a time, priority: call > charging bloom > timer/nav > media. */
data class IslandState(
    val media: NowPlaying? = null,
    /** The most important live thing ([activities] first). */
    val activity: LiveActivity? = null,
    /** Everything live right now (calls, navigation, timers, downloads), most important first. */
    val activities: List<LiveActivity> = emptyList(),
    /** Which live thing the person swiped to ("media", "charge" or an activity's key); null: the most important. */
    val focusKey: String? = null,
    /** Plugged in and not yet full: charging is one of the live things, as a dot bar. */
    val chargingLive: Boolean = false,
    /** A question asked by holding the island (see [Ask]). */
    val ask: Ask? = null,
    /** The call, timer or navigation whose card is open (its key). */
    val openKey: String? = null,
    val call: CallUi = CallUi(),
    /** A message being answered in the island (see [Reply]). */
    val reply: Reply? = null,
    /** Holding a message peek answers it (the setting). */
    val canReply: Boolean = true,
    /** A yes/no question that must be answered before something is sent. */
    val confirm: IslandConfirm.Question? = null,
    val dots: Dots = Dots(),
    val battery: BatteryInfo = BatteryInfo(),
    /** elapsedRealtime when the cable went in; the bloom shows for 3 s after. */
    val chargedAt: Long = 0L,
    val expanded: Boolean = false,
    /** Collapsed pill size in dp, derived from the real cutout + user fine-tune. */
    val pillWidthDp: Float = 88f,
    val pillHeightDp: Float = 38f,
    val event: IslandEvent? = null,
    val style: IslandStyle = IslandStyle.PILL,
    /** Snapshot of the screen strip behind the notch (lens style), and the screen rect it covers. */
    val lensBitmap: Bitmap? = null,
    val lensRect: Rect? = null,
    /** A notification sliding out of the island, and when it arrived (elapsedRealtime). */
    val peek: ShadeItem? = null,
    val peekAt: Long = 0L,
    /** The assistant's live phase, from the chat screen or the system session. */
    val ai: Phase = Phase.Idle,
    val aiLevel: Float = 0f,
    /** Keep the pill up even with nothing to show, so it can be tapped or held to talk. */
    val alwaysOn: Boolean = false,
    /** Two things at once → a pill plus a detached bubble, like the iPhone island. */
    val split: Boolean = true,
    /** The phone agent: its current step, a pending OK, or the result it just finished with. */
    val agent: Agent.State = Agent.State(),
    /** The agent's step panel is open (tap on the island while it works). */
    val agentPanel: Boolean = false,
    /** elapsedRealtime of the last unlock; the island plays the Face-ID-style unlock for a moment. */
    val unlockAt: Long = 0L,
    /** Another app's face check (Morse), and when its state last changed. */
    val face: FaceScan = FaceScan.OFF,
    val faceAt: Long = 0L,
    /**
     * In the notch: the island lives in Prism's accessibility service, above the status bar, as a black tab growing
     * out of the top edge around the camera — always there (so it can always be tapped), and taps never reach the
     * status bar. Off (no accessibility switch): the old floating pill under the status bar.
     */
    val notch: Boolean = false,
    /** The real cutout, for the tab (the pill adds the person's fine-tune instead). */
    val cutWidthDp: Float = 64f,
    val cutHeightDp: Float = 28f,
    val landscape: Boolean = false,
    /** Bumped when a timed pop (bloom, event, peek) expires, so the UI re-reads the clock. */
    val tick: Long = 0L,
) {
    val showChargeBloom: Boolean get() = chargedAt > 0 && SystemClock.elapsedRealtime() - chargedAt < 3_000
    val showEvent: Boolean get() = event != null && SystemClock.elapsedRealtime() - event.at < 3_500
    val showPeek: Boolean get() = peek != null && SystemClock.elapsedRealtime() - peekAt < 3_500
    val showAi: Boolean get() = ai != Phase.Idle
    /** The agent's answer stays up for 15 s (long enough to read) unless tapped away. */
    val showAgentResult: Boolean get() = !agent.running && agent.result != null && !agent.resultDismissed && SystemClock.elapsedRealtime() - agent.finishedAt < 15_000
    val showUnlock: Boolean get() = unlockAt > 0 && SystemClock.elapsedRealtime() - unlockAt < 1_700
    /** Scanning shows until the app says otherwise (12 s at most, in case it never does); ok / fail for a moment. */
    val showFace: Boolean get() = face != FaceScan.OFF &&
        SystemClock.elapsedRealtime() - faceAt < (if (face == FaceScan.SCANNING) 12_000 else 1_400)
    /** Cards that close when you tap anywhere else on the screen. */
    val wantsOutsideTaps: Boolean get() = expanded || showAgentResult || (agentPanel && agent.running) || ask != null || openKey != null || reply != null
    val hasContent: Boolean get() = (notch && !landscape) || ask != null || reply != null || confirm != null || dots.camera || dots.mic || activities.isNotEmpty() || chargingLive || showFace || showUnlock || agent.running || showAgentResult || alwaysOn || media != null || activity != null || showChargeBloom || showEvent || showPeek || showAi
}

/** Battery broadcasts as flows. */
class ChargingWatcher(private val ctx: Context) {
    val info = MutableStateFlow(BatteryInfo())
    val connectedAt = MutableStateFlow(0L)
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.action) {
                Intent.ACTION_BATTERY_CHANGED -> {
                    val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                    val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
                    val status = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                    val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
                    info.value = BatteryInfo(if (level >= 0) level * 100 / scale else -1, charging)
                }
                Intent.ACTION_POWER_CONNECTED -> connectedAt.value = SystemClock.elapsedRealtime()
                Intent.ACTION_POWER_DISCONNECTED -> connectedAt.value = 0L
            }
        }
    }

    fun start() {
        val f = IntentFilter().apply { addAction(Intent.ACTION_BATTERY_CHANGED); addAction(Intent.ACTION_POWER_CONNECTED); addAction(Intent.ACTION_POWER_DISCONNECTED) }
        ContextCompat.registerReceiver(ctx, receiver, f, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    fun stop() { runCatching { ctx.unregisterReceiver(receiver) } }
}

/**
 * Foreground service that owns the island overlay. It only adds the window while there is
 * something to show, so an idle phone keeps a plain notch.
 */
class IslandService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var host: OverlayHost? = null
    /** In the notch, the island's touch area (its window there lets touches through; see [params]). */
    private var pad: IslandPad? = null
    private var charging: ChargingWatcher? = null
    private val state = MutableStateFlow(IslandState())
    private val events = MutableStateFlow<IslandEvent?>(null)
    private val peeks = MutableStateFlow<Pair<ShadeItem?, Long>>(null to 0L)
    private var wifiCallback: android.net.ConnectivityManager.NetworkCallback? = null
    private var unlockReceiver: BroadcastReceiver? = null
    private var faceReceiver: BroadcastReceiver? = null
    private var boundsAsk: BroadcastReceiver? = null
    private var panelJob: Job? = null
    /** Whether the window currently asks for taps outside it (only while a closable card is up). */
    private var watchingOutside = false
    private var btReceiver: BroadcastReceiver? = null
    private var collapseJob: Job? = null
    private var sensors: SensorWatch? = null
    private var showing = false
    /** The island is in Prism's accessibility service's window, in the notch (see [IslandState.notch]). */
    private var inNotch = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        BackgroundNotice.start(this)
        if (!OverlayHost.canDrawOverlays(this)) { stopSelf(); return }
        host = OverlayHost(this)
        charging = ChargingWatcher(this).also { it.start() }
        MediaWatcher.start(this)
        val graph = AppGraph.get(this)
        val ch = charging!!
        sensors = SensorWatch(this, scope) { kind, text ->
            scope.launch { if (graph.prefs.current().islandModePops) events.value = IslandEvent(kind, text, SystemClock.elapsedRealtime()) }
        }.also { w ->
            w.start()
            scope.launch {
                combine(w.dots, graph.prefs.settings) { d, s -> if (s.islandDots) d else Dots() }.distinctUntilChanged().collect { d ->
                    state.value = state.value.copy(dots = d)
                    sync()
                }
            }
        }
        IslandConfirm.available = true
        scope.launch {
            IslandConfirm.question.collect { q ->
                state.value = state.value.copy(confirm = q)
                if (q != null) Haptics.click(this@IslandService)
                sync()
                refreshOutsideWatch()
            }
        }
        // Low battery: one pop when crossing 15% while unplugged.
        scope.launch {
            var wasLow = false
            ch.info.collect { b ->
                val low = b.percent in 1..15 && !b.charging
                if (low && !wasLow) events.value = IslandEvent(IslandEvent.Kind.BATTERY_LOW, "Battery low \u00B7 ${b.percent}%", SystemClock.elapsedRealtime())
                wasLow = low
            }
        }
        // Wi-Fi joined (ignore the callback that fires for an already-connected network at registration).
        val startedAt = SystemClock.elapsedRealtime()
        val cm = getSystemService(android.net.ConnectivityManager::class.java)
        wifiCallback = object : android.net.ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: android.net.Network) {
                if (SystemClock.elapsedRealtime() - startedAt > 3_000) events.value = IslandEvent(IslandEvent.Kind.WIFI, "Wi-Fi connected", SystemClock.elapsedRealtime())
            }
        }
        runCatching { cm.registerNetworkCallback(android.net.NetworkRequest.Builder().addTransportType(android.net.NetworkCapabilities.TRANSPORT_WIFI).build(), wifiCallback!!) }
        // Bluetooth device connected.
        btReceiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                @Suppress("DEPRECATION") val dev = i.getParcelableExtra<android.bluetooth.BluetoothDevice>(android.bluetooth.BluetoothDevice.EXTRA_DEVICE)
                val name = runCatching { dev?.name }.getOrNull().orEmpty()
                events.value = IslandEvent(IslandEvent.Kind.BLUETOOTH, if (name.isBlank()) "Bluetooth connected" else "Connected \u00B7 $name", SystemClock.elapsedRealtime())
            }
        }
        // A call Prism muted is over: the microphone goes back on, or the next call would start silent.
        scope.launch {
            PrismNotificationListener.activities.collect { acts ->
                if (mutedByUs && acts.none { it.kind == LiveActivity.Kind.CALL }) {
                    mutedByUs = false
                    runCatching { getSystemService(AudioManager::class.java).isMicrophoneMute = false }
                }
            }
        }
        scope.launch { PrismNotificationListener.peek.collect { peeks.value = it to SystemClock.elapsedRealtime() } }
        state.value = state.value.copy(landscape = resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE)
        // With Prism's accessibility switch on, the island moves into the notch (above the status bar).
        scope.launch { AgentAccessibilityService.connected.collect { on -> rehost(on && AgentAccessibilityService.instance != null) } }
        // Unlocked (face, fingerprint or PIN): play the Face-ID-style unlock on the island. Apps can't
        // draw over the lock screen itself, so this is the first moment the island is visible again.
        unlockReceiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                state.value = state.value.copy(unlockAt = SystemClock.elapsedRealtime())
                sync()
                scope.launch { delay(1_800); state.value = state.value.copy(tick = SystemClock.elapsedRealtime()); sync() }
            }
        }
        registerReceiver(unlockReceiver, IntentFilter(Intent.ACTION_USER_PRESENT))
        // Morse's face unlock: its camera check shows here, small, instead of on its own screen. It's only a
        // picture (the unlocking itself happens in Morse), so any app may send it.
        faceReceiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                val face = when (i.getStringExtra("state")) {
                    "scan" -> FaceScan.SCANNING
                    "ok" -> FaceScan.OK
                    "fail" -> FaceScan.FAIL
                    else -> FaceScan.OFF
                }
                val at = SystemClock.elapsedRealtime()
                state.value = state.value.copy(face = face, faceAt = at)
                sync()
                scope.launch {
                    delay(if (face == FaceScan.SCANNING) 12_100 else 1_500)
                    if (state.value.faceAt == at) {
                        state.value = state.value.copy(face = FaceScan.OFF, tick = SystemClock.elapsedRealtime())
                        sync()
                    }
                }
            }
        }
        ContextCompat.registerReceiver(this, faceReceiver!!, IntentFilter(ACTION_FACE), ContextCompat.RECEIVER_EXPORTED)
        // Morse asks where the island is when it starts (it may have missed the last report).
        boundsAsk = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                sentBounds = IntArray(3)
                reportBounds()
            }
        }
        ContextCompat.registerReceiver(this, boundsAsk!!, IntentFilter(ACTION_ISLAND_BOUNDS_ASK), ContextCompat.RECEIVER_EXPORTED)
        ContextCompat.registerReceiver(this, btReceiver!!, IntentFilter(android.bluetooth.BluetoothDevice.ACTION_ACL_CONNECTED), ContextCompat.RECEIVER_EXPORTED)
        scope.launch {
            combine(graph.prefs.settings, MediaWatcher.now, PrismNotificationListener.activities, ch.info, ch.connectedAt) { s: Settings, np, acts, bat, at ->
                IslandState(
                    media = if (s.islandShowMedia) np else null,
                    activity = liveOnes(acts, s).firstOrNull(),
                    activities = liveOnes(acts, s),
                    chargingLive = s.islandShowCharging && bat.charging && bat.percent in 0..99,
                    battery = bat,
                    chargedAt = if (s.islandShowCharging) at else 0L,
                    pillWidthDp = cutoutWidthDp() + s.islandExtraWidthDp,
                    pillHeightDp = cutoutHeightDp() + s.islandExtraHeightDp,
                    cutWidthDp = cutoutWidthDp(),
                    cutHeightDp = cutoutHeightDp(),
                    style = s.islandStyle,
                    alwaysOn = s.islandShowAssistant,
                    split = s.islandSplit,
                    canReply = s.islandReply,
                ) to s
            }.combine(events) { (st, s), ev -> st.copy(event = ev, lensBitmap = state.value.lensBitmap, lensRect = state.value.lensRect) to s }
            .combine(peeks) { (st, s), (item, at) -> (if (s.islandShowNotifications) st.copy(peek = item, peekAt = at) else st) to s }
            .combine(AssistantPulse.state) { (st, s), ai ->
                // The system session draws its own island panel; don't stack a second pill under it.
                (if (s.islandShowAssistant && !ai.sessionOpen) st.copy(ai = ai.phase, aiLevel = ai.level) else st) to s.islandOffsetDp
            }.combine(Agent.state) { (st, off), agent -> st.copy(agent = agent) to off }
            // Latest: a pop's wait below must not hold back what happens meanwhile (a call ending, the agent asking).
            .collectLatest { (next, offsetDp) ->
                val newOffset = (offsetDp * resources.displayMetrics.density).toInt()
                val offsetChanged = newOffset != offsetPx
                offsetPx = newOffset
                state.value = next.copy(
                    expanded = state.value.expanded && next.media != null,
                    agentPanel = state.value.agentPanel && next.agent.running,
                    unlockAt = state.value.unlockAt,
                    face = state.value.face,
                    faceAt = state.value.faceAt,
                    notch = inNotch,
                    landscape = state.value.landscape,
                    focusKey = state.value.focusKey,
                    ask = state.value.ask,
                    openKey = state.value.openKey?.takeIf { k -> next.activities.any { it.key == k } },
                    call = state.value.call,
                    reply = state.value.reply,
                    confirm = state.value.confirm,
                    dots = state.value.dots,
                )
                if (offsetChanged && showing && !inNotch) { host?.update(params(state.value.wantsOutsideTaps)); watchingOutside = state.value.wantsOutsideTaps }
                sync()
                refreshOutsideWatch()
                if (next.showChargeBloom || next.showEvent || next.showPeek || next.showAgentResult) {
                    delay(if (next.showAgentResult) 15_300 else 3_600)
                    state.value = state.value.copy(tick = SystemClock.elapsedRealtime())
                    sync()
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") { stopSelf(); return START_NOT_STICKY }
        return START_STICKY
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        // Turned sideways the notch is on the side: the idle tab steps away (things with content stay).
        state.value = state.value.copy(landscape = newConfig.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE)
        sync()
    }

    /** Moves the island between the notch (accessibility overlay, above the status bar) and the old floating pill. */
    private fun rehost(notch: Boolean) {
        if (notch == inNotch && host != null) return
        if (showing) hide()
        host?.destroy()
        pad?.hide()
        val svc = if (notch) AgentAccessibilityService.instance else null
        inNotch = svc != null
        host = if (svc != null) OverlayHost(svc, accessibility = true) else OverlayHost(this)
        pad = svc?.let { IslandPad(it, island = { host?.view }, onOutside = { outsideTap() }) }
        if (!inNotch) reportBounds()
        state.value = state.value.copy(notch = inNotch)
        sync()
    }

    /**
     * Each tap on the island goes to Morse, which counts them with taps along the rest of the top edge: four quick
     * ones knock on its secret door (hidden apps, face first).
     */
    private fun tapped() {
        runCatching { sendBroadcast(Intent(MORSE_KNOCK_TAP).setPackage(MORSE)) }
    }

    /** In the notch, where the island takes touches on the screen (px): its pad's bounds. Empty while hidden. */
    private val touchArea = android.graphics.Rect()

    /** The island laid out its touch area ([r], in its window's px): the pad follows, and Morse is told. */
    private fun placePad(r: Rect) {
        val v = host?.view ?: return
        val at = IntArray(2)
        v.getLocationOnScreen(at)
        val next = android.graphics.Rect(
            at[0] + kotlin.math.floor(r.left).toInt(), at[1] + kotlin.math.floor(r.top).toInt(),
            at[0] + kotlin.math.ceil(r.right).toInt(), at[1] + kotlin.math.ceil(r.bottom).toInt(),
        )
        if (!showing || !inNotch || next == touchArea) return
        touchArea.set(next)
        pad?.place(next, watchingOutside)
        reportBounds()
    }

    /**
     * Where the island takes touches, sent to Morse so its Nothing bar strips (also over the status bar) leave room
     * around it — 120 ms after it last changed.
     */
    private var boundsJob: Job? = null
    private var sentBounds = IntArray(3)

    private fun reportBounds() {
        boundsJob?.cancel()
        boundsJob = scope.launch {
            delay(120)
            val b = IntArray(3)
            if (showing && inNotch && !touchArea.isEmpty) { b[0] = touchArea.left; b[1] = touchArea.right; b[2] = touchArea.bottom }
            if (b.contentEquals(sentBounds)) return@launch
            sentBounds = b
            runCatching {
                sendBroadcast(Intent(ACTION_ISLAND_BOUNDS).setPackage(MORSE).putExtra("left", b[0]).putExtra("right", b[1]).putExtra("bottom", b[2]))
            }
        }
    }

    /** The live things the island may show, by the person's settings, most important first. */
    private fun liveOnes(acts: List<LiveActivity>, s: Settings): List<LiveActivity> = acts.filter { a ->
        when (a.kind) {
            LiveActivity.Kind.CALL -> s.islandShowCalls
            LiveActivity.Kind.TIMER, LiveActivity.Kind.NAVIGATION, LiveActivity.Kind.PROGRESS -> s.islandShowTimers
        }
    }.sortedBy {
        when (it.kind) {
            LiveActivity.Kind.CALL -> 0
            LiveActivity.Kind.NAVIGATION -> 1
            LiveActivity.Kind.TIMER -> 2
            LiveActivity.Kind.PROGRESS -> 3
        }
    }

    /** Pull the island down: open what it's showing — the music app, the call, the download, the battery page. */
    private fun openLive(key: String) {
        val s = state.value
        runCatching {
            when (key) {
                "media" -> s.media?.packageName?.let { pkg ->
                    packageManager.getLaunchIntentForPackage(pkg)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)?.let { startActivity(it) }
                }
                "charge" -> startActivity(Intent(Intent.ACTION_POWER_USAGE_SUMMARY).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                else -> s.activities.firstOrNull { it.key == key }?.contentIntent?.press(this)
            }
        }
        if (s.expanded) setExpanded(false)
        if (s.openKey != null) closeLive()
    }

    // ------------------------------------------------------------ cards: calls, timers, navigation

    private var liveJob: Job? = null
    private var liveWatch: Job? = null
    /** Prism muted the microphone itself (rather than through the call app), so it has to give it back. */
    private var mutedByUs = false

    private val cards = object : IslandCardActions {
        override fun hangUp(a: LiveActivity) = pressCall(a) { hangUpCall(a) }
        override fun answer(a: LiveActivity) = pressCall(a) { answerCall(a) }
        override fun mute(a: LiveActivity) = pressCall(a) { muteCall(a) }
        override fun speaker(a: LiveActivity) = pressCall(a) { speakerCall(a) }
        override fun press(a: LiveActivity, action: NoteAction) {
            action.intent.press(this@IslandService)
            keepLive()
        }
        override fun closeLive() = this@IslandService.closeLive()
        override fun output(np: NowPlaying) = openOutputs(np)
        override fun reply(n: ShadeItem) = startReply(n)
        override fun replyWith(text: String) = sendReply(text, spoken = false)
        override fun replySpeak() = listenReply()
        override fun replySend() { state.value.reply?.let { sendReply(it.text, spoken = true) } }
        override fun replyClose() = endReply()
        override fun confirm(q: IslandConfirm.Question, yes: Boolean) = IslandConfirm.answer(q, yes)
    }

    /** Tap a call, a timer or the route: its card opens. Downloads have no card, so they open their app. */
    private fun tapLive(a: LiveActivity) {
        if (a.kind == LiveActivity.Kind.PROGRESS) { a.contentIntent?.press(this); return }
        if (state.value.openKey == a.key) { closeLive(); return }
        state.value = state.value.copy(openKey = a.key, focusKey = a.key, call = readCall(a, CallUi()))
        refreshOutsideWatch()
        keepLive()
        liveWatch?.cancel()
        if (a.kind == LiveActivity.Kind.CALL) liveWatch = scope.launch {
            // The call can be answered, muted or moved to the speaker elsewhere too: show what's true.
            while (true) {
                delay(500)
                val now = state.value.activities.firstOrNull { it.key == a.key } ?: break
                state.value = state.value.copy(call = readCall(now, state.value.call))
            }
        }
    }

    /** The card closes by itself after a while; each button pressed on it starts that over. */
    private fun keepLive() {
        liveJob?.cancel()
        liveJob = scope.launch { delay(8_000); closeLive() }
    }

    private fun closeLive() {
        liveJob?.cancel()
        liveWatch?.cancel()
        state.value = state.value.copy(openKey = null)
        refreshOutsideWatch()
    }

    private fun readCall(a: LiveActivity, was: CallUi): CallUi {
        val am = getSystemService(AudioManager::class.java)
        val titles = a.actions.map { it.title }
        @Suppress("DEPRECATION")
        return was.copy(
            // An answer button is only there while it rings.
            ringing = CallButtons.answer(titles) >= 0 || am.mode == AudioManager.MODE_RINGTONE,
            muted = am.isMicrophoneMute,
            speaker = am.isSpeakerphoneOn,
        )
    }

    /** Runs one call button; what it returns (null: fine) is why it didn't work, shown on the card. */
    private fun pressCall(a: LiveActivity, action: suspend () -> String?) {
        keepLive()
        scope.launch {
            val note = action().orEmpty()
            state.value = state.value.copy(call = readCall(a, state.value.call).copy(note = note))
        }
    }

    private fun LiveActivity.pressOwn(index: Int): Boolean = actions.getOrNull(index)?.intent?.press(this@IslandService) == true

    /** The phone's own call, not one in WhatsApp or the like: the only kind Android's phone service can answer or end. */
    private fun LiveActivity.isPhoneCall(): Boolean {
        val dialer = getSystemService(TelecomManager::class.java)?.defaultDialerPackage
        return packageName == dialer || listOf("dialer", "incallui", "telecom", "android.phone").any { packageName.contains(it) }
    }

    private fun hangUpCall(a: LiveActivity): String? {
        if (a.pressOwn(CallButtons.hangUp(a.actions.map { it.title }))) return null
        if (!a.isPhoneCall()) return "Pull down to end it in the app"
        return when (PhoneCalls.hangUp(this)) {
            true -> null
            false -> "Couldn't end the call"
            null -> "Turn on Phone in Prism > Permissions"
        }
    }

    private fun answerCall(a: LiveActivity): String? {
        if (a.pressOwn(CallButtons.answer(a.actions.map { it.title }))) return null
        if (!a.isPhoneCall()) return "Pull down to answer in the app"
        return when (PhoneCalls.answer(this)) {
            true -> null
            false -> "Couldn't answer"
            null -> "Turn on Phone in Prism > Permissions"
        }
    }

    private suspend fun muteCall(a: LiveActivity): String? {
        if (a.pressOwn(CallButtons.mute(a.actions.map { it.title }))) return null
        val am = getSystemService(AudioManager::class.java)
        val want = !am.isMicrophoneMute
        runCatching { am.isMicrophoneMute = want }
        delay(250)
        // Say it's muted only if it is: some phones leave this to their own dialer.
        if (am.isMicrophoneMute != want) return "This phone only mutes from the call screen"
        mutedByUs = want
        return null
    }

    private suspend fun speakerCall(a: LiveActivity): String? {
        if (a.pressOwn(CallButtons.speaker(a.actions.map { it.title }))) return null
        @Suppress("DEPRECATION")
        val on = getSystemService(AudioManager::class.java).isSpeakerphoneOn
        return when (PhoneCalls.setSpeaker(this, !on)) {
            PhoneCalls.SpeakerResult.DONE, PhoneCalls.SpeakerResult.ALREADY -> null
            PhoneCalls.SpeakerResult.NO_CALL -> "No call right now"
            PhoneCalls.SpeakerResult.NEEDS_ACCESSIBILITY -> "Open the call screen, then try again"
        }
    }

    /** Where the music plays: Android's own output picker (phone, headphones, speakers), else the Bluetooth page. */
    private fun openOutputs(np: NowPlaying) {
        setExpanded(false)
        val shown = Build.VERSION.SDK_INT >= 34 && runCatching { android.media.MediaRouter2.getInstance(this).showSystemOutputSwitcher() }.getOrDefault(false)
        if (shown) return
        val pick = Intent("com.android.systemui.action.LAUNCH_MEDIA_OUTPUT_DIALOG").setPackage("com.android.systemui").putExtra("package_name", np.packageName)
        if (packageManager.queryBroadcastReceivers(pick, 0).isNotEmpty() && runCatching { sendBroadcast(pick) }.isSuccess) return
        runCatching { startActivity(Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }

    // ------------------------------------------------------------ answering a message

    private var replyJob: Job? = null
    private var replyWatch: Job? = null

    private fun isLocked() = getSystemService(KeyguardManager::class.java).isKeyguardLocked

    /** Hold a message peek: its card, with quick replies and a microphone. Not on a locked phone. */
    private fun startReply(n: ShadeItem) {
        if (n.reply == null || isLocked()) return
        peeks.value = null to 0L
        Haptics.click(this)
        setReply(Reply(n), closeAfter = 20_000)
    }

    /** Shows [r]; it goes away by itself after [closeAfter] ms (0: stays while it's working). */
    private fun setReply(r: Reply?, closeAfter: Long = 0) {
        replyJob?.cancel()
        state.value = state.value.copy(reply = r, peek = if (r != null) null else state.value.peek)
        sync()
        refreshOutsideWatch()
        if (r != null && closeAfter > 0) replyJob = scope.launch { delay(closeAfter); endReply() }
    }

    private fun listenReply() {
        val r = state.value.reply ?: return
        val mic = speech ?: SpeechInput(this).also { speech = it }
        if (!mic.hasMicPermission()) { setReply(r.copy(phase = Reply.Phase.FAILED, text = "Turn on Microphone in Prism > Permissions"), closeAfter = 6_000); return }
        AppGraph.get(this).speechOutput.stop()
        setReply(r.copy(phase = Reply.Phase.LISTENING, text = "", level = 0f))
        scope.launch {
            val st = AppGraph.get(this@IslandService).prefs.current()
            if (state.value.reply?.phase != Reply.Phase.LISTENING) return@launch
            mic.start(
                st.voiceInput,
                onFinal = { text ->
                    replyWatch?.cancel()
                    state.value.reply?.let { now ->
                        if (text.isBlank()) setReply(now.copy(phase = Reply.Phase.CHOOSE, text = ""), closeAfter = 20_000)
                        else setReply(now.copy(phase = Reply.Phase.REVIEW, text = text.trim()), closeAfter = 30_000)
                    }
                },
                transcribe = transcriber(st),
            )
            replyWatch?.cancel()
            replyWatch = scope.launch {
                mic.state.collect { sp ->
                    val now = state.value.reply ?: return@collect
                    if (now.phase != Reply.Phase.LISTENING && now.phase != Reply.Phase.WORKING) return@collect
                    when (sp) {
                        is SpeechState.Listening -> setReply(now.copy(phase = Reply.Phase.LISTENING, text = sp.partial, level = sp.level))
                        is SpeechState.Processing -> setReply(now.copy(phase = Reply.Phase.WORKING))
                        is SpeechState.Error -> setReply(now.copy(phase = Reply.Phase.FAILED, text = sp.message), closeAfter = 6_000)
                        else -> Unit
                    }
                }
            }
        }
    }

    /** Puts [text] in the notification's own reply box and presses send; the app does the sending. */
    private fun sendReply(text: String, spoken: Boolean) {
        val r = state.value.reply ?: return
        if (text.isBlank() || r.phase == Reply.Phase.SENT) return
        // The chat may have moved on since the peek; its latest notification has the live button.
        val to = PrismNotificationListener.shadeItems.value.firstOrNull { it.key == r.item.key }?.reply ?: r.item.reply ?: return
        val fill = Intent().addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
        RemoteInput.addResultsToIntent(to.inputs, fill, Bundle().apply { to.inputs.filter { it.allowFreeFormInput }.forEach { putCharSequence(it.resultKey, text) } })
        RemoteInput.setResultsSource(fill, if (spoken) RemoteInput.SOURCE_FREE_FORM_INPUT else RemoteInput.SOURCE_CHOICE)
        if (to.intent.press(this, fill)) {
            Haptics.click(this)
            setReply(r.copy(phase = Reply.Phase.SENT, text = text), closeAfter = 1_600)
        } else setReply(r.copy(phase = Reply.Phase.FAILED, text = "That message is gone, so nothing was sent"), closeAfter = 6_000)
    }

    private fun endReply() {
        val phase = state.value.reply?.phase
        replyWatch?.cancel()
        if (phase == Reply.Phase.LISTENING || phase == Reply.Phase.WORKING) speech?.cancel()
        setReply(null)
    }

    private fun sync() {
        val s = state.value
        if (s.hasContent && !showing) { show(); refreshLens() } else if (!s.hasContent && showing) hide()
    }

    private var lensJob: Job? = null

    /**
     * Lens style: photograph the strip of screen behind the notch (Shizuku), hiding the island
     * for two frames so it is not in its own picture. Without Shizuku the lens falls back to
     * album art / a tint (drawn by IslandUi).
     */
    private fun refreshLens() {
        if (state.value.style != IslandStyle.LENS) return
        lensJob?.cancel()
        lensJob = scope.launch {
            if (!ShizukuBridge.isReady()) { state.value = state.value.copy(lensBitmap = null, lensRect = null); return@launch }
            val v = host?.view
            v?.alpha = 0f
            delay(60)
            val png = ShizukuBridge.screenshotPng().getOrNull()
            v?.alpha = 1f
            png ?: return@launch
            val full = BitmapFactory.decodeByteArray(png, 0, png.size, BitmapFactory.Options().apply { inSampleSize = 2 }) ?: return@launch
            val d = resources.displayMetrics
            val stripPx = (240 * d.density).toInt()
            val crop = Bitmap.createBitmap(full, 0, 0, full.width, minOf(full.height, stripPx / 2))
            state.value = state.value.copy(lensBitmap = crop, lensRect = Rect(0f, 0f, d.widthPixels.toFloat(), stripPx.toFloat()))
        }
    }

    private var offsetPx = 0

    /** The waterdrop cutout as Android reports it (falls back to the OnePlus 7 numbers). */
    private fun cutout(): android.graphics.Rect? = runCatching {
        getSystemService(WindowManager::class.java).currentWindowMetrics.windowInsets.displayCutout?.boundingRectTop
    }.getOrNull()?.takeIf { !it.isEmpty }
    private fun cutoutWidthDp(): Float = (cutout()?.width() ?: 180) / resources.displayMetrics.density
    private fun cutoutHeightDp(): Float = (cutout()?.height() ?: 80) / resources.displayMetrics.density

    /**
     * The island's window. In the notch: a screen-wide strip along the top edge that never moves or resizes and lets
     * every touch through ([pad] takes the island's) — Android re-centres a window that changes size a frame apart from
     * its picture, which made the island jump sideways as it opened and closed. A trusted (accessibility) overlay, so
     * touches through it reach the apps underneath. Out of the notch: the old pill window wrapping the island, with
     * the person's "move down".
     */
    private fun params(expanded: Boolean): WindowManager.LayoutParams = if (inNotch) {
        OverlayHost.params(
            width = WindowManager.LayoutParams.MATCH_PARENT,
            height = ((cutoutHeightDp() + STAGE_DP) * resources.displayMetrics.density).roundToInt(),
            gravity = Gravity.TOP, touchable = false,
            type = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        ).apply { layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS }
    } else {
        OverlayHost.params(
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL, focusable = false, y = offsetPx,
            type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        ).apply { if (expanded) flags = flags or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH }
    }

    private fun show() {
        val h = host ?: return
        showing = true
        val wide = inNotch
        h.show(params(false)) {
            val tilt by rememberDeviceTilt()
            val st by state.collectAsState()
            PrismTheme(accent = Color(0xFF0A84FF)) {
                CompositionLocalProvider(LocalTilt provides tilt) {
                    // In the notch the window is a screen-wide strip: the island hangs from the middle of its top.
                    Box(if (wide) Modifier.fillMaxWidth() else Modifier, contentAlignment = Alignment.TopCenter) {
                        IslandUi(
                            state = st,
                            onTap = { tapped() },
                            onFocus = { key -> state.value = state.value.copy(focusKey = key) },
                            onOpen = { key -> openLive(key) },
                            onAskClose = { endAsk() },
                            onAskMore = { askMore() },
                            onToggleExpand = { setExpanded(!st.expanded) },
                            onAssistant = { holdIsland() },
                            onActivityTap = { a -> tapLive(a) },
                            onPeekTap = { n -> n.contentIntent?.press(this@IslandService) },
                            cards = cards,
                            onAgentStop = { setAgentPanel(false); Agent.stop() },
                            onAgentAnswer = { allow -> Agent.answer(allow) },
                            onAgentTap = { setAgentPanel(!state.value.agentPanel) },
                            onAgentResultTap = { openAgentConversation() },
                            onHitArea = { r -> placePad(r) },
                        onPeekDismiss = { peeks.value = null to 0L },
                        )
                    }
                }
            }
        }
        // Out of the notch the window is the island itself, and hears the taps outside it.
        h.view?.setOnTouchListener { _, ev ->
            if (ev.action == MotionEvent.ACTION_OUTSIDE) outsideTap()
            false
        }
    }

    /** A tap anywhere else on the screen closes the card that's open. */
    private fun outsideTap() {
        val s = state.value
        when {
            s.reply != null -> endReply()
            s.ask != null -> endAsk()
            s.openKey != null -> closeLive()
            s.showAgentResult -> Agent.dismissResult()
            s.agentPanel -> setAgentPanel(false)
            s.expanded -> setExpanded(false)
        }
    }

    /** Ask for outside taps only while a closable card is showing; otherwise the window stays out of the way. */
    private fun refreshOutsideWatch() {
        val want = state.value.wantsOutsideTaps
        if (showing && want != watchingOutside) watchOutside(want)
    }

    /** In the notch the pad hears the taps outside; out of it, the island's own window. */
    private fun watchOutside(want: Boolean) {
        watchingOutside = want
        if (inNotch) { if (!touchArea.isEmpty) pad?.place(touchArea, want) } else host?.update(params(want))
    }

    private fun setAgentPanel(open: Boolean) {
        state.value = state.value.copy(agentPanel = open)
        refreshOutsideWatch()
        panelJob?.cancel()
        if (open) panelJob = scope.launch { delay(6_000); setAgentPanel(false) }
    }

    private fun openAgentConversation() {
        val conv = Agent.state.value.conversationId
        Agent.dismissResult()
        runCatching {
            startActivity(Intent(this, com.meetdheeran.prism.MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).apply {
                if (conv != null) putExtra(com.meetdheeran.prism.MainActivity.EXTRA_CONVERSATION, conv)
            })
        }
    }

    private fun setExpanded(expanded: Boolean) {
        state.value = state.value.copy(expanded = expanded)
        watchOutside(state.value.wantsOutsideTaps)
        collapseJob?.cancel()
        if (expanded) collapseJob = scope.launch { delay(5_000); setExpanded(false) }
        scope.launch { delay(350); refreshLens() }
    }

    private fun hide() {
        showing = false
        watchingOutside = false
        pad?.hide()
        touchArea.setEmpty()
        host?.hide()
        reportBounds()
    }

    private fun openAssistant() {
        setExpanded(false)
        AssistantLauncher.open(this)
    }

    // ------------------------------------------------------------ ask in the island

    private var speech: SpeechInput? = null
    private var askJob: Job? = null
    private var askWatch: Job? = null

    /** Hold the island: ask right there (listen, think, answer in the island) — or, if that's off, the assistant. */
    private fun holdIsland() {
        scope.launch {
            val st = AppGraph.get(this@IslandService).prefs.current()
            val mic = (speech ?: SpeechInput(this@IslandService).also { speech = it })
            if (!st.islandAskInPlace || !mic.hasMicPermission()) openAssistant() else ask(st, mic)
        }
    }

    /** The cloud speech-to-text the person chose, or null for Android's own recogniser. */
    private fun transcriber(st: Settings): (suspend (ByteArray) -> Result<String>?)? = if (st.voiceInput == VoiceInputMode.SYSTEM) null else { wav ->
        val p = if (st.voiceInput == VoiceInputMode.GROQ_WHISPER) Providers.groq() else Providers.gemini()
        val key = Providers.apiKey(this, p.provider)
        if (key == null) Result.failure(IllegalStateException(Providers.missingKeyMessage(p.provider))) else p.transcribe(key, wav)
    }

    private fun ask(st: Settings, mic: SpeechInput) {
        askJob?.cancel()
        if (state.value.reply != null) endReply()
        if (state.value.openKey != null) closeLive()
        AppGraph.get(this).speechOutput.stop()
        setExpanded(false)
        setAsk(Ask())
        Haptics.tick(this)
        askWatch?.cancel()
        askWatch = scope.launch {
            mic.state.collect { sp ->
                val a = state.value.ask ?: return@collect
                when (sp) {
                    is SpeechState.Listening -> if (a.phase == Phase.Listening) setAsk(a.copy(level = sp.level, question = sp.partial))
                    is SpeechState.Processing -> if (a.phase == Phase.Listening) setAsk(a.copy(phase = Phase.Thinking))
                    is SpeechState.Error -> finishAsk(a.copy(answer = sp.message, error = true, phase = Phase.Idle))
                    else -> Unit
                }
            }
        }
        mic.start(st.voiceInput, onFinal = { text -> if (text.isBlank()) endAsk() else answer(text, st) }, transcribe = transcriber(st))
    }

    /** The short answer, streamed into the island as it comes, then read out if spoken replies are on. */
    private fun answer(question: String, st: Settings) {
        askWatch?.cancel()
        setAsk(Ask(question = question, phase = Phase.Thinking))
        askJob = scope.launch {
            val graph = AppGraph.get(this@IslandService)
            // "Call dad", "speaker", "text Rahul ...": done on the phone, no model, no connection.
            // A text asks "Send this to Mom?" right here; on a locked phone it only becomes a draft.
            val confirm: (suspend (String) -> Boolean)? = if (isLocked()) null else { q -> IslandConfirm.ask(q) }
            val quick = runCatching { graph.engine.offlineQuick(question, confirm) }.getOrNull()
            // Closed while it was working: stay closed.
            ensureActive()
            quick?.let { done ->
                finishAsk(Ask(question = question, answer = done.reply, phase = Phase.Idle))
                if (done.speak && st.speakReplies) graph.speechOutput.speak(SpeechOutput.stripMarkdown(done.reply))
                return@launch
            }
            val text = StringBuilder()
            val failed = runCatching {
                graph.engine.quick(question, system = Prompts.island(st)).collect { d ->
                    text.append(d)
                    setAsk(Ask(question = question, answer = text.toString(), phase = Phase.Speaking))
                }
            }.exceptionOrNull()
            ensureActive()
            val reply = if (failed != null) failed.message ?: "Couldn't answer that" else text.toString().trim()
            finishAsk(Ask(question = question, answer = reply, phase = Phase.Idle, error = failed != null))
            if (failed == null && st.speakReplies && reply.isNotBlank()) graph.speechOutput.speak(SpeechOutput.stripMarkdown(reply))
        }
    }

    /** The answer stays up 15 s (long enough to read), unless tapped away or swiped down. */
    private fun finishAsk(a: Ask) {
        val done = a.copy(doneAt = SystemClock.elapsedRealtime())
        setAsk(done)
        scope.launch {
            delay(15_000)
            if (state.value.ask?.doneAt == done.doneAt) endAsk()
        }
    }

    private fun endAsk() {
        askJob?.cancel()
        askWatch?.cancel()
        speech?.cancel()
        AppGraph.get(this).speechOutput.stop()
        setAsk(null)
    }

    /** Swipe the answer down: carry on in Prism's chat, with the same question. */
    private fun askMore() {
        val q = state.value.ask?.question.orEmpty()
        endAsk()
        runCatching {
            startActivity(
                Intent(this, MainActivity::class.java).setAction(MainActivity.ACTION_OPEN_ASSISTANT)
                    .apply { if (q.isNotBlank()) putExtra(MainActivity.EXTRA_PROMPT, q) }
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    private fun setAsk(a: Ask?) {
        state.value = state.value.copy(ask = a)
        sync()
        refreshOutsideWatch()
    }

    override fun onDestroy() {
        askJob?.cancel()
        askWatch?.cancel()
        speech?.release()
        hide()
        host?.destroy()
        charging?.stop()
        sensors?.stop()
        IslandConfirm.available = false
        if (mutedByUs) runCatching { getSystemService(AudioManager::class.java).isMicrophoneMute = false }
        wifiCallback?.let { runCatching { getSystemService(android.net.ConnectivityManager::class.java).unregisterNetworkCallback(it) } }
        btReceiver?.let { runCatching { unregisterReceiver(it) } }
        unlockReceiver?.let { runCatching { unregisterReceiver(it) } }
        faceReceiver?.let { runCatching { unregisterReceiver(it) } }
        boundsAsk?.let { runCatching { unregisterReceiver(it) } }
        scope.cancel()
        BackgroundNotice.stop(this)
        super.onDestroy()
    }

}
