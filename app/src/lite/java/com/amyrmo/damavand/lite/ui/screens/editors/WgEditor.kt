package com.amyrmo.damavand.lite.ui.screens.editors

import androidx.compose.runtime.Composable
import com.amyrmo.damavand.lite.R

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
            // validation: DMcoreConfig.isValidWgReserved).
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
    }
    // 1.0.8 (PattNG): a profile finalMask rides WireGuard too —
    // only its udp masks reach the core (checker).
    FinalMaskFields(ctx)
}
