package com.meetdheeran.prism.local

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import java.io.File

/**
 * Where the on-device models live and how they get there.
 *
 * WHY the system DownloadManager: a model is 0.5 to 4 GB. The system service keeps downloading
 * with Prism closed, resumes after a dropped connection, and shows its own progress notification,
 * none of which Prism has to keep a foreground service alive for.
 */
object ModelStore {
    sealed interface State {
        data object Missing : State
        /** [fraction] is 0..1; [waiting] is why it is not moving (no Wi-Fi, retrying), or null. */
        data class Downloading(val fraction: Float, val waiting: String?) : State
        data object Ready : State
        data class Failed(val why: String) : State
    }

    private const val DIR = "models"
    private fun ids(ctx: Context) = ctx.getSharedPreferences("local_models", Context.MODE_PRIVATE)
    private fun manager(ctx: Context) = ctx.getSystemService(DownloadManager::class.java)

    /** Null when the phone has no app storage mounted (very rare). */
    fun file(ctx: Context, model: LocalModel): File? = ctx.getExternalFilesDir(DIR)?.let { File(it, model.fileName) }

    fun state(ctx: Context, model: LocalModel): State {
        val id = ids(ctx).getLong(model.id, -1L)
        if (id != -1L) {
            val query = DownloadManager.Query().setFilterById(id)
            runCatching { manager(ctx).query(query) }.getOrNull()?.use { c ->
                if (c.moveToFirst()) {
                    val status = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                    val reason = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))
                    val done = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                    val fraction = (done.toFloat() / model.bytes).coerceIn(0f, 1f)
                    when (status) {
                        DownloadManager.STATUS_PENDING -> return State.Downloading(fraction, "Starting")
                        DownloadManager.STATUS_RUNNING -> return State.Downloading(fraction, null)
                        DownloadManager.STATUS_PAUSED -> return State.Downloading(
                            fraction,
                            when (reason) {
                                DownloadManager.PAUSED_QUEUED_FOR_WIFI -> "Waiting for Wi-Fi"
                                DownloadManager.PAUSED_WAITING_FOR_NETWORK -> "Waiting for a connection"
                                else -> "Paused, will retry"
                            },
                        )
                        DownloadManager.STATUS_FAILED -> return State.Failed(
                            when (reason) {
                                DownloadManager.ERROR_INSUFFICIENT_SPACE -> "Not enough free space"
                                DownloadManager.ERROR_CANNOT_RESUME, DownloadManager.ERROR_HTTP_DATA_ERROR -> "The download broke off"
                                else -> "The download failed (code $reason)"
                            },
                        )
                    }
                }
            }
        }
        val f = file(ctx, model) ?: return State.Missing
        return when {
            !f.exists() -> State.Missing
            f.length() == model.bytes -> State.Ready
            // A finished download of the wrong size is not the model we tested against.
            else -> State.Failed("The file is incomplete")
        }
    }

    fun ready(ctx: Context, model: LocalModel): Boolean = state(ctx, model) == State.Ready

    /** Starts (or restarts) the download. Returns a sentence when it could not even be queued. */
    fun download(ctx: Context, model: LocalModel): String? {
        val target = file(ctx, model) ?: return "This phone's app storage is not available right now."
        cancel(ctx, model)
        target.delete()
        val request = DownloadManager.Request(Uri.parse(model.url))
            .setTitle("Prism: ${model.label}")
            .setDescription("On-device model")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)
            .setDestinationInExternalFilesDir(ctx, DIR, model.fileName)
        return runCatching {
            ids(ctx).edit().putLong(model.id, manager(ctx).enqueue(request)).apply()
            null
        }.getOrElse { "Couldn't start the download: ${it.message}" }
    }

    private fun cancel(ctx: Context, model: LocalModel) {
        val id = ids(ctx).getLong(model.id, -1L)
        if (id != -1L) runCatching { manager(ctx).remove(id) }
        ids(ctx).edit().remove(model.id).apply()
    }

    fun delete(ctx: Context, model: LocalModel) {
        cancel(ctx, model)
        file(ctx, model)?.delete()
    }
}
