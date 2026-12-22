package com.meetdheeran.prism.island

import android.app.Notification
import android.graphics.Bitmap
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.ConcurrentHashMap

/**
 * Notification access is granted by the user for ONE reason: it unlocks MediaSessionManager
 * (what is playing) and lets the island show call/timer-style activities. This class keeps:
 *  - album art from media-style notifications (players that don't put art in the session),
 *  - a minimal list of "live" notifications for the island (ongoing calls, timers, navigation).
 *  - the ordinary notifications currently in the shade (icon, app, title, text), in memory only,
 *    for the always-on display's icon row and the island's notification peek.
 * Nothing is written to disk and nothing is forwarded to any server.
 * The user did not select notification summaries or auto-replies; do not add them here. Replying is always the
 * user's own act: they hold a peek and pick or speak the words (see [Reply]).
 */
class PrismNotificationListener : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        runCatching { activeNotifications?.forEach { observe(it); observeOrdinary(it, fresh = false) } }
        MediaWatcher.refresh()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        observe(sbn)
        observeOrdinary(sbn, fresh = true)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        live.remove(sbn.key)
        _activities.value = live.values.toList()
        if (shade.remove(sbn.key) != null) _shade.value = shade.values.sortedByDescending { it.postedAt }
    }

    /** Ordinary, dismissable notifications from other apps: the AOD icon row and the island peek. */
    private fun observeOrdinary(sbn: StatusBarNotification, fresh: Boolean) {
        val n = sbn.notification ?: return
        if (sbn.packageName == packageName || !sbn.isClearable || sbn.isOngoing) return
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        if (n.extras.containsKey(Notification.EXTRA_MEDIA_SESSION)) return
        val icon = runCatching { n.smallIcon?.loadDrawable(this)?.toBitmap(48, 48) }.getOrNull()
        val item = ShadeItem(
            key = sbn.key,
            packageName = sbn.packageName,
            appLabel = runCatching { packageManager.getApplicationLabel(packageManager.getApplicationInfo(sbn.packageName, 0)).toString() }.getOrDefault(sbn.packageName),
            title = n.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty(),
            text = n.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty(),
            icon = icon,
            postedAt = sbn.postTime,
            contentIntent = n.contentIntent,
            largeIcon = runCatching { n.getLargeIcon()?.loadDrawable(this)?.toBitmap(96, 96) }.getOrNull(),
            reply = replyTo(sbn),
        )
        val isUpdate = shade.containsKey(sbn.key)
        shade[sbn.key] = item
        _shade.value = shade.values.sortedByDescending { it.postedAt }
        // Only genuinely new notifications peek; progress updates to an existing one stay quiet.
        if (fresh && !isUpdate && n.flags and Notification.FLAG_ONLY_ALERT_ONCE == 0) _peek.tryEmit(item)
    }

    /** The notification's reply button, if it takes typed text, with the app's and Android's suggested answers. */
    private fun replyTo(sbn: StatusBarNotification): ReplyTo? = runCatching {
        val action = sbn.notification.actions.orEmpty().filter { a -> a.actionIntent != null && a.remoteInputs.orEmpty().any { it.allowFreeFormInput } }
            .let { all -> all.firstOrNull { it.semanticAction == Notification.Action.SEMANTIC_ACTION_REPLY } ?: all.firstOrNull() } ?: return null
        val own = action.remoteInputs.flatMap { it.choices.orEmpty().toList() }
        val ranking = Ranking()
        val smart = if (currentRanking?.getRanking(sbn.key, ranking) == true) ranking.smartReplies else emptyList()
        ReplyTo(action.actionIntent, action.remoteInputs, (own + smart).map { it.toString() })
    }.getOrNull()

    private fun observe(sbn: StatusBarNotification) {
        val n = sbn.notification ?: return
        if (n.extras.containsKey(Notification.EXTRA_MEDIA_SESSION)) {
            val icon = n.getLargeIcon()
            val bmp = icon?.let { runCatching { it.loadDrawable(this)?.toBitmap() }.getOrNull() }
            if (bmp != null) {
                art[sbn.packageName] = bmp
                MediaWatcher.refresh()
            }
            return
        }
        // Ongoing (non-dismissable) notifications with a chronometer or call category are island material.
        val category = n.category
        val ongoing = sbn.isOngoing
        val isCall = category == Notification.CATEGORY_CALL
        val runs = n.extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER, false)
        // A paused timer stops its clock; it stays on the island, or there would be nowhere to resume it.
        val paused = !runs && ongoing && live[sbn.key]?.kind == LiveActivity.Kind.TIMER
        val isTimer = runs || paused || category == Notification.CATEGORY_ALARM
        val isNav = category == Notification.CATEGORY_NAVIGATION
        // Downloads, uploads, installs: anything still showing a progress bar (a spinner only if it's ongoing).
        val max = n.extras.getInt(Notification.EXTRA_PROGRESS_MAX, 0)
        val done = n.extras.getInt(Notification.EXTRA_PROGRESS, 0)
        val indeterminate = n.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE, false)
        val isProgress = sbn.packageName != packageName && ((max > 0 && done < max) || (indeterminate && ongoing))
        if ((ongoing && (isCall || isTimer || isNav)) || isProgress) {
            val title = n.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
            val text = n.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
            val callIntents = if (isCall) listOf("Answer" to "android.answerIntent", "Hang up" to "android.hangUpIntent", "Decline" to "android.declineIntent") else emptyList()
            live[sbn.key] = LiveActivity(
                key = sbn.key,
                packageName = sbn.packageName,
                kind = when { isCall -> LiveActivity.Kind.CALL; isNav -> LiveActivity.Kind.NAVIGATION; isTimer -> LiveActivity.Kind.TIMER; else -> LiveActivity.Kind.PROGRESS },
                title = title,
                text = text,
                whenMs = n.`when`,
                chronometerBase = if (isTimer && !paused) n.`when` else 0L,
                countDown = n.extras.getBoolean(Notification.EXTRA_CHRONOMETER_COUNT_DOWN, false),
                contentIntent = n.contentIntent,
                progress = done,
                progressMax = max,
                indeterminate = indeterminate,
                subText = n.extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString().orEmpty(),
                // Android 12's call style names its buttons in the extras, whatever the language; then the ordinary ones.
                actions = callIntents.mapNotNull { (label, extra) ->
                    @Suppress("DEPRECATION") n.extras.getParcelable<android.app.PendingIntent>(extra)?.let { NoteAction(label, it) }
                } + n.actions.orEmpty().filter { it.actionIntent != null && it.remoteInputs.isNullOrEmpty() && !it.title.isNullOrBlank() }
                    .map { NoteAction(it.title.toString(), it.actionIntent) },
                // The turn arrow, or the caller's photo.
                picture = if (isNav || isCall) runCatching { n.getLargeIcon()?.loadDrawable(this)?.toBitmap(96, 96) }.getOrNull() else null,
            )
            _activities.value = live.values.toList()
        } else if (live.remove(sbn.key) != null) {
            // No longer live (a download finished, say): off the island.
            _activities.value = live.values.toList()
        }
    }

    companion object {
        private val art = ConcurrentHashMap<String, Bitmap>()
        private val live = ConcurrentHashMap<String, LiveActivity>()
        private val _activities = MutableStateFlow<List<LiveActivity>>(emptyList())
        val activities: StateFlow<List<LiveActivity>> = _activities
        fun artFor(pkg: String): Bitmap? = art[pkg]

        private val shade = ConcurrentHashMap<String, ShadeItem>()
        private val _shade = MutableStateFlow<List<ShadeItem>>(emptyList())
        /** Ordinary notifications in the shade right now, newest first. */
        val shadeItems: StateFlow<List<ShadeItem>> = _shade
        private val _peek = MutableSharedFlow<ShadeItem>(extraBufferCapacity = 4)
        /** Fires once per newly posted ordinary notification. */
        val peek: SharedFlow<ShadeItem> = _peek
    }
}

data class LiveActivity(
    val key: String,
    val packageName: String,
    val kind: Kind,
    val title: String,
    val text: String,
    val whenMs: Long,
    val chronometerBase: Long,
    val countDown: Boolean,
    val contentIntent: android.app.PendingIntent?,
    /** Downloads, uploads, installs: how far along ([progress] of [progressMax]), or [indeterminate]. */
    val progress: Int = 0,
    val progressMax: Int = 0,
    val indeterminate: Boolean = false,
    val subText: String = "",
    /** The notification's own buttons. */
    val actions: List<NoteAction> = emptyList(),
    /** Navigation: the turn arrow. A call: the caller's photo. */
    val picture: Bitmap? = null,
) {
    enum class Kind { CALL, TIMER, NAVIGATION, PROGRESS }

    /** 0–1, or null when it doesn't say how far along. */
    val fraction: Float? get() = if (progressMax > 0 && !indeterminate) (progress.toFloat() / progressMax).coerceIn(0f, 1f) else null
}

/** One ordinary notification, held in memory only. [icon] is the app's monochrome status-bar icon. */
data class ShadeItem(
    val key: String,
    val packageName: String,
    val appLabel: String,
    val title: String,
    val text: String,
    val icon: Bitmap?,
    val postedAt: Long,
    val contentIntent: android.app.PendingIntent?,
    /** The sender's photo (a chat app's contact picture), when the notification has one. */
    val largeIcon: Bitmap? = null,
    /** Set when the app lets you answer from the notification. */
    val reply: ReplyTo? = null,
)
