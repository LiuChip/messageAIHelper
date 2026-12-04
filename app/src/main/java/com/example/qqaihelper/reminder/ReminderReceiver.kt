package com.example.qqaihelper.reminder

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.example.qqaihelper.HomeActivity
import com.example.qqaihelper.data.ItemType
import com.example.qqaihelper.data.ScheduleTime

/** Revalidates the database row at delivery time; stale alarms never notify. */
class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ReminderScheduler.ACTION_REMINDER || !intent.hasExtra(ReminderScheduler.EXTRA_ITEM_ID)) {
            return
        }
        val result = goAsync()
        Thread {
            try {
                val item = HomeActivity.graphFor(context).items.get(
                    intent.getLongExtra(ReminderScheduler.EXTRA_ITEM_ID, -1L)
                ) ?: return@Thread
                val stillValid = item.type == ItemType.TASK &&
                    !item.done && item.deletedAt == null && item.mergedInto == null &&
                    ScheduleTime.epoch(item.nextOccurrence ?: item.due) > System.currentTimeMillis() - GRACE_PERIOD_MS
                if (stillValid) ReminderNotifier.showReminder(context, item)
            } finally {
                result.finish()
            }
        }.start()
    }

    private companion object {
        const val GRACE_PERIOD_MS = 60_000L
    }
}
