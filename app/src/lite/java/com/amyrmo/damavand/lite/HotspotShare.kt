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

    /** Best guess at the hotspot/LAN address, or null when offline. */
    fun hotspotAddress(): LanAddress? {
        val all = lanAddresses()
        if (all.isEmpty()) return null
        // A Wi-Fi hotspot is usually wlan0/swlan0/ap0; USB tethering
        // is rndis0/usb0. Anything except the tunnel works, though.
        return all.firstOrNull {
            it.iface.contains("wlan") || it.iface.contains("swlan") || it.iface.contains("ap") ||
                it.iface.contains("rndis") || it.iface.contains("usb")
        } ?: all.first()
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
