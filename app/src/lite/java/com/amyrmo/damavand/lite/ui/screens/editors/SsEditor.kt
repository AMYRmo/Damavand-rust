package com.amyrmo.damavand.lite.ui.screens.editors

import androidx.compose.runtime.Composable
import com.amyrmo.damavand.lite.R
import com.amyrmo.damavand.lite.DMcoreConfig

/**
 * Shadowsocks editor (1.0.5, PattNG's ServerShadowsocksActivity):
 * password, encryption method, the transport section (security,
 * network incl. KCP, SNI/path/host, gRPC/XHTTP fields, KCP fields,
 * TCP header), the stream-security section, and the finalMask section.
 *
 * 1.0.8: the transport section — the old editor had no network row
 * at all, so an imported SS-over-WS link was silently downgraded
 * to plaintext TCP at import, and the TLS fields for a WS/TLS
 * server had nowhere to live.
 */
@Composable
internal fun SsEditor(ctx: EditorCtx) {
    val f = ctx.f
    val setF = ctx.setF
    ManualField(
        labelRes = R.string.manual_password,
        value = f("password"),
        onValueChange = { setF("password", it) }
    )
    // 1.0.28 (audit #275): a dropdown of exactly the methods the
    // rust core accepts — free text used to save values (aes-256-cfb,
    // rc4-md5, "none", typos) that can never connect. A stored value
    // outside the set still shows as-is until the user picks one;
    // coreRejectReason already refuses such a member at build time.
    ManualCycleRow(
        labelRes = R.string.manual_method,
        options = DMcoreConfig.SS_METHODS.toList(),
        selected = f("method").ifEmpty { "aes-256-gcm" },
        onSelect = { setF("method", it) }
    )
    ManualSection(
        titleRes = R.string.manual_section_transport,
        expanded = ctx.showTransport,
        onExpandedChange = ctx.onShowTransport,
    ) {
        ManualChipRow(
            labelRes = R.string.manual_security,
            // 1.0.20: reality was missing — the stack supports
            // SS+Reality (parser + fields), but an imported profile
            // showed no selected chip and could never re-enable it.
            options = listOf("none", "tls", "reality"),
            selected = f("security").ifEmpty { "none" },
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
        // 1.0.6 (PattNG P76): TCP user timeout (SS rides TCP here).
        TcpUserTimeoutField(ctx)
    }
    // 1.0.8: the stream-security fields for a WS/TLS server —
    // TlsFields renders nothing when the security is "none".
    if (f("security").ifEmpty { "none" } != "none") {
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
