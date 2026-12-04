package com.example.qqaihelper.reminder

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationManagerCompat
import com.example.qqaihelper.data.Item
import com.example.qqaihelper.HomeActivity

/** Schedules one-shot local reminders for open tasks. */
class ReminderScheduler(private val context: Context) {
    private val alarms = context.getSystemService(AlarmManager::class.java)

    fun sync(item: Item) = reconcile(item.id)

    fun reconcile(itemId: Long) = reconcile(HomeActivity.graphFor(context).helper.readableDatabase, itemId)

    internal fun reconcile(db: SQLiteDatabase, itemId: Long, restoreReplay: Boolean = false) = synchronized(RECONCILE_LOCK) {
        val triggerAt = ReminderStore.currentTrigger(db, itemId)
        cancelPending(itemId, explicit = false)
        if (triggerAt == null) {
            cancelPending(itemId, explicit = true)
            return@synchronized
        }
        // An ordinary update preserves valid already-due alarms, but restore recovery may
        // be installing one for the first time after its trigger has elapsed.
        val overdueReplay = triggerAt <= System.currentTimeMillis()
        if (overdueReplay && !restoreReplay) return@synchronized
        val reminder = requireNotNull(reminderIntent(
            itemId, PendingIntent.FLAG_UPDATE_CURRENT, triggerAt = triggerAt, restoreReplay = overdueReplay
        ))
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarms.canScheduleExactAlarms()) {
            alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, reminder)
        } else {
            alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, reminder)
            notifyInexactFallback()
        }
    }

    fun reconcileEvent(eventId: Long) {
        val db = HomeActivity.graphFor(context).helper.readableDatabase
        ReminderStore.eventTaskIds(db, eventId).forEach(::reconcile)
    }

    fun cancel(itemId: Long) = synchronized(RECONCILE_LOCK) {
        cancelPending(itemId, explicit = false)
        cancelPending(itemId, explicit = true)
    }

    private fun cancelPending(itemId: Long, explicit: Boolean) {
        reminderIntent(itemId, PendingIntent.FLAG_NO_CREATE, explicit)?.let {
            alarms.cancel(it)
            it.cancel()
        }
    }

    /** API31+ 降级为系统允许的近似提醒，必须让用户知道可能不准点。 */
    private fun notifyInexactFallback() {
        ReminderFallbackStore(context).markInexact()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !NotificationManagerCompat.from(context).areNotificationsEnabled()) return
        ReminderNotifier.showInexactFallback(context)
    }

    private fun reminderIntent(
        itemId: Long, extraFlags: Int, explicit: Boolean = true, triggerAt: Long? = null,
        restoreReplay: Boolean = false
    ): PendingIntent? = PendingIntent.getBroadcast(
        context,
        itemId.hashCode(),
        Intent(ACTION_REMINDER).setPackage(context.packageName)
            .setData(Uri.parse("qqaihelper://reminder/$itemId"))
            .putExtra(EXTRA_ITEM_ID, itemId).apply {
                if (explicit) setClass(context, ReminderReceiver::class.java)
                triggerAt?.let { putExtra(EXTRA_TRIGGER_AT, it) }
                if (restoreReplay) putExtra(EXTRA_RESTORE_REPLAY, true)
            },
        PendingIntent.FLAG_IMMUTABLE or extraFlags
    )

    companion object {
        private val RECONCILE_LOCK = Any()
        const val ACTION_REMINDER = "com.example.qqaihelper.action.REMINDER"
        const val EXTRA_ITEM_ID = "itemId"
        const val EXTRA_TRIGGER_AT = "triggerAt"
        internal const val EXTRA_RESTORE_REPLAY = "restoreReplay"
    }
}
