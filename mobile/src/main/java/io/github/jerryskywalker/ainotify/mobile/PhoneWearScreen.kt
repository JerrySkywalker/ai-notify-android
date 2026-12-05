package io.github.jerryskywalker.ainotify.mobile

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.github.jerryskywalker.ainotify.core.WatchLinkStatus
import io.github.jerryskywalker.ainotify.core.WatchOptions
import io.github.jerryskywalker.ainotify.core.WatchResult
import io.github.jerryskywalker.ainotify.core.WatchSource
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
internal fun PhoneWearScreen(back: () -> Unit, local: () -> Unit) {
    val app = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val manager = remember(app) { PhoneWatchManager(app) }
    val state by manager.updates.collectAsState()
    val scope = rememberCoroutineScope()
    LaunchedEffect(manager, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                manager.refresh()
                delay(4_000)
            }
        }
    }
    Scaffold(topBar = { PhoneTopBar(stringResource(R.string.wear_settings), back) }) { insets ->
        Column(
            modifier = Modifier.fillMaxSize().padding(insets)
                .verticalScroll(rememberScrollState()).padding(PhoneGutter),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            val link = state.link
            PhoneSection(R.string.wear_system_sync) {
                val count = state.nodeCount
                val title = when {
                    state.initial -> stringResource(R.string.wear_checking)
                    count == null -> stringResource(R.string.wear_unavailable)
                    count == 0 -> stringResource(R.string.wear_no_nodes)
                    else -> pluralStringResource(R.plurals.wear_nodes_found, count, count)
                }
                WearPanelText(title, MaterialTheme.typography.titleMedium)
                val hint = when {
                    state.initial -> null
                    count == null -> R.string.wear_unavailable_hint
                    count == 0 -> R.string.wear_no_nodes_hint
                    link == null && state.watches.isEmpty() -> R.string.wear_app_not_found
                    else -> null
                }
                hint?.let { WearPanelText(stringResource(it)) }
                TextButton(
                    onClick = { scope.launch { manager.refresh(checkNodes = true) } },
                    enabled = !state.busy,
                    modifier = Modifier.padding(horizontal = 4.dp),
                ) { Text(stringResource(R.string.wear_recheck)) }
            }
            if (link == null && state.watches.isNotEmpty()) {
                PhoneSection(R.string.wear_discovered_watches) {
                    state.watches.forEach { watch ->
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = PhoneGutter, vertical = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(watch.node.name.ifBlank { stringResource(R.string.wear_watch) }, Modifier.weight(1f))
                            TextButton({ scope.launch { manager.invite(watch) } }, enabled = !state.busy) {
                                Text(stringResource(R.string.wear_bind))
                            }
                        }
                    }
                }
            }
            if (link != null) {
                PhoneSection(R.string.wear_binding) {
                    WearPanelText(link.watchName.ifBlank { stringResource(R.string.wear_watch) }, MaterialTheme.typography.titleMedium)
                    WearPanelText(stringResource(linkStatus(link, state.linkedOnline)))
                    if (link.status == WatchLinkStatus.PENDING && !link.removing) {
                        WearPanelText(stringResource(R.string.wear_pair_instruction))
                    }
                    TextButton(
                        onClick = { scope.launch { manager.remove() } },
                        enabled = !link.removing && (!link.canRequestWatch || !state.busy),
                        modifier = Modifier.padding(horizontal = 4.dp),
                    ) {
                        Text(stringResource(when (link.status) {
                            WatchLinkStatus.BOUND -> R.string.wear_unbind
                            WatchLinkStatus.PENDING -> R.string.wear_cancel_invite
                            else -> R.string.wear_dismiss_link
                        }))
                    }
                }
                if (link.status == WatchLinkStatus.BOUND && !link.removing) {
                    WatchOptionsPanel(link, state.linkedOnline) { options -> scope.launch { manager.apply(options) } }
                }
            }
            if (state.saveError) {
                Text(stringResource(R.string.wear_local_save_error), color = MaterialTheme.colorScheme.error)
            }
            TextButton(onClick = local) { Text(stringResource(R.string.wear_lan)) }
        }
    }
}

private fun linkStatus(link: PhoneWatchLink, online: Boolean): Int = when {
    link.removing -> R.string.wear_removing
    link.status == WatchLinkStatus.PENDING -> R.string.wear_pair_pending
    link.status == WatchLinkStatus.BOUND && online -> R.string.wear_bound
    link.status == WatchLinkStatus.BOUND -> R.string.wear_bound_offline
    link.status == WatchLinkStatus.DECLINED -> R.string.wear_pair_declined
    link.status == WatchLinkStatus.EXPIRED -> R.string.wear_pair_expired
    link.status == WatchLinkStatus.BUSY -> R.string.wear_pair_busy
    else -> R.string.wear_pair_removed
}

@Composable
private fun WatchOptionsPanel(link: PhoneWatchLink, online: Boolean, apply: (WatchOptions) -> Unit) {
    val current = link.configuration ?: return
    val command = link.pendingCommand
    var draft by remember(link.bindingId, current.revision, current.options, command?.id) {
        mutableStateOf(command?.options ?: current.options)
    }
    val editable = command == null
    val receipt = current.receipt
    PhoneSection(R.string.wear_watch_options) {
        WearPanelText(stringResource(R.string.wear_revision, current.revision), MaterialTheme.typography.titleMedium)
        if (command != null) {
            WearPanelText(stringResource(if (online) R.string.wear_apply_pending else R.string.wear_apply_offline))
        } else if (receipt != null) {
            WearPanelText(stringResource(when (receipt.result) {
                WatchResult.APPLIED -> R.string.wear_applied
                WatchResult.STALE -> R.string.wear_apply_stale
                WatchResult.DIRECT_NOT_CONFIGURED -> R.string.wear_apply_no_relay
                WatchResult.DIRECT_UNREACHABLE -> R.string.wear_apply_relay_unreachable
                WatchResult.INVALID, WatchResult.SAVE_FAILED -> R.string.wear_apply_failed
            }, receipt.revision))
        }
        Text(stringResource(R.string.wear_source), Modifier.padding(start = PhoneGutter, top = 13.dp), style = MaterialTheme.typography.labelLarge)
        SourceOption(WatchSource.PHONE, draft.source, editable, R.string.wear_source_phone) { draft = draft.copy(source = it) }
        SourceOption(WatchSource.DIRECT, draft.source, editable, R.string.wear_source_direct) { draft = draft.copy(source = it) }
        if (draft.source == WatchSource.DIRECT && !link.directAvailable) {
            WearPanelText(stringResource(R.string.wear_direct_setup_hint))
        }
        HorizontalDivider(Modifier.padding(horizontal = PhoneGutter))
        OptionsSwitch(R.string.wear_receive, draft.receiving, editable) { draft = draft.copy(receiving = it) }
        OptionsSwitch(R.string.wear_show_previews, draft.showPreviews, editable) { draft = draft.copy(showPreviews = it) }
        Button(
            onClick = { apply(draft) },
            enabled = editable && draft != current.options,
            modifier = Modifier.fillMaxWidth().padding(horizontal = PhoneGutter, vertical = 10.dp),
        ) { Text(stringResource(R.string.wear_apply)) }
    }
}

@Composable
private fun WearPanelText(text: String, style: androidx.compose.ui.text.TextStyle = MaterialTheme.typography.bodyMedium) {
    Text(
        text, Modifier.padding(start = PhoneGutter, end = PhoneGutter, top = 9.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
        style = style,
    )
}

@Composable
private fun SourceOption(source: WatchSource, selected: WatchSource, enabled: Boolean, label: Int, choose: (WatchSource) -> Unit) {
    Row(
        Modifier.fillMaxWidth().selectable(selected == source, enabled = enabled, role = Role.RadioButton) { choose(source) }
            .padding(horizontal = PhoneGutter, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        RadioButton(selected = selected == source, onClick = null, enabled = enabled)
        Text(stringResource(label))
    }
}

@Composable
private fun OptionsSwitch(label: Int, value: Boolean, enabled: Boolean, checked: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().toggleable(value, enabled = enabled, role = Role.Switch, onValueChange = checked)
            .padding(horizontal = PhoneGutter, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(stringResource(label), Modifier.weight(1f))
        Switch(checked = value, onCheckedChange = null, enabled = enabled)
    }
}
