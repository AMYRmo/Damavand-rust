package com.amyrmo.damavand.lite.aether

import android.content.Context
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Delay test for an Aether profile (3.2.13) — a Lite-simplified port
 * of PattNG's AetherDelayTester: one core on the Aether listen port,
 * a GET of the delay-test URL through its SOCKS listener, the round
 * trip in milliseconds, or -1 when the tunnel cannot come up within
 * the budget. No DMcore is involved — the core dials out on its own, so
 * a profile that names an exit-node is measured without it, as the
 * core alone runs it; the exit-node only steers traffic once DMcore is
 * beside the core.
 *
 * One test at a time (the listen port is single, like PattNG's
 * `tunnels` mutex), and NEVER beside a live Aether session — the
 * caller refuses that case, since AetherEngine.start stops any
 * running session first and would kill the live tunnel.
 */
object AetherDelayTester {

    /** The whole test, tunnel start included (PattNG's TEST_BUDGET_MS). */
    private const val TEST_BUDGET_MS = 12_000L

    /**
     * 1.0.7 (A-8): Psiphon scans and Tor bootstraps take far longer
     * than 12 s — with the plain budget they ALWAYS scored -1 and
     * fastest-connect never picked them, while a real connect of the
     * same profile waited without a limit (A-1). Slow carriers get
     * a 60 s budget; the plain 12 s stays for the rest.
     */
    private const val SLOW_TEST_BUDGET_MS = 60_000L

    private fun needsSlowStart(core: AetherCore): Boolean =
        AetherArgs.aloneOf(core.arguments) != null ||
            AetherArgs.psiphonModeOf(core.arguments) != AetherPsiphon.OFF ||
            AetherArgs.torModeOf(core.arguments) != AetherTor.OFF

    private val tunnels = Mutex()

    /**
     * Audit-1029 (M20): null when the test could not run at all —
     * a refusal (a key renewal owns the core) is UNTESTABLE, not a
     * failure, and the callers record nothing for it. A genuine
     * failure still returns -1 and is stored as before.
     */
    suspend fun measure(
        context: Context,
        settings: AetherSettings,
        aetherPort: Int,
        testUrl: String,
    ): Long? = tunnels.withLock {
        if (!AetherEngine.isSupported(context)) return@withLock -1L
        val core = AetherCore.of(settings, aetherPort)
        if (core.invalidListener != null || core.unreachableListener != null) return@withLock -1L
        // 1.0.7 (A-6): a hand-written command that shares one port
        // between two listeners can never come up — refuse the test
        // with -1 instead of a misleading timeout.
        if (core.sharedPort != null) return@withLock -1L
        if (AetherArgs.invalidPort(core) != null) return@withLock -1L
        withContext(Dispatchers.IO) {
            val budget = if (needsSlowStart(core)) SLOW_TEST_BUDGET_MS else TEST_BUDGET_MS
            val deadline = System.currentTimeMillis() + budget
            // 1.0.21 (audit): the 1.0.20 isRunning check + start()
            // were two steps — the tunnels mutex serialises tests
            // only, not real connects, so a connect landing between
            // the check and start() lost its fresh tunnel to the
            // test's start() (which ends any running session first).
            // startIfIdle() does the check and the start atomically
            // under AetherEngine's lock: a live session makes the
            // test refuse with -1 instead of killing it. A connect
            // that lands AFTER the test started ends the test session
            // instead, and the token checks below score that -1.
            // Audit-1029 (M20): any refusal to start (a key
            // renewal owns the core, or a live session does) means
            // the test never ran — return null so the callers store
            // no false -1 ping for the profile.
            if (!AetherEngine.startIfIdle(context, core) {}) return@withContext null
            // 1.0.7 (A-16): stop ONLY this test's session — a real
            // connect that replaced it meanwhile must not lose its
            // core to this test's finally.
            val token = AetherEngine.currentSessionToken()
            try {
                val remaining = (deadline - System.currentTimeMillis()).coerceAtLeast(1L)
                if (!AetherEngine.awaitListening(remaining)) return@withContext -1L
                // 1.0.7 (A-16): the session may have been replaced by
                // a real connect while the test waited — whatever
                // listens now is not this test's core, so measuring
                // it would score the wrong profile.
                if (AetherEngine.currentSessionToken() !== token) return@withContext -1L
                val left = (deadline - System.currentTimeMillis()).toInt().coerceAtLeast(1000)
                val t0 = System.currentTimeMillis()
                val ok = try {
                    val proxy = Proxy(
                        Proxy.Type.SOCKS,
                        InetSocketAddress(AetherArgs.LOOPBACK, core.port),
                    )
                    val conn = URL(testUrl).openConnection(proxy) as HttpURLConnection
                    try {
                        conn.connectTimeout = left
                        conn.readTimeout = left
                        conn.instanceFollowRedirects = false
                        conn.connect()
                        val code = conn.responseCode
                        runCatching { conn.inputStream.use { it.read() } }
                        code == 204 || code == 200
                    } finally {
                        // 1.0.20 (audit): disconnect() used to run
                        // only on the success path — an error in
                        // connect()/responseCode leaked the socket
                        // until GC/timeout.
                        conn.disconnect()
                    }
                } catch (_: Exception) {
                    false
                }
                // 1.0.20 (audit): the token was only checked BEFORE
                // the GET — a real connect replacing the session
                // during it (same SOCKS port) scored the new core's
                // milliseconds against the tested profile.
                if (AetherEngine.currentSessionToken() !== token) return@withContext -1L
                if (!ok) -1L else System.currentTimeMillis() - t0
            } finally {
                AetherEngine.stopToken(token)
            }
        }
    }
}
