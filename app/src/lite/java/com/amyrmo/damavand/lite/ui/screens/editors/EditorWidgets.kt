package com.amyrmo.damavand.lite.ui.screens.editors

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.amyrmo.damavand.lite.R
import com.amyrmo.damavand.lite.DMcoreConfig
import com.amyrmo.damavand.lite.ui.components.ChevronDownIcon
import com.amyrmo.damavand.lite.ui.theme.LiteColors
import com.amyrmo.damavand.lite.ui.theme.Vazirmatn

/**
 * Shared widgets for the per-protocol editors (1.0.5, PattNG):
 * the manual editor used to be one 1000-line dialog with the
 * per-protocol branches inline; PattNG has one editor screen per
 * protocol (ui/server), so the branches moved here — one file
 * per protocol — sharing these widgets and [EditorCtx].
 */
internal data class EditorCtx(
    val f: (String) -> String,
    val setF: (String, String) -> Unit,
    val showTransport: Boolean,
    val onShowTransport: (Boolean) -> Unit,
    val showSecurity: Boolean,
    val onShowSecurity: (Boolean) -> Unit,
    val showEch: Boolean,
    val onShowEch: (Boolean) -> Unit,
    val showAdvanced: Boolean,
    val onShowAdvanced: (Boolean) -> Unit,
    val showFinalMask: Boolean,
    val onShowFinalMask: (Boolean) -> Unit,
    // 1.0.6 (PattNG P76): the protocol being edited — the TCP user
    // timeout field needs it (the rule is per-protocol).
    val proto: String = "",
    // 1.0.6 (PattNG P76): cert-pin fetch (Hysteria2 editor only).
    // The dialog wires it; null means no fetch action.
    val onFetchPin: (() -> Unit)? = null,
    val fetchingPin: Boolean = false,
)

/**
 * A collapsible section (3.2.19, in the shape of the settings
 * screen's SettingsGroup): a surface card with a hairline border, a
 * header row with a chevron that turns as it opens, and the content
 * below it. The core fields stay outside the sections, always
 * visible; the changeable parts hide behind one of these.
 */
@Composable
internal fun ManualSection(
    titleRes: Int,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 8.dp)
            .background(LiteColors.surface, RoundedCornerShape(14.dp))
            .border(1.dp, LiteColors.hairline, RoundedCornerShape(14.dp))
            .clip(RoundedCornerShape(14.dp)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { onExpandedChange(!expanded) }
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(titleRes),
                fontSize = 13.sp,
                fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                color = LiteColors.textSecondary,
                fontFamily = Vazirmatn,
                modifier = Modifier.weight(1f),
            )
            Box(
                modifier = Modifier.graphicsLayer { rotationZ = if (expanded) 0f else -90f },
            ) {
                ChevronDownIcon(size = 16.dp, color = LiteColors.textSecondary)
            }
        }
        if (expanded) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 14.dp, end = 14.dp, bottom = 12.dp),
                content = content,
            )
        }
    }
}

@Composable
internal fun ManualField(
    labelRes: Int,
    value: String,
    onValueChange: (String) -> Unit,
    singleLine: Boolean = true,
    minLines: Int = 1,
    // 1.0.10: cap a multi-line field's height — a long value (e.g. the
    // XHTTP extra JSON) grew the field without bound and pushed the
    // section's later fields far down.
    maxLines: Int = Int.MAX_VALUE
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = {
            Text(
                text = stringResource(labelRes),
                fontSize = 13.sp,
                color = LiteColors.textSecondary,
                fontFamily = Vazirmatn
            )
        },
        singleLine = singleLine,
        minLines = minLines,
        maxLines = maxLines,
        textStyle = TextStyle(
            fontFamily = Vazirmatn,
            fontSize = 14.sp,
            color = LiteColors.text,
            textDirection = TextDirection.Ltr
        ),
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = LiteColors.hairlineStrong,
            unfocusedBorderColor = LiteColors.hairline,
            cursorColor = LiteColors.accent,
            focusedContainerColor = androidx.compose.ui.graphics.Color.Transparent,
            unfocusedContainerColor = androidx.compose.ui.graphics.Color.Transparent
        ),
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 8.dp)
    )
}

/**
 * Stream-security fields (3.2.7, PattNG's CommonStreamSecurityFields):
 * fingerprint picker, allow-insecure (TLS only), ALPN + cipher suites
 * (TLS only), Reality public key + short id (Reality only).
 */
@Composable
internal fun TlsFields(
    security: String,
    f: (String) -> String,
    setF: (String, String) -> Unit,
    // 1.0.6 (PattNG P76, MASQUE): fingerprint + cipher suites are
    // dropped on h3 (Go crypto/tls takes neither), and MASQUE never
    // shows allow-insecure. Defaults keep every other caller as-is.
    showFingerprint: Boolean = true,
    showCipherSuites: Boolean = true,
    showAllowInsecure: Boolean = true,
    // 1.0.6 (PattNG P76, MASQUE): the MASQUE editor picks ALPN
    // with its own h3/h2 chips, so the free-text field is hidden.
    showAlpn: Boolean = true,
    // 1.0.6 (PattNG P76, pin fetch): when the caller offers it,
    // a button next to the pin field fetches the leaf SHA-256
    // with a TLS handshake (CertPinFetcher). Only MASQUE wires it
    // here — Hysteria2 has its own button in its ECH section.
    onFetchPin: (() -> Unit)? = null,
    fetchingPin: Boolean = false,
) {
    if (security == "none") return
    if (showFingerprint) {
        ManualCycleRow(
            labelRes = R.string.manual_fingerprint,
            // 1.0.8 (PattNG uTLS list): hellochrome_120, 360 and
            // unsafe — the fork honours curvePreferences only with
            // fingerprint "unsafe", and all three are checker-accepted.
            options = listOf(
                "", "chrome", "firefox", "safari", "ios", "android",
                "edge", "qq", "hellochrome_120", "360", "random",
                "randomized", "unsafe"
            ),
            selected = f("fp"),
            onSelect = { setF("fp", it) }
        )
    }
    if (security == "tls") {
        if (showAllowInsecure) {
            // 1.0.20: allowInsecure is parsed and kept for the
            // round-trip but NEVER emitted by this core — presenting
            // it as a working switch lied to the user. Hide it and
            // point at pinning (pcs/vcn) instead.
            if (DMcoreConfig.RUST_CORE) {
                Text(
                    text = stringResource(R.string.manual_allow_insecure_rust_note),
                    fontSize = 12.sp,
                    color = LiteColors.textSecondary,
                    fontFamily = Vazirmatn
                )
            } else {
                ManualSwitchRow(
                    labelRes = R.string.manual_allow_insecure,
                    checked = f("allowInsecure") == "1",
                    onChange = { setF("allowInsecure", if (it) "1" else "0") }
                )
            }
        }
        if (showAlpn) {
            ManualField(
                labelRes = R.string.manual_alpn,
                value = f("alpn"),
                onValueChange = { setF("alpn", it) }
            )
        }
        if (showCipherSuites) {
            ManualField(
                labelRes = R.string.manual_cipher_suites,
                value = f("cs"),
                onValueChange = { setF("cs", it) }
            )
        }
        // 1.0.6 (PattNG P76, 1cc8e433): curve preferences (the
        // fork only honours them with fingerprint "unsafe") +
        // session resumption (emitted only when on).
        ManualCycleRow(
            labelRes = R.string.manual_curve_preferences,
            options = listOf("", "X25519MLKEM768", "X25519", "X25519MLKEM768,X25519"),
            selected = f("cp"),
            onSelect = { setF("cp", it) }
        )
        ManualSwitchRow(
            labelRes = R.string.manual_enable_session_resumption,
            checked = f("esr") == "1",
            onChange = { setF("esr", if (it) "1" else "0") }
        )
        // 3.2.9 (PattNG, the rest): ECH config list + the outbound
        // the ECH query goes through (raw JSON), verify peer cert by
        // name, pinned CA SHA-256.
        // 1.0.20: ECH is dropped by this core (RUST_CORE) — the
        // fields were a placebo. Hide them with a note instead.
        if (DMcoreConfig.RUST_CORE) {
            Text(
                text = stringResource(R.string.manual_ech_rust_note),
                fontSize = 12.sp,
                color = LiteColors.textSecondary,
                fontFamily = Vazirmatn
            )
        } else {
            ManualField(
                labelRes = R.string.manual_ech,
                value = f("ech"),
                onValueChange = { setF("ech", it) }
            )
            ManualField(
                labelRes = R.string.manual_ech_outbound,
                value = f("echOutbound"),
                onValueChange = { setF("echOutbound", it) }
            )
        }
        ManualField(
            labelRes = R.string.manual_vcn,
            value = f("vcn"),
            onValueChange = { setF("vcn", it) }
        )
        ManualField(
            labelRes = R.string.manual_pcs,
            value = f("pcs"),
            onValueChange = { setF("pcs", it) }
        )
        onFetchPin?.let { fetchPin ->
            TextButton(
                onClick = fetchPin,
                enabled = !fetchingPin
            ) {
                Text(
                    text = stringResource(
                        if (fetchingPin) R.string.manual_fetch_pin_fetching
                        else R.string.manual_fetch_pin
                    ),
                    fontSize = 13.sp,
                    color = LiteColors.accent,
                    fontFamily = Vazirmatn
                )
            }
        }
    }
    if (security == "reality") {
        ManualField(
            labelRes = R.string.manual_reality_pbk,
            value = f("pbk"),
            onValueChange = { setF("pbk", it) }
        )
        ManualField(
            labelRes = R.string.manual_reality_sid,
            value = f("sid"),
            onValueChange = { setF("sid", it) }
        )
        ManualField(
            labelRes = R.string.manual_spx,
            value = f("spx"),
            onValueChange = { setF("spx", it) }
        )
        ManualField(
            labelRes = R.string.manual_pqv,
            value = f("pqv"),
            onValueChange = { setF("pqv", it) }
        )
    }
}

/** Dropdown row (1.0.2: was tap-to-cycle — now opens a menu with
 *  every option, like the Settings screen's DropdownRow). */
@Composable
internal fun ManualCycleRow(
    labelRes: Int,
    options: List<String>,
    selected: String,
    onSelect: (String) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    Box(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = { expanded = true })
                .padding(bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(labelRes),
                fontSize = 13.sp,
                color = LiteColors.textSecondary,
                fontFamily = Vazirmatn,
                modifier = Modifier.weight(1f)
            )
            // 1.0.5: the menu anchors to the value (right side) — as a
            // child of the full-width Box it opened at the left edge.
            Box {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = selected.ifEmpty { stringResource(R.string.manual_fingerprint_default) },
                        fontSize = 13.sp,
                        fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                        color = LiteColors.accent,
                        fontFamily = Vazirmatn,
                        modifier = Modifier.padding(end = 4.dp)
                    )
                    ChevronDownIcon(size = 14.dp, color = LiteColors.textSecondary)
                }
                DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            options.forEach { option ->
                val label = option.ifEmpty { stringResource(R.string.manual_fingerprint_default) }
                val isSelected = option == selected
                DropdownMenuItem(
                    text = {
                        Text(
                            text = label,
                            fontSize = 13.sp,
                            fontWeight = if (isSelected) androidx.compose.ui.text.font.FontWeight.Bold
                                else androidx.compose.ui.text.font.FontWeight.Normal,
                            color = if (isSelected) LiteColors.accent else LiteColors.text,
                            fontFamily = Vazirmatn
                        )
                    },
                    onClick = {
                        expanded = false
                        if (!isSelected) onSelect(option)
                    }
                )
            }
                }
            }
        }
    }
}

/** Label + switch row. */
@Composable
internal fun ManualSwitchRow(
    labelRes: Int,
    checked: Boolean,
    onChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = stringResource(labelRes),
            fontSize = 13.sp,
            color = LiteColors.textSecondary,
            fontFamily = Vazirmatn,
            modifier = Modifier.weight(1f)
        )
        Switch(
            checked = checked,
            onCheckedChange = onChange,
            colors = SwitchDefaults.colors(
                // 1.0.20 (audit UI): an accent thumb on an
                // accent-tinted track barely contrasts on light
                // accents — the thumb takes onAccent.
                checkedThumbColor = LiteColors.onAccent,
                checkedTrackColor = LiteColors.accent.copy(alpha = 0.5f)
            )
        )
    }
}

/**
 * Chip row (1.0.10): a FlowRow, not a Row — the network row has six
 * options and the plain Row clipped the last two (httpupgrade, kcp)
 * off the card's right edge. Rows that fit stay on one line.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ManualChipRow(
    labelRes: Int,
    options: List<String>,
    selected: String,
    onSelect: (String) -> Unit
) {
    Column(modifier = Modifier.padding(bottom = 8.dp)) {
        Text(
            text = stringResource(labelRes),
            fontSize = 13.sp,
            color = LiteColors.textSecondary,
            fontFamily = Vazirmatn
        )
        Spacer(Modifier.height(6.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            for (opt in options) {
                ManualChip(
                    label = opt,
                    selected = selected == opt,
                    onClick = { onSelect(opt) }
                )
            }
        }
    }
}

/**
 * Chip row where the shown label differs from the stored value
 * (1.0.5, VLESS flow: "vision" stores "xtls-rprx-vision").
 * FlowRow like ManualChipRow (1.0.10) — same clipping fix.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ManualMappedChipRow(
    labelRes: Int,
    options: List<Pair<String, String>>,
    selected: String,
    onSelect: (String) -> Unit
) {
    Column(modifier = Modifier.padding(bottom = 8.dp)) {
        Text(
            text = stringResource(labelRes),
            fontSize = 13.sp,
            color = LiteColors.textSecondary,
            fontFamily = Vazirmatn
        )
        Spacer(Modifier.height(6.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            for ((label, value) in options) {
                ManualChip(
                    label = label,
                    selected = selected == value,
                    onClick = { onSelect(value) }
                )
            }
        }
    }
}

@Composable
internal fun ManualChip(label: String, selected: Boolean, onClick: () -> Unit) {
    androidx.compose.foundation.layout.Box(
        modifier = Modifier
            .background(
                if (selected) LiteColors.accent
                else androidx.compose.ui.graphics.Color.Transparent,
                RoundedCornerShape(20.dp)
            )
            .border(
                1.dp,
                if (selected) LiteColors.accent else LiteColors.hairlineStrong,
                RoundedCornerShape(20.dp)
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        contentAlignment = androidx.compose.ui.Alignment.Center
    ) {
        Text(
            text = label,
            fontSize = 13.sp,
            fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
            color = if (selected) LiteColors.onAccent
            else LiteColors.text,
            fontFamily = Vazirmatn
        )
    }
}

// ---- finalMask (1.0.5, PattNG) ----

/**
 * The finalMask presets from PattNG (res/values/arrays.xml,
 * final_mask_preset_values), verbatim: two TCP fragment presets
 * and one UDP noise preset (24 noise packets, reset 28).
 */
internal object FinalMaskPresets {
    const val TLSHELLO_0_LEN =
        """{"tcp": [{"type": "fragment", "settings": {"packets": "tlshello", "lengths": ["0", "104", "1"], "delays": ["0"], "maxSplit": "0"}}, {"type": "fragment", "settings": {"packets": "1-1", "lengths": ["114", "1"], "delays": ["1"], "maxSplit": "11"}}]}"""
    const val TLSHELLO =
        """{"tcp": [{"type": "fragment", "settings": {"packets": "tlshello", "lengths": ["6", "98", "1"], "delays": ["0"], "maxSplit": "0"}}, {"type": "fragment", "settings": {"packets": "1-1", "lengths": ["114", "1"], "delays": ["1"], "maxSplit": "11"}}]}"""
    val UDP_NOISE: String
        get() {
            val items = List(24) { """{"rand": "1200-1230", "delay": "10"}""" }.joinToString(", ")
            return """{"udp": [{"type": "noise", "settings": {"reset": "28", "noise": [$items]}}]}"""
        }
    // 1.0.6 (PattNG P76, 0e976924): the "merge" preset.
    const val MERGE =
        """{"tcp": [{"type": "merge", "settings": {"times": 100, "delayMs": 30, "maxBytes": 16384}}]}"""
}

/**
 * The finalMask section (1.0.5, PattNG's FinalMaskField): a
 * free-form JSON field with a preset picker. The JSON is emitted
 * verbatim as streamSettings.finalmask and replaces any generated
 * mask (fragment, KCP header/seed, salamander).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FinalMaskFields(ctx: EditorCtx) {
    ManualSection(
        titleRes = R.string.manual_section_finalmask,
        expanded = ctx.showFinalMask,
        onExpandedChange = ctx.onShowFinalMask,
    ) {
        ManualField(
            labelRes = R.string.manual_finalmask,
            value = ctx.f("finalmask"),
            onValueChange = { ctx.setF("finalmask", it) },
            singleLine = false,
            minLines = 3
        )
        androidx.compose.foundation.layout.FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            ManualChip(
                label = "tlshello-0-len",
                selected = ctx.f("finalmask") == FinalMaskPresets.TLSHELLO_0_LEN,
                onClick = { ctx.setF("finalmask", FinalMaskPresets.TLSHELLO_0_LEN) }
            )
            ManualChip(
                label = "tlshello",
                selected = ctx.f("finalmask") == FinalMaskPresets.TLSHELLO,
                onClick = { ctx.setF("finalmask", FinalMaskPresets.TLSHELLO) }
            )
            ManualChip(
                label = "udp-noise",
                selected = ctx.f("finalmask") == FinalMaskPresets.UDP_NOISE,
                onClick = { ctx.setF("finalmask", FinalMaskPresets.UDP_NOISE) }
            )
            ManualChip(
                label = "merge",
                selected = ctx.f("finalmask") == FinalMaskPresets.MERGE,
                onClick = { ctx.setF("finalmask", FinalMaskPresets.MERGE) }
            )
        }
        Text(
            text = stringResource(R.string.manual_finalmask_hint),
            fontSize = 12.sp,
            color = LiteColors.textSecondary,
            fontFamily = Vazirmatn
        )
    }
}

/**
 * KCP fields (1.0.5, PattNG's KCP branch of CommonNetworkFields):
 * header type (tap to cycle), seed, MTU, TTI. Shown only when the
 * network is kcp.
 */
@Composable
internal fun KcpFields(ctx: EditorCtx) {
    ManualCycleRow(
        labelRes = R.string.manual_kcp_header,
        options = listOf("none", "srtp", "utp", "wechat-video", "dtls", "wireguard", "dns"),
        selected = ctx.f("headerType").ifEmpty { "none" },
        onSelect = { ctx.setF("headerType", it) }
    )
    ManualField(
        labelRes = R.string.manual_kcp_seed,
        value = ctx.f("kcpSeed"),
        onValueChange = { ctx.setF("kcpSeed", it) }
    )
    // 1.0.20: digits only — "abc" used to be written into the link
    // and silently dropped at emission, leaving the user believing
    // the value was set.
    ManualField(
        labelRes = R.string.manual_kcp_mtu,
        value = ctx.f("kcpMtu"),
        onValueChange = { ctx.setF("kcpMtu", it.filter { c -> c.isDigit() }) }
    )
    ManualField(
        labelRes = R.string.manual_kcp_tti,
        value = ctx.f("kcpTti"),
        onValueChange = { ctx.setF("kcpTti", it.filter { c -> c.isDigit() }) }
    )
}

/**
 * gRPC + XHTTP fields (1.0.8, PattNG's CommonNetworkFields): the
 * gRPC service name, authority and mode (gun/multi) when the
 * network is grpc; the XHTTP mode (auto/packet-up/stream-up/
 * stream-one) and extra JSON when it is xhttp. The path/host
 * fields are hidden for grpc — they ARE the service name and
 * authority there — and shown for every other network.
 */
@Composable
internal fun GrpcXhttpFields(ctx: EditorCtx) {
    val f = ctx.f
    val setF = ctx.setF
    if (f("net") == "grpc") {
        ManualField(
            labelRes = R.string.manual_grpc_service_name,
            value = f("serviceName"),
            onValueChange = { setF("serviceName", it) }
        )
        ManualField(
            labelRes = R.string.manual_grpc_authority,
            value = f("authority"),
            onValueChange = { setF("authority", it) }
        )
        ManualCycleRow(
            labelRes = R.string.manual_grpc_mode,
            options = listOf("gun", "multi"),
            selected = f("mode").ifEmpty { "gun" },
            onSelect = { setF("mode", it) }
        )
    } else if (f("net") == "xhttp" || f("net") == "splithttp") {
        ManualCycleRow(
            labelRes = R.string.manual_xhttp_mode,
            options = listOf("auto", "packet-up", "stream-up", "stream-one"),
            selected = f("mode").ifEmpty { "auto" },
            onSelect = { setF("mode", it) }
        )
        ManualField(
            labelRes = R.string.manual_xhttp_extra,
            value = f("extra"),
            onValueChange = { setF("extra", it) },
            singleLine = false,
            minLines = 2,
            maxLines = 4
        )
    }
}

/**
 * TCP user timeout (1.0.6, PattNG P76, CommonTcpUserTimeoutField):
 * shown only when the rule says it applies (TCP only — never for
 * KCP, WireGuard or Hysteria2, MASQUE only on h2). A value that
 * stops applying stays stored, unused — like PattNG.
 */
@Composable
internal fun TcpUserTimeoutField(ctx: EditorCtx) {
    if (!com.amyrmo.damavand.lite.DMcoreConfig.TcpUserTimeoutRule.applies(
            ctx.proto, ctx.f("net"), ctx.f("security"), ctx.f("alpn")
        )
    ) return
    ManualField(
        labelRes = R.string.manual_tcp_user_timeout,
        value = ctx.f("tut"),
        onValueChange = { ctx.setF("tut", it.filter { c -> c.isDigit() }) }
    )
}
