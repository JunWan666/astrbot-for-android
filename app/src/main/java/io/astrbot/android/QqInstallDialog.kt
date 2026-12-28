package io.astrbot.android

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.astrbot.android.runtime.*
import kotlinx.coroutines.*

@Composable
internal fun QqInstallDialog(catalog: QqCatalog, initial: QqChoice, installed: String?, openAfter: Boolean,
                             enabled: Boolean, dismiss: () -> Unit, install: (QqChoice) -> Unit) {
    val scope = rememberCoroutineScope()
    var version by rememberSaveable { mutableStateOf(initial.release.version) }
    var source by rememberSaveable { mutableStateOf(initial.source) }
    var custom by rememberSaveable { mutableStateOf(initial.custom) }
    var checking by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    val release = catalog.releases.single { it.version == version }
    val selected = if (source == QqSource.AUTO && release.official == null) QqSource.MIRROR else source
    val choice = QqChoice(release, selected, if (selected == QqSource.CUSTOM) custom.trim() else "")
    val valid = choice.urls().isNotEmpty()
    fun select(item: QqRelease) {
        if (item.version != version) custom = ""
        version = item.version
        source = QqSource.AUTO
    }
    AlertDialog(
        onDismissRequest = dismiss,
        modifier = Modifier.imePadding(),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        textContentColor = MaterialTheme.colorScheme.onSurface,
        title = { Text(AppText.get(R.string.qq_versions)) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                Text(AppText.get(R.string.qq_pick_version), style = MaterialTheme.typography.titleMedium)
                Column(Modifier.selectableGroup()) {
                    catalog.releases.forEach { item ->
                        val size = (item.bytes + 524288L) / 1048576L
                        val label = AppText.get(R.string.qq_version_size, item.version, size)
                        val subtitle = when {
                            item.version == installed -> R.string.qq_installed_version
                            item == catalog.default -> R.string.qq_default_version
                            else -> R.string.qq_official_version
                        }
                        QqOption(label, version == item.version, !checking, AppText.get(subtitle)) {
                            select(item)
                            status = null
                        }
                    }
                }
                TextButton(enabled = !checking, onClick = {
                    checking = true
                    status = null
                    scope.launch {
                        try {
                            val linux = withContext(Dispatchers.IO) { QqDownloads.latest() }
                            val current = catalog.current(linux)
                            if (current != null) {
                                select(current)
                                status = AppText.get(R.string.qq_latest_selected, current.version)
                            } else {
                                status = AppText.get(R.string.qq_latest_unverified, linux.getString("version").take(32))
                            }
                        } catch (failure: CancellationException) {
                            throw failure
                        } catch (_: Exception) {
                            status = AppText.get(R.string.qq_check_failed)
                        } finally { checking = false }
                    }
                }) { Text(AppText.get(if (checking) R.string.qq_checking else R.string.qq_check_latest)) }
                status?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                HorizontalDivider(Modifier.padding(vertical = 10.dp))
                Text(AppText.get(R.string.qq_pick_source), style = MaterialTheme.typography.titleMedium)
                Column(Modifier.selectableGroup()) {
                    if (release.official != null) {
                        QqOption(AppText.get(R.string.qq_auto_source), selected == QqSource.AUTO, !checking,
                            AppText.get(R.string.qq_auto_hint)) { source = QqSource.AUTO }
                    }
                    QqOption(AppText.get(R.string.qq_github_source), selected == QqSource.MIRROR, !checking) { source = QqSource.MIRROR }
                    QqOption(AppText.get(R.string.qq_custom_source), selected == QqSource.CUSTOM, !checking) { source = QqSource.CUSTOM }
                }
                if (selected == QqSource.CUSTOM) {
                    OutlinedTextField(custom, { custom = it }, Modifier.fillMaxWidth(), enabled = !checking,
                        label = { Text(AppText.get(R.string.qq_custom_label)) }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                        isError = !valid && custom.isNotBlank(),
                        supportingText = {
                            Text(AppText.get(if (valid || custom.isBlank()) R.string.qq_custom_hint else R.string.qq_custom_invalid))
                        })
                }
                Text(AppText.get(if (installed == null) R.string.desktop_qq_install_notice else R.string.desktop_qq_update_notice),
                    Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall)
                if (openAfter) Text(AppText.get(R.string.qq_install_open_hint), style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            Button(onClick = { install(choice) }, enabled = enabled && valid && !checking) {
                Text(AppText.get(when {
                    openAfter -> R.string.qq_install_open
                    installed == version -> R.string.qq_reinstall
                    installed != null -> R.string.qq_switch_version
                    else -> R.string.qq_install
                }))
            }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text(AppText.get(R.string.ui_cancel)) } }
    )
}

@Composable
private fun QqOption(label: String, selected: Boolean, enabled: Boolean, subtitle: String? = null, select: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
        .selectable(selected, enabled, Role.RadioButton, select).padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        RadioButton(selected, onClick = null, enabled = enabled)
        Column {
            Text(label, style = MaterialTheme.typography.bodyMedium)
            if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
