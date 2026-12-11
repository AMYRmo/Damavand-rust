package com.amyrmo.damavand.lite.ui.screens.editors

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.sp
import com.amyrmo.damavand.lite.R
import com.amyrmo.damavand.lite.ui.theme.LiteColors
import com.amyrmo.damavand.lite.ui.theme.Vazirmatn

/**
 * WireGuard editor (1.0.5, PattNG's ServerWireguardActivity):
 * private + public key, and the advanced section (allowed IPs,
 * local address, MTU, pre-shared key, reserved).
 *
 * 1.0.5: pre-shared key + reserved — the parser and the outbound
 * already honoured them, but the editor had no field for either,
 * so an edit silently dropped them.
 */
@Composable
internal fun WgEditor(ctx: EditorCtx) {
    val f = ctx.f
    val setF = ctx.setF
    ManualField(
        labelRes = R.string.manual_private_key,
        value = f("privateKey"),
        onValueChange = { setF("privateKey", it) }
    )
    ManualField(
        labelRes = R.string.manual_public_key,
        value = f("publicKey"),
        onValueChange = { setF("publicKey", it) }
    )
    ManualSection(
        titleRes = R.string.manual_section_advanced,
        expanded = ctx.showAdvanced,
        onExpandedChange = ctx.onShowAdvanced,
    ) {
        ManualField(
            labelRes = R.string.manual_allowed_ips,
            value = f("allowedIps").ifEmpty { "0.0.0.0/0,::/0" },
            onValueChange = { setF("allowedIps", it) }
        )
        ManualField(
            labelRes = R.string.manual_local_address,
            value = f("localAddress"),
            onValueChange = { setF("localAddress", it) }
        )
        ManualField(
            labelRes = R.string.manual_mtu,
            value = f("mtu"),
            // 1.0.20: digits only (see KcpFields).
            onValueChange = { setF("mtu", it.filter { c -> c.isDigit() }) }
        )
        ManualField(
            labelRes = R.string.manual_preshared_key,
            value = f("preSharedKey"),
            onValueChange = { setF("preSharedKey", it) }
        )
        ManualField(
            labelRes = R.string.manual_reserved,
            value = f("reserved"),
            // 1.0.28 (audit one-liner): reserved is exactly 3 bytes
            // 0..255 — letters can never be part of it, so filter
            // them at input (the range/count check itself is a save
            // validation: XrayConfig.isValidWgReserved).
            onValueChange = { setF("reserved", it.filter { c -> c.isDigit() || c == ',' || c.isWhitespace() }) }
        )
        // 1.0.8 (PattNG ServerWireguardActivity): remote DNS — bare
        // IP literals, comma-separated; the core default applies
        // when it is empty.
        ManualField(
            labelRes = R.string.manual_remote_dns,
            value = f("remoteDNS"),
            onValueChange = { setF("remoteDNS", it) }
        )
        // 1.0.31 (AmneziaWG, DMcore 0.11.3): framing values the
        // server expects — empty means plain WireGuard. H1–H4 take
        // one number or a "lo-hi" range; S1–S4 are random-byte
        // prefixes, Jc/Jmin/Jmax the junk packets before each
        // handshake. Values the core rejects (Jc > 32, Jmin > Jmax,
        // Jmax > 1280, overlapping H ranges) are refused at save.
        Text(
            text = stringResource(R.string.manual_awg_hint),
            fontSize = 12.sp,
            color = LiteColors.textSecondary,
            fontFamily = Vazirmatn
        )
        ManualField(
            labelRes = R.string.manual_awg_jc,
            value = f("awgJc"),
            onValueChange = { setF("awgJc", it.filter { c -> c.isDigit() }) }
        )
        ManualField(
            labelRes = R.string.manual_awg_jmin,
            value = f("awgJmin"),
            onValueChange = { setF("awgJmin", it.filter { c -> c.isDigit() }) }
        )
        ManualField(
            labelRes = R.string.manual_awg_jmax,
            value = f("awgJmax"),
            onValueChange = { setF("awgJmax", it.filter { c -> c.isDigit() }) }
        )
        ManualField(
            labelRes = R.string.manual_awg_s1,
            value = f("awgS1"),
            onValueChange = { setF("awgS1", it.filter { c -> c.isDigit() }) }
        )
        ManualField(
            labelRes = R.string.manual_awg_s2,
            value = f("awgS2"),
            onValueChange = { setF("awgS2", it.filter { c -> c.isDigit() }) }
        )
        ManualField(
            labelRes = R.string.manual_awg_s3,
            value = f("awgS3"),
            onValueChange = { setF("awgS3", it.filter { c -> c.isDigit() }) }
        )
        ManualField(
            labelRes = R.string.manual_awg_s4,
            value = f("awgS4"),
            onValueChange = { setF("awgS4", it.filter { c -> c.isDigit() }) }
        )
        ManualField(
            labelRes = R.string.manual_awg_h1,
            value = f("awgH1"),
            onValueChange = { setF("awgH1", it.filter { c -> c.isDigit() || c == '-' }) }
        )
        ManualField(
            labelRes = R.string.manual_awg_h2,
            value = f("awgH2"),
            onValueChange = { setF("awgH2", it.filter { c -> c.isDigit() || c == '-' }) }
        )
        ManualField(
            labelRes = R.string.manual_awg_h3,
            value = f("awgH3"),
            onValueChange = { setF("awgH3", it.filter { c -> c.isDigit() || c == '-' }) }
        )
        ManualField(
            labelRes = R.string.manual_awg_h4,
            value = f("awgH4"),
            onValueChange = { setF("awgH4", it.filter { c -> c.isDigit() || c == '-' }) }
        )
    }
    // 1.0.8 (PattNG): a profile finalMask rides WireGuard too —
    // only its udp masks reach the core (checker).
    FinalMaskFields(ctx)
}
