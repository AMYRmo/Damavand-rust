package com.amyrmo.damavand.lite.ui.screens.editors

import androidx.compose.runtime.Composable
import com.amyrmo.damavand.lite.R

/**
 * VMess editor (1.0.5, PattNG's ServerVmessActivity): UUID, the
 * transport section (security, network incl. KCP, SNI/path/host,
 * KCP fields when the network is kcp, VMess security), the
 * stream-security section, and the finalMask section.
 */
@Composable
internal fun VmessEditor(ctx: EditorCtx) {
    val f = ctx.f
    val setF = ctx.setF
    ManualField(
        labelRes = R.string.manual_uuid,
        value = f("uuid"),
        onValueChange = { setF("uuid", it) }
    )
    ManualSection(
        titleRes = R.string.manual_section_transport,
        expanded = ctx.showTransport,
        onExpandedChange = ctx.onShowTransport,
    ) {
        ManualChipRow(
            labelRes = R.string.manual_security,
            options = listOf("none", "tls", "reality"),
            selected = f("security").ifEmpty { "tls" },
            onSelect = { setF("security", it) }
        )
        ManualChipRow(
            labelRes = R.string.manual_network,
            options = listOf("tcp", "ws", "grpc", "xhttp", "splithttp", "httpupgrade", "kcp"),
            selected = f("net").ifEmpty { "tcp" },
            // 1.0.16 (audit UI-15): reset the shared "mode" on a
            // network switch — see VlessEditor.
            // 1.0.20 (audit UI): xhttp and splithttp share the
            // identical mode set (auto, packet-up, stream-up,
            // stream-one) — toggling between them must not wipe a
            // just-picked mode. Only reset when the mode sets differ.
            onSelect = {
                val oldNet = f("net")
                setF("net", it)
                if (!(oldNet in listOf("xhttp", "splithttp") && it in listOf("xhttp", "splithttp"))) {
                    setF("mode", "")
                }
            }
        )
        // 1.0.10: the gRPC/XHTTP fields sit right under the network
        // choice they belong to (PattNG's CommonNetworkFields order)
        // — they used to sit below path/host, which left a dead gap
        // between the network row and SNI on XHTTP profiles.
        GrpcXhttpFields(ctx)
        ManualField(
            labelRes = R.string.manual_sni,
            value = f("sni"),
            onValueChange = { setF("sni", it) }
        )
        // 1.0.8 (PattNG): path/host are hidden for gRPC — they ARE
        // the service name and authority there (GrpcXhttpFields).
        if (f("net") != "grpc") {
            ManualField(
                labelRes = R.string.manual_path,
                value = f("path"),
                onValueChange = { setF("path", it) }
            )
            ManualField(
                labelRes = R.string.manual_host,
                value = f("host"),
                onValueChange = { setF("host", it) }
            )
        }
        if (f("net") == "kcp") {
            KcpFields(ctx)
        } else if (f("net") == "tcp") {
            ManualChipRow(
                labelRes = R.string.manual_kcp_header,
                options = listOf("none", "http"),
                selected = f("headerType").ifEmpty { "none" },
                onSelect = { setF("headerType", it) }
            )
        }
        // 1.0.5 (PattNG VMess): the security/method ("scy") — the
        // parser and the outbound hardcoded "auto" before.
        // 1.0.8: "zero" (PattNG's securitys list) was missing.
        // 1.0.9: "none" and "zero" are REMOVED again — the xray-rust
        // core rejects both ("unsupported VMess AEAD security",
        // checker-proven), so the picker must not offer what the
        // core cannot do; a profile carrying one is skipped in Auto.
        ManualCycleRow(
            labelRes = R.string.manual_vmess_security,
            options = listOf("auto", "aes-128-gcm", "chacha20-poly1305"),
            selected = f("vmessSecurity").ifEmpty { "auto" },
            onSelect = { setF("vmessSecurity", it) }
        )
        // 1.0.6 (PattNG P76): TCP user timeout.
        TcpUserTimeoutField(ctx)
    }
    if (f("security").ifEmpty { "tls" } != "none") {
        ManualSection(
            titleRes = R.string.manual_section_security,
            expanded = ctx.showSecurity,
            onExpandedChange = ctx.onShowSecurity,
        ) {
            TlsFields(
                security = f("security").ifEmpty { "tls" },
                f = f,
                setF = setF
            )
        }
    }
    FinalMaskFields(ctx)
}
