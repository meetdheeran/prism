package com.meetdheeran.prism.local

import com.meetdheeran.prism.offline.OfflineCommand
import com.meetdheeran.prism.offline.OfflineCommands

/**
 * A model small enough to run on the phone. All three are Apache/MIT builds published by
 * litert-community on Hugging Face and download without an account.
 *
 * WHY these: on the OnePlus 7 (Snapdragon 855, CPU only) speed is the limit, not storage. The
 * 1.5B model is the largest that answers a command in a few seconds; the 3.8B one is offered for
 * comparison and is honest about being slow.
 */
enum class LocalModel(
    val id: String,
    val label: String,
    val note: String,
    val fileName: String,
    val url: String,
    val bytes: Long,
) {
    SMALL(
        "qwen2.5-0.5b", "Small · Qwen 2.5 0.5B", "0.5 GB. Fastest, makes more mistakes",
        "Qwen2.5-0.5B-Instruct_multi-prefill-seq_q8_ekv1280.task",
        "https://huggingface.co/litert-community/Qwen2.5-0.5B-Instruct/resolve/main/Qwen2.5-0.5B-Instruct_multi-prefill-seq_q8_ekv1280.task",
        546_660_344L,
    ),
    MEDIUM(
        "qwen2.5-1.5b", "Medium · Qwen 2.5 1.5B", "1.6 GB. Recommended: a few seconds per command",
        "Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv1280.task",
        "https://huggingface.co/litert-community/Qwen2.5-1.5B-Instruct/resolve/main/Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv1280.task",
        1_597_913_616L,
    ),
    LARGE(
        "phi-4-mini", "Large · Phi-4 mini 3.8B", "3.9 GB and about 5 GB of memory. Slow on this phone",
        "Phi-4-mini-instruct_multi-prefill-seq_q8_ekv1280.task",
        "https://huggingface.co/litert-community/Phi-4-mini-instruct/resolve/main/Phi-4-mini-instruct_multi-prefill-seq_q8_ekv1280.task",
        3_944_275_882L,
    );

    companion object {
        fun from(id: String?): LocalModel? = entries.firstOrNull { it.id == id }
    }
}

/**
 * The on-device model's whole job: turn a sentence the instant rules missed ("ring up my father
 * and put him on loud") into one the rules understand ("call father on speaker"), or say it is
 * not a phone command.
 *
 * WHY rewrite instead of letting the model call tools: its answer is a dozen tokens, which is
 * what makes a small model fast enough on this phone, and whatever it writes still has to pass
 * [OfflineCommands.parse], so a confused model can at worst pick a wrong command from a short,
 * known list. It can never invent an action.
 */
object LocalBrain {
    /** Every shape the model may answer with. Each one must parse; LocalBrainTest checks that. */
    val FORMS = listOf(
        "call NAME",
        "call NAME on speaker",
        "hang up",
        "text NAME saying MESSAGE",
        "open APP",
        "play SONG",
        "play SONG on APP",
        "pause the music",
        "next song",
        "set a timer for N minutes",
        "set an alarm for 7:30 am",
        "flashlight on",
        "flashlight off",
        "bluetooth on",
        "bluetooth off",
        "wifi on",
        "wifi off",
        "connect to DEVICE",
        "volume up",
        "volume down",
        "set the volume to N percent",
        "mute",
    )

    private val EXAMPLES = listOf(
        "ring up my father and put him on loud" to "call father on speaker",
        "what is the capital of France" to "NONE",
        "let Priya know I'll be ten minutes late" to "text Priya saying I'll be ten minutes late",
        "it's too dark in here" to "flashlight on",
        "wake me at half past six tomorrow morning" to "set an alarm for 6:30 am",
        "tell me a joke" to "NONE",
    )

    fun prompt(said: String): String = buildString {
        append("Rewrite the request as ONE phone command copied from this list, or answer NONE.\n")
        FORMS.forEach { append(it).append('\n') }
        append("Replace the capital words with what the user said, keeping names and messages in their words. ")
        append("If the request is a question, small talk, or anything the list cannot do, answer NONE.\n\n")
        EXAMPLES.forEach { (q, a) -> append("Request: ").append(q).append("\nCommand: ").append(a).append('\n') }
        append("Request: ").append(said.replace('\n', ' ').take(300)).append("\nCommand:")
    }

    /** What the model's raw answer amounts to. */
    data class Reading(val phrase: String, val command: OfflineCommand)

    /**
     * Null when the model said NONE, rambled, or wrote something the rules do not recognise.
     * Only the first line counts; a chatty model's explanation is ignored.
     */
    fun read(reply: String): Reading? {
        val line = reply.trim().lineSequence().firstOrNull()?.trim().orEmpty()
            .removePrefix("Command:").trim()
            .trim('"', '\'', '`', '*', ' ')
            .trimEnd('.')
        if (line.isEmpty() || line.length > 200) return null
        if (line.equals("none", ignoreCase = true) || line.startsWith("NONE")) return null
        // A placeholder left in means the model copied the list instead of filling it in.
        if (Regex("\\b(?:NAME|MESSAGE|APP|SONG|DEVICE|N)\\b").containsMatchIn(line)) return null
        val command = OfflineCommands.parse(line) ?: return null
        return Reading(line, command)
    }

    /** A call or a text from the model's reading is always shown to the user first. */
    fun needsConfirmation(command: OfflineCommand): Boolean = command is OfflineCommand.Call || command is OfflineCommand.Text
}
