package com.meetdheeran.prism.local

import android.content.Context
import android.os.SystemClock
import com.google.mediapipe.tasks.genai.llminference.LlmInference
import com.google.mediapipe.tasks.genai.llminference.LlmInferenceSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Runs a [LocalModel] on the phone's CPU through MediaPipe's LLM Inference engine.
 *
 * WHY it is shaped this way:
 *  - One thread owns the engine. Loading takes seconds and a model holds 1.5 to 5 GB, so two
 *    requests must never load it twice or generate at once.
 *  - The model is dropped after [IDLE_MS] without use: the memory matters more to the rest of
 *    the phone than the few seconds it takes to load again.
 *  - Generation stops at the end of the first line. The answer is one short command; a model
 *    that keeps talking would otherwise hold the user for a minute.
 */
class LocalLlm(private val app: Context, private val scope: CoroutineScope) {

    sealed interface Result {
        /** [millis] covers loading (when needed) and generating. */
        data class Said(val text: String, val millis: Long) : Result
        data class Unavailable(val why: String) : Result
    }

    private val thread = Executors.newSingleThreadExecutor { r -> Thread(r, "local-llm") }.asCoroutineDispatcher()
    private var engine: LlmInference? = null
    private var loaded: LocalModel? = null
    private var idle: Job? = null

    private val _lastMillis = MutableStateFlow<Long?>(null)
    /** How long the latest answer took, for Settings. */
    val lastMillis: StateFlow<Long?> = _lastMillis

    suspend fun complete(model: LocalModel, prompt: String): Result = withContext(thread) {
        idle?.cancel()
        val started = SystemClock.elapsedRealtime()
        val result = try {
            val llm = load(model) ?: return@withContext Result.Unavailable("${model.label} is not downloaded yet. Get it in Settings > On-device model.")
            val text = generate(llm, prompt) ?: return@withContext Result.Unavailable("The on-device model took too long and was stopped. Try the smaller model in Settings.")
            Result.Said(text, SystemClock.elapsedRealtime() - started).also { _lastMillis.value = it.millis }
        } catch (e: Throwable) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            unload()
            // OutOfMemoryError and native load failures land here; say what happened, never pretend.
            Result.Unavailable("The on-device model couldn't run (${e.message ?: e.javaClass.simpleName}). Try the smaller model in Settings.")
        }
        idle = scope.launch { delay(IDLE_MS); withContext(thread) { unload() } }
        result
    }

    private fun load(model: LocalModel): LlmInference? {
        engine?.let { if (loaded == model) return it }
        unload()
        if (!ModelStore.ready(app, model)) return null
        val file = ModelStore.file(app, model) ?: return null
        val options = LlmInference.LlmInferenceOptions.builder()
            .setModelPath(file.absolutePath)
            .setMaxTokens(MAX_TOKENS)
            .setMaxTopK(1)
            .setPreferredBackend(LlmInference.Backend.CPU)
            .build()
        return LlmInference.createFromOptions(app, options).also { engine = it; loaded = model }
    }

    /** The first line of the answer, or null when the model did not finish in time. */
    private suspend fun generate(llm: LlmInference, prompt: String): String? {
        val options = LlmInferenceSession.LlmInferenceSessionOptions.builder().setTopK(1).setTemperature(0.1f).build()
        val session = LlmInferenceSession.createFromOptions(llm, options)
        var future: java.util.concurrent.Future<String>? = null
        try {
            session.addQueryChunk(prompt)
            val text = StringBuilder()
            val enough = CompletableDeferred<Unit>()
            future = session.generateResponseAsync { partial, done ->
                synchronized(text) {
                    // Some engine versions send the whole text so far, others only the new piece.
                    if (text.isNotEmpty() && partial.startsWith(text)) text.setLength(0)
                    text.append(partial)
                    if (done || text.trimStart().contains('\n') || text.length > MAX_REPLY_CHARS) enough.complete(Unit)
                }
            }
            val finished = withTimeoutOrNull(TIMEOUT_MS) { enough.await() } != null
            return if (finished) synchronized(text) { text.toString() } else null
        } finally {
            // Also reached when the user cancels the turn: the engine must stop before the session closes.
            future?.let {
                if (!it.isDone) {
                    runCatching { session.cancelGenerateResponseAsync() }
                    runCatching { it.get(5, TimeUnit.SECONDS) }
                }
            }
            runCatching { session.close() }
        }
    }

    private fun unload() {
        runCatching { engine?.close() }
        engine = null
        loaded = null
    }

    private companion object {
        /** Prompt plus answer. The prompt is about 350 tokens; the answer is a dozen. */
        const val MAX_TOKENS = 768
        const val MAX_REPLY_CHARS = 240
        const val TIMEOUT_MS = 60_000L
        const val IDLE_MS = 3 * 60_000L
    }
}
