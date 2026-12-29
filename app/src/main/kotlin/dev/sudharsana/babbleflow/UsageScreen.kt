package dev.sudharsana.babbleflow

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.sudharsana.babbleflow.ui.components.GroupStyle
import dev.sudharsana.babbleflow.ui.components.InlineStatus
import dev.sudharsana.babbleflow.ui.components.StatusKind
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import dev.sudharsana.babbleflow.ui.components.DialogText
import dev.sudharsana.babbleflow.ui.components.EditorialDialog
import dev.sudharsana.babbleflow.ui.components.ListRow
import dev.sudharsana.babbleflow.ui.components.Section
import dev.sudharsana.babbleflow.ui.components.SecondaryButton
import dev.sudharsana.babbleflow.ui.components.SettingsColumn
import dev.sudharsana.babbleflow.ui.theme.Spacing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal const val BALANCE_NOT_AVAILABLE = "Balance not available with this key"
internal const val BALANCE_FAILED = "Could not check the balance"

/**
 * Settings, Usage (ADR-006 section 4). Every store read and every balance request runs on the IO dispatcher. Connection names are read live from
 * [Connections]; the usage file holds none. A balance is fetched only when the user taps the button on a card.
 */
@Composable internal fun UsageScreen(c: Context) {
    val scope = rememberCoroutineScope()
    var data by remember { mutableStateOf<UsageData?>(null) }
    var connections by remember { mutableStateOf(emptyList<Connection>()) }
    var fresh by remember { mutableStateOf(emptyMap<String, BalanceSnapshot>()) }
    var status by remember { mutableStateOf(emptyMap<String, String>()) }
    var checking by remember { mutableStateOf(emptySet<String>()) }
    var confirmClear by rememberSaveable { mutableStateOf(false) }
    var loadFailed by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        val loaded = withContext(Dispatchers.IO) {
            UsageSinks.sink(c).pruneNow()
            Connections.all(c) to runCatching { UsageData.load(UsageSinks.log(c), UsageSinks.prices(c)()?.version) }
        }
        connections = loaded.first
        // A record that cannot be read is said so, not shown as an empty one: empty would read as "no calls", which may be false.
        loadFailed = loaded.second.isFailure
        data = loaded.second.getOrDefault(UsageData.EMPTY)
    }

    fun check(connection: Connection) {
        scope.launch {
            checking = checking + connection.id;status = status - connection.id
            val sink = UsageSinks.sink(c)
            val generation = sink.generation()   // the sink compares it on its own thread, where the wipe runs
            val result = withContext(Dispatchers.IO) {
                BalanceClient.fetch(connection, SecureKeyStorage.profileApiKey(c, connection.id)).also {
                    if (it is BalanceResult.Ok) sink.saveBalance(it.snapshot, generation)
                }
            }
            if (sink.generation() != generation) {checking = checking - connection.id;return@launch}
            when (result) {
                is BalanceResult.Ok -> fresh = fresh + (connection.id to result.snapshot)
                BalanceResult.NotAvailable -> status = status + (connection.id to BALANCE_NOT_AVAILABLE)
                else -> status = status + (connection.id to BALANCE_FAILED)
            }
            checking = checking - connection.id
        }
    }

    val loaded = data
    val context = androidx.compose.ui.platform.LocalContext.current
    val report = remember(loaded, connections, fresh, context) { loaded?.let { UsageReport.build(context, it.copy(balances = it.balances + fresh), connections) } }

    SettingsColumn {
        Text(report?.intro ?: stringResource(R.string.l10n_fin_b_intro), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (report == null) {
            Text(stringResource(R.string.l10n_set_usage_loading), style = MaterialTheme.typography.bodyMedium)
            return@SettingsColumn
        }
        if (loadFailed) InlineStatus(stringResource(R.string.usage_load_failed), Modifier.testTag("usage-load-failed"), StatusKind.Problem)
        report.cards.forEach { card ->
            val connection = connections.firstOrNull { it.id == card.id }
            UsageCardSection(card, status[card.id], checking.contains(card.id), connection?.let { { check(it) } })
        }
        // A fixed card with no calls and nothing else to say is left out: Recent calls below already says there are none.
        listOf(report.server, report.phone).filter { it.hasCalls || it.latency.isNotEmpty() }.forEach { UsageCardSection(it, null, false, null) }
        Section(stringResource(R.string.l10n_set_usage_recent_calls), style = GroupStyle.Primary) {
            if (report.recent.isEmpty()) ListRow(stringResource(R.string.l10n_set_usage_no_calls), divider = false)
            report.recent.forEachIndexed { i, line -> ListRow(line, divider = i < report.recent.lastIndex, titleMaxLines = 3, titleStyle = MaterialTheme.typography.bodyMedium) }
        }
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.s8)) {
            report.footnotes.forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        SecondaryButton(stringResource(R.string.l10n_set_usage_clear_button), { confirmClear = true }, Modifier.fillMaxWidth())
    }

    if (confirmClear) {
        EditorialDialog(stringResource(R.string.l10n_set_usage_clear_title), onDismiss = { confirmClear = false }, confirmText = stringResource(R.string.l10n_set_clear), onConfirm = {
            UsageSinks.sink(c).wipe()
            data = UsageData.EMPTY.copy(priceVersion = data?.priceVersion);fresh = emptyMap();status = emptyMap()
            confirmClear = false
        }, protectTaps = true) {
            DialogText(stringResource(R.string.l10n_set_usage_clear_body))
        }
    }
}

@Composable private fun UsageCardSection(card: UsageCard, message: String?, checking: Boolean, check: (() -> Unit)?) {
    Section(card.title, style = GroupStyle.Primary) {
        card.periods.forEachIndexed { i, (label, text) ->
            ListRow(label, supporting = text, supportingMaxLines = 4, divider = i < card.periods.lastIndex || card.latency.isNotEmpty() || card.balanceHost != null)
        }
        if (card.latency.isNotEmpty()) {
            ListRow(stringResource(R.string.l10n_set_usage_latency), supporting = card.latency.joinToString("\n"), supportingMaxLines = 6, divider = card.balanceHost != null)
        }
        if (card.balanceHost != null) {
            ListRow(stringResource(R.string.l10n_set_usage_balance), supporting = balanceSupporting(
                message?.let { balanceMessage(it) }, card.balanceLine, stringResource(R.string.l10n_dr_us_not_checked),
            ), supportingMaxLines = 3, divider = false)
            if (check != null) {
                SecondaryButton(if (checking) stringResource(R.string.l10n_set_usage_checking) else stringResource(R.string.l10n_set_usage_check_balance, card.balanceHost), check, Modifier.fillMaxWidth().padding(bottom = Spacing.s12), enabled = !checking)
            }
        }
    }
}

/** The two stored failure keys stay English because [status] holds them; the row shows the phone's language. Any other text is a provider's own words. */
@Composable private fun balanceMessage(key: String): String = when (key) {
    BALANCE_NOT_AVAILABLE -> stringResource(R.string.l10n_dr_us_balance_na)
    BALANCE_FAILED -> stringResource(R.string.l10n_dr_us_balance_failed)
    else -> key
}

/** The Balance row: a failed check says so and keeps the last balance seen under it, instead of replacing it. */
internal fun balanceSupporting(message: String?, lastKnown: String?, notChecked: String): String = when {
    message != null && lastKnown != null -> "$message\n$lastKnown"
    message != null -> message
    lastKnown != null -> lastKnown
    else -> notChecked
}
