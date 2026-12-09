package dev.sudharsana.babbleflow

import androidx.work.NetworkType
import androidx.work.WorkManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Duration
import java.time.ZoneId
import java.time.ZonedDateTime

/** Automatic backups (ADR-008 G8): what WorkManager is asked for, who is told when, and what the screen sends. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GoogleBackupScheduleTest {
    private val zone = ZoneId.of("Europe/Paris")
    private fun at(h: Int, m: Int = 0) = ZonedDateTime.of(2026, 11, 3, h, m, 0, 0, zone)

    // --- Constraints and requests ---

    @Test fun `constraints follow the settings, and Back up now ignores charging`() {
        val strict = ScheduleSettings(ScheduleSettings.DAILY, wifiOnly = true, chargingOnly = true)
        val automatic = GoogleBackupScheduler.constraints(strict, scheduled = true)
        assertEquals(NetworkType.UNMETERED, automatic.requiredNetworkType); assertTrue(automatic.requiresCharging()); assertTrue(automatic.requiresBatteryNotLow())
        val now = GoogleBackupScheduler.constraints(strict, scheduled = false)
        assertEquals(NetworkType.UNMETERED, now.requiredNetworkType); assertFalse("the user is present: charging is not required", now.requiresCharging()); assertFalse(now.requiresBatteryNotLow())
        val loose = GoogleBackupScheduler.constraints(ScheduleSettings(ScheduleSettings.WEEKLY, wifiOnly = false, chargingOnly = false), scheduled = true)
        assertEquals("mobile data is allowed only when the user allowed it, and never while roaming", NetworkType.NOT_ROAMING, loose.requiredNetworkType)
        assertFalse(loose.requiresCharging()); assertTrue("battery not low stays", loose.requiresBatteryNotLow())
    }

    @Test fun `the defaults are off, on Wi-Fi, while charging`() {
        assertEquals(ScheduleSettings("off", true, true), ScheduleSettings())
        assertFalse(ScheduleSettings().automatic)
        assertNull(GoogleBackupScheduler.request(ScheduleSettings()))
    }

    @Test fun `daily and weekly requests have the right period, window, constraints, backoff and mark`() {
        for ((mode, days) in listOf(ScheduleSettings.DAILY to 1L, ScheduleSettings.WEEKLY to 7L)) {
            val settings = ScheduleSettings(mode, wifiOnly = false, chargingOnly = true)
            val spec = GoogleBackupScheduler.request(settings, at(10))!!.workSpec
            assertEquals(Duration.ofDays(days).toMillis(), spec.intervalDuration)
            assertEquals(Duration.ofHours(6).toMillis(), spec.flexDuration)
            assertEquals("the window opens at 02:00 of the second night, 40 h away; WorkManager adds 18 h itself", Duration.ofHours(22).toMillis(), spec.initialDelay)
            assertEquals(NetworkType.NOT_ROAMING, spec.constraints.requiredNetworkType); assertTrue(spec.constraints.requiresCharging())
            assertEquals(androidx.work.BackoffPolicy.EXPONENTIAL, spec.backoffPolicy); assertEquals(Duration.ofMinutes(30).toMillis(), spec.backoffDelayDuration)
            assertTrue(spec.input.getBoolean(GoogleBackupScheduler.INPUT_SCHEDULED, false))
            assertEquals(GoogleBackupWorker::class.java.name, spec.workerClassName)
        }
    }

    /** When WorkManager itself would first run the request: the start of its first window. */
    private fun firstWindowStart(settings: ScheduleSettings, now: ZonedDateTime): ZonedDateTime {
        val spec = GoogleBackupScheduler.request(settings, now)!!.workSpec
        spec.lastEnqueueTime = now.toInstant().toEpochMilli()
        return java.time.Instant.ofEpochMilli(spec.calculateNextRunTime()).atZone(zone)
    }

    @Test fun `the first automatic run window opens at 02 00 local time, not 18 hours later`() {
        for (mode in listOf(ScheduleSettings.DAILY, ScheduleSettings.WEEKLY)) for (h in listOf(0, 1, 2, 3, 10, 15, 20, 23)) for (m in listOf(0, 30)) {
            val now = at(h, m)
            val start = firstWindowStart(ScheduleSettings(mode), now)
            assertEquals("$mode from $h:$m", 2, start.hour); assertEquals(0, start.minute)
            val lead = if (mode == ScheduleSettings.DAILY) Duration.ofHours(0) else Duration.ofDays(6)
            val wait = Duration.between(now, start)
            assertTrue("$mode from $h:$m waits $wait", wait > lead && wait <= lead.plusHours(48))
            if (mode == ScheduleSettings.DAILY) assertTrue("a daily schedule starts within about two days: $wait", wait <= Duration.ofHours(48))
        }
    }

    @Test fun `a daily schedule first runs at 02 00 of a night, never at the 20 00 the old delay gave`() {
        // WorkManager opens the first window 18 hours (a day minus the 6 hour flex) after the delay at the earliest, so the first night that is far
        // enough away is used: from 15:30 that is 02:00 the night after next, not the 09:30 to 15:30 window that the next night would force.
        assertEquals(at(2).plusDays(2), firstWindowStart(ScheduleSettings(ScheduleSettings.DAILY), at(15, 30)))
        assertEquals(at(2).plusDays(1), firstWindowStart(ScheduleSettings(ScheduleSettings.DAILY), at(1)))
        // The old delay (to the next 02:00) put the window at 20:00 the next day.
        val old = Duration.between(at(10), at(2).plusDays(1)).plus(Duration.ofHours(18))
        assertEquals(20, at(10).plus(old).hour)
    }

    @Test fun `the delay is never negative`() {
        for (h in 0..23) for (period in listOf(Duration.ofDays(1), Duration.ofDays(7))) assertFalse(GoogleBackupScheduler.initialDelay(at(h), period).isNegative)
    }

    @Test fun `no foreground service or expedited work is used`() {
        val spec = GoogleBackupScheduler.request(ScheduleSettings(ScheduleSettings.DAILY), at(3))!!.workSpec
        assertFalse(spec.expedited)
    }

    @Test fun `applying the settings queues the periodic work, updates it in place and cancels it when off`() {
        val app = RuntimeEnvironment.getApplication()
        runCatching { WorkManager.initialize(app, androidx.work.Configuration.Builder().setExecutor { it.run() }.build()) }
        val manager = WorkManager.getInstance(app)
        fun infos() = manager.getWorkInfosForUniqueWork(GoogleBackupRuntime.WORK_PERIODIC).get().filter { !it.state.isFinished }
        GoogleBackupScheduler.apply(app, ScheduleSettings(ScheduleSettings.DAILY))
        assertEquals(1, infos().size)
        GoogleBackupScheduler.apply(app, ScheduleSettings(ScheduleSettings.WEEKLY, wifiOnly = false, chargingOnly = false))
        assertEquals("updated, not doubled", 1, infos().size)
        GoogleBackupScheduler.apply(app, ScheduleSettings(ScheduleSettings.OFF))
        assertTrue(infos().isEmpty())
    }

    // --- Who is told, and when ---

    private fun runs(vararg codes: String) = codes.mapIndexed { i, c -> BackupRun(1_000L + i, c) }
    private val week = 7 * 24 * 3_600_000L

    @Test fun `three failures in a row that need the user give a notice, fewer do not`() {
        for (code in BackupAlert.CODES) {
            assertNull(BackupAlert.due(runs(code, code), true, 5_000, 1_000, null))
            assertEquals(code, BackupAlert.due(runs(code, code, code), true, 5_000, 1_000, null))
            assertEquals("a run that went well in between starts the count again", null, BackupAlert.due(runs(code, code, "OK", code), true, 5_000, 1_000, null))
        }
    }

    @Test fun `network trouble never gives a notice, however long it lasts`() {
        assertNull(BackupAlert.due(runs(*Array(20) { "NETWORK" }), true, 100 * week, 0, null))
        assertNull(BackupAlert.due(runs("SERVER", "SERVER", "SERVER", "INTERNAL", "NO_PLAY_SERVICES"), true, 100 * week, 0, null))
        assertNull("airplane mode for a day: nothing", BackupAlert.due(runs("OK", "NETWORK", "NETWORK"), true, 24 * 3_600_000L, 0, null))
    }

    @Test fun `seven days without a good backup give a notice for the codes that need the user`() {
        assertEquals("QUOTA", BackupAlert.due(runs("OK", "QUOTA"), true, 7 * 24 * 3_600_000L + 10, 10, null))
        assertNull(BackupAlert.due(runs("OK", "QUOTA"), true, 7 * 24 * 3_600_000L + 9, 10, null))
        assertNull("nothing good ever and automatic just turned on: no time to count from", BackupAlert.due(runs("AUTH"), true, 100 * week, null, null))
    }

    @Test fun `no notice when automatic backups are off, when there are no runs, or for the same trouble twice`() {
        assertNull(BackupAlert.due(runs("AUTH", "AUTH", "AUTH"), false, 100 * week, 0, null))
        assertNull(BackupAlert.due(emptyList(), true, 100 * week, 0, null))
        assertNull(BackupAlert.due(runs("AUTH", "AUTH", "AUTH"), true, 5_000, 0, "AUTH"))
        assertEquals("a different trouble is a new notice", "QUOTA", BackupAlert.due(runs("AUTH", "AUTH", "QUOTA", "QUOTA", "QUOTA"), true, 5_000, 0, "AUTH"))
    }

    @Test fun `a continued run counts as going well`() {
        assertNull(BackupAlert.due(runs("AUTH", "AUTH", "CONTINUE", "AUTH"), true, 5_000, 1_000, null))
    }

    @Test fun `the notices say what to do`() {
        val app = RuntimeEnvironment.getApplication()
        assertEquals("Connect your Google account again to keep backing up.", BackupAlert.message(app, "AUTH"))
        assertTrue(BackupAlert.message(app, "QUOTA").contains("storage is full"))
        assertTrue(BackupAlert.message(app, "KEY_CHANGED").contains("reset on another phone"))
        assertEquals("Your Google backup was reset on another phone.", BackupAlert.message(app, "KEY_CHANGED"))
        assertEquals(
            "Far too many unexpected files sit where BabbleScribe keeps its backup key in Google Drive, so backing up stopped. Open Backup settings.",
            BackupAlert.message(app, "KEY_FILES"),
        )
    }

    // --- The engine applies the rule after an automatic run ---

    private class Harness {
        var now = 1_700_000_000_000L
        val keystore = FakeKeystore()
        val index = BackupIndex(BackupIndexTest.MemoryStore(), { keystore.cipher() }, { keystore.delete() }, { now })
        val link = GoogleAccountLink(GrantingAuthorizer(), index, { true }, { DriveAbout("me@example.com", null, null) }, {}, lock = kotlinx.coroutines.sync.Mutex())
        val engine = GoogleBackup(index, link, RecordingSource(), { FakeDrive { now } }, "Phone", "1", { now }, java.security.SecureRandom(), kotlinx.coroutines.sync.Mutex())
        val told = mutableListOf<String>()
        var cleared = 0
        var canShow = true
        init {
            index.connect("me@example.com")
            assertTrue(BackupLedger(index).setUp(ByteArray(32) { 1 }, ByteArray(112) { 2 }, ByteArray(16) { 3 }, true, true))
            assertTrue(engine.setSchedule(ScheduleSettings(ScheduleSettings.DAILY)))
        }
        fun run(code: String) {
            now += 24 * 3_600_000L; index.recordRun(code)
            if (code == "OK") BackupLedger(index).setLast(LastBackup(now, "M-x", 1, 0, 0)) // a good run commits a backup
        }
        fun after() = engine.afterScheduledRun({ code -> if (canShow) { told += code; true } else false }, { cleared++ })
    }

    @Test fun `the third failed automatic run tells the user once, and a good run clears the notice`() {
        val h = Harness()
        h.run("AUTH"); assertNull(h.after()); h.run("AUTH"); assertNull(h.after())
        h.run("AUTH"); assertEquals("AUTH", h.after()); assertEquals(listOf("AUTH"), h.told)
        h.run("AUTH"); assertNull("not again for the same trouble", h.after()); assertEquals(1, h.told.size)
        h.run("OK"); assertNull(h.after()); assertEquals(1, h.cleared); assertNull(BackupLedger(h.index).alerted())
        h.run("AUTH"); h.run("AUTH"); assertNull(h.after()); h.run("AUTH"); assertEquals("AUTH", h.after()); assertEquals(2, h.told.size)
    }

    @Test fun `a notice that could not be shown is tried again by the next run`() {
        val h = Harness(); h.canShow = false
        repeat(3) { h.run("QUOTA") }
        assertNull(h.after()); assertTrue(h.told.isEmpty())
        h.canShow = true; h.run("QUOTA")
        assertEquals("QUOTA", h.after())
    }

    @Test fun `seven days of trouble tell the user when automatic backups were on`() {
        val h = Harness()
        assertNotNull(BackupLedger(h.index).autoSince())
        h.run("KEY_CHANGED")
        assertNull(h.after())
        h.now += 7 * 24 * 3_600_000L; h.index.recordRun("KEY_CHANGED")
        assertEquals("KEY_CHANGED", h.after())
    }

    @Test fun `with automatic backups off nobody is told`() {
        val h = Harness(); h.engine.setSchedule(ScheduleSettings(ScheduleSettings.OFF))
        repeat(5) { h.run("AUTH") }
        assertNull(h.after()); assertNull(BackupLedger(h.index).autoSince())
    }

    // --- The saved settings and the screen's calls ---

    @Test fun `the schedule is saved with its defaults and a bad value reads as off`() {
        val h = Harness()
        assertEquals(ScheduleSettings(ScheduleSettings.DAILY), h.engine.schedule())
        assertTrue(h.engine.setSchedule(ScheduleSettings(ScheduleSettings.WEEKLY, wifiOnly = false, chargingOnly = false)))
        assertEquals(ScheduleSettings("weekly", false, false), h.engine.schedule())
        h.index.update { it.put("schedule", "hourly") }
        assertEquals("off", h.engine.schedule().mode)
        h.index.wipe()
        assertEquals(ScheduleSettings(), h.engine.schedule())
    }

    @Test fun `the screen's schedule call is saved, applied and shown, and refused when it cannot work`() {
        val h = Harness()
        val applied = mutableListOf<ScheduleSettings>()
        val cloud = GoogleCloudBackup(h.link, CoroutineScope(Dispatchers.Unconfined), h.engine, h.index, backupOffered = true, applySchedule = { applied += it })
        cloud.refresh()
        h.engine.setSchedule(ScheduleSettings())
        cloud.refresh()
        assertEquals("off", cloud.backup.value.schedule)
        cloud.setSchedule("weekly", wifiOnly = false, chargingOnly = true)
        assertEquals(listOf(ScheduleSettings("weekly", false, true)), applied)
        assertEquals("weekly", cloud.backup.value.schedule); assertFalse(cloud.backup.value.wifiOnly); assertTrue(cloud.backup.value.chargingOnly)
        cloud.setSchedule("hourly", true, true)
        assertEquals("an unknown mode is ignored", 1, applied.size)
        // WorkManager trouble keeps the saved choice.
        val failing = GoogleCloudBackup(h.link, CoroutineScope(Dispatchers.Unconfined), h.engine, h.index, backupOffered = true, applySchedule = { error("work manager") })
        failing.refresh(); failing.setSchedule("daily", true, true)
        assertEquals("daily", h.engine.schedule().mode)
    }

    @Test fun `a build that does not offer backing up saves and applies nothing`() {
        val h = Harness()
        val applied = mutableListOf<ScheduleSettings>()
        val cloud = GoogleCloudBackup(h.link, CoroutineScope(Dispatchers.Unconfined), h.engine, h.index, backupOffered = false, applySchedule = { applied += it })
        cloud.setSchedule("weekly", true, true)
        assertTrue(applied.isEmpty()); assertEquals("daily", h.engine.schedule().mode)
    }

    @Test fun `the last run is in the status with its time`() {
        val h = Harness()
        h.run("QUOTA")
        val cloud = GoogleCloudBackup(h.link, CoroutineScope(Dispatchers.Unconfined), h.engine, h.index, backupOffered = true)
        cloud.refresh()
        assertEquals("QUOTA", cloud.backup.value.lastResult); assertEquals(h.now, cloud.backup.value.lastRunAt)
    }

    // --- Running state (G8 audit L2) ---

    private fun info(state: androidx.work.WorkInfo.State) = androidx.work.WorkInfo(java.util.UUID.randomUUID(), state, emptySet())

    @Test fun `an automatic run counts as running only while it runs, Back up now from the moment it is queued`() {
        val S = androidx.work.WorkInfo.State.values().associateBy { it.name }
        assertFalse(backupRunning(emptyList(), emptyList()))
        assertFalse("the periodic work is always queued between runs", backupRunning(emptyList(), listOf(info(S.getValue("ENQUEUED")))))
        assertTrue("an automatic run in progress", backupRunning(emptyList(), listOf(info(S.getValue("RUNNING")))))
        assertTrue(backupRunning(listOf(info(S.getValue("ENQUEUED"))), emptyList()))
        assertTrue(backupRunning(listOf(info(S.getValue("RUNNING"))), emptyList()))
        assertFalse(backupRunning(listOf(info(S.getValue("SUCCEEDED")), info(S.getValue("FAILED"))), listOf(info(S.getValue("BLOCKED")))))
    }

    @Test fun `a running automatic backup refuses a second Back up now and the last run is re-read when it ends`() {
        val h = Harness()
        val running = kotlinx.coroutines.flow.MutableStateFlow(false)
        var enqueued = 0
        val cloud = GoogleCloudBackup(h.link, CoroutineScope(Dispatchers.Unconfined), h.engine, h.index, backupOffered = true, running = running, enqueueRun = { enqueued++ })
        cloud.refresh()
        running.value = true
        kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeout(WAIT_MILLIS) { while (!cloud.backup.value.running) kotlinx.coroutines.delay(10) } }
        cloud.backUpNow()
        assertEquals("no duplicate is queued behind the automatic run", 0, enqueued)
        h.run("OK")
        running.value = false
        kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeout(WAIT_MILLIS) { while (cloud.backup.value.running || cloud.backup.value.lastResult != "OK") kotlinx.coroutines.delay(10) } }
        assertEquals(h.now, cloud.backup.value.lastRunAt)
        cloud.backUpNow(); assertEquals(1, enqueued)
    }

    // --- Seven days count from the later of the last backup and turning the schedule on (L4) ---

    @Test fun `an old backup does not make the seven day rule fire the day automatic backups are turned on`() {
        val h = Harness()
        BackupLedger(h.index).setLast(LastBackup(h.now - 30L * 24 * 3_600_000L, "M-old", 1, 0, 0))
        h.engine.setSchedule(ScheduleSettings(ScheduleSettings.OFF)); h.engine.setSchedule(ScheduleSettings(ScheduleSettings.DAILY)) // turned on just now
        h.index.recordRun("QUOTA")
        assertNull("one failure on the first day: no notice", h.after())
        h.now += 6 * 24 * 3_600_000L; h.index.recordRun("QUOTA")
        assertNull(h.after())
        h.now += 2 * 24 * 3_600_000L; h.index.recordRun("QUOTA")
        assertEquals("seven days after the schedule was turned on", "QUOTA", h.after())
    }

    @Test fun `a recent backup counts when it is later than turning the schedule on`() {
        val h = Harness()
        h.now += 10L * 24 * 3_600_000L
        BackupLedger(h.index).setLast(LastBackup(h.now, "M-new", 2, 0, 0))
        h.index.recordRun("AUTH")
        h.now += 6 * 24 * 3_600_000L; h.index.recordRun("AUTH")
        assertNull("six days after the last good backup", h.after())
        h.now += 24 * 3_600_000L; h.index.recordRun("AUTH")
        assertEquals("AUTH", h.after())
    }

    // --- How the worker passes the automatic flag (L5) ---

    private fun workerHarness(): Triple<Harness, GoogleBackup, FakeDrive> {
        val h = Harness()
        val drive = FakeDrive { h.now }
        val rec = FakeBackupRecording("big", FakeBackupRecording.pcm(2, 60, 500_000))
        val source = RecordingSource(listOf(rec))
        BackupLedger(h.index).setComponents(true, true, true)
        drive.partBytes = 1024 * 1024
        val engine = GoogleBackup(h.index, h.link, source, { drive }, "Phone", "1", { h.now }, java.security.SecureRandom(), kotlinx.coroutines.sync.Mutex(), sliceMillis = 0)
        runBlocking { assertEquals(SetUpResult.DONE, engine.setUp("correct horse battery staple".toCharArray(), true, true)) }
        BackupLedger(h.index).setComponents(true, true, true)
        return Triple(h, engine, drive)
    }

    @Test fun `a run that stopped for time queues its follow-up with the same automatic flag`() {
        val (_, engine, _) = workerHarness()
        for (scheduled in listOf(true, false)) {
            val flags = mutableListOf<Boolean>()
            val code = runBlocking { GoogleBackupWorker.runOnce(engine, scheduled, { flags += it }, { true }, {}) }
            assertEquals("CONTINUE", code)
            assertEquals("the follow-up of an automatic run keeps its charging and battery rules; Back up now's has none", listOf(scheduled), flags)
        }
    }

    @Test fun `Back up now never raises a notice, an automatic run does after the rule`() {
        val h = Harness()
        val auth = (GrantingAuthorizer::class.java)
        val failing = GoogleAccountLink(object : Authorizer by GrantingAuthorizer() {
            override suspend fun authorize(accountEmail: String?) = AuthOutcome.Failed("AUTH")
        }, h.index, { true }, { DriveAbout("me@example.com", null, null) }, {}, lock = kotlinx.coroutines.sync.Mutex())
        val engine = GoogleBackup(h.index, failing, RecordingSource(), { FakeDrive { h.now } }, "Phone", "1", { h.now }, java.security.SecureRandom(), kotlinx.coroutines.sync.Mutex())
        assertNotNull(auth)
        BackupLedger(h.index).setUp(ByteArray(32) { 1 }, ByteArray(112) { 2 }, ByteArray(16) { 3 }, true, true)
        val told = mutableListOf<String>()
        repeat(4) { h.now += 3_600_000L; assertEquals("AUTH", runBlocking { GoogleBackupWorker.runOnce(engine, false, {}, { told += it; true }, {}) }) }
        assertTrue("a manual run is never a reason to notify", told.isEmpty())
        runBlocking { GoogleBackupWorker.runOnce(engine, true, {}, { told += it; true }, {}) }
        assertEquals("the automatic run finds the rule met", listOf("AUTH"), told)
    }
}
