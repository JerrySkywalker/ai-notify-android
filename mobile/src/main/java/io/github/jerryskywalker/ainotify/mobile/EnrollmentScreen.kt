package io.github.jerryskywalker.ainotify.mobile

import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.jerryskywalker.ainotify.core.Relay
import io.github.jerryskywalker.ainotify.core.RelayInvitation
import io.github.jerryskywalker.ainotify.core.Settings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun EnrollmentScreen(back: () -> Unit, save: (Settings) -> Unit) {
    var invitation by remember { mutableStateOf<RelayInvitation?>(null) }
    var error by remember { mutableStateOf<Int?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    Scaffold(topBar = { PhoneTopBar(stringResource(R.string.join_relay), back) }) { insets ->
        Column(Modifier.fillMaxSize().padding(insets).padding(PhoneGutter),
            verticalArrangement = Arrangement.spacedBy(13.dp)) {
            Text(stringResource(R.string.join_relay_help))
            QrScanButtons(!busy, { raw ->
                invitation = runCatching { RelayInvitation.parse(raw, BuildConfig.DEBUG) }.getOrNull()
                error = if (invitation == null) R.string.scan_invalid else null
            }, { error = R.string.scan_invalid })
            invitation?.let { selected ->
                Text(selected.relay, style = MaterialTheme.typography.titleMedium)
                Button(onClick = {
                    busy = true
                    error = null
                    scope.launch {
                        try {
                            val settings = withContext(Dispatchers.IO) {
                                Relay.enroll(selected, Build.MODEL.ifBlank { "Android phone" }, BuildConfig.DEBUG)
                            }
                            save(settings)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            invitation = null
                            error = R.string.join_relay_failed
                        } finally { busy = false }
                    }
                }, enabled = !busy) { Text(stringResource(R.string.join_relay_confirm)) }
            }
            error?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
        }
    }
}
