package com.amyrmo.damavand.lite

import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Hotspot sharing (1.0.23): no-root VPN sharing over the phone's
 * hotspot. Android does not route tethered traffic through the VPN
 * without root, so the laptop uses the phone as a LAN proxy instead:
 * the SOCKS/HTTP inbounds already listen on 0.0.0.0 when
 * socks_share_lan is on. This helper only reads the LAN address and
 * the ARP table — no root, no new permissions, no network calls.
 */
object HotspotShare {

    data class LanAddress(val iface: String, val ip: String)
    data class Device(val ip: String, val mac: String, val iface: String)

    data class Info(
        val shareLanOn: Boolean,
        val socksPort: Int,
        val httpPort: Int?,
        val address: LanAddress?,
        val devices: List<Device>,
        // Audit-1027 (#270): the SOCKS/HTTP inbounds exist only inside
        // the per-connect core config, so the card must know whether
        // the tunnel is up. Defaults to false; the caller passes the
        // live tunnel state (see LiteViewModel.refreshHotspot).
        val connected: Boolean = false,
    )

    /** All up, non-loopback IPv4 addresses, except the VPN tunnel. */
    fun lanAddresses(): List<LanAddress> = runCatching {
        val out = mutableListOf<LanAddress>()
        val ifaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
        while (ifaces.hasMoreElements()) {
            val iface = ifaces.nextElement()
            if (!iface.isUp || iface.isLoopback) continue
            if (iface.name.startsWith("tun")) continue
            val addrs = iface.inetAddresses
            while (addrs.hasMoreElements()) {
                val addr = addrs.nextElement()
                if (addr is Inet4Address && !addr.isLoopbackAddress) {
                    out.add(LanAddress(iface.name, addr.hostAddress ?: continue))
                }
            }
        }
        out
    }.getOrElse { emptyList() }

    /**
     * The hotspot/tether address, or null when no tether interface is
     * up. Audit-1027 (#269): the old fallback returned the first
     * interface of any kind (home Wi-Fi, cellular), so the card
     * advertised an address a hotspot client cannot reach. Only an
     * interface that IS a tether interface counts, matched by exact
     * name — the old loose `contains("ap")` also matched e.g. `tap0`.
     * `wlan0` is the hotspot interface on many devices but also the
     * Wi-Fi client interface, so it counts only on Android's default
     * tether subnet (192.168.43.x); as a client it holds the home LAN
     * address instead. When in doubt this returns null and the card
     * falls through to its "no address" state.
     */
    fun hotspotAddress(): LanAddress? {
        val all = lanAddresses()
        if (all.isEmpty()) return null
        return all.firstOrNull { isTetherInterface(it) }
    }

    private fun isTetherInterface(addr: LanAddress): Boolean = when (addr.iface) {
        // Dedicated tether interfaces: Wi-Fi AP (some devices),
        // Samsung AP, USB tethering.
        "ap0", "swlan0", "rndis0", "usb0" -> true
        // wlan0 doubles as the Wi-Fi client interface — only a
        // tether address (Android's default 192.168.43.x range)
        // proves the hotspot is actually active on it.
        "wlan0" -> addr.ip.startsWith("192.168.43.")
        else -> false
    }

    /** Devices seen on the LAN (the ARP table) — the hotspot clients. */
    fun devices(iface: String? = null): List<Device> = runCatching {
        val file = java.io.File("/proc/net/arp")
        if (!file.canRead()) return emptyList()
        val out = mutableListOf<Device>()
        file.readLines().drop(1).forEach { line ->
            // IP address, HW type, Flags, HW address, Mask, Device.
            val cols = line.trim().split(Regex("\\s+"))
            if (cols.size < 6) return@forEach
            val ip = cols[0]
            val flags = cols[2]
            val mac = cols[3]
            val dev = cols[5]
            if (flags != "0x2") return@forEach
            if (mac == "00:00:00:00:00:00") return@forEach
            if (iface != null && dev != iface) return@forEach
            out.add(Device(ip, mac, dev))
        }
        out
    }.getOrElse { emptyList() }
}
