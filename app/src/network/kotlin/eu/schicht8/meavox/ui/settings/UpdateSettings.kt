// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.ui.settings

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import eu.schicht8.meavox.FlavorUpdates
import eu.schicht8.meavox.R
import eu.schicht8.meavox.ui.UiText
import eu.schicht8.meavox.ui.percent
import eu.schicht8.meavox.ui.resolve
import eu.schicht8.meavox.ui.session.SettingRow
import eu.schicht8.meavox.ui.text
import eu.schicht8.meavox.updates.AppRelease
import eu.schicht8.meavox.updates.UpdateProblem
import eu.schicht8.meavox.updates.UpdateState
import eu.schicht8.meavox.updates.UpdateStep
import eu.schicht8.meavox.updating.fraction
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** Updates in Settings (#61): the update if there is one, the check, and the switch for the automatic check. */
@Composable
internal fun UpdateSettings(updates: FlavorUpdates, states: StateFlow<UpdateState>) {
    val state by states.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val step = state.step
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        state.offered?.let { release ->
            Offer(
                release,
                state,
                onUpdate = { updates.startUpdate(release) },
                onNotNow = { updates.decline(release.version) },
                onCancel = updates::cancelDownload,
                onInstall = { scope.launch { updates.install() } },
            )
        }
        if (step !is UpdateStep.Downloading && step !is UpdateStep.Ready) {
            OutlinedButton(onClick = { scope.launch { updates.check() } }, enabled = step != UpdateStep.Checking) {
                Text(stringResource(if (step == UpdateStep.Checking) R.string.update_checking else R.string.update_check))
            }
        }
        when (step) {
            UpdateStep.UpToDate -> Hint(stringResource(R.string.update_none))
            is UpdateStep.CheckFailed -> Problem(step.reason.text())
            else -> Unit
        }
        // Switching it on is when its notification makes sense. The first check runs at once, so it waits for the
        // answer; whatever that is, the check is on, and without the permission Settings still shows the update.
        val askToNotify = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { updates.setAutomatic(true) }
        SettingRow(stringResource(R.string.update_automatic), state.automatic) { on ->
            if (on && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                askToNotify.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                updates.setAutomatic(on)
            }
        }
        Hint(stringResource(R.string.update_automatic_hint))
    }
}

/** The release and what can be done with it now. */
@Composable
private fun Offer(release: AppRelease, state: UpdateState, onUpdate: () -> Unit, onNotNow: () -> Unit, onCancel: () -> Unit, onInstall: () -> Unit) {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.update_available, release.version.toString()), style = MaterialTheme.typography.titleMedium)
            Hint(stringResource(R.string.update_size, Formatter.formatShortFileSize(context, release.bytes)))
            Text(
                stringResource(R.string.update_page),
                // Without a browser nothing opens.
                Modifier.fillMaxWidth().clickable { runCatching { uriHandler.openUri(release.pageUrl) } }.padding(vertical = 8.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary,
            )
            when (val step = state.step) {
                is UpdateStep.Downloading -> {
                    LinearProgressIndicator(progress = { step.fraction }, Modifier.fillMaxWidth())
                    Hint(stringResource(R.string.notification_downloading, percent(LocalResources.current, step.fraction)))
                    TextButton(onClick = onCancel) { Text(stringResource(R.string.action_cancel)) }
                }
                is UpdateStep.Ready -> {
                    Hint(stringResource(R.string.update_ready))
                    step.problem?.let { Problem(it.text()) }
                    Button(onClick = onInstall, enabled = !step.handingOver) { Text(stringResource(R.string.update_install)) }
                }
                else -> {
                    (step as? UpdateStep.Failed)?.let { Problem(it.problem.text()) }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = onUpdate, enabled = step != UpdateStep.Checking) { Text(stringResource(R.string.update_start)) }
                        if (!state.declined) TextButton(onClick = onNotNow) { Text(stringResource(R.string.notifications_not_now)) }
                    }
                    if (state.declined) Hint(stringResource(R.string.update_declined))
                }
            }
        }
    }
}

@Composable
private fun Hint(text: String) = Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun Problem(text: UiText) = Text(text.resolve(), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)

/** Why the update isn't installed, as the user reads it. */
private fun UpdateProblem.text(): UiText = when (this) {
    is UpdateProblem.Download -> reason.text()
    UpdateProblem.WrongChecksum -> UiText.of(R.string.update_wrong_checksum)
    UpdateProblem.NotAnApp -> UiText.of(R.string.update_not_an_app)
    UpdateProblem.OtherApp -> UiText.of(R.string.update_other_app)
    UpdateProblem.OtherCertificate -> UiText.of(R.string.update_other_certificate)
    UpdateProblem.NotNewer -> UiText.of(R.string.update_not_newer)
    UpdateProblem.TakeInProgress -> UiText.of(R.string.update_take_in_progress)
    is UpdateProblem.Installation -> {
        val sentence = UiText.of(R.string.update_installation_failed)
        detail?.takeIf { it.isNotBlank() }?.let { UiText.of(R.string.failure_with_detail, sentence, it) } ?: sentence
    }
}
