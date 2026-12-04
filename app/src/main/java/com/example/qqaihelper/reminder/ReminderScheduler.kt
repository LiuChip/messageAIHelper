package com.example.qqaihelper.reminder

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationManagerCompat
import com.example.qqaihelper.data.Item
import com.example.qqaihelper.data.ItemType
import com.example.qqaihelper.data.ScheduleTime

/** Schedules one-shot local reminders for open tasks. */
class ReminderScheduler(private val context: Context) {
    private val alarms = context.getSystemService(AlarmManager::class.java)

    fun sync(item: Item) {
        if (item.type != ItemType.TASK || item.done) {
            cancel(item.id)
            return
        }
        val triggerAt = ScheduleTime.epoch(item.nextOccurrence ?: item.due)
        if (triggerAt <= System.currentTimeMillis()) {
            cancel(item.id)
            return
        }
        val reminder = requireNotNull(reminderIntent(item.id, PendingIntent.FLAG_UPDATE_CURRENT))
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarms.canScheduleExactAlarms()) {
            alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, reminder)
        } else {
            alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, reminder)
            notifyInexactFallback()
        }
    }

    fun cancel(itemId: Long) {
        reminderIntent(itemId, PendingIntent.FLAG_NO_CREATE)?.let {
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

    private fun reminderIntent(itemId: Long, extraFlags: Int): PendingIntent? =
        PendingIntent.getBroadcast(
            context,
            itemId.hashCode(),
            Intent(ACTION_REMINDER)
                .setPackage(context.packageName)
                .setData(Uri.parse("qqaihelper://reminder/$itemId"))
                .putExtra(EXTRA_ITEM_ID, itemId),
            PendingIntent.FLAG_IMMUTABLE or extraFlags
        )

    companion object {
        const val ACTION_REMINDER = "com.example.qqaihelper.action.REMINDER"
        const val EXTRA_ITEM_ID = "itemId"
    }
}
