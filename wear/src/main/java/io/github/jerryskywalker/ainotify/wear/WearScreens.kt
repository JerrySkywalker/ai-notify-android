package io.github.jerryskywalker.ainotify.wear

import android.text.format.DateUtils
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.ScalingLazyColumnDefaults
import androidx.wear.compose.foundation.lazy.ScalingLazyListAnchorType
import androidx.wear.compose.foundation.lazy.ScalingLazyListScope
import androidx.wear.compose.foundation.lazy.ScalingLazyListState
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.material.Colors
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.PositionIndicator
import androidx.wear.compose.material.Text
import androidx.wear.compose.material.Typography
import io.github.jerryskywalker.ainotify.core.Entry
import io.github.jerryskywalker.ainotify.core.WatchConfiguration
import io.github.jerryskywalker.ainotify.core.WatchLinkStatus
import io.github.jerryskywalker.ainotify.core.WatchReply
import io.github.jerryskywalker.ainotify.core.WatchSource

private val Background = Color(0xFF0C1416)
private val Surface = Color(0xFF172529)
private val Border = Color(0xFF2D4548)
private val Ink = Color(0xFFE9F5F2)
private val Muted = Color(0xFFB6CDCA)
private val Mint = Color(0xFF8EE5CB)
private val Warning = Color(0xFFFFC088)
private val Shape = RoundedCornerShape(16.dp)
private val WearTypography = Typography(defaultFontFamily = FontFamily.Default)
private val Title = WearTypography.title2.copy(fontSize = 18.sp, fontWeight = FontWeight.SemiBold, lineHeight = 22.sp)
private val Label = WearTypography.button.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold, lineHeight = 17.sp)
private val Meta = WearTypography.caption2.copy(fontSize = 11.sp, lineHeight = 15.sp)
private val Preview = WearTypography.body2.copy(fontSize = 13.sp, lineHeight = 17.sp)
private val Body = WearTypography.body1.copy(fontSize = 15.sp, lineHeight = 21.sp)

@Composable
internal fun AINotifyWearTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colors = Colors(
            primary = Mint,
            background = Background,
            surface = Surface,
            error = Warning,
            onPrimary = Background,
            onBackground = Ink,
            onSurface = Ink,
            onSurfaceVariant = Muted,
        ),
        typography = WearTypography,
        content = content,
    )
}

@Composable
internal fun WatchList(
    state: ScalingLazyListState = rememberScalingLazyListState(initialCenterItemIndex = 0),
    content: ScalingLazyListScope.() -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize().background(Background).imePadding()) {
        val side = maxWidth * 0.075f
        ScalingLazyColumn(
            modifier = Modifier.fillMaxSize(),
            state = state,
            anchorType = ScalingLazyListAnchorType.ItemStart,
            autoCentering = null,
            contentPadding = PaddingValues(start = side, end = side, top = 14.dp, bottom = 39.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
            scalingParams = ScalingLazyColumnDefaults.scalingParams(edgeScale = 0.9f, edgeAlpha = 0.85f),
            content = content,
        )
        PositionIndicator(scalingLazyListState = state)
    }
}

@Composable
internal fun InboxScreen(
    events: List<Entry>,
    status: ReceiveStatus,
    state: ScalingLazyListState,
    openConnection: () -> Unit,
    openEntry: (String) -> Unit,
    reviewInvitation: (() -> Unit)? = null,
) {
    WatchList(state) {
        item(key = "header") {
            Header(
                title = stringResource(R.string.wear_inbox),
                subtitle = stringResource(R.string.wear_connection_status, stringResource(status.label)),
                subtitleColor = status.color,
                actionLabel = stringResource(R.string.wear_connection),
                action = openConnection,
            )
        }
        if (reviewInvitation != null) {
            item(key = "invite") { WatchAction(stringResource(R.string.wear_link_review), reviewInvitation) }
        }
        if (events.isEmpty()) {
            item(key = "empty") {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Text(stringResource(R.string.wear_empty), style = Label, color = Ink, textAlign = TextAlign.Center)
                    Text(
                        stringResource(R.string.wear_empty_hint),
                        style = Meta,
                        color = Muted,
                        textAlign = TextAlign.Center,
                    )
                }
            }
            item(key = "connection") {
                WatchAction(stringResource(R.string.wear_connection), openConnection, emphasized = false)
            }
        }
        items(events, key = { it.id }) { entry ->
            EventRow(entry, onClick = { openEntry(entry.id) })
        }
    }
}

@Composable
private fun EventRow(entry: Entry, onClick: () -> Unit) {
    val context = LocalContext.current
    val timeFlags = if (DateUtils.isToday(entry.occurredAt)) DateUtils.FORMAT_SHOW_TIME
        else DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH
    val time = DateUtils.formatDateTime(context, entry.occurredAt, timeFlags)
    Column(
        modifier = Modifier.fillMaxWidth()
            .clip(Shape)
            .background(Surface)
            .clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = 52.dp)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(1.dp),
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                eventTitle(entry), Modifier.weight(1f), style = Label,
                color = if (entry.failedJob) Warning else Mint,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            Text(time, style = Meta, color = Muted, maxLines = 1)
        }
        Text(
            eventSource(entry), style = Meta, color = Muted,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        Text(
            entry.preview?.takeIf(String::isNotBlank) ?: eventFallback(entry),
            style = Preview, color = Ink, maxLines = 2, overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun ReplyScreen(
    entry: Entry,
    reply: WatchReply?,
    canLoadFullReply: Boolean,
    loading: Boolean,
    issue: Int?,
    back: () -> Unit,
    load: () -> Unit,
) {
    val context = LocalContext.current
    val time = DateUtils.formatDateTime(
        context, entry.occurredAt,
        DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH or DateUtils.FORMAT_SHOW_TIME,
    )
    val body = reply?.text ?: entry.preview?.takeIf(String::isNotBlank) ?: eventFallback(entry)
    val parts = remember(body) { splitReply(body) }
    WatchList {
        item(key = "header") {
            Header(
                title = stringResource(if (reply == null) R.string.wear_preview else R.string.wear_full_reply),
                subtitle = stringResource(R.string.wear_back_inbox),
                subtitleColor = Mint,
                actionLabel = stringResource(R.string.wear_back_inbox),
                action = back,
            )
        }
        item(key = "source") {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 7.dp, vertical = 2.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(eventTitle(entry), style = Label, color = if (entry.failedJob) Warning else Mint)
                Text(stringResource(R.string.wear_source_time, eventSource(entry), time), style = Meta, color = Muted)
            }
        }
        items(parts.size, key = { "body-$it" }) { index ->
            Text(
                parts[index],
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                style = Body, color = Ink,
            )
        }
        if (issue != null) {
            item(key = "issue") {
                Text(
                    stringResource(issue), Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                    style = Meta, color = Warning,
                )
            }
        }
        if (reply == null && canLoadFullReply) {
            item(key = "load") {
                WatchAction(
                    label = stringResource(if (loading) R.string.wear_loading_reply else R.string.wear_load_reply),
                    onClick = load,
                    enabled = !loading,
                )
            }
        }
        if (reply?.truncated == true) {
            item(key = "truncated") {
                Text(
                    stringResource(R.string.wear_reply_truncated),
                    Modifier.fillMaxWidth().padding(horizontal = 8.dp), style = Meta, color = Warning,
                )
            }
        }
        item(key = "back") {
            WatchAction(stringResource(R.string.wear_back_inbox), back, emphasized = false)
        }
    }
}

@Composable
internal fun ConnectionScreen(
    relay: String?,
    status: ReceiveStatus,
    receiving: Boolean,
    managedReceiving: Boolean,
    back: () -> Unit,
    edit: () -> Unit,
    toggle: () -> Unit,
    usePhone: () -> Unit,
    openManagement: () -> Unit,
    localPhone: String?,
    openLocal: () -> Unit,
    openLanguage: () -> Unit,
    removeLocal: () -> Unit,
) {
    WatchList {
        item(key = "header") {
            Header(
                title = stringResource(R.string.wear_connection),
                subtitle = stringResource(R.string.wear_back_inbox),
                subtitleColor = Mint,
                actionLabel = stringResource(R.string.wear_back_inbox),
                action = back,
            )
        }
        item(key = "mode") {
            Column(
                Modifier.fillMaxWidth().background(Surface, Shape).padding(horizontal = 11.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    stringResource(when {
                        relay != null -> R.string.wear_direct
                        localPhone != null -> R.string.wear_local_phone
                        else -> R.string.wear_via_phone
                    }),
                    color = Ink, style = Label,
                )
                StatusLine(stringResource(status.label), status.color)
                Text(
                    relay ?: localPhone ?: stringResource(R.string.wear_phone_connection_hint), color = Muted,
                    style = Meta, maxLines = 3, overflow = TextOverflow.Ellipsis,
                )
            }
        }
        item(key = "management") {
            WatchAction(stringResource(R.string.wear_link_management), openManagement, emphasized = false)
        }
        if (relay == null) {
            item(key = "local") {
                WatchAction(
                    stringResource(if (localPhone == null) R.string.wear_lan_title else R.string.wear_lan_remove),
                    if (localPhone == null) openLocal else removeLocal,
                    emphasized = false,
                )
            }
        }
        if (relay != null || localPhone != null) {
            item(key = "receiver") {
                WatchAction(
                    stringResource(if (receiving) R.string.wear_stop_receiver else R.string.wear_start_receiver),
                    toggle,
                    enabled = managedReceiving,
                )
            }
        }
        item(key = "edit") {
            WatchAction(
                stringResource(if (relay == null) R.string.wear_setup_direct else R.string.wear_edit_relay),
                edit, emphasized = relay == null,
            )
        }
        if (relay != null) {
            item(key = "phone") { WatchAction(stringResource(R.string.wear_use_phone), usePhone, emphasized = false) }
        }
        item(key = "language") {
            WatchAction(stringResource(R.string.wear_language), openLanguage, emphasized = false)
        }
    }
}

@Composable
internal fun WatchLanguageScreen(
    current: WatchLanguage,
    back: () -> Unit,
    choose: (WatchLanguage) -> Unit,
) {
    WatchList {
        item(key = "header") {
            val backLabel = stringResource(R.string.wear_back_connection)
            Header(stringResource(R.string.wear_language), backLabel, Mint, backLabel, back)
        }
        items(WatchLanguage.entries, key = { it.tag }) { language ->
            WatchAction(
                stringResource(language.label),
                { choose(language) },
                emphasized = language == current,
                choiceSelected = language == current,
            )
        }
    }
}

@Composable
internal fun WatchManagementScreen(
    enrollment: WatchEnrollment?,
    status: WatchLinkStatus?,
    configuration: WatchConfiguration?,
    back: () -> Unit,
    answer: (Boolean) -> Boolean,
    remove: () -> Boolean,
) {
    var confirmRemove by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    val heading = when (status) {
        WatchLinkStatus.PENDING -> R.string.wear_link_request
        WatchLinkStatus.BOUND -> R.string.wear_link_bound
        WatchLinkStatus.DECLINED -> R.string.wear_link_declined
        WatchLinkStatus.EXPIRED -> R.string.wear_link_expired
        else -> R.string.wear_link_management
    }
    WatchList {
        item(key = "header") {
            val name = enrollment?.phoneName.orEmpty().ifBlank { stringResource(R.string.wear_link_phone) }
            val subtitle = if (status == WatchLinkStatus.PENDING || status == WatchLinkStatus.BOUND) name
                else stringResource(R.string.wear_back_inbox)
            Header(stringResource(heading), subtitle, Mint, stringResource(R.string.wear_back_inbox), back)
        }
        if (status == WatchLinkStatus.PENDING) {
            item(key = "confirm") { WatchAction(stringResource(R.string.wear_link_confirm), { error = !answer(true) }) }
            item(key = "decline") { WatchAction(stringResource(R.string.wear_link_decline), { error = !answer(false) }, emphasized = false) }
        } else if (configuration != null) {
            val options = configuration.options
            item(key = "applied") {
                Column(
                    Modifier.fillMaxWidth().background(Surface, Shape).padding(horizontal = 11.dp, vertical = 7.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Text(stringResource(R.string.wear_link_revision, configuration.revision), style = Label, color = Ink)
                    Text(stringResource(if (options.source == WatchSource.PHONE) R.string.wear_via_phone else R.string.wear_direct), style = Meta, color = Muted)
                    Text(stringResource(if (options.receiving) R.string.wear_link_receiving else R.string.wear_management_paused), style = Meta, color = Muted)
                    Text(stringResource(if (options.showPreviews) R.string.wear_link_previews_shown else R.string.wear_link_previews_hidden), style = Meta, color = Muted)
                }
            }
            item(key = "remove") {
                WatchAction(
                    stringResource(if (confirmRemove) R.string.wear_link_remove_confirm else R.string.wear_link_remove),
                    { if (confirmRemove) error = !remove() else confirmRemove = true },
                    emphasized = false,
                )
            }
        } else {
            item(key = "instructions") {
                Text(stringResource(R.string.wear_link_instructions), Modifier.padding(horizontal = 14.dp), style = Meta, color = Muted)
            }
        }
        if (error) {
            item(key = "error") {
                Text(stringResource(R.string.wear_link_save_failed), Modifier.padding(horizontal = 14.dp), style = Meta, color = Warning)
            }
        }
    }
}

@Composable
internal fun RelayEditor(
    address: String?,
    back: () -> Unit,
    save: (address: String, replacementToken: String) -> Int?,
) {
    var relay by rememberSaveable(address) { mutableStateOf(address.orEmpty()) }
    var token by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<Int?>(null) }
    val focus = LocalFocusManager.current
    val canKeepToken = address != null && relay.trim().trimEnd('/') == address
    WatchList {
        item(key = "header") {
            Header(
                title = stringResource(R.string.wear_edit_relay),
                subtitle = stringResource(R.string.wear_back_connection),
                subtitleColor = Mint,
                actionLabel = stringResource(R.string.wear_back_connection),
                action = back,
            )
        }
        item(key = "address") {
            RelayField(
                label = stringResource(R.string.wear_relay_address),
                placeholder = "https://",
                value = relay,
                onChange = { relay = it; error = null },
                keyboardType = KeyboardType.Uri,
            )
        }
        item(key = "token") {
            RelayField(
                label = stringResource(R.string.wear_reader_token),
                placeholder = stringResource(if (canKeepToken) R.string.wear_keep_token else R.string.wear_enter_token),
                value = token,
                onChange = { token = it; error = null },
                keyboardType = KeyboardType.Password,
                transformation = PasswordVisualTransformation(),
            )
        }
        if (error != null) {
            item(key = "error") {
                Text(
                    stringResource(checkNotNull(error)),
                    Modifier.fillMaxWidth().padding(horizontal = 7.dp), style = Meta, color = Warning,
                )
            }
        }
        item(key = "save") {
            WatchAction(stringResource(R.string.wear_save), onClick = {
                focus.clearFocus()
                error = save(relay, token)
            })
        }
    }
}

@Composable
private fun RelayField(
    label: String,
    placeholder: String,
    value: String,
    onChange: (String) -> Unit,
    keyboardType: KeyboardType,
    transformation: VisualTransformation = VisualTransformation.None,
) {
    val focus = LocalFocusManager.current
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(label, Modifier.padding(horizontal = 8.dp), style = Meta, color = Muted)
        BasicTextField(
            value = value,
            onValueChange = onChange,
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = label }
                .clip(Shape).background(Surface).border(1.dp, Border, Shape),
            singleLine = true,
            textStyle = Label.copy(color = Ink),
            keyboardOptions = KeyboardOptions(keyboardType = keyboardType, autoCorrectEnabled = false, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { focus.clearFocus() }),
            visualTransformation = transformation,
            cursorBrush = SolidColor(Mint),
            decorationBox = { field ->
                Box(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 10.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (value.isEmpty()) {
                        Text(placeholder, style = Preview, color = Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    field()
                }
            },
        )
    }
}

@Composable
private fun Header(
    title: String,
    subtitle: String,
    subtitleColor: Color,
    actionLabel: String,
    action: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth()
            .clip(Shape)
            .clickable(role = Role.Button, onClickLabel = actionLabel, onClick = action)
            .heightIn(min = 48.dp)
            .padding(horizontal = 12.dp, vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(title, style = Title, color = Ink, textAlign = TextAlign.Center)
        Text(subtitle, style = Meta, color = subtitleColor, textAlign = TextAlign.Center)
    }
}

@Composable
private fun StatusLine(text: String, color: Color) {
    Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(5.dp).background(color, CircleShape))
        Text(text, style = Meta, color = color)
    }
}

@Composable
internal fun WatchAction(
    label: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    emphasized: Boolean = true,
    choiceSelected: Boolean? = null,
) {
    Box(
        modifier = Modifier.fillMaxWidth().clip(Shape)
            .background(if (enabled && emphasized) Mint else Surface)
            .clickable(enabled = enabled, role = if (choiceSelected == null) Role.Button else Role.RadioButton, onClick = onClick)
            .semantics { if (choiceSelected != null) selected = choiceSelected }
            .heightIn(min = 48.dp).padding(horizontal = 10.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label, style = Label, textAlign = TextAlign.Center,
            color = if (!enabled) Muted else if (emphasized) Background else Ink,
        )
    }
}

private val ReceiveStatus.color: Color
    get() = when (this) {
        ReceiveStatus.RELAY_CONNECTED, ReceiveStatus.SYNCED_PHONE -> Mint
        ReceiveStatus.RETRYING_RELAY -> Warning
        else -> Muted
    }

private val Entry.failedJob: Boolean
    get() = tool == "background-job" && frontend?.label == "Background job failed"

@Composable
private fun eventTitle(entry: Entry): String = when {
    entry.failedJob -> stringResource(R.string.wear_job_failed)
    entry.tool == "background-job" && entry.frontend?.label == "Background job completed" ->
        stringResource(R.string.wear_job_complete)
    else -> entry.frontend?.label ?: entry.toolLabel
}

private fun eventSource(entry: Entry): String =
    listOfNotNull(entry.deviceName, entry.project?.takeIf(String::isNotBlank)).joinToString(" · ")

@Composable
private fun eventFallback(entry: Entry): String =
    stringResource(if (entry.kind == "test") R.string.wear_test_message else R.string.wear_body_not_shared)

private fun splitReply(text: String): List<String> = buildList {
    var start = 0
    while (start < text.length) {
        var end = minOf(start + 600, text.length)
        if (end < text.length && text[end - 1].isHighSurrogate()) end--
        add(text.substring(start, end))
        start = end
    }
}
