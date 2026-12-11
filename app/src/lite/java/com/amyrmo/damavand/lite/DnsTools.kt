package com.amyrmo.damavand.lite

import android.util.Base64
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Authenticator
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.PasswordAuthentication
import java.net.Proxy
import java.net.Socket
import java.net.URL
import javax.net.ssl.SSLSocketFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

// Wave B (items 7 + 13): DNS tools — DoH presets, per-country local
// DNS, and the DNS scanner / resolver scanner probe engine.
//
// The scanner probes through the LIVE tunnel's local SOCKS inbound
// (127.0.0.1:<live SOCKS port>), so a result means "this resolver
// answers from the exit", not "it answers from the phone's network".
// Plain resolvers are probed over DNS-over-TCP (port 53) — the app
// has no UDP-associate path and the SOCKS inbound may have UDP off;
// a TCP answer still proves the resolver is reachable and answering
// through the tunnel. DoH is probed with a wire-format GET (RFC 8484,
// ?dns=<base64url>), which Cloudflare, Google and Quad9 all serve on
// their /dns-query endpoints; DoT is a TLS handshake + one query on
// port 853. `+local` resolvers bypass the tunnel by design, so they
// are probed directly and labelled as such.

/** One-tap DoH presets (item 13a). URLs verified against the
 * providers' own docs and several public DoH lists (2026-12-11):
 * Cloudflare https://cloudflare-dns.com/dns-query, Google
 * https://dns.google/dns-query, Quad9 https://dns.quad9.net/dns-query.
 * Each chip writes its URL into the `dns_servers` setting. */
data class DohPreset(val name: String, val url: String, val ip: String)

val DOH_PRESETS = listOf(
    DohPreset("Cloudflare", "https://cloudflare-dns.com/dns-query", "1.1.1.1"),
    DohPreset("Google", "https://dns.google/dns-query", "8.8.8.8"),
    DohPreset("Quad9", "https://dns.quad9.net/dns-query", "9.9.9.9"),
)

/**
 * Per-country local DNS (item 13b): one preset per country — the
 * geosite list whose domains go to that country's DNS, the geoip
 * code for the expected-IPs filter, and a well-known public resolver
 * of that country offered as the suggested value (editable). Only
 * these three countries are offered: their lists were verified to
 * exist in the geo files (v2fly domain-list-community: `cn`,
 * `category-ir`, `category-ru`; `ir`/`ru` as bare lists do NOT
 * exist). A code outside this map is never emitted — an unknown
 * geosite reference would refuse the whole core start (issue #81).
 */
data class CountryDnsPreset(
    val code: String,
    val geosite: String,
    val geoip: String,
    val suggestedDns: String,
)

val COUNTRY_DNS_PRESETS = linkedMapOf(
    "ir" to CountryDnsPreset("ir", "category-ir", "ir", "178.22.122.100"),
    "cn" to CountryDnsPreset("cn", "cn", "cn", "223.5.5.5"),
    "ru" to CountryDnsPreset("ru", "category-ru", "ru", "77.88.8.8"),
)

/** The stored `country_dns` value: a JSON object country → DNS server. */
fun parseCountryDns(raw: String): Map<String, String> {
    if (raw.isBlank()) return emptyMap()
    val out = linkedMapOf<String, String>()
    runCatching {
        val obj = JSONObject(raw)
        for (code in COUNTRY_DNS_PRESETS.keys) {
            val server = obj.optString(code, "").trim()
            if (server.isNotEmpty() && isValidDnsServer(server)) out[code] = server
        }
    }
    return out
}

fun countryDnsJson(map: Map<String, String>): String {
    val obj = JSONObject()
    for ((code, server) in map) {
        if (code in COUNTRY_DNS_PRESETS && server.isNotBlank() && isValidDnsServer(server)) {
            obj.put(code, server.trim())
        }
    }
    return obj.toString()
}

// ---- DNS wire format (minimal: one A query, header-only parse) ----

/** Build one DNS query (A record, RD set) for [host] with [id]. */
fun buildDnsQuery(host: String, id: Int): ByteArray {
    val labels = host.trim('.').split('.')
    val out = java.io.ByteArrayOutputStream()
    fun u16(v: Int) {
        out.write((v shr 8) and 0xFF)
        out.write(v and 0xFF)
    }
    u16(id and 0xFFFF)
    u16(0x0100) // RD
    u16(1) // QDCOUNT
    u16(0) // ANCOUNT
    u16(0) // NSCOUNT
    u16(0) // ARCOUNT
    for (label in labels) {
        val bytes = label.toByteArray(Charsets.US_ASCII)
        out.write(bytes.size.coerceAtMost(63))
        out.write(bytes, 0, bytes.size.coerceAtMost(63))
    }
    out.write(0)
    u16(1) // QTYPE A
    u16(1) // QCLASS IN
    return out.toByteArray()
}

/** Header-only parse: the response id, RCODE and answer count. Null when too short. */
fun parseDnsResponseHeader(bytes: ByteArray): Triple<Int, Int, Int>? {
    if (bytes.size < 12) return null
    val id = ((bytes[0].toInt() and 0xFF) shl 8) or (bytes[1].toInt() and 0xFF)
    val flags = ((bytes[2].toInt() and 0xFF) shl 8) or (bytes[3].toInt() and 0xFF)
    val rcode = flags and 0xF
    val anCount = ((bytes[6].toInt() and 0xFF) shl 8) or (bytes[7].toInt() and 0xFF)
    return Triple(id, rcode, anCount)
}

// ---- Probe engine ----

data class DnsProbeResult(
    val server: String,
    val transport: String,
    val viaTunnel: Boolean,
    val latencyMs: Long,
    val ok: Boolean,
    val detail: String,
)

private sealed interface ResolverKind {
    data class Doh(val url: String, val viaTunnel: Boolean) : ResolverKind
    data class Dot(val host: String, val port: Int) : ResolverKind
    data class Tcp(val host: String, val port: Int, val viaTunnel: Boolean) : ResolverKind
    data object Unsupported : ResolverKind
}

private fun parseResolver(raw: String): ResolverKind {
    val value = raw.trim()
    val lower = value.lowercase()
    if (lower.startsWith("https://")) return ResolverKind.Doh(value, viaTunnel = true)
    if (lower.startsWith("https+local://")) {
        return ResolverKind.Doh("https://" + value.substring("https+local://".length), viaTunnel = false)
    }
    if (lower.startsWith("tls://")) {
        val rest = value.substring("tls://".length)
        val host = rest.substringBefore(':').substringBefore('/')
        val port = rest.substringAfter(':', "").substringBefore('/').toIntOrNull() ?: 853
        if (host.isEmpty()) return ResolverKind.Unsupported
        return ResolverKind.Dot(host, port)
    }
    if (lower.startsWith("tcp://")) {
        val rest = value.substring("tcp://".length)
        val host = rest.substringBefore(':').substringBefore('/')
        val port = rest.substringAfter(':', "").substringBefore('/').toIntOrNull() ?: 53
        if (host.isEmpty()) return ResolverKind.Unsupported
        return ResolverKind.Tcp(host, port, viaTunnel = true)
    }
    if (lower.startsWith("tcp+local://")) {
        val rest = value.substring("tcp+local://".length)
        val host = rest.substringBefore(':').substringBefore('/')
        val port = rest.substringAfter(':', "").substringBefore('/').toIntOrNull() ?: 53
        if (host.isEmpty()) return ResolverKind.Unsupported
        return ResolverKind.Tcp(host, port, viaTunnel = false)
    }
    // quic+local:// needs a QUIC stack — the app has none.
    if (lower.startsWith("quic+local://")) return ResolverKind.Unsupported
    // Plain IP / IP:port / [IPv6] / [IPv6]:port — DNS-over-TCP via the tunnel.
    if (value.startsWith("[")) {
        val close = value.indexOf(']')
        if (close < 0) return ResolverKind.Unsupported
        val host = value.substring(1, close)
        val tail = value.substring(close + 1)
        val port = if (tail.startsWith(':')) tail.substring(1).toIntOrNull() ?: 53 else 53
        return ResolverKind.Tcp(host, port, viaTunnel = true)
    }
    val colonCount = value.count { it == ':' }
    if (colonCount == 1) {
        val host = value.substringBefore(':')
        val port = value.substringAfter(':').toIntOrNull() ?: return ResolverKind.Unsupported
        return ResolverKind.Tcp(host, port, viaTunnel = true)
    }
    if (colonCount == 0) return ResolverKind.Tcp(value, 53, viaTunnel = true)
    // Bare IPv6 (several colons, no brackets): port 53.
    return ResolverKind.Tcp(value, 53, viaTunnel = true)
}

object DnsScanner {
    const val SCAN_HOST = "example.com"

    /**
     * The resolver scanner's built-in list (item 7): well-known public
     * resolvers, plain + DoH. The Iranian entry (Shecan) is the one
     * Amir's network is most likely to answer locally.
     */
    val BUILTIN_RESOLVERS = listOf(
        "1.1.1.1", "1.0.0.1",
        "8.8.8.8", "8.8.4.4",
        "9.9.9.9", "149.112.112.112",
        "208.67.222.222",
        "94.140.14.14",
        "178.22.122.100",
        "77.88.8.8",
        "223.5.5.5",
        "https://cloudflare-dns.com/dns-query",
        "https://dns.google/dns-query",
        "https://dns.quad9.net/dns-query",
    )

    /**
     * The SOCKS credentials of the live tunnel's inbound (null = no
     * auth). Java's SOCKS support reads them through the global
     * Authenticator — the app installs no other one, so this one
     * only answers for the loopback proxy and returns null for
     * everything else. Set by the ViewModel before a scan run.
     */
    @Volatile
    var socksCredentials: Pair<String, String>? = null

    private val authenticatorInstalled = java.util.concurrent.atomic.AtomicBoolean(false)

    fun ensureAuthenticator() {
        if (!authenticatorInstalled.compareAndSet(false, true)) return
        Authenticator.setDefault(object : Authenticator() {
            override fun getPasswordAuthentication(): PasswordAuthentication? {
                val creds = socksCredentials ?: return null
                if (requestingHost != "127.0.0.1" && requestingHost != "localhost") return null
                if (creds.first.isEmpty()) return null
                return PasswordAuthentication(creds.first, creds.second.toCharArray())
            }
        })
    }

    private fun socksProxy(port: Int): Proxy =
        Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port))

    /** One end-to-end probe of [server] (any shape the settings accept). */
    suspend fun probe(
        server: String,
        socksPort: Int,
        timeoutMs: Int = 6_000,
    ): DnsProbeResult = withContext(Dispatchers.IO) {
        ensureAuthenticator()
        val kind = parseResolver(server)
        val t0 = android.os.SystemClock.elapsedRealtime()
        fun ms() = android.os.SystemClock.elapsedRealtime() - t0
        try {
            when (kind) {
                is ResolverKind.Unsupported -> DnsProbeResult(
                    server, transport = "—", viaTunnel = true,
                    latencyMs = -1, ok = false, detail = "unsupported",
                )
                is ResolverKind.Doh -> {
                    val response = dohQuery(kind.url, if (kind.viaTunnel) socksProxy(socksPort) else null, timeoutMs)
                        ?: return@withContext DnsProbeResult(
                            server, transport = "DoH", viaTunnel = kind.viaTunnel,
                            latencyMs = -1, ok = false, detail = "no answer",
                        )
                    finish(server, "DoH", kind.viaTunnel, response, ms())
                }
                is ResolverKind.Dot -> {
                    val response = dotQuery(kind.host, kind.port, socksProxy(socksPort), timeoutMs)
                        ?: return@withContext DnsProbeResult(
                            server, transport = "DoT", viaTunnel = true,
                            latencyMs = -1, ok = false, detail = "no answer",
                        )
                    finish(server, "DoT", true, response, ms())
                }
                is ResolverKind.Tcp -> {
                    val response = tcpQuery(
                        kind.host, kind.port,
                        if (kind.viaTunnel) socksProxy(socksPort) else null, timeoutMs,
                    ) ?: return@withContext DnsProbeResult(
                        server, transport = "TCP/53", viaTunnel = kind.viaTunnel,
                        latencyMs = -1, ok = false, detail = "no answer",
                    )
                    finish(server, "TCP/53", kind.viaTunnel, response, ms())
                }
            }
        } catch (e: Exception) {
            DnsProbeResult(
                server,
                transport = when (kind) {
                    is ResolverKind.Doh -> "DoH"
                    is ResolverKind.Dot -> "DoT"
                    is ResolverKind.Tcp -> "TCP/53"
                    is ResolverKind.Unsupported -> "—"
                },
                viaTunnel = when (kind) {
                    is ResolverKind.Doh -> kind.viaTunnel
                    is ResolverKind.Tcp -> kind.viaTunnel
                    else -> true
                },
                latencyMs = -1, ok = false,
                detail = (e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName).take(48),
            )
        }
    }

    private fun finish(
        server: String, transport: String, viaTunnel: Boolean,
        response: ByteArray, latencyMs: Long,
    ): DnsProbeResult {
        val parsed = parseDnsResponseHeader(response)
            ?: return DnsProbeResult(server, transport, viaTunnel, -1, false, "bad reply")
        val (_, rcode, anCount) = parsed
        return when {
            rcode != 0 -> DnsProbeResult(server, transport, viaTunnel, latencyMs, false, "RCODE $rcode")
            anCount == 0 -> DnsProbeResult(server, transport, viaTunnel, latencyMs, false, "no answer")
            else -> DnsProbeResult(server, transport, viaTunnel, latencyMs, true, "$anCount answer")
        }
    }

    private fun newQueryId(): Int = (0..0xFFFF).random()

    /** DoH wire-format GET (RFC 8484). Null on any transport failure. */
    private fun dohQuery(endpoint: String, proxy: Proxy?, timeoutMs: Int): ByteArray? {
        val id = newQueryId()
        val query = buildDnsQuery(SCAN_HOST, id)
        val b64 = Base64.encodeToString(query, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
        val sep = if ('?' in endpoint) '&' else '?'
        // URL.openConnection(null) throws — a null proxy means a
        // direct connection, which is the no-arg overload.
        val conn = if (proxy != null) {
            URL("$endpoint${sep}dns=$b64").openConnection(proxy) as HttpURLConnection
        } else {
            URL("$endpoint${sep}dns=$b64").openConnection() as HttpURLConnection
        }
        conn.connectTimeout = timeoutMs
        conn.readTimeout = timeoutMs
        conn.instanceFollowRedirects = false
        conn.setRequestProperty("Accept", "application/dns-message")
        return try {
            if (conn.responseCode != 200) return null
            val body = HttpFetch.readBytesCapped(conn.inputStream, 64 * 1024) ?: return null
            val (respId, _, _) = parseDnsResponseHeader(body) ?: return null
            if (respId != id) return null
            body
        } catch (_: Exception) {
            null
        } finally {
            conn.disconnect()
        }
    }

    /** DNS-over-TLS: one query over an SSL socket (through the proxy). */
    private fun dotQuery(host: String, port: Int, proxy: Proxy, timeoutMs: Int): ByteArray? {
        val id = newQueryId()
        val query = buildDnsQuery(SCAN_HOST, id)
        val raw = Socket(proxy)
        try {
            // Unresolved: the SOCKS proxy resolves the name at the
            // exit, so the probe never leaks a lookup to the local DNS.
            raw.connect(InetSocketAddress.createUnresolved(host, port), timeoutMs)
            raw.soTimeout = timeoutMs
            val ssl = SSLSocketFactory.getDefault().createSocket(raw, host, port, true) as javax.net.ssl.SSLSocket
            ssl.soTimeout = timeoutMs
            try {
                ssl.startHandshake()
                val out = DataOutputStream(ssl.outputStream)
                out.writeShort(query.size)
                out.write(query)
                out.flush()
                val input = DataInputStream(ssl.inputStream)
                val len = input.readUnsignedShort()
                if (len <= 0 || len > 64 * 1024) return null
                val body = ByteArray(len)
                input.readFully(body)
                val (respId, _, _) = parseDnsResponseHeader(body) ?: return null
                if (respId != id) return null
                return body
            } finally {
                runCatching { ssl.close() }
            }
        } catch (_: Exception) {
            return null
        } finally {
            runCatching { raw.close() }
        }
    }

    /** DNS-over-TCP (plain resolver): length-prefixed query, one reply. */
    private fun tcpQuery(host: String, port: Int, proxy: Proxy?, timeoutMs: Int): ByteArray? {
        val id = newQueryId()
        val query = buildDnsQuery(SCAN_HOST, id)
        val socket = if (proxy != null) Socket(proxy) else Socket()
        try {
            socket.connect(
                if (proxy != null) InetSocketAddress.createUnresolved(host, port) else InetSocketAddress(host, port),
                timeoutMs,
            )
            socket.soTimeout = timeoutMs
            val out = DataOutputStream(socket.getOutputStream())
            out.writeShort(query.size)
            out.write(query)
            out.flush()
            val input = DataInputStream(socket.getInputStream())
            val len = input.readUnsignedShort()
            if (len <= 0 || len > 64 * 1024) return null
            val body = ByteArray(len)
            input.readFully(body)
            val (respId, _, _) = parseDnsResponseHeader(body) ?: return null
            if (respId != id) return null
            return body
        } catch (_: Exception) {
            return null
        } finally {
            runCatching { socket.close() }
        }
    }
}
