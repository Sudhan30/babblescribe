package dev.sudharsana.babbleflow

import android.content.Context
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.sudharsana.babbleflow.ui.components.InlineStatus
import dev.sudharsana.babbleflow.ui.components.PrimaryButton
import dev.sudharsana.babbleflow.ui.components.SettingsColumn
import dev.sudharsana.babbleflow.ui.components.StatusKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * The fastest catalog model this phone can run in [language] ([LocalPolishChoice.recommended]): ABI and memory rules, storage ignored (a full phone
 * still gets the recommendation, and the row says it needs space). Null off arm64 or below every memory floor.
 */
internal fun setupRecommendedModel(device: LocalPolishDevice, language: String? = java.util.Locale.getDefault().language, models: List<LocalPolishModel> = LocalPolishModels.ALL): LocalPolishModel? =
    LocalPolishChoice.recommended(device, language, models)

/**
 * First-run polishing stage: heading, one line explaining what polishing does, and the shared "Polish my dictation" switch.
 * Continue writes nothing; only what the user taps is stored.
 */
@Composable internal fun SetupPolishStep(c: Context, onContinue: () -> Unit, onBack: () -> Unit) {
    var version by remember { mutableIntStateOf(0) }
    val flow = remember(version) { PolishFlows.load(c) }
    val selectedStyle = remember(version) { PolishStyles.storedId(c) }
    val phoneOnly by PhoneOnly.state.collectAsState()
    val downloads by LocalPolishDownloads.states.collectAsState()

    // Set when the first read has ended, also when it failed: [phoneInfo] is null both then and before.
    var phoneRead by remember { mutableStateOf(false) }
    // The phone is read again when a download changes state, not at each step of its progress: a read started per progress value can be cancelled by
    // the next one before it ends, for as long as the download runs.
    val downloadStates = downloads.mapValues { it.value.javaClass }
    val phoneInfo by produceState<PhoneModelInfo?>(null, version, downloadStates) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val device = LocalPhoneModel.deviceProvider(c)
                val downloader = LocalModelDownloader(c.filesDir, File(c.cacheDir, "litertlm"))
                val installed = LocalPolishModels.ALL.firstOrNull { downloader.isReady(it) && LocalPolishGate.check(it, device.copy(freeStorageBytes = Long.MAX_VALUE)) == LocalPolishGateResult.OK }
                val model = installed ?: setupRecommendedModel(device)
                val ready = model != null && downloader.isReady(model)
                val storage = model != null && (ready || LocalPolishGate.check(model, device) != LocalPolishGateResult.NOT_ENOUGH_STORAGE)
                PhoneModelInfo(device, model, ready, model?.let(downloader::partialBytes) ?: 0L, storage)
            }.getOrNull()
        }
        phoneRead = true
    }

    SettingsColumn {
        StepHeader(
            SetupStage.POLISH,
            stringResource(R.string.l10n_su_p_head),
            stringResource(R.string.l10n_su_p_body),
        )
        if (flow.steps.any { it.held }) {
            InlineStatus(stringResource(R.string.settings_polishing_held), kind = StatusKind.Problem, modifier = Modifier.testTag("setup-polish-held"))
        }
        PolishingSwitchControl(
            c = c,
            flow = flow,
            selectedStyle = selectedStyle,
            phoneOnly = phoneOnly,
            phoneInfo = phoneInfo,
            phoneRead = phoneRead,
            downloads = downloads,
            revision = 0,
            version = version,
            onChanged = { version++ },
            onOpenFlow = {},
            firstRun = true,
        )
        PrimaryButton(stringResource(R.string.l10n_su_g_continue), onContinue, Modifier.fillMaxWidth().testTag("setup-polish-continue"))
        BackAction(onBack)
    }
}
