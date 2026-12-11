package com.amyrmo.damavand.lite

import java.net.InetAddress
import java.net.InetSocketAddress
import kotlin.random.Random

/**
 * DNS leak check (Wave B, item 9): does the phone's DNS stay inside
 * the tunnel, or does some of it bypass it?
 *
 * Method — the same test hostname, resolved two ways, then compared:
 * 1. through the tunnel's configured resolver: a raw DNS A query for
 *    [TEST_HOST] sent by UDP to the first IP resolver in settings
 *    (default 8.8.8.8). While the tunnel is up in TUN mode this
 *    packet travels through the tunnel; in proxy-only mode it goes
 *    direct, which the comparison then shows.
 * 2. through the system resolver: [InetAddress.getAllByName], which
 *    is whatever Android uses — the VPN's DNS servers while a tunnel
 *    is up, the operator's resolver otherwise.
 *
 * The hostname is Akamai's `whoami.akamai.net`: its A answer IS the
 * public IP of the resolver that asked for it, so each answer names
 * the resolver that did the lookup. The verdict (in the ViewModel)
 * compares the two answers:
 * - same resolver IP → no leak: both paths reached the same server,
 *   so lookups go through the tunnel's resolver;
 * - different resolver IPs → leak: system DNS reached another
 *   server, so some lookups bypass the tunnel;
 * - either side unanswered → inconclusive, never a leak verdict.
 *
 * Two honest limits, stated on screen: a resolver IP is not the
 * exit IP — the check compares resolvers with each other, it does
 * not claim the resolver is the exit — and with FakeDNS on, the
 * system answer is a placeholder (198.18/19.x.x) that cannot be
 * compared, so that case also reads inconclusive.
 */
object DnsLeakCheck {

    /** Akamai's whoami host: its A record is the asking resolver's IP. */
    const val TEST_HOST = "whoami.akamai.net"

    data class Result(
        val tunnelResolverIp: String?,
        val systemResolverIp: String?,
    )

    /** One raw DNS A query over UDP; the resolver's own public IP, or null. */
    /**
     * Review fix: this used to send the UDP query straight from the
     * app — but the app excludes itself from its own VPN, so the
     * "tunnel" side actually went over the physical network. The
     * query now goes as DNS-over-TCP through the live tunnel's
     * loopback SOCKS inbound ([socksPort]), with the resolver address
     * left unresolved so nothing is looked up locally.
     */
    fun queryResolverViaTunnel(
        resolverIp: String,
        socksPort: Int,
        host: String = TEST_HOST,
        timeoutMs: Int = 6000,
    ): String? {
        val query = buildQuery(host)
        val proxy = java.net.Proxy(java.net.Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", socksPort))
        java.net.Socket(proxy).use { socket ->
            socket.connect(InetSocketAddress.createUnresolved(resolverIp, 53), timeoutMs)
            socket.soTimeout = timeoutMs
            val out = java.io.DataOutputStream(socket.getOutputStream())
            out.writeShort(query.size)
            out.write(query)
            out.flush()
            val input = java.io.DataInputStream(socket.getInputStream())
            val len = input.readUnsignedShort()
            if (len < 12 || len > 64 * 1024) return null
            val body = ByteArray(len)
            input.readFully(body)
            return parseAnswer(body, len)
        }
    }

    fun systemResolverIp(host: String = TEST_HOST): String? {
        val all = runCatching { InetAddress.getAllByName(host) }.getOrNull() ?: return null
        return all.firstOrNull { it.address.size == 4 }?.hostAddress
    }

    /** Both lookups; either side may be null (unanswered), never throwing. */
    fun run(resolverIp: String, socksPort: Int): Result {
        val tunnel = runCatching { queryResolverViaTunnel(resolverIp, socksPort) }.getOrNull()
        val system = runCatching { systemResolverIp() }.getOrNull()
        return Result(tunnel, system)
    }

    private fun buildQuery(host: String): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        fun u16(v: Int) {
            out.write(v shr 8)
            out.write(v and 0xFF)
        }
        u16(Random.nextInt(0, 65536))
        u16(0x0100)
        u16(1)
        u16(0)
        u16(0)
        u16(0)
        for (label in host.split(".")) {
            out.write(label.length)
            out.write(label.toByteArray(Charsets.US_ASCII))
        }
        out.write(0)
        u16(1) // A
        u16(1) // IN
        return out.toByteArray()
    }

    /** First A answer in the response, or null when there is none. */
    private fun parseAnswer(data: ByteArray, length: Int): String? {
        if (length < 12) return null
        val qdCount = u16(data, 4)
        val anCount = u16(data, 6)
        var off = 12
        repeat(qdCount) {
            off = skipName(data, off) + 4
            if (off > length) return null
        }
        repeat(anCount) {
            off = skipName(data, off)
            if (off + 10 > length) return null
            val type = u16(data, off)
            val rdLength = u16(data, off + 8)
            off += 10
            if (type == 1 && rdLength == 4 && off + 4 <= length) {
                return (0 until 4).joinToString(".") { (data[off + it].toInt() and 0xFF).toString() }
            }
            off += rdLength
        }
        return null
    }

    private fun u16(data: ByteArray, off: Int): Int =
        ((data[off].toInt() and 0xFF) shl 8) or (data[off + 1].toInt() and 0xFF)

    /** Skip a DNS name, following compression pointers (2 bytes) when met. */
    private fun skipName(data: ByteArray, off: Int): Int {
        var i = off
        while (i < data.size) {
            val len = data[i].toInt() and 0xFF
            if (len == 0) return i + 1
            if (len and 0xC0 == 0xC0) return i + 2
            i += 1 + len
        }
        return i
    }
}
