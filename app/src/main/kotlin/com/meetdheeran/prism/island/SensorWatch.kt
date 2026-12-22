package com.meetdheeran.prism.island

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import com.meetdheeran.prism.assistant.SpeechInput
import com.meetdheeran.prism.wake.WakeState
import com.meetdheeran.prism.wake.WakeWordService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/** The little dots at the island's end: camera (green), microphone (orange), "Hey Prism" is listening (dim). */
data class Dots(val camera: Boolean = false, val mic: Boolean = false, val wake: Boolean = false) {
    val any get() = camera || mic || wake
}

/**
 * Watches whether an app is using the camera or microphone, and the ringer / Do Not Disturb mode. Android tells any
 * app *that* they are in use (not by whom); nothing is recorded or opened here.
 */
internal class SensorWatch(private val ctx: Context, private val scope: CoroutineScope, private val onMode: (IslandEvent.Kind, String) -> Unit) {
    val dots = MutableStateFlow(Dots())

    private val main = Handler(Looper.getMainLooper())
    private val cameras = ctx.getSystemService(CameraManager::class.java)
    private val audio = ctx.getSystemService(AudioManager::class.java)
    private val busyCameras = mutableSetOf<String>()
    private val cameraOn = MutableStateFlow(false)
    private val recorders = MutableStateFlow(0)
    private var modeJob: Job? = null
    private var mode = readMode()

    private val cameraCallback = object : CameraManager.AvailabilityCallback() {
        override fun onCameraUnavailable(cameraId: String) { busyCameras += cameraId; cameraOn.value = true }
        override fun onCameraAvailable(cameraId: String) { busyCameras -= cameraId; cameraOn.value = busyCameras.isNotEmpty() }
    }

    private val recordingCallback = object : AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>?) = count(configs.orEmpty())
    }

    private val modeReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            // Do Not Disturb and the ringer change one after the other: wait for both, then say one thing.
            modeJob?.cancel()
            modeJob = scope.launch {
                delay(300)
                val now = readMode()
                val pop = mode.popFor(now)
                mode = now
                pop?.let { (kind, text) -> onMode(kind, text) }
            }
        }
    }

    fun start() {
        runCatching { cameras.registerAvailabilityCallback(cameraCallback, main) }
        runCatching {
            audio.registerAudioRecordingCallback(recordingCallback, main)
            count(audio.activeRecordingConfigurations)
        }
        val f = IntentFilter(AudioManager.RINGER_MODE_CHANGED_ACTION).apply { addAction(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED) }
        ContextCompat.registerReceiver(ctx, modeReceiver, f, ContextCompat.RECEIVER_EXPORTED)
        scope.launch {
            combine(cameraOn, recorders, WakeWordService.state, SpeechInput.micInUse) { cam, n, wake, own ->
                val listening = wake == WakeState.LISTENING
                // Prism's own listening isn't another app using the mic.
                Dots(camera = cam, mic = n > (if (listening) 1 else 0) + (if (own) 1 else 0), wake = listening)
            }.distinctUntilChanged().collectLatest {
                // The recorder and Prism's own state change a moment apart; don't flash a dot in between.
                delay(500)
                dots.value = it
            }
        }
    }

    fun stop() {
        runCatching { cameras.unregisterAvailabilityCallback(cameraCallback) }
        runCatching { audio.unregisterAudioRecordingCallback(recordingCallback) }
        runCatching { ctx.unregisterReceiver(modeReceiver) }
    }

    private fun count(configs: List<AudioRecordingConfiguration>) {
        recorders.value = configs.count { !it.isClientSilenced && it.clientAudioSource != HOTWORD }
    }

    private fun readMode() = SoundMode(
        ringer = when (audio.ringerMode) {
            AudioManager.RINGER_MODE_SILENT -> Ringer.SILENT
            AudioManager.RINGER_MODE_VIBRATE -> Ringer.VIBRATE
            else -> Ringer.NORMAL
        },
        dnd = ctx.getSystemService(NotificationManager::class.java).currentInterruptionFilter.let {
            it != NotificationManager.INTERRUPTION_FILTER_ALL && it != NotificationManager.INTERRUPTION_FILTER_UNKNOWN
        },
    )

    private companion object {
        /** MediaRecorder.AudioSource.HOTWORD (hidden): the system's own always-on "OK Google" listener. */
        const val HOTWORD = 1999
    }
}
