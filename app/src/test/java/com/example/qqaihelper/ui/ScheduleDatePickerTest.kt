package com.example.qqaihelper.ui

import android.os.Looper
import android.view.View
import androidx.core.util.Pair
import androidx.test.core.app.ActivityScenario
import com.example.qqaihelper.HomeActivity
import com.example.qqaihelper.R
import com.google.android.material.datepicker.MaterialDatePicker
import java.time.Instant
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ScheduleDatePickerTest {
    @Test
    fun restoredDatePickerStillAppliesItsSelection() {
        ActivityScenario.launch(HomeActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val schedule = scheduleOf(activity)
                MaterialDatePicker.Builder.dateRangePicker()
                    .setSelection(Pair(
                        Instant.parse("2026-06-02T00:00:00Z").toEpochMilli(),
                        Instant.parse("2026-06-04T00:00:00Z").toEpochMilli()
                    ))
                    .build()
                    .show(schedule.childFragmentManager, "scheduleDateRange")
                schedule.childFragmentManager.executePendingTransactions()
            }

            scenario.recreate()

            scenario.onActivity { activity ->
                val picker = requireNotNull(
                    scheduleOf(activity).childFragmentManager.findFragmentByTag("scheduleDateRange")
                        as? MaterialDatePicker<*>
                ) { "Date picker was not restored" }
                val confirm = picker.requireDialog()
                    .findViewById<View>(com.google.android.material.R.id.confirm_button)
                assertTrue("restored selection could not be confirmed", confirm.isEnabled)
                confirm.performClick()
            }

            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            var visible = false
            while (!visible && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                scenario.onActivity { activity ->
                    visible = scheduleOf(activity).requireView().findViewById<View>(R.id.scheduleSearchClearDates)
                        .visibility == View.VISIBLE
                }
                if (!visible) Thread.sleep(10)
            }
            assertTrue("date filter was not applied", visible)
        }
    }

    private fun scheduleOf(activity: HomeActivity): ScheduleFragment {
        activity.supportFragmentManager.executePendingTransactions()
        return activity.supportFragmentManager.findFragmentById(R.id.fragmentContainer) as ScheduleFragment
    }
}
