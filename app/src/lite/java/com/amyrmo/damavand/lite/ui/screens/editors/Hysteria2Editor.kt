package com.amyrmo.damavand.lite.ui.screens.editors

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.sp
import com.amyrmo.damavand.lite.R
import com.amyrmo.damavand.lite.ui.theme.LiteColors
import com.amyrmo.damavand.lite.ui.theme.Vazirmatn

/**
 * Hysteria2 editor (1.0.5, PattNG's ServerHysteria2Activity):
 * password, SNI, insecure, obfs type (none/salamander/gecko) +
 * packet-size range for gecko, the ECH & pinning section with a
 * fetch-pin action, and the finalMask section.
 *
 * 1.0.6 (PattNG P76): gecko is the same salamander mask with a
 * packetSize range (defaults 512/1200 at emission); the shown obfs
 * follows the outbound rule (packet sizes ⇒ gecko). The fetch-pin
 * button runs a TLS handshake (CertPinFetcher) and writes the leaf
 * SHA-256 into the pin field.
 *
 * 1.0.8 (slice 5): bandwidth (brutalUp/Down) + port hopping.
 * Bandwidth is a Bandwidth string ("100Mbps"); the fork's
 * QuicParamsConfig has brutalUp/Down and its Bandwidth format is
 * now verified (number + unit, /8 to bytes/s, min 65536 B/s).
 * Hopping is translated to the fork's finalmask `udphop` mask —
 * PattNG's quicParams.udpHop field does not exist in the fork and
 * would be silently dropped.
 */
@Composable
internal fun Hysteria2Editor(ctx: EditorCtx) {
    val f = ctx.f
    val setF = ctx.setF
    ManualField(
        labelRes = R.string.manual_password,
        value = f("password"),
        onValueChange = { setF("password", it) }
    )
    ManualField(
        labelRes = R.string.manual_sni,
        value = f("sni"),
        onValueChange = { setF("sni", it) }
    )
    // 1.0.20: the insecure chip was a placebo — the parser stores
    // it but no outbound ever emits it (cert trust for Hy2 is via
    // pinning, pcs/vcn, below). Removed.
    // 1.0.20: cp/esr/alpn ride the Hy2 tlsSettings — fields for them.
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
    ManualField(
        labelRes = R.string.manual_alpn,
        value = f("alpn"),
        onValueChange = { setF("alpn", it) }
    )
    // Obfs type (PattNG's shownHysteria2Obfs rule): the packet
    // sizes make it gecko whatever the stored obfs says, and no
    // obfs password means none.
    val shownObfs = when {
        f("obfsPassword").isEmpty() -> "none"
        f("obfs") == "gecko" || f("minPacketSize").isNotBlank() || f("maxPacketSize").isNotBlank() -> "gecko"
        else -> "salamander"
    }
    ManualCycleRow(
        labelRes = R.string.manual_obfs_type,
        options = listOf("none", "salamander", "gecko"),
        selected = shownObfs,
        onSelect = {
            when (it) {
                "none" -> {
                    setF("obfsPassword", "")
                    setF("obfs", "")
                    setF("minPacketSize", "")
                    setF("maxPacketSize", "")
                }
                "salamander" -> {
                    setF("obfs", "salamander")
                    setF("minPacketSize", "")
                    setF("maxPacketSize", "")
                }
                "gecko" -> setF("obfs", "gecko")
            }
        }
    )
    if (shownObfs != "none") {
        ManualField(
            labelRes = R.string.manual_obfs_password,
            value = f("obfsPassword"),
            onValueChange = { setF("obfsPassword", it) }
        )
    }
    if (shownObfs == "gecko") {
        ManualField(
            labelRes = R.string.manual_min_packet_size,
            value = f("minPacketSize"),
            onValueChange = { setF("minPacketSize", it.filter { c -> c.isDigit() }) }
        )
        ManualField(
            labelRes = R.string.manual_max_packet_size,
            value = f("maxPacketSize"),
            onValueChange = { setF("maxPacketSize", it.filter { c -> c.isDigit() }) }
        )
    }
    // 3.2.9 (PattNG): ECH + pinning ride on Hysteria2 too (its
    // blank security is TLS).
    // 1.0.8 (slice 5, PattNG Hysteria2 bandwidth + port hopping):
    // bandwidth is a Bandwidth string ("100Mbps" — the fork parses
    // number+unit, /8 to bytes/s, min 65536 B/s; a bare number is
    // bytes and is dropped). Hopping rides `mport` + `hopinterval`
    // on the link; the fork translates it to the finalmask `udphop`
    // mask (PattNG's quicParams.udpHop does not exist in the fork).
    // Hop fields only work against a server that hops the same
    // ports — on a normal Hysteria2 server they break the
    // connection after the first hop.
    ManualField(
        labelRes = R.string.manual_brutal_up,
        value = f("brutalUp"),
        onValueChange = { setF("brutalUp", it.filter { c -> c.isDigit() || c == '.' || c.isLetter() }) }
    )
    ManualField(
        labelRes = R.string.manual_brutal_down,
        value = f("brutalDown"),
        onValueChange = { setF("brutalDown", it.filter { c -> c.isDigit() || c == '.' || c.isLetter() }) }
    )
    ManualField(
        labelRes = R.string.manual_hop_ports,
        value = f("hopPorts"),
        onValueChange = { setF("hopPorts", it.filter { c -> c.isDigit() || c == '-' || c == ',' }) }
    )
    ManualField(
        labelRes = R.string.manual_hop_interval,
        value = f("hopInterval"),
        onValueChange = { setF("hopInterval", it.filter { c -> c.isDigit() || c == '-' }) }
    )
    ManualSection(
        titleRes = R.string.manual_section_ech,
        expanded = ctx.showEch,
        onExpandedChange = ctx.onShowEch,
    ) {
        // 1.0.20: ECH is dropped by this core — hide those two
        // fields (pinning via vcn/pcs below still works).
        if (!com.amyrmo.damavand.lite.DMcoreConfig.RUST_CORE) {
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
        ctx.onFetchPin?.let { onFetchPin ->
            TextButton(
                onClick = onFetchPin,
                enabled = !ctx.fetchingPin
            ) {
                Text(
                    text = stringResource(
                        if (ctx.fetchingPin) R.string.manual_fetch_pin_fetching
                        else R.string.manual_fetch_pin
                    ),
                    fontSize = 13.sp,
                    color = LiteColors.accent,
                    fontFamily = Vazirmatn
                )
            }
        }
    }
    FinalMaskFields(ctx)
}
