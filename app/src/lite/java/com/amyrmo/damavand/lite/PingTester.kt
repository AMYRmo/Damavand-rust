package com.amyrmo.damavand.lite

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
 * server whose cert belonged to another SNI pinged green while Xray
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
 */
object PingTester {

    private const val TIMEOUT_MS = 5000

    // 3.2.11 (PattNG PREF_PREFER_IPV6): when the profile's address is a
    // hostname, pick the resolved address of the preferred family.
    private fun resolveTarget(host: String, preferIpv6: Boolean): InetAddress {
        val all = runCatching { InetAddress.getAllByName(host) }.getOrNull()
            ?: return InetAddress.getByName(host)
        return all.firstOrNull { (it is Inet6Address) == preferIpv6 } ?: all.first()
    }

    fun ping(profile: Profile, preferIpv6: Boolean = false): Long {
        val parsed = XrayConfig.parse(profile.link) ?: return -1
        val t0 = System.currentTimeMillis()
        return try {
            val target = resolveTarget(parsed.addr, preferIpv6)
            Socket().use { socket ->
                socket.connect(InetSocketAddress(target, parsed.port), TIMEOUT_MS)
            }
            System.currentTimeMillis() - t0
        } catch (_: Exception) {
            -1
        }
    }
}
