package com.amyrmo.damavand.lite.ui.screens

import android.util.Base64
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.amyrmo.damavand.lite.AppNotificationManager
import com.amyrmo.damavand.lite.CertPinFetcher
import com.amyrmo.damavand.lite.Profile
import com.amyrmo.damavand.lite.R
import com.amyrmo.damavand.lite.XrayConfig
import com.amyrmo.damavand.lite.ui.LiteViewModel
import com.amyrmo.damavand.lite.ui.screens.editors.CustomOutboundEditor
import com.amyrmo.damavand.lite.ui.screens.editors.EditorCtx
import com.amyrmo.damavand.lite.ui.screens.editors.Hysteria2Editor
import com.amyrmo.damavand.lite.ui.screens.editors.ManualChip
import com.amyrmo.damavand.lite.ui.screens.editors.ManualField
import com.amyrmo.damavand.lite.ui.screens.editors.MasqueEditor
import com.amyrmo.damavand.lite.ui.screens.editors.SocksHttpEditor
import com.amyrmo.damavand.lite.ui.screens.editors.SsEditor
import com.amyrmo.damavand.lite.ui.screens.editors.TrojanEditor
import com.amyrmo.damavand.lite.ui.screens.editors.VlessEditor
import com.amyrmo.damavand.lite.ui.screens.editors.VmessEditor
import com.amyrmo.damavand.lite.ui.screens.editors.WgEditor
import com.amyrmo.damavand.lite.ui.theme.LiteColors
import com.amyrmo.damavand.lite.ui.theme.Vazirmatn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.URLEncoder

/**
 * Manual per-protocol editor (3.2.0, PattNG): build a config link field
 * by field instead of pasting one. Covers VLESS, VMess, Trojan,
 * Shadowsocks, SOCKS, HTTP, Hysteria2, WireGuard, plus a raw Xray JSON
 * profile (custom://). The built link goes through the same parser as
 * pasted links, so an invalid field set fails loudly instead of
 * connecting broken.
 *
 * 3.2.8: the same form is the EDIT dialog too (PattNG's
 * ServerVlessActivity etc. edit field-by-field — the old Edit dialog
 * was just a raw link box). [ManualConfigDialog] adds a fresh config,
 * [EditConfigDialog] edits one in place, with the protocol locked
 * (PattNG edits one protocol per screen) and the fields pre-filled
 * from the parsed link.
 *
 * 3.2.19: the changeable parts sit in collapsible sections — the core
 * fields (name, address, port, identity) stay visible, and transport,
 * security, ECH/pinning and advanced fields hide behind a section that
 * opens by itself when it already holds a non-default value.
 *
 * 1.0.5: the per-protocol sections moved to one editor file per
 * protocol (ui/screens/editors, like PattNG's ui/server) —
 * this file keeps the shell, the link codec (fieldsFromParsed /
 * buildManualLink) and the shared section state.
 */
@Composable
fun ManualConfigDialog(vm: LiteViewModel, onDismiss: () -> Unit) {
    val context = LocalContext.current
    ManualConfigEditor(
        initialProto = "vless",
        initialFields = emptyMap(),
        titleRes = R.string.manual_title,
        confirmRes = R.string.manual_add,
        allowProtoChange = true,
        onSave = { _, link, done ->
            vm.addManualLink(link) { ok ->
                if (ok) {
                    AppNotificationManager.show(context.getString(R.string.manual_added))
                }
                done(ok)
            }
        },
        onDismiss = onDismiss
    )
}

/** Edit one existing profile, field by field (3.2.8, PattNG). */
@Composable
fun EditConfigDialog(
    profile: Profile,
    onDismiss: () -> Unit,
    onSave: (String, String, (Boolean) -> Unit) -> Unit
) {
    val parsed = remember(profile.link) { XrayConfig.parse(profile.link) } ?: run {
        // Unparseable — the caller falls back to the raw link dialog.
        onDismiss()
        return
    }
    ManualConfigEditor(
        initialProto = parsed.proto,
        initialFields = fieldsFromParsed(parsed, profile.name),
        titleRes = R.string.server_edit_title,
        confirmRes = R.string.server_edit_save,
        allowProtoChange = false,
        onSave = onSave,
        onDismiss = onDismiss
    )
}

/** The parsed link → the editor's field map (PattNG's field set). */
private fun fieldsFromParsed(p: XrayConfig.Parsed, name: String): Map<String, String> {
    val f = mutableMapOf<String, String>()
    f["name"] = name
    f["addr"] = p.addr
    if (p.port > 0) f["port"] = p.port.toString()
    when (p.proto) {
        "vless", "vmess" -> {
            f["uuid"] = p.id
            // 1.0.20: the parser returns "" for a link with no
            // security param and the core treats that as plaintext
            // — defaulting to "tls" here silently upgraded a
            // plaintext profile to TLS on save.
            f["security"] = p.tls.ifEmpty { "none" }
            f["net"] = p.net.ifEmpty { "tcp" }
            f["sni"] = p.sni
            f["path"] = p.path
            f["host"] = p.host
            f["fp"] = p.fp
            f["allowInsecure"] = if (p.allowInsecure) "1" else "0"
            f["alpn"] = p.alpn
            f["cs"] = p.cipherSuites
            f["pbk"] = p.realityPublicKey
            f["sid"] = p.realityShortId
            f["flow"] = p.flow
            // 1.0.8 (PattNG): gRPC service name/authority/mode and
            // XHTTP mode/extra — the editor had no field for any of
            // them, so an edit silently dropped them.
            f["serviceName"] = p.serviceName
            f["authority"] = p.authority
            f["mode"] = if (p.net == "grpc") p.grpcMode else p.xhttpMode
            f["extra"] = p.xhttpExtra
            // 3.2.9 (PattNG, the rest): ECH + pinning + ML-DSA.
            f["ech"] = p.echConfigList
            f["echOutbound"] = p.echOutbound
            f["vcn"] = p.verifyPeerCertByName
            f["pcs"] = p.pinnedCA256
            f["spx"] = p.spiderX
            f["pqv"] = p.mldsa65Verify
            // 1.0.5 (PattNG KCP + finalMask): header type, KCP
            // tuning, the profile's finalMask JSON.
            f["headerType"] = p.headerType
            f["kcpSeed"] = p.kcpSeed
            f["kcpMtu"] = p.kcpMtu
            f["kcpTti"] = p.kcpTti
            f["finalmask"] = p.finalMaskJson
            // 1.0.6 (PattNG P76): curve preferences, session
            // resumption, TCP user timeout.
            f["cp"] = p.curvePreferences
            f["esr"] = if (p.enableSessionResumption) "1" else "0"
            f["tut"] = p.tcpUserTimeout.takeIf { it > 0 }?.toString() ?: ""
            if (p.proto == "vless") f["encryption"] = p.encryption
            // 1.0.20: a legacy scy=none/zero matches no menu item
            // and the checker rejects it on save — normalize to auto.
            else f["vmessSecurity"] = p.vmessSecurity.takeIf {
                it in setOf("auto", "aes-128-gcm", "chacha20-poly1305")
            } ?: "auto"
        }
        "trojan" -> {
            f["password"] = p.id
            f["security"] = p.tls.ifEmpty { "none" }
            f["sni"] = p.sni
            // 1.0.8 (PattNG ServerTrojanActivity): the transport —
            // without it, editing a Trojan-WS/gRPC/XHTTP link
            // silently rebuilt it as plain TCP Trojan.
            f["net"] = p.net.ifEmpty { "tcp" }
            f["path"] = p.path
            f["host"] = p.host
            f["serviceName"] = p.serviceName
            f["authority"] = p.authority
            f["mode"] = if (p.net == "grpc") p.grpcMode else p.xhttpMode
            f["extra"] = p.xhttpExtra
            f["headerType"] = p.headerType
            f["kcpSeed"] = p.kcpSeed
            f["kcpMtu"] = p.kcpMtu
            f["kcpTti"] = p.kcpTti
            f["fp"] = p.fp
            f["allowInsecure"] = if (p.allowInsecure) "1" else "0"
            f["alpn"] = p.alpn
            f["cs"] = p.cipherSuites
            f["pbk"] = p.realityPublicKey
            f["sid"] = p.realityShortId
            f["ech"] = p.echConfigList
            f["echOutbound"] = p.echOutbound
            f["vcn"] = p.verifyPeerCertByName
            f["pcs"] = p.pinnedCA256
            f["spx"] = p.spiderX
            f["pqv"] = p.mldsa65Verify
            f["finalmask"] = p.finalMaskJson
            // 1.0.6 (PattNG P76): cp/esr/tut.
            f["cp"] = p.curvePreferences
            f["esr"] = if (p.enableSessionResumption) "1" else "0"
            f["tut"] = p.tcpUserTimeout.takeIf { it > 0 }?.toString() ?: ""
        }
        "ss" -> {
            f["method"] = p.id.substringBefore(":")
            f["password"] = p.id.substringAfter(":", "")
            // 1.0.8 (PattNG ServerShadowsocksActivity): the transport
            // + the TLS fields — an imported SS-over-WS link was
            // silently downgraded to plaintext TCP at import.
            f["net"] = p.net.ifEmpty { "tcp" }
            f["security"] = p.tls
            f["sni"] = p.sni
            f["path"] = p.path
            f["host"] = p.host
            f["serviceName"] = p.serviceName
            f["authority"] = p.authority
            f["mode"] = if (p.net == "grpc") p.grpcMode else p.xhttpMode
            f["extra"] = p.xhttpExtra
            f["fp"] = p.fp
            f["allowInsecure"] = if (p.allowInsecure) "1" else "0"
            f["alpn"] = p.alpn
            f["cs"] = p.cipherSuites
            f["pbk"] = p.realityPublicKey
            f["sid"] = p.realityShortId
            f["ech"] = p.echConfigList
            f["echOutbound"] = p.echOutbound
            f["vcn"] = p.verifyPeerCertByName
            f["pcs"] = p.pinnedCA256
            f["spx"] = p.spiderX
            f["pqv"] = p.mldsa65Verify
            f["headerType"] = p.headerType
            f["kcpSeed"] = p.kcpSeed
            f["kcpMtu"] = p.kcpMtu
            f["kcpTti"] = p.kcpTti
            f["cp"] = p.curvePreferences
            f["esr"] = if (p.enableSessionResumption) "1" else "0"
            f["finalmask"] = p.finalMaskJson
            // 1.0.6 (PattNG P76): TCP user timeout.
            f["tut"] = p.tcpUserTimeout.takeIf { it > 0 }?.toString() ?: ""
        }
        "socks", "http" -> {
            f["username"] = p.id.substringBefore(":")
            f["password"] = p.id.substringAfter(":", "")
            // 1.0.6 (PattNG P76, fbc3b76a): finalMask + TCP timeout
            // round-trip for SOCKS/HTTP.
            f["finalmask"] = p.finalMaskJson
            f["tut"] = p.tcpUserTimeout.takeIf { it > 0 }?.toString() ?: ""
        }
        "hysteria2" -> {
            f["password"] = p.id
            f["sni"] = p.sni
            f["insecure"] = p.hyInsecure
            // 1.0.20: cp/esr/alpn were parsed and honoured by the
            // outbound but never loaded — an edit dropped them.
            f["cp"] = p.curvePreferences
            f["esr"] = if (p.enableSessionResumption) "1" else "0"
            f["alpn"] = p.alpn
            // 1.0.2: salamander obfs password — without it, editing
            // an imported obfs link would silently drop it on save.
            f["obfsPassword"] = p.obfsPassword
            // 1.0.6 (PattNG P76): obfs type + gecko packet sizes.
            f["obfs"] = p.hyObfs
            f["minPacketSize"] = p.hyMinPacketSize
            f["maxPacketSize"] = p.hyMaxPacketSize
            // 3.2.9: ECH + pinning ride on Hysteria2 too (PattNG).
            f["ech"] = p.echConfigList
            f["echOutbound"] = p.echOutbound
            f["vcn"] = p.verifyPeerCertByName
            f["pcs"] = p.pinnedCA256
            f["finalmask"] = p.finalMaskJson
            // 1.0.8 (slice 5): bandwidth + port hopping.
            f["brutalUp"] = p.hyBrutalUp
            f["brutalDown"] = p.hyBrutalDown
            f["hopPorts"] = p.hyHopPorts
            f["hopInterval"] = p.hyHopInterval
        }
        "masque" -> {
            // 1.0.6 (PattNG P76, MasqueFmt): the WARP private key
            // is the link userinfo; the rest rides query params.
            f["alpn"] = p.alpn.ifEmpty { "h3" }
            f["host"] = p.host
            f["path"] = p.path
            f["headers"] = p.masqueHeaders
            f["remoteDNS"] = p.masqueRemoteDns
            f["localAddress"] = p.masqueLocalAddress
            f["secretKey"] = p.id
            f["publicKey"] = p.masqueWarpPublicKey
            f["fp"] = p.fp
            f["cs"] = p.cipherSuites
            f["cp"] = p.curvePreferences
            f["esr"] = if (p.enableSessionResumption) "1" else "0"
            f["ech"] = p.echConfigList
            f["echOutbound"] = p.echOutbound
            f["vcn"] = p.verifyPeerCertByName
            f["pcs"] = p.pinnedCA256
            f["spx"] = p.spiderX
            f["pqv"] = p.mldsa65Verify
            f["allowInsecure"] = if (p.allowInsecure) "1" else "0"
            f["finalmask"] = p.finalMaskJson
            f["tut"] = p.tcpUserTimeout.takeIf { it > 0 }?.toString() ?: ""
        }
        "custom-outbound" -> {
            // 1.0.6 (PattNG P76): the outbound JSON as-written.
            f["outboundJson"] = p.customOutboundJson
        }
        "wg" -> {
            f["privateKey"] = p.id
            f["publicKey"] = p.wgPublicKey
            f["allowedIps"] = p.wgAllowedIps
            f["localAddress"] = p.wgAddress
            f["mtu"] = p.wgMtu
            // 1.0.5: pre-shared key + reserved — the parser and the
            // outbound already honoured them, but the editor had no
            // field for either, so an edit dropped them.
            f["preSharedKey"] = p.wgPresharedKey
            f["reserved"] = p.wgReserved
            // 1.0.8 (PattNG WireguardFmt): remote DNS + finalMask.
            f["remoteDNS"] = p.wgRemoteDns
            f["finalmask"] = p.finalMaskJson
            // 1.0.31 (AmneziaWG): split the canonical awg JSON
            // into the editor fields; empty for plain WireGuard.
            putAll(XrayConfig.Awg.toFields(p.wgAwg))
        }
    }
    return f
}

@Composable
private fun ManualConfigEditor(
    initialProto: String,
    initialFields: Map<String, String>,
    titleRes: Int,
    confirmRes: Int,
    allowProtoChange: Boolean,
    onSave: (String, String, (Boolean) -> Unit) -> Unit,
    onDismiss: () -> Unit
) {
    // 1.0.20: the remembers were unkeyed — reusing this dialog for
    // another profile kept server A's fields on screen for server B,
    // and switching protocol chips kept incompatible keys (a VLESS
    // Reality profile switched to Shadowsocks saved security=reality
    // on an SS link). Key on the inputs and clear incompatible keys
    // on a protocol change.
    var proto by remember(initialProto) { mutableStateOf(initialProto) }
    val fields = remember(initialProto, initialFields) {
        mutableStateMapOf<String, String>().apply { putAll(initialFields) }
    }
    var error by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var fetchingPin by remember { mutableStateOf(false) }

    fun f(key: String): String = fields[key].orEmpty()
    fun setF(key: String, v: String) { fields[key] = v }

    // 1.0.6 (PattNG P76): fetch the server's certificate pin with
    // a TLS handshake and write it into the pin field (Hysteria2,
    // and MASQUE — PattNG picks QUIC for both, Damavand's fetcher
    // is TCP-only, same cert on usual single-cert setups).
    fun fetchPin() {
        if (fetchingPin) return
        val host = f("addr").trim()
        val port = f("port").toIntOrNull() ?: 443
        // MASQUE has no sni field — its TLS SNI is the masque host.
        val sni = f("sni").trim().ifEmpty { f("host").trim() }
        fetchingPin = true
        scope.launch {
            val sha = withContext(Dispatchers.IO) {
                CertPinFetcher.fetchSha256(host, port, sni.ifEmpty { null })
            }
            fetchingPin = false
            if (sha != null) {
                setF("pcs", sha)
                AppNotificationManager.show(context.getString(R.string.manual_fetch_pin_ok))
            } else {
                AppNotificationManager.show(context.getString(R.string.manual_fetch_pin_fail))
            }
        }
    }

    // 3.2.19: each section opens by itself when it already holds a
    // non-default value (an edit of a link that set one), and stays
    // closed on a fresh add.
    var showTransport by remember {
        mutableStateOf(
            (f("security").isNotBlank() && f("security") != "tls") ||
                (f("net").isNotBlank() && f("net") != "tcp") ||
                f("sni").isNotBlank() || f("path").isNotBlank() || f("host").isNotBlank() ||
                f("flow").isNotBlank() || f("encryption").isNotBlank() ||
                // 1.0.20 (audit UI): a VMess profile with a
                // non-default scy opened with Transport closed,
                // hiding the set value.
                (f("vmessSecurity").isNotBlank() && f("vmessSecurity") != "auto") ||
                f("serviceName").isNotBlank() || f("authority").isNotBlank() ||
                f("mode").isNotBlank() || f("extra").isNotBlank() ||
                (f("headerType").isNotBlank() && f("headerType") != "none") ||
                f("kcpSeed").isNotBlank() || f("kcpMtu").isNotBlank() || f("kcpTti").isNotBlank() ||
                f("tut").isNotBlank()
        )
    }
    var showSecurity by remember {
        mutableStateOf(
            f("fp").isNotBlank() || f("allowInsecure") == "1" || f("alpn").isNotBlank() ||
                f("cs").isNotBlank() || f("cp").isNotBlank() || f("esr") == "1" ||
                f("pbk").isNotBlank() || f("sid").isNotBlank() ||
                f("spx").isNotBlank() || f("pqv").isNotBlank() || f("ech").isNotBlank() ||
                f("echOutbound").isNotBlank() || f("vcn").isNotBlank() || f("pcs").isNotBlank()
        )
    }
    var showEch by remember {
        mutableStateOf(
            f("ech").isNotBlank() || f("echOutbound").isNotBlank() ||
                f("vcn").isNotBlank() || f("pcs").isNotBlank()
        )
    }
    var showAdvanced by remember {
        mutableStateOf(
            // 1.0.20 (audit UI): buildManualLink always writes the
            // default 0.0.0.0/0,::/0 into WG links, so the bare
            // isNotBlank check auto-opened Advanced on every WG
            // re-edit — ignore the default value itself.
            (f("allowedIps").replace(" ", "").let { it.isNotBlank() && it != "0.0.0.0/0,::/0" }) ||
                f("localAddress").isNotBlank() || f("mtu").isNotBlank() ||
                f("preSharedKey").isNotBlank() || f("reserved").isNotBlank() ||
                f("remoteDNS").isNotBlank() ||
                // 1.0.31 (AmneziaWG): an imported Amnezia profile
                // re-opens with Advanced open, like the rest.
                XrayConfig.Awg.FIELD_KEYS.any { f(it).isNotBlank() } ||
                f("secretKey").isNotBlank() || f("publicKey").isNotBlank()
        )
    }
    // 1.0.5 (PattNG finalMask): the finalMask section opens by
    // itself when the profile already carries one.
    var showFinalMask by remember { mutableStateOf(f("finalmask").isNotBlank()) }

    val ctx = EditorCtx(
        f = ::f,
        setF = ::setF,
        showTransport = showTransport,
        onShowTransport = { showTransport = it },
        showSecurity = showSecurity,
        onShowSecurity = { showSecurity = it },
        showEch = showEch,
        onShowEch = { showEch = it },
        showAdvanced = showAdvanced,
        onShowAdvanced = { showAdvanced = it },
        showFinalMask = showFinalMask,
        onShowFinalMask = { showFinalMask = it },
        proto = proto,
        onFetchPin = if (proto == "hysteria2" || proto == "masque") ::fetchPin else null,
        fetchingPin = fetchingPin,
    )

    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = {
            Text(
                text = stringResource(titleRes),
                fontSize = 16.sp,
                fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                color = LiteColors.text,
                fontFamily = Vazirmatn
            )
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState())
            ) {
                // Protocol picker (add only — edit locks the protocol,
                // like PattNG's per-protocol edit screens).
                if (allowProtoChange) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        for (p in listOf(
                            "vless", "vmess", "trojan", "ss", "socks",
                            "http", "hysteria2", "wg", "masque",
                            "custom-outbound", "json"
                        )) {
                            ManualChip(
                                label = when (p) {
                                    "ss" -> "Shadowsocks"
                                    "wg" -> "WireGuard"
                                    "masque" -> "MASQUE"
                                    "custom-outbound" -> "Custom Outbound"
                                    "json" -> "JSON"
                                    else -> p.replaceFirstChar { it.uppercase() }
                                },
                                selected = proto == p,
                                // 1.0.20: switching protocol clears
                                // proto-incompatible keys (security /
                                // net / mode / flow / encryption), or
                                // a VLESS Reality profile switched to
                                // Shadowsocks saved security=reality.
                                onClick = {
                                    if (p != proto) {
                                        for (k in listOf(
                                            "security", "net", "mode", "flow",
                                            "encryption", "vmessSecurity",
                                        )) fields.remove(k)
                                        proto = p
                                    }
                                    error = false
                                }
                            )
                        }
                    }
                    Spacer(Modifier.height(16.dp))
                }
                if (proto == "json") {
                    ManualField(
                        labelRes = R.string.manual_name,
                        value = f("name"),
                        onValueChange = { setF("name", it) }
                    )
                    ManualField(
                        labelRes = R.string.manual_json,
                        value = f("json"),
                        onValueChange = { setF("json", it) },
                        singleLine = false,
                        minLines = 6
                    )
                    Text(
                        text = stringResource(R.string.manual_json_hint),
                        fontSize = 12.sp,
                        color = LiteColors.textSecondary,
                        fontFamily = Vazirmatn
                    )
                } else if (proto == "custom-outbound") {
                    // 1.0.6 (PattNG P76): one outbound JSON object —
                    // no address/port, those live inside the JSON.
                    ManualField(
                        labelRes = R.string.manual_name,
                        value = f("name"),
                        onValueChange = { setF("name", it) }
                    )
                    CustomOutboundEditor(ctx)
                } else {
                    ManualField(
                        labelRes = R.string.manual_name,
                        value = f("name"),
                        onValueChange = { setF("name", it) }
                    )
                    ManualField(
                        labelRes = R.string.manual_address,
                        value = f("addr"),
                        onValueChange = { setF("addr", it) }
                    )
                    ManualField(
                        labelRes = R.string.manual_port,
                        value = f("port"),
                        onValueChange = { setF("port", it) }
                    )
                    // 1.0.5: one editor per protocol (PattNG's
                    // ui/server/*) — the sections live in
                    // ui/screens/editors/*.
                    when (proto) {
                        "vless" -> VlessEditor(ctx)
                        "vmess" -> VmessEditor(ctx)
                        "trojan" -> TrojanEditor(ctx)
                        "ss" -> SsEditor(ctx)
                        "socks", "http" -> SocksHttpEditor(ctx)
                        "hysteria2" -> Hysteria2Editor(ctx)
                        "wg" -> WgEditor(ctx)
                        "masque" -> MasqueEditor(ctx)
                    }
                }
                // 1.0.20 (audit): a plaintext config used to save
                // with no warning anywhere — say so, plainly, before
                // the user saves it.
                // 1.0.20 (audit UI): an empty SS method is NOT
                // plaintext — the field displays and saves the
                // aes-256-gcm default, so a fresh add warned spuriously.
                val isPlaintext = (proto in setOf("vless", "vmess", "trojan") && f("security") == "none") ||
                    (proto == "ss" && f("method") == "none")
                if (isPlaintext) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = stringResource(R.string.manual_plaintext_warning),
                        fontSize = 12.sp,
                        color = LiteColors.amber,
                        fontFamily = Vazirmatn
                    )
                }
                if (error) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = stringResource(R.string.manual_invalid),
                        fontSize = 12.sp,
                        color = LiteColors.error,
                        fontFamily = Vazirmatn
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val link = buildManualLink(proto, fields.toMap()) ?: run {
                        error = true
                        return@TextButton
                    }
                    saving = true
                    onSave(f("name"), link) { ok ->
                        saving = false
                        if (ok) {
                            onDismiss()
                        } else {
                            error = true
                        }
                    }
                },
                enabled = !saving
            ) {
                Text(
                    text = stringResource(confirmRes),
                    fontSize = 14.sp,
                    fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                    color = LiteColors.text,
                    fontFamily = Vazirmatn
                )
            }
        },
        dismissButton = {
            TextButton(onClick = { if (!saving) onDismiss() }) {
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

private fun enc(s: String): String =
    URLEncoder.encode(s, "UTF-8").replace("+", "%20")

/** Build a share link from the editor fields; null when required fields are missing. */
private fun buildManualLink(proto: String, f: Map<String, String>): String? {
    val name = f["name"].orEmpty().trim()
    // A share link carries an IPv6 literal in brackets ("[2001:db8::1]:443").
    val rawAddr = f["addr"].orEmpty().trim().removePrefix("[").removeSuffix("]")
    val addr = if (':' in rawAddr) "[$rawAddr]" else rawAddr
    val port = f["port"].orEmpty().trim()
    // 1.0.20: a non-numeric / out-of-range port used to pass into
    // the link and only fail later at parse time.
    if (port.isNotEmpty() && port.toIntOrNull() !in 1..65535) return null
    // 1.0.20: invalid finalMask / MASQUE headers JSON was silently
    // dropped at emission — the user believed the value was set.
    // Reject it at save (the dialog shows its error state).
    val fmJson = f["finalmask"].orEmpty().trim()
    if (fmJson.isNotEmpty()) {
        try { JSONObject(fmJson) } catch (_: Exception) { return null }
    }
    if (proto == "masque") {
        val headersJson = f["headers"].orEmpty().trim()
        if (headersJson.isNotEmpty()) {
            try { JSONObject(headersJson) } catch (_: Exception) { return null }
        }
    }
    // 1.0.28 (audit-1027): values the emitter used to drop silently —
    // reject at save (the dialog shows its error state).
    if (proto == "vless" && !XrayConfig.isValidVlessEncryption(f["encryption"].orEmpty())) return null
    val xhttpNet = f["net"].orEmpty()
    if ((xhttpNet == "xhttp" || xhttpNet == "splithttp") && !XrayConfig.isValidXhttpExtra(f["extra"].orEmpty())) return null
    if (proto == "wg") {
        if (!XrayConfig.isValidWgReserved(f["reserved"].orEmpty())) return null
        if (!XrayConfig.isValidWgMtu(f["mtu"].orEmpty())) return null
        // 1.0.31 (AmneziaWG): the core rejects Jc > 32, Jmin >
        // Jmax, Jmax > 1280, S1–S4 > 1280 and overlapping H ranges
        // — refuse at save (the dialog shows its error state)
        // instead of dropping them silently at emission.
        if (!XrayConfig.isValidWgAwg(XrayConfig.Awg.fromFields { f[it].orEmpty() })) return null
    }
    if (proto == "masque" && !XrayConfig.isValidMasqueHeaders(f["headers"].orEmpty())) return null
    // 1.0.20 (audit): Hysteria2 bandwidth / hopping used to be
    // silently dropped when unparseable (a bare number, "abc",
    // a reversed range) — the user thought the value was saved.
    // These validate; buildManualLink returns null (error) on bad.
    //
    // A bare number in this field means Mbps: the field is labelled
    // "(e.g. 100Mbps)" and loads as "N Mbps" from a link, but
    // toMbpsInt() reads a bare number as bits/s — "100" would save
    // as 1 Mbps. Normalise it before converting, in both places.
    fun normalizeBandwidth(value: String): String {
        val v = value.trim()
        return if (v.matches(Regex("""\d+(\.\d+)?"""))) "$v Mbps" else v
    }

    fun isValidBandwidth(value: String): Boolean {
        val v = normalizeBandwidth(value)
        if (v.isEmpty()) return true
        return Regex("""\d+(\.\d+)?\s*(Kbps|Mbps|Gbps|KBps|MBps|GBps|Kbit|Mbit|Gbit)?""", RegexOption.IGNORE_CASE)
            .matches(v) && XrayConfig.Hy2Tuning.toMbpsInt(v) > 0
    }

    fun isValidHopPorts(value: String): Boolean {
        val v = value.trim()
        if (v.isEmpty()) return true
        return v.split(',').all { part ->
            val p = part.trim()
            if ('-' in p) {
                val (a, b) = p.split('-', limit = 2).map { it.toIntOrNull() ?: return false }
                a in 1..65535 && b in 1..65535 && a <= b
            } else {
                (p.toIntOrNull() ?: return false) in 1..65535
            }
        }
    }

    fun isValidHopInterval(value: String): Boolean {
        val v = value.trim()
        if (v.isEmpty()) return true
        // 1.0.20 (audit UI): the field filter allows '-' and
        // Hy2Tuning.hopInterval parses start-end ranges, but this
        // validator accepted only a single int — an imported
        // hopinterval=5-60 profile could never be re-saved.
        val single = v.toIntOrNull()
        if (single != null) return single > 0
        val parts = v.split('-')
        if (parts.size != 2) return false
        val start = parts[0].trim().toIntOrNull() ?: return false
        val end = parts[1].trim().toIntOrNull() ?: return false
        return start > 0 && end > 0 && start <= end
    }

    val frag = if (name.isEmpty()) "" else "#" + enc(name)
    fun query(vararg pairs: Pair<String, String>): String {
        val q = pairs.filter { it.second.isNotEmpty() }
            .joinToString("&") { "${it.first}=${enc(it.second)}" }
        return if (q.isEmpty()) "" else "?$q"
    }
    // 1.0.5: KCP params only ride on KCP links; the TCP header type
    // only on TCP/KCP links.
    val net = f["net"].orEmpty().ifEmpty { "tcp" }
    val headerType = if (net == "tcp" || net == "kcp") {
        f["headerType"].orEmpty().takeIf { it != "none" }.orEmpty()
    } else ""
    val kcpParams: List<Pair<String, String>> = if (net == "kcp") {
        listOf(
            "seed" to f["kcpSeed"].orEmpty(),
            // 1.0.8: PattNG reads `mtu`/`tti` (FmtBase) — the old
            // `kcpMtu`/`kcpTti` keys lost non-default values on a
            // PattNG import (our parser reads both).
            "mtu" to f["kcpMtu"].orEmpty(),
            "tti" to f["kcpTti"].orEmpty(),
        )
    } else emptyList()
    return when (proto) {
        "vless" -> {
            val uuid = f["uuid"].orEmpty().trim()
            if (uuid.isEmpty() || addr.isEmpty() || port.isEmpty()) return null
            "vless://$uuid@$addr:$port" + query(
                "security" to f["security"].orEmpty().ifEmpty { "tls" },
                "sni" to f["sni"].orEmpty(),
                "type" to net,
                "path" to f["path"].orEmpty(),
                "host" to f["host"].orEmpty(),
                // 3.2.7 (PattNG share link): fingerprint, allow-insecure,
                // ALPN, cipher suites, Reality key/id, flow.
                // 3.2.9 (the rest): ECH, ECH outbound, verify-by-name,
                // pinned CA, spiderX, ML-DSA verify.
                // 1.0.5: KCP (headerType/seed/mtu/tti), finalMask,
                // encryption.
                "fp" to f["fp"].orEmpty(),
                "allowInsecure" to if (f["allowInsecure"] == "1") "1" else "",
                "alpn" to f["alpn"].orEmpty(),
                "cs" to f["cs"].orEmpty(),
                "pbk" to f["pbk"].orEmpty(),
                "sid" to f["sid"].orEmpty(),
                "flow" to f["flow"].orEmpty(),
                "ech" to f["ech"].orEmpty(),
                "echOutbound" to f["echOutbound"].orEmpty(),
                "vcn" to f["vcn"].orEmpty(),
                "pcs" to f["pcs"].orEmpty(),
                "spx" to f["spx"].orEmpty(),
                "pqv" to f["pqv"].orEmpty(),
                "headerType" to headerType,
                *kcpParams.toTypedArray(),
                "finalmask" to f["finalmask"].orEmpty(),
                "encryption" to f["encryption"].orEmpty(),
                // 1.0.8 (PattNG FmtBase): gRPC service name +
                // authority, and one `mode` param — the gRPC mode
                // when grpc, the XHTTP mode when xhttp — + extra.
                "serviceName" to f["serviceName"].orEmpty(),
                "authority" to f["authority"].orEmpty(),
                "mode" to if (net == "grpc" || net == "xhttp" || net == "splithttp") f["mode"].orEmpty() else "",
                "extra" to if (net == "xhttp" || net == "splithttp") f["extra"].orEmpty() else "",
                // 1.0.6 (PattNG P76): cp/esr/tut.
                "cp" to f["cp"].orEmpty(),
                "esr" to if (f["esr"] == "1") "1" else "",
                "tut" to f["tut"].orEmpty(),
            ) + frag
        }
        "vmess" -> {
            val uuid = f["uuid"].orEmpty().trim()
            if (uuid.isEmpty() || addr.isEmpty() || port.isEmpty()) return null
            val j = JSONObject().apply {
                put("v", "2")
                put("ps", name.ifEmpty { "$addr:$port" })
                put("add", rawAddr) // VMess JSON: the bare address
                put("port", port)
                put("id", uuid)
                put("aid", "0")
                put("scy", f["vmessSecurity"].orEmpty().ifEmpty { "auto" })
                put("net", net)
                // 1.0.5: the header type rides in "type" (the old code
                // hardcoded "none", so a TCP+HTTP or KCP header was
                // lost on save); KCP tuning + finalMask ride too.
                // 1.0.8 (PattNG VmessFmt): for gRPC `type` is the mode,
                // `path` the service name, `host` the authority; for
                // KCP `path` is the seed; XHTTP mode/extra ride
                // Damavand-only `mode`/`extra` keys.
                put("type", if (net == "grpc") f["mode"].orEmpty() else headerType.ifEmpty { "none" })
                put("host", if (net == "grpc") f["authority"].orEmpty() else f["host"].orEmpty())
                put("path", when (net) {
                    "grpc" -> f["serviceName"].orEmpty()
                    "kcp" -> f["kcpSeed"].orEmpty()
                    else -> f["path"].orEmpty()
                })
                if (net == "xhttp" || net == "splithttp") {
                    if (f["mode"].orEmpty().isNotEmpty()) put("mode", f["mode"].orEmpty())
                    if (f["extra"].orEmpty().isNotEmpty()) put("extra", f["extra"].orEmpty())
                }
                put("tls", f["security"].orEmpty().ifEmpty { "tls" })
                put("sni", f["sni"].orEmpty())
                // 3.2.7: fingerprint + ALPN ride in the VMess JSON too.
                // 3.2.9: ECH + pinning + ML-DSA + spiderX ride too.
                put("fp", f["fp"].orEmpty())
                put("alpn", f["alpn"].orEmpty())
                // 1.0.20: cs was shown in the editor but never written
                // (unlike vless/trojan/ss).
                put("cs", f["cs"].orEmpty())
                put("ech", f["ech"].orEmpty())
                put("echOutbound", f["echOutbound"].orEmpty())
                put("vcn", f["vcn"].orEmpty())
                put("pcs", f["pcs"].orEmpty())
                put("pqv", f["pqv"].orEmpty())
                put("spx", f["spx"].orEmpty())
                // 1.0.6 (PattNG P76, VmessFmt): cp/esr/tut ride the
                // VMess JSON too.
                put("cp", f["cp"].orEmpty())
                if (f["esr"] == "1") put("esr", "1")
                f["tut"].orEmpty().toIntOrNull()?.takeIf { it > 0 }?.let { put("tut", it) }
                if (net == "kcp") {
                    put("seed", f["kcpSeed"].orEmpty())
                    put("kcpMtu", f["kcpMtu"].orEmpty())
                    put("kcpTti", f["kcpTti"].orEmpty())
                }
                put("finalMask", f["finalmask"].orEmpty())
            }
            "vmess://" + Base64.encodeToString(
                j.toString().toByteArray(Charsets.UTF_8),
                Base64.NO_WRAP
            ) + frag
        }
        "trojan" -> {
            val pass = f["password"].orEmpty().trim()
            if (pass.isEmpty() || addr.isEmpty() || port.isEmpty()) return null
            // Userinfo is percent-encoded (the parser decodes it).
            "trojan://${enc(pass)}@$addr:$port" + query(
                "security" to f["security"].orEmpty().ifEmpty { "tls" },
                "sni" to f["sni"].orEmpty(),
                // 1.0.8 (PattNG ServerTrojanActivity): the transport —
                // without it an edited Trojan-WS/gRPC/XHTTP link
                // rebuilt as plain TCP Trojan.
                "type" to net,
                "path" to f["path"].orEmpty(),
                "host" to f["host"].orEmpty(),
                "serviceName" to f["serviceName"].orEmpty(),
                "authority" to f["authority"].orEmpty(),
                "mode" to if (net == "grpc" || net == "xhttp" || net == "splithttp") f["mode"].orEmpty() else "",
                "extra" to if (net == "xhttp" || net == "splithttp") f["extra"].orEmpty() else "",
                "headerType" to headerType,
                *kcpParams.toTypedArray(),
                // 3.2.7 (PattNG share link). 3.2.9 (the rest).
                "fp" to f["fp"].orEmpty(),
                "allowInsecure" to if (f["allowInsecure"] == "1") "1" else "",
                "alpn" to f["alpn"].orEmpty(),
                "cs" to f["cs"].orEmpty(),
                "pbk" to f["pbk"].orEmpty(),
                "sid" to f["sid"].orEmpty(),
                "ech" to f["ech"].orEmpty(),
                "echOutbound" to f["echOutbound"].orEmpty(),
                "vcn" to f["vcn"].orEmpty(),
                "pcs" to f["pcs"].orEmpty(),
                "spx" to f["spx"].orEmpty(),
                "pqv" to f["pqv"].orEmpty(),
                // 1.0.5: finalMask.
                "finalmask" to f["finalmask"].orEmpty(),
                // 1.0.6 (PattNG P76): cp/esr/tut.
                "cp" to f["cp"].orEmpty(),
                "esr" to if (f["esr"] == "1") "1" else "",
                "tut" to f["tut"].orEmpty(),
            ) + frag
        }
        "ss" -> {
            val pass = f["password"].orEmpty()
            val method = f["method"].orEmpty().ifEmpty { "aes-256-gcm" }
            if (pass.isEmpty() || addr.isEmpty() || port.isEmpty()) return null
            val raw = "$method:$pass@$addr:$port"
            "ss://" + Base64.encodeToString(
                raw.toByteArray(Charsets.UTF_8),
                Base64.URL_SAFE or Base64.NO_WRAP
            ) + query(
                // 1.0.8 (PattNG ServerShadowsocksActivity): the
                // transport + the TLS fields ride the query — without
                // them an SS-over-WS link rebuilt as plaintext TCP.
                "type" to net,
                "path" to f["path"].orEmpty(),
                "host" to f["host"].orEmpty(),
                "security" to f["security"].orEmpty(),
                "sni" to f["sni"].orEmpty(),
                "serviceName" to f["serviceName"].orEmpty(),
                "authority" to f["authority"].orEmpty(),
                "mode" to if (net == "grpc" || net == "xhttp" || net == "splithttp") f["mode"].orEmpty() else "",
                "extra" to if (net == "xhttp" || net == "splithttp") f["extra"].orEmpty() else "",
                "fp" to f["fp"].orEmpty(),
                "allowInsecure" to if (f["allowInsecure"] == "1") "1" else "",
                "alpn" to f["alpn"].orEmpty(),
                "cs" to f["cs"].orEmpty(),
                "pbk" to f["pbk"].orEmpty(),
                "sid" to f["sid"].orEmpty(),
                "ech" to f["ech"].orEmpty(),
                "echOutbound" to f["echOutbound"].orEmpty(),
                "vcn" to f["vcn"].orEmpty(),
                "pcs" to f["pcs"].orEmpty(),
                "spx" to f["spx"].orEmpty(),
                "pqv" to f["pqv"].orEmpty(),
                "headerType" to headerType,
                *kcpParams.toTypedArray(),
                "cp" to f["cp"].orEmpty(),
                "esr" to if (f["esr"] == "1") "1" else "",
                // 1.0.5: finalMask rides as a query param (the
                // parser reads it; other clients ignore it).
                "finalmask" to f["finalmask"].orEmpty(),
                // 1.0.6 (PattNG P76): TCP user timeout.
                "tut" to f["tut"].orEmpty(),
            ) + frag
        }
        "socks", "http" -> {
            val user = f["username"].orEmpty().trim()
            val pass = f["password"].orEmpty()
            if (addr.isEmpty() || port.isEmpty()) return null
            // 1.0.20 (audit UI): a password typed without a username
            // used to be silently discarded (auth = ""), so the saved
            // link carried no auth at all. Refuse the save instead —
            // the dialog shows the generic invalid error — rather
            // than save a config that cannot authenticate.
            if (user.isEmpty() && pass.isNotEmpty()) return null
            val auth = if (user.isEmpty()) "" else "${enc(user)}:${enc(pass)}@"
            // 1.0.6 (PattNG P76, fbc3b76a): finalMask + TCP timeout
            // ride as query params (the parser reads them; other
            // clients ignore them).
            "$proto://$auth$addr:$port" + query(
                "finalmask" to f["finalmask"].orEmpty(),
                "tut" to f["tut"].orEmpty(),
            ) + frag
        }
        "hysteria2" -> {
            val pass = f["password"].orEmpty().trim()
            if (pass.isEmpty() || addr.isEmpty() || port.isEmpty()) return null
            // 1.0.20 (audit): unparseable bandwidth / hop values were
            // silently dropped on save — reject them here instead.
            if (!isValidBandwidth(f["brutalUp"].orEmpty())) return null
            if (!isValidBandwidth(f["brutalDown"].orEmpty())) return null
            if (!isValidHopPorts(f["hopPorts"].orEmpty())) return null
            if (!isValidHopInterval(f["hopInterval"].orEmpty())) return null
            "hysteria2://${enc(pass)}@$addr:$port" + query(
                "sni" to f["sni"].orEmpty(),
                "insecure" to f["insecure"].orEmpty(),
                // 1.0.2 (PattNG Hysteria2Fmt): obfs=salamander is
                // written only when an obfs password is set; query()
                // drops the empty pairs either way. 1.0.6 (P76):
                // gecko when the type is gecko or the packet sizes
                // are set (the outbound rule).
                "obfs" to when {
                    f["obfsPassword"].orEmpty().isEmpty() -> ""
                    f["obfs"] == "gecko" || f["minPacketSize"].orEmpty().isNotBlank() ||
                        f["maxPacketSize"].orEmpty().isNotBlank() -> "gecko"
                    else -> "salamander"
                },
                "obfs-password" to f["obfsPassword"].orEmpty(),
                "minPacketSize" to f["minPacketSize"].orEmpty(),
                "maxPacketSize" to f["maxPacketSize"].orEmpty(),
                // 3.2.9 (PattNG): ECH + pinning ride on Hysteria2 too.
                "ech" to f["ech"].orEmpty(),
                "echOutbound" to f["echOutbound"].orEmpty(),
                "vcn" to f["vcn"].orEmpty(),
                "pcs" to f["pcs"].orEmpty(),
                // 1.0.20: cp/esr/alpn ride the Hy2 tlsSettings too.
                "cp" to f["cp"].orEmpty(),
                "esr" to if (f["esr"] == "1") "1" else "",
                "alpn" to f["alpn"].orEmpty(),
                // 1.0.5: finalMask.
                "finalmask" to f["finalmask"].orEmpty(),
                // 1.0.8 (slice 5): port hopping rides `mport`
                // (PattNG Hysteria2Fmt); the hop interval rides
                // `hopinterval`. Bandwidth rides integer-Mbps
                // `upmbps`/`downmbps` (the hysteria2 URI standard);
                // the editor string is normalized to whole Mbps so
                // the link round-trips exactly (sub-Mbps values
                // become 1 Mbps on save).
                "mport" to f["hopPorts"].orEmpty(),
                "hopinterval" to f["hopInterval"].orEmpty(),
                "upmbps" to (XrayConfig.Hy2Tuning.toMbpsInt(normalizeBandwidth(f["brutalUp"].orEmpty())).takeIf { it > 0 }?.toString() ?: ""),
                "downmbps" to (XrayConfig.Hy2Tuning.toMbpsInt(normalizeBandwidth(f["brutalDown"].orEmpty())).takeIf { it > 0 }?.toString() ?: ""),
            ) + frag
        }
        "wg" -> {
            val priv = f["privateKey"].orEmpty().trim()
            val pub = f["publicKey"].orEmpty().trim()
            if (priv.isEmpty() || pub.isEmpty() || addr.isEmpty() || port.isEmpty()) return null
            "wg://${enc(priv)}@$addr:$port" + query(
                "publicKey" to pub,
                "allowedIPs" to f["allowedIps"].orEmpty().ifEmpty { "0.0.0.0/0,::/0" },
                "address" to f["localAddress"].orEmpty(),
                "mtu" to f["mtu"].orEmpty(),
                // 1.0.5: pre-shared key + reserved.
                "presharedKey" to f["preSharedKey"].orEmpty(),
                "reserved" to f["reserved"].orEmpty(),
                // 1.0.8 (PattNG WireguardFmt): remote DNS + finalMask.
                "dns" to f["remoteDNS"].orEmpty(),
                // 1.0.31 (AmneziaWG): individual params, the Amnezia
                // wg-conf key names — the parser reads these (or one
                // `awg` JSON-object param on imported links).
                "jc" to f["awgJc"].orEmpty(),
                "jmin" to f["awgJmin"].orEmpty(),
                "jmax" to f["awgJmax"].orEmpty(),
                "s1" to f["awgS1"].orEmpty(),
                "s2" to f["awgS2"].orEmpty(),
                "s3" to f["awgS3"].orEmpty(),
                "s4" to f["awgS4"].orEmpty(),
                "h1" to f["awgH1"].orEmpty(),
                "h2" to f["awgH2"].orEmpty(),
                "h3" to f["awgH3"].orEmpty(),
                "h4" to f["awgH4"].orEmpty(),
                "finalmask" to f["finalmask"].orEmpty(),
            ) + frag
        }
        "masque" -> {
            // 1.0.6 (PattNG P76, MasqueFmt): the WARP private key
            // is the userinfo; a profile without WARP keys has no
            // userinfo at all. alpn is h3 unless h2 is chosen.
            if (addr.isEmpty() || port.isEmpty()) return null
            val secret = f["secretKey"].orEmpty().trim()
            val userinfo = if (secret.isEmpty()) "" else "${enc(secret)}@"
            "masque://$userinfo$addr:$port" + query(
                "alpn" to f["alpn"].orEmpty().ifEmpty { "h3" },
                "host" to f["host"].orEmpty(),
                "path" to f["path"].orEmpty(),
                "headers" to f["headers"].orEmpty(),
                "publickey" to f["publicKey"].orEmpty(),
                "address" to f["localAddress"].orEmpty(),
                "dns" to f["remoteDNS"].orEmpty(),
                "cp" to f["cp"].orEmpty(),
                "esr" to if (f["esr"] == "1") "1" else "",
                "tut" to f["tut"].orEmpty(),
                // 1.0.20: fp/cs/ECH/pinning were editable but dropped
                // on save — an h2 MASQUE link with a pinned CA
                // silently unpinned itself.
                "fp" to f["fp"].orEmpty(),
                "cs" to f["cs"].orEmpty(),
                "allowInsecure" to if (f["allowInsecure"] == "1") "1" else "",
                "ech" to f["ech"].orEmpty(),
                "echOutbound" to f["echOutbound"].orEmpty(),
                "vcn" to f["vcn"].orEmpty(),
                "pcs" to f["pcs"].orEmpty(),
                "spx" to f["spx"].orEmpty(),
                "pqv" to f["pqv"].orEmpty(),
                "finalmask" to f["finalmask"].orEmpty(),
            ) + frag
        }
        "custom-outbound" -> {
            // 1.0.6 (PattNG P76, CustomOutboundFmt): one outbound
            // JSON object, base64url — validated by JSON parse only,
            // like PattNG (no required keys).
            val json = f["outboundJson"].orEmpty().trim()
            if (!json.startsWith("{")) return null
            try {
                JSONObject(json)
            } catch (_: Exception) {
                return null
            }
            "custom-outbound://" + Base64.encodeToString(
                json.toByteArray(Charsets.UTF_8),
                Base64.URL_SAFE or Base64.NO_WRAP
            ) + frag
        }
        "json" -> {
            val json = f["json"].orEmpty().trim()
            if (!json.startsWith("{")) return null
            // 1.0.16 (audit UI-17): the old check was only startsWith
            // "{" — malformed JSON was accepted and the profile could
            // never connect. Validate like "custom-outbound" above.
            try {
                JSONObject(json)
            } catch (_: Exception) {
                return null
            }
            "custom://" + Base64.encodeToString(
                json.toByteArray(Charsets.UTF_8),
                Base64.URL_SAFE or Base64.NO_WRAP
            ) + frag
        }
        else -> null
    }
}
