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
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import io.github.androidimdad.agypocket.MainActivity
import io.github.androidimdad.agypocket.R
import io.github.androidimdad.agypocket.hub.Notifier
import io.github.androidimdad.agypocket.protocol.Card
import io.github.androidimdad.agypocket.protocol.CardKind
import io.github.androidimdad.agypocket.protocol.Session

/**
 * Android notifications for Mac events. Each alert is tagged `<mac id>/<session id>`
 * with one id per kind, so a newer alert of the same kind replaces the older one.
 * Alerts have no action buttons; tapping one opens that session.
 */
class AndroidNotifier(context: Context) : Notifier {
    private val context = context.applicationContext
    private val manager = NotificationManagerCompat.from(this.context)

    override fun newSession(macId: String, macName: String, session: Session) {
        val title = context.getString(R.string.notif_new_session_title, projectName(session))
        val text = context.getString(R.string.notif_new_session_text, macName, session.cwd)
        post(
            tag(macId, session.id),
            ID_NEW_SESSION,
            builder(CHANNEL_NEW_SESSION, macId, session.id)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .build(),
        )
    }

    override fun needsInput(macId: String, macName: String, session: Session, card: Card) {
        val title = context.getString(R.string.notif_needs_input_title, projectName(session), card.title)
        val options = card.options.joinToString("\n") { option ->
            if (card.kind == CardKind.TRUST) option.label else "${option.index}. ${option.label}"
        }
        val full = listOf(card.question, options).filter { it.isNotBlank() }.joinToString("\n")
        post(
            tag(macId, session.id),
            ID_NEEDS_INPUT,
            builder(CHANNEL_NEEDS_INPUT, macId, session.id)
                .setContentTitle(title)
                .setContentText(card.question.ifBlank { options })
                .setSubText(macName)
                .setStyle(NotificationCompat.BigTextStyle().setBigContentTitle(title).bigText(full))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_REMINDER)
                .build(),
        )
    }

    override fun cancelNeedsInput(macId: String, sessionId: String) {
        manager.cancel(tag(macId, sessionId), ID_NEEDS_INPUT)
    }

    override fun finished(macId: String, macName: String, session: Session) {
        val title = context.getString(R.string.notif_finished_title, projectName(session))
        val text = context.getString(R.string.notif_finished_text, macName)
        post(
            tag(macId, session.id),
            ID_FINISHED,
            builder(CHANNEL_FINISHED, macId, session.id)
                .setContentTitle(title)
                .setContentText(text)
                .build(),
        )
    }

    override fun retainNeedsInput(macId: String, openCardSessions: Set<String>) {
        val prefix = "$macId/"
        manager.activeNotifications
            .filter { it.id == ID_NEEDS_INPUT && it.tag?.startsWith(prefix) == true }
            .filter { it.tag.removePrefix(prefix) !in openCardSessions }
            .forEach { manager.cancel(it.tag, it.id) }
    }

    override fun cancelAll(macId: String) {
        val prefix = "$macId/"
        manager.activeNotifications
            .filter { it.tag?.startsWith(prefix) == true }
            .forEach { manager.cancel(it.tag, it.id) }
    }

    /** The persistent notification of [ConnectionService]. */
    fun serviceNotification(connected: Int, paired: Int): Notification {
        val text = if (connected == 0) {
            context.resources.getQuantityString(R.plurals.service_not_connected, paired, paired)
        } else {
            context.resources.getQuantityString(R.plurals.service_connected, connected, connected)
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

    private fun builder(channel: String, macId: String, sessionId: String): NotificationCompat.Builder =
        NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_stat_agy)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(sessionPendingIntent(macId, sessionId))
            .setAutoCancel(true)
            .setShowWhen(true)
            .setWhen(System.currentTimeMillis())

    private fun sessionPendingIntent(macId: String, sessionId: String): PendingIntent =
        PendingIntent.getActivity(
            context,
            0,
            MainActivity.sessionIntent(context, macId, sessionId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    private fun post(tag: String, id: Int, notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        manager.notify(tag, id, notification)
    }

    private fun projectName(session: Session): String =
        session.project.ifBlank { session.cwd.trimEnd('/').substringAfterLast('/') }.ifBlank { session.id.take(8) }

    companion object {
        const val CHANNEL_SERVICE = "service"
        const val CHANNEL_NEW_SESSION = "new_session"
        const val CHANNEL_NEEDS_INPUT = "needs_input"
        const val CHANNEL_FINISHED = "finished"

        const val ID_SERVICE = 1
        private const val ID_NEW_SESSION = 10
        private const val ID_NEEDS_INPUT = 11
        private const val ID_FINISHED = 12

        private fun tag(macId: String, sessionId: String) = "$macId/$sessionId"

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
                ),
            )
        }
    }
}
