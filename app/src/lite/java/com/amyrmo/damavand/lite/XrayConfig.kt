package com.amyrmo.damavand.lite

import android.util.Base64
import com.amyrmo.damavand.lite.aether.AetherArgs
import com.amyrmo.damavand.lite.aether.AetherCore
import com.amyrmo.damavand.lite.aether.AetherExit
import com.amyrmo.damavand.lite.aether.AetherSettings
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.json.JSONObject
import java.util.Locale

/**
 * Parses vless/vmess/trojan/ss share links and builds the minimal Xray
 * JSON the app needs: one SOCKS inbound on localhost + proxy
 * outbound(s). Chains link the hops with sockopt.dialerProxy, exactly
 * the way PattNG does (CoreConfigManager.handleProxyChainResolvedOutbound):
 * the first outbound in the array carries the traffic (the exit), and
 * each hop dials its server through the next hop toward the entry.
 * No rulesets beyond the private-range / torrent / ads-geo rules.
 *
 * 3.1.0 (PattNG): [XraySettings] carries the connection settings the
 * user can change in Settings — MUX, sniffing, fragment, DNS servers
 * and the routing mode + custom rules.
 */
object XrayConfig {

    /**
     * Rust variant: this tree emits configs for the xray-rust core
     * (0.10.1) only — never for the Go core. The RUST_CORE branches
     * below are the sanitizer rules from the amng_xray_rust_config
     * skill: fields the rust checker rejects are not emitted here,
     * so a config that builds is a config the core accepts.
     */
    internal const val RUST_CORE = true

    /** Connection settings snapshot (defaults = the 3.0.0 behaviour). */
    data class XraySettings(
        val muxEnabled: Boolean = false,
        val sniffingEnabled: Boolean = true,
        val fragmentEnabled: Boolean = false,
        val dnsServers: List<String> = listOf("8.8.8.8", "1.1.1.1"),
        val routingMode: String = "bypass_lan", // global | bypass_lan | bypass_ir | bypass_lan_ir (custom = legacy, behaves like bypass_lan)
        val customRules: List<RoutingRule> = emptyList(),
        // 3.2.0 (PattNG parity). Rust variant default 1082: Damavand
        // (Go core) listens on 1080, and the two apps install side by
        // side — sharing the port fails the rust core at startup with
        // "Address already in use" whenever Damavand's service is
        // alive (seen on-device 1.0.0).
        val socksPort: Int = if (RUST_CORE) 1082 else 1080,
        val socksUser: String = "",
        val socksPass: String = "",
        val socksUdp: Boolean = true,
        val socksShareLan: Boolean = false,
        val httpProxyEnabled: Boolean = false,
        val fakeDnsEnabled: Boolean = false,
        val routeOnly: Boolean = false,
        // 1.0.5 (ZedSecure): ads blocking is opt-in; default true
        // preserves the previous always-on behaviour.
        val blockAds: Boolean = true,
        val coreLogLevel: String = "warning",
        val domainStrategy: String = "IPIfNonMatch",
        val muxConcurrency: Int = 8,
        val muxXudpConcurrency: Int = 8,
        val muxXudpQuic: Boolean = false,
        val domesticDns: String = "",
        val dnsHosts: Map<String, String> = emptyMap(),
        val mtu: Int = 1500,
        val ifaceAddr: String = "10.8.0.2",
        // 3.2.11 (PattNG full parity): IPv6 on by default — gates the
        // WireGuard IPv6 addresses/allowed-IPs and the tun's IPv6 side.
        val ipv6Enabled: Boolean = true,
        // 3.2.9 (PattNG, the rest): Xray-tun mode (no HEV — the core
        // reads the VPN fd itself) and the local-proxy switch. The
        // SOCKS/HTTP inbounds exist only when localProxyEnabled.
        val tunMode: Boolean = false,
        val localProxyEnabled: Boolean = true,
        // 3.2.0: Xray writes its error log here (shown in Logs).
        val errorLogPath: String = "",
    )

    data class Parsed(
        val proto: String,
        val addr: String,
        val port: Int,
        val id: String,
        val net: String,
        val tls: String,
        val sni: String,
        val path: String,
        val host: String,
        val flow: String,
        val serviceName: String,
        // 1.0.8 (PattNG FmtBase): the gRPC authority, a separate link
        // param from host — the gRPC server name the core dials.
        val authority: String = "",
        val alpn: String,
        // 3.2.16 (#52): TCP header type (e.g. "http") from the link.
        val headerType: String = "",
        // 1.0.1.2 (#109): XHTTP mode + extra from the link (PattNG's
        // xhttpMode/xhttpExtra). The old code hardcoded mode "auto"
        // and dropped extra entirely.
        val xhttpMode: String = "",
        val xhttpExtra: String = "",
        // 1.0.1.2 (#110): gRPC mode from the link (PattNG's mode) —
        // multiMode is true only when it is "multi".
        val grpcMode: String = "",
        // 3.2.7 (PattNG parity): TLS/Reality extras, read from the link
        // exactly like PattNG's FmtBase (fp, insecure/allowInsecure,
        // cs, pbk, sid, spx) and honoured in streamSettings below.
        val fp: String = "",
        val allowInsecure: Boolean = false,
        val cipherSuites: String = "",
        val realityPublicKey: String = "",
        val realityShortId: String = "",
        val spiderX: String = "",
        // 3.2.9 (PattNG parity, the rest): ECH + pinning extras, read
        // exactly like PattNG's FmtBase (ech, echOutbound, vcn, pcs,
        // pqv) and honoured in streamSettings below.
        val echConfigList: String = "",
        val echOutbound: String = "",
        val verifyPeerCertByName: String = "",
        val pinnedCA256: String = "",
        val mldsa65Verify: String = "",
        // 3.2.0 (PattNG): WireGuard / Hysteria2 / custom-JSON extras.
        val wgPublicKey: String = "",
        val wgPresharedKey: String = "",
        val wgAllowedIps: String = "",
        val wgAddress: String = "",
        val wgMtu: String = "",
        val wgReserved: String = "",
        // 1.0.8 (PattNG WireguardFmt): remote DNS — bare IP literals,
        // comma-separated, no default (absent = the core default).
        val wgRemoteDns: String = "",
        // 1.0.31 (AmneziaWG, DMcore 0.11.3): the AmneziaWG 3.1
        // framing of a WireGuard profile, as the canonical `awg`
        // JSON object text (keys Jc/Jmin/Jmax/S1–S4/H1–H4; numbers,
        // or "lo-hi" range strings for H1–H4). Empty = plain
        // WireGuard. Parsed from the link (individual jc/jmin/…/
        // h1–h4 query params or one `awg` JSON-object param) and
        // emitted verbatim as settings.awg — see [Awg].
        val wgAwg: String = "",
        val hyInsecure: String = "",
        // 1.0.2 (PattNG Hysteria2Fmt): the salamander obfs password
        // (obfs-password query param). Without it the obfs layer of
        // a Hysteria2 link can never authenticate.
        val obfsPassword: String = "",
        // 1.0.1.18 (M7): VLESS Encryption value from the link (e.g.
        // the mlkem768 strings 3x-ui writes after Generate).
        val encryption: String = "",
        val customJson: String = "",
        // 1.0.5 (PattNG KCP): KCP tuning from the link/editor —
        // PattNG's KcpSettingsBean (mtu/tti from the profile, the
        // rest defaults) + the KCP seed, which becomes the
        // mkcp-legacy mask's value (empty = no seed).
        val kcpMtu: String = "",
        val kcpTti: String = "",
        val kcpSeed: String = "",
        // 1.0.5 (PattNG finalMask): the profile's hand-written
        // finalMask JSON (fragment/noise/quicParams), emitted
        // verbatim — it replaces any generated mask, like PattNG's
        // CoreOutboundBuilder (generated masks are overwritten).
        val finalMaskJson: String = "",
        // 1.0.5 (PattNG VMess): the VMess security ("scy") — the old
        // code hardcoded "auto" in the outbound.
        val vmessSecurity: String = "auto",
        // 1.0.6 (PattNG P76): TLS curve preferences (comma-separated,
        // like cipherSuites) + session resumption (only emitted when
        // true); TCP user timeout in ms (0 = unset); Hysteria2 gecko
        // obfs (obfs + packet-size range — the mask type stays
        // "salamander", the range makes it gecko).
        val curvePreferences: String = "",
        val enableSessionResumption: Boolean = false,
        val tcpUserTimeout: Int = 0,
        val hyObfs: String = "",
        val hyMinPacketSize: String = "",
        val hyMaxPacketSize: String = "",
        // 1.0.8 (slice 5, PattNG Hysteria2 bandwidth + port hopping):
        // brutalUp/Down are Bandwidth strings ("100Mbps" — the fork
        // parses number+unit, /8 to bytes/s, min 65536 B/s); hop
        // ports are the `mport` value, the hop interval "30" or
        // "5-60" (PattNG's portHopping / portHoppingInterval).
        val hyBrutalUp: String = "",
        val hyBrutalDown: String = "",
        val hyHopPorts: String = "",
        val hyHopInterval: String = "",
        // 1.0.6 (PattNG P76 MASQUE): WARP public key (the private key
        // is the link userinfo, i.e. Parsed.id), local address list,
        // remote DNS list, request headers JSON. host/path ride the
        // shared fields.
        val masqueWarpPublicKey: String = "",
        val masqueLocalAddress: String = "",
        val masqueRemoteDns: String = "",
        val masqueHeaders: String = "",
        // 1.0.6 (PattNG P76 Custom Outbound): one outbound JSON
        // object, stored as-written (not the whole config — that is
        // the "custom" proto).
        val customOutboundJson: String = "",
    )

    /**
     * 1.0.6 (PattNG P76, core/TcpUserTimeoutRule.kt — copied verbatim
     * in shape, adapted to Damavand's Parsed): sockopt.tcpUserTimeout
     * (ms, > 0) applies only to TCP connections. A stored value that
     * does not apply is kept on the profile, unused — never stripped.
     */
    internal object TcpUserTimeoutRule {
        fun applies(proto: String, net: String, tls: String, alpn: String): Boolean = when (proto) {
            "socks", "http" -> true
            "masque" -> alpn.trim() == "h2"
            "vmess", "vless", "ss", "trojan" -> when (net.lowercase()) {
                "kcp" -> false
                "xhttp", "splithttp" -> !(tls == "tls" && alpn.split(",").map { it.trim() } == listOf("h3"))
                else -> true
            }
            else -> false // WireGuard, Hysteria2 (UDP), custom, …
        }

        fun applies(p: Parsed): Boolean = applies(p.proto, p.net, p.tls, p.alpn)

        fun valueOf(p: Parsed): Int? = p.tcpUserTimeout.takeIf { it > 0 && applies(p) }

        fun parse(text: String?): Int? = text?.trim()?.toIntOrNull()?.takeIf { it > 0 }
    }

    /**
     * 1.0.8 (slice 5, Hysteria2 bandwidth + port hopping) — the fork
     * mapping, verified against CluvexStudio/Xray-core @ 7b4c3ceb1534:
     *
     * Bandwidth: `finalmask.quicParams.brutalUp/brutalDown` are
     * Bandwidth strings (infra/conf/transport_method.go: `type
     * Bandwidth string`, Bps()): a number + a unit in {"", b, bps,
     * k, kb, kbps, m, mb, mbps, g, gb, gbps, t, tb, tbps}; the value
     * is in BITS (multiplier is bytes, then /8), empty = unset, and
     * a set value must be >= 65536 bytes/s or the fork rejects the
     * whole config. A bare number ("100") parses as bytes -> 12 B/s
     * -> rejected: the unit is mandatory in practice. PattNG sets
     * congestion "brutal" when either side is set (its dialer
     * defaults to brutal anyway).
     *
     * Port hopping: PattNG's `quicParams.udpHop` does NOT exist in
     * this fork (QuicParamsConfig has no such field — Go's JSON
     * decoder drops it silently), so the hop is translated to the
     * fork's finalmask UDP mask `udphop`
     * (infra/conf/transport_finalmask.go UDPHop + transport/internet/
     * finalmask/udphop): settings {mode, interval{from,to},
     * remoteIPs, remotePorts}. Mode "intervalRemote" is the classic
     * Hysteria2 hop — the client re-dials a random port from the
     * range every interval (conn.go: Remote picks a random remote
     * port at dial + hop() every random [min,max] interval).
     * remoteIPs is omitted: the profile's server address stands.
     * remotePorts is a PortList string ("1000-2000,3000" —
     * PortList.UnmarshalJSON splits on commas, each item an int or
     * a "from-to" range). Interval follows PattNG's
     * CoreOutboundBuilder normalization: a single int (min 5, else
     * 30) or a "start-end" range (both clamped to >= 5, end >=
     * start); default 30/30.
     *
     * Hop fields only work against a server that hops the same
     * ports — on a normal Hysteria2 server the client starts
     * dialing dead ports after the first hop and the connection
     * dies. Leave them empty unless the server hops.
     */
    internal object Hy2Tuning {
        /** Bytes/s for a Bandwidth string, or 0 when blank/invalid. */
        fun bandwidthBps(value: String): Long {
            val s = value.trim().lowercase()
            if (s.isEmpty()) return 0
            var idx = s.length
            for (i in s.indices) {
                val c = s[i]
                if ((c < '0' || c > '9') && c != '.') { idx = i; break }
            }
            val num = s.substring(0, idx).toDoubleOrNull() ?: return 0
            val mul = when (s.substring(idx).trim()) {
                "", "b", "bps" -> 1L
                "k", "kb", "kbps" -> 1024L
                "m", "mb", "mbps" -> 1024L * 1024L
                "g", "gb", "gbps" -> 1024L * 1024L * 1024L
                "t", "tb", "tbps" -> 1024L * 1024L * 1024L * 1024L
                else -> return 0
            }
            return (num * mul / 8).toLong()
        }

        /**
         * Whole-Mbps int for the `upmbps`/`downmbps` link params
         * (the hysteria2 URI standard, decimal Mbps). 0 when blank,
         * invalid, or below 1 Mbps — sub-Mbps values normalize to 1
         * on save so the link round-trips exactly.
         */
        fun toMbpsInt(value: String): Int {
            val s = value.trim().lowercase()
            if (s.isEmpty()) return 0
            var idx = s.length
            for (i in s.indices) {
                val c = s[i]
                if ((c < '0' || c > '9') && c != '.') { idx = i; break }
            }
            val num = s.substring(0, idx).toDoubleOrNull() ?: return 0
            val factor = when (s.substring(idx).trim()) {
                "", "b", "bps" -> 1e-6
                "k", "kb", "kbps" -> 1e-3
                "m", "mb", "mbps" -> 1.0
                "g", "gb", "gbps" -> 1000.0
                "t", "tb", "tbps" -> 1e6
                else -> return 0
            }
            val mbps = num * factor
            if (mbps <= 0) return 0
            return kotlin.math.round(mbps).toInt().coerceAtLeast(1)
        }

        /** True when the ports string is a valid PortList shape. */
        fun validHopPorts(ports: String): Boolean {
            val items = ports.split(",").map { it.trim() }
            if (items.isEmpty()) return false
            return items.all { item ->
                if (item.isEmpty()) return@all false
                val parts = item.split("-")
                when (parts.size) {
                    1 -> parts[0].toIntOrNull()?.let { it in 1..65535 } == true
                    2 -> {
                        val from = parts[0].toIntOrNull()
                        val to = parts[1].toIntOrNull()
                        from != null && to != null && from in 1..65535 && to in 1..65535 && from <= to
                    }
                    else -> false
                }
            }
        }

        /**
         * (from, to) hop interval in seconds, PattNG's rule; null
         * when the profile has no hop ports at all.
         */
        fun hopInterval(p: Parsed): Pair<Int, Int>? {
            if (p.hyHopPorts.isBlank()) return null
            val raw = p.hyHopInterval.trim()
            if (raw.isEmpty()) return 30 to 30
            val single = raw.toIntOrNull()
            if (single != null) {
                val v = if (single < 5) 30 else single
                return v to v
            }
            val parts = raw.split("-")
            if (parts.size == 2) {
                val start = parts[0].trim().toIntOrNull()
                val end = parts[1].trim().toIntOrNull()
                if (start != null && end != null) {
                    val from = maxOf(5, start)
                    return from to maxOf(from, end)
                }
            }
            return 30 to 30
        }

        /** The quicParams object for a profile, or null when unset. */
        fun quicParams(p: Parsed): JsonObject? {
            val up = bandwidthBps(p.hyBrutalUp)
            val down = bandwidthBps(p.hyBrutalDown)
            if (p.hyBrutalUp.isNotBlank() && up < 65536) {
                AppLog.w("XrayConfig", "Hy2 brutalUp invalid or below 65536 B/s, dropping: ${p.hyBrutalUp}")
            }
            if (p.hyBrutalDown.isNotBlank() && down < 65536) {
                AppLog.w("XrayConfig", "Hy2 brutalDown invalid or below 65536 B/s, dropping: ${p.hyBrutalDown}")
            }
            val goodUp = if (up >= 65536) p.hyBrutalUp.trim() else ""
            val goodDown = if (down >= 65536) p.hyBrutalDown.trim() else ""
            if (goodUp.isEmpty() && goodDown.isEmpty()) return null
            return buildJsonObject {
                if (goodUp.isNotEmpty()) put("brutalUp", goodUp)
                if (goodDown.isNotEmpty()) put("brutalDown", goodDown)
                put("congestion", "brutal")
            }
        }

        /** The udphop mask settings for a profile, or null. */
        fun hopSettings(p: Parsed): JsonObject? {
            val ports = p.hyHopPorts.trim()
            if (ports.isEmpty()) return null
            if (!validHopPorts(ports)) {
                AppLog.w("XrayConfig", "Hy2 hop ports invalid, dropping: $ports")
                return null
            }
            val (from, to) = hopInterval(p) ?: return null
            return buildJsonObject {
                put("mode", "intervalRemote")
                // Rust: the hop interval reads an i32 or a
                // "from-to" string — the Go shape's {"from","to"}
                // object is rejected by the checker.
                if (RUST_CORE) put("interval", "$from-$to")
                else putJsonObject("interval") {
                    put("from", from)
                    put("to", to)
                }
                put("remotePorts", ports)
            }
        }
    }

    /** 1.0.6 (PattNG P76, MasqueFmt): MASQUE defaults. */
    internal const val MASQUE_LOCAL_ADDRESS_DEFAULT = "172.16.0.2/32,2606:4700:110:8a36::2/128"
    internal const val MASQUE_REMOTE_DNS_DEFAULT = "1.1.1.1,1.0.0.1,2606:4700:4700::1111,2606:4700:4700::1001"

    /**
     * 1.0.6 (PattNG P76, remoteDnsServers): a MASQUE remote-DNS entry
     * must be a bare IP literal — ports, hostnames and DoH URLs made
     * the fork reject the whole config. Invalid entries are dropped;
     * with nothing usable left, the defaults apply (IPv4-only when
     * IPv6 is off).
     */
    internal fun masqueRemoteDnsServers(p: Parsed, settings: XraySettings): List<String> {
        val parsed = p.masqueRemoteDns.split(",")
            .map { it.trim().removePrefix("[").removeSuffix("]") }
            .filter { it.isNotEmpty() && isIpLiteral(it) }
        val fallback = MASQUE_REMOTE_DNS_DEFAULT.split(",")
        val list = parsed.ifEmpty { fallback }
        return list.filter { settings.ipv6Enabled || !it.contains(":") }
            .ifEmpty { listOf("1.1.1.1") }
    }

    /** Local (WARP) addresses for a MASQUE profile, same fallback rule. */
    internal fun masqueLocalAddresses(p: Parsed, settings: XraySettings): List<String> {
        val parsed = p.masqueLocalAddress.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        val list = parsed.ifEmpty { MASQUE_LOCAL_ADDRESS_DEFAULT.split(",") }
        return list.filter { settings.ipv6Enabled || !it.contains(":") }
            .ifEmpty { listOf("172.16.0.2/32") }
    }

    /** Strict IP-literal check (no DNS lookup): IPv4 dotted quads or IPv6 literals. */
    internal fun isIpLiteral(s: String): Boolean {
        if (s.isEmpty()) return false
        if (':' in s) {
            // IPv6 literal: only hex digits, ':' and '.' (embedded v4).
            return s.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' } &&
                s.count { it == ':' } >= 2
        }
        val parts = s.split(".")
        if (parts.size != 4) return false
        return parts.all { it.toIntOrNull()?.let { n -> n in 0..255 } == true }
    }

    /** 1.0.6 (PattNG P76, ProfileItem.isGeckoObfs): gecko is decided by the packet sizes too. */
    internal fun isGeckoHy(p: Parsed): Boolean =
        p.hyObfs.equals("gecko", ignoreCase = true) ||
            p.hyMinPacketSize.isNotBlank() || p.hyMaxPacketSize.isNotBlank()

    /**
     * Rust: rewrite the Go-shaped parts of a verbatim finalMask that
     * the checker rejects. Today that is only the udphop mask's
     * interval — Go writes {"from","to"}, rust reads an i32 or a
     * "from-to" string. Anything unrecognised passes through
     * untouched; the checker judges it at build time.
     */
    private fun normalizeRustFinalMask(mask: JsonObject): JsonObject {
        val udp = mask["udp"] as? JsonArray ?: return mask
        var changed = false
        val fixed = udp.map { element ->
            val obj = element as? JsonObject ?: return@map element
            val type = (obj["type"] as? JsonPrimitive)?.content?.lowercase()
            if (type != "udphop") return@map element
            val settings = obj["settings"] as? JsonObject ?: return@map element
            val interval = settings["interval"] as? JsonObject ?: return@map element
            val from = (interval["from"] as? JsonPrimitive)?.intOrNull ?: return@map element
            val to = (interval["to"] as? JsonPrimitive)?.intOrNull ?: return@map element
            changed = true
            val newSettings = settings.toMutableMap()
            newSettings["interval"] = JsonPrimitive("$from-$to")
            JsonObject(obj.toMutableMap().also { it["settings"] = JsonObject(newSettings) })
        }
        if (!changed) return mask
        val out = mask.toMutableMap()
        out["udp"] = JsonArray(fixed)
        return JsonObject(out)
    }

    /** 1.0.8 (PattNG WireguardFmt): WG remote DNS is a list of bare
     * IP literals — ports, hostnames and DoH URLs would make the
     * checker reject the whole config. No default: unset means the
     * key is omitted (unlike MASQUE, which falls back to 1.1.1.1). */
    private fun wgRemoteDnsServers(p: Parsed, settings: XraySettings): List<String> =
        p.wgRemoteDns.split(",")
            .map { it.trim().removePrefix("[").removeSuffix("]") }
            .filter { it.isNotEmpty() && isIpLiteral(it) }
            .filter { settings.ipv6Enabled || !it.contains(":") }

    /**
     * 1.0.8: the WireGuard outbound takes only streamSettings.sockopt
     * and finalmask.udp (checker) — a TCP fragment mask cannot ride a
     * UDP protocol. The profile's verbatim finalMask, normalized like
     * the proxy path, contributes only its udp array; null when there
     * is none, so the key is omitted like before.
     */
    private fun wgUdpFinalMask(p: Parsed): JsonObject? {
        val custom = p.finalMaskJson.takeIf { it.isNotBlank() }?.let { raw ->
            runCatching { Json.parseToJsonElement(raw) }.getOrNull() as? JsonObject
        }?.let { if (RUST_CORE) normalizeRustFinalMask(it) else it } ?: return null
        val udp = (custom["udp"] as? JsonArray)?.takeIf { it.isNotEmpty() } ?: return null
        return buildJsonObject { putJsonArray("udp") { udp.forEach { add(it) } } }
    }

    /**
     * 1.0.8 (slice 5): the Hysteria2 finalmask, merged. The
     * profile's verbatim finalMask JSON (if parseable) supplies
     * every part it defines; the generated salamander mask, the
     * udphop mask and the quicParams from the Hysteria2 fields are
     * added only for the parts it does not already define
     * (verbatim wins — the 1.0.5 rule). Any other custom keys
     * (e.g. tcp masks) pass through untouched. Null when there is
     * nothing to emit at all, so the key is omitted like before.
     */
    internal fun buildHy2FinalMask(p: Parsed): JsonObject? {
        val custom = p.finalMaskJson.takeIf { it.isNotBlank() }?.let { raw ->
            runCatching { Json.parseToJsonElement(raw) }.getOrNull() as? JsonObject
        }?.let { if (RUST_CORE) normalizeRustFinalMask(it) else it }
        val customUdp = custom?.get("udp") as? JsonArray
        fun hasMask(type: String): Boolean =
            customUdp?.any { (it as? JsonObject)?.get("type")?.let { t -> (t as? JsonPrimitive)?.content == type } == true } == true
        val udpMasks = mutableListOf<JsonElement>()
        customUdp?.let { udpMasks.addAll(it) }
        if (!hasMask("salamander") && p.obfsPassword.isNotEmpty()) {
            udpMasks.add(buildJsonObject {
                put("type", "salamander")
                putJsonObject("settings") {
                    put("password", p.obfsPassword)
                    // 1.0.6 (PattNG P76, gecko): gecko is NOT a
                    // separate mask type — the same salamander mask
                    // with a packetSize range "<min>-<max>"
                    // (defaults 512 / 1200, like Hysteria2Fmt).
                    if (isGeckoHy(p)) {
                        val min = p.hyMinPacketSize.toIntOrNull() ?: 512
                        val max = p.hyMaxPacketSize.toIntOrNull() ?: 1200
                        put("packetSize", "$min-$max")
                    }
                }
            })
        }
        if (!hasMask("udphop")) {
            Hy2Tuning.hopSettings(p)?.let { hop ->
                udpMasks.add(buildJsonObject {
                    put("type", "udphop")
                    put("settings", hop)
                })
            }
        }
        val quicParams = if (custom?.containsKey("quicParams") == true) custom["quicParams"] else Hy2Tuning.quicParams(p)
        if (custom == null && udpMasks.isEmpty() && quicParams == null) return null
        return buildJsonObject {
            custom?.entries?.forEach { (k, v) ->
                if (k != "udp" && k != "quicParams") put(k, v)
            }
            if (udpMasks.isNotEmpty()) putJsonArray("udp") { udpMasks.forEach { add(it) } }
            if (quicParams != null) put("quicParams", quicParams)
        }
    }

    fun parse(link: String): Parsed? {
        return try {
            // 1.0.1.18 (M6): schemes are case-insensitive, and the two
            // short/standard aliases most panels emit — hy2:// for
            // Hysteria2, wireguard:// for WireGuard — are accepted too.
            val proto = when (val raw = link.substringBefore("://").lowercase()) {
                "hy2" -> "hysteria2"
                "wireguard" -> "wg"
                else -> raw
            }
            if (proto !in setOf(
                    "vless", "vmess", "trojan", "ss",
                    "socks", "http", "hysteria2", "wg", "custom",
                    // 1.0.6 (PattNG P76): MASQUE + Custom Outbound.
                    "masque", "custom-outbound"
                )
            ) return null
            val rest = link.substringAfter("://").substringBefore("#")
            if (proto == "ss") return parseSs(rest)
            if (proto == "custom-outbound") {
                // custom-outbound://<base64url(one outbound JSON)> —
                // PattNG's CustomOutboundFmt: the JSON is stored
                // as-written and bypasses the builder (only the tag
                // and the chain dialerProxy are applied at build).
                // Validation is Gson-parseability only — no required
                // keys, like PattNG (a bad outbound fails the core
                // build, and the import/editor refuses non-JSON).
                val json = b64decode(rest) ?: return null
                if (!json.trimStart().startsWith("{")) return null
                if (runCatching { Json.parseToJsonElement(json) }.getOrNull() !is JsonObject) return null
                return Parsed(
                    proto = "custom-outbound",
                    addr = "",
                    port = 0,
                    id = "",
                    net = "",
                    tls = "",
                    sni = "",
                    path = "",
                    host = "",
                    flow = "",
                    serviceName = "",
                    alpn = "",
                    customOutboundJson = json,
                )
            }
            if (proto == "custom") {
                // custom://<base64url(full Xray config JSON)>
                val json = b64decode(rest) ?: return null
                if (!json.trimStart().startsWith("{")) return null
                return Parsed(
                    proto = "custom",
                    addr = "",
                    port = 0,
                    id = "",
                    net = "",
                    tls = "",
                    sni = "",
                    path = "",
                    host = "",
                    flow = "",
                    serviceName = "",
                    alpn = "",
                    customJson = json,
                )
            }
            if (proto == "vmess") {
                // 3.2.16 (#48): v2rayN emits STANDARD base64; the old
                // URL_SAFE-only decode silently dropped every '+' and
                // '/' (android.util.Base64 skips out-of-alphabet chars
                // instead of throwing), so links with a flag emoji in
                // `ps` — and ~3% of ASCII-named ones — never imported.
                // b64decode() normalises both alphabets first.
                val decoded = b64decode(rest) ?: return null
                val j = JSONObject(decoded)
                val vmessNet = j.optString("net", "tcp")
                // 1.0.1.2 (#101): a vmess link needs a real address and
                // port — optInt("port") returns 0 for a STRING port
                // ("443"), which used to import as a ":0" profile that
                // could never connect (and could kill an Auto group).
                // Same gate as the generic branch below.
                val vmessAddr = j.optString("add")
                val vmessPort = j.optInt("port", 0).takeIf { it != 0 }
                    ?: j.optString("port").toIntOrNull() ?: 0
                // 1.0.16 (audit B3): the old gate only rejected 0 —
                // a port like 99999 imported fine and the core
                // rejected the whole config at start ("must fit in
                // u16"), killing an Auto group from one bad member.
                if (vmessAddr.isEmpty() || vmessPort !in 1..65535) return null
                // 1.0.7 (C-10): an empty id is a dead profile — the
                // core rejects it at connect time, so reject it at
                // import instead (same gate as the generic branch).
                if (j.optString("id").isEmpty()) return null
                return Parsed(
                    proto = "vmess",
                    addr = vmessAddr,
                    port = vmessPort,
                    id = j.optString("id"),
                    // 1.0.16 (audit B6/W9): same h2→xhttp remap and
                    // security lowercasing as the URI branch above.
                    net = if (vmessNet.equals("h2", ignoreCase = true)) "xhttp" else vmessNet,
                    tls = j.optString("tls").lowercase(),
                    sni = j.optString("sni").ifEmpty { j.optString("host") },
                    // 1.0.8 (PattNG VmessFmt): for gRPC/KCP the JSON
                    // path/host ARE the service name/seed/authority —
                    // the editor shows those in their own fields, so
                    // the generic fields stay empty here.
                    path = if (vmessNet == "grpc" || vmessNet == "kcp") "" else j.optString("path"),
                    host = if (vmessNet == "grpc") "" else j.optString("host"),
                    flow = "",
                    // 1.0.1.18 (M12): v2rayN carries the TCP header type
                    // in "type" (e.g. "http") — the old code never read
                    // it, so the obfuscation the server expects was
                    // silently dropped. For gRPC the same key is the
                    // mode (PattNG VmessFmt), not a header type.
                    headerType = if (vmessNet == "grpc") "" else j.optString("type"),
                    // 3.2.16 (#52): v2rayN carries the gRPC service
                    // name in the JSON `path` (PattNG VmessFmt) — the
                    // old code always sent "" and grpc never connected.
                    // 1.0.8: the full PattNG gRPC mapping — mode in
                    // `type`, service name in `path`, authority in
                    // `host`; XHTTP mode/extra ride Damavand-only
                    // `mode`/`extra` keys, like `seed` below.
                    grpcMode = if (vmessNet == "grpc") j.optString("type") else "",
                    serviceName = if (vmessNet == "grpc") j.optString("path") else "",
                    authority = if (vmessNet == "grpc") j.optString("host") else "",
                    xhttpMode = if (vmessNet == "xhttp" || vmessNet == "splithttp") j.optString("mode") else "",
                    xhttpExtra = if (vmessNet == "xhttp" || vmessNet == "splithttp") j.optString("extra") else "",
                    alpn = j.optString("alpn"),
                    // 1.0.21 (audit): the editor writes "cs" into the
                    // VMess JSON (ManualConfigDialog, 1.0.20) but this
                    // branch never read it back, so the cipher suites
                    // vanished on the next edit and never reached the
                    // core. Same key as the URI branches.
                    cipherSuites = j.optString("cs"),
                    // 1.0.9: a panel may write the literal string
                    // "null" for an unset fingerprint — cleanNull.
                    fp = cleanNull(j.optString("fp")),
                    echConfigList = j.optString("ech"),
                    echOutbound = j.optString("echOutbound"),
                    verifyPeerCertByName = j.optString("vcn"),
                    pinnedCA256 = j.optString("pcs"),
                    mldsa65Verify = j.optString("pqv"),
                    spiderX = j.optString("spx"),
                    // 1.0.5 (PattNG): VMess security + KCP/finalMask
                    // extras our own editor writes into the JSON.
                    // 1.0.9: the core only accepts the AEAD securities
                    // below — "none"/"zero" are rejected at start, so
                    // a member carrying one is skipped in Auto (see
                    // coreRejectReason); lowercase here so "Auto"
                    // from a panel does not trip the check.
                    vmessSecurity = j.optString("scy", "auto").lowercase(),
                    kcpMtu = j.optString("kcpMtu"),
                    kcpTti = j.optString("kcpTti"),
                    // 1.0.8 (PattNG VmessFmt): the KCP seed rides the
                    // JSON `path` in PattNG links; our own links carry
                    // `seed` — read both, ours first.
                    kcpSeed = j.optString("seed").ifEmpty { if (vmessNet == "kcp") j.optString("path") else "" },
                    // A subscription preset writes the mask as `fm`
                    // in the VMess JSON (SubscriptionPresets.rewriteVmess,
                    // the same key it uses in query links) — read it
                    // too, or the preset's mask is silently dropped.
                    finalMaskJson = j.optString("finalMask").ifEmpty { j.optString("fm") },
                    // 1.0.6 (PattNG P76): cp/esr/tut ride in the
                    // VMess JSON too (VmessFmt.kt).
                    curvePreferences = j.optString("cp"),
                    enableSessionResumption = j.optString("esr") == "1",
                    tcpUserTimeout = j.optInt("tut"),
                )
            }
            // SOCKS / HTTP may arrive as base64(user:pass@host:port).
            var effectiveRest = rest
            if ((proto == "socks" || proto == "http") && '@' !in effectiveRest) {
                // 1.0.1.18 (M8): only take the decode when it really is
                // a userinfo@host:port — android.util.Base64 skips
                // out-of-alphabet chars instead of throwing, so decoding
                // a bare "1.2.3.4:1080" "succeeds" with garbage. A
                // credential-less link keeps its rest as-is.
                val decoded = b64decode(effectiveRest)
                if (decoded != null && '@' in decoded &&
                    decoded.substringAfterLast('@').contains(':')
                ) effectiveRest = decoded
            }
            val atIdx = effectiveRest.lastIndexOf('@')
            // 1.0.6 (PattNG P76): a MASQUE link without WARP keys has
            // no userinfo at all — like a credential-less socks link,
            // it must not be rejected for the missing '@'.
            if (atIdx < 0 && proto != "socks" && proto != "http" && proto != "masque") return null
            // RFC 3986 userinfo is percent-encoded (a trojan/hysteria2
            // password with '@', ':' or '+', a WireGuard key's '/', '=').
            // 1.0.1.18 (M8): a credential-less socks://host:port has no
            // '@' at all — parse it with an empty user instead of
            // rejecting it. A base64 userinfo segment (no ':') is
            // decoded too, or the whole blob would be sent as the
            // SOCKS username.
            val user = if (atIdx < 0) "" else {
                val rawUser = effectiveRest.substring(0, atIdx)
                if (':' !in rawUser) {
                    b64decode(rawUser)?.takeIf { ':' in it } ?: rawUser
                } else rawUser
            }.let { percentDecode(it) }
            val afterAt = if (atIdx < 0) effectiveRest else effectiveRest.substring(atIdx + 1)
            val hostPort = afterAt.substringBefore("?").substringBefore("/")
            // 1.0.7 (C-17): an http:// URL with a path is a
            // subscription URL, not a proxy — a proxy link never has
            // a path. Reject it here so the caller falls through to
            // addSubscription() instead of importing a fake server.
            if (proto == "http") {
                val pathPart = afterAt.substringBefore("?").substringAfter("/", "")
                if (pathPart.isNotEmpty()) return null
            }
            val query = afterAt.substringAfter("?", "")
            // 1.0.6 (PattNG P76, Hysteria2Fmt): a missing Hysteria2
            // port defaults to 443 instead of rejecting the link.
            val (addr, rawPort) = splitHostPort(hostPort)
            // 1.0.20: rawPort -1 is an invalid port — reject it (port
            // 0 below); only a missing port (0) defaults Hy2 to 443.
            val port = if (rawPort > 0) rawPort else if (rawPort == -1) 0 else if (proto == "hysteria2") 443 else 0
            if (addr.isEmpty() || port == 0) return null
            // 1.0.7 (C-10): an empty credential is a dead profile.
            // socks/http and masque are credential-less by design
            // (M8 / 1.0.6); hysteria2 is not gated — a server may
            // legitimately run without auth.
            if (proto in setOf("vless", "vmess", "trojan", "wg") && user.isEmpty()) return null
            val q = parseQuery(query)
            // 1.0.16 (audit B6): the checker removed network "h2"
            // ("use xhttp instead") — a link carrying type=h2 built
            // a config the core rejects. Remap it at parse time.
            val type = (q["type"] ?: "tcp").let { if (it.equals("h2", ignoreCase = true)) "xhttp" else it }
            // 1.0.6 (PattNG P76, MasqueFmt): MASQUE forces TLS +
            // network "masque"; alpn defaults to h3 and must be
            // exactly h2 or h3 (anything else rejects the link).
            val masqueAlpn = if (proto == "masque") (q["alpn"] ?: "h3").trim() else ""
            if (proto == "masque" && masqueAlpn !in setOf("h2", "h3")) return null
            Parsed(
                proto = proto,
                addr = addr,
                port = port,
                id = user,
                net = if (proto == "masque") "masque" else type,
                // 1.0.1.18 (M5): trojan:// links in the common
                // trojan-gfw shape omit security= — but a Trojan server
                // IS a TLS server, so a missing value must mean TLS,
                // not plaintext.
                // 1.0.16 (audit W9): security= is case-sensitive
                // downstream ("TLS" was treated as plaintext) —
                // lowercase it once here.
                tls = q["security"]?.lowercase() ?: if (proto == "trojan" || proto == "masque") "tls" else "",
                sni = q["sni"] ?: q["host"] ?: "",
                path = q["path"] ?: "",
                host = q["host"] ?: "",
                flow = q["flow"] ?: "",
                serviceName = q["serviceName"] ?: "",
                // 1.0.8 (PattNG FmtBase): the gRPC authority.
                authority = q["authority"] ?: "",
                alpn = if (proto == "masque") masqueAlpn else q["alpn"] ?: "",
                // 1.0.1.18 (M7): VLESS Encryption (e.g. the mlkem768
                // strings 3x-ui writes) — the outbound used to hardcode
                // "none", so encrypted servers rejected the client.
                encryption = q["encryption"] ?: "",
                // 3.2.16 (#52): TCP+HTTP-header obfuscation
                // (headerType=http) — parsed like PattNG's FmtBase.
                headerType = q["headerType"] ?: "",
                // 1.0.1.2 (#109): XHTTP mode (auto/packet-up/...) and
                // extra, from the link — PattNG's xhttpMode/xhttpExtra.
                xhttpMode = q["mode"] ?: "",
                xhttpExtra = q["extra"] ?: "",
                // 1.0.1.2 (#110): the same `mode` param is the gRPC
                // mode in PattNG (mode == "multi" → multiMode).
                grpcMode = q["mode"] ?: "",
                // 3.2.7 (PattNG FmtBase): fingerprint, allow-insecure
                // (insecure / allowInsecure / allow_insecure), cipher
                // suites (cs), Reality public key (pbk) + short id
                // (sid) + spiderX (spx). 3.2.9 (the rest): ECH config
                // list (ech) + ECH outbound JSON (echOutbound), verify
                // peer cert by name (vcn), pinned CA SHA-256 (pcs),
                // ML-DSA-65 verify key (pqv).
                fp = q["fp"] ?: "",
                allowInsecure = listOf("insecure", "allowInsecure", "allow_insecure")
                    .any { q[it] == "1" || q[it].equals("true", ignoreCase = true) },
                cipherSuites = q["cs"] ?: "",
                realityPublicKey = q["pbk"] ?: "",
                realityShortId = q["sid"] ?: "",
                spiderX = q["spx"] ?: "",
                echConfigList = q["ech"] ?: "",
                echOutbound = q["echOutbound"] ?: "",
                verifyPeerCertByName = q["vcn"] ?: "",
                // 1.0.1.18 (L6): pinSHA256 is the same pinned-CA hash
                // under its other name; without it a self-signed hy2
                // server has no working trust path at all.
                pinnedCA256 = q["pcs"] ?: q["pinSHA256"] ?: "",
                mldsa65Verify = q["pqv"] ?: "",
                // 3.2.0: WireGuard + Hysteria2 query params.
                // 1.0.1.18 (L6): some panels emit the WireGuard keys
                // lowercase — read both casings, or the peer key is
                // silently empty and the config is rejected by the core.
                wgPublicKey = q["publicKey"] ?: q["publickey"] ?: "",
                wgPresharedKey = q["presharedKey"] ?: q["presharedkey"] ?: "",
                wgAllowedIps = q["allowedIPs"] ?: q["allowedips"] ?: "",
                wgAddress = q["address"] ?: "",
                wgMtu = q["mtu"] ?: "",
                wgReserved = q["reserved"] ?: "",
                // 1.0.31 (AmneziaWG): individual jc/jmin/…/h1–h4
                // params or one `awg` JSON-object param — wg links
                // only (see [Awg.fromQuery]).
                wgAwg = if (proto == "wg") Awg.fromQuery(q) else "",
                hyInsecure = q["insecure"] ?: "",
                // 1.0.2: salamander obfs password (obfs-password).
                obfsPassword = q["obfs-password"] ?: "",
                // 1.0.5 (PattNG KCP): mtu/tti/seed for KCP links.
                // Panels rarely carry them — the PattNG defaults
                // apply then. `mtu`/`tti` are read only for KCP
                // (WireGuard reads `mtu` for itself).
                kcpMtu = q["kcpMtu"] ?: if (type == "kcp") q["mtu"] ?: "" else "",
                kcpTti = q["kcpTti"] ?: if (type == "kcp") q["tti"] ?: "" else "",
                kcpSeed = q["seed"] ?: "",
                // 1.0.5 (PattNG finalMask): raw finalMask JSON on the link.
                // 1.0.8: PattNG writes it as `fm` — read that too, or a
                // PattNG-shared link loses its mask on import.
                finalMaskJson = q["finalmask"] ?: q["fm"] ?: "",
                // 1.0.6 (PattNG P76): cp (curvePreferences) / esr
                // ("1" = enableSessionResumption) / tut
                // (tcpUserTimeout, ms) — FmtBase query params, read
                // for every scheme. Gecko: obfs + packet-size range;
                // "none" clears the obfs type (PattNG Hysteria2Fmt).
                curvePreferences = q["cp"] ?: "",
                enableSessionResumption = q["esr"] == "1",
                tcpUserTimeout = q["tut"]?.toIntOrNull()?.takeIf { it > 0 } ?: 0,
                hyObfs = q["obfs"]?.takeIf { !it.equals("none", ignoreCase = true) } ?: "",
                hyMinPacketSize = q["minPacketSize"] ?: "",
                hyMaxPacketSize = q["maxPacketSize"] ?: "",
                // 1.0.8 (slice 5): port hopping rides `mport` (PattNG
                // Hysteria2Fmt); the hop interval rides `hopinterval`
                // (PattNG profile field, no link param there).
                // Bandwidth has NO link param in PattNG's fmt (it
                // comes from the subscription JSON / the editor) —
                // Damavand carries it as integer-Mbps `upmbps` /
                // `downmbps`, the hysteria2 URI standard and PattNG's
                // V2rayNShareItem ints; the editor keeps the full
                // string ("100Mbps", "1.5Gbps") and the link builder
                // normalizes it to whole Mbps.
                hyBrutalUp = q["upmbps"]?.toIntOrNull()?.takeIf { it > 0 }?.let { "${it}Mbps" } ?: "",
                hyBrutalDown = q["downmbps"]?.toIntOrNull()?.takeIf { it > 0 }?.let { "${it}Mbps" } ?: "",
                hyHopPorts = q["mport"] ?: "",
                hyHopInterval = q["hopinterval"] ?: "",
                // 1.0.6 (PattNG P76 MasqueFmt): the WARP private key
                // is the userinfo (Parsed.id); publickey / address /
                // dns / headers ride as query params.
                // 1.0.21 (audit): ?dns= belongs to the proto that
                // carries it — WireGuard's remote DNS used to land in
                // the MASQUE bucket, so a wg:// link's dns never
                // reached the core and reopened empty in the editor.
                wgRemoteDns = if (proto == "wg") q["dns"] ?: "" else "",
                masqueWarpPublicKey = q["publickey"] ?: "",
                masqueLocalAddress = q["address"] ?: "",
                masqueRemoteDns = if (proto == "masque") q["dns"] ?: "" else "",
                masqueHeaders = q["headers"] ?: "",
            )
        } catch (_: Exception) {
            null
        }
    }

    /**
     * "host:port" or "[ipv6]:port" -> host (brackets removed) and port:
     * 0 when no port was given, -1 when a port was given but is
     * invalid (non-numeric or out of 1..65535). A bracketed IPv6
     * literal used to be split at its first ':' ("[2001" /
     * "db8::1]:443"), so every IPv6 link was rejected.
     * 1.0.20: the old code returned 0 for an invalid port too, so a
     * Hysteria2 link with port 99999 silently dialled 443.
     */
    internal fun splitHostPort(hostPort: String): Pair<String, Int> {
        if (hostPort.startsWith("[")) {
            val end = hostPort.indexOf(']')
            if (end < 0) return "" to -1
            val host = hostPort.substring(1, end)
            val rest = hostPort.substring(end + 1)
            if (!rest.startsWith(":")) return host to 0
            val port = rest.substring(1).toIntOrNull() ?: return host to -1
            return host to (port.takeIf { it in 1..65535 } ?: -1)
        }
        if (":" !in hostPort) return hostPort to 0
        val host = hostPort.substringBefore(":")
        val port = hostPort.substringAfter(":").toIntOrNull() ?: return host to -1
        return host to (port.takeIf { it in 1..65535 } ?: -1)
    }

    /**
     * Percent-decoding for URI userinfo. Unlike URLDecoder it keeps '+'
     * (a literal in base64 keys and passwords, not a space) and leaves a
     * malformed '%' sequence as is instead of throwing.
     */
    internal fun percentDecode(text: String): String {
        if ('%' !in text) return text
        val bytes = java.io.ByteArrayOutputStream()
        val plain = StringBuilder()
        fun flush() {
            if (plain.isNotEmpty()) {
                bytes.write(plain.toString().toByteArray(Charsets.UTF_8))
                plain.setLength(0)
            }
        }
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '%' && i + 2 < text.length &&
                Character.digit(text[i + 1], 16) >= 0 && Character.digit(text[i + 2], 16) >= 0
            ) {
                flush()
                bytes.write(Character.digit(text[i + 1], 16) * 16 + Character.digit(text[i + 2], 16))
                i += 3
            } else {
                plain.append(c)
                i++
            }
        }
        flush()
        return String(bytes.toByteArray(), Charsets.UTF_8)
    }

    /**
     * 1.0.17: ZedSecure/PattNG-style protocol line for the server list
     * — "VLESS · WS / TLS", "VLESS · TCP / REALITY", "TROJAN / TLS",
     * "HYSTERIA2", "WIREGUARD". Built from [parse] so the row shows
     * exactly what the core will dial — no second source of truth.
     * Transport shows always for vless/vmess (TCP is real info there —
     * ZedSecure shows "VLESS · TCP / REALITY"); for the rest only when
     * it is not the default TCP (trojan/ss over WS, ...). Security
     * shows only for TLS/Reality. Unparseable links (incl. Aether,
     * which parse() rejects) return "" — the caller shows "AETHER".
     */
    fun protocolLine(link: String): String {
        val p = parse(link) ?: return ""
        if (p.proto == "custom-outbound") {
            val inner = runCatching {
                JSONObject(p.customOutboundJson).optString("protocol")
            }.getOrNull().orEmpty()
            return if (inner.isNotBlank()) "${inner.uppercase(Locale.ROOT)} · CUSTOM"
            else "CUSTOM OUTBOUND"
        }
        if (p.proto == "custom") return "CUSTOM"
        val proto = when (p.proto) {
            "ss" -> "SS"
            "wg" -> "WIREGUARD"
            "hysteria2" -> "HYSTERIA2"
            else -> p.proto.uppercase(Locale.ROOT)
        }
        val net = p.net.lowercase(Locale.ROOT)
        val showNet = when (p.proto) {
            "vless", "vmess" -> net.isNotBlank()
            "masque" -> false
            else -> net.isNotBlank() && net != "tcp"
        }
        val tls = p.tls.lowercase(Locale.ROOT)
        val showTls = tls == "tls" || tls == "reality"
        return buildString {
            append(proto)
            if (showNet) append(" · ").append(net.uppercase(Locale.ROOT))
            if (showTls) append(" / ").append(tls.uppercase(Locale.ROOT))
        }
    }

    /**
     * Query parsing for share links (1.0.7, C-9): percent-decode
     * with [percentDecode], NOT URLDecoder — a '+' in a query value
     * is a literal (base64 keys, paths), not a space, and a malformed
     * '%' must not throw and kill the whole link. A segment without
     * '=' is skipped; a value that fails to decode is kept as-is
     * (percentDecode never throws, so one bad parameter can never
     * take down an otherwise good link).
     */
    /** 1.0.9: a bare "null" string is never a real value — some
     * panels write it for an unset field (e.g. `fp=null`), and the
     * core rejects that fingerprint outright. */
    // 1.0.16 (audit M1): panels also write "Null"/"NULL"/" null " —
    // only the exact lowercase "null" was stripped, the rest was
    // emitted (e.g. fingerprint "Null") and the core rejected it.
    private fun cleanNull(s: String): String =
        if (s.trim().equals("null", ignoreCase = true)) "" else s

    private fun parseQuery(query: String): Map<String, String> =
        query.split("&").mapNotNull {
            val kv = it.split("=", limit = 2)
            // 1.0.9: see cleanNull — a "null" value reads as empty.
            if (kv.size == 2) kv[0] to cleanNull(percentDecode(kv[1])) else null
        }.toMap()

    /** Base64 (URL-safe first, then standard) with padding repaired. */
    private fun b64decode(text: String): String? {
        val clean = text.trim().replace(Regex("\\s"), "")
        if (clean.isEmpty()) return null
        // 3.2.16 (#48): both alphabets in ONE pass. A standard-base64
        // string never contains '-' or '_', so translate the URL-safe
        // pair and decode DEFAULT. The old code tried URL_SAFE first
        // and never reached DEFAULT: android.util.Base64 SKIPS
        // out-of-alphabet chars instead of throwing, so it "succeeded"
        // with garbage and the fallback never ran.
        val normalized = clean.replace('-', '+').replace('_', '/')
        val padded = normalized + "=".repeat((4 - normalized.length % 4) % 4)
        return try {
            String(Base64.decode(padded, Base64.DEFAULT), Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Shadowsocks share links, three shapes:
     * - ss://<b64(method:password@host:port)>
     * - ss://<b64(method:password)>@host:port
     * - ss://method:password@host:port
     * A plugin= query means an obfs plugin Xray does not run, so those
     * links are rejected instead of connecting broken. The method and
     * password travel in [Parsed.id] as "method:password".
     */
    private fun parseSs(rest: String): Parsed? {
        val noFrag = rest.substringBefore("#")
        // 1.0.7 (C-24): plugin= is a QUERY key — checking the whole
        // string rejected healthy links whose PASSWORD happened to
        // contain the substring "plugin=".
        val ssQuery = noFrag.substringAfter("?", "")
        if (ssQuery.split("&").any { it.substringBefore("=") == "plugin" }) return null
        val noQuery = noFrag.substringBefore("?")
        val userInfo: String
        val hostPort: String
        if ('@' in noQuery) {
            // SIP002: the userinfo is percent-encoded (a plain AEAD-2022
            // key's '+', '/', '=' / ':' arrive as %2B, %2F, %3D / %3A, and
            // base64 padding as %3D).
            val rawUser = percentDecode(noQuery.substringBeforeLast('@'))
            hostPort = noQuery.substringAfterLast('@')
            // Plain "method:password" already contains ':'; a base64
            // userinfo never does, so decode only in that case.
            userInfo = if (':' in rawUser) rawUser else b64decode(rawUser) ?: return null
        } else {
            val decoded = b64decode(noQuery) ?: return null
            val at = decoded.lastIndexOf('@')
            if (at < 0) return null
            userInfo = decoded.substring(0, at)
            hostPort = decoded.substring(at + 1)
        }
        val method = userInfo.substringBefore(":")
        val password = userInfo.substringAfter(":", "")
        val (addr, port) = splitHostPort(hostPort.substringBefore("/"))
        // 1.0.21 (audit): the old gate rejected only port == 0, so
        // splitHostPort's -1 (non-numeric or out-of-range port, e.g.
        // :99999) slipped through, outbound() emitted port -1 and the
        // core rejected the whole Auto config ("must fit in u16").
        // Same 1..65535 gate as the generic and VMess branches.
        if (method.isEmpty() || password.isEmpty() || addr.isEmpty() || port !in 1..65535) return null
        // 1.0.5 (PattNG finalMask): an SS link may carry
        // ?finalmask=... (our editor writes it); the query is
        // otherwise ignored, and other clients ignore it too.
        // 1.0.8 (PattNG ServerShadowsocksActivity): the transport
        // rides the query too — type/path/host, plus the TLS
        // fields for a WS/TLS server — or an imported SS-over-WS
        // link is silently downgraded to plaintext TCP.
        val q = parseQuery(ssQuery)
        // 1.0.16 (audit B6/W9): same h2→xhttp remap and security
        // lowercasing as the generic URI branch above.
        val ssNet = (q["type"] ?: "tcp").lowercase().let { if (it == "h2") "xhttp" else it }
        return Parsed(
            proto = "ss",
            addr = addr,
            port = port,
            id = "$method:$password",
            net = ssNet,
            tls = q["security"]?.lowercase() ?: "",
            sni = q["sni"] ?: q["host"] ?: "",
            path = q["path"] ?: "",
            host = q["host"] ?: "",
            flow = "",
            serviceName = q["serviceName"] ?: "",
            authority = q["authority"] ?: "",
            alpn = q["alpn"] ?: "",
            headerType = q["headerType"] ?: "",
            xhttpMode = q["mode"] ?: "",
            xhttpExtra = q["extra"] ?: "",
            grpcMode = q["mode"] ?: "",
            fp = q["fp"] ?: "",
            allowInsecure = listOf("insecure", "allowInsecure", "allow_insecure")
                .any { q[it] == "1" || q[it].equals("true", ignoreCase = true) },
            cipherSuites = q["cs"] ?: "",
            realityPublicKey = q["pbk"] ?: "",
            realityShortId = q["sid"] ?: "",
            spiderX = q["spx"] ?: "",
            echConfigList = q["ech"] ?: "",
            echOutbound = q["echOutbound"] ?: "",
            verifyPeerCertByName = q["vcn"] ?: "",
            pinnedCA256 = q["pcs"] ?: q["pinSHA256"] ?: "",
            mldsa65Verify = q["pqv"] ?: "",
            kcpMtu = q["kcpMtu"] ?: if (ssNet == "kcp") q["mtu"] ?: "" else "",
            kcpTti = q["kcpTti"] ?: if (ssNet == "kcp") q["tti"] ?: "" else "",
            kcpSeed = q["seed"] ?: "",
            curvePreferences = q["cp"] ?: "",
            enableSessionResumption = q["esr"] == "1",
            tcpUserTimeout = q["tut"]?.toIntOrNull()?.takeIf { it > 0 } ?: 0,
            finalMaskJson = q["finalmask"] ?: q["fm"] ?: "",
        )
    }

    private fun streamSettings(p: Parsed, settings: XraySettings): JsonObject {
        val net = p.net.lowercase()
        return buildJsonObject {
            put("network", net)
            // 3.2.7 (PattNG CoreOutboundBuilder.populateTlsSettings):
            // TLS honours the link's fingerprint (default chrome, like
            // before) and cipher suites; REALITY builds realitySettings
            // instead of tlsSettings (publicKey/shortId from pbk/sid).
            // A link without either stays plain.
            // 3.2.9: allowInsecure is REMOVED in this Xray-core
            // (infra/conf TLSConfig.Build fails the whole config when
            // it is true, pointing at pcs/vcn instead) — it is parsed
            // and kept for the editor/round-trip, but NEVER emitted.
            // Pinning replaces it: pcs pins a cert hash, vcn pins the
            // name to verify.
            if (p.tls == "tls") {
                put("security", "tls")
                putJsonObject("tlsSettings") {
                    put("serverName", p.sni.ifEmpty { p.addr })
                    // 1.0.6 (PattNG P76, MASQUE over HTTP/3): the fork
                    // dials with Go crypto/tls, which takes no
                    // fingerprint and no cipherSuites — emitting them
                    // is harmless but PattNG drops them, so do the
                    // same. curvePreferences DOES apply on h3.
                    val masqueH3 = p.proto == "masque" && p.alpn.trim() != "h2"
                    if (!masqueH3) {
                        // 1.0.9: cleanNull is the last line of defence
                        // before the core — a "null" fingerprint fails
                        // the whole start (see parseQuery).
                        put("fingerprint", cleanNull(p.fp).ifEmpty { "chrome" })
                    }
                    if (p.alpn.isNotEmpty()) {
                        putJsonArray("alpn") { p.alpn.split(",").forEach { add(JsonPrimitive(it.trim())) } }
                    }
                    // 3.2.21: cipherSuites is a STRING, not an array — the
                    // fork's TLSConfig splits it on ":" (transport/
                    // internet/tls/config.go:460) and PattNG carries it
                    // as a String too (V2rayConfig.kt:227). The array
                    // this emitted before made the core reject the
                    // whole config ("cannot unmarshal array into Go
                    // struct field ... cipherSuites of type string"),
                    // so any profile, chain or Auto group with a `cs`
                    // link could not connect at all.
                    val suites = p.cipherSuites.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                    // Rust: the checker rejects cipherSuites outright —
                    // the profile keeps the value for the editor, but
                    // the core never sees it.
                    if (!RUST_CORE && !masqueH3 && suites.isNotEmpty()) {
                        put("cipherSuites", suites.joinToString(":"))
                    }
                    // 1.0.6 (PattNG P76, 1cc8e433): curvePreferences
                    // (array) right after cipherSuites, and
                    // enableSessionResumption only when true. The
                    // fork takes curvePreferences only with a
                    // fingerprint of "unsafe" (Go TLS) — otherwise it
                    // ignores them, it does not fail the config.
                    val curves = p.curvePreferences.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                    if (curves.isNotEmpty()) {
                        putJsonArray("curvePreferences") { curves.forEach { add(JsonPrimitive(it)) } }
                    }
                    if (p.enableSessionResumption) put("enableSessionResumption", true)
                    // 3.2.9 (PattNG FmtBase/CoreOutboundBuilder): ECH +
                    // pinning. echConfigList is the pinned base64 ECH
                    // config list; echOutbound is the raw JSON of the
                    // outbound the ECH query goes through — it is NOT
                    // emitted as-is; attachEchOutbounds (assemble)
                    // checks it, appends it and points echSockopt at
                    // its tag.
                    // Rust: stock 0.10.1 rejects echConfigList — ECH
                    // is dropped for this variant (Amir's order,
                    // 2026-11-30). The values stay parsed for the
                    // editor round-trip, but never reach the core.
                    if (!RUST_CORE && p.echConfigList.isNotEmpty()) put("echConfigList", p.echConfigList)
                    if (p.verifyPeerCertByName.isNotEmpty()) put("verifyPeerCertByName", p.verifyPeerCertByName)
                    if (p.pinnedCA256.isNotEmpty()) put("pinnedPeerCertSha256", p.pinnedCA256)
                    if (!RUST_CORE && p.echOutbound.isNotEmpty()) put("echOutbound", p.echOutbound)
                }
            } else if (p.tls == "reality") {
                put("security", "reality")
                putJsonObject("realitySettings") {
                    put("serverName", p.sni.ifEmpty { p.addr })
                    // 1.0.9: cleanNull — see the TLS branch above.
                    put("fingerprint", cleanNull(p.fp).ifEmpty { "chrome" })
                    put("publicKey", p.realityPublicKey)
                    put("shortId", p.realityShortId)
                    if (p.spiderX.isNotEmpty()) put("spiderX", p.spiderX)
                    if (p.mldsa65Verify.isNotEmpty()) put("mldsa65Verify", p.mldsa65Verify)
                }
            }
            // 1.0.5 (PattNG finalMask): generated masks are collected
            // across the branches below and emitted once, so tcp +
            // udp share one finalmask object (the old code emitted
            // tcp only, and a second putJsonObject("finalmask")
            // would have overwritten it). The profile's own
            // finalMask JSON, when set, replaces all of them —
            // exactly like PattNG's CoreOutboundBuilder.
            val tcpMasks = mutableListOf<JsonObject>()
            val udpMasks = mutableListOf<JsonObject>()
            // 3.2.16 (#49): Fragment (3.1.0) split the TLS hello so DPI
            // sees noise — but the pinned core has NO streamSettings
            // .fragment key (its StreamConfig carries `finalmask`,
            // not `fragment`), so the old object was silently ignored
            // and Fragment did nothing. Fragmentation here is a TCP
            // finalmask: packets "tlshello", length/delay ranges
            // (infra/conf/transport_finalmask.go, FragmentMask).
            // 1.0.16 (audit B7): the TCP tlshello fragment mask was
            // added for every transport — the checker rejects
            // finalmask.tcp on KCP/MASQUE ("requires a TCP TLS/
            // REALITY carrier"). Only TCP-based transports get it.
            if (settings.fragmentEnabled && net in setOf("tcp", "ws", "httpupgrade", "xhttp", "splithttp", "grpc")) {
                tcpMasks += buildJsonObject {
                    put("type", "fragment")
                    putJsonObject("settings") {
                        put("packets", "tlshello")
                        put("length", "100-200")
                        put("delay", "10-20")
                    }
                }
            }
            when (net) {
                // 3.2.16 (#52): TCP+HTTP-header obfuscation — the
                // headerType was never parsed, so the header was lost.
                // Shape mirrors PattNG's createTcpHttpRequest.
                "tcp" -> if (p.headerType == "http") {
                    putJsonObject("tcpSettings") {
                        putJsonObject("header") {
                            put("type", "http")
                            putJsonObject("request") {
                                put("version", "1.1")
                                put("method", "GET")
                                putJsonArray("path") {
                                    val paths = p.path.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                                    if (paths.isEmpty()) add(JsonPrimitive("/")) else paths.forEach { add(JsonPrimitive(it)) }
                                }
                                putJsonObject("headers") {
                                    val hosts = p.host.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                                    if (hosts.isNotEmpty()) {
                                        putJsonArray("Host") { hosts.forEach { add(JsonPrimitive(it)) } }
                                    }
                                    putJsonArray("User-Agent") { add(JsonPrimitive("Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.6478.122 Mobile Safari/537.36")) }
                                    putJsonArray("Accept-Encoding") { add(JsonPrimitive("gzip, deflate")) }
                                    putJsonArray("Connection") { add(JsonPrimitive("keep-alive")) }
                                    put("Pragma", "no-cache")
                                }
                            }
                        }
                    }
                }
                "ws" -> putJsonObject("wsSettings") {
                    put("path", p.path.ifEmpty { "/" })
                    // Rust core (1.0.4): `host` inside `headers` is
                    // deprecated — xray-rust warns on every WS outbound
                    // ("use the independent `host` field"). Emit it as
                    // its own field under RUST_CORE.
                    if (RUST_CORE) {
                        put("host", p.host.ifEmpty { p.sni.ifEmpty { p.addr } })
                    } else {
                        putJsonObject("headers") {
                            put("Host", p.host.ifEmpty { p.sni.ifEmpty { p.addr } })
                        }
                    }
                }
                // 3.2.16 (#52): httpupgrade links imported but lost
                // path/host (the core fell back to "/" and the
                // address).
                "httpupgrade" -> putJsonObject("httpupgradeSettings") {
                    put("path", p.path.ifEmpty { "/" })
                    put("host", p.host.ifEmpty { p.sni.ifEmpty { p.addr } })
                }
                // 1.0.1.3: ZedSecure XrayJsonBuilder.streamSettingsBase
                // verbatim — ONE branch for "xhttp" + "splithttp", the
                // settings key is always "xhttpSettings", mode defaults
                // to "auto", and extra is parsed into a JSON OBJECT and
                // emitted only when it parses (PattNG does the same via
                // JsonUtil.parseString). 1.0.1.2 had two separate
                // branches (splithttpSettings is not a real settings
                // key) and emitted extra as a raw STRING — the fork's
                // loader unmarshals "extra" into conf.SplitHTTPConfig,
                // so the string killed the WHOLE core config and Auto
                // died on proxy@14.
                "xhttp", "splithttp" -> putJsonObject("xhttpSettings") {
                    put("path", p.path.ifEmpty { "/" })
                    put("host", p.host.ifEmpty { p.sni.ifEmpty { p.addr } })
                    // 1.0.16 (audit M2): the mode was emitted
                    // verbatim — a typo like "packet" killed the
                    // whole XHTTP settings (checker allowlist:
                    // auto, packet-up, stream-up, stream-one).
                    // Anything else falls back to "auto".
                    put("mode", p.xhttpMode.ifEmpty { "auto" }.lowercase().takeIf {
                        it in setOf("auto", "packet-up", "stream-up", "stream-one")
                    } ?: "auto")
                    p.xhttpExtra.takeIf { it.isNotBlank() }?.let { raw ->
                        (runCatching { Json.parseToJsonElement(raw) }.getOrNull() as? JsonObject)
                            ?.let { extra ->
                                // Rust: the checker rejects "xPadding"
                                // and accepts "xPaddingBytes" — an int
                                // or a "min-max" string. Go links carry
                                // [min, max], so convert the array; a
                                // bare int or string passes through; an
                                // unusable value is dropped, not emitted.
                                if (RUST_CORE && "xPadding" in extra) {
                                    val fixed = extra.toMutableMap()
                                    val value = fixed.remove("xPadding")
                                    val converted = when (value) {
                                        is JsonArray -> {
                                            val nums = value.mapNotNull {
                                                (it as? JsonPrimitive)?.intOrNull
                                            }
                                            if (nums.size == 2) JsonPrimitive("${nums[0]}-${nums[1]}") else null
                                        }
                                        is JsonPrimitive ->
                                            if (value.isString || value.intOrNull != null) value else null
                                        else -> null
                                    }
                                    if (converted != null && "xPaddingBytes" !in fixed) {
                                        fixed["xPaddingBytes"] = converted
                                    }
                                    put("extra", JsonObject(fixed))
                                } else {
                                    put("extra", extra)
                                }
                            }
                    }
                }
                "grpc" -> putJsonObject("grpcSettings") {
                    put("serviceName", p.serviceName)
                    // 1.0.8 (PattNG FmtBase): the gRPC authority —
                    // checker-accepted, the server name the core dials.
                    if (p.authority.isNotBlank()) put("authority", p.authority)
                    // 1.0.1.2 (#110): PattNG sends multiMode only when
                    // the link's mode is "multi" — the old code
                    // hardcoded true, so a link with no mode (like the
                    // live :8446 gRPC link) got multiMode=true. Whether
                    // that link behaves differently needs an on-device
                    // check — see the 1.0.1.2 notes.
                    put("multiMode", p.grpcMode == "multi")
                }
                // 1.0.5 (PattNG KCP): kcpSettings with PattNG's
                // defaults (KcpSettingsBean: mtu 1350, tti 50,
                // uplink 12, downlink 100, congestion false,
                // buffers 1) — only mtu/tti come from the profile.
                // The KCP header + seed are finalmask UDP masks
                // (mkcp-legacy), the seed mask first, like PattNG's
                // CoreOutboundBuilder. The fork's MkcpLegacy Build:
                // empty header + value = AES-128-GCM seed, empty
                // header + empty value = no-op; "wechat-video" maps
                // to "wechat"; any other header fails the whole
                // config, so unknown values are dropped here.
                "kcp" -> {
                    putJsonObject("kcpSettings") {
                        put("mtu", p.kcpMtu.toIntOrNull() ?: 1350)
                        put("tti", p.kcpTti.toIntOrNull() ?: 50)
                        put("uplinkCapacity", 12)
                        put("downlinkCapacity", 100)
                        put("congestion", false)
                        put("readBufferSize", 1)
                        put("writeBufferSize", 1)
                    }
                    val header = p.headerType.lowercase()
                        .let { if (it == "wechat-video") "wechat" else it }
                    if (header in setOf("dns", "dtls", "srtp", "utp", "wechat", "wireguard")) {
                        udpMasks += buildJsonObject {
                            put("type", "mkcp-legacy")
                            putJsonObject("settings") {
                                put("header", header)
                                if (header == "dns") put("value", p.host.ifEmpty { p.sni })
                            }
                        }
                    }
                    // Seed mask first (PattNG reverses [header, seed]).
                    udpMasks.add(
                        0,
                        buildJsonObject {
                            put("type", "mkcp-legacy")
                            if (p.kcpSeed.isNotEmpty()) {
                                putJsonObject("settings") { put("value", p.kcpSeed) }
                            }
                        }
                    )
                }
                // 1.0.6 (PattNG P76, toOutboundMasque): masqueSettings
                // with host/path, request headers (a JSON object with
                // string values only — an invalid value drops the
                // headers instead of failing the outbound, unlike
                // PattNG which returns null), and the WARP object when
                // either key is set (private key = link userinfo).
                "masque" -> putJsonObject("masqueSettings") {
                    if (p.host.isNotBlank()) put("host", p.host)
                    if (p.path.isNotBlank()) put("path", p.path)
                    p.masqueHeaders.takeIf { it.isNotBlank() }?.let { raw ->
                        (runCatching { Json.parseToJsonElement(raw) }.getOrNull() as? JsonObject)
                            ?.takeIf { obj -> obj.values.all { it is JsonPrimitive && it.isString } }
                            ?.let { obj ->
                                putJsonObject("headers") {
                                    obj.forEach { (k, v) -> put(k, (v as JsonPrimitive).content) }
                                }
                            }
                    }
                    // 1.0.16 (audit M6): the old OR-guard emitted
                    // warp with an empty privateKey when only the
                    // public key was set. A private key is required
                    // — no warp block without one, no empty publicKey.
                    if (p.id.isNotEmpty()) {
                        putJsonObject("warp") {
                            put("privateKey", p.id)
                            if (p.masqueWarpPublicKey.isNotEmpty()) put("publicKey", p.masqueWarpPublicKey)
                            putJsonArray("address") {
                                masqueLocalAddresses(p, settings).forEach { add(JsonPrimitive(it)) }
                            }
                        }
                    }
                }
            }
            // 1.0.5 (PattNG finalMask): the profile's own finalMask
            // JSON wins over every generated mask; otherwise emit
            // the collected tcp/udp masks. An unparseable value
            // falls back to the generated masks, never to a broken
            // config.
            val customMask = p.finalMaskJson.takeIf { it.isNotBlank() }?.let { raw ->
                runCatching { Json.parseToJsonElement(raw) }.getOrNull() as? JsonObject
            }?.let { if (RUST_CORE) normalizeRustFinalMask(it) else it }
            if (customMask != null) {
                put("finalmask", customMask)
            } else if (tcpMasks.isNotEmpty() || udpMasks.isNotEmpty()) {
                putJsonObject("finalmask") {
                    if (tcpMasks.isNotEmpty()) putJsonArray("tcp") { tcpMasks.forEach { add(it) } }
                    if (udpMasks.isNotEmpty()) putJsonArray("udp") { udpMasks.forEach { add(it) } }
                }
            }
        }
    }

    /**
     * True when [addr] is exempt from the rust core's plaintext rule
     * (model.rs is_xray_plaintext_server_exempt): a private /
     * loopback / link-local IP, or a domain under one of the private
     * suffixes (lan, localdomain, example, invalid, localhost, test,
     * local, home.arpa, internal). A public IP or a public-suffix
     * domain (example.com) is NOT exempt — the checker rejects
     * plaintext VLESS/Trojan to it.
     */
    private fun isPlaintextServerExempt(addr: String): Boolean {
        val a = addr.trim().trim('[', ']').lowercase()
        val v4 = a.split(".")
        if (v4.size == 4 && v4.all { it.toIntOrNull() in 0..255 }) {
            val o1 = v4[0].toInt()
            val o2 = v4[1].toInt()
            return o1 == 10 || o1 == 127 ||
                (o1 == 172 && o2 in 16..31) ||
                (o1 == 192 && o2 == 168) ||
                (o1 == 169 && o2 == 254)
        }
        if (':' in a) {
            // IPv6 literal: loopback, fc00::/7 (unique-local) and
            // fe80::/10 (link-local) are exempt; the rest is public.
            return a == "::1" || a.startsWith("fc") || a.startsWith("fd") ||
                a.startsWith("fe8") || a.startsWith("fe9") ||
                a.startsWith("fea") || a.startsWith("feb")
        }
        val domain = a.trimEnd('.')
        val suffixes = listOf(
            "lan", "localdomain", "example", "invalid", "localhost",
            "test", "local", "home.arpa", "internal",
        )
        return suffixes.any { domain == it || domain.endsWith(".$it") }
    }

    /**
     * One proxy outbound for [p]. [tag] is "proxy" for a single hop and
     * "proxy-chain-<i>" for chain hops (PattNG tags the exit "proxy" and
     * the rest "proxy-<main>-<i>"). [dialerProxy] names the outbound
     * this hop's connection to its server goes through — the next hop
     * toward the entry; null for the entry hop, which dials directly.
     * Internal (not private) so the Aether exit-node outbound can be
     * built the same way a chain hop is (3.2.10).
     */
    internal fun outbound(
        p: Parsed,
        tag: String,
        dialerProxy: String? = null,
        settings: XraySettings = XraySettings(),
    ): JsonObject? {
        // 1.0.16 (audit W1): the 1.0.9 validator only guarded Auto —
        // a single/chain profile carrying a value the core rejects
        // (bad UUID, VMess security, empty Hy2 auth / Reality key /
        // WG key, bad SS method) built a config that failed at core
        // start. Refuse the build here so every path reports it
        // instead; buildAutoSelect already skips such members.
        coreRejectReason(p)?.let { return null }
        // Rust: the checker rejects plaintext VLESS/Trojan to a public
        // server (IP or public-suffix domain — see
        // isPlaintextServerExempt). Refuse the build so the caller
        // reports it instead of starting a core that fails at build
        // time. A VLESS user with a real encryption is exempt too.
        if (RUST_CORE && p.proto in setOf("vless", "trojan") && p.tls !in setOf("tls", "reality")) {
            // 1.0.28 (audit #274): only a well-formed encryption
            // string counts as encrypted — garbage used to pass
            // this gate and die at core start instead.
            val vlessEncrypted = p.proto == "vless" &&
                p.encryption.isNotBlank() && p.encryption != "none" &&
                isValidVlessEncryption(p.encryption)
            if (!vlessEncrypted && !isPlaintextServerExempt(p.addr)) return null
        }
        // Chain hop: Xray reads dialerProxy ONLY from
        // streamSettings.sockopt — the outbound object itself has no
        // "sockopt" field, and an unknown key there is silently ignored
        // (the hop would then dial its server directly).
        // 1.0.6 (PattNG P76 TcpUserTimeoutRule): sockopt is built
        // whenever a chain hop exists OR a TCP user timeout applies
        // (TCP only — never for WireGuard/Hysteria2, never for KCP).
        val timeout = TcpUserTimeoutRule.valueOf(p)
        val sockopt: JsonObject? = if (dialerProxy != null || timeout != null) {
            buildJsonObject {
                if (dialerProxy != null) put("dialerProxy", dialerProxy)
                if (timeout != null) put("tcpUserTimeout", timeout)
            }
        } else null
        val stream = streamSettings(p, settings).let { base ->
            if (sockopt != null) JsonObject(base + ("sockopt" to sockopt)) else base
        }
        fun withProxy(body: JsonObjectBuilder.() -> Unit): JsonObject = buildJsonObject {
            put("tag", tag)
            body()
            put("streamSettings", stream)
            // MUX (3.1.0): several streams over one connection.
            // 3.2.0: concurrency + XUDP concurrency from settings.
            // 1.0.1.18 (H5): never on a VLESS Vision flow — the server
            // drops muxed Vision with "common/mux: unexpected network
            // TCP" (3x-ui #6418), so the tunnel comes up with zero
            // traffic — and never on SOCKS/HTTP outbounds, where mux
            // is meaningless. 1.0.6 (PattNG P76): never on MASQUE
            // either (PattNG forces muxEnabled = false for it).
            if (settings.muxEnabled && p.proto !in setOf("socks", "http", "masque") &&
                p.flow !in setOf("xtls-rprx-vision", "xtls-rprx-vision-udp443")
            ) {
                putJsonObject("mux") {
                    put("enabled", true)
                    put("concurrency", settings.muxConcurrency)
                    put("xudpConcurrency", settings.muxXudpConcurrency)
                }
            }
        }
        return when (p.proto) {
            "vless" -> withProxy {
                put("protocol", "vless")
                putJsonObject("settings") {
                    putJsonArray("vnext") {
                        add(buildJsonObject {
                            put("address", p.addr)
                            put("port", p.port)
                            putJsonArray("users") {
                                add(buildJsonObject {
                                    put("id", p.id)
                                    put("encryption", p.encryption.ifBlank { "none" })
                                    put("flow", p.flow)
                                    // 3.2.0 (PattNG mux XUDP QUIC): Xray's
                                    // MuxConfig has NO quic field (verified
                                    // against xray-core infra/conf/xray.go:
                                    // only enabled/concurrency/
                                    // xudpConcurrency/xudpProxyUDP443).
                                    // The real QUIC-style XUDP switch is
                                    // the VLESS user's packetEncoding.
                                    if (settings.muxXudpQuic) {
                                        put("packetEncoding", "xudp")
                                    }
                                })
                            }
                        })
                    }
                }
            }
            "vmess" -> withProxy {
                put("protocol", "vmess")
                putJsonObject("settings") {
                    putJsonArray("vnext") {
                        add(buildJsonObject {
                            put("address", p.addr)
                            put("port", p.port)
                            putJsonArray("users") {
                                add(buildJsonObject {
                                    put("id", p.id)
                                    put("alterId", 0)
                                    // 1.0.5 (PattNG VMess): the security
                                    // from the link/editor ("scy") — the
                                    // old code hardcoded "auto".
                                    put("security", p.vmessSecurity.ifEmpty { "auto" })
                                })
                            }
                        })
                    }
                }
            }
            "trojan" -> withProxy {
                put("protocol", "trojan")
                putJsonObject("settings") {
                    putJsonArray("servers") {
                        add(buildJsonObject {
                            put("address", p.addr)
                            put("port", p.port)
                            put("password", p.id)
                        })
                    }
                }
            }
            "ss" -> withProxy {
                put("protocol", "shadowsocks")
                putJsonObject("settings") {
                    putJsonArray("servers") {
                        add(buildJsonObject {
                            put("address", p.addr)
                            put("port", p.port)
                            put("method", p.id.substringBefore(":"))
                            put("password", p.id.substringAfter(":", ""))
                        })
                    }
                }
            }
            // 3.2.0 (PattNG): SOCKS / HTTP proxy outbounds.
            "socks", "http" -> withProxy {
                put("protocol", p.proto)
                putJsonObject("settings") {
                    putJsonArray("servers") {
                        add(buildJsonObject {
                            put("address", p.addr)
                            put("port", p.port)
                            val user = p.id.substringBefore(":")
                            val pass = p.id.substringAfter(":", "")
                            if (user.isNotEmpty()) {
                                putJsonArray("users") {
                                    add(buildJsonObject {
                                        put("user", user)
                                        put("pass", pass)
                                    })
                                }
                            }
                        })
                    }
                }
            }
            // 3.2.0 (PattNG): Hysteria2 (UDP + TLS; no mux).
            // 3.2.30 fixed the stream network ("hysteria", not
            // "udp") — but Hysteria2 still never connected, and
            // Auto (whose first member is the Hysteria2 link) died
            // with it. 1.0.2, root-caused against PattNG + the fork
            // (CluvexStudio/Xray-core @ 7b4c3ceb1534):
            //  1. The fork has NO "hysteria2" protocol at all:
            //     infra/conf/xray.go registers only "hysteria" ->
            //     HysteriaClientConfig{version, address, port}
            //     (version MUST be 2), and proxy/ has no hysteria2
            //     package. "hysteria2" made the core reject the
            //     whole config, so every Hysteria2 single connect
            //     AND every Auto group failed at build time.
            //     PattNG does exactly this: protocol "hysteria",
            //     settings {version: 2, address, port}.
            //  2. That client config has NO password field: the
            //     password lives only in the transport config as
            //     streamSettings.hysteriaSettings.auth
            //     (transport/internet/hysteria Config.Auth).
            //     PattNG: HysteriaSettingsBean(version = 2, auth).
            //  3. No ALPN: the fork's hysteria dialer sets no ALPN
            //     itself (no NextProtos/h3 in dialer.go), so the
            //     QUIC handshake needs tlsSettings.alpn ["h3"] —
            //     PattNG forces alpn = "h3" in toOutboundHysteria2.
            //  4. Salamander obfs: PattNG puts it in
            //     streamSettings.finalmask.udp as a mask
            //     {type: "salamander", settings: {password}}; the
            //     fork's finalmask has a salamander mask
            //     (transport/internet/finalmask/salamander).
            "hysteria2" -> buildJsonObject {
                put("tag", tag)
                put("protocol", "hysteria")
                putJsonObject("settings") {
                    put("version", 2)
                    put("address", p.addr)
                    put("port", p.port)
                }
                putJsonObject("streamSettings") {
                    put("network", "hysteria")
                    put("security", "tls")
                    putJsonObject("tlsSettings") {
                        put("serverName", p.sni.ifEmpty { p.addr })
                        putJsonArray("alpn") {
                            val alpn = p.alpn.ifEmpty { "h3" }
                            alpn.split(",").forEach { add(JsonPrimitive(it.trim())) }
                        }
                        // 1.0.6 (PattNG P76): curvePreferences +
                        // enableSessionResumption ride the Hysteria2
                        // tlsSettings too (same TlsSettingsBean).
                        val curves = p.curvePreferences.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                        if (curves.isNotEmpty()) {
                            putJsonArray("curvePreferences") { curves.forEach { add(JsonPrimitive(it)) } }
                        }
                        if (p.enableSessionResumption) put("enableSessionResumption", true)
                        // 3.2.9: allowInsecure is removed in this core —
                        // never emitted (see streamSettings). Pinning and
                        // ECH fields are honoured when the link carries
                        // them (PattNG applies its ECH outbound to
                        // Hysteria2 too, whose blank security is TLS).
                        if (p.pinnedCA256.isNotEmpty()) put("pinnedPeerCertSha256", p.pinnedCA256)
                        if (p.verifyPeerCertByName.isNotEmpty()) put("verifyPeerCertByName", p.verifyPeerCertByName)
                        // Rust: stock 0.10.1 rejects echConfigList —
                        // ECH is dropped for this variant (see above).
                        if (!RUST_CORE && p.echConfigList.isNotEmpty()) put("echConfigList", p.echConfigList)
                        if (!RUST_CORE && p.echOutbound.isNotEmpty()) put("echOutbound", p.echOutbound)
                    }
                    putJsonObject("hysteriaSettings") {
                        put("version", 2)
                        put("auth", p.id)
                    }
                    // 1.0.8 (slice 5): the finalmask is a MERGE —
                    // the profile's verbatim JSON supplies the parts
                    // it defines; the generated salamander mask, the
                    // udphop mask and the quicParams from the new
                    // Hysteria2 fields fill the rest (verbatim wins).
                    buildHy2FinalMask(p)?.let { put("finalmask", it) }
                    if (sockopt != null) put("sockopt", sockopt)
                }
            }
            // 3.2.0 (PattNG): WireGuard (no streamSettings, no mux).
            // 3.2.11 (PattNG CoreOutboundBuilder:426-436): with IPv6
            // off, IPv6 addresses and ::/0 are dropped from the
            // WireGuard addresses + allowed IPs.
            "wg" -> buildJsonObject {
                put("tag", tag)
                put("protocol", "wireguard")
                putJsonObject("settings") {
                    put("secretKey", p.id)
                    putJsonArray("address") {
                        val addrs = p.wgAddress.split(",")
                            .map { it.trim() }
                            .filter { it.isNotEmpty() }
                        // With IPv6 off and an IPv6-only address list,
                        // keep the original list: an empty array is an
                        // invalid config, the connect itself then fails
                        // instead of the build.
                        val kept = addrs.filter { settings.ipv6Enabled || !it.contains(":") }
                        (kept.ifEmpty { addrs }).forEach { add(JsonPrimitive(it)) }
                    }
                    putJsonArray("peers") {
                        add(buildJsonObject {
                            put("publicKey", p.wgPublicKey)
                            // An IPv6 endpoint needs brackets: "[addr]:port".
                            val host = if (':' in p.addr) "[${p.addr}]" else p.addr
                            put("endpoint", "$host:${p.port}")
                            putJsonArray("allowedIPs") {
                                val allowed = p.wgAllowedIps.ifEmpty { "0.0.0.0/0,::/0" }
                                    .split(",")
                                    .map { it.trim() }
                                    .filter { it.isNotEmpty() }
                                val kept = allowed.filter { settings.ipv6Enabled || !it.contains(":") }
                                (kept.ifEmpty { allowed }).forEach { add(JsonPrimitive(it)) }
                            }
                            if (p.wgPresharedKey.isNotEmpty()) {
                                put("preSharedKey", p.wgPresharedKey)
                            }
                        })
                    }
                    p.wgMtu.toIntOrNull()?.let {
                        // Rust: the checker only accepts MTU 1280..1420.
                        put("mtu", if (RUST_CORE) it.coerceIn(1280, 1420) else it)
                    }
                    if (p.wgReserved.isNotEmpty()) {
                        // 1.0.16 (audit M7): WireGuard expects
                        // exactly 3 reserved bytes in 0..255 — an
                        // out-of-range or short list was emitted
                        // verbatim and risked a core reject. Drop
                        // the key (with a log line) instead.
                        val reserved = p.wgReserved.split(",")
                            .mapNotNull { it.trim().toIntOrNull() }
                            .filter { it in 0..255 }
                        if (reserved.size == 3) {
                            putJsonArray("reserved") {
                                reserved.forEach { add(JsonPrimitive(it)) }
                            }
                        } else {
                            AppLog.w("XrayConfig", "WireGuard reserved must be 3 bytes 0..255, dropping: ${p.wgReserved}")
                        }
                    }
                    // 1.0.8 (PattNG WireguardFmt): remote DNS — bare
                    // IP literals only, no default when unset.
                    wgRemoteDnsServers(p, settings).takeIf { it.isNotEmpty() }?.let { dns ->
                        putJsonArray("remoteDNS") { dns.forEach { add(JsonPrimitive(it)) } }
                    }
                    // 1.0.31 (AmneziaWG, DMcore 0.11.3): framing the
                    // core applies on top of WireGuard — only when
                    // configured and active. An invalid imported
                    // value is dropped (with a log line) so the
                    // profile still builds as plain WireGuard, like
                    // `reserved` above. The core defaults the MTU
                    // to 1280 for an active awg config with no mtu.
                    if (p.wgAwg.isNotEmpty()) {
                        if (Awg.isValid(p.wgAwg)) {
                            Awg.jsonObject(p.wgAwg)?.let { put("awg", it) }
                        } else {
                            AppLog.w("XrayConfig", "WireGuard awg invalid, dropping: ${p.wgAwg}")
                        }
                    }
                }
                // 1.0.8 (PattNG): a profile finalMask rides WireGuard
                // too — but only its udp masks; the checker rejects
                // finalmask.tcp on a UDP protocol.
                val wgMask = wgUdpFinalMask(p)
                if (sockopt != null || wgMask != null) {
                    putJsonObject("streamSettings") {
                        if (sockopt != null) put("sockopt", sockopt)
                        if (wgMask != null) put("finalmask", wgMask)
                    }
                }
            }
            // 1.0.6 (PattNG P76, toOutboundMasque): protocol "masque",
            // settings address/port/remoteDNS (IP literals only —
            // remoteDnsServers validates, with the defaults as
            // fallback). streamSettings (network "masque" +
            // masqueSettings + tlsSettings) comes from withProxy.
            "masque" -> withProxy {
                put("protocol", "masque")
                putJsonObject("settings") {
                    put("address", p.addr)
                    put("port", p.port)
                    putJsonArray("remoteDNS") {
                        masqueRemoteDnsServers(p, settings).forEach { add(JsonPrimitive(it)) }
                    }
                }
            }
            // 1.0.6 (PattNG P76, CustomOutboundFmt): one outbound
            // object, stored as-written. The JSON goes in verbatim —
            // only the tag is forced, and a chain hop's dialerProxy
            // is merged into its streamSettings.sockopt (the
            // asWritten step: the app's changes on top of the
            // written JSON, nothing else). build() does NOT take
            // the whole-config shortcut for this proto — it falls
            // through to assemble() with the normal inbounds.
            "custom-outbound" -> {
                val raw = runCatching { Json.parseToJsonElement(p.customOutboundJson) }
                    .getOrNull() as? JsonObject ?: return null
                val merged = raw.toMutableMap()
                merged["tag"] = JsonPrimitive(tag)
                if (sockopt != null) {
                    val existing = (raw["streamSettings"] as? JsonObject)?.toMutableMap() ?: mutableMapOf()
                    val existingSockopt = (existing["sockopt"] as? JsonObject)?.toMutableMap() ?: mutableMapOf()
                    sockopt.forEach { (k, v) -> existingSockopt[k] = v }
                    existing["sockopt"] = JsonObject(existingSockopt)
                    merged["streamSettings"] = JsonObject(existing)
                }
                JsonObject(merged)
            }
            else -> null
        }
    }

    /**
     * Full Xray config JSON for one link, with a SOCKS inbound on [socksPort].
     * When [geoAvailable] is true (geoip.dat + geosite.dat downloaded into
     * the core asset dir), a geo-based rule is added (block known ad
     * domains); when geo is missing the config stays minimal and the core
     * runs fine without it — connecting is never blocked on geo.
     */
    fun build(
        link: String,
        socksPort: Int,
        geoAvailable: Boolean = false,
        settings: XraySettings = XraySettings(),
    ): String? {
        val p = parse(link) ?: return null
        // 3.2.0 (PattNG): a custom-JSON profile IS the whole config.
        // The user supplies the full Xray JSON (it must include a SOCKS
        // inbound on the connect port for the tun bridge to work).
        // 1.0.1.18 (L5): that requirement was only a comment — a JSON
        // without the inbound connected the tunnel into a port nothing
        // listens on (zero traffic, no error). Refuse it here instead.
        if (p.proto == "custom") {
            if (!hasSocksInboundOnPort(p.customJson, socksPort)) return null
            return p.customJson
        }
        val ob = outbound(p, "proxy", settings = settings) ?: return null
        return assemble(listOf(ob), socksPort, geoAvailable, settings)
    }

    /**
     * True when the custom JSON has a SOCKS (or mixed) inbound listening
     * on [port] — the inbound the tun bridge forwards into (L5).
     */
    private fun hasSocksInboundOnPort(json: String, port: Int): Boolean {
        return try {
            val inbounds = JSONObject(json).optJSONArray("inbounds") ?: return false
            for (i in 0 until inbounds.length()) {
                val inbound = inbounds.optJSONObject(i) ?: continue
                val protocol = inbound.optString("protocol")
                if (protocol != "socks" && protocol != "mixed") continue
                if (inbound.optInt("port", -1) == port) return true
            }
            false
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Full Xray config JSON for a proxy chain (PattNG PROXYCHAIN).
     * [links] are in the order the user picked them: entry first, exit
     * last. The outbounds are built exit-first (PattNG resolves a chain
     * exit-to-entry): the exit carries the traffic under tag "proxy"
     * (so the traffic counters and the default route keep working), and
     * each hop dials its server through the next hop toward the entry
     * (sockopt.dialerProxy). A chain is built whole or not at all: one
     * unparseable hop refuses the whole chain, so traffic never takes a
     * shorter path than the chain names.
     */
    fun buildChain(
        links: List<String>,
        socksPort: Int,
        geoAvailable: Boolean = false,
        settings: XraySettings = XraySettings(),
    ): String? {
        if (links.size < 2) return links.firstOrNull()?.let { build(it, socksPort, geoAvailable, settings) }
        val parsed = links.map { parse(it) ?: return null }
        val resolved = parsed.reversed() // exit first, entry last
        val outbounds = resolved.mapIndexed { i, p ->
            val tag = if (i == 0) "proxy" else "proxy-chain-$i"
            // Hop i dials its server through hop i+1 (toward the entry);
            // the entry hop (last) dials directly.
            val dialerProxy = if (i < resolved.size - 1) "proxy-chain-${i + 1}" else null
            outbound(p, tag, dialerProxy, settings) ?: return null
        }
        return assemble(outbounds, socksPort, geoAvailable, settings)
    }

    /** One link → [build]; several → [buildChain]. */
    fun buildLinks(
        links: List<String>,
        socksPort: Int,
        geoAvailable: Boolean = false,
        settings: XraySettings = XraySettings(),
    ): String? {
        return when {
            links.isEmpty() -> null
            links.size == 1 -> build(links[0], socksPort, geoAvailable, settings)
            else -> buildChain(links, socksPort, geoAvailable, settings)
        }
    }

    /**
     * 1.0.9: the core validates the WHOLE Auto config up front — one
     * bad member fails the start for all 195 (the 1.0.8 report:
     * "invalid UUID" x6, "invalid Hysteria authentication value",
     * fingerprint `null` x3, "unsupported VMess AEAD security").
     * The checker proves the triggers (probe109.py): an empty
     * VLESS/VMess id, a VMess security of none/zero, an empty Hy2
     * auth, a fingerprint of the literal string "null". The fork
     * checker ACCEPTS a non-empty non-UUID id, so the strict
     * 36-char UUID refusal that used to sit here contradicted the
     * 1.0.20 editor change (ManualConfigDialog stopped demanding
     * strict UUIDs because panels issue non-UUID ids): such
     * profiles imported and edited fine, then build() refused them
     * and Auto silently skipped them. Only an EMPTY id is refused
     * now. A member failing any of these can never connect
     * through this core, so it is skipped with a log line instead
     * of killing the group. Chains are NOT filtered — a chain hop
     * is the user's explicit route, dropping it would silently
     * change where the traffic goes.
     */
    private val VMESS_AEAD_SECURITIES = setOf("auto", "aes-128-gcm", "chacha20-poly1305")

    // Shadowsocks methods the rust core accepts (checker error text,
    // verified 1.0.16): the 2022-blake3 set, the two AES-GCMs and the
    // two ChaCha variants — plus Xray's chacha20-ietf alias.
    // Internal (not private) so the SS editor can offer exactly
    // this set as a dropdown (1.0.28, audit #275).
    internal val SS_METHODS = setOf(
        "2022-blake3-aes-128-gcm", "2022-blake3-aes-256-gcm",
        "2022-blake3-chacha20-poly1305", "aes-128-gcm", "aes-256-gcm",
        "chacha20-poly1305", "xchacha20-poly1305", "chacha20-ietf-poly1305",
    )

    /**
     * 1.0.28 (audit #274/#275 + one-liners): save-time validators
     * for the manual editors. buildManualLink
     * (ManualConfigDialog.kt) calls these and refuses the save
     * (its error state) when one fails, so a value the emitter
     * would silently drop never reaches the stored profile.
     * coreRejectReason uses the encryption/method ones too, so
     * Auto skips — and single connects refuse — a member the
     * core would reject instead of dying at core start.
     */
    internal fun isValidVlessEncryption(value: String): Boolean {
        val v = value.trim()
        // Blank/"none" = no encryption (the outbound emits "none").
        if (v.isEmpty() || v == "none") return true
        // Client string (Xray VLESS Encryption):
        // mlkem768x25519plus.<mode>.<rtt>[.<padding>...].<key>[.<key>...]
        // mode = native/xorpub/random, rtt = 0rtt/1rtt, then at
        // least one key (padding blocks sit between rtt and key).
        val parts = v.split(".")
        return parts.size >= 4 && parts[0] == "mlkem768x25519plus" &&
            parts[1] in setOf("native", "xorpub", "random") &&
            parts[2] in setOf("0rtt", "1rtt")
    }

    internal fun isValidSsMethod(method: String): Boolean =
        method.trim().lowercase() in SS_METHODS

    internal fun isValidWgReserved(value: String): Boolean {
        val v = value.trim()
        if (v.isEmpty()) return true
        val parts = v.split(",")
        return parts.size == 3 && parts.all {
            it.trim().toIntOrNull()?.let { n -> n in 0..255 } == true
        }
    }

    internal fun isValidWgMtu(value: String): Boolean {
        val v = value.trim()
        if (v.isEmpty()) return true
        val mtu = v.toIntOrNull() ?: return false
        // Rust: the checker only accepts 1280..1420 (the emitter
        // clamps); the Go core takes any positive MTU.
        return if (RUST_CORE) mtu in 1280..1420 else mtu > 0
    }

    internal fun isValidWgAwg(value: String): Boolean = Awg.isValid(value)

    /**
     * AmneziaWG 3.1 framing (1.0.31, DMcore 0.11.3) — the `awg`
     * object the core parses from a WireGuard outbound's settings
     * (DMcore parser.rs `parse_wireguard_awg`, model.rs
     * `WireguardAmneziaSettings::validate`):
     * - Jc: junk packets before every handshake initiation, 0..=32.
     * - Jmin/Jmax: junk packet size range in bytes, Jmin <= Jmax,
     *   Jmax <= 1280; Jc > 0 needs Jmax > 0.
     * - S1–S4: random-byte prefixes on initiation / response /
     *   cookie-reply / transport packets, 0..=1280.
     * - H1–H4: magic headers replacing the 4-byte type field — a
     *   single u32 or a "lo-hi" range; (0,0) or exactly the standard
     *   type value (1–4) means disabled. Active ranges must be
     *   pairwise disjoint and must not contain another type's
     *   standard value.
     * The core hard-errors on a non-blank HeaderProtectionKey and
     * warns+ignores I1–I5, content padding, custom timings, random
     * trailers and DisableCookies — this app never emits any of
     * those. On the link the values ride as individual `jc` /
     * `jmin` / … / `h1`–`h4` query params (either casing) or one
     * `awg` JSON-object param; they are stored as the canonical
     * JSON object text, with only non-zero keys. The editor writes
     * the individual params; the emitter writes the object.
     */
    internal object Awg {
        /** Editor field keys (ManualConfigDialog / WgEditor). */
        val FIELD_KEYS = listOf(
            "awgJc", "awgJmin", "awgJmax",
            "awgS1", "awgS2", "awgS3", "awgS4",
            "awgH1", "awgH2", "awgH3", "awgH4",
        )

        /** Canonical JSON keys, in the core's order. */
        private val JSON_KEYS = listOf(
            "Jc", "Jmin", "Jmax", "S1", "S2", "S3", "S4",
            "H1", "H2", "H3", "H4",
        )

        /** Parsed awg values; H ranges are (lo, hi), single = (v, v). */
        private data class Values(
            val jc: Long = 0,
            val jmin: Long = 0,
            val jmax: Long = 0,
            val s1: Long = 0,
            val s2: Long = 0,
            val s3: Long = 0,
            val s4: Long = 0,
            val h1: Pair<Long, Long> = 0L to 0L,
            val h2: Pair<Long, Long> = 0L to 0L,
            val h3: Pair<Long, Long> = 0L to 0L,
            val h4: Pair<Long, Long> = 0L to 0L,
        )

        /** A plain non-negative integer within [max], else null. */
        private fun parseCount(text: String?, max: Long): Long? {
            val t = text?.trim() ?: return null
            if (t.isEmpty()) return null
            return t.toLongOrNull()?.takeIf { it in 0..max }
        }

        /** A magic header: a single u32 or a "lo-hi" range, else null. */
        private fun parseHeader(text: String?): Pair<Long, Long>? {
            val t = text?.trim() ?: return null
            if (t.isEmpty()) return null
            val (lo, hi) = if ('-' in t) {
                val parts = t.split('-', limit = 2)
                if (parts.size != 2) return null
                val a = parts[0].trim().toLongOrNull() ?: return null
                val b = parts[1].trim().toLongOrNull() ?: return null
                a to b
            } else {
                val v = t.toLongOrNull() ?: return null
                v to v
            }
            if (lo !in 0..4294967295L || hi !in 0..4294967295L || lo > hi) return null
            return lo to hi
        }

        private fun isHeaderDisabled(h: Pair<Long, Long>, standard: Long): Boolean =
            (h.first == 0L && h.second == 0L) || (h.first == standard && h.second == standard)

        /** Canonical JSON text for raw key → text values: bad values
         * are dropped (import leniency — one bad param must not kill
         * the link), only non-zero keys are kept. */
        private fun canonical(raw: Map<String, String>): String {
            val counts = mutableMapOf<String, Long>()
            for (key in listOf("Jc", "Jmin", "Jmax", "S1", "S2", "S3", "S4")) {
                val max = if (key == "Jc") 255L else 65535L
                parseCount(raw[key], max)?.takeIf { it > 0L }?.let { counts[key] = it }
            }
            val headers = mutableMapOf<String, Pair<Long, Long>>()
            for (key in listOf("H1", "H2", "H3", "H4")) {
                parseHeader(raw[key])?.takeIf { it.first != 0L || it.second != 0L }
                    ?.let { headers[key] = it }
            }
            if (counts.isEmpty() && headers.isEmpty()) return ""
            return buildJsonObject {
                for (key in JSON_KEYS) {
                    counts[key]?.let { put(key, it) }
                    headers[key]?.let { (lo, hi) ->
                        if (lo == hi) put(key, lo) else put(key, "$lo-$hi")
                    }
                }
            }.toString()
        }

        /** Link query → canonical JSON text. The `awg` JSON-object
         * param is the base; individual jc/jmin/…/h1–h4 params
         * override it per key. Unknown keys are ignored (the core
         * rejects unknown `awg` fields). */
        fun fromQuery(q: Map<String, String>): String {
            val raw = mutableMapOf<String, String>()
            q["awg"]?.let { text ->
                (runCatching { Json.parseToJsonElement(text) }.getOrNull() as? JsonObject)
                    ?.forEach { (k, v) ->
                        if (k in JSON_KEYS && v is JsonPrimitive) raw[k] = v.content
                    }
            }
            for (key in JSON_KEYS) {
                val v = q[key] ?: q[key.lowercase(Locale.ROOT)] ?: continue
                if (v.isNotBlank()) raw[key] = v.trim()
            }
            return canonical(raw)
        }

        /** Editor fields → canonical JSON text. Unlike [fromQuery]
         * this PRESERVES unparseable values as strings, so
         * [isValid] rejects them at save instead of the editor
         * silently dropping what the user typed. */
        fun fromFields(get: (String) -> String): String {
            val raw = mutableMapOf<String, String>()
            for ((field, key) in FIELD_KEYS.zip(JSON_KEYS)) {
                val v = get(field).trim()
                if (v.isNotEmpty()) raw[key] = v
            }
            if (raw.isEmpty()) return ""
            return buildJsonObject {
                for ((key, text) in raw) {
                    val n = text.toLongOrNull()
                    if (n != null) put(key, n) else put(key, text)
                }
            }.toString()
        }

        /** Canonical JSON text → editor field values. */
        fun toFields(json: String): Map<String, String> {
            if (json.isBlank()) return emptyMap()
            val obj = runCatching { Json.parseToJsonElement(json) }.getOrNull() as? JsonObject
                ?: return emptyMap()
            val out = mutableMapOf<String, String>()
            for ((field, key) in FIELD_KEYS.zip(JSON_KEYS)) {
                val el = obj[key] as? JsonPrimitive ?: continue
                if (!el.isString && el.content.toLongOrNull() == null) continue
                val text = el.content
                if (text.isNotEmpty() && text != "0") out[field] = text
            }
            return out
        }

        /** Strict parse of canonical JSON text: null when it is not
         * an object or any known key is unparseable/out of range. */
        private fun fromJson(json: String): Values? {
            val obj = runCatching { Json.parseToJsonElement(json) }.getOrNull() as? JsonObject
                ?: return null
            var jc = 0L
            var jmin = 0L
            var jmax = 0L
            var s1 = 0L
            var s2 = 0L
            var s3 = 0L
            var s4 = 0L
            var h1 = 0L to 0L
            var h2 = 0L to 0L
            var h3 = 0L to 0L
            var h4 = 0L to 0L
            for ((key, el) in obj) {
                if (key !in JSON_KEYS) continue
                val prim = el as? JsonPrimitive ?: return null
                val text = prim.content
                if (key.startsWith("H")) {
                    val h = parseHeader(text) ?: return null
                    when (key) {
                        "H1" -> h1 = h
                        "H2" -> h2 = h
                        "H3" -> h3 = h
                        else -> h4 = h
                    }
                } else {
                    val max = if (key == "Jc") 255L else 65535L
                    val n = parseCount(text, max) ?: return null
                    when (key) {
                        "Jc" -> jc = n
                        "Jmin" -> jmin = n
                        "Jmax" -> jmax = n
                        "S1" -> s1 = n
                        "S2" -> s2 = n
                        "S3" -> s3 = n
                        else -> s4 = n
                    }
                }
            }
            return Values(jc, jmin, jmax, s1, s2, s3, s4, h1, h2, h3, h4)
        }

        /** The core's `WireguardAmneziaSettings::validate`, mirrored:
         * the first problem, or null when the values are fine. */
        private fun validate(v: Values): String? {
            if (v.jc > 32) return "Jc must be 0..=32"
            if (v.jmin > v.jmax) return "Jmin must not exceed Jmax"
            if (v.jmax > 1280) return "Jmax must be 0..=1280"
            if (v.jc > 0 && v.jmax == 0L) return "Jc needs Jmax > 0"
            for ((field, size) in listOf("S1" to v.s1, "S2" to v.s2, "S3" to v.s3, "S4" to v.s4)) {
                if (size > 1280) return "$field must be 0..=1280"
            }
            val headers = listOf(
                Triple("H1", v.h1, 1L),
                Triple("H2", v.h2, 2L),
                Triple("H3", v.h3, 3L),
                Triple("H4", v.h4, 4L),
            )
            for ((field, header, standard) in headers) {
                if (header.first > header.second) return "$field range start must not exceed end"
                if (isHeaderDisabled(header, standard)) continue
                for (other in listOf(1L, 2L, 3L, 4L)) {
                    if (other != standard && other in header.first..header.second) {
                        return "$field range must not contain the standard type value $other"
                    }
                }
            }
            for (i in headers.indices) {
                val (fieldA, headerA, standardA) = headers[i]
                if (isHeaderDisabled(headerA, standardA)) continue
                for (j in i + 1 until headers.size) {
                    val (fieldB, headerB, standardB) = headers[j]
                    if (isHeaderDisabled(headerB, standardB)) continue
                    if (headerA.first <= headerB.second && headerB.first <= headerA.second) {
                        return "$fieldA range overlaps $fieldB; magic-header ranges must not overlap"
                    }
                }
            }
            return null
        }

        /** True when the stored text is empty or a valid awg object. */
        fun isValid(json: String): Boolean {
            if (json.isBlank()) return true
            val v = fromJson(json) ?: return false
            return validate(v) == null
        }

        /** The core's `is_active`: any framing actually configured. */
        fun isActive(json: String): Boolean {
            val v = fromJson(json) ?: return false
            return (v.jc > 0 && v.jmax > 0) || v.s1 > 0 || v.s2 > 0 || v.s3 > 0 || v.s4 > 0 ||
                !isHeaderDisabled(v.h1, 1L) || !isHeaderDisabled(v.h2, 2L) ||
                !isHeaderDisabled(v.h3, 3L) || !isHeaderDisabled(v.h4, 4L)
        }

        /** The `settings.awg` object for the emitter, or null when
         * empty, invalid, or inactive (plain WireGuard). */
        fun jsonObject(json: String): JsonObject? {
            if (json.isBlank()) return null
            val v = fromJson(json) ?: return null
            if (!isActive(json)) return null
            return buildJsonObject {
                if (v.jc > 0) put("Jc", v.jc)
                if (v.jmin > 0) put("Jmin", v.jmin)
                if (v.jmax > 0) put("Jmax", v.jmax)
                if (v.s1 > 0) put("S1", v.s1)
                if (v.s2 > 0) put("S2", v.s2)
                if (v.s3 > 0) put("S3", v.s3)
                if (v.s4 > 0) put("S4", v.s4)
                for ((key, h, _) in listOf(
                    Triple("H1", v.h1, 1L),
                    Triple("H2", v.h2, 2L),
                    Triple("H3", v.h3, 3L),
                    Triple("H4", v.h4, 4L),
                )) {
                    if (h.first == 0L && h.second == 0L) continue
                    if (h.first == h.second) put(key, h.first) else put(key, "${h.first}-${h.second}")
                }
            }
        }
    }

    internal fun isValidMasqueHeaders(value: String): Boolean {
        val v = value.trim()
        if (v.isEmpty()) return true
        // The emitter drops the whole block unless it parses as a
        // JSON object whose values are all strings.
        val obj = runCatching { Json.parseToJsonElement(v) }.getOrNull() as? JsonObject ?: return false
        return obj.values.all { it is JsonPrimitive && it.isString }
    }

    internal fun isValidXhttpExtra(value: String): Boolean {
        val v = value.trim()
        if (v.isEmpty()) return true
        // The emitter only emits a parsed JSON object; anything
        // else (a bare string, an array, invalid JSON) is dropped.
        return runCatching { Json.parseToJsonElement(v) }.getOrNull() is JsonObject
    }

    private fun coreRejectReason(p: Parsed): String? = when (p.proto) {
        "vless", "vmess" -> when {
            // 1.0.21 (audit): no strict-UUID refusal any more — the
            // fork checker accepts a non-empty non-UUID id and the
            // editor stopped demanding one in 1.0.20. Only an empty
            // id can never connect.
            p.id.isEmpty() -> "empty id"
            // 1.0.28 (audit #274): only "none" (or blank, which
            // emits "none") or a well-formed mlkem768x25519plus
            // string is accepted — anything else rejects the
            // whole config at core start.
            p.proto == "vless" && !isValidVlessEncryption(p.encryption) ->
                "unsupported VLESS encryption '${p.encryption}'"
            p.proto == "vmess" && p.vmessSecurity.ifEmpty { "auto" }.lowercase() !in VMESS_AEAD_SECURITIES ->
                "unsupported VMess security '${p.vmessSecurity}'"
            // 1.0.16 (audit B5): a REALITY link without pbk emits
            // "publicKey": "" and the core rejects the outbound.
            p.tls == "reality" && p.realityPublicKey.isEmpty() -> "empty Reality public key"
            // 1.0.16 (audit B3): belt-and-braces with the parse gate.
            p.proto == "vmess" && p.port !in 1..65535 -> "invalid VMess port ${p.port}"
            else -> null
        }
        // 1.0.16 (audit B5): same Reality check for Trojan.
        "trojan" -> if (p.tls == "reality" && p.realityPublicKey.isEmpty()) "empty Reality public key" else null
        // The core requires Hysteria auth (checker: "Hysteria
        // requires authentication"); a Hy2 link with no password
        // can never connect through it.
        "hysteria2" -> if (p.id.isEmpty()) "empty Hysteria auth" else null
        // 1.0.16 (audit B4/W7): an empty WG address array or peer
        // key, and any SS method outside the core's list, are
        // rejected at outbound build.
        "wg" -> when {
            p.wgPublicKey.isEmpty() -> "empty WireGuard public key"
            p.wgAddress.split(",").none { it.isNotBlank() } -> "empty WireGuard address"
            else -> null
        }
        "ss" -> when {
            // 1.0.21 (audit): belt-and-braces with the parse gate —
            // a member with an out-of-range port must be skipped, not
            // kill the group at start.
            p.port !in 1..65535 -> "invalid Shadowsocks port ${p.port}"
            !isValidSsMethod(p.id.substringBefore(":")) ->
                "unsupported Shadowsocks method '${p.id.substringBefore(":")}'"
            else -> null
        }
        else -> null
    }

    /**
     * Auto-select config (DMcore, Damavand/ZedSecure-faithful) — a port
     * of Damavand's XrayJsonBuilder.buildAutoSelect/autoSelectGroup:
     * one outbound per member link (tags proxy@0..N) plus the group
     * outbound itself, tag "proxy", protocol "autoselect", first in
     * the list so unmatched traffic falls through to it. The policy
     * (probe every 30 s, sweep every 10 min, switch only when clearly
     * faster or on failure) runs inside DMcore; [tuning] and
     * [initialTag] go into the group settings. Routing rules keep
     * pointing at "proxy" and never learn a group exists. Returns null
     * when fewer than two members survive (the caller falls back to a
     * direct connect) or when a member link does not parse.
     */
    fun buildAutoSelect(
        links: List<String>,
        tuning: AutoSelectTuning,
        initialTag: String? = null,
        socksPort: Int,
        geoAvailable: Boolean = false,
        settings: XraySettings = XraySettings(),
    ): String? {
        if (links.size < 2) return null
        // One bad member must not kill the whole Auto group (issue
        // #86): skip members that fail to parse or build, and refuse
        // only when nothing remains. Tags keep their original index
        // so a surviving member's "proxy@N" tag stays stable; an
        // initial tag naming a skipped member is dropped.
        val members = links.mapIndexedNotNull { i, link ->
            val p = parse(link) ?: run {
                AppLog.w("XrayConfig", "Auto: skipping unparseable member #$i")
                return@mapIndexedNotNull null
            }
            // 1.0.9: one member the core would reject must not kill
            // the whole group — skip it and log why (see
            // coreRejectReason).
            coreRejectReason(p)?.let { reason ->
                AppLog.w("XrayConfig", "Auto: skipping member #$i (${p.proto} ${p.addr}:${p.port}): $reason")
                return@mapIndexedNotNull null
            }
            val ob = outbound(p, "proxy@$i", null, settings) ?: run {
                AppLog.w("XrayConfig", "Auto: skipping unbuildable member #$i")
                return@mapIndexedNotNull null
            }
            "proxy@$i" to ob
        }
        // 1.0.20: zero survivors still fails the connect, but ONE
        // surviving member now emits a direct config through it — the
        // old null made the whole connect fail (conn_config_failed)
        // even though one good server remained, and the caller had no
        // fallback for it.
        if (members.isEmpty()) return null
        if (members.size == 1) {
            // 1.0.28 (audit #256): the survivor keeps its
            // "proxy@N" tag, but proxy-action custom rules emit
            // outboundTag "proxy" — retag it so the rule resolves
            // instead of the core rejecting a dangling reference.
            val survivor = JsonObject(
                members.first().second + ("tag" to JsonPrimitive("proxy"))
            )
            return assemble(listOf(survivor), socksPort, geoAvailable, settings)
        }
        val tags = members.map { it.first }
        val memberOutbounds = members.map { it.second }
        // DMcore: the group is an "autoselect" outbound and the policy
        // (probe schedule, scoring, switch hysteresis) runs inside the
        // core, exactly like ZedSecure's Go core. The app only reads
        // the status JSON and pins (AutoSelect.kt). The group outbound
        // comes first so unmatched traffic falls through to it.
        val group = buildJsonObject {
            put("tag", "proxy")
            put("protocol", "autoselect")
            putJsonObject("settings") {
                putJsonArray("outbounds") { tags.forEach { add(JsonPrimitive(it)) } }
                val probe = tuning.probeUrl.ifBlank { AutoSelect.DEFAULT_PROBE_URL }
                put("probeURL", probe)
                if (probe != "https://cp.cloudflare.com/generate_204") {
                    put("fallbackProbeURL", "https://cp.cloudflare.com/generate_204")
                }
                put("probeTimeout", "${tuning.probeTimeoutSec.coerceIn(2, 20)}s")
                put("activeInterval", "${tuning.activeIntervalSec.coerceIn(10, 600)}s")
                put("sweepInterval", "${tuning.sweepIntervalMin.coerceIn(1, 120)}m")
                put("switchRatio", tuning.switchMarginPercent.coerceIn(5, 90) / 100.0)
                // 1.0.28 (audit #259): absolute delay ceiling for
                // the pick — enforced app-side only (the app flags
                // the selected member as degraded past it via
                // AutoSelect.Status.degraded, and the service's
                // speed-drop candidate must also be under it).
                // Deliberately NOT sent to the core: DMcore knows
                // no such settings key, and an unknown key risks
                // the checker rejecting the whole autoselect group.
                put("retry", tuning.retry)
                if (initialTag != null && initialTag in tags) put("initial", initialTag)
            }
        }
        return assemble(listOf(group) + memberOutbounds, socksPort, geoAvailable, settings)
    }

    /**
     * The streamSettings of an outbound that dials the Aether core
     * (3.2.27, PattNG CoreOutboundBuilder.applyDialMode): the
     * profile's dialMode goes into streamSettings.sockopt.dialMode.
     * Null when the core names no dialMode — the field is omitted.
     */
    private fun aetherDialStream(dialMode: String?): JsonObject? {
        // Rust: the checker rejects sockopt.dialMode — a Go-fork
        // extension with no rust equivalent. The Aether SOCKS loop
        // (proxy -> core -> secondary-socks -> exit) does not need
        // it: the connections it marks are loopback / the exit dial.
        // Whether the exit still works without it is an on-device
        // question (see the plan's phone-test list).
        if (RUST_CORE) return null
        val mode = dialMode?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return buildJsonObject {
            putJsonObject("sockopt") { put("dialMode", mode) }
        }
    }

    /**
     * A freedom exit-node for an Aether core (3.2.27, PattNG
     * CoreOutboundBuilder.toOutboundAetherExit): the core's finalMask
     * as streamSettings.finalmask (no network — a freedom outbound
     * has no transport) and its dialMode in sockopt. An invalid
     * finalMask is skipped, as PattNG keeps the previous one.
     */
    private fun freedomExitNode(core: AetherCore): JsonObject = buildJsonObject {
        put("tag", AetherArgs.TAG_EXIT_NODE)
        put("protocol", "freedom")
        val stream = buildJsonObject {
            core.exit.finalMask?.let { mask ->
                runCatching { Json.parseToJsonElement(mask) }.getOrNull()?.let { put("finalmask", it) }
            }
            // Rust: sockopt.dialMode is rejected (see aetherDialStream).
            if (!RUST_CORE) {
                core.exit.dialMode?.trim()?.takeIf { it.isNotEmpty() }?.let { mode ->
                    putJsonObject("sockopt") { put("dialMode", mode) }
                }
            }
        }
        if (stream.isNotEmpty()) put("streamSettings", stream)
    }

    /**
     * Aether config (3.2.10) — a port of PattNG's AetherDependency.of /
     * routeThroughXray, adapted to Lite's [assemble] skeleton:
     *
     * - the "proxy" outbound is a SOCKS outbound dialling the Aether
     *   core on 127.0.0.1:[aetherPort] (the core's listener);
     * - the "exit-node" outbound is [exitOutbound] when the profile
     *   names an exit-node profile, else a plain freedom outbound;
     * - a "secondary-socks" mixed inbound on aetherPort+3 (the port
     *   the core dials out through, via `--upstream
     *   socks5://127.0.0.1:<aetherPort+3>`);
     * - a rule PREPENDED ahead of all other rules: inboundTag
     *   secondary-socks → exit-node.
     *
     * Returns the config JSON plus the core routed through Xray, or
     * null when the core's listeners cannot be read / reached (an
     * invalid or unreachable listener, an out-of-range port, or the
     * secondary port colliding with the local SOCKS/HTTP inbounds).
     * The caller starts Xray first, then the core with the returned
     * core's arguments.
     */
    fun buildAether(
        settings: AetherSettings,
        aetherPort: Int = AetherArgs.SOCKS_PORT,
        socksPort: Int,
        geoAvailable: Boolean = false,
        xraySettings: XraySettings = XraySettings(),
        exitOutbound: JsonObject? = null,
        // The exit-node profile's link digest, which fills the
        // node content of the core's exit key (PattNG's AetherExit).
        exitNodeContent: String? = null,
    ): Pair<String, AetherCore>? {
        val base = AetherCore.of(settings, aetherPort)
        val core = if (exitNodeContent != null) {
            base.copy(exit = base.exit.copy(nodeContent = exitNodeContent))
        } else {
            base
        }
        if (core.invalidListener != null || core.unreachableListener != null) return null
        // 1.0.7 (A-6): a hand-written command that shares one port
        // between two listeners can never come up — refuse the config
        // instead of a bind error (or a hang, A-1) at connect time.
        if (core.sharedPort != null) {
            AppLog.w("XrayConfig", "Aether: two listeners share port ${core.sharedPort}")
            return null
        }
        if (AetherArgs.invalidPort(core) != null) return null
        // 1.0.1.2 (#107): the Aether listener and the local SOCKS
        // inbound would bind the same port — refuse the config
        // instead of failing the connect with a bind error.
        if (aetherPort == socksPort) return null
        val secondaryPort = aetherPort + AetherArgs.SECONDARY_SOCKS_OFFSET
        if (secondaryPort == socksPort || secondaryPort == socksPort + 1) return null
        val proxy = buildJsonObject {
            put("tag", "proxy")
            put("protocol", "socks")
            // 3.2.27 (PattNG applyDialMode): the profile's dialMode
            // goes into streamSettings.sockopt.dialMode.
            aetherDialStream(core.exit.dialMode)?.let { put("streamSettings", it) }
            putJsonObject("settings") {
                putJsonArray("servers") {
                    add(buildJsonObject {
                        put("address", AetherArgs.LOOPBACK)
                        put("port", aetherPort)
                    })
                }
            }
        }
        val exit = exitOutbound ?: freedomExitNode(core)
        val secondarySocks = buildJsonObject {
            put("tag", AetherArgs.TAG_SECONDARY_SOCKS)
            put("port", secondaryPort)
            put("listen", AetherArgs.LOOPBACK)
            put("protocol", "mixed")
            putJsonObject("settings") { put("udp", true) }
        }
        val exitRule = buildJsonObject {
            putJsonArray("inboundTag") { add(JsonPrimitive(AetherArgs.TAG_SECONDARY_SOCKS)) }
            put("outboundTag", AetherArgs.TAG_EXIT_NODE)
        }
        val config = assemble(
            listOf(proxy, exit),
            socksPort,
            geoAvailable,
            xraySettings,
            extraInbounds = listOf(secondarySocks),
            extraRulesFirst = listOf(exitRule),
        ) ?: return null
        return config to core.through(secondaryPort)
    }

    /**
     * A chain with exactly one Aether hop (3.2.13) — a port of PattNG's
     * AetherDependency.of / routeThroughXray for chains:
     *
     * - the Aether hop's outbound is a SOCKS outbound dialling the core
     *   on 127.0.0.1:[aetherPort] directly — PattNG skips the Aether hop
     *   for dialerProxy (its listener is loopback; the core exits through
     *   secondary-socks, below), never a top-level "sockopt";
     * - the hops on its exit side dial through its outbound, as they
     *   dial through any hop;
     * - the core dials out through Xray's secondary-socks inbound on
     *   aetherPort+3 (via `--upstream`), which the prepended rule sends
     *   to the "exit-node" outbound — [exitOutbound] when the Aether
     *   hop is the entry hop and names an exit-node profile, else a
     *   plain freedom outbound (PattNG's routeThroughXray);
     * - the core's exit is the digest of the links on its entry side
     *   (AetherExit.through) when there is an entry side, else its own
     *   exit (with [exitNodeContent] when it names one) — as PattNG
     *   replaces the exit only for a chained hop with an entry side.
     *
     * Returns the config JSON plus the core routed through Xray, or
     * null when the members hold no (or more than one) Aether profile,
     * a member link does not parse, or the core fails the same guards
     * as [buildAether]. The caller starts Xray first, then the core.
     */
    fun buildChainWithAether(
        members: List<Profile>,
        aetherPort: Int = AetherArgs.SOCKS_PORT,
        socksPort: Int,
        geoAvailable: Boolean = false,
        xraySettings: XraySettings = XraySettings(),
        exitOutbound: JsonObject? = null,
        exitNodeContent: String? = null,
    ): Pair<String, AetherCore>? {
        val aetherIdx = members.indexOfFirst { it.isAether }
        if (aetherIdx < 0 || members.count { it.isAether } != 1) return null
        val aetherProfile = members[aetherIdx]
        val aetherSettings = AetherSettings.fromJson(aetherProfile.aetherJson)
        val entrySide = members.subList(0, aetherIdx)
        val base = AetherCore.of(aetherSettings, aetherPort)
        val core = when {
            entrySide.isNotEmpty() ->
                base.copy(exit = AetherExit.through(entrySide.map { it.link }))
            exitNodeContent != null ->
                base.copy(exit = base.exit.copy(nodeContent = exitNodeContent))
            else -> base
        }
        if (core.invalidListener != null || core.unreachableListener != null) return null
        // 1.0.7 (A-6): a hand-written command that shares one port
        // between two listeners can never come up (same guard as
        // buildAether above).
        if (core.sharedPort != null) {
            AppLog.w("XrayConfig", "Aether: two listeners share port ${core.sharedPort}")
            return null
        }
        if (AetherArgs.invalidPort(core) != null) return null
        // 1.0.1.18 (#107, chain path): the same guard as buildAether —
        // the Aether listener and the local SOCKS inbound must not
        // share a port, or the connect fails with a bind error.
        if (aetherPort == socksPort) return null
        val secondaryPort = aetherPort + AetherArgs.SECONDARY_SOCKS_OFFSET
        if (secondaryPort == socksPort || secondaryPort == socksPort + 1) return null
        // Resolved exit-first, tags like buildChain: the exit hop is
        // "proxy", the rest "proxy-chain-<i>"; hop i dials through
        // hop i+1, toward the entry, and the entry hop dials directly.
        // 3.2.27 (PattNG handleProxyChainResolvedOutbound): the hop
        // AFTER the Aether hop in this order is the core's exit-node —
        // it carries that tag, and the core dials out through it
        // (secondary-socks → exit-node), so no separate freedom
        // exit-node outbound is added when such a hop exists.
        val resolved = members.reversed()
        val aetherResolvedIdx = resolved.indexOfFirst { it.isAether }
        val exitNodeHopIdx = aetherResolvedIdx + 1
        val outbounds = resolved.mapIndexed { i, profile ->
            val tag = when {
                i == 0 -> "proxy"
                i == exitNodeHopIdx -> AetherArgs.TAG_EXIT_NODE
                else -> "proxy-chain-$i"
            }
            val dialerProxy = if (i < resolved.size - 1) "proxy-chain-${i + 1}" else null
            if (profile.isAether) {
                // PattNG skips the Aether hop for dialerProxy: this
                // SOCKS outbound dials the core on loopback, and the core
                // exits through secondary-socks (see below), so no
                // dialerProxy here — also never a top-level "sockopt":
                // Xray reads it only from streamSettings.sockopt.
                buildJsonObject {
                    put("tag", tag)
                    put("protocol", "socks")
                    // 3.2.27 (PattNG applyDialMode): the profile's
                    // dialMode goes into streamSettings.sockopt.
                    aetherDialStream(core.exit.dialMode)?.let { put("streamSettings", it) }
                    putJsonObject("settings") {
                        putJsonArray("servers") {
                            add(buildJsonObject {
                                put("address", AetherArgs.LOOPBACK)
                                put("port", aetherPort)
                            })
                        }
                    }
                }
            } else {
                val parsed = parse(profile.link) ?: return null
                outbound(parsed, tag, dialerProxy, xraySettings) ?: return null
            }
        }
        // PattNG lacksChainHop: the core's exit has hops (an entry
        // side) but no exit-node outbound exists — refuse the config,
        // or the core would reach the internet without its exit.
        val exit = if (exitNodeHopIdx < resolved.size) null
            else exitOutbound ?: freedomExitNode(core)
        val hasExitNode = exit != null ||
            outbounds.any { (it["tag"] as? JsonPrimitive)?.content == AetherArgs.TAG_EXIT_NODE }
        if (core.exit.hops != null && !hasExitNode) return null
        val secondarySocks = buildJsonObject {
            put("tag", AetherArgs.TAG_SECONDARY_SOCKS)
            put("port", secondaryPort)
            put("listen", AetherArgs.LOOPBACK)
            put("protocol", "mixed")
            putJsonObject("settings") { put("udp", true) }
        }
        val exitRule = buildJsonObject {
            putJsonArray("inboundTag") { add(JsonPrimitive(AetherArgs.TAG_SECONDARY_SOCKS)) }
            put("outboundTag", AetherArgs.TAG_EXIT_NODE)
        }
        val config = assemble(
            outbounds + listOfNotNull(exit),
            socksPort,
            geoAvailable,
            xraySettings,
            extraInbounds = listOf(secondarySocks),
            extraRulesFirst = listOf(exitRule),
        ) ?: return null
        return config to core.through(secondaryPort)
    }

    /**
     * Audit-1029 (m27): the canonical geosite:/geoip: key of a
     * pattern, or null when it names no geodata — external
     * spellings (ext:/ext-domain:/ext-site:/ext-ip:) name the same
     * lists, so they dedupe against the canonical spelling instead
     * of charging the list twice against the total cap.
     */
    private fun canonicalGeoKey(pattern: String): String? {
        val lower = pattern.trim().lowercase()
        if (lower.startsWith("geosite:") || lower.startsWith("geoip:")) return lower
        val (prefix, rest) = when {
            lower.startsWith("ext-domain:") -> "ext-domain:" to lower.removePrefix("ext-domain:")
            lower.startsWith("ext-site:") -> "ext-site:" to lower.removePrefix("ext-site:")
            lower.startsWith("ext-ip:") -> "ext-ip:" to lower.removePrefix("ext-ip:")
            lower.startsWith("ext:") -> "ext:" to lower.removePrefix("ext:")
            else -> return null
        }
        val file = rest.substringBefore(':')
        val code = rest.substringAfter(':', "")
        if (file.isEmpty() || code.isEmpty()) return null
        return when (prefix) {
            "ext-ip:" -> "geoip:$code"
            // ext: names a geosite list unless the file is a geoip one.
            "ext:" -> if ("geoip" in file) "geoip:$code" else "geosite:$code"
            else -> "geosite:$code"
        }
    }

    /** One custom rule → its Xray routing rule object. */
    private fun customRuleJson(rule: RoutingRule): JsonObject {
        val rawPattern = rule.pattern.trim()
        // Audit-1029 (m23): an uppercase prefix is a dead rule —
        // the parser strips only the lowercase spelling — so the
        // prefix is lowercased at emit time (regexp: keeps its
        // case, which changes what the regex matches).
        // (fix 1.0.30b: the Regex.replaceFirst lambda form does not
        // resolve under Kotlin 2.4.21 — same error in both the String and
        // Regex-receiver forms — so the prefix is lowercased by index.)
        val colon = rawPattern.indexOf(':')
        val pattern = if (rawPattern.startsWith("regexp:") || colon < 0) rawPattern
        else rawPattern.substring(0, colon).lowercase() + rawPattern.substring(colon)
        val tag = when (rule.action) {
            "direct" -> "direct"
            "block" -> "block"
            else -> "proxy"
        }
        return buildJsonObject {
            put("type", "field")
            // Audit-1029 (M22): the prefixes the UI validator
            // accepts are translated to the fields the core reads —
            // before this, ip:/port:/source:/domain-keyword:/
            // domain-suffix: all landed verbatim in the domain
            // array, where the parser reads them as keyword
            // matchers for a literal string no hostname contains.
            when {
                pattern.startsWith("geoip:") ||
                    pattern.startsWith("ext-ip:") ||
                    Regex("^\\d+\\.\\d+\\.\\d+\\.\\d+(/\\d+)?$").matches(pattern) ->
                    putJsonArray("ip") { add(JsonPrimitive(pattern)) }
                pattern.startsWith("ip:") ->
                    putJsonArray("ip") { add(JsonPrimitive(pattern.removePrefix("ip:"))) }
                pattern.startsWith("port:") ->
                    put("port", pattern.removePrefix("port:"))
                pattern.startsWith("source:") ->
                    putJsonArray("source") { add(JsonPrimitive(pattern.removePrefix("source:"))) }
                pattern.startsWith("domain-keyword:") ->
                    putJsonArray("domain") { add(JsonPrimitive("keyword:" + pattern.removePrefix("domain-keyword:"))) }
                pattern.startsWith("domain-suffix:") ->
                    putJsonArray("domain") { add(JsonPrimitive("domain:" + pattern.removePrefix("domain-suffix:"))) }
                else ->
                    putJsonArray("domain") { add(JsonPrimitive(pattern)) }
            }
            // 1.0.20: "proxy" is a real outbound here (the autoselect
            // group in Auto mode, the single outbound otherwise) — the
            // old balancerTag branch was dead code with a comment
            // claiming the opposite.
            put("outboundTag", tag)
        }
    }

    /** Shared skeleton: log + DNS + SOCKS inbound + outbounds + routing. */
    private fun assemble(
        proxyOutbounds: List<JsonObject>,
        socksPort: Int,
        geoAvailable: Boolean,
        settings: XraySettings = XraySettings(),
        // 3.2.10 (Aether): extra inbounds (the secondary-socks the
        // core dials out through) and rules PREPENDED ahead of the
        // custom rules (the exit-node rule).
        extraInbounds: List<JsonObject> = emptyList(),
        extraRulesFirst: List<JsonObject> = emptyList(),
    ): String? {
        // 1.0.16 (audit W8): with TUN off, the local proxy off and no
        // Aether extra inbounds, the config would carry an empty
        // "inbounds" array — the core starts with nothing listening
        // and the connect "succeeds" with zero traffic. Refuse the
        // build; the service forces the local proxy on for real
        // connects, so only a dead combination reaches here.
        if (!settings.tunMode && !settings.localProxyEnabled && extraInbounds.isEmpty()) return null
        // 1.0.28 (audit #277): xray-rust caps TOTAL domain matchers
        // at 250,000 — every geosite:/geoip: reference charges its
        // full list, so a repeated reference can push the config
        // over the cap and refuse the whole core start. Track the
        // references already emitted (custom rules as they go, then
        // the built-ins below); a repeat is skipped with a log
        // line. Xray routing is first-match, so a later rule with
        // the same pattern could never match traffic anyway.
        val seenGeoRefs = mutableSetOf<String>()
        val json = buildJsonObject {
            val logLevel = settings.coreLogLevel.takeIf {
                it in setOf("debug", "info", "warning", "error", "none")
            } ?: "warning"
            putJsonObject("log") {
                put("loglevel", logLevel)
                // 3.2.0: the core error log, shown in the Logs screen.
                settings.errorLogPath.takeIf { it.isNotEmpty() }?.let {
                    put("error", it)
                }
            }
            putJsonObject("dns") {
                // Audit-1029 (C5, app side): the new core DOES support
                // config-driven FakeDNS (dns.fakeIp) — the old comment
                // was stale, and without it no TUN flow ever learns a
                // domain, so every geosite rule is dead in VPN mode.
                // The fake-IP reverse map is the only way a TUN flow
                // becomes a domain target. Default is off, so this
                // changes nothing for default users.
                if (settings.fakeDnsEnabled && RUST_CORE) {
                    putJsonObject("fakeIp") {
                        put("enabled", true)
                        put("ipv4Pool", "198.18.0.0/15")
                    }
                }
                putJsonArray("servers") {
                    // Fake DNS (3.2.0): Xray answers every query with a
                    // fake 198.18.x.x address; routing still works because
                    // it uses the sniffed domain, not the fake IP.
                    if (settings.fakeDnsEnabled && !RUST_CORE) {
                        add(buildJsonObject {
                            put("address", "fakedns")
                            put("pool", "198.18.0.0/15")
                        })
                    }
                    settings.dnsServers.forEach { add(JsonPrimitive(it)) }
                    settings.domesticDns.takeIf { it.isNotEmpty() }?.let {
                        add(JsonPrimitive(it))
                    }
                }
                if (settings.dnsHosts.isNotEmpty()) {
                    putJsonObject("hosts") {
                        settings.dnsHosts.forEach { (domain, ip) ->
                            put(domain, JsonPrimitive(ip))
                        }
                    }
                }
            }
            putJsonArray("inbounds") {
                // Xray-tun mode (3.2.9, PattNG): the core reads the VPN
                // interface itself from the "xray.tun.fd" env flag the
                // Go side sets — no HEV bridge in between.
                if (settings.tunMode) {
                    add(buildJsonObject {
                        put("tag", "tun")
                        put("protocol", "tun")
                        putJsonObject("settings") {
                            put("name", "xray0")
                            // Rust: the TUN MTU is a runtime option
                            // (XrayController.tunMtu) — the checker
                            // warns that a JSON MTU is ignored.
                            if (!RUST_CORE) put("MTU", settings.mtu)
                        }
                        putJsonObject("sniffing") {
                            put("enabled", true)
                            putJsonArray("destOverride") {
                                add(JsonPrimitive("http"))
                                add(JsonPrimitive("tls"))
                            }
                        }
                    })
                }
                // Local proxy (3.2.9, PattNG): the SOCKS inbound — and
                // the HTTP one below it — exist only when the local
                // proxy is on. In VPN+HEV mode it is forced on by the
                // service (HEV forwards into it); in proxy-only mode
                // it is the whole point of the service.
                if (settings.localProxyEnabled) {
                    add(buildJsonObject {
                        put("tag", "socks")
                        put("port", socksPort)
                        put("listen", if (settings.socksShareLan) "0.0.0.0" else "127.0.0.1")
                        put("protocol", "socks")
                        putJsonObject("settings") {
                            if (settings.socksUser.isNotEmpty()) {
                                put("auth", "password")
                                putJsonArray("accounts") {
                                    add(buildJsonObject {
                                        put("user", settings.socksUser)
                                        put("pass", settings.socksPass)
                                    })
                                }
                            } else {
                                put("auth", "noauth")
                            }
                            put("udp", settings.socksUdp)
                        }
                        // Sniffing (3.1.0): route by the real destination.
                        if (settings.sniffingEnabled) {
                            putJsonObject("sniffing") {
                                put("enabled", true)
                                putJsonArray("destOverride") {
                                    add(JsonPrimitive("http"))
                                    add(JsonPrimitive("tls"))
                                }
                            }
                        }
                    })
                    // HTTP proxy inbound (3.2.0): a plain HTTP proxy on
                    // socksPort+1, for apps that cannot speak SOCKS.
                    // 1.0.21 (audit): socksPort+1 is 65536 when the
                    // SOCKS port is 65535, and the core rejects the
                    // whole config for it — emit no HTTP inbound then
                    // instead of failing every connect.
                    if (settings.httpProxyEnabled && socksPort + 1 in 1..65535) {
                        add(buildJsonObject {
                            put("tag", "http")
                            put("port", socksPort + 1)
                            put("listen", if (settings.socksShareLan) "0.0.0.0" else "127.0.0.1")
                            put("protocol", "http")
                            putJsonObject("settings") { put("allowTransparent", false) }
                        })
                    }
                }
                // 3.2.10 (Aether): the secondary-socks inbound the core
                // dials out through — independent of the local proxy.
                extraInbounds.forEach { add(it) }
            }
            putJsonArray("outbounds") {
                proxyOutbounds.forEach { add(it) }
                add(buildJsonObject { put("tag", "direct"); put("protocol", "freedom") })
                add(buildJsonObject { put("tag", "block"); put("protocol", "blackhole") })
            }
            putJsonObject("routing") {
                val strategy = settings.domainStrategy.takeIf {
                    it in setOf("AsIs", "IPIfNonMatch", "IPOnDemand")
                } ?: "IPIfNonMatch"
                put("domainStrategy", strategy)
                // DMcore (Auto): "proxy" is an autoselect OUTBOUND,
                // not a balancer — there is no "balancers" array in
                // this variant; custom rules use outboundTag "proxy"
                // and unmatched traffic falls through to the first
                // outbound (the group).
                putJsonArray("rules") {
                    // 3.2.10 (Aether): the exit-node rule first — it
                    // wins over every rule below it.
                    extraRulesFirst.forEach { add(it) }
                    // 1.0.5 (ZedSecure): custom rules apply in EVERY
                    // mode, not only in "custom" — they win over the
                    // defaults. (The "custom" mode itself is gone
                    // from the picker; a stored "custom" behaves
                    // like bypass_lan.)
                    settings.customRules.filter { it.enabled }.forEach {
                            // Geo patterns need the geo files: without
                            // them the core fails to start (issue #81).
                            // Drop them — the built-in ads rule below
                            // is gated on geoAvailable the same way.
                            val p = it.pattern.trim()
                            // Audit-1029 (M23/m27): external geo
                            // spellings are geo references too — drop
                            // them with the rest when geo is missing,
                            // or the core fails to start on them.
                            if (!geoAvailable && canonicalGeoKey(p) != null) return@forEach
                            // Rust core (1.0.4): xray-rust refuses to
                            // load a geosite entry with more than
                            // 200,000 domains (geodata.rs
                            // MAX_GEODATA_DOMAINS), and the downloaded
                            // Loyalsoldier geosite.dat carries
                            // CATEGORY-ADS-ALL at 208,460 domains — the
                            // core would not start at all. category-ads
                            // (850 domains) is the same list's ads
                            // subset and loads fine; rewrite the
                            // reference at emit time so the stored rule
                            // keeps its original text.
                            val rule = if (RUST_CORE) it.copy(
                                pattern = p.replace("category-ads-all", "category-ads", ignoreCase = true)
                            ) else it
                            // 1.0.28 (audit #277): skip a repeated
                            // geo reference instead of charging its
                            // full list against the cap a second time.
                            // Audit-1029 (m27): the key is canonical,
                            // so an ext: spelling of a list already
                            // emitted as geosite:/geoip: dedupes too.
                            val geoKey = canonicalGeoKey(rule.pattern.trim())
                            if (geoKey != null) {
                                if (!seenGeoRefs.add(geoKey)) {
                                    AppLog.w("XrayConfig", "routing: skipping repeated geo reference '${rule.pattern.trim()}'")
                                    return@forEach
                                }
                            }
                            add(customRuleJson(rule))
                        }
                    // Bypass modes (1.0.5, ZedSecure: Global |
                    // BypassLan | BypassIran | BypassLanAndIran).
                    // Global: everything through the proxy (only the
                    // torrent block stays).
                    val bypassLan = settings.routingMode in setOf("bypass_lan", "bypass_lan_ir", "custom")
                    val bypassIran = settings.routingMode in setOf("bypass_ir", "bypass_lan_ir")
                    if (bypassLan) {
                        // LAN ranges direct. With geo files,
                        // geoip:private + geosite:private cover
                        // loopback, CGNAT, link-local and IPv6 too;
                        // without them, the full literal list
                        // (ZedSecure PRIVATE_RANGES).
                        if (geoAvailable) {
                            // 1.0.28 (audit #277): drop geo refs a
                            // custom rule already emitted; skip the
                            // rule entirely when nothing is left.
                            val lanIps = listOf("geoip:private").filter { seenGeoRefs.add(it) }
                            val lanDomains = listOf("geosite:private").filter { seenGeoRefs.add(it) }
                            if (lanIps.isNotEmpty() || lanDomains.isNotEmpty()) {
                                add(buildJsonObject {
                                    put("type", "field")
                                    putJsonArray("ip") { lanIps.forEach { add(JsonPrimitive(it)) } }
                                    putJsonArray("domain") { lanDomains.forEach { add(JsonPrimitive(it)) } }
                                    put("outboundTag", "direct")
                                })
                            }
                        } else {
                            add(buildJsonObject {
                                put("type", "field")
                                putJsonArray("ip") {
                                    listOf(
                                        "0.0.0.0/8", "10.0.0.0/8", "100.64.0.0/10",
                                        "127.0.0.0/8", "169.254.0.0/16", "172.16.0.0/12",
                                        "192.0.0.0/24", "192.0.2.0/24", "192.168.0.0/16",
                                        "198.18.0.0/15", "198.51.100.0/24", "203.0.113.0/24",
                                        "224.0.0.0/4", "240.0.0.0/4", "255.255.255.255/32",
                                        "::1/128", "fc00::/7", "fe80::/10"
                                    ).forEach { add(JsonPrimitive(it)) }
                                }
                                put("outboundTag", "direct")
                            })
                        }
                    }
                    if (bypassIran && geoAvailable) {
                        // Iran traffic direct (needs the geo files).
                        // 1.0.28 (audit #277): as above — drop geo
                        // refs a custom rule already emitted.
                        val irDomains = listOf("geosite:category-ir").filter { seenGeoRefs.add(it) }
                        val irIps = listOf("geoip:ir").filter { seenGeoRefs.add(it) }
                        if (irDomains.isNotEmpty() || irIps.isNotEmpty()) {
                            add(buildJsonObject {
                                put("type", "field")
                                putJsonArray("domain") { irDomains.forEach { add(JsonPrimitive(it)) } }
                                putJsonArray("ip") { irIps.forEach { add(JsonPrimitive(it)) } }
                                put("outboundTag", "direct")
                            })
                        }
                    }
                    add(buildJsonObject {
                        put("type", "field")
                        putJsonArray("protocol") { add(JsonPrimitive("bittorrent")) }
                        put("outboundTag", "block")
                    })
                    // 1.0.5: ads blocking is opt-in (ZedSecure); the
                    // toggle defaults to on, preserving the previous
                    // always-on behaviour.
                    if (settings.blockAds && geoAvailable) {
                        // Rust core (1.0.4): the -all list (208,460
                        // domains in the downloaded Loyalsoldier file)
                        // exceeds xray-rust's 200,000-domain cap per
                        // entry, so the core refuses to start. Use the
                        // ads subset instead (850 domains, loads fine).
                        val adsList = if (RUST_CORE) "geosite:category-ads" else "geosite:category-ads-all"
                        // 1.0.28 (audit #277): skip when a custom
                        // rule already emitted this list.
                        if (seenGeoRefs.add(adsList)) {
                            add(buildJsonObject {
                                put("type", "field")
                                putJsonArray("domain") { add(JsonPrimitive(adsList)) }
                                put("outboundTag", "block")
                            })
                        }
                    }
                    // Route-only mode (3.2.0): traffic that matches no
                    // rule goes direct instead of through the proxy.
                    // Never in Global mode: there the catch-all would
                    // send EVERYTHING direct (issue #80) — Global means
                    // all traffic through the proxy by definition.
                    if (settings.routeOnly && settings.routingMode != "global") {
                        add(buildJsonObject {
                            put("type", "field")
                            // 1.0.16 (audit B1): a rule with no
                            // condition is refused by the rust checker
                            // ("no effective fields") — the network
                            // match-everything condition.
                            putJsonArray("network") {
                                add(JsonPrimitive("tcp"))
                                add(JsonPrimitive("udp"))
                            }
                            put("outboundTag", "direct")
                        })
                    }
                    // Anything else falls through to the first outbound
                    // ("proxy") — for Auto that is the autoselect group.
                }
            }
        }
        val text = Json.encodeToString(JsonObject.serializer(), json)
        // Rust: no ECH — the stock core rejects echConfigList, so the
        // ECH outbounds are never linked (see attachEchOutbounds).
        if (RUST_CORE) return text
        // 3.2.9 (PattNG EchOutbound.serialize): link the ECH outbounds.
        return attachEchOutbounds(text)
    }

    /**
     * ECH outbounds (3.2.9) — a port of PattNG's EchOutbound.serialize:
     * each outbound whose tlsSettings carries an "echOutbound" marker
     * (the raw JSON of the outbound the ECH config query goes through,
     * as written in the link/editor) is checked — a JSON object, next
     * to an echConfigList, with a tag that is not empty, not direct or
     * block, and does not start with "proxy" — then appended once to
     * the config after every other outbound, and the TLS settings get
     * echSockopt { dialerProxy: <tag> } pointing at it. Outbounds with
     * the same ECH outbound share it; a different one under a tag an
     * earlier one has gets a numbered tag ("ech-2"). A tag as written
     * that another outbound already has is a conflict, and an unchecked
     * ECH outbound fails the configuration rather than letting the
     * query go direct — so this returns null and the caller refuses
     * the connect, exactly like PattNG.
     */
    private fun attachEchOutbounds(jsonText: String): String? {
        val root = try { JSONObject(jsonText) } catch (_: Exception) { return null }
        val outbounds = root.optJSONArray("outbounds") ?: return jsonText
        val usedTags = HashSet<String>()
        for (i in 0 until outbounds.length()) {
            outbounds.optJSONObject(i)?.optString("tag")?.takeIf { it.isNotEmpty() }?.let { usedTags += it }
        }
        val linked = ArrayList<Pair<JSONObject, String>>()
        for (i in 0 until outbounds.length()) {
            val ob = outbounds.optJSONObject(i) ?: continue
            val tls = ob.optJSONObject("streamSettings")?.optJSONObject("tlsSettings") ?: continue
            val marker = tls.optString("echOutbound", "")
            if (marker.isEmpty()) continue
            val ech = try { JSONObject(marker) } catch (_: Exception) { return null }
            if (tls.optString("echConfigList", "").isBlank()) return null
            val rawTag = ech.optString("tag", "")
            if (rawTag.isBlank() || rawTag == "direct" || rawTag == "block" || rawTag.startsWith("proxy")) return null
            val existing = linked.firstOrNull { it.first.toString() == ech.toString() }?.second
            val tag = existing ?: freeEchTag(rawTag, usedTags, linked.map { it.second })
            if (existing == null) linked.add(ech to tag)
            tls.put("echSockopt", JSONObject().put("dialerProxy", tag))
            tls.remove("echOutbound")
        }
        if (linked.any { it.second in usedTags }) return null
        for ((ech, tag) in linked) {
            ech.put("tag", tag)
            outbounds.put(ech)
        }
        return root.toString()
    }

    /** [tag] as written, or, when an earlier ECH outbound or an existing outbound has it, its first number that no outbound has. */
    private fun freeEchTag(tag: String, usedTags: Set<String>, linkedTags: List<String>): String {
        // 1.0.7 (C-15): the old guard only checked linkedTags, so a
        // raw tag colliding with an EXISTING outbound was returned
        // as-is and the caller then rejected the whole config.
        if (tag !in linkedTags && tag !in usedTags) return tag
        var number = 2
        while ("$tag-$number" in linkedTags || "$tag-$number" in usedTags) number++
        return "$tag-$number"
    }
}
