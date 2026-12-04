package com.example.qqaihelper.reminder

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.example.qqaihelper.HomeActivity
import com.example.qqaihelper.data.inTransaction

/** Revalidates the database row at delivery time; stale alarms never notify. */
class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ReminderScheduler.ACTION_REMINDER) return
        val itemId = intent.getLongExtra(ReminderScheduler.EXTRA_ITEM_ID, -1)
        val triggerAt = intent.getLongExtra(ReminderScheduler.EXTRA_TRIGGER_AT, -1)
        if (itemId < 0 || triggerAt < 0 || triggerAt > System.currentTimeMillis()) return
        val result = goAsync()
        Thread {
            try {
                val graph = HomeActivity.graphFor(context)
                val db = graph.helper.writableDatabase
                val item = db.inTransaction {
                    if (ReminderStore.currentTrigger(db, itemId) == triggerAt) graph.items.get(itemId) else null
                } ?: return@Thread
                val restoreReplay = intent.getBooleanExtra(ReminderScheduler.EXTRA_RESTORE_REPLAY, false)
                ReminderNotifier.showReminder(context, item, onlyAlertOnce = restoreReplay)
            } finally {
                result?.finish()
            }
        }.start()
    }
}
