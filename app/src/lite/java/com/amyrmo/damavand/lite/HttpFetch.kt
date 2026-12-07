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
    ): Outcome {
        var lastStatus: Int? = null
        // Attempt 1: the default route (through the VPN when it is on),
        // or through the given proxy when one is passed. The no-arg
        // openConnection() is kept for the direct case, so a system
        // (Wi-Fi) proxy still applies there as before.
        when (val r = fetchWithRedirects(
            { u ->
                if (proxy != null) URL(u).openConnection(proxy) as HttpURLConnection
                else URL(u).openConnection() as HttpURLConnection
            },
            url, connectTimeoutMs, readTimeoutMs, userAgent,
        )) {
            is Outcome.Ok -> return r
            is Outcome.HttpError -> lastStatus = r.status
            is Outcome.Failed -> {}
        }
        // Attempt 2: each non-VPN network, bypassing the tunnel.
        // 1.0.20: when the caller passed an explicit proxy (the local
        // HTTP proxy for ruleset import), a direct attempt 2 defeated
        // the proxy-only intent — skip it.
        if (proxy != null) return lastStatus?.let { Outcome.HttpError(it) } ?: Outcome.Failed
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return lastStatus?.let { Outcome.HttpError(it) } ?: Outcome.Failed
        for (network in cm.allNetworks) {
            val caps = runCatching { cm.getNetworkCapabilities(network) }.getOrNull() ?: continue
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
            when (val r = fetchWithRedirects(
                { u -> network.openConnection(URL(u)) as HttpURLConnection },
                url, connectTimeoutMs, readTimeoutMs, userAgent,
            )) {
                is Outcome.Ok -> return r
                is Outcome.HttpError -> lastStatus = r.status
                is Outcome.Failed -> {}
            }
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
            if (code in setOf(301, 302, 303, 307, 308) && redirects < 3) {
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
}
