package com.meetdheeran.prism.wake

import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.IBinder
import android.os.PowerManager
import androidx.core.content.ContextCompat
import com.meetdheeran.prism.ai.EngineEvent
import com.meetdheeran.prism.ai.Providers
import com.meetdheeran.prism.assistant.SpeechInput
import com.meetdheeran.prism.assistant.SpeechOutput
import com.meetdheeran.prism.assistant.SpeechState
import com.meetdheeran.prism.assistant.isEndPhrase
import com.meetdheeran.prism.core.AppGraph
import com.meetdheeran.prism.core.Settings
import com.meetdheeran.prism.core.VoiceInputMode
import com.meetdheeran.prism.offline.OfflineCommands
import com.meetdheeran.prism.overlay.BackgroundNotice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import com.meetdheeran.prism.island.IslandConfirm
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener
import org.vosk.android.SpeechService
import org.vosk.android.StorageService
import java.util.concurrent.Executor

/** What the "Hey Prism" switch in Settings shows. */
enum class WakeState(val label: String) {
    OFF("Off"),
    LOADING("Starting"),
    LISTENING("Listening for the wake word"),
    BUSY("Working on a request"),
    PAUSED("Paused while the microphone is in use"),
    NO_MODEL("The wake-word model is missing from this build. Rebuild with internet once so Gradle can download it"),
    NO_MIC("Needs the microphone permission"),
    FAILED("Couldn't start the listener"),
}

/**
 * "Hey Prism" with the screen off and the phone in a pocket.
 *
 * WHY Vosk: Android keeps its own always-on hotword for system apps, so this runs a small
 * offline recogniser (Vosk, ~40 MB model bundled at build time) restricted to the wake phrase.
 * It never leaves the phone. It does keep the microphone and one CPU core awake, which costs
 * battery; that is why it is off by default.
 *
 * After the wake phrase the request itself is heard by the normal [SpeechInput] and run by
 * [PocketTurn] with no screen at all: answers are spoken, questions are asked aloud.
 *
 * Android only lets a background service use the microphone when the app is the default
 * assistant (or was opened to switch this on), so Prism should be the default assistant.
 */
class WakeWordService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val graph by lazy { AppGraph.get(this) }
    private val mic by lazy { SpeechInput(this) }
    private var model: Model? = null
    private var hotword: SpeechService? = null
    private var recognizer: Recognizer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var busy = false
    private var phrases: List<String> = emptyList()
    private val inCall = MutableStateFlow(false)
    private val modeListener = AudioManager.OnModeChangedListener { mode -> inCall.value = mode != AudioManager.MODE_NORMAL }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        BackgroundNotice.start(this)
        _state.value = WakeState.LOADING
        if (!mic.hasMicPermission()) {
            fail(WakeState.NO_MIC)
            return
        }
        val am = getSystemService(AudioManager::class.java)
        inCall.value = am.mode != AudioManager.MODE_NORMAL
        am.addOnModeChangedListener(Executor { it.run() }, modeListener)

        scope.launch {
            val loaded = withContext(Dispatchers.IO) {
                // Copies the model out of the APK once; later starts reuse the copy.
                runCatching { Model(StorageService.sync(this@WakeWordService, MODEL_ASSET, "wake-model")) }
            }
            model = loaded.getOrElse { e ->
                fail(if (e is java.io.IOException) WakeState.NO_MODEL else WakeState.FAILED)
                return@launch
            }
            phrases = phrasesFor(graph.prefs.current().assistantName)
            // Step aside whenever something else needs the microphone or the speaker.
            combine(SpeechInput.micInUse, graph.speechOutput.speaking, inCall) { mic, speaking, call -> mic || speaking || call }
                .distinctUntilChanged()
                .collect { blocked -> if (blocked) stopHotword(WakeState.PAUSED) else startHotword() }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") { stopSelf(); return START_NOT_STICKY }
        return START_STICKY
    }

    override fun onDestroy() {
        stopHotword(WakeState.OFF)
        runCatching { getSystemService(AudioManager::class.java).removeOnModeChangedListener(modeListener) }
        mic.release()
        scope.cancel()
        runCatching { model?.close() }
        model = null
        if (_state.value in setOf(WakeState.LISTENING, WakeState.BUSY, WakeState.PAUSED, WakeState.LOADING)) _state.value = WakeState.OFF
        BackgroundNotice.stop(this)
        super.onDestroy()
    }

    private fun fail(state: WakeState) {
        _state.value = state
        stopSelf()
    }

    // ------------------------------------------------------------------ the wake phrase

    private fun startHotword() {
        if (busy || hotword != null) return
        val m = model ?: return
        runCatching {
            val grammar = (phrases + "[unk]").joinToString(",", "[", "]") { "\"$it\"" }
            val r = Recognizer(m, SAMPLE_RATE, grammar)
            val s = SpeechService(r, SAMPLE_RATE)
            recognizer = r
            hotword = s
            s.startListening(listener)
            holdCpu(true)
            _state.value = WakeState.LISTENING
        }.onFailure {
            stopHotword(WakeState.FAILED)
        }
    }

    private fun stopHotword(next: WakeState) {
        runCatching { hotword?.stop(); hotword?.shutdown() }
        runCatching { recognizer?.close() }
        hotword = null
        recognizer = null
        holdCpu(false)
        if (!busy || next == WakeState.OFF) _state.value = next
    }

    /** With the screen off Android would put the CPU to sleep and the listener with it. */
    private fun holdCpu(on: Boolean) {
        if (on) {
            if (wakeLock == null) wakeLock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:wake-word")
            runCatching { if (wakeLock?.isHeld == false) wakeLock?.acquire() }
        } else runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
    }

    private val listener = object : RecognitionListener {
        override fun onPartialResult(hypothesis: String?) = check(hypothesis)
        override fun onResult(hypothesis: String?) = check(hypothesis)
        override fun onFinalResult(hypothesis: String?) = Unit
        override fun onError(exception: Exception?) { stopHotword(WakeState.FAILED) }
        override fun onTimeout() = Unit

        private fun check(hypothesis: String?) {
            if (busy || hypothesis == null) return
            if (heardWake(hypothesis, phrases)) onWake()
        }
    }

    private fun onWake() {
        busy = true
        stopHotword(WakeState.BUSY)
        _state.value = WakeState.BUSY
        scope.launch {
            try {
                holdCpu(true)
                beep()
                val settings = graph.prefs.current()
                val pocket = PocketTurn(this@WakeWordService, graph, mic, settings)
                pocket.listen()?.let { said -> if (!isEndPhrase(said)) pocket.run(said) }
            } finally {
                busy = false
                delay(400)
                // The flows above only fire on a change; if nothing is blocking, go straight back to listening.
                if (!SpeechInput.micInUse.value && !graph.speechOutput.speaking.value && !inCall.value) startHotword()
                else { holdCpu(false); _state.value = WakeState.PAUSED }
            }
        }
    }

    private suspend fun beep() {
        runCatching {
            val tone = ToneGenerator(AudioManager.STREAM_MUSIC, 70)
            tone.startTone(ToneGenerator.TONE_PROP_BEEP, 140)
            delay(220)
            tone.release()
        }
    }

    companion object {
        private const val MODEL_ASSET = "model-en-us"
        private const val SAMPLE_RATE = 16_000f
        private val _state = MutableStateFlow(WakeState.OFF)
        val state: StateFlow<WakeState> = _state

        fun set(ctx: Context, on: Boolean) {
            val intent = Intent(ctx, WakeWordService::class.java)
            runCatching {
                if (on) ContextCompat.startForegroundService(ctx, intent.setAction("start"))
                else { ctx.stopService(intent); _state.value = WakeState.OFF }
            }
        }

        /** "hey prism", "ok prism" ... A greeting is required: the bare name fires on ordinary talk. */
        fun phrasesFor(name: String): List<String> {
            val n = name.lowercase().replace(Regex("[^a-z ]"), " ").replace(Regex("\\s+"), " ").trim().ifEmpty { "prism" }
            return listOf("hey", "hi", "okay", "hello").map { "$it $n" }
        }

        /** [hypothesis] is Vosk's JSON: {"partial": "hey prism"} or {"text": "hey prism"}. */
        fun heardWake(hypothesis: String, phrases: List<String>): Boolean {
            val said = Regex("\"(?:partial|text)\"\\s*:\\s*\"([^\"]*)\"").find(hypothesis)?.groupValues?.get(1)?.trim() ?: return false
            return phrases.any { said == it || said.endsWith(" $it") }
        }
    }
}

/**
 * One request with no screen: hear it, run it through the normal engine, speak the answer.
 * A reply that ends with a question ("What's on the grocery list?") is followed by listening
 * again, and "Send this text to Amma?" is answered by saying yes or no.
 */
class PocketTurn(private val ctx: Context, private val graph: AppGraph, private val mic: SpeechInput, private val settings: Settings) {

    /** Opens the mic once. Null when nothing usable was heard. */
    suspend fun listen(): String? {
        val mode = settings.voiceInput
        val transcriber: (suspend (ByteArray) -> Result<String>?)? = if (mode == VoiceInputMode.SYSTEM) null else { wav ->
            val p = if (mode == VoiceInputMode.GROQ_WHISPER) Providers.groq() else Providers.gemini()
            val key = Providers.apiKey(ctx, p.provider)
            if (key == null) Result.failure(IllegalStateException(Providers.missingKeyMessage(p.provider))) else p.transcribe(key, wav)
        }
        mic.start(mode, onFinal = { }, transcribe = transcriber)
        val end = withTimeoutOrNull(30_000) { mic.state.first { it is SpeechState.Result || it is SpeechState.Error } }
        if (end == null) mic.cancel()
        return (end as? SpeechState.Result)?.text?.trim()?.takeIf { it.isNotEmpty() }
    }

    suspend fun run(first: String) {
        var said = first
        var conversation: Long? = null
        repeat(MAX_EXCHANGES) {
            var reply = ""
            graph.assistant.send(conversation, said).collect { ev ->
                when (ev) {
                    is EngineEvent.NeedsConfirmation -> graph.assistant.confirm(askYesNo(ev.description))
                    is EngineEvent.Done -> { conversation = ev.conversationId; reply = ev.fullText }
                    is EngineEvent.Error -> { ev.conversationId?.let { conversation = it }; reply = ev.message }
                    else -> Unit
                }
            }
            if (reply.isBlank()) return
            speak(reply)
            if (!reply.trimEnd().endsWith("?")) return
            said = listen()?.takeIf { !isEndPhrase(it) } ?: return
        }
    }

    /** Said aloud and, with the phone unlocked, shown on the island too: a spoken yes or a tap, whichever comes first. */
    private suspend fun askYesNo(question: String): Boolean {
        // Never on a locked phone: a tap in a pocket must not send anything.
        val locked = ctx.getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked
        if (locked || !IslandConfirm.available) return hearYesNo(question)
        return coroutineScope {
            val tap = async { IslandConfirm.ask(question, timeoutMs = 180_000) }
            val voice = async { hearYesNo(question) }
            val yes = select { tap.onAwait { it }; voice.onAwait { it } }
            if (voice.isActive) {
                voice.cancelAndJoin()
                mic.cancel()
                graph.speechOutput.stop()
            }
            tap.cancel()
            yes
        }
    }

    private suspend fun hearYesNo(question: String): Boolean {
        speak(question.replace("\n\n", ". ") + ". Say yes or no.")
        repeat(2) { attempt ->
            val answer = listen()?.let { OfflineCommands.yesNo(it) }
            if (answer != null) return answer
            if (attempt == 0) speak("Sorry, yes or no?")
        }
        return false
    }

    private suspend fun speak(text: String) {
        val out = graph.speechOutput
        out.speak(SpeechOutput.stripMarkdown(text))
        withTimeoutOrNull(2_500) { out.speaking.first { it } } ?: return
        withTimeoutOrNull(90_000) { out.speaking.first { !it } }
        delay(250)
    }

    private companion object {
        const val MAX_EXCHANGES = 4
    }
}
