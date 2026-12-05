package io.github.jerryskywalker.ainotify.wear

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Text
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import io.github.jerryskywalker.ainotify.core.LocalWatchPairing
import io.github.jerryskywalker.ainotify.core.LocalWatchPeer
import io.github.jerryskywalker.ainotify.core.LocalWatchPeers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

@Composable
internal fun LocalWearWatchScreen(back: () -> Unit, linked: (LocalWatchPeer) -> Unit) {
    val app = LocalContext.current.applicationContext
    var code by remember { mutableStateOf<String?>(null) }
    var incoming by remember { mutableStateOf<LocalWatchPeer?>(null) }
    var failure by remember { mutableStateOf(false) }
    var attempt by remember { mutableStateOf<CompletableDeferred<Boolean>?>(null) }
    LaunchedEffect(attempt) {
        val answer = attempt ?: return@LaunchedEffect
        val accepted = try {
            withContext(Dispatchers.IO) {
                LocalWatchPairing.open(app).use { session ->
                    withContext(Dispatchers.Main) {
                        if (attempt === answer) code = session.invitation.qr()
                    }
                    var approved: LocalWatchPeer? = null
                    session.await { peer ->
                        val isCurrent = withContext(Dispatchers.Main) {
                            if (attempt !== answer) return@withContext false
                            incoming = peer
                            code = null
                            true
                        }
                        if (!isCurrent || withTimeoutOrNull(30_000) { answer.await() } != true) return@await false
                        LocalWatchPeers(app, "watch").save(peer)
                        approved = peer
                        true
                    }
                    approved
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }
        if (attempt !== answer) return@LaunchedEffect
        code = null
        incoming = null
        attempt = null
        if (accepted != null) linked(accepted) else failure = true
    }
    val cancel = {
        code = null
        attempt = null
    }
    val qr = code
    if (qr != null && incoming == null) {
        WatchInvitation(qr, cancel)
        return
    }
    WatchList {
        item(key = "heading") {
            WatchAction(stringResource(R.string.wear_lan_title), back, emphasized = false)
        }
        val peer = incoming
        when {
            peer != null -> {
                item(key = "device") { Text(peer.phone) }
                item(key = "approve") { WatchAction(stringResource(R.string.wear_link_confirm), { attempt?.complete(true) }) }
                item(key = "deny") { WatchAction(stringResource(R.string.wear_link_decline), { attempt?.complete(false) }, emphasized = false) }
            }
            attempt != null -> item(key = "status") { Text(stringResource(R.string.wear_lan_preparing)) }
            else -> {
                if (failure) item(key = "status") { Text(stringResource(R.string.wear_lan_failed)) }
                item(key = "generate") {
                    WatchAction(stringResource(R.string.wear_lan_generate), {
                        failure = false
                        attempt = CompletableDeferred()
                    })
                }
            }
        }
        if (peer == null && attempt != null) {
            item(key = "cancel") {
                WatchAction(stringResource(R.string.wear_lan_cancel), cancel, emphasized = false)
            }
        }
    }
}

@Composable
private fun WatchInvitation(qr: String, cancel: () -> Unit) {
    val bitmap = remember(qr) {
        val matrix = QRCodeWriter().encode(qr, BarcodeFormat.QR_CODE, 240, 240)
        val pixels = IntArray(matrix.width * matrix.height) { index ->
            if (matrix[index % matrix.width, index / matrix.width]) Color.BLACK else Color.WHITE
        }
        Bitmap.createBitmap(pixels, matrix.width, matrix.height, Bitmap.Config.ARGB_8888).asImageBitmap()
    }
    BoxWithConstraints(Modifier.fillMaxSize().background(MaterialTheme.colors.background)) {
        // Keep the QR quiet zone inside the round screen with room for Cancel.
        val diameter = minOf(maxWidth, maxHeight)
        Column(
            Modifier.fillMaxSize().padding(top = diameter * 0.09f, bottom = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                val size = minOf(136.dp, diameter * 0.57f, maxHeight)
                Image(
                    bitmap,
                    stringResource(R.string.wear_lan_qr),
                    Modifier.size(size),
                    filterQuality = FilterQuality.None,
                )
            }
            Box(Modifier.width(diameter * 0.6f)) {
                WatchAction(stringResource(R.string.wear_lan_cancel), cancel, emphasized = false)
            }
        }
    }
}
