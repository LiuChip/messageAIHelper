package com.example.qqaihelper.reminder

import android.content.Context

/** Persistent in-app warning: never depend on notification permission for alarm disclosure. */
class ReminderFallbackStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    fun markInexact() = preferences.edit().putBoolean(KEY_INEXACT, true).apply()

    fun hasInexactReminder(): Boolean = preferences.getBoolean(KEY_INEXACT, false)

    private companion object {
        const val NAME = "reminder_fallback"
        const val KEY_INEXACT = "inexact"
    }
}
