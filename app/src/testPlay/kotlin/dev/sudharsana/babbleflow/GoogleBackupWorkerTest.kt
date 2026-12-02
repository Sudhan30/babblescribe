package dev.sudharsana.babbleflow

import androidx.work.ListenableWorker.Result
import org.junit.Assert.*
import org.junit.Test

class GoogleBackupWorkerTest {
    @Test fun `a good run succeeds`() = assertEquals(Result.success(), GoogleBackupWorker.resultFor("OK", 0))

    @Test fun `a run that ran out of time succeeds, because the next slice is queued behind it`() {
        assertEquals(Result.success(), GoogleBackupWorker.resultFor("CONTINUE", 0))
        assertEquals(Result.success(), GoogleBackupWorker.resultFor("CONTINUE", GoogleBackupWorker.MAX_ATTEMPTS + 5))
    }

    @Test fun `network and server trouble is tried again a few times and then given up`() {
        for (code in listOf("NETWORK", "SERVER")) {
            assertEquals(Result.retry(), GoogleBackupWorker.resultFor(code, 0))
            assertEquals(Result.retry(), GoogleBackupWorker.resultFor(code, GoogleBackupWorker.MAX_ATTEMPTS - 1))
            assertEquals(Result.failure(), GoogleBackupWorker.resultFor(code, GoogleBackupWorker.MAX_ATTEMPTS))
        }
    }
    @Test fun `everything that needs the user or the account is final`() {
        for (code in listOf("AUTH", "QUOTA", "KEY_CHANGED", "NOT_SET_UP", "TOO_LARGE", "NO_PLAY_SERVICES", "SOMETHING_NEW")) {
            assertEquals(code, Result.failure(), GoogleBackupWorker.resultFor(code, 0))
        }
    }
    @Test fun `the work names are the ones in the design`() {
        assertEquals("google-backup", GoogleBackupRuntime.WORK_PERIODIC); assertEquals("google-backup-run", GoogleBackupRuntime.WORK_RUN)
    }

    @Test fun `the follow-up and Back up now requests wait for Wi-Fi only when the user chose that`() {
        for (wifi in listOf(true, false)) for (scheduled in listOf(true, false)) {
            val spec = GoogleBackupWorker.request(ScheduleSettings(ScheduleSettings.DAILY, wifiOnly = wifi, chargingOnly = true), scheduled).workSpec
            assertEquals("wifi=$wifi scheduled=$scheduled", if (wifi) androidx.work.NetworkType.UNMETERED else androidx.work.NetworkType.NOT_ROAMING, spec.constraints.requiredNetworkType)
            assertEquals("only an automatic run needs charging", scheduled, spec.constraints.requiresCharging())
            assertEquals(scheduled, spec.input.getBoolean(GoogleBackupScheduler.INPUT_SCHEDULED, false))
            assertEquals(androidx.work.BackoffPolicy.EXPONENTIAL, spec.backoffPolicy)
        }
    }
}
