// SPDX-License-Identifier: GPL-3.0-or-later
package eu.schicht8.meavox.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import eu.schicht8.meavox.BuildConfig
import eu.schicht8.meavox.FlavorUpdates
import eu.schicht8.meavox.R
import eu.schicht8.meavox.core.model.SeparationModelId
import eu.schicht8.meavox.core.session.SettingsRepository
import eu.schicht8.meavox.separating.ModelChoices
import eu.schicht8.meavox.separating.ModelOption
import eu.schicht8.meavox.ui.licenses.ThirdPartyNotices
import eu.schicht8.meavox.ui.models.ModelPicker
import kotlinx.coroutines.launch

/**
 * Settings: the Default Separation Model (ADR 19), the singer's name, which Mix Exports are tagged with
 * (#15), the way to the third-party licenses (#21), and who makes the app, with its version, its updates
 * (#61, MeaVox Max only) and project page. With [toUpdate] it scrolls to them, then calls [onUpdateShown].
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SettingsRoute(
    choices: ModelChoices,
    settings: SettingsRepository,
    updates: FlavorUpdates,
    toUpdate: Boolean,
    onUpdateShown: () -> Unit,
    onLicenses: () -> Unit,
) {
    var options by remember { mutableStateOf<List<ModelOption>>(emptyList()) }
    var default by remember { mutableStateOf<SeparationModelId?>(null) }
    var singer by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(choices) {
        options = choices.options()
        default = choices.default.get()
    }
    LaunchedEffect(settings) {
        singer = settings.singerName().orEmpty()
    }
    val scope = rememberCoroutineScope()
    val scroll = rememberScrollState()
    // Once everything above them is there.
    val loaded = options.isNotEmpty() && singer != null
    LaunchedEffect(toUpdate, loaded) {
        if (!toUpdate || !loaded) return@LaunchedEffect
        withFrameNanos { }
        scroll.animateScrollTo(scroll.maxValue)
        onUpdateShown()
    }
    Scaffold(topBar = { TopAppBar(title = { Text(stringResource(R.string.settings_title)) }) }) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(scroll).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(stringResource(R.string.settings_default_model), style = MaterialTheme.typography.titleMedium)
            Text(
                stringResource(R.string.settings_default_model_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            ModelPicker(options, default, onSelect = { model ->
                default = model
                scope.launch { choices.default.set(model) }
            }, durationMs = null)
            Spacer(Modifier.height(16.dp))
            Text(stringResource(R.string.settings_your_name), style = MaterialTheme.typography.titleMedium)
            Text(
                stringResource(R.string.settings_your_name_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            singer?.let { name ->
                OutlinedTextField(
                    value = name,
                    onValueChange = {
                        singer = it
                        scope.launch { settings.setSingerName(it) }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text(stringResource(R.string.settings_name)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words, imeAction = ImeAction.Done),
                )
            }
            Spacer(Modifier.height(16.dp))
            Column(Modifier.fillMaxWidth().clickable(onClick = onLicenses).padding(vertical = 8.dp)) {
                Text(stringResource(R.string.settings_licenses), style = MaterialTheme.typography.titleMedium)
                Text(
                    stringResource(R.string.settings_licenses_hint),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(16.dp))
            About(updates)
            Spacer(Modifier.height(16.dp))
        }
    }
}

/** The app's name (MeaVox or MeaVox Max) and version, its developer, its updates, and the project's page, where they can be reached. */
@Composable
private fun About(updates: FlavorUpdates) {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val appName = remember(context) { context.applicationInfo.loadLabel(context.packageManager).toString() }
    val page = ThirdPartyNotices.app.url
    Text(stringResource(R.string.settings_about, appName), style = MaterialTheme.typography.titleMedium)
    Text(
        stringResource(R.string.settings_about_version, BuildConfig.VERSION_NAME),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Text(
        stringResource(R.string.settings_about_developer, DEVELOPER),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    updates.Settings()
    Column(
        Modifier.fillMaxWidth().clickable {
            // Without a browser nothing opens; the address is on the screen.
            runCatching { uriHandler.openUri(page) }
        }.padding(vertical = 8.dp),
    ) {
        Text(stringResource(R.string.settings_about_project), style = MaterialTheme.typography.bodyLarge)
        Text(page, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
    }
}

private const val DEVELOPER = "Peter Kossek"
