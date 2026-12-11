package com.amyrmo.damavand.lite

import android.os.SystemClock
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Real per-profile ping: a plain TCP connect to the profile's
 * address:port. Returns the round-trip time in milliseconds, or -1
 * when the profile is unreachable.
 *
 * 1.0.7 (ZedSecure parity): this used to also run a TLS handshake
 * with HTTPS hostname verification (1.0.7 C-16 in the Go line — a
 * server whose cert belonged to another SNI pinged green while DMcore
 * refused it). That handshake is the wrong test on Amir's network:
 * his operator's DPI kills TLS handshakes to Cloudflare IPs (the
 * 1.0.12 disconnect proof — CF :2053 dials reset ~30x in 3 min),
 * so a TCP-reachable config showed no ping at all: ZedSecure showed
 * ~17 pings for the AMYR sub while Damavand-rust showed 2, on the
 * same phone and network. ZedSecure's list ping is a plain TCP
 * connect (PingService.tcpPing) with no TLS — the tunnel itself is
 * what proves the cert, via the service's real tunnel test on the
 * fastest candidates. So the ping is TCP-only now; a wrong-cert
 * config may ping green again, and the connect will still refuse
 * it, exactly like ZedSecure.
 *
 * The 5 s timeout is kept (not ZedSecure's 2.5 s): his network has
 * shown live pings over 4 s, and a shorter timeout would drop
 * slow-but-alive servers from the list.
 *
 * 1.0.17 (audit W21, Amir: "پینگ ها رو واقعی کن"): DNS resolution
 * used to run INSIDE the measured time — the timer started before
 * resolveTarget, so a slow mobile DNS lookup (seconds on his
 * network) inflated the number and the row showed DNS + TCP, not
 * the server's latency. The address is resolved BEFORE the timer
 * now, and the clock is elapsedRealtime (immune to wall-clock
 * jumps) instead of currentTimeMillis.
 */
object PingTester {

    private const val TIMEOUT_MS = 5000

    /**
     * 1.0.20 (audit): one shared daemon pool for DNS resolves — the
     * first cut made a newSingleThreadExecutor per resolve and never
     * shut it down, leaking a thread per ping. A cached pool gives a
     * stuck lookup its own thread (a single shared thread would
     * serialise every later resolve behind the stuck one) and reaps
     * idle threads after 60 s; daemon threads never hold the process.
     */
    private val dnsExecutor = java.util.concurrent.Executors.newCachedThreadPool { r ->
        Thread(r, "ping-dns").apply { isDaemon = true }
    }

    // 3.2.11 (PattNG PREF_PREFER_IPV6): when the profile's address is a
    // hostname, pick the resolved address of the preferred family.
    private fun resolveTarget(host: String, preferIpv6: Boolean): InetAddress? {
        // 1.0.20: getAllByName has no timeout — a stuck mobile DNS
        // lookup used to hold a sweep semaphore permit for the
        // system DNS timeout (tens of seconds) and stall the whole
        // ping sweep. Resolve on a worker with a 5 s budget instead.
        // 1.0.21 (audit): the fallback inside the worker,
        // InetAddress.getByName(host) when getAllByName throws, was
        // itself an unbounded DNS lookup — future.cancel(true)
        // cannot interrupt it, so each failed resolve parked a
        // daemon thread until the system DNS call returned, and
        // repeated sweeps accumulated stuck threads. The fallback
        // is gone: getAllByName already goes through the same
        // resolver, so a throw there means the host does not
        // resolve, and ping() reports -1.
        val future = dnsExecutor.submit<InetAddress?> {
            val all = runCatching { InetAddress.getAllByName(host) }.getOrNull() ?: return@submit null
            all.firstOrNull { (it is Inet6Address) == preferIpv6 } ?: all.first()
        }
        return try {
            future.get(5, java.util.concurrent.TimeUnit.SECONDS)
        } finally {
            future.cancel(true)
        }
    }

    fun ping(profile: Profile, preferIpv6: Boolean = false): Long {
        val parsed = DMcoreConfig.parse(profile.link) ?: return -1
        // 1.0.17 (W21): resolve BEFORE the timer — see the class doc.
        val target = runCatching { resolveTarget(parsed.addr, preferIpv6) }.getOrNull() ?: return -1
        val t0 = SystemClock.elapsedRealtime()
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(target, parsed.port), TIMEOUT_MS)
            }
            SystemClock.elapsedRealtime() - t0
        } catch (_: Exception) {
            -1
        }
    }
}
