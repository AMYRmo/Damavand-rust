package com.amyrmo.damavand.lite

import java.net.InetSocketAddress
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Fetch a server's leaf-certificate SHA-256 pin (1.0.6, PattNG P76,
 * CertificateFingerprintManager — but PattNG does the handshake in
 * native libv2ray, which Damavand's zedcore.aar does not expose, so
 * this is a plain-Kotlin TLS handshake instead).
 *
 * Trust-all on purpose: the point is to pin an untrusted /
 * self-signed certificate. The hash is the leaf certificate's DER
 * bytes, hex lowercase.
 *
 * Limitation: Hysteria2 serves its certificate over QUIC, not TCP —
 * this fetches the certificate the server presents on TCP 443,
 * which is the same certificate on the usual single-cert setups.
 * When the server presents a different cert on QUIC, the pin will
 * not match and the user must paste it by hand.
 */
object CertPinFetcher {
    private fun isIpLiteral(host: String): Boolean {
        if (host.startsWith("[") && host.endsWith("]")) return true
        val v4 = host.split(".")
        if (v4.size == 4 && v4.all { it.toIntOrNull() in 0..255 }) return true
        return host.contains(":")
    }

    /** True when the host looks like a dotted quad but is out of range (audit #84). */
    private fun isInvalidDottedQuad(host: String): Boolean {
        val parts = host.split(".")
        if (parts.size != 4) return false
        if (!parts.all { it.isNotEmpty() && it.all(Char::isDigit) }) return false
        return parts.any { (it.toIntOrNull() ?: 256) !in 0..255 }
    }

    fun fetchSha256(host: String, port: Int, sni: String?, timeoutMs: Int = 5000): String? =
        fetchSha256Detailed(host, port, sni, timeoutMs).first

    /**
     * Audit (#85): the same fetch, plus a failure reason — every
     * failure used to return bare null, so callers could only show a
     * generic "fetch failed".
     */
    fun fetchSha256Detailed(
        host: String, port: Int, sni: String?, timeoutMs: Int = 5000,
    ): Pair<String?, String?> {
        // Audit (#85a): trim — 'example.com ' failed DNS.
        val cleanHost = host.trim()
        val cleanSni = sni?.trim()
        if (cleanHost.isBlank() || port !in 1..65535) return null to "invalid host or port"
        // Audit (#84): a mistyped IP fails fast as invalid, instead
        // of going to DNS and failing generically.
        if (isInvalidDottedQuad(cleanHost)) return null to "invalid IP address"
        // Audit (#83): strip brackets — InetSocketAddress does not,
        // so '[::1]' was resolved as a hostname and always failed.
        val connectHost = cleanHost.removeSurrounding("[", "]")
        return try {
            val trustAll = arrayOf<TrustManager>(object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            })
            val ssl = SSLContext.getInstance("TLS")
            ssl.init(null, trustAll, SecureRandom())
            // 1.0.20: the socket used to leak on every failure path
            // (only the success path closed it) — use{} closes it
            // always. SNIHostName also throws for IP-literal hosts,
            // so pin fetch always failed for raw-IP servers — skip
            // the serverNames when the host is an IP.
            val socket = ssl.socketFactory.createSocket() as SSLSocket
            socket.use {
                it.connect(InetSocketAddress(connectHost, port), timeoutMs)
                it.soTimeout = timeoutMs
                val serverName = cleanSni?.takeIf { it.isNotBlank() } ?: cleanHost
                if (!isIpLiteral(serverName)) {
                    val params = SSLParameters()
                    params.serverNames = listOf(SNIHostName(serverName.removeSurrounding("[", "]")))
                    it.sslParameters = params
                }
                // Audit (#85c): soTimeout is per read, so a slow
                // server could stretch the handshake far past
                // timeoutMs — run it on a worker thread and bound
                // the whole handshake to timeoutMs.
                var handshakeError: Exception? = null
                val handshake = Thread({
                    try {
                        it.startHandshake()
                    } catch (e: Exception) {
                        handshakeError = e
                    }
                }, "certpin-handshake")
                handshake.isDaemon = true
                handshake.start()
                handshake.join(timeoutMs.toLong())
                if (handshake.isAlive) {
                    runCatching { it.close() }
                    handshake.join(1000)
                    return null to "handshake timed out"
                }
                handshakeError?.let { return null to (it.message ?: it.javaClass.simpleName) }
                val cert = it.session.peerCertificates.firstOrNull() as? X509Certificate
                    ?: return null to "no certificate presented"
                val digest = MessageDigest.getInstance("SHA-256").digest(cert.encoded)
                digest.joinToString("") { "%02x".format(it.toInt() and 0xFF) } to null
            }
        } catch (e: Exception) {
            null to (e.message ?: e.javaClass.simpleName)
        }
    }
}
