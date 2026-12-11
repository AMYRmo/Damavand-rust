package com.amyrmo.damavand.lite

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * Per-subscription link rewrite (1.0.9, ZedSecure 3.2.0
 * `domain/config/SubscriptionPreset.kt`, ported as a unit): a
 * preset is applied to every imported link on every update, so a
 * clean IP / fingerprint / ALPN / finalmask / cipher suites / ECH
 * survives panel refreshes.
 *
 * Differences from ZedSecure, deliberate:
 * - NO `core` field: Damavand runs a single DMcore core, so a
 *   `core=singbox` param would be dead — `withCore` is not ported.
 * - The Base64 / percent helpers are Damavand's own
 *   ([DMcoreConfig.percentDecode], local Base64 with padding repair,
 *   `URLEncoder` + `%20` for spaces — the same encoding
 *   ManualConfigDialog uses for link building).
 */
@kotlinx.serialization.Serializable
data class SubscriptionPreset(
    val address: String = "",
    val fingerprint: String = "",
    val alpn: String = "",
    val finalMask: String = "",
    val cipherSuites: String = "",
    val echConfigList: String = "",
) {
    val isEmpty: Boolean
        get() = listOf(address, fingerprint, alpn, finalMask, cipherSuites, echConfigList)
            .all { it.isBlank() }

    fun apply(link: String): String {
        if (isEmpty) return link
        return runCatching { SubscriptionPresets.rewrite(link.trim(), this) }.getOrDefault(link)
    }

    companion object {
        const val ALPN_AUTO = "auto"
    }
}

internal object SubscriptionPresets {
    private val URL_SCHEMES = setOf("vless", "trojan", "ss", "hysteria2", "hy2", "tuic", "masque")
    private val MASK_ONLY_SCHEMES = setOf("wireguard", "wg", "socks", "socks5", "http", "https")
    private val TLS_SCHEMES = setOf("hysteria2", "hy2", "tuic", "trojan")
    private val HOST_HEADER_NETWORKS = setOf("ws", "httpupgrade", "xhttp", "splithttp", "h2", "http")
    private val CDN_NETWORKS = HOST_HEADER_NETWORKS + "grpc"
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun rewrite(link: String, preset: SubscriptionPreset): String {
        val scheme = link.substringBefore("://", "").lowercase()
        return when (scheme) {
            "vmess" -> rewriteVmess(link, preset)
            in URL_SCHEMES -> rewriteUrl(scheme, link, preset)
            in MASK_ONLY_SCHEMES -> preset.finalMask.trim().takeIf { it.isNotEmpty() }
                ?.let { setQuery(link, "fm", it) } ?: link
            else -> link
        }
    }

    /** Decode a base64 ss:// userinfo (method:password@host:port). */
    private fun decodeSsUserinfo(authority: String): String? {
        return try {
            // Audit: strip whitespace and percent-escapes (%3D padding,
            // as some panels emit) before the strict base64 decode, or
            // the whole preset was skipped for those SS links.
            val clean = DMcoreConfig.percentDecode(authority.trim().replace(Regex("\\s"), ""))
                .replace('-', '+').replace('_', '/')
            val padded = clean + "=".repeat((4 - clean.length % 4) % 4)
            String(java.util.Base64.getDecoder().decode(padded), Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    /** Encode an ss:// userinfo as URL-safe base64 without padding. */
    private fun encodeSsUserinfo(userinfo: String): String =
        java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString(userinfo.toByteArray(Charsets.UTF_8))

    private fun setQuery(link: String, key: String, value: String?): String {
        val fragment = if ('#' in link) "#" + link.substringAfter('#') else ""
        val body = link.substringBefore('#')
        val base = body.substringBefore('?')
        val query = body.substringAfter('?', "").split('&')
            .filter { it.isNotEmpty() && it.substringBefore('=').lowercase() != key.lowercase() }
        val parts = if (value == null) query else query + "$key=${encode(value)}"
        return base + (if (parts.isEmpty()) "" else "?" + parts.joinToString("&")) + fragment
    }

    internal fun autoAlpn(network: String?): String? = when (network?.lowercase()) {
        "ws", "httpupgrade" -> "http/1.1"
        "xhttp", "splithttp" -> "h2,http/1.1"
        "grpc" -> "h2"
        else -> null
    }

    private fun rewriteUrl(scheme: String, link: String, preset: SubscriptionPreset): String {
        val fragment = link.substringAfter('#', "").let { if ('#' in link) "#$it" else "" }
        val body = link.substringBefore('#')
        val afterScheme = body.substringAfter("://")
        // Audit: a password may hold a literal '/' or '?', so the
        // authority ends at the first '/' or '?' AFTER the last '@'
        // (the userinfo separator), not the first one in the string.
        val userEnd = afterScheme.lastIndexOf('@')
        val authorityEnd = afterScheme.indexOfAny(
            charArrayOf('/', '?'), startIndex = if (userEnd < 0) 0 else userEnd + 1
        ).let { if (it < 0) afterScheme.length else it }
        val authority = afterScheme.substring(0, authorityEnd)
        val tail = afterScheme.substring(authorityEnd)
        val path = tail.substringBefore('?')
        val rawQuery = tail.substringAfter('?', "")

        // 1.0.20: a standard ss:// link base64-encodes
        // method:password@host:port as the userinfo, so there is no
        // literal '@' — the old code bailed and the preset never
        // applied. Decode it, rewrite the plain form, re-encode.
        if (scheme == "ss" && authority.lastIndexOf('@') < 0) {
            val decoded = decodeSsUserinfo(authority) ?: return link
            if ('@' !in decoded) return link
            // Split on the LAST '@': a password may itself contain
            // '@', and only the final one separates host:port. The
            // password is left RAW here: parseSs's base64 branch takes
            // the decoded userinfo verbatim (no percentDecode), so a
            // percent-encoded password would be stored encoded and
            // sent to the server wrong. The authorityEnd fix above
            // keeps a '/' or '?' inside the password from breaking
            // the plain-form parse.
            val userPart = decoded.substringBeforeLast('@')
            val plain = "$userPart@${decoded.substringAfterLast('@')}"
            val rewritten = rewriteUrl(scheme, "ss://$plain$tail", preset)
            val after2 = rewritten.substringAfter("://")
            val userEnd2 = after2.lastIndexOf('@')
            val end2 = after2.indexOfAny(
                charArrayOf('/', '?'), startIndex = if (userEnd2 < 0) 0 else userEnd2 + 1
            ).let { if (it < 0) after2.length else it }
            val auth2 = after2.substring(0, end2)
            val tail2 = after2.substring(end2)
            return "ss://" + encodeSsUserinfo(auth2) + tail2 + fragment
        }
        val at = authority.lastIndexOf('@')
        val userInfo = if (at >= 0) authority.substring(0, at + 1) else ""
        val hostPort = if (at >= 0) authority.substring(at + 1) else authority
        val (host, port) = splitHostPort(hostPort)

        val query = rawQuery.split('&').filter { it.isNotEmpty() }.map { part ->
            part.substringBefore('=').lowercase() to part.substringAfter('=', "")
        }.toMutableList()
        // Audit: value() takes the LAST duplicate (parseQuery's toMap
        // keeps the last), and set() replaces ALL duplicates, or the
        // preset value landed in an ignored first slot.
        fun value(key: String): String? = query.lastOrNull { it.first == key }?.second?.let { decode(it) }
        fun set(key: String, raw: String) {
            val encoded = encode(raw)
            query.removeAll { it.first == key }
            query += key to encoded
        }
        fun remove(key: String) {
            query.removeAll { it.first == key }
        }

        var newHost = host
        val address = preset.address.trim()
        val cdnCapable = value("security")?.lowercase() != "reality" &&
            value("type")?.lowercase() in CDN_NETWORKS
        if (address.isNotEmpty() && address != host && cdnCapable) {
            newHost = address
            val domain = host.any { it.isLetter() } && ':' !in host
            val usesTls = when (value("security")?.lowercase()) {
                "tls", "reality", "xtls" -> true
                "none" -> false
                else -> scheme in TLS_SCHEMES
            }
            if (domain && usesTls && value("sni").isNullOrBlank()) set("sni", host)
            if (domain && value("type")?.lowercase() in HOST_HEADER_NETWORKS &&
                value("host").isNullOrBlank()
            ) set("host", host)
        }
        val tlsParams = scheme != "ss"
        if (tlsParams) {
            preset.fingerprint.trim().takeIf { it.isNotEmpty() }?.let { set("fp", it) }
            val alpn = preset.alpn.trim()
            when {
                alpn.equals(SubscriptionPreset.ALPN_AUTO, ignoreCase = true) ->
                    autoAlpn(value("type"))?.let { set("alpn", it) }
                alpn.isNotEmpty() -> set("alpn", alpn)
            }
            val ech = preset.echConfigList.trim()
            // Audit: ECH is never emitted for the Rust core
            // (DMcoreConfig gates echConfigList on !RUST_CORE) nor on
            // Reality links, so writing ech= only misleads.
            val echApplicable = !DMcoreConfig.RUST_CORE &&
                value("security")?.lowercase() != "reality"
            if (ech.isNotEmpty() && echApplicable) {
                set("ech", ech)
                if (preset.finalMask.isBlank()) remove("fm")
                if (preset.cipherSuites.isBlank()) remove("cs")
            }
            preset.cipherSuites.trim().takeIf { it.isNotEmpty() }?.let { set("cs", it) }
        }
        preset.finalMask.trim().takeIf { it.isNotEmpty() }?.let { set("fm", it) }

        val hostOut = if (':' in newHost && !newHost.startsWith("[")) "[$newHost]" else newHost
        val portOut = port?.let { ":$it" }.orEmpty()
        val queryOut = query.joinToString("&") { (k, v) -> if (v.isEmpty()) k else "$k=$v" }
        return buildString {
            append(link.substringBefore("://")).append("://").append(userInfo)
                .append(hostOut).append(portOut).append(path)
            if (queryOut.isNotEmpty()) append('?').append(queryOut)
            append(fragment)
        }
    }

    private fun splitHostPort(hostPort: String): Pair<String, String?> = when {
        hostPort.startsWith("[") -> {
            val end = hostPort.indexOf(']')
            hostPort.substring(1, end) to hostPort.substring(end + 1)
                .removePrefix(":").takeIf { it.isNotEmpty() }
        }
        hostPort.count { it == ':' } == 1 ->
            hostPort.substringBefore(':') to hostPort.substringAfter(':')
        else -> hostPort to null
    }

    private fun rewriteVmess(link: String, preset: SubscriptionPreset): String {
        val payload = link.substringAfter("://").substringBefore('#')
        val decoded = b64decodeUtf8(payload) ?: return link
        val obj = json.parseToJsonElement(decoded) as? JsonObject ?: return link
        fun text(key: String): String? = (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: (obj[key] as? JsonPrimitive)?.toString()?.trim('"')
        val updates = LinkedHashMap<String, String>()
        val address = preset.address.trim()
        val oldHost = text("add").orEmpty()
        if (address.isNotEmpty() && address != oldHost && text("net")?.lowercase() in CDN_NETWORKS) {
            updates["add"] = address
            val domain = oldHost.any { it.isLetter() } && ':' !in oldHost
            if (domain && text("tls")?.lowercase() in setOf("tls", "true") && text("sni").isNullOrBlank()) {
                updates["sni"] = oldHost
            }
            if (domain && text("net")?.lowercase() in HOST_HEADER_NETWORKS &&
                text("host").isNullOrBlank()
            ) updates["host"] = oldHost
        }
        preset.fingerprint.trim().takeIf { it.isNotEmpty() }?.let { updates["fp"] = it }
        val alpn = preset.alpn.trim()
        when {
            alpn.equals(SubscriptionPreset.ALPN_AUTO, ignoreCase = true) ->
                autoAlpn(text("net"))?.let { updates["alpn"] = it }
            alpn.isNotEmpty() -> updates["alpn"] = alpn
        }
        // Audit: ECH is never emitted for the Rust core — do not
            // write it into the link.
        val ech = if (DMcoreConfig.RUST_CORE) "" else preset.echConfigList.trim()
        // 1.0.20: the old code wrote "fm": "" / "cs": "" instead of
        // removing the keys — a downstream parser may treat an
        // empty-string value as present-but-broken.
        val removals = mutableSetOf<String>()
        if (ech.isNotEmpty()) {
            updates["ech"] = ech
            if (preset.finalMask.isBlank() && obj.containsKey("fm")) removals += "fm"
            if (preset.cipherSuites.isBlank() && obj.containsKey("cs")) removals += "cs"
        }
        preset.cipherSuites.trim().takeIf { it.isNotEmpty() }?.let { updates["cs"] = it }
        preset.finalMask.trim().takeIf { it.isNotEmpty() }?.let { updates["fm"] = it }
        if (updates.isEmpty() && removals.isEmpty()) return link
        val rebuilt = buildJsonObject {
            obj.forEach { (k, v) -> if (k !in updates && k !in removals) put(k, v) }
            updates.forEach { (k, v) -> put(k, JsonPrimitive(v)) }
        }
        val fragment = if ('#' in link) "#" + link.substringAfter('#') else ""
        return "vmess://" + b64encodeUtf8(rebuilt.toString()) + fragment
    }

    private fun encode(value: String): String =
        java.net.URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    private fun decode(value: String): String = DMcoreConfig.percentDecode(value)

    /** Base64 with padding repaired (URL-safe first, then standard) —
     * the same shape as DMcoreConfig.b64decode, which is private. */
    private fun b64decodeUtf8(text: String): String? {
        val clean = text.trim().replace(Regex("\\s"), "")
        if (clean.isEmpty()) return null
        val normalized = clean.replace('-', '+').replace('_', '/')
        val padded = normalized + "=".repeat((4 - normalized.length % 4) % 4)
        return try {
            String(java.util.Base64.getDecoder().decode(padded), Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    private fun b64encodeUtf8(text: String): String =
        java.util.Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8))
}
