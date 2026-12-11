package com.amyrmo.damavand.lite

import java.net.Authenticator
import java.net.PasswordAuthentication

/**
 * The SOCKS username/password for in-app probes through the live
 * tunnel's loopback SOCKS inbound (DNS scanner, speed test, DNS leak
 * check). Java's SOCKS client reads credentials only through the
 * process-wide default [Authenticator]; the app installs no other
 * one, so this single shared instance answers for 127.0.0.1 /
 * localhost only and returns null for every other host. Callers set
 * [credentials] from the settings before a run (null = no auth).
 */
object LoopbackSocksAuth {
    @Volatile
    var credentials: Pair<String, String>? = null

    private val installed = java.util.concurrent.atomic.AtomicBoolean(false)

    fun install() {
        if (!installed.compareAndSet(false, true)) return
        Authenticator.setDefault(object : Authenticator() {
            override fun getPasswordAuthentication(): PasswordAuthentication? {
                val creds = credentials ?: return null
                if (requestingHost != "127.0.0.1" && requestingHost != "localhost") return null
                if (creds.first.isEmpty()) return null
                return PasswordAuthentication(creds.first, creds.second.toCharArray())
            }
        })
    }

    /** Set [credentials] from a SOCKS user/pass pair (blank user = no auth) and install. */
    fun use(user: String, pass: String) {
        credentials = if (user.isNotEmpty()) user to pass else null
        install()
    }
}
