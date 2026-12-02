package dev.sudharsana.babbleflow

import android.content.Intent
import android.content.IntentSender
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.sudharsana.babbleflow.ui.theme.BabbleFlowTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w320dp-h640dp-xhdpi")
class GoogleBackupValidationUiTest {
    private val compose = createAndroidComposeRule<ComponentActivity>()
    private val host = object : org.junit.rules.ExternalResource() {
        override fun before() {
            val app = org.robolectric.RuntimeEnvironment.getApplication()
            // Register only in Robolectric's package manager. The signed APK has no test host activity.
            org.robolectric.Shadows.shadowOf(app.packageManager).addActivityIfNotPresent(
                android.content.ComponentName(app, ComponentActivity::class.java),
            )
        }
    }
    @get:Rule val rule: org.junit.rules.TestRule = org.junit.rules.RuleChain.outerRule(host).around(compose)

    @Test fun localPasswordCheckIsReachableAndMustPassBeforeBackupCanBeTurnedOn() {
        assumeTrue(BuildConfig.OWNER_BACKUP_VALIDATION)
        var checks = 0
        val check = MutableStateFlow(BackupPerformanceCheck())
        val cloud = object : CloudBackup {
            override val ui = MutableStateFlow(CloudBackupUi(CloudBackupMode.ON, "fixture@example.com"))
            override val backup = MutableStateFlow(CloudBackupStatus(available = true))
            override val performanceCheck = check
            override fun checkBackupPerformance() { checks++ }
            override fun refresh() {}
            override fun connect(scope: CoroutineScope, launchResolution: (IntentSender, Long) -> Unit) {}
            override fun resolutionResult(scope: CoroutineScope, data: Intent?, flow: Long) {}
            override fun disconnect(scope: CoroutineScope) {}
        }
        compose.setContent {
            BabbleFlowTheme(false) {
                Column(Modifier.verticalScroll(rememberScrollState())) { CloudBackupSection(cloud, {}, {}) }
            }
        }
        compose.onNodeWithText("Turn on backup").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText("Check backup password speed").performScrollTo().assertIsDisplayed().performClick()
        assertEquals(1, checks)
        compose.runOnIdle { check.value = BackupPerformanceCheck(medianMs = 3001) }
        compose.onNodeWithText("Turn on backup").performScrollTo().assertIsNotEnabled()
        compose.runOnIdle { check.value = BackupPerformanceCheck(medianMs = 280) }
        compose.onNodeWithText("Password check passed: 280 ms.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Turn on backup").performScrollTo().assertIsEnabled()
    }
}
