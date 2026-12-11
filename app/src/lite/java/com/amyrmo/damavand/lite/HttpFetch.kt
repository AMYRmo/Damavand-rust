package com.amyrmo.damavand.lite

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.HttpURLConnection
import java.net.URL

/**
 * One HTTP(S) fetch that works in BOTH network states (2.0.2).
 *
 * The phone is often on a VPN whose tunnel is up but does not carry the
 * app's traffic (or whose DNS breaks), while the direct mobile/WiFi path
 * is fine — or the other way round (direct path filtered, tunnel fine).
 * A plain HttpURLConnection only ever tries the default route, so the
 * subscription import and the geo download failed in exactly that state
 * (seen on-device 2026-11-15 with the VPN on: both the owner's own
 * subscription and a GitHub-hosted sub failed, although both answer
 * 200 from the server).
 *
 * So: try the default route first; on any failure, retry the same URL
 * on every available non-VPN network (mobile/WiFi underneath the VPN)
 * via [android.net.Network.openConnection], which bypasses the tunnel.
 * Returns a connected [HttpURLConnection] with a 2xx response, or null
 * when every route failed. Callers own the returned connection.
 */
object HttpFetch {

    /**
     * What a fetch ended as (1.0.1.2, #111): a non-2xx HTTP answer
     * (404/403 for a dead sub URL) is NOT a network failure, and the
     * caller needs to tell the user which one it was.
     */
    sealed interface Outcome {
        data class Ok(val connection: HttpURLConnection) : Outcome
        data class HttpError(val status: Int) : Outcome
        data object Failed : Outcome
        // Audit (#80): the redirect limit used to surface as the
        // redirect's own 3xx code, looking like a server error.
        data object TooManyRedirects : Outcome
    }

    /**
     * Bounded reads (1.0.7, C-20): never load an unbounded body into
     * memory — a hostile panel / file could OOM the app. Returns null
     * when the stream exceeds [maxBytes] (the caller treats it as a
     * failed fetch/import, exactly like a transport failure).
     */
    fun readTextCapped(stream: java.io.InputStream, maxBytes: Int): String? {
        val bytes = readBytesCapped(stream, maxBytes) ?: return null
        return String(bytes, Charsets.UTF_8)
    }

    fun readBytesCapped(stream: java.io.InputStream, maxBytes: Int): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(32 * 1024)
        var total = 0L
        while (true) {
            val read = stream.read(buf)
            if (read == -1) break
            total += read
            if (total > maxBytes) return null
            out.write(buf, 0, read)
        }
        return out.toByteArray()
    }

    fun openConnection(
        context: Context,
        url: String,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        userAgent: String,
        // 1.0.6 (PattNG P76, ruleset import): an explicit HTTP proxy
        // for the default-route attempt (the local HTTP proxy on
        // socksPort+1 while the VPN is on). Null = direct.
        proxy: java.net.Proxy? = null,
    ): HttpURLConnection? {
        return when (val outcome = openConnectionDetailed(context, url, connectTimeoutMs, readTimeoutMs, userAgent, proxy)) {
            is Outcome.Ok -> outcome.connection
            else -> null
        }
    }

    fun openConnectionDetailed(
        context: Context,
        url: String,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        userAgent: String,
        proxy: java.net.Proxy? = null,
        // Audit (#29): an overall deadline for the whole fetch
        // (attempt 1 + attempt 2) and a cancellation signal, so a
        // geo/subscription download cannot hang for many minutes and
        // Cancel can actually interrupt it. 0 = no overall deadline.
        deadlineMs: Long = 0L,
        isCancelled: (() -> Boolean)? = null,
    ): Outcome {
        // Audit (#82): a 0 timeout means "no timeout" on
        // HttpURLConnection — clamp to at least 1 s.
        val connectTimeoutMs = connectTimeoutMs.coerceAtLeast(1000)
        val readTimeoutMs = readTimeoutMs.coerceAtLeast(1000)
        val deadlineAt = if (deadlineMs > 0) {
            android.os.SystemClock.elapsedRealtime() + deadlineMs
        } else Long.MAX_VALUE
        fun pastDeadline(): Boolean =
            android.os.SystemClock.elapsedRealtime() >= deadlineAt
        var lastStatus: Int? = null
        var attempt2SawHttpError = false
        // Attempt 1: the default route (through the VPN when it is on),
        // or through the given proxy when one is passed. The no-arg
        // openConnection() is kept for the direct case, so a system
        // (Wi-Fi) proxy still applies there as before.
        when (val r = fetchWithRedirects(
            { u ->
                if (proxy != null) {
                    (URL(u).openConnection(proxy) as HttpURLConnection).also { c ->
                        // Review fix (Wave B HTTP inbound auth): the
                        // local HTTP proxy answers 407 without the
                        // SOCKS credential; OkHttp copies this header
                        // onto the CONNECT for https URLs too.
                        localProxyAuthHeader(proxy)?.let { c.setRequestProperty("Proxy-Authorization", it) }
                    }
                } else {
                    URL(u).openConnection() as HttpURLConnection
                }
            },
            url, connectTimeoutMs, readTimeoutMs, userAgent,
        )) {
            is Outcome.Ok -> return r
            is Outcome.HttpError -> lastStatus = r.status
            is Outcome.TooManyRedirects -> return r
            is Outcome.Failed -> {}
        }
        if (isCancelled?.invoke() == true || pastDeadline()) return Outcome.Failed
        // Attempt 2: each non-VPN network, bypassing the tunnel.
        // 1.0.20: when the caller passed an explicit proxy (the local
        // HTTP proxy for ruleset import), a direct attempt 2 defeated
        // the proxy-only intent — skip it.
        if (proxy != null) return lastStatus?.let { Outcome.HttpError(it) } ?: Outcome.Failed
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return lastStatus?.let { Outcome.HttpError(it) } ?: Outcome.Failed
        // Audit (#81): the default network was already tried in
        // attempt 1 — retrying it here doubled its full timeouts.
        val defaultNetwork = runCatching { cm.activeNetwork }.getOrNull()
        for (network in cm.allNetworks) {
            if (isCancelled?.invoke() == true || pastDeadline()) return Outcome.Failed
            if (network == defaultNetwork) continue
            val caps = runCatching { cm.getNetworkCapabilities(network) }.getOrNull() ?: continue
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue
            // Audit (#29): skip suspended networks and ones that
            // never validated — a captive-portal / suspended Wi-Fi
            // used to burn full timeouts before the working route.
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED).not()) continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
            when (val r = fetchWithRedirects(
                { u -> network.openConnection(URL(u)) as HttpURLConnection },
                url, connectTimeoutMs, readTimeoutMs, userAgent,
            )) {
                is Outcome.Ok -> return r
                is Outcome.HttpError -> {
                    lastStatus = r.status
                    attempt2SawHttpError = true
                }
                is Outcome.TooManyRedirects -> return r
                is Outcome.Failed -> {}
            }
        }
        // Audit (#78): when attempt 2 failed on transport (no HTTP
        // answer at all), the attempt-1 status must not be reported
        // as if it were attempt 2's outcome.
        if (!attempt2SawHttpError && lastStatus != null && cm.allNetworks.any { it != defaultNetwork }) {
            return Outcome.Failed
        }
        return lastStatus?.let { Outcome.HttpError(it) } ?: Outcome.Failed
    }

    /**
     * One fetch with a manual redirect loop (1.0.6, PattNG P76,
     * 96333136): at most 3 redirects, and an HTTPS -> HTTP
     * downgrade is never followed (the subscription content would
     * travel in cleartext). HttpURLConnection's automatic
     * redirect handling has neither limit, so it is disabled in
     * [HttpURLConnection.configure] and the loop below does it.
     * The only header we send is User-Agent, so there is no
     * credential to strip on a cross-origin hop.
     */
    private fun fetchWithRedirects(
        open: (String) -> HttpURLConnection,
        url: String,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        userAgent: String,
    ): Outcome {
        var current = url
        var redirects = 0
        while (true) {
            val conn = try {
                open(current).apply { configure(connectTimeoutMs, readTimeoutMs, userAgent) }
            } catch (_: Exception) {
                return Outcome.Failed
            }
            val code = try {
                conn.responseCode
            } catch (_: Exception) {
                conn.disconnect()
                return Outcome.Failed
            }
            if (code in 200..299) return Outcome.Ok(conn)
            if (code in setOf(301, 302, 303, 307, 308)) {
                if (redirects >= 3) {
                    conn.disconnect()
                    return Outcome.TooManyRedirects
                }
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) return Outcome.HttpError(code)
                val next = try {
                    URL(URL(current), location)
                } catch (_: Exception) {
                    return Outcome.HttpError(code)
                }
                if (URL(current).protocol == "https" && next.protocol != "https") {
                    return Outcome.Failed
                }
                current = next.toString()
                redirects++
                continue
            }
            conn.disconnect()
            return Outcome.HttpError(code)
        }
    }

    private fun HttpURLConnection.configure(
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        userAgent: String,
    ) {
        connectTimeout = connectTimeoutMs
        readTimeout = readTimeoutMs
        setRequestProperty("User-Agent", userAgent)
        // Manual redirect loop in fetchWithRedirects (1.0.6).
        instanceFollowRedirects = false
    }

    /** Basic `Proxy-Authorization` for the app's own loopback HTTP
     * proxy when its inbound requires auth; null for any other proxy. */
    private fun localProxyAuthHeader(proxy: java.net.Proxy): String? {
        val addr = proxy.address() as? java.net.InetSocketAddress ?: return null
        if (addr.hostString != "127.0.0.1" || addr.port != LiteVpnService.activeLocalHttpPort) return null
        val (user, pass) = LiteVpnService.activeLocalProxyAuth ?: return null
        return "Basic " + android.util.Base64.encodeToString(
            "$user:$pass".toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP,
        )
    }
}
