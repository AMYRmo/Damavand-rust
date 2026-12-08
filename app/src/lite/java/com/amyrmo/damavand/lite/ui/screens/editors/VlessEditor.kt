package com.amyrmo.damavand.lite.ui.screens.editors

import androidx.compose.runtime.Composable
import com.amyrmo.damavand.lite.R

/**
 * VLESS editor (1.0.5, PattNG's ServerVlessActivity): UUID, the
 * transport section (security, network incl. KCP, SNI/path/host,
 * KCP fields when the network is kcp, flow, encryption), the
 * stream-security section, and the finalMask section.
 */
@Composable
internal fun VlessEditor(ctx: EditorCtx) {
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
            // 1.0.16 (audit UI-15): one shared "mode" field serves
            // gRPC and XHTTP — switching networks kept the old mode,
            // so a gRPC "multi" became an invalid XHTTP mode (the
            // checker rejects it). Reset it; each network re-defaults.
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
        // 1.0.5 (PattNG KCP): header type + seed + MTU/TTI, only
        // for KCP. For TCP the header type is the HTTP-header
        // obfuscation (headerType=http).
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
        // 1.0.5 (PattNG VLESS): flow + encryption — the parser and
        // the outbound already honoured them, but the editor had
        // no field for either, so an edit silently dropped them.
        ManualMappedChipRow(
            labelRes = R.string.manual_flow,
            options = listOf(
                "none" to "",
                "vision" to "xtls-rprx-vision",
                "vision-udp443" to "xtls-rprx-vision-udp443",
            ),
            selected = f("flow"),
            onSelect = { setF("flow", it) }
        )
        ManualField(
            labelRes = R.string.manual_encryption,
            value = f("encryption"),
            onValueChange = { setF("encryption", it) }
        )
        // 1.0.6 (PattNG P76): TCP user timeout (hidden by the rule
        // when it does not apply, e.g. KCP).
        TcpUserTimeoutField(ctx)
    }
    // 3.2.7 (PattNG stream security): fingerprint, allow-insecure,
    // ALPN, cipher suites, and Reality's public key + short id.
    // Hidden when the security is "none" — TlsFields renders
    // nothing then either.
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
