package com.meetdheeran.prism.ui.screens

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.meetdheeran.prism.core.AppGraph
import com.meetdheeran.prism.core.Brain
import com.meetdheeran.prism.core.Settings
import com.meetdheeran.prism.local.LocalBrain
import com.meetdheeran.prism.local.LocalLlm
import com.meetdheeran.prism.local.LocalModel
import com.meetdheeran.prism.local.ModelStore
import com.meetdheeran.prism.ui.glass.BackdropState
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val TRY_SENTENCE = "ring up my father and put him on loud"

/**
 * Settings for the model that runs on the phone: who answers (cloud, phone, or whichever is
 * reachable), which model, and a dry run that shows what it understood and how long it took so
 * the user can pick the largest one that is still quick on their phone.
 */
@Composable
fun LocalModelGroup(backdrop: BackdropState, settings: Settings, update: (((Settings) -> Settings)) -> Unit) {
    val ctx = LocalContext.current
    val graph = remember { AppGraph.get(ctx) }
    val scope = rememberCoroutineScope()
    val lastMillis by graph.localLlm.lastMillis.collectAsState()
    var states by remember { mutableStateOf(LocalModel.entries.associateWith { ModelStore.state(ctx, it) }) }
    var trial by remember { mutableStateOf<String?>(null) }
    var confirmDelete by remember { mutableStateOf<LocalModel?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }

    // Download progress comes from the system; poll it while this screen is open.
    LaunchedEffect(Unit) {
        while (true) {
            states = LocalModel.entries.associateWith { ModelStore.state(ctx, it) }
            delay(1000)
        }
    }

    val chosen = LocalModel.from(settings.localModel)
    GlassGroup(
        backdrop, "On-device model",
        footer = settings.brain.note + ". The instant commands (call dad, timers, flashlight) never need a model. " +
            "The on-device model handles the same phone commands said in other words, like \"ring up my father\"; it does not answer questions. " +
            "A call or text it worked out is always shown to you first. Download on Wi-Fi: the models are large.",
    ) {
        Box(Modifier.padding(16.dp)) {
            Segmented(Brain.entries.map { it.label }, Brain.entries.indexOf(settings.brain)) { i -> update { it.copy(brain = Brain.entries[i]) } }
        }
        LocalModel.entries.forEach { model ->
            GlassDivider()
            val state = states[model] ?: ModelStore.State.Missing
            val selected = chosen == model
            val status = when (state) {
                ModelStore.State.Missing -> model.note
                is ModelStore.State.Downloading -> "Downloading ${(state.fraction * 100).toInt()}%" + (state.waiting?.let { " · $it" } ?: "")
                ModelStore.State.Ready -> if (selected) "In use · ${model.note}" else "Downloaded · tap Use to switch"
                is ModelStore.State.Failed -> "${state.why}. Tap Retry"
            }
            SettingRow(model.label, subtitle = status, trailing = {
                when (state) {
                    ModelStore.State.Missing -> GlassButton("Download", filled = false) { notice = ModelStore.download(ctx, model) }
                    is ModelStore.State.Failed -> GlassButton("Retry", filled = false) { notice = ModelStore.download(ctx, model) }
                    is ModelStore.State.Downloading -> GlassButton("Cancel", filled = false, danger = true) { ModelStore.delete(ctx, model) }
                    ModelStore.State.Ready ->
                        if (selected) GlassButton("Delete", filled = false, danger = true) { confirmDelete = model }
                        else GlassButton("Use") { update { it.copy(localModel = model.id) }; trial = null }
                }
            })
        }
        notice?.let {
            GlassDivider()
            SettingRow("Download problem", subtitle = it, danger = true)
        }
        GlassDivider()
        SettingRow(
            "Try it",
            subtitle = trial ?: when {
                chosen == null -> "Download a model and tap Use first"
                else -> "Reads \"$TRY_SENTENCE\" and shows what it understood. Nothing is called"
            },
            value = lastMillis?.let { "%.1f s".format(it / 1000f) },
            chevron = chosen != null,
        ) {
            val model = chosen ?: return@SettingRow
            if (trial == "Thinking…") return@SettingRow
            trial = "Thinking…"
            scope.launch {
                trial = when (val result = graph.localLlm.complete(model, LocalBrain.prompt(TRY_SENTENCE))) {
                    is LocalLlm.Result.Unavailable -> result.why
                    is LocalLlm.Result.Said -> {
                        val reading = LocalBrain.read(result.text)
                        val seconds = "%.1f".format(result.millis / 1000f)
                        if (reading != null) "Understood \"${reading.phrase}\" in $seconds s. The first run is slower because the model has to load"
                        else "Answered \"${result.text.trim().lineSequence().firstOrNull().orEmpty().take(80)}\" in $seconds s, which is not a command. Try a larger model"
                    }
                }
            }
        }
    }

    confirmDelete?.let { model ->
        ConfirmDialog(
            "Delete ${model.label}?", "Frees its storage. You can download it again later.",
            onConfirm = {
                ModelStore.delete(ctx, model)
                update { it.copy(localModel = "") }
                confirmDelete = null
            },
            onDismiss = { confirmDelete = null },
        )
    }
}
