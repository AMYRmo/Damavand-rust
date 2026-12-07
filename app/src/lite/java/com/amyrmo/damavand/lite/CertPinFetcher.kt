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

    fun fetchSha256(host: String, port: Int, sni: String?, timeoutMs: Int = 5000): String? {
        if (host.isBlank() || port !in 1..65535) return null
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
                it.connect(InetSocketAddress(host, port), timeoutMs)
                it.soTimeout = timeoutMs
                val serverName = sni?.takeIf { it.isNotBlank() } ?: host
                if (!isIpLiteral(serverName)) {
                    val params = SSLParameters()
                    params.serverNames = listOf(SNIHostName(serverName))
                    it.sslParameters = params
                }
                it.startHandshake()
                val cert = it.session.peerCertificates.firstOrNull() as? X509Certificate
                    ?: return null
                val digest = MessageDigest.getInstance("SHA-256").digest(cert.encoded)
                digest.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
            }
        } catch (_: Exception) {
            null
        }
    }
}
