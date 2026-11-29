package io.github.androidimdad.agypocket.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import io.github.androidimdad.agypocket.MainActivity
import io.github.androidimdad.agypocket.R
import io.github.androidimdad.agypocket.hub.AlertBook
import io.github.androidimdad.agypocket.hub.AlertKeys
import io.github.androidimdad.agypocket.hub.AlertPlanner
import io.github.androidimdad.agypocket.hub.AlertTarget
import io.github.androidimdad.agypocket.hub.Notifier
import io.github.androidimdad.agypocket.hub.SessionAlert
import io.github.androidimdad.agypocket.hub.ShowingAlert
import io.github.androidimdad.agypocket.hub.SummaryPlan
import io.github.androidimdad.agypocket.protocol.Card
import io.github.androidimdad.agypocket.protocol.CardKind
import io.github.androidimdad.agypocket.protocol.Session
import io.github.androidimdad.agypocket.update.Release
import io.github.androidimdad.agypocket.update.ReleaseCheck
import io.github.androidimdad.agypocket.update.UpdateNotifier
import java.util.concurrent.ConcurrentHashMap

/**
 * Android notifications for Mac events, following the decisions in [AlertKeys] and
 * [AlertPlanner]:
 *
 * - one alerting notification per session (tag `<mac id>/<session id>`, one shared id),
 *   so "new session", "needs input" and "finished" replace each other while each still
 *   goes to its own channel;
 * - one explicit group per Mac with an app-built summary, so Android never bundles the
 *   alerts itself (tapping its bundle only opened the Macs list);
 * - a distinct PendingIntent per tap target.
 *
 * Alerts have no action buttons. Tapping one opens its session; tapping the summary
 * opens the session when only one is alerting, otherwise that Mac's sessions.
 */
class AndroidNotifier(context: Context) : Notifier, UpdateNotifier {
    private val context = context.applicationContext
    private val manager = NotificationManagerCompat.from(this.context)
    private val book = AlertBook()
    private val macNames = ConcurrentHashMap<String, String>()

    override fun newSession(macId: String, macName: String, session: Session) {
        val title = context.getString(R.string.notif_new_session_title, projectName(session))
        val text = context.getString(R.string.notif_new_session_text, macName, session.cwd)
        postAlert(macId, macName, session.id, SessionAlert.NEW_SESSION, title) {
            it.setContentText(text).setStyle(NotificationCompat.BigTextStyle().bigText(text))
        }
    }

    override fun needsInput(macId: String, macName: String, session: Session, card: Card) {
        val title = context.getString(R.string.notif_needs_input_title, projectName(session), card.title)
        val options = card.options.joinToString("\n") { option ->
            if (card.kind == CardKind.TRUST) option.label else "${option.index}. ${option.label}"
        }
        val headline = card.summary?.takeIf { it.isNotBlank() } ?: card.question
        val full = listOf(headline, card.question.takeIf { it != headline }.orEmpty(), options)
            .filter { it.isNotBlank() }
            .joinToString("\n")
        postAlert(macId, macName, session.id, SessionAlert.NEEDS_INPUT, title) {
            it.setContentText(headline.ifBlank { options })
                .setSubText(macName)
                .setStyle(NotificationCompat.BigTextStyle().setBigContentTitle(title).bigText(full))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_REMINDER)
        }
    }

    override fun cancelNeedsInput(macId: String, sessionId: String) {
        if (!AlertPlanner.removeOnCardResolved(kindOf(macId, sessionId))) return
        manager.cancel(AlertKeys.sessionTag(macId, sessionId), AlertKeys.SESSION_ALERT_ID)
        apply(macId, book.removed(macId, sessionId))
    }

    override fun sessionEnded(macId: String, sessionId: String) {
        val plan = book.sessionEnded(macId, sessionId)
        // Also an alert posted before this process started (the book forgot it).
        val onScreen = activeAlerts(macId)[sessionId]
        if (plan == null && !AlertPlanner.removeOnSessionEnded(onScreen)) return
        manager.cancel(AlertKeys.sessionTag(macId, sessionId), AlertKeys.SESSION_ALERT_ID)
        apply(macId, plan ?: book.summary(macId))
    }

    override fun finished(macId: String, macName: String, session: Session) {
        val title = context.getString(R.string.notif_finished_title, projectName(session))
        val text = context.getString(R.string.notif_finished_text, macName)
        postAlert(macId, macName, session.id, SessionAlert.FINISHED, title) { it.setContentText(text) }
    }

    override fun retainNeedsInput(macId: String, openCardSessions: Set<String>) {
        val (gone, plan) = book.removeWhere(macId) {
            it.kind == SessionAlert.NEEDS_INPUT && it.sessionId !in openCardSessions
        }
        // Also alerts posted before this process started (the book forgot them).
        val stale = activeAlerts(macId)
            .filter { (sessionId, kind) -> kind == SessionAlert.NEEDS_INPUT && sessionId !in openCardSessions }
            .keys
        (gone + stale).toSet().forEach { manager.cancel(AlertKeys.sessionTag(macId, it), AlertKeys.SESSION_ALERT_ID) }
        apply(macId, plan)
    }

    /** The kind of the session's alert, from memory or from the notification itself. */
    private fun kindOf(macId: String, sessionId: String): SessionAlert? =
        book.kindOf(macId, sessionId) ?: activeAlerts(macId)[sessionId]

    /** Session alerts of [macId] on screen now, by session id. */
    private fun activeAlerts(macId: String): Map<String, SessionAlert> =
        manager.activeNotifications
            .filter { it.id == AlertKeys.SESSION_ALERT_ID }
            .mapNotNull { sbn ->
                val sessionId = AlertKeys.sessionIdOf(sbn.tag, macId) ?: return@mapNotNull null
                val kind = sbn.notification.extras.getString(EXTRA_KIND)
                    ?.let { name -> SessionAlert.entries.firstOrNull { it.name == name } }
                    ?: return@mapNotNull null
                sessionId to kind
            }
            .toMap()

    override fun cancelAll(macId: String) {
        book.clear(macId)
        manager.activeNotifications
            .filter { AlertKeys.sessionIdOf(it.tag, macId) != null || it.tag == AlertKeys.summaryTag(macId) }
            .forEach { manager.cancel(it.tag, it.id) }
        manager.cancel(AlertKeys.summaryTag(macId), AlertKeys.SUMMARY_ID)
    }

    /**
     * Drops alerts of [macId] that are no longer on screen (tapped or swiped away) and
     * updates the group summary. Called when a notification tap opens the app.
     */
    fun reconcile(macId: String) {
        val onScreen = manager.activeNotifications
            .filter { it.id == AlertKeys.SESSION_ALERT_ID }
            .mapNotNullTo(HashSet()) { AlertKeys.sessionIdOf(it.tag, macId) }
        apply(macId, book.reconcile(macId, onScreen))
    }

    /** A newer agy-pocket release: a quiet notification that opens its release page. */
    override fun updateAvailable(release: Release) {
        val intent = releasePageIntent(release.url) ?: return
        val open = PendingIntent.getActivity(
            context,
            AlertKeys.UPDATE_ID,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_UPDATES)
            .setSmallIcon(R.drawable.ic_stat_agy)
            .setContentTitle(context.getString(R.string.update_available_title, release.version.toString()))
            .setContentText(context.getString(R.string.update_available_text))
            .setContentIntent(open)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_RECOMMENDATION)
            .build()
        post(null, AlertKeys.UPDATE_ID, notification)
    }

    /** The persistent notification of [ConnectionService]; [counts] is null until they are known. */
    fun serviceNotification(counts: ServiceCounts?): Notification {
        val text = when {
            counts == null -> context.getString(R.string.service_starting)
            counts.connected == 0 ->
                context.resources.getQuantityString(R.plurals.service_not_connected, counts.paired, counts.paired)
            else -> context.resources.getQuantityString(R.plurals.service_connected, counts.connected, counts.connected)
        }
        val open = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(context, CHANNEL_SERVICE)
            .setSmallIcon(R.drawable.ic_stat_agy)
            .setContentTitle(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setSilent(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun postAlert(
        macId: String,
        macName: String,
        sessionId: String,
        kind: SessionAlert,
        title: String,
        configure: (NotificationCompat.Builder) -> NotificationCompat.Builder,
    ) {
        if (macName.isNotBlank()) macNames[macId] = macName
        val target = AlertTarget.Session(macId, sessionId)
        val notification = configure(
            NotificationCompat.Builder(context, channelFor(kind))
                .setSmallIcon(R.drawable.ic_stat_agy)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setContentTitle(title)
                .setContentIntent(pendingIntent(target))
                .setAutoCancel(true)
                .setShowWhen(true)
                .setWhen(System.currentTimeMillis())
                .setGroup(AlertKeys.groupKey(macId))
                .addExtras(Bundle().apply { putString(EXTRA_KIND, kind.name) }),
        ).build()
        if (post(AlertKeys.sessionTag(macId, sessionId), AlertKeys.SESSION_ALERT_ID, notification)) {
            apply(macId, book.posted(macId, ShowingAlert(sessionId, kind, title)))
        }
    }

    /** Posts, updates or removes the group summary of [macId]. */
    private fun apply(macId: String, plan: SummaryPlan) {
        when (plan) {
            SummaryPlan.Remove -> manager.cancel(AlertKeys.summaryTag(macId), AlertKeys.SUMMARY_ID)
            is SummaryPlan.Show -> {
                val name = macNames[macId].orEmpty().ifBlank { context.getString(R.string.app_name) }
                val style = NotificationCompat.InboxStyle().setBigContentTitle(name)
                plan.lines.forEach { style.addLine(it) }
                val summary = NotificationCompat.Builder(context, channelFor(plan.top))
                    .setSmallIcon(R.drawable.ic_stat_agy)
                    .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                    .setContentTitle(name)
                    .setContentText(plan.lines.first())
                    .setStyle(style)
                    .setContentIntent(pendingIntent(plan.target))
                    .setAutoCancel(true)
                    .setGroup(AlertKeys.groupKey(macId))
                    .setGroupSummary(true)
                    // The children alert; the summary only holds them together.
                    .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
                    .setSilent(true)
                    .build()
                post(AlertKeys.summaryTag(macId), AlertKeys.SUMMARY_ID, summary)
            }
        }
    }

    private fun channelFor(kind: SessionAlert): String = when (kind) {
        SessionAlert.NEW_SESSION -> CHANNEL_NEW_SESSION
        SessionAlert.NEEDS_INPUT -> CHANNEL_NEEDS_INPUT
        SessionAlert.FINISHED -> CHANNEL_FINISHED
    }

    private fun pendingIntent(target: AlertTarget): PendingIntent =
        PendingIntent.getActivity(
            context,
            AlertKeys.requestCode(target),
            MainActivity.intentFor(context, target),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    /** Returns false when notifications are not permitted. */
    private fun post(tag: String?, id: Int, notification: Notification): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        manager.notify(tag, id, notification)
        return true
    }

    private fun projectName(session: Session): String =
        session.project.ifBlank { session.cwd.trimEnd('/').substringAfterLast('/') }.ifBlank { session.id.take(8) }

    companion object {
        const val CHANNEL_SERVICE = "service"
        const val CHANNEL_NEW_SESSION = "new_session"
        const val CHANNEL_NEEDS_INPUT = "needs_input"
        const val CHANNEL_FINISHED = "finished"
        const val CHANNEL_UPDATES = "updates"

        const val ID_SERVICE = AlertKeys.SERVICE_ID
        private const val EXTRA_KIND = "io.github.androidimdad.agypocket.alert_kind"

        /** Opens an agy-pocket release page in the browser; null for any other URL. */
        fun releasePageIntent(url: String): Intent? {
            if (!ReleaseCheck.isReleasePage(url)) return null
            return Intent(Intent.ACTION_VIEW, url.toUri())
                .addCategory(Intent.CATEGORY_BROWSABLE)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        fun createChannels(context: Context) {
            val manager = context.getSystemService(NotificationManager::class.java)
            fun channel(id: String, nameRes: Int, descriptionRes: Int, importance: Int) =
                NotificationChannel(id, context.getString(nameRes), importance).apply {
                    description = context.getString(descriptionRes)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                }
            manager.createNotificationChannels(
                listOf(
                    channel(
                        CHANNEL_NEW_SESSION,
                        R.string.channel_new_session,
                        R.string.channel_new_session_description,
                        NotificationManager.IMPORTANCE_DEFAULT,
                    ),
                    channel(
                        CHANNEL_NEEDS_INPUT,
                        R.string.channel_needs_input,
                        R.string.channel_needs_input_description,
                        NotificationManager.IMPORTANCE_HIGH,
                    ),
                    channel(
                        CHANNEL_FINISHED,
                        R.string.channel_finished,
                        R.string.channel_finished_description,
                        NotificationManager.IMPORTANCE_DEFAULT,
                    ),
                    channel(
                        CHANNEL_SERVICE,
                        R.string.channel_service,
                        R.string.channel_service_description,
                        NotificationManager.IMPORTANCE_LOW,
                    ).apply { setShowBadge(false) },
                    channel(
                        CHANNEL_UPDATES,
                        R.string.channel_updates,
                        R.string.channel_updates_description,
                        NotificationManager.IMPORTANCE_LOW,
                    ),
                ),
            )
        }
    }
}
