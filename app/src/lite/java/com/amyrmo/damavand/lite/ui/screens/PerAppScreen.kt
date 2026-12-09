package com.amyrmo.damavand.lite.ui.screens

import android.graphics.drawable.Drawable
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import com.amyrmo.damavand.lite.R
import com.amyrmo.damavand.lite.ui.LiteViewModel
import com.amyrmo.damavand.lite.ui.theme.LiteColors
import com.amyrmo.damavand.lite.ui.theme.LiteFormat
import com.amyrmo.damavand.lite.ui.theme.Vazirmatn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Per-app proxy (3.1.0, PattNG): choose which apps bypass the VPN
 * or are the only ones that use it. Applies from the next connection.
 */
@Composable
fun PerAppScreen(vm: LiteViewModel, onBack: () -> Unit) {
    val mode by vm.perAppMode.collectAsState(initial = "bypass")
    val selected by vm.perAppPackages.collectAsState()
    var query by rememberSaveable { mutableStateOf("") }
    // 1.0.20 (audit UI, rotation): the app list is a list of
    // Triples, which rememberSaveable cannot store — keep the
    // saveable encoding (label, package, isSystem joined with a
    // unit separator) and derive the list, so rotation no longer
    // drops the list and re-loads it with a spinner flash.
    var appsEncoded by rememberSaveable { mutableStateOf<List<String>?>(null) }
    val apps: List<Triple<String, String, Boolean>>? = appsEncoded?.map { line ->
        val parts = line.split("\u001f")
        Triple(
            parts.getOrElse(0) { "" },
            parts.getOrElse(1) { "" },
            parts.getOrElse(2) { "false" } == "true"
        )
    }
    fun encodeApps(list: List<Triple<String, String, Boolean>>): List<String> =
        list.map { (label, pkg, isSystem) -> "$label\u001f$pkg\u001f$isSystem" }
    // 1.0.5 (ZedSecure): system apps are hidden by default.
    var showSystem by rememberSaveable { mutableStateOf(false) }
    // 1.0.6 (ZedSecure): per-app icons, loaded lazily per row and
    // cached — getApplicationIcon is a binder call, so it runs on
    // IO and only once per package.
    val iconCache = remember { mutableStateMapOf<String, Drawable?>() }
    // 1.0.20 (audit): the list loaded once and never refreshed — an
    // app installed/uninstalled while the screen was open (or since
    // the last visit) never appeared/disappeared. Reload on resume.
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                // 1.0.20 (audit): the reload used to launch from a
                // bare CoroutineScope(Dispatchers.IO) — unstructured,
                // uncancelled when the screen left composition. A
                // remembered composition scope is cancelled with it.
                scope.launch(Dispatchers.IO) {
                    appsEncoded = encodeApps(vm.installedApps())
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(Unit) {
        // 1.0.20 (audit UI, rotation): only load when nothing is
        // saved yet — a rotation restores appsEncoded, so re-loading
        // here only flashed the spinner.
        if (appsEncoded == null) {
            appsEncoded = encodeApps(withContext(Dispatchers.IO) { vm.installedApps() })
        }
    }

    // 1.0.20 (audit UI): the selected-first sort used the LIVE
    // selection, so toggling a switch re-sorted the list and the
    // just-toggled row jumped under the user's finger. Anchor the
    // sort to the selection as of when the list was (re)loaded —
    // toggling no longer moves rows; a reload re-anchors.
    val sortSelected = remember(apps) { selected }
    val filtered = remember(apps, query, sortSelected, showSystem) {
        val q = query.trim()
        val list = apps.orEmpty()
            .filter { (_, _, isSystem) -> showSystem || !isSystem }
            .filter { (label, pkg, _) ->
                q.isEmpty() || label.contains(q, ignoreCase = true) || pkg.contains(q, ignoreCase = true)
            }
        // Selected apps first, then by label (ZedSecure).
        list.sortedWith(
            compareByDescending<Triple<String, String, Boolean>> { it.second in sortSelected }
                .thenBy { it.first.lowercase() }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp)
    ) {
        Spacer(Modifier.height(24.dp))
        SubScreenHeader(titleRes = R.string.perapp_title, onBack = onBack)
        Spacer(Modifier.height(16.dp))
        // 1.0.5 (ZedSecure): an Off mode exists — the old two cards
        // left no way to turn per-app proxy off at all.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 64.dp)
                .background(LiteColors.surface, RoundedCornerShape(20.dp))
                .border(
                    1.dp,
                    if (mode == "off") LiteColors.hairlineStrong else LiteColors.hairline,
                    RoundedCornerShape(20.dp)
                )
                .clickable { vm.setPerAppMode("off") }
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            ModeRadio(selected = mode == "off")
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.perapp_mode_off),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = LiteColors.text,
                    fontFamily = Vazirmatn
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = stringResource(R.string.perapp_mode_off_desc),
                    fontSize = 12.sp,
                    color = LiteColors.textSecondary,
                    fontFamily = Vazirmatn
                )
            }
        }
        Spacer(Modifier.height(12.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 64.dp)
                .background(LiteColors.surface, RoundedCornerShape(20.dp))
                .border(
                    1.dp,
                    if (mode == "bypass") LiteColors.hairlineStrong else LiteColors.hairline,
                    RoundedCornerShape(20.dp)
                )
                .clickable { vm.setPerAppMode("bypass") }
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            ModeRadio(selected = mode == "bypass")
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.perapp_mode_bypass),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = LiteColors.text,
                    fontFamily = Vazirmatn
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = stringResource(R.string.perapp_mode_bypass_desc),
                    fontSize = 12.sp,
                    color = LiteColors.textSecondary,
                    fontFamily = Vazirmatn
                )
            }
        }
        Spacer(Modifier.height(12.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 64.dp)
                .background(LiteColors.surface, RoundedCornerShape(20.dp))
                .border(
                    1.dp,
                    if (mode == "allow_only") LiteColors.hairlineStrong else LiteColors.hairline,
                    RoundedCornerShape(20.dp)
                )
                .clickable { vm.setPerAppMode("allow_only") }
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            ModeRadio(selected = mode == "allow_only")
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.perapp_mode_allow),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = LiteColors.text,
                    fontFamily = Vazirmatn
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = stringResource(R.string.perapp_mode_allow_desc),
                    fontSize = 12.sp,
                    color = LiteColors.textSecondary,
                    fontFamily = Vazirmatn
                )
            }
        }
        Spacer(Modifier.height(16.dp))
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            placeholder = {
                Text(
                    text = stringResource(R.string.perapp_search_hint),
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
        Spacer(Modifier.height(8.dp))
        Text(
            text = stringResource(R.string.perapp_applies_next),
            fontSize = 12.sp,
            color = LiteColors.textMuted,
            fontFamily = Vazirmatn
        )
        Spacer(Modifier.height(12.dp))
        // 1.0.5 (ZedSecure): selected count, bulk actions and the
        // show-system toggle.
        Row(verticalAlignment = Alignment.CenterVertically) {
            // 1.0.20 (audit): the count used to include packages that
            // are no longer installed — they cannot be unchecked from
            // this screen, so count only what is installed here.
            val installedPkgs = apps.orEmpty().map { it.second }.toSet()
            Text(
                text = stringResource(
                    R.string.perapp_selected_count,
                    LiteFormat.toPersian(selected.count { it in installedPkgs }.toString())
                ),
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = LiteColors.text,
                fontFamily = Vazirmatn,
                modifier = Modifier.weight(1f)
            )
            BulkAction(textRes = R.string.perapp_select_all) {
                vm.setPerAppPackages(selected + filtered.map { it.second }.toSet())
            }
            Spacer(Modifier.width(12.dp))
            // 1.0.20 (audit): "select none" used to clear EVERYTHING
            // while "select all" only touched the visible (filtered)
            // list — the two actions now share the visible scope.
            BulkAction(textRes = R.string.perapp_select_none) {
                val visible = filtered.map { it.second }.toSet()
                vm.setPerAppPackages(selected - visible)
            }
            Spacer(Modifier.width(12.dp))
            BulkAction(textRes = R.string.perapp_invert) {
                val visible = filtered.map { it.second }.toSet()
                vm.setPerAppPackages((selected - visible) + (visible - selected))
            }
        }
        // 1.0.20 (audit UI): the bulk actions above touch only the
        // visible (filtered) apps — say so whenever the visible list
        // is a subset, so "Select all" is never mistaken for "select
        // everything". Audit-1027: a search was the only trigger
        // before; hidden system apps were silently skipped too.
        if (filtered.size < (apps?.size ?: 0)) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = stringResource(R.string.perapp_bulk_filtered),
                fontSize = 12.sp,
                color = LiteColors.textMuted,
                fontFamily = Vazirmatn
            )
        }
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = stringResource(R.string.perapp_show_system),
                fontSize = 13.sp,
                color = LiteColors.textSecondary,
                fontFamily = Vazirmatn,
                modifier = Modifier.weight(1f)
            )
            Switch(
                checked = showSystem,
                onCheckedChange = { showSystem = it },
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
        Spacer(Modifier.height(12.dp))
        when {
            apps == null -> {
                Box(
                    modifier = Modifier.fillMaxWidth().padding(top = 32.dp),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(24.dp),
                        strokeWidth = 2.dp,
                        color = LiteColors.accent
                    )
                }
            }
            filtered.isEmpty() -> {
                Text(
                    text = stringResource(R.string.perapp_empty),
                    fontSize = 14.sp,
                    color = LiteColors.textSecondary,
                    fontFamily = Vazirmatn,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(top = 32.dp)
                )
            }
            else -> {
                LazyColumn(modifier = Modifier.fillMaxSize()) {
                    items(filtered, key = { it.second }) { (label, pkg, _) ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .defaultMinSize(minHeight = 56.dp)
                                .background(LiteColors.surface, RoundedCornerShape(20.dp))
                                .border(1.dp, LiteColors.hairline, RoundedCornerShape(20.dp))
                                .padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            // 1.0.6 (ZedSecure): the app's icon, or
                            // its initial letter while it loads.
                            AppIcon(pkg = pkg, label = label, cache = iconCache)
                            Spacer(Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = label,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = LiteColors.text,
                                    fontFamily = Vazirmatn,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = pkg,
                                    fontSize = 11.sp,
                                    color = LiteColors.textMuted,
                                    fontFamily = Vazirmatn,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Spacer(Modifier.width(12.dp))
                            Switch(
                                checked = pkg in selected,
                                onCheckedChange = { vm.togglePerAppPackage(pkg) },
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
                        Spacer(Modifier.height(12.dp))
                    }
                    item { Spacer(Modifier.height(24.dp)) }
                }
            }
        }
    }
}

@Composable
private fun ModeRadio(selected: Boolean) {
    Box(
        modifier = Modifier
            .size(20.dp)
            .border(1.5.dp, LiteColors.hairlineStrong, CircleShape),
        contentAlignment = Alignment.Center
    ) {
        if (selected) {
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .background(LiteColors.accent, CircleShape)
            )
        }
    }
}

/** A small accent text button for the bulk actions (1.0.5). */
@Composable
private fun BulkAction(textRes: Int, onClick: () -> Unit) {
    Text(
        text = stringResource(textRes),
        fontSize = 13.sp,
        fontWeight = FontWeight.SemiBold,
        color = LiteColors.accent,
        fontFamily = Vazirmatn,
        modifier = Modifier.clickable(onClick = onClick)
    )
}

/**
 * One app's icon (1.0.6, ZedSecure): the launcher icon loaded
 * lazily on IO and cached per package, with the app's initial
 * letter as the fallback while it loads or when it cannot be read.
 */
@Composable
private fun AppIcon(
    pkg: String,
    label: String,
    cache: MutableMap<String, Drawable?>
) {
    val context = LocalContext.current
    var icon by remember(pkg) { mutableStateOf(cache[pkg]) }
    LaunchedEffect(pkg) {
        if (icon == null && !cache.containsKey(pkg)) {
            val drawable = withContext(Dispatchers.IO) {
                runCatching { context.packageManager.getApplicationIcon(pkg) }.getOrNull()
            }
            cache[pkg] = drawable
            icon = drawable
        }
    }
    Box(
        modifier = Modifier
            .size(40.dp)
            .background(LiteColors.surface2, RoundedCornerShape(12.dp)),
        contentAlignment = Alignment.Center
    ) {
        val drawable = icon
        if (drawable != null) {
            Image(
                bitmap = remember(drawable) { drawable.toBitmap(96, 96).asImageBitmap() },
                contentDescription = null,
                modifier = Modifier.size(32.dp)
            )
        } else {
            Text(
                text = label.firstOrNull()?.uppercase().orEmpty(),
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                color = LiteColors.accent,
                fontFamily = Vazirmatn
            )
        }
    }
}
