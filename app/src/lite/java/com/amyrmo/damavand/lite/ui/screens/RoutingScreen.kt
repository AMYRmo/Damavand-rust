package com.amyrmo.damavand.lite.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.ui.draw.clip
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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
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
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.amyrmo.damavand.lite.AppNotificationManager
import com.amyrmo.damavand.lite.GeoDownloader
import com.amyrmo.damavand.lite.R
import com.amyrmo.damavand.lite.RoutingRule
import com.amyrmo.damavand.lite.RulesetImporter
import com.amyrmo.damavand.lite.isValidRoutingPattern
import com.amyrmo.damavand.lite.ui.LiteViewModel
import com.amyrmo.damavand.lite.ui.components.ChevronDownIcon
import com.amyrmo.damavand.lite.ui.components.CopyLineIcon
import com.amyrmo.damavand.lite.ui.components.DownloadLineIcon
import com.amyrmo.damavand.lite.ui.components.DragHandleVector
import com.amyrmo.damavand.lite.ui.components.LockLineIcon
import com.amyrmo.damavand.lite.ui.components.LockOpenLineIcon
import com.amyrmo.damavand.lite.ui.components.PlusLineIcon
import com.amyrmo.damavand.lite.ui.components.TrashLineIcon
import com.amyrmo.damavand.lite.ui.theme.LiteColors
import com.amyrmo.damavand.lite.ui.theme.LiteFormat
import com.amyrmo.damavand.lite.ui.theme.Vazirmatn
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import sh.calvin.reorderable.ReorderableCollectionItemScope
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState

/**
 * Routing (3.1.0, PattNG): the mode (all through the tunnel /
 * bypass LAN / custom rules) plus the custom rule list. Rules apply
 * from the next connection.
 */
@Composable
fun RoutingScreen(vm: LiteViewModel, onBack: () -> Unit) {
    val context = LocalContext.current
    val mode by vm.routingMode.collectAsState(initial = "bypass_lan")
    val rules by vm.routingRules.collectAsState()
    // 1.0.5 (ZedSecure): ads toggle, domain strategy and the geo
    // banner live on this screen now.
    val blockAds by vm.blockAds.collectAsState(initial = true)
    val domainStrategy by vm.domainStrategy.collectAsState(initial = "IPIfNonMatch")
    val geoState by vm.geoState.collectAsState()
    var showAddRule by rememberSaveable { mutableStateOf(false) }
    var showRulesetImport by rememberSaveable { mutableStateOf(false) }
    // 1.0.7 (U-12): every opening of the add-rule dialog gets a
    // fresh session key — rememberSaveable inside it would otherwise
    // restore the previous rule's fields.
    var addRuleSession by remember { mutableIntStateOf(0) }
    var ruleToDeleteId by rememberSaveable { mutableStateOf<String?>(null) }
    // 1.0.6 (rule editor): the rule being edited, and the drag
    // reorder state — `order` mirrors the rule list locally while
    // a row is being dragged; the store move lands on drag stop.
    // 1.0.20 (audit): ids, not objects — the objects were remember()
    // state and the dialog vanished on rotation.
    var ruleToEditId by rememberSaveable { mutableStateOf<String?>(null) }
    val ruleToDelete = ruleToDeleteId?.let { id -> rules.firstOrNull { it.id == id } }
    val ruleToEdit = ruleToEditId?.let { id -> rules.firstOrNull { it.id == id } }
    val listState = rememberLazyListState()
    var order by remember { mutableStateOf(rules) }
    // 1.0.20 (audit): same mid-drag snap-back as SubscriptionsScreen
    // — resync only when the SET of ids changes, not on every emit.
    // Audit-1027 (#268): when the id set matches, refresh the objects
    // in place — a toggle/edit/lock keeps the same ids but must not
    // render stale rows until a row is added/deleted.
    LaunchedEffect(rules) {
        if (rules.map { it.id }.toSet() != order.map { it.id }.toSet()) {
            order = rules
        } else {
            order = order.mapNotNull { local -> rules.firstOrNull { it.id == local.id } }
        }
    }
    val reorderState = rememberReorderableLazyListState(listState) { from, to ->
        val f = order.indexOfFirst { it.id == from.key }
        val t = order.indexOfFirst { it.id == to.key }
        if (f >= 0 && t >= 0) order = order.toMutableList().apply { add(t, removeAt(f)) }
    }
    // 1.0.6 (clipboard import/export): rules as JSON, same shape as
    // the stored RoutingRule list.
    val clipboardJson = remember { Json { ignoreUnknownKeys = true } }
    val lockedToast = stringResource(R.string.routing_rule_locked_toast)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 20.dp)
    ) {
        Spacer(Modifier.height(24.dp))
        SubScreenHeader(titleRes = R.string.routing_title, onBack = onBack)
        Spacer(Modifier.height(16.dp))
        LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
            item {
                ModeRow(
                    titleRes = R.string.routing_mode_global,
                    descRes = R.string.routing_mode_global_desc,
                    selected = mode == "global",
                    onClick = { vm.setRoutingMode("global") }
                )
                Spacer(Modifier.height(12.dp))
                ModeRow(
                    titleRes = R.string.routing_mode_bypass_lan,
                    descRes = R.string.routing_mode_bypass_lan_desc,
                    selected = mode == "bypass_lan",
                    onClick = { vm.setRoutingMode("bypass_lan") }
                )
                Spacer(Modifier.height(12.dp))
                ModeRow(
                    titleRes = R.string.routing_mode_bypass_ir,
                    descRes = R.string.routing_mode_bypass_ir_desc,
                    selected = mode == "bypass_ir",
                    onClick = { vm.setRoutingMode("bypass_ir") }
                )
                Spacer(Modifier.height(12.dp))
                ModeRow(
                    titleRes = R.string.routing_mode_bypass_lan_ir,
                    descRes = R.string.routing_mode_bypass_lan_ir_desc,
                    selected = mode == "bypass_lan_ir",
                    onClick = { vm.setRoutingMode("bypass_lan_ir") }
                )
                Spacer(Modifier.height(12.dp))
                // 1.0.5 (ZedSecure): ads blocking is an opt-in toggle.
                SwitchCardRow(
                    titleRes = R.string.routing_block_ads_title,
                    descRes = R.string.routing_block_ads_desc,
                    checked = blockAds,
                    onChange = { vm.setBlockAds(it) }
                )
                Spacer(Modifier.height(12.dp))
                DomainStrategyRow(
                    current = domainStrategy,
                    onSelect = { vm.setDomainStrategy(it) }
                )
                Spacer(Modifier.height(24.dp))
            }
            // 1.0.5 (ZedSecure): custom rules apply in every mode, so
            // the rules section is always visible, not only in the
            // old "custom" mode.
            run {
                item {
                    // 1.0.5 (ZedSecure GeoFilesBanner): the Iran/ads
                    // rules need the geo files — offer the download
                    // right here instead of making the user hunt for
                    // the Core group.
                    if (geoState !is GeoDownloader.State.Ready) {
                        GeoBanner(
                            state = geoState,
                            onDownload = { vm.downloadGeo() }
                        )
                        Spacer(Modifier.height(12.dp))
                    }
                    val addRuleLabel = stringResource(R.string.routing_add_rule)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = stringResource(R.string.routing_rules_title),
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            color = LiteColors.text,
                            fontFamily = Vazirmatn,
                            modifier = Modifier.weight(1f)
                        )
                        Box(
                            modifier = Modifier
                                .size(40.dp)
                                .background(LiteColors.accent, CircleShape)
                                .clickable(role = Role.Button, onClick = { addRuleSession++; showAddRule = true })
                                .semantics { contentDescription = addRuleLabel },
                            contentAlignment = Alignment.Center
                        ) {
                            PlusLineIcon(size = 18.dp, color = LiteColors.onAccent)
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    // Preset rulesets (3.2.0, PattNG): one tap imports
                    // the bypass-Iran, bypass-Russia, bypass-LAN or
                    // block-ads rules.
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PresetChip(
                            labelRes = R.string.routing_preset_bypass_ir,
                            onClick = { vm.importRoutingPreset("bypass_ir") }
                        )
                        PresetChip(
                            labelRes = R.string.routing_preset_bypass_ru,
                            onClick = { vm.importRoutingPreset("bypass_ru") }
                        )
                        PresetChip(
                            labelRes = R.string.routing_preset_bypass_lan,
                            onClick = { vm.importRoutingPreset("bypass_lan") }
                        )
                        PresetChip(
                            labelRes = R.string.routing_preset_block_ads,
                            onClick = { vm.importRoutingPreset("block_ads") }
                        )
                    }
                    Spacer(Modifier.height(12.dp))
                    // 1.0.6 (PattNG P76, ruleset import): one tap
                    // imports a ruleset JSON from a URL and converts
                    // it to ordinary rules (see RulesetImporter).
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .border(1.dp, LiteColors.hairline, RoundedCornerShape(12.dp))
                            .clickable { showRulesetImport = true }
                            .padding(vertical = 12.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = stringResource(R.string.routing_ruleset_import),
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = LiteColors.accent,
                            fontFamily = Vazirmatn
                        )
                    }
                    Spacer(Modifier.height(12.dp))
                    // 1.0.6 (rule editor, ZedSecure clipboard): copy
                    // all custom rules as JSON, or paste rules back.
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        val copiedFmt = stringResource(R.string.routing_rules_copied)
                        val pastedFmt = stringResource(R.string.routing_rules_pasted)
                        val pastedNoneMsg = stringResource(R.string.routing_rules_pasted_none)
                        val pasteFailedMsg = stringResource(R.string.routing_rules_paste_failed)
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        ClipboardButton(
                            icon = { CopyLineIcon(size = 16.dp, color = LiteColors.accent) },
                            labelRes = R.string.routing_rules_copy,
                            onClick = {
                                val text = clipboardJson.encodeToString(rules)
                                clipboard?.setPrimaryClip(ClipData.newPlainText("rules", text))
                                AppNotificationManager.show(
                                    String.format(copiedFmt, LiteFormat.toPersian(rules.size.toString()))
                                )
                            }
                        )
                        ClipboardButton(
                            icon = { DownloadLineIcon(size = 16.dp, color = LiteColors.accent) },
                            labelRes = R.string.routing_rules_paste,
                            onClick = {
                                // 1.0.20 (audit): getItemAt(0) on an
                                // empty clipboard crashed — check the
                                // item count first.
                                val clip = clipboard?.primaryClip
                                val text = if (clip != null && clip.itemCount > 0) {
                                    clip.getItemAt(0)?.text?.toString().orEmpty()
                                } else ""
                                val parsed: List<RoutingRule>? = try {
                                    clipboardJson.decodeFromString<List<RoutingRule>>(text.trim())
                                } catch (_: Exception) {
                                    null
                                } ?: RulesetImporter.parse(text)?.let {
                                    RulesetImporter.toRules(it, emptySet()).first
                                }
                                if (parsed.isNullOrEmpty()) {
                                    AppNotificationManager.show(pasteFailedMsg)
                                } else {
                                    // 1.0.20 (audit): the toast used to
                                    // claim every pasted rule landed —
                                    // duplicates are dropped by the
                                    // store, so report the real count.
                                    vm.importRules(parsed) { added ->
                                        AppNotificationManager.show(
                                            if (added > 0) String.format(pastedFmt, LiteFormat.toPersian(added.toString()))
                                            else pastedNoneMsg
                                        )
                                    }
                                }
                            }
                        )
                    }
                    Spacer(Modifier.height(12.dp))
                    // Built-in rules (3.2.0): the config always applies
                    // these — shown locked, they cannot be edited here.
                    // 1.0.5: only the ones the current mode + toggles
                    // actually apply are shown.
                    Text(
                        text = stringResource(R.string.routing_builtin_title),
                        fontSize = 12.sp,
                        color = LiteColors.textMuted,
                        fontFamily = Vazirmatn
                    )
                    Spacer(Modifier.height(8.dp))
                    // 1.0.20 (audit UI): "custom" is a dead mode —
                    // no ModeRow ever sets it (the four modes are
                    // global, bypass_lan, bypass_ir, bypass_lan_ir),
                    // so listing it here only showed the row for a
                    // legacy stored value with no radio selected.
                    if (mode in setOf("bypass_lan", "bypass_lan_ir")) {
                        BuiltinRuleRow(
                            label = stringResource(R.string.routing_builtin_private),
                            action = stringResource(R.string.routing_action_direct)
                        )
                        Spacer(Modifier.height(8.dp))
                    }
                    if (mode in setOf("bypass_ir", "bypass_lan_ir")) {
                        BuiltinRuleRow(
                            label = stringResource(R.string.routing_builtin_iran),
                            action = stringResource(R.string.routing_action_direct)
                        )
                        Spacer(Modifier.height(8.dp))
                    }
                    BuiltinRuleRow(
                        label = stringResource(R.string.routing_builtin_torrent),
                        action = stringResource(R.string.routing_action_block)
                    )
                    Spacer(Modifier.height(8.dp))
                    if (blockAds) {
                        BuiltinRuleRow(
                            label = stringResource(R.string.routing_builtin_ads),
                            action = stringResource(R.string.routing_action_block)
                        )
                        Spacer(Modifier.height(8.dp))
                    }
                    Spacer(Modifier.height(8.dp))
                    if (rules.isEmpty()) {
                        Text(
                            text = stringResource(R.string.routing_empty),
                            fontSize = 13.sp,
                            color = LiteColors.textMuted,
                            fontFamily = Vazirmatn
                        )
                        Spacer(Modifier.height(12.dp))
                    }
                }
                items(order, key = { it.id }) { rule ->
                    ReorderableItem(reorderState, key = rule.id) { dragging ->
                        RoutingRuleRow(
                            rule = rule,
                            dragging = dragging,
                            onToggle = { vm.toggleRoutingRule(rule) },
                            onEdit = {
                                if (rule.locked) {
                                    AppNotificationManager.show(lockedToast)
                                } else {
                                    ruleToEditId = rule.id
                                }
                            },
                            onToggleLock = { vm.setRoutingRuleLocked(rule, !rule.locked) },
                            onDelete = { ruleToDeleteId = rule.id },
                            onDragStopped = {
                                // 1.0.20 (audit UI): moveRule inserts
                                // BEFORE its target (to - 1 when moving
                                // down), so the target is the rule that
                                // follows the dragged row in the NEW
                                // order — the old code passed the rule
                                // occupying the dragged row's new slot
                                // in the OLD list, persisting one
                                // position too high on downward drags.
                                val newPos = order.indexOfFirst { it.id == rule.id }
                                val target = order.getOrNull(newPos + 1)
                                if (target != null && target.id != rule.id) {
                                    vm.moveRoutingRule(rule.id, target.id)
                                } else if (target == null) {
                                    // Audit (UI #65): dragged onto the
                                    // last slot — there is no following
                                    // rule to insert before, so move
                                    // it to the end (no-op if already
                                    // last).
                                    vm.moveRoutingRuleToEnd(rule.id)
                                }
                            }
                        )
                    }
                    Spacer(Modifier.height(12.dp))
                }
            }
            item { Spacer(Modifier.height(24.dp)) }
        }
    }

    if (showAddRule) {
        // 1.0.7 (U-12): the session key makes each opening start
        // from empty fields, not from the previous rule.
        key(addRuleSession) {
            RuleDialog(
                rule = null,
                existingPatterns = rules.map { it.pattern }.toSet(),
                onDismiss = { showAddRule = false },
                onSave = { name, pattern, action, _, networkType ->
                    vm.addRoutingRule(name, pattern, action, networkType)
                    showAddRule = false
                }
            )
        }
    }
    // 1.0.6 (rule editor): tapping a row opens the same dialog
    // prefilled with that rule.
    val editing = ruleToEdit
    if (editing != null) {
        key(editing.id) {
            RuleDialog(
                rule = editing,
                existingPatterns = rules.filter { it.id != editing.id }.map { it.pattern }.toSet(),
                onDismiss = { ruleToEditId = null },
                onSave = { name, pattern, action, locked, networkType ->
                    vm.updateRoutingRule(
                        editing.copy(
                            name = name.trim().ifEmpty { pattern.trim() },
                            pattern = pattern.trim(),
                            action = action,
                            locked = locked,
                            networkType = networkType
                        )
                    )
                    ruleToEditId = null
                }
            )
        }
    }
    if (showRulesetImport) {
        // Format strings are resolved here (in composition) and
        // captured — the import callback runs later, outside
        // composition, so stringResource cannot be called there.
        val importedFmt = stringResource(R.string.routing_ruleset_imported)
        val importedTargetsFmt = stringResource(R.string.routing_ruleset_imported_targets)
        val importedUnknownFmt = stringResource(R.string.routing_ruleset_imported_unknown)
        val importedDroppedFmt = stringResource(R.string.routing_ruleset_imported_dropped)
        val failedMsg = stringResource(R.string.routing_ruleset_failed)
        val emptyMsg = stringResource(R.string.routing_ruleset_empty)
        RulesetImportDialog(
            onDismiss = { showRulesetImport = false },
            onImport = { url ->
                vm.importRulesetFromUrl(url) { result ->
                    val msg = when (result) {
                        is RulesetImporter.ImportResult.Imported -> {
                            val base = if (result.profileTargets > 0) {
                                String.format(importedTargetsFmt, result.added, result.profileTargets)
                            } else {
                                String.format(importedFmt, result.added)
                            }
                            var text = base
                            // 1.0.20: tell the user when rules lost an
                            // unknown target (remapped to proxy).
                            if (result.unknownTargets > 0) {
                                text += " — " + String.format(importedUnknownFmt, result.unknownTargets)
                            }
                            // Wave B (item 4): and when entries could
                            // not become rules at all.
                            if (result.dropped > 0) {
                                text += " — " + String.format(importedDroppedFmt, result.dropped)
                            }
                            text
                        }
                        RulesetImporter.ImportResult.Failed -> failedMsg
                        RulesetImporter.ImportResult.Empty -> emptyMsg
                    }
                    AppNotificationManager.show(msg)
                }
                showRulesetImport = false
            }
        )
    }
    val deleting = ruleToDelete
    if (deleting != null) {
        AlertDialog(
            onDismissRequest = { ruleToDeleteId = null },
            title = {
                Text(
                    text = stringResource(R.string.routing_delete_title),
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    color = LiteColors.text,
                    fontFamily = Vazirmatn
                )
            },
            text = {
                Text(
                    text = stringResource(R.string.routing_delete_body, deleting.name),
                    fontSize = 14.sp,
                    color = LiteColors.textSecondary,
                    fontFamily = Vazirmatn
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        vm.deleteRoutingRule(deleting.id)
                        ruleToDeleteId = null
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
                TextButton(onClick = { ruleToDeleteId = null }) {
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
private fun ModeRow(
    titleRes: Int,
    descRes: Int,
    selected: Boolean,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 64.dp)
            .background(LiteColors.surface, RoundedCornerShape(20.dp))
            .border(
                1.dp,
                if (selected) LiteColors.hairlineStrong else LiteColors.hairline,
                RoundedCornerShape(20.dp)
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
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
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(titleRes),
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                color = LiteColors.text,
                fontFamily = Vazirmatn
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = stringResource(descRes),
                fontSize = 12.sp,
                color = LiteColors.textSecondary,
                fontFamily = Vazirmatn
            )
        }
    }
}

@Composable
private fun PresetChip(labelRes: Int, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .defaultMinSize(minHeight = 40.dp)
            .background(Color.Transparent, CircleShape)
            .border(1.5.dp, LiteColors.hairlineStrong, CircleShape)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = stringResource(labelRes),
            fontSize = 13.sp,
            fontWeight = FontWeight.Bold,
            color = LiteColors.text,
            fontFamily = Vazirmatn
        )
    }
}

/** A built-in rule row, locked (3.2.0): shown, never editable. */
@Composable
private fun BuiltinRuleRow(label: String, action: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(LiteColors.surface, RoundedCornerShape(16.dp))
            .border(1.dp, LiteColors.hairline, RoundedCornerShape(16.dp))
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            fontSize = 13.sp,
            color = LiteColors.textSecondary,
            fontFamily = Vazirmatn,
            modifier = Modifier.weight(1f)
        )
        Text(
            text = action,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            color = LiteColors.textMuted,
            fontFamily = Vazirmatn
        )
    }
}

@Composable
private fun ReorderableCollectionItemScope.RoutingRuleRow(
    rule: RoutingRule,
    dragging: Boolean,
    onToggle: () -> Unit,
    onEdit: () -> Unit,
    onToggleLock: () -> Unit,
    onDelete: () -> Unit,
    onDragStopped: () -> Unit
) {
    val lockLabel = stringResource(R.string.routing_rule_lock)
    val unlockLabel = stringResource(R.string.routing_rule_unlock)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 64.dp)
            .background(if (dragging) LiteColors.surface2 else LiteColors.surface, RoundedCornerShape(20.dp))
            .border(1.dp, LiteColors.hairline, RoundedCornerShape(20.dp))
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Drag handle (1.0.6, ZedSecure ic_drag_handle): the row
        // moves while this is held; the store move lands on drag
        // stop (see the call site).
        Icon(
            imageVector = DragHandleVector,
            contentDescription = null,
            tint = LiteColors.textSecondary,
            modifier = Modifier
                .padding(end = 8.dp)
                .size(20.dp)
                .draggableHandle(onDragStopped = onDragStopped)
        )
        Column(
            modifier = Modifier
                .weight(1f)
                .clickable(onClick = onEdit)
        ) {
            Text(
                text = rule.name,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                color = LiteColors.text,
                fontFamily = Vazirmatn,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = rule.pattern,
                fontSize = 12.sp,
                color = LiteColors.textSecondary,
                fontFamily = Vazirmatn,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            // Wave B (item 4): a rule imported from a ruleset shows
            // what else it matches — port / network / protocol — and
            // a process note (stored on the rule, not enforced by
            // the core, which has no process condition).
            val extraDetails = buildList {
                rule.port?.let { add("port $it") }
                rule.network?.let { add(it) }
                rule.protocol?.takeIf { it.isNotEmpty() }?.let { add(it.joinToString(",")) }
                rule.process?.takeIf { it.isNotEmpty() }?.let { add("process: " + it.joinToString(", ")) }
            }
            if (extraDetails.isNotEmpty()) {
                Spacer(Modifier.height(2.dp))
                Text(
                    text = extraDetails.joinToString(" · "),
                    fontSize = 12.sp,
                    color = LiteColors.textMuted,
                    fontFamily = Vazirmatn,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(Modifier.height(4.dp))
            val actionRes = when (rule.action) {
                "direct" -> R.string.routing_action_direct
                "block" -> R.string.routing_action_block
                else -> R.string.routing_action_proxy
            }
            Text(
                text = stringResource(actionRes) +
                    // 1.0.6 (PattNG P76): a locked ruleset rule says so
                    // next to its action, and has no delete button.
                    if (rule.locked) " • " + stringResource(R.string.routing_rule_locked) else "" +
                    // Wave B item 5: a network-scoped rule says which
                    // network it applies on ("any" rules say nothing).
                    if (rule.networkType != "any") " • " + stringResource(
                        when (rule.networkType) {
                            "wifi" -> R.string.routing_network_wifi
                            "mobile" -> R.string.routing_network_mobile
                            "ethernet" -> R.string.routing_network_ethernet
                            else -> R.string.routing_network_any
                        }
                    ) else "",
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                color = when (rule.action) {
                    "block" -> LiteColors.error
                    "direct" -> LiteColors.textSecondary
                    else -> LiteColors.accent
                },
                fontFamily = Vazirmatn
            )
        }
        Spacer(Modifier.width(8.dp))
        // Lock toggle (1.0.6): a locked rule cannot be edited or
        // deleted until it is unlocked.
        Box(
            modifier = Modifier
                .size(36.dp)
                .background(Color.Transparent, CircleShape)
                .border(1.dp, LiteColors.hairline, CircleShape)
                .semantics {
                    contentDescription = if (rule.locked) unlockLabel else lockLabel
                }
                .clickable(onClick = onToggleLock),
            contentAlignment = Alignment.Center
        ) {
            if (rule.locked) {
                LockLineIcon(size = 16.dp, color = LiteColors.accent)
            } else {
                LockOpenLineIcon(size = 16.dp, color = LiteColors.textMuted)
            }
        }
        Spacer(Modifier.width(8.dp))
        Switch(
            checked = rule.enabled,
            onCheckedChange = { onToggle() },
            colors = SwitchDefaults.colors(
                checkedThumbColor = LiteColors.onAccent,
                checkedTrackColor = LiteColors.accent,
                checkedBorderColor = Color.Transparent,
                uncheckedThumbColor = LiteColors.text,
                uncheckedTrackColor = LiteColors.surface2,
                uncheckedBorderColor = LiteColors.hairlineStrong
            )
        )
        if (!rule.locked) {
            Spacer(Modifier.width(8.dp))
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .background(Color.Transparent, CircleShape)
                    .border(1.dp, LiteColors.hairline, CircleShape)
                    .clickable(onClick = onDelete),
                contentAlignment = Alignment.Center
            ) {
                TrashLineIcon(size = 16.dp, color = LiteColors.error)
            }
        }
    }
}

/**
 * Add / edit a routing rule (1.0.6, rule editor): `rule == null`
 * adds a fresh rule; otherwise the fields are prefilled and the
 * lock can be changed here too.
 */
@Composable
private fun RuleDialog(
    rule: RoutingRule?,
    existingPatterns: Set<String> = emptySet(),
    onDismiss: () -> Unit,
    onSave: (String, String, String, Boolean, String) -> Unit
) {
    var name by rememberSaveable { mutableStateOf(rule?.name ?: "") }
    var pattern by rememberSaveable { mutableStateOf(rule?.pattern ?: "") }
    var action by rememberSaveable { mutableStateOf(rule?.action ?: "proxy") }
    var locked by rememberSaveable { mutableStateOf(rule?.locked ?: false) }
    // Wave B item 5: the network this rule applies on — "any"
    // (every network) is the default, so an old rule keeps
    // applying everywhere until the user scopes it.
    var networkType by rememberSaveable { mutableStateOf(rule?.networkType ?: "any") }
    // 1.0.20 (audit): the dialog used to accept duplicates and
    // invalid patterns — both silently saved a rule that matches
    // nothing. Validate live and block the save.
    val patternErrorRes = when {
        pattern.isBlank() -> null
        !isValidRoutingPattern(pattern) -> R.string.routing_rule_invalid
        // 1.0.20 (audit UI): domains match case-insensitively, so
        // Example.com vs example.com slipped through as a duplicate.
        // Audit-1027: `regexp:` patterns keep their case (like the
        // store's dedupePattern) — case changes what the regex
        // matches, so only compare regexp pairs case-sensitively.
        existingPatterns.any {
            val a = it.trim()
            val b = pattern.trim()
            val keyA = if (a.startsWith("regexp:")) a else a.lowercase()
            val keyB = if (b.startsWith("regexp:")) b else b.lowercase()
            keyA == keyB
        } -> R.string.routing_rule_duplicate
        else -> null
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = stringResource(
                    if (rule == null) R.string.routing_add_rule else R.string.routing_edit_rule
                ),
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                color = LiteColors.text,
                fontFamily = Vazirmatn
            )
        },
        text = {
            Column {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    placeholder = {
                        Text(
                            text = stringResource(R.string.routing_rule_name),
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
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = pattern,
                    onValueChange = { pattern = it },
                    placeholder = {
                        Text(
                            text = stringResource(R.string.routing_rule_pattern),
                            fontSize = 13.sp,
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
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(6.dp))
                if (patternErrorRes != null) {
                    Text(
                        text = stringResource(patternErrorRes),
                        fontSize = 12.sp,
                        color = LiteColors.error,
                        fontFamily = Vazirmatn
                    )
                    Spacer(Modifier.height(6.dp))
                }
                Text(
                    text = stringResource(R.string.routing_rule_pattern_examples),
                    fontSize = 12.sp,
                    color = LiteColors.textMuted,
                    fontFamily = Vazirmatn
                )
                Spacer(Modifier.height(12.dp))
                for ((value, res) in listOf(
                    "proxy" to R.string.routing_action_proxy,
                    "direct" to R.string.routing_action_direct,
                    "block" to R.string.routing_action_block,
                )) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = 44.dp)
                            .clickable { action = value }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(20.dp)
                                .border(1.5.dp, LiteColors.hairlineStrong, CircleShape),
                            contentAlignment = Alignment.Center
                        ) {
                            if (action == value) {
                                Box(
                                    modifier = Modifier
                                        .size(10.dp)
                                        .background(LiteColors.accent, CircleShape)
                                )
                            }
                        }
                        Spacer(Modifier.width(12.dp))
                        Text(
                            text = stringResource(res),
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = LiteColors.text,
                            fontFamily = Vazirmatn
                        )
                    }
                }
                // Wave B item 5: the network this rule applies on.
                // A scoped rule only reaches the core config while
                // the device is on that network (the service rebuilds
                // the config when the type changes mid-session).
                Spacer(Modifier.height(12.dp))
                Text(
                    text = stringResource(R.string.routing_rule_network),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = LiteColors.text,
                    fontFamily = Vazirmatn
                )
                Spacer(Modifier.height(4.dp))
                for ((value, res) in listOf(
                    "any" to R.string.routing_network_any,
                    "wifi" to R.string.routing_network_wifi,
                    "mobile" to R.string.routing_network_mobile,
                    "ethernet" to R.string.routing_network_ethernet,
                )) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = 44.dp)
                            .clickable { networkType = value }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(20.dp)
                                .border(1.5.dp, LiteColors.hairlineStrong, CircleShape),
                            contentAlignment = Alignment.Center
                        ) {
                            if (networkType == value) {
                                Box(
                                    modifier = Modifier
                                        .size(10.dp)
                                        .background(LiteColors.accent, CircleShape)
                                )
                            }
                        }
                        Spacer(Modifier.width(12.dp))
                        Text(
                            text = stringResource(res),
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = LiteColors.text,
                            fontFamily = Vazirmatn
                        )
                    }
                }
            }
            // Lock (1.0.6): only when editing — a new rule starts
            // unlocked.
            if (rule != null) {
                Spacer(Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.routing_rule_lock),
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = LiteColors.text,
                        fontFamily = Vazirmatn,
                        modifier = Modifier.weight(1f)
                    )
                    Switch(
                        checked = locked,
                        onCheckedChange = { locked = it },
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
        },
        confirmButton = {
            TextButton(
                onClick = { onSave(name, pattern, action, locked, networkType) },
                enabled = pattern.isNotBlank() && patternErrorRes == null
            ) {
                Text(
                    text = stringResource(
                        if (rule == null) R.string.routing_add_rule else R.string.server_edit_save
                    ),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    color = LiteColors.text,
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

/**
 * Ruleset import from a URL (1.0.6, PattNG P76, 43c8b43e): one
 * text field, no file picker — the VM fetches the JSON array and
 * converts it to ordinary rules.
 */
@Composable
private fun RulesetImportDialog(
    onDismiss: () -> Unit,
    onImport: (String) -> Unit
) {
    var url by rememberSaveable { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = stringResource(R.string.routing_ruleset_import),
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                color = LiteColors.text,
                fontFamily = Vazirmatn
            )
        },
        text = {
            OutlinedTextField(
                value = url,
                onValueChange = { url = it },
                placeholder = {
                    Text(
                        text = stringResource(R.string.routing_ruleset_url_hint),
                        fontSize = 13.sp,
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
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            TextButton(
                onClick = { onImport(url) },
                enabled = url.isNotBlank()
            ) {
                Text(
                    text = stringResource(R.string.routing_ruleset_import),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    color = LiteColors.text,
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

/** A ModeRow-style card with a switch instead of a radio (1.0.5). */
@Composable
private fun SwitchCardRow(
    titleRes: Int,
    descRes: Int,
    checked: Boolean,
    onChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 64.dp)
            .background(LiteColors.surface, RoundedCornerShape(20.dp))
            .border(1.dp, LiteColors.hairline, RoundedCornerShape(20.dp))
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(titleRes),
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                color = LiteColors.text,
                fontFamily = Vazirmatn
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = stringResource(descRes),
                fontSize = 12.sp,
                color = LiteColors.textSecondary,
                fontFamily = Vazirmatn
            )
        }
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = checked,
            onCheckedChange = onChange,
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

/** Domain strategy (1.0.5): moved here from the Core group — it is
 * a routing setting. The menu anchors to the value (right side). */
@Composable
private fun DomainStrategyRow(
    current: String,
    onSelect: (String) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    val options = listOf("AsIs", "IPIfNonMatch", "IPOnDemand")
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 64.dp)
            .background(LiteColors.surface, RoundedCornerShape(20.dp))
            .border(1.dp, LiteColors.hairline, RoundedCornerShape(20.dp))
            .clickable { expanded = true }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(R.string.domain_strategy_title),
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                color = LiteColors.text,
                fontFamily = Vazirmatn
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = stringResource(R.string.domain_strategy_desc),
                fontSize = 12.sp,
                color = LiteColors.textSecondary,
                fontFamily = Vazirmatn
            )
        }
        Spacer(Modifier.width(8.dp))
        Box {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = current,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = LiteColors.accent,
                    fontFamily = Vazirmatn
                )
                Spacer(Modifier.width(4.dp))
                ChevronDownIcon(size = 16.dp, color = LiteColors.textSecondary)
            }
            DropdownMenu(
                expanded = expanded,
                onDismissRequest = { expanded = false },
            ) {
                options.forEach { option ->
                    val selected = option == current
                    DropdownMenuItem(
                        text = {
                            Text(
                                text = option,
                                fontSize = 14.sp,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (selected) LiteColors.accent else LiteColors.text,
                                fontFamily = Vazirmatn
                            )
                        },
                        onClick = {
                            expanded = false
                            if (!selected) onSelect(option)
                        }
                    )
                }
            }
        }
    }
}

/** Geo files needed (1.0.5, ZedSecure GeoFilesBanner): the Iran/ads
 * rules cannot work without geoip/geosite — offer the download here. */
@Composable
private fun GeoBanner(
    state: GeoDownloader.State,
    onDownload: () -> Unit
) {
    val downloading = state is GeoDownloader.State.Downloading
    val percent = (state as? GeoDownloader.State.Downloading)?.percent
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(LiteColors.surface, RoundedCornerShape(16.dp))
            .border(1.dp, LiteColors.hairline, RoundedCornerShape(16.dp))
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = stringResource(R.string.routing_geo_needed),
            fontSize = 13.sp,
            color = LiteColors.textSecondary,
            fontFamily = Vazirmatn,
            modifier = Modifier.weight(1f)
        )
        Spacer(Modifier.width(12.dp))
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(50))
                .background(if (downloading) LiteColors.surface2 else LiteColors.accent)
                .clickable(enabled = !downloading, onClick = onDownload)
                .padding(horizontal = 14.dp, vertical = 8.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = if (downloading && percent != null) LiteFormat.toPersian(percent.toString()) + "%"
                    else stringResource(R.string.routing_geo_download),
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (downloading) LiteColors.textSecondary else LiteColors.onAccent,
                fontFamily = Vazirmatn
            )
        }
    }
}

/** A small bordered button with an icon + label (1.0.6, clipboard). */
@Composable
private fun ClipboardButton(
    icon: @Composable () -> Unit,
    labelRes: Int,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .defaultMinSize(minHeight = 40.dp)
            .background(Color.Transparent, RoundedCornerShape(12.dp))
            .border(1.dp, LiteColors.hairline, RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            icon()
            Spacer(Modifier.width(6.dp))
            Text(
                text = stringResource(labelRes),
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = LiteColors.text,
                fontFamily = Vazirmatn
            )
        }
    }
}
