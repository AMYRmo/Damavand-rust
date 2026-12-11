package com.amyrmo.damavand.lite.ui.screens

import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.repeatOnLifecycle
import com.amyrmo.damavand.lite.R
import com.amyrmo.damavand.lite.ui.LiteViewModel
import com.amyrmo.damavand.lite.ui.components.ShareLineIcon
import com.amyrmo.damavand.lite.ui.components.TrashLineIcon
import com.amyrmo.damavand.lite.ui.theme.LiteColors
import com.amyrmo.damavand.lite.ui.theme.LiteFormat
import com.amyrmo.damavand.lite.ui.theme.Vazirmatn

/**
 * Log viewer (3.1.0, PattNG): the app's event log, live, with a
 * text filter, clear and share. Newest lines at the bottom.
 */
@Composable
fun LogsScreen(vm: LiteViewModel, onBack: () -> Unit) {
    val lines by vm.logLines.collectAsState()
    val coreLines by vm.coreLogLines.collectAsState()
    // 1.0.33 (crash logging): the newest crash-<stamp>.txt the
    // uncaught-exception handler wrote to filesDir.
    val crashLines by vm.crashLogLines.collectAsState()
    val context = LocalContext.current
    var filter by rememberSaveable { mutableStateOf("") }
    var showCore by rememberSaveable { mutableStateOf(false) }
    var showCrash by rememberSaveable { mutableStateOf(false) }
    // 1.0.34: All — the app log + the newest crash file combined.
    var showAll by rememberSaveable { mutableStateOf(false) }
    var showClearConfirm by rememberSaveable { mutableStateOf(false) }
    // 1.0.20 (audit UI, rotation): the scroll position is
    // saveable state, like the Servers tab list in MainActivity.
    val listState = rememberSaveable(saver = androidx.compose.foundation.lazy.LazyListState.Saver) {
        androidx.compose.foundation.lazy.LazyListState()
    }

    // Load the core/crash log when its tab is opened — and keep it
    // fresh while the tab is open (1.0.20, audit): it used to be a
    // one-time snapshot, so new core lines never appeared.
    // 1.0.20 (audit UI): the loop ran while the app was
    // backgrounded — gate it on RESUMED, the same fix StatsScreen's
    // usage loop got in 1.0.7 (U-19).
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    LaunchedEffect(showCore, showCrash, showAll, lifecycleOwner) {
        if (!showCore && !showCrash && !showAll) return@LaunchedEffect
        lifecycleOwner.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.RESUMED) {
            while (true) {
                // 1.0.34: All needs the crash file refreshed too —
                // the app log is live on its own.
                if (showCrash || showAll) vm.refreshCrashLog() else vm.refreshCoreLog()
                kotlinx.coroutines.delay(5_000)
            }
        }
    }

    // 1.0.34: All is the app log followed by the newest crash file
    // (with its header line). The crash lines carry no per-line
    // timestamps, so they cannot be interleaved by time — app
    // lines first, crash lines after, newest at the bottom within
    // each section.
    val sourceLines = when {
        showAll -> lines + crashLines
        showCrash -> crashLines
        showCore -> coreLines
        else -> lines
    }
    val shown = remember(sourceLines, filter) {
        val q = filter.trim()
        if (q.isEmpty()) sourceLines else sourceLines.filter { it.contains(q, ignoreCase = true) }
    }
    // Follow the tail only while the user is at the bottom, so reading
    // older lines isn't interrupted.
    val atBottom by remember {
        derivedStateOf {
            val info = listState.layoutInfo
            val lastVisible = info.visibleItemsInfo.lastOrNull()?.index ?: -1
            lastVisible >= info.totalItemsCount - 3
        }
    }
    // Keyed on the newest line, not the size: once the 300-line buffer
    // is full the size stops changing and the list stopped following.
    LaunchedEffect(shown.size, shown.lastOrNull()) {
        if (shown.isNotEmpty() && atBottom) listState.scrollToItem(shown.size - 1)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp)
    ) {
        Spacer(Modifier.height(24.dp))
        val clearLabel = stringResource(R.string.logs_clear)
        val shareLabel = stringResource(R.string.logs_share)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(modifier = Modifier.weight(1f)) {
                SubScreenHeader(titleRes = R.string.logs_title, onBack = onBack)
            }
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .background(Color.Transparent, CircleShape)
                    .border(1.dp, LiteColors.hairline, CircleShape)
                    .clickable(
                        role = Role.Button,
                        onClick = { showClearConfirm = true }
                    )
                    .semantics { contentDescription = clearLabel },
                contentAlignment = Alignment.Center
            ) {
                TrashLineIcon(size = 18.dp, color = LiteColors.error)
            }
            Spacer(Modifier.width(8.dp))
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .background(Color.Transparent, CircleShape)
                    .border(1.dp, LiteColors.hairline, CircleShape)
                    .clickable(
                        role = Role.Button,
                        // 1.0.20 (audit UI): sharing with nothing
                        // shown sent empty text — disabled instead.
                        enabled = shown.isNotEmpty(),
                        onClick = {
                            // 1.0.20 (audit): the share used to send
                            // the FILTERED lines with no indication —
                            // the receiver could not tell lines were
                            // missing. A header line says so.
                            val q = filter.trim()
                            val body = if (q.isEmpty()) {
                                shown.joinToString("\n")
                            } else {
                                val header = context.getString(
                                    R.string.logs_share_filtered,
                                    q,
                                    LiteFormat.toPersian(shown.size.toString()),
                                    LiteFormat.toPersian(sourceLines.size.toString())
                                )
                                "$header\n${shown.joinToString("\n")}"
                            }
                            val intent = Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_TEXT, body)
                            }
                            context.startActivity(Intent.createChooser(intent, "Damavand Lite"))
                        }
                    )
                    .semantics { contentDescription = shareLabel },
                contentAlignment = Alignment.Center
            ) {
                ShareLineIcon(
                    size = 18.dp,
                    color = if (shown.isNotEmpty()) LiteColors.text else LiteColors.textMuted
                )
            }
        }
        Spacer(Modifier.height(16.dp))
        // Source switch (3.2.0): app log vs the DMcore core error log.
        // 1.0.33: + the crash files the handler wrote to filesDir.
        // 1.0.34: + All — app log + newest crash file combined.
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            LogSourceChip(
                labelRes = R.string.logs_source_app,
                selected = !showCore && !showCrash && !showAll,
                onClick = { showCore = false; showCrash = false; showAll = false }
            )
            LogSourceChip(
                labelRes = R.string.logs_source_core,
                selected = showCore,
                onClick = { showCore = true; showCrash = false; showAll = false }
            )
            LogSourceChip(
                labelRes = R.string.logs_source_crash,
                selected = showCrash,
                onClick = { showCore = false; showCrash = true; showAll = false }
            )
            LogSourceChip(
                labelRes = R.string.logs_source_all,
                selected = showAll,
                onClick = { showCore = false; showCrash = false; showAll = true }
            )
        }
        Spacer(Modifier.height(12.dp))
        OutlinedTextField(
            value = filter,
            onValueChange = { filter = it },
            placeholder = {
                Text(
                    text = stringResource(R.string.servers_search_hint),
                    fontSize = 14.sp,
                    color = LiteColors.textMuted,
                    fontFamily = Vazirmatn
                )
            },
            singleLine = true,
            textStyle = TextStyle(fontFamily = Vazirmatn, fontSize = 14.sp, color = LiteColors.text),
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = LiteColors.hairlineStrong,
                unfocusedBorderColor = LiteColors.hairline,
                cursorColor = LiteColors.accent,
                focusedContainerColor = Color.Transparent,
                unfocusedContainerColor = Color.Transparent
            ),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(12.dp))
        if (shown.isEmpty()) {
            Text(
                // 1.0.20 (audit UI): say which empty it is — a filter
                // that matched nothing is not an empty log.
                // 1.0.33: the crash tab has its own empty text — no
                // crash file is the normal case, not an empty log.
                text = stringResource(
                    when {
                        filter.trim().isNotEmpty() && sourceLines.isNotEmpty() -> R.string.logs_empty_filter
                        showCrash -> R.string.logs_crash_empty
                        else -> R.string.logs_empty
                    }
                ),
                fontSize = 14.sp,
                color = LiteColors.textSecondary,
                fontFamily = Vazirmatn,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(top = 48.dp)
            )
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxSize()
                    .background(LiteColors.surface, RoundedCornerShape(20.dp))
                    .border(1.dp, LiteColors.hairline, RoundedCornerShape(20.dp))
                    .padding(12.dp)
            ) {
                items(shown) { line ->
                    Text(
                        text = line,
                        fontSize = 11.5.sp,
                        color = LiteColors.textSecondary,
                        fontFamily = Vazirmatn,
                        style = TextStyle(textDirection = TextDirection.Ltr),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 2.dp)
                    )
                }
                item { Spacer(Modifier.height(24.dp)) }
            }
        }
    }

    // 1.0.20 (audit): clearing had no confirmation — one stray tap
    // wiped the log.
    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            title = {
                Text(
                    text = stringResource(R.string.logs_clear_title),
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    color = LiteColors.text,
                    fontFamily = Vazirmatn
                )
            },
            text = {
                Text(
                    text = stringResource(R.string.logs_clear_body),
                    fontSize = 14.sp,
                    color = LiteColors.textSecondary,
                    fontFamily = Vazirmatn
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        // 1.0.34: All clears both underlying logs it
                        // shows — the app log and the crash files.
                        when {
                            showAll -> { vm.clearLogs(); vm.clearCrashLogs() }
                            showCrash -> vm.clearCrashLogs()
                            showCore -> vm.clearCoreLog()
                            else -> vm.clearLogs()
                        }
                        showClearConfirm = false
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
                TextButton(onClick = { showClearConfirm = false }) {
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

/** A pill for the log-source switch (3.2.0). */
@Composable
private fun LogSourceChip(labelRes: Int, selected: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .defaultMinSize(minHeight = 40.dp)
            .background(
                if (selected) LiteColors.accent else Color.Transparent,
                CircleShape
            )
            .border(1.5.dp, if (selected) LiteColors.accent else LiteColors.hairlineStrong, CircleShape)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = stringResource(labelRes),
            fontSize = 13.sp,
            fontWeight = FontWeight.Bold,
            color = if (selected) LiteColors.onAccent else LiteColors.text,
            fontFamily = Vazirmatn
        )
    }
}
