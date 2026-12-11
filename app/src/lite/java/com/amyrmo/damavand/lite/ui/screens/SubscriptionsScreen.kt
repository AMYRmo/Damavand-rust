package com.amyrmo.damavand.lite.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.amyrmo.damavand.lite.AppNotificationManager
import com.amyrmo.damavand.lite.QrShare
import com.amyrmo.damavand.lite.R
import com.amyrmo.damavand.lite.Subscription
import com.amyrmo.damavand.lite.SubscriptionPreset
import com.amyrmo.damavand.lite.ui.LiteViewModel
import com.amyrmo.damavand.lite.ui.components.CircleIconButton
import com.amyrmo.damavand.lite.ui.components.DragHandleVector
import com.amyrmo.damavand.lite.ui.components.EditVector
import com.amyrmo.damavand.lite.ui.components.QrVector
import com.amyrmo.damavand.lite.ui.components.RefreshVector
import com.amyrmo.damavand.lite.ui.components.ShareVector
import com.amyrmo.damavand.lite.ui.components.TrashVector
import sh.calvin.reorderable.ReorderableCollectionItemScope
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState
import com.amyrmo.damavand.lite.ui.subscriptionUsageMath
import com.amyrmo.damavand.lite.ui.subscriptionUsageTexts
import com.amyrmo.damavand.lite.ui.theme.LiteColors
import com.amyrmo.damavand.lite.ui.theme.LiteFormat
import com.amyrmo.damavand.lite.ui.theme.Vazirmatn
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Subscriptions manager (rewritten 1.0.9 from ZedSecure 3.2.0
 * `SubscriptionsSheet`, as a Damavand full screen; 1.0.11: drag
 * reorder + QR share, same source): an add form (name / URL), a
 * group form, and the list — each row with a drag handle, an
 * auto-update Switch, refresh / QR / share / edit / delete, and the
 * usage block (bar, usage + expiry, Support / Website chips). The
 * look stays Damavand's (surface cards, Damavand Red accent,
 * Vazirmatn); only the logic and the content come from ZedSecure.
 */
@Composable
fun SubscriptionsScreen(vm: LiteViewModel, onBack: () -> Unit) {
    val context = LocalContext.current
    val subscriptions by vm.subscriptions.collectAsState()
    val profiles by vm.profiles.collectAsState()
    val updatingSubs by vm.updatingSubs.collectAsState()
    val subErrors by vm.subErrors.collectAsState()
    // 1.0.20 (audit): dialog targets are ids, not objects — the
    // objects were remember() state and vanished on rotation.
    var editSubId by rememberSaveable { mutableStateOf<String?>(null) }
    var deleteSubId by rememberSaveable { mutableStateOf<String?>(null) }
    var qrSubId by rememberSaveable { mutableStateOf<String?>(null) }
    val editSub = editSubId?.let { id -> subscriptions.firstOrNull { it.id == id } }
    val deleteSub = deleteSubId?.let { id -> subscriptions.firstOrNull { it.id == id } }
    val qrSub = qrSubId?.let { id -> subscriptions.firstOrNull { it.id == id } }

    // 1.0.11 (ZedSecure SubscriptionsSheet): the drag-reorder state —
    // `order` mirrors the subscription list locally while a row is
    // being dragged; the repo move lands on drag stop.
    val listState = rememberLazyListState()
    var order by remember { mutableStateOf(subscriptions) }
    // 1.0.20 (audit): the order used to reset to `subscriptions` on
    // EVERY emission — a refresh mid-drag snapped the row back under
    // the finger. Resync only when the SET of ids changes (an add /
    // remove); a pure reorder during a drag is the drag itself.
    // Audit-1027 (#268): when the id set matches, refresh the objects
    // in place — a toggle/edit/lock keeps the same ids but must not
    // render stale rows (e.g. an auto-update switch snapping back)
    // until a row is added/deleted.
    LaunchedEffect(subscriptions) {
        if (subscriptions.map { it.id }.toSet() != order.map { it.id }.toSet()) {
            order = subscriptions
        } else {
            order = order.mapNotNull { local -> subscriptions.firstOrNull { it.id == local.id } }
        }
    }
    val reorderState = rememberReorderableLazyListState(listState) { from, to ->
        val f = order.indexOfFirst { it.id == from.key }
        val t = order.indexOfFirst { it.id == to.key }
        if (f >= 0 && t >= 0) order = order.toMutableList().apply { add(t, removeAt(f)) }
    }

    var addName by rememberSaveable { mutableStateOf("") }
    var addUrl by rememberSaveable { mutableStateOf("") }
    val subImport by vm.subImport.collectAsState()
    val adding = subImport == LiteViewModel.SubImportState.Adding
    LaunchedEffect(subImport) {
        when (val st = subImport) {
            is LiteViewModel.SubImportState.Added -> {
                vm.resetSubImport()
                // 1.0.20 (audit): the name + count ride with the
                // state now — the old code re-matched by raw URL
                // and toasted the wrong sub with 0 servers. A pasted
                // single link is not a subscription — say so.
                AppNotificationManager.show(
                    if (st.single) {
                        context.getString(R.string.subs_imported_single, st.count)
                    } else {
                        context.getString(
                            R.string.subs_imported,
                            st.name,
                            st.count
                        )
                    }
                )
                addName = ""
                addUrl = ""
            }
            // 1.0.11 (§8): the sub was saved first and the fetch
            // failed on the network — the empty sub stays in the
            // list, so the form clears like a success, with the
            // unreachable toast instead of the imported one.
            is LiteViewModel.SubImportState.SavedUnreachable -> {
                vm.resetSubImport()
                AppNotificationManager.show(
                    context.getString(R.string.subs_saved_unreachable, st.name)
                )
                addName = ""
                addUrl = ""
            }
            is LiteViewModel.SubImportState.Failed -> {
                vm.resetSubImport()
                AppNotificationManager.show(
                    if (st.count > 0) context.getString(st.resId, st.count)
                    else context.getString(st.resId)
                )
            }
            else -> Unit
        }
    }

    var groupName by rememberSaveable { mutableStateOf("") }

    fun shareText(text: String) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }
        context.startActivity(Intent.createChooser(intent, null))
    }

    LazyColumn(
        state = listState,
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp)
    ) {
        item {
            Spacer(Modifier.height(24.dp))
            SubScreenHeader(titleRes = R.string.subs_title, onBack = onBack)
            Spacer(Modifier.height(16.dp))
        }
        // ---- add subscription ----
        item {
            Text(
                text = stringResource(R.string.subs_add),
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                color = LiteColors.text,
                fontFamily = Vazirmatn
            )
            Spacer(Modifier.height(8.dp))
            SubTextField(
                value = addName,
                onValueChange = { addName = it },
                placeholderRes = R.string.subs_name,
                enabled = !adding
            )
            Spacer(Modifier.height(8.dp))
            SubTextField(
                value = addUrl,
                onValueChange = { addUrl = it },
                placeholderRes = R.string.subs_url,
                enabled = !adding,
                ltr = true,
                keyboardType = KeyboardType.Uri
            )
            Spacer(Modifier.height(12.dp))
            AddFetchButton(
                enabled = addUrl.isNotBlank() && !adding,
                adding = adding,
                onClick = {
                    vm.addSubscription(addUrl.trim(), addName.trim())
                }
            )
            Spacer(Modifier.height(24.dp))
        }
        // ---- add group ----
        item {
            Text(
                text = stringResource(R.string.groups_add),
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                color = LiteColors.text,
                fontFamily = Vazirmatn
            )
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                SubTextField(
                    value = groupName,
                    onValueChange = { groupName = it },
                    placeholderRes = R.string.groups_name,
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.width(8.dp))
                TextButton(
                    enabled = groupName.isNotBlank(),
                    onClick = {
                        vm.addGroup(groupName.trim())
                        groupName = ""
                    }
                ) {
                    Text(
                        text = stringResource(R.string.subs_add),
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (groupName.isNotBlank()) LiteColors.accent else LiteColors.textMuted,
                        fontFamily = Vazirmatn
                    )
                }
            }
            Spacer(Modifier.height(24.dp))
        }
        // ---- existing list ----
        item {
            Text(
                text = stringResource(R.string.subs_existing),
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                color = LiteColors.text,
                fontFamily = Vazirmatn
            )
            Spacer(Modifier.height(8.dp))
        }
        if (subscriptions.isEmpty()) {
            item {
                Text(
                    text = stringResource(R.string.subs_empty),
                    fontSize = 14.sp,
                    color = LiteColors.textSecondary,
                    fontFamily = Vazirmatn,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 32.dp, bottom = 32.dp)
                )
            }
        } else {
            items(order, key = { it.id }) { sub ->
                ReorderableItem(reorderState, key = sub.id) { dragging ->
                    // 1.0.20 (audit): always the live profile count —
                    // the cached serverCount went stale after a
                    // prune/refresh and the row lied about it.
                    val count = profiles.count { it.subscriptionId == sub.id }
                    SubscriptionRow(
                        sub = sub,
                        profileCount = count,
                        dragging = dragging,
                        updating = sub.id in updatingSubs,
                        errorRes = subErrors[sub.id]?.let { err ->
                            if (err.arg != null) context.getString(err.resId, err.arg)
                            else context.getString(err.resId)
                        },
                        onDragStopped = {
                            val target = subscriptions.getOrNull(
                                order.indexOfFirst { it.id == sub.id }
                            )
                            if (target != null && target.id != sub.id) {
                                vm.moveSubscription(sub.id, target.id)
                            }
                        },
                        onAutoUpdate = { vm.setSubscriptionAutoUpdate(sub.id, it) },
                        onRefresh = { vm.updateSubscription(sub.id) },
                        onQr = { qrSubId = sub.id },
                        onShare = { shareText(sub.url) },
                        onEdit = { editSubId = sub.id },
                        onDelete = { deleteSubId = sub.id }
                    )
                    Spacer(Modifier.height(12.dp))
                }
            }
        }
        item { Spacer(Modifier.height(24.dp)) }
    }

    val editing = editSub
    if (editing != null) {
        EditSubscriptionDialog(
            sub = editing,
            onDismiss = { editSubId = null },
            onSave = { name, url, preset, intervalOverrideHours, viaProxy ->
                vm.editSubscription(editing.id, name, url, preset, intervalOverrideHours, viaProxy)
                editSubId = null
            }
        )
    }

    // 1.0.11 (§5, ZedSecure QrDialog): the subscription URL as a QR
    // code, with the raw URL below and Copy / Share.
    val qrTarget = qrSub
    if (qrTarget != null) {
        SubscriptionQrDialog(
            sub = qrTarget,
            onShare = { shareText(qrTarget.url) },
            onDismiss = { qrSubId = null }
        )
    }

    val deleting = deleteSub
    if (deleting != null) {
        AlertDialog(
            onDismissRequest = { deleteSubId = null },
            title = {
                Text(
                    text = stringResource(R.string.sub_delete_title),
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    color = LiteColors.text,
                    fontFamily = Vazirmatn
                )
            },
            text = {
                Text(
                    text = stringResource(R.string.sub_delete_body, deleting.displayName),
                    fontSize = 14.sp,
                    color = LiteColors.textSecondary,
                    fontFamily = Vazirmatn
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        vm.deleteSubscription(deleting.id)
                        deleteSubId = null
                    }
                ) {
                    Text(
                        text = stringResource(R.string.server_delete_confirm),
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        color = LiteColors.error,
                        fontFamily = Vazirmatn
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteSubId = null }) {
                    Text(
                        text = stringResource(R.string.sub_import_cancel),
                        fontSize = 14.sp,
                        color = LiteColors.textSecondary,
                        fontFamily = Vazirmatn
                    )
                }
            },
            containerColor = LiteColors.surface,
            shape = RoundedCornerShape(20.dp)
        )
    }
}

@Composable
private fun SubTextField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholderRes: Int,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    ltr: Boolean = false,
    keyboardType: KeyboardType = KeyboardType.Text,
    minLines: Int = 1,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        placeholder = {
            Text(
                text = stringResource(placeholderRes),
                fontSize = 14.sp,
                color = LiteColors.textMuted,
                fontFamily = Vazirmatn
            )
        },
        singleLine = minLines == 1,
        minLines = minLines,
        enabled = enabled,
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
        textStyle = TextStyle(
            fontFamily = Vazirmatn,
            fontSize = 14.sp,
            color = LiteColors.text,
            textDirection = if (ltr) TextDirection.Ltr else TextDirection.Content
        ),
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = LiteColors.hairlineStrong,
            unfocusedBorderColor = LiteColors.hairline,
            cursorColor = LiteColors.accent,
            focusedContainerColor = Color.Transparent,
            unfocusedContainerColor = Color.Transparent
        ),
        shape = RoundedCornerShape(10.dp),
        modifier = modifier.fillMaxWidth()
    )
}

@Composable
private fun AddFetchButton(enabled: Boolean, adding: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(50.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(if (enabled) LiteColors.accent else LiteColors.surface2)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (adding) {
            CircularProgressIndicator(
                modifier = Modifier.size(20.dp),
                color = LiteColors.onAccent,
                strokeWidth = 2.dp
            )
            Spacer(Modifier.width(8.dp))
        }
        Text(
            text = stringResource(R.string.subs_add_and_fetch),
            fontSize = 15.sp,
            fontWeight = FontWeight.Bold,
            color = if (enabled) LiteColors.onAccent else LiteColors.textMuted,
            fontFamily = Vazirmatn
        )
    }
}

@Composable
// 1.0.11 (§6): the row is a member of ReorderableCollectionItemScope
// so the drag handle can call the scope's `draggableHandle` — the
// member extension is only in scope inside a ReorderableItem lambda
// (a plain top-level import of it does not exist in 3.1.0).
private fun ReorderableCollectionItemScope.SubscriptionRow(
    sub: Subscription,
    profileCount: Int,
    dragging: Boolean,
    updating: Boolean,
    errorRes: String?,
    onDragStopped: () -> Unit,
    onAutoUpdate: (Boolean) -> Unit,
    onRefresh: () -> Unit,
    onQr: () -> Unit,
    onShare: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(
                if (dragging) LiteColors.surface2 else LiteColors.surface,
                RoundedCornerShape(20.dp)
            )
            .border(1.dp, LiteColors.hairline, RoundedCornerShape(20.dp))
            .padding(horizontal = 14.dp, vertical = 12.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            // Drag handle (1.0.11, ZedSecure `ic_drag_handle`): the
            // row moves while this is held; the repo move lands on
            // drag stop (see the call site).
            Icon(
                imageVector = DragHandleVector,
                contentDescription = stringResource(R.string.subs_reorder),
                tint = LiteColors.textSecondary,
                modifier = Modifier
                    .padding(end = 8.dp)
                    .size(20.dp)
                    .draggableHandle(onDragStopped = onDragStopped)
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = sub.title.ifBlank { sub.displayName },
                    fontSize = 14.5.sp,
                    fontWeight = FontWeight.Bold,
                    color = LiteColors.text,
                    fontFamily = Vazirmatn,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (!sub.isGroup) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = sub.url,
                        fontSize = 11.sp,
                        color = LiteColors.textMuted,
                        fontFamily = Vazirmatn,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = TextStyle(textDirection = TextDirection.Ltr)
                    )
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    text = stringResource(
                        R.string.subs_profiles_count,
                        LiteFormat.toPersian(profileCount.toString())
                    ) + " — " + formatLastUpdated(sub.lastUpdated),
                    fontSize = 12.sp,
                    color = LiteColors.textSecondary,
                    fontFamily = Vazirmatn
                )
            }
            if (!sub.isGroup) {
                Switch(
                    checked = sub.autoUpdate,
                    onCheckedChange = onAutoUpdate,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = LiteColors.onAccent,
                        checkedTrackColor = LiteColors.accent,
                        checkedBorderColor = Color.Transparent,
                        uncheckedThumbColor = LiteColors.text,
                        uncheckedTrackColor = LiteColors.surface2,
                        uncheckedBorderColor = LiteColors.hairlineStrong
                    )
                )
            }
        }
        if (errorRes != null) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = errorRes,
                fontSize = 12.5.sp,
                color = LiteColors.error,
                fontFamily = Vazirmatn,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(Modifier.height(8.dp))
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (!sub.isGroup) {
                if (updating) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(36.dp).padding(8.dp),
                        color = LiteColors.accent,
                        strokeWidth = 2.dp
                    )
                } else {
                    CircleIconButton(
                        buttonSize = 36.dp,
                        glyphSize = 16.dp,
                        filled = false,
                        onClick = onRefresh,
                        glyphColor = LiteColors.text,
                        icon = RefreshVector,
                        contentDescription = stringResource(R.string.subs_update)
                    )
                }
                CircleIconButton(
                    buttonSize = 36.dp,
                    glyphSize = 16.dp,
                    filled = false,
                    onClick = onQr,
                    glyphColor = LiteColors.text,
                    icon = QrVector,
                    contentDescription = stringResource(R.string.action_share_qr)
                )
                CircleIconButton(
                    buttonSize = 36.dp,
                    glyphSize = 16.dp,
                    filled = false,
                    onClick = onShare,
                    glyphColor = LiteColors.text,
                    icon = ShareVector,
                    contentDescription = stringResource(R.string.server_menu_share)
                )
            }
            CircleIconButton(
                buttonSize = 36.dp,
                glyphSize = 16.dp,
                filled = false,
                onClick = onEdit,
                glyphColor = LiteColors.text,
                icon = EditVector,
                contentDescription = stringResource(R.string.subs_edit)
            )
            CircleIconButton(
                buttonSize = 36.dp,
                glyphSize = 16.dp,
                filled = false,
                onClick = onDelete,
                glyphColor = LiteColors.error,
                icon = TrashVector,
                contentDescription = stringResource(R.string.sub_menu_delete)
            )
        }
        SubscriptionUsageBlock(sub = sub)
    }
}

/**
 * The subscription URL as a QR code (1.0.11, ZedSecure `QrDialog`),
 * drawn from the same [QrShare.bitmap] the profile share dialog
 * uses — no new dependency. A URL too long to encode shows
 * `qr_too_large` instead, with Copy / Share still available.
 */
@Composable
private fun SubscriptionQrDialog(
    sub: Subscription,
    onShare: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val qr = remember(sub.url) { QrShare.bitmap(sub.url, 512) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = sub.title.ifBlank { sub.displayName },
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                color = LiteColors.text,
                fontFamily = Vazirmatn
            )
        },
        text = {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                if (qr != null) {
                    Image(
                        bitmap = qr.asImageBitmap(),
                        contentDescription = null,
                        modifier = Modifier
                            .size(220.dp)
                            .background(Color.White, RoundedCornerShape(12.dp))
                            .padding(8.dp)
                    )
                    Spacer(Modifier.height(12.dp))
                } else {
                    Text(
                        text = stringResource(R.string.qr_too_large),
                        fontSize = 14.sp,
                        color = LiteColors.textSecondary,
                        fontFamily = Vazirmatn,
                        textAlign = TextAlign.Center
                    )
                    Spacer(Modifier.height(12.dp))
                }
                Text(
                    text = sub.url,
                    fontSize = 12.sp,
                    color = LiteColors.textSecondary,
                    fontFamily = Vazirmatn,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                    style = TextStyle(textDirection = TextDirection.Ltr),
                    textAlign = TextAlign.Center
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val clip = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    clip?.setPrimaryClip(ClipData.newPlainText("damavand-lite", sub.url))
                    AppNotificationManager.show(context.getString(R.string.server_share_copy))
                    onDismiss()
                }
            ) {
                Text(
                    text = stringResource(R.string.server_share_copy),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    color = LiteColors.text,
                    fontFamily = Vazirmatn
                )
            }
        },
        dismissButton = {
            TextButton(
                onClick = {
                    onShare()
                    onDismiss()
                }
            ) {
                Text(
                    text = stringResource(R.string.server_share_send),
                    fontSize = 14.sp,
                    color = LiteColors.textSecondary,
                    fontFamily = Vazirmatn
                )
            }
        },
        containerColor = LiteColors.surface,
        shape = RoundedCornerShape(20.dp)
    )
}

/**
 * The usage block under a manager row (1.0.9, ZedSecure
 * `SubscriptionUsage`): the bar, usage + expiry texts, and
 * Support / Website chips. Renders nothing at all when the sub
 * reports no usage, no expiry and no links.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SubscriptionUsageBlock(sub: Subscription) {
    val context = LocalContext.current
    val math = subscriptionUsageMath(sub)
    val (usageText, expiryText) = subscriptionUsageTexts(sub, math)
    val hasLinks = sub.supportUrl.isNotBlank() || sub.websiteUrl.isNotBlank()
    if (usageText == null && expiryText == null && !hasLinks) return
    Spacer(Modifier.height(10.dp))
    if (math.fraction != null) {
        val fill = if (math.exhausted) LiteColors.error
        else if (math.warning) LiteColors.amber else LiteColors.accent
        Box(
            Modifier
                .fillMaxWidth()
                .height(4.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(LiteColors.hairline)
        ) {
            Box(
                Modifier
                    .fillMaxWidth(math.fraction.coerceIn(0f, 1f).coerceAtLeast(0.02f))
                    .height(4.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(fill)
            )
        }
        Spacer(Modifier.height(8.dp))
    }
    if (usageText != null || expiryText != null) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = usageText.orEmpty(),
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Medium,
                color = LiteColors.text,
                fontFamily = Vazirmatn,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false)
            )
            if (expiryText != null) {
                Text(
                    text = expiryText,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = if (math.expired || math.exhausted) LiteColors.error
                    else if (math.warning) LiteColors.amber else LiteColors.text,
                    fontFamily = Vazirmatn,
                    maxLines = 1
                )
            }
        }
    }
    if (hasLinks) {
        Spacer(Modifier.height(10.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (sub.supportUrl.isNotBlank()) {
                SubLinkChip(
                    label = stringResource(R.string.sub_card_support),
                    onClick = { openUrl(context, sub.supportUrl) }
                )
            }
            if (sub.websiteUrl.isNotBlank()) {
                SubLinkChip(
                    label = stringResource(R.string.sub_card_website),
                    onClick = { openUrl(context, sub.websiteUrl) }
                )
            }
        }
    }
}

@Composable
private fun SubLinkChip(label: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .height(34.dp)
            .clip(RoundedCornerShape(17.dp))
            .background(LiteColors.accent.copy(alpha = 0.14f))
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            color = LiteColors.accent,
            fontFamily = Vazirmatn
        )
    }
}

/**
 * The edit dialog (1.0.9, ZedSecure `subs_edit`; 1.0.10: the
 * User-Agent picker is gone): name, URL, and the collapsible
 * preset section — open by default when the preset is non-empty.
 * A group edits its name only. Saving with a changed preset
 * re-fetches the subscription (the ViewModel handles that).
 * Wave B (1.0.31): per-subscription update options — an update
 * interval override in hours (blank = panel header / global
 * interval) and update-via-proxy (fetch through the live tunnel).
 */
@Composable
private fun EditSubscriptionDialog(
    sub: Subscription,
    onDismiss: () -> Unit,
    onSave: (name: String, url: String, preset: SubscriptionPreset, updateIntervalOverrideHours: Int?, updateViaProxy: Boolean) -> Unit,
) {
    var name by remember(sub.id) { mutableStateOf(sub.name) }
    var url by remember(sub.id) { mutableStateOf(sub.url) }
    var intervalText by remember(sub.id) {
        mutableStateOf(sub.updateIntervalOverrideHours?.toString().orEmpty())
    }
    var viaProxy by remember(sub.id) { mutableStateOf(sub.updateViaProxy) }
    var presetAddress by remember(sub.id) { mutableStateOf(sub.preset.address) }
    var presetFp by remember(sub.id) { mutableStateOf(sub.preset.fingerprint) }
    var presetAlpn by remember(sub.id) { mutableStateOf(sub.preset.alpn) }
    var presetFm by remember(sub.id) { mutableStateOf(sub.preset.finalMask) }
    var presetCs by remember(sub.id) { mutableStateOf(sub.preset.cipherSuites) }
    var presetEch by remember(sub.id) { mutableStateOf(sub.preset.echConfigList) }
    var presetOpen by remember(sub.id) { mutableStateOf(!sub.preset.isEmpty) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = stringResource(R.string.subs_edit),
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                color = LiteColors.text,
                fontFamily = Vazirmatn
            )
        },
        text = {
            Column {
                SubTextField(
                    value = name,
                    onValueChange = { name = it },
                    placeholderRes = R.string.subs_name
                )
                if (!sub.isGroup) {
                    Spacer(Modifier.height(8.dp))
                    SubTextField(
                        value = url,
                        onValueChange = { url = it },
                        placeholderRes = R.string.subs_url,
                        ltr = true,
                        keyboardType = KeyboardType.Uri,
                        minLines = 2
                    )
                    Spacer(Modifier.height(8.dp))
                    // Wave B (1.0.31): per-subscription update
                    // options — interval override (hours, blank =
                    // panel header / global) and update-via-proxy.
                    SubTextField(
                        value = intervalText,
                        onValueChange = { intervalText = it.filter { c -> c.isDigit() }.take(3) },
                        placeholderRes = R.string.subs_update_interval_hint,
                        ltr = true,
                        keyboardType = KeyboardType.Number
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.subs_update_interval_desc),
                        fontSize = 12.sp,
                        color = LiteColors.textSecondary,
                        fontFamily = Vazirmatn
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.subs_update_via_proxy),
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = LiteColors.text,
                                fontFamily = Vazirmatn
                            )
                            Text(
                                text = stringResource(R.string.subs_update_via_proxy_desc),
                                fontSize = 12.sp,
                                color = LiteColors.textSecondary,
                                fontFamily = Vazirmatn
                            )
                        }
                        Switch(
                            checked = viaProxy,
                            onCheckedChange = { viaProxy = it },
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = LiteColors.onAccent,
                                checkedTrackColor = LiteColors.accent,
                                checkedBorderColor = Color.Transparent,
                                uncheckedThumbColor = LiteColors.text,
                                uncheckedTrackColor = LiteColors.surface2,
                                uncheckedBorderColor = LiteColors.hairlineStrong
                            )
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { presetOpen = !presetOpen }
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.subs_preset_title),
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = LiteColors.text,
                            fontFamily = Vazirmatn,
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            text = if (presetOpen) "−" else "+",
                            fontSize = 18.sp,
                            color = LiteColors.textSecondary,
                            fontFamily = Vazirmatn
                        )
                    }
                    if (presetOpen) {
                        Text(
                            text = stringResource(R.string.subs_preset_hint),
                            fontSize = 12.sp,
                            color = LiteColors.textSecondary,
                            fontFamily = Vazirmatn
                        )
                        Spacer(Modifier.height(8.dp))
                        SubTextField(
                            value = presetAddress,
                            onValueChange = { presetAddress = it },
                            placeholderRes = R.string.subs_preset_address,
                            ltr = true
                        )
                        Spacer(Modifier.height(8.dp))
                        SubTextField(
                            value = presetFp,
                            onValueChange = { presetFp = it },
                            placeholderRes = R.string.subs_preset_fingerprint,
                            ltr = true
                        )
                        Spacer(Modifier.height(8.dp))
                        SubTextField(
                            value = presetAlpn,
                            onValueChange = { presetAlpn = it },
                            placeholderRes = R.string.subs_preset_alpn,
                            ltr = true
                        )
                        Spacer(Modifier.height(8.dp))
                        SubTextField(
                            value = presetFm,
                            onValueChange = { presetFm = it },
                            placeholderRes = R.string.subs_preset_finalmask,
                            ltr = true,
                            minLines = 2
                        )
                        Spacer(Modifier.height(8.dp))
                        SubTextField(
                            value = presetCs,
                            onValueChange = { presetCs = it },
                            placeholderRes = R.string.subs_preset_ciphers,
                            ltr = true
                        )
                        Spacer(Modifier.height(8.dp))
                        SubTextField(
                            value = presetEch,
                            onValueChange = { presetEch = it },
                            placeholderRes = R.string.subs_preset_ech,
                            ltr = true,
                            minLines = 2
                        )
                    }
                }
            }
        },
        confirmButton = {
            // 1.0.20 (audit): a blank URL used to save silently and
            // do nothing — the save is disabled until the URL (or a
            // group, which has none) is valid.
            TextButton(
                enabled = sub.isGroup || url.isNotBlank(),
                onClick = {
                    onSave(
                        name.trim(),
                        url.trim(),
                        SubscriptionPreset(
                            address = presetAddress.trim(),
                            fingerprint = presetFp.trim(),
                            alpn = presetAlpn.trim(),
                            finalMask = presetFm.trim(),
                            cipherSuites = presetCs.trim(),
                            echConfigList = presetEch.trim(),
                        ),
                        // Wave B (1.0.31): blank = no override; a
                        // number is clamped to 1..168 h by the repo.
                        intervalText.toIntOrNull(),
                        viaProxy,
                    )
                }
            ) {
                Text(
                    text = stringResource(R.string.server_edit_save),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (sub.isGroup || url.isNotBlank()) LiteColors.text else LiteColors.textMuted,
                    fontFamily = Vazirmatn
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(
                    text = stringResource(R.string.sub_import_cancel),
                    fontSize = 14.sp,
                    color = LiteColors.textSecondary,
                    fontFamily = Vazirmatn
                )
            }
        },
        containerColor = LiteColors.surface,
        shape = RoundedCornerShape(20.dp)
    )
}

private fun openUrl(context: android.content.Context, url: String) {
    if (url.isBlank()) return
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    } catch (_: Exception) {
        // No browser / bad URL — the button just does nothing.
    }
}

@Composable
private fun formatLastUpdated(ts: Long): String {
    if (ts <= 0) return stringResource(R.string.subs_updated_never)
    val date = SimpleDateFormat("yyyy/MM/dd HH:mm", Locale.US).format(Date(ts))
    return LiteFormat.toPersian(date)
}
