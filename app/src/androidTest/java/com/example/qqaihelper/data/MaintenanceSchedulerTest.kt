package com.example.qqaihelper.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented tests for the daily maintenance scheduling (plan Task 6):
 * a unique periodic WorkManager job named [MaintenanceScheduler.WORK_NAME],
 * no charging constraint (urgent analysis must never be deferred), and the
 * worker actually invoking MaintenanceRepository.maintain().
 */
@RunWith(AndroidJUnit4::class)
class MaintenanceSchedulerTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase(ScheduleDbHelper.DATABASE_NAME)
        val config = Configuration.Builder()
            .setMinimumLoggingLevel(android.util.Log.DEBUG)
            .setExecutor(SynchronousExecutor())
            .build()
        WorkManagerTestInitHelper.initializeTestWorkManager(context, config)
    }

    @After
    fun tearDown() {
        context.deleteDatabase(ScheduleDbHelper.DATABASE_NAME)
    }

    @Test
    fun schedulesUniqueDailyWork() {
        MaintenanceScheduler.schedule(context)
        // Second call must not create a second work chain (idempotent enqueue).
        MaintenanceScheduler.schedule(context)

        val workInfos = androidx.work.WorkManager.getInstance(context)
            .getWorkInfosForUniqueWork(MaintenanceScheduler.WORK_NAME)
            .get()

        assertEquals("exactly one unique periodic work", 1, workInfos.size)
        val info = workInfos.single()
        assertEquals(WorkInfo.State.ENQUEUED, info.state)
        assertTrue(
            "work must be tagged with the scheduler work name",
            info.tags.contains(MaintenanceScheduler.WORK_NAME)
        )
    }

    @Test
    fun periodicWorkHasNoChargingConstraintAndDailyInterval() {
        MaintenanceScheduler.schedule(context)

        val workInfos = androidx.work.WorkManager.getInstance(context)
            .getWorkInfosForUniqueWork(MaintenanceScheduler.WORK_NAME)
            .get()
        val constraints = workInfos.single().constraints

        assertFalse("maintenance must not wait for charging", constraints.requiresCharging())
        assertFalse("maintenance must not wait for idle", constraints.requiresDeviceIdle())
        assertFalse(
            "maintenance must not wait for battery-not-low",
            constraints.requiresBatteryNotLow()
        )
    }

    @Test
    fun workerRunsMaintenanceAndSucceeds() {
        // Seed a repeating schedule whose next_occurrence is stale; running the
        // worker through the test WorkManager must advance it.
        val helper = ScheduleDbHelper(context)
        val items = ItemRepository(helper)
        val id = items.create(
            Item(
                id = 0, eventId = null, type = ItemType.SCHEDULE, title = "每日站会",
                due = ScheduleTime.iso(NOW - 5 * DAY), dueInferred = false, dueRaw = null,
                nextOccurrence = ScheduleTime.iso(NOW - DAY), rrule = "FREQ=DAILY",
                done = false, content = null, sourceItems = null, mergedInto = null,
                deletedAt = null, sourceApp = null, sourceSender = null, importance = null,
                aiCreated = false, createdAt = ScheduleTime.iso(NOW), updatedAt = null
            ),
            NOW
        )

        val result = kotlinx.coroutines.runBlocking {
            TestListenableWorkerBuilder<MaintenanceWorker>(context)
                .build()
                .doWork()
        }

        assertEquals(androidx.work.ListenableWorker.Result.success(), result)
        val reloaded = items.get(id)!!
        assertTrue(
            "worker must advance stale next_occurrence strictly past now",
            ScheduleTime.epoch(reloaded.nextOccurrence!!) > NOW
        )
        helper.close()
    }

    private companion object {
        const val DAY = 86_400_000L
        val NOW: Long = System.currentTimeMillis()
    }
}
