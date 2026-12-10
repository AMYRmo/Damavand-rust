package com.amyrmo.damavand.lite.aether

import android.content.Context
import com.amyrmo.damavand.lite.AppLog
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import org.xrayrust.mobile.XrayCore
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Runs the Aether core in-process, inside the unified DMcore 0.11.0
 * library — no separate OS process any more (1.0.29). [start] hands
 * the core's own command line, as a JSON array, to
 * [XrayCore.aetherCoreStart] and polls the job: while it reports
 * `{"state":"running"}` the tunnel is up, and a `done` result says
 * why it ended. [awaitListening] waits for the listener the app
 * dials to answer a SOCKS greeting — the listener is the core's own
 * now, so no parentage check is needed any more. [stop] cancels the
 * job and frees its slot.
 *
 * One session at a time (a singleton, like the service's single core);
 * a key renewal ([runOneShot]) runs no session beside it, and a
 * session never starts while a renewal runs — the core keeps its
 * settings in process-global variables, so two runs at once would
 * fight over them, the way two processes never did.
 *
 * What the process used to give the core now travels differently:
 * - The identity files reach it through `--config` /
 *   `--masque-config` / `--wg-config` (the work dir for a session,
 *   the renewal dir for a one-shot run), appended only where the
 *   command names none of its own.
 * - The Psiphon client and the Tor pluggable transport reach it
 *   through `--psiphon-bin`, one `--tor-pt` per transport,
 *   `--psiphon-config` (the overlay) and `--psiphon-dir`.
 * - `SSL_CERT_DIR`, `HOME` and `TMPDIR` are set on the app process
 *   with [XrayCore.aetherSetEnvironmentVariable] before the start.
 * - The core's argument parser only ever sets the variables its
 *   flags name, so a run can inherit a stale value from the run
 *   before it (a renewal's exit upstream, a carrier left in
 *   reverse). The variables the app knows are safe to clear are
 *   reset to empty where the command names no flag for them; the
 *   rest are flagged for the Phase 4 audit.
 * - No stdout is watched any more, so the Psiphon ready word, the
 *   exit-country learning and the per-line renewal log are gone:
 *   readiness is the SOCKS greeting plus a running job, the
 *   no-ECH-key stop and a Tor/Psiphon-inside-tunnel end are read
 *   out of the job's done result, and a renewal reports only its
 *   outcome line.
 */
object AetherEngine {

    private const val TAG = "AetherEngine"

    const val PSIPHON_BINARY_NAME = "libpsiphon-tunnel-core.so"
    const val TRANSPORT_BINARY_NAME = "liblyrebird.so"

    /** The transports lyrebird speaks, as the core names them. */
    private val torTransports = listOf("obfs4", "snowflake", "webtunnel", "meek_lite", "obfs3", "scramblesuit")

    private val androidCertificateDirectories = listOf(
        "/apex/com.android.conscrypt/cacerts",
        "/system/etc/security/cacerts",
    )

    /** The Psiphon overlay: resolvers of its own, since Android has no resolver config a Linux-built program could read. */
    private const val PSIPHON_OVERLAY_FILE = "psiphon-overlay.json"
    private const val PSIPHON_OVERLAY = """{"DNSResolverAlternateServers": ["1.1.1.1", "1.0.0.1", "8.8.8.8", "8.8.4.4"]}"""

    /** The core's words that it stopped for want of an ECH key (vendored tls.rs NO_ECH_KEY). */
    private const val NO_ECH_KEY_TEXT = "ECH is on but there is no ECH key to offer"

    private const val READY_POLL_MS = 500L
    private const val STOP_WAIT_MS = 5_000L
    private const val PROBE_TIMEOUT_MS = 500L

    private val errorLabel = Regex("""^(?:io|quic|h3|tls|ech|masque|capsule|api|other|identity refused): """)

    /** One session at a time. */
    @Volatile
    private var session: Session? = null

    /** A key renewal ([runOneShot]) is running; no session starts while it does. */
    @Volatile
    private var oneShotActive = false

    /** Whether the session core that ended on its own last stopped for want of an ECH key. */
    @Volatile
    private var stoppedForEchKey = false

    /** The core's words that Tor or Psiphon inside the tunnel had ended, when that is why the session ended. */
    @Volatile
    private var stoppedChainEnd: String? = null

    /** The core's own error, when the session ended on its own for no more specific reason. */
    @Volatile
    private var stoppedError: String? = null

    val isRunning: Boolean get() = session != null

    /** Audit-1029 (M18/M20): true while a key renewal owns the core — no session may start then. */
    val isRenewing: Boolean get() = oneShotActive

    /** What to tell the user of the session core that ended on its own last. */
    fun stoppedMessage(): String? = stoppedChainEnd ?: if (stoppedForEchKey) {
        NO_ECH_KEY_TEXT
    } else {
        stoppedError
    }

    /** Whether this build ships the in-process Aether core (DMcore ABI 1.19). */
    fun isSupported(context: Context): Boolean = runCatching { XrayCore.aetherAvailable() }.getOrDefault(false)

    /** Whether this build ships the Psiphon client; without it a profile with Psiphon cannot connect. */
    fun isPsiphonSupported(context: Context): Boolean =
        File(context.applicationInfo.nativeLibraryDir, PSIPHON_BINARY_NAME).canExecute()

    /** Whether this build ships the pluggable transport; without it Tor has no bridges where it is blocked. */
    fun isTorTransportsSupported(context: Context): Boolean =
        File(context.applicationInfo.nativeLibraryDir, TRANSPORT_BINARY_NAME).canExecute()

    /** The work dir: the core's identity files and the Psiphon state live here. */
    fun workDir(context: Context): File = File(context.filesDir, "aether")

    /**
     * Starts the session job for [core]. Any running session is ended
     * first, so a start that follows comes up only once the old job is
     * gone. [onExit] runs when the job ends on its own (not when [stop]
     * ends it — the caller already knows then). Returns false (and
     * starts nothing) while a key renewal runs: the renewal owns the
     * core until it finishes — Audit-1029 (M18), so the caller can
     * say "renewal running" instead of a generic "Aether failed".
     */
    @Synchronized
    fun start(context: Context, core: AetherCore, onExit: () -> Unit): Boolean {
        return startLocked(context, core, onExit)
    }

    /**
     * [start], but only when no session is running and no key renewal
     * is: the check and the start happen atomically under this object's
     * lock, so no real connect can slip in between them. The delay
     * tester uses this — a plain isRunning check followed by start()
     * was a TOCTOU: a connect landing in the window lost its fresh
     * tunnel to the test's start(), which ends any running session
     * first. Returns false (and starts nothing) when a session is
     * already up or a renewal runs.
     */
    @Synchronized
    fun startIfIdle(context: Context, core: AetherCore, onExit: () -> Unit): Boolean {
        if (session != null || oneShotActive) return false
        return startLocked(context, core, onExit)
    }

    private fun startLocked(context: Context, core: AetherCore, onExit: () -> Unit): Boolean {
        if (oneShotActive) {
            AppLog.w(TAG, "AetherCore: a key renewal is running; the session start is refused")
            return false
        }
        val old = session
        session = null
        if (old != null) endSession(old)
        val appContext = context.applicationContext
        // 1.0.20 (audit): finish any interrupted key renewal before
        // the core reads its identity files — a core started between
        // settle()'s per-file moves read a mixed old/new identity
        // set for a two-hop tunnel. settle() is a no-op when nothing
        // waits, and serialised with every other settle.
        runCatching { AetherIdentityManager.settle(appContext) }
        val workDir = workDir(appContext).apply { mkdirs() }
        val arguments = buildFinalArguments(appContext, withLogLevel(core.arguments, coreLogLevel()), workDir, workDir)
        applyEnvironment(appContext, arguments, workDir)
        // 3.2.21: the exact command the session runs with, so a core
        // that dies before doing anything can still be diagnosed
        // from the log.
        AppLog.i(TAG, "AetherCore: starting: ${AetherCore.COMMAND_NAME} ${arguments.joinToString(" ")}")
        val jobId = try {
            XrayCore.aetherCoreStart(JSONArray(arguments).toString())
        } catch (e: Exception) {
            AppLog.e(TAG, "AetherCore: failed to start the core", e)
            onExit()
            return false
        }
        val next = Session(
            core.port,
            arguments,
            onExit = onExit,
            jobId = jobId,
        )
        session = next
        stoppedForEchKey = false
        stoppedChainEnd = null
        stoppedError = null
        thread(name = "aether-core-poll", isDaemon = true) { pollSession(next) }
        return true
    }

    /**
     * Stops the session job. The work runs here, not queued: the job
     * is cancelled and its slot freed at once, and the poll loop is
     * waited for (bounded) so a start that follows does not race a
     * dying job over the same listener.
     */
    @Synchronized
    fun stop() {
        val current = session ?: return
        session = null
        endSession(current)
    }

    /** The opaque identity of the current session, for [stopToken]; null when there is none. */
    internal fun currentSessionToken(): Any? = session

    /**
     * Stops the session only when it is still [token] (1.0.7, A-16):
     * a ping test that ends after a real connect replaced its session
     * must not kill the new core. No-op when the session moved on.
     */
    @Synchronized
    fun stopToken(token: Any?) {
        val current = session ?: return
        if (token == null || current !== token) return
        session = null
        endSession(current)
    }

    /**
     * Waits until the session's listener answers a SOCKS greeting
     * while the job still runs, or [timeoutMs] passes, or the job
     * ends. Call from the service's worker thread. The listener is
     * the core's own, so a greeting on it is the core's — no
     * parentage check is needed any more.
     */
    fun awaitListening(timeoutMs: Long): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            val current = session
            if (current == null) {
                AppLog.i(TAG, "AetherCore: the session ended while waiting for the listener")
                return false
            }
            if (current.ended) {
                AppLog.i(TAG, "AetherCore: the session job ended while waiting for the listener")
                return false
            }
            if (answersSocks(current.port)) return true
            try {
                Thread.sleep(READY_POLL_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        AppLog.e(TAG, "AetherCore: timed out waiting for the listener")
        return false
    }

    /** A SOCKS5 greeting to [port] on the loopback address: true when it answers. */
    private fun answersSocks(port: Int): Boolean {
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", port), PROBE_TIMEOUT_MS.toInt())
                socket.soTimeout = PROBE_TIMEOUT_MS.toInt()
                socket.getOutputStream().write(byteArrayOf(0x05, 0x01, 0x00))
                socket.getOutputStream().flush()
                val reply = ByteArray(2)
                var read = 0
                while (read < 2) {
                    val n = socket.getInputStream().read(reply, read, 2 - read)
                    if (n < 0) return false
                    read += n
                }
                reply[0] == 0x05.toByte() && reply[1] == 0x00.toByte()
            }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * [arguments] as the core is started with them: the word [AetherArgs.SHIPPED_LIST]
     * after [AetherArgs.PSIPHON_SERVER_ENTRIES] gives way to [entries], the app's unpacked
     * list, or the flag goes when there is no such file. A file of the command's own is
     * left as written. (PattNG AetherCoreManager.withShippedList.)
     */
    internal fun withShippedList(arguments: List<String>, entries: File?): List<String> {
        val at = arguments.indexOf(AetherArgs.PSIPHON_SERVER_ENTRIES)
        if (at < 0 || arguments.getOrNull(at + 1) != AetherArgs.SHIPPED_LIST) return arguments
        return if (entries == null) {
            arguments.filterIndexed { index, _ -> index != at && index != at + 1 }
        } else {
            arguments.toMutableList().also { it[at + 1] = entries.absolutePath }
        }
    }

    /** The Psiphon overlay in [workDir], written when it is missing or says something else; null when it cannot be written. */
    private fun psiphonOverlay(workDir: File): File? = try {
        File(workDir, PSIPHON_OVERLAY_FILE).apply { if (!isFile || readText() != PSIPHON_OVERLAY) writeText(PSIPHON_OVERLAY) }
    } catch (e: IOException) {
        AppLog.w(TAG, "AetherCore: the Psiphon overlay could not be written")
        null
    }

    /**
     * [arguments] ready to hand to the core: the shipped Psiphon list
     * resolved, the identity files named, the Psiphon/Tor sidecars
     * named, and `--h3` where the command names neither transport
     * (HTTP/3 is the default, and naming it keeps the core from
     * asking the user on stdin). A flag the command already names
     * wins: a hand-written command runs as written.
     */
    private fun buildFinalArguments(
        context: Context,
        arguments: List<String>,
        identityDir: File,
        workDir: File,
    ): List<String> {
        var argv = arguments
        // 3.2.11 (PattNG AetherCoreManager.startProcess): the word
        // "shipped-list" after --psiphon-server-entries gives way to the
        // app's unpacked list, or the flag goes when there is no such
        // file. A file of the command's own is left as written.
        if (AetherArgs.PSIPHON_SERVER_ENTRIES in argv) {
            val shippedList = PsiphonServerList.entriesFile(File(context.filesDir, "assets"), workDir) { problem ->
                AppLog.w(TAG, "psiphon_servers.dat is not a usable Psiphon list; the entries kept from before stay: $problem")
            }
            argv = withShippedList(argv, shippedList)
        }
        if ("--config" !in argv) {
            argv = argv + listOf("--config", File(identityDir, AetherIdentityManager.BASE_FILE).absolutePath)
        }
        if ("--masque-config" !in argv) {
            argv = argv + listOf("--masque-config", File(identityDir, AetherIdentityManager.MASQUE_FILE).absolutePath)
        }
        if ("--wg-config" !in argv) {
            argv = argv + listOf("--wg-config", File(identityDir, AetherIdentityManager.WIREGUARD_FILE).absolutePath)
        }
        if ("--psiphon-bin" !in argv) {
            File(context.applicationInfo.nativeLibraryDir, PSIPHON_BINARY_NAME)
                .takeIf { it.canExecute() }?.let { argv = argv + listOf("--psiphon-bin", it.absolutePath) }
        }
        if ("--tor-pt" !in argv) {
            File(context.applicationInfo.nativeLibraryDir, TRANSPORT_BINARY_NAME)
                .takeIf { it.canExecute() }?.let { transport ->
                    torTransports.forEach { name -> argv = argv + listOf("--tor-pt", "$name=${transport.absolutePath}") }
                }
        }
        if ("--psiphon-config" !in argv) {
            psiphonOverlay(workDir)?.let { argv = argv + listOf("--psiphon-config", it.absolutePath) }
        }
        if ("--psiphon-dir" !in argv) {
            argv = argv + listOf("--psiphon-dir", File(workDir, "psiphon").absolutePath)
        }
        if ("--h2" !in argv && "--h3" !in argv) argv = argv + "--h3"
        return argv
    }

    /**
     * The process environment the in-process core reads, set before
     * the start: the Android CA directories for the Psiphon sidecar,
     * and the work dir as HOME / the cache dir as TMPDIR, as the
     * spawned core used to get them. The variables the core's
     * argument parser only sets when a flag names them are reset to
     * empty where [arguments] names no such flag, so a run cannot
     * inherit a stale value from the run before it — a renewal's
     * exit upstream, a carrier left in reverse, a bundled list, a
     * bridge list, an exit-location policy. Empty is the core's own
     * "off" for each of these (vendored tor.rs, psiphon.rs,
     * upstream.rs, exitloc.rs).
     */
    private fun applyEnvironment(context: Context, arguments: List<String>, workDir: File) {
        fun set(name: String, value: String) {
            runCatching { XrayCore.aetherSetEnvironmentVariable(name, value) }
        }
        androidCertificateDirectories.filter { File(it).isDirectory }
            .takeIf { it.isNotEmpty() }?.joinToString(":")?.let { set("SSL_CERT_DIR", it) }
        set("HOME", workDir.absolutePath)
        set("TMPDIR", context.cacheDir.absolutePath)
        // Audit-1029 (C3, app-side defence in depth): the core's
        // argument parser only ever sets/appends its variables, so
        // a run inherits a stale value from the run before it
        // unless the app clears it first. The *append* variables
        // are reset to "" UNCONDITIONALLY, before the core starts,
        // even when the argv names them — append reads the
        // pre-existing value, so a conditional reset is skipped
        // exactly on the runs that accumulate (a deleted bridge
        // tried forever, six --tor-pt entries per run).
        set("AETHER_TOR_BRIDGES", "")
        set("AETHER_TOR_PT", "")
        set("AETHER_TOR_PT_DIR", "")
        // Every other variable buildArguments / buildFinalArguments
        // / AetherKeys.arguments / the fingerprint arguments can
        // set, reset to "" where the argv names no flag for it.
        // Empty is the core's own "off" for each of these (vendored
        // tor.rs, psiphon.rs, upstream.rs, exitloc.rs, and the
        // one-way fingerprint flags, which a fingerprint without
        // them leaves unset). The always-set variables (--bind,
        // --config / --masque-config / --wg-config, --log-level,
        // --h2/--h3, --psiphon-config / --psiphon-dir / --psiphon-bin)
        // are overwritten by parse_args on every run and need no reset.
        val resets = listOf(
            listOf("--tor", "--tor-reverse", "--tor-only") to "AETHER_TOR",
            listOf("--psiphon", "--psiphon-reverse", "--psiphon-only") to "AETHER_PSIPHON",
            listOf("--upstream") to "AETHER_UPSTREAM",
            listOf("--http-proxy") to "AETHER_HTTP_PROXY",
            listOf(AetherArgs.PSIPHON_SERVER_ENTRIES) to "AETHER_PSIPHON_SERVER_ENTRIES",
            listOf("--exit-loc") to "AETHER_EXIT_LOC",
            listOf("--tor-bridge-file") to "AETHER_TOR_BRIDGE_FILE",
            listOf("--tor-relays") to "AETHER_TOR_RELAYS",
            listOf("--tor-relay-ports") to "AETHER_TOR_RELAY_PORTS",
            listOf("--tor-bind") to "AETHER_TOR_BIND",
            listOf("--tor-http") to "AETHER_TOR_HTTP",
            listOf("--tor-dir") to "AETHER_TOR_DIR",
            listOf("--psiphon-bind") to "AETHER_PSIPHON_BIND",
            listOf("--psiphon-http") to "AETHER_PSIPHON_HTTP",
            listOf("--psiphon-mode") to "AETHER_PSIPHON_MODE",
            listOf("--psiphon-cdn-ips") to "AETHER_PSIPHON_CDN_IPS",
            listOf("--psiphon-cdn-sni") to "AETHER_PSIPHON_CDN_SNI",
            listOf("--psiphon-cdn-sets") to "AETHER_PSIPHON_CDN_SETS",
            listOf("--psiphon-region") to "AETHER_PSIPHON_REGION",
            listOf("--protocol", "--masque", "--wg", "--wireguard", "--warp", "--gool", "--wiw", "--gool-peer", "--gool-classic", "--mim", "--masque-in-masque") to "AETHER_PROTOCOL",
            listOf("--scan", "--turbo", "--balanced", "--thorough", "--verified", "--stealth", "--ironclad") to "AETHER_SCAN",
            listOf("--ip", "-4", "-6", "--dual") to "AETHER_IP",
            listOf("--quick-reconnect", "--no-quick-reconnect") to "AETHER_QUICK_RECONNECT",
            listOf("--dns") to "AETHER_DNS",
            listOf("--noize") to "AETHER_NOIZE",
            listOf("--masque-sni") to "AETHER_MASQUE_SNI",
            listOf("--fragment") to "AETHER_MASQUE_H2_FRAGMENT",
            listOf("--fragment-size") to "AETHER_MASQUE_H2_FRAGMENT_SIZE",
            listOf("--fragment-delay") to "AETHER_MASQUE_H2_FRAGMENT_DELAY",
            listOf("--ech") to "AETHER_ECH",
            listOf("--ech-dns") to "AETHER_ECH_DNS",
            listOf("--ech-domain") to "AETHER_ECH_DOMAIN",
            listOf("--peer") to "AETHER_PEER",
            listOf("--wg-peer") to "AETHER_WG_PEER",
            listOf("--gool-peer") to "AETHER_GOOL_INNER",
            listOf("--gool-classic") to "AETHER_GOOL_MODE",
            listOf("--wiw-outer", "--gool-outer", "--outer-peer") to "AETHER_WIW_OUTER_PEER",
            listOf("--wiw-inner", "--gool-inner", "--inner-peer") to "AETHER_WIW_INNER_PEER",
            listOf("--wiw-peers", "--gool-peers", "--wiw-scan", "--gool-scan") to "AETHER_WIW_PEERS",
            listOf("--mim-outer") to "AETHER_MIM_OUTER_PEER",
            listOf("--mim-inner") to "AETHER_MIM_INNER_PEER",
            listOf("--mim-peers", "--mim-scan") to "AETHER_MIM_PEERS",
            listOf("--register") to "AETHER_REGISTER",
            listOf("--api-address") to "AETHER_API_ADDRESS",
            listOf("--api-sni") to "AETHER_API_SNI",
            listOf("--api-host") to "AETHER_API_HOST",
            listOf("--tls-ciphers") to "AETHER_TLS_CIPHERS",
            listOf("--tls13-ciphers") to "AETHER_TLS13_CIPHERS",
            listOf("--tls-groups") to "AETHER_TLS_GROUPS",
            listOf("--tls-key-shares") to "AETHER_TLS_KEY_SHARES",
            listOf("--tls-sigalgs") to "AETHER_TLS_SIGALGS",
            listOf("--tls-cert-compression") to "AETHER_TLS_CERT_COMPRESSION",
            listOf("--tls-alps") to "AETHER_TLS_ALPS",
            listOf("--tls-trust-anchors") to "AETHER_TLS_TRUST_ANCHORS",
            listOf("--tls-server-padding") to "AETHER_TLS_SERVER_PADDING",
            listOf("--disable-grease") to "AETHER_DISABLE_GREASE",
            listOf("--enable-grease-sigalgs") to "AETHER_ENABLE_GREASE_SIGALGS",
            listOf("--enable-ech-grease") to "AETHER_ENABLE_ECH_GREASE",
            listOf("--disable-ocsp-stapling") to "AETHER_DISABLE_OCSP_STAPLING",
            listOf("--disable-sct") to "AETHER_DISABLE_SCT",
            listOf("--disable-session-ticket") to "AETHER_DISABLE_SESSION_TICKET",
            listOf("--disable-extension-permutation") to "AETHER_DISABLE_EXTENSION_PERMUTATION",
        )
        for ((flags, name) in resets) {
            if (flags.none { it in arguments }) set(name, "")
        }
    }

    /** The core's log level: the app's core log level, mapped onto the levels the core accepts. */
    private fun coreLogLevel(): String = AetherArgs.DEFAULT_LOG_LEVEL

    private fun withLogLevel(arguments: List<String>, logLevel: String): List<String> =
        if (showsInfo(arguments)) arguments else AetherArgs.withoutOption(arguments, "--log-level") + listOf("--log-level", logLevel)

    /** True when [arguments] already ask the core for info lines or quieter ones. */
    private fun showsInfo(arguments: List<String>): Boolean =
        "--verbose" in arguments || (AetherArgs.valueAfter(arguments, "--log-level") ?: AetherArgs.DEFAULT_LOG_LEVEL) in setOf("info", "debug", "trace")

    /**
     * Polls [target]'s job until it ends. A job that ends on its own
     * is released and its [Session.onExit] runs; a job our own stop
     * ended is already released, so nothing runs. The done result
     * carries the reason: an error ends the session with the ECH-key
     * stop, a Tor/Psiphon-inside-tunnel end, or the core's own error
     * words, in that order.
     */
    private fun pollSession(target: Session) {
        try {
            while (true) {
                if (session !== target) return
                val reply = runCatching { XrayCore.aetherJobPoll(target.jobId) }.getOrNull()
                if (reply == null) {
                    if (session !== target) return
                    AppLog.e(TAG, "AetherCore: the session job poll failed")
                    target.stoppedError = "the aether job poll failed"
                    break
                }
                val poll = parsePoll(reply)
                when (poll?.optString("state")) {
                    "running" -> {
                        try {
                            Thread.sleep(READY_POLL_MS)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            return
                        }
                    }
                    "done" -> {
                        val result = poll.optJSONObject("result")
                        if (result == null) {
                            target.stoppedError = "the aether job finished without a result"
                            break
                        }
                        if (!result.optBoolean("ok", false)) {
                            classifyError(target, result.optString("error", ""))
                            break
                        }
                        // A clean end on its own ("closed") reports
                        // through onExit; a "stopped" one is our own
                        // cancel, whose session is already gone.
                        if (result.optString("state") == "stopped") return
                        break
                    }
                    else -> {
                        target.stoppedError = "the aether job poll gave an unknown state"
                        break
                    }
                }
            }
        } finally {
            target.ended = true
            target.exited.countDown()
        }
        if (session === target && release(target)) target.onExit()
    }

    /** The poll reply as JSON, or null when it is not one. */
    private fun parsePoll(text: String): JSONObject? = runCatching { JSONObject(text) }.getOrNull()

    /** Sorts [error], the job's done-result error, into the session's stop reason. */
    private fun classifyError(target: Session, error: String) {
        if (error.isEmpty()) {
            target.stoppedError = "the aether core ended without a message"
            return
        }
        if (NO_ECH_KEY_TEXT in error) {
            target.noEchKey = true
            return
        }
        chainEndFrom(error, target.arguments)?.let { target.chainEnd = it; return }
        target.stoppedError = error
    }

    /**
     * The core's words that Tor or Psiphon inside the tunnel had
     * ended, when [error] says so and the session dials that
     * carrier's listener; null otherwise. The session's own listener
     * ending for any other reason is the core's own error, not a
     * chain end.
     */
    private fun chainEndFrom(error: String, arguments: List<String>): String? {
        val carrier = when (AetherArgs.listenerFlagOf(arguments)) {
            AetherArgs.TOR_BIND -> "tor"
            AetherArgs.PSIPHON_BIND -> "psiphon"
            else -> return null
        }
        val marker = "[-] $carrier: "
        val at = error.indexOf(marker)
        if (at >= 0) {
            return "$carrier: " + error.substring(at + marker.length).replaceFirst(errorLabel, "")
        }
        val prefix = "$carrier: "
        if (error.startsWith(prefix)) {
            return "$carrier: " + error.removePrefix(prefix).replaceFirst(errorLabel, "")
        }
        return null
    }

    @Synchronized
    private fun release(target: Session): Boolean {
        if (session !== target) return false
        // Set before the session goes and the exit is reported, which reads them.
        stoppedForEchKey = target.noEchKey
        stoppedChainEnd = target.chainEnd
        stoppedError = target.stoppedError
        session = null
        return true
    }

    /** Ends [target]'s job and frees its slot; waits (bounded) for the poll loop to see it go. */
    private fun endSession(target: Session) {
        runCatching { XrayCore.aetherJobCancel(target.jobId) }
        runCatching { XrayCore.aetherJobFree(target.jobId) }
        if (!target.exited.await(STOP_WAIT_MS, TimeUnit.MILLISECONDS)) {
            AppLog.w(TAG, "AetherCore: the core's poll loop did not end after cancel; the job slot is freed anyway")
        }
    }

    /**
     * One run of the core that ends by itself: it starts the job on
     * [arguments] with its identity files in [identityDir], polls it
     * until it finishes or [timeoutMs] passes, and ends it on every
     * path out. Returns true when the job finished cleanly — the
     * caller still verifies the identity files themselves. The job
     * prints no log lines any more, so [onOutput] gets only the
     * outcome: `identities ready` on success, the core's error on
     * failure. Blocking: call it off the main thread. A renewal
     * while a session runs is refused: the core keeps its settings
     * in process-global variables, so a second run beside a live
     * session would fight over them.
     *
     * 3.2.17 (#60): this is a SUSPEND function. The wait is a
     * cancellable poll; cancelling the renewal job ends the core at
     * once instead of waiting out the timeout.
     */
    internal suspend fun runOneShot(
        context: Context,
        arguments: List<String>,
        identityDir: File,
        timeoutMs: Long,
        onOutput: (String) -> Unit,
    ): Boolean {
        synchronized(this) {
            if (session != null || oneShotActive) {
                AppLog.w(TAG, "AetherCore: a session is running; the one-shot run is refused")
                return false
            }
            oneShotActive = true
        }
        try {
            val appContext = context.applicationContext
            val workDir = workDir(appContext).apply { mkdirs() }
            val finalArgs = buildFinalArguments(appContext, arguments, identityDir, workDir)
            applyEnvironment(appContext, finalArgs, workDir)
            AppLog.i(TAG, "AetherCore: one-shot: ${AetherCore.COMMAND_NAME} ${finalArgs.joinToString(" ")}")
            val jobId = try {
                XrayCore.aetherCoreStart(JSONArray(finalArgs).toString())
            } catch (e: Exception) {
                AppLog.e(TAG, "AetherCore: failed to start the one-shot core", e)
                return false
            }
            val deadline = System.currentTimeMillis() + timeoutMs
            val startedAt = System.currentTimeMillis()
            var lastHeartbeatSec = 0L
            var ok = false
            try {
                while (System.currentTimeMillis() < deadline) {
                    currentCoroutineContext().ensureActive()
                    // Audit-1029 (M21): the job prints no log lines
                    // while it registers, so the keys page stayed
                    // quiet for up to 4 minutes and read as hung —
                    // a heartbeat every ~15 s says it is still
                    // working, with the elapsed time.
                    val elapsedSec = (System.currentTimeMillis() - startedAt) / 1000
                    if (elapsedSec >= 15 && elapsedSec - lastHeartbeatSec >= 15) {
                        lastHeartbeatSec = elapsedSec
                        onOutput("هنوز در حال ثبت‌نام است… $elapsedSec ثانیه گذشت")
                    }
                    val reply = runCatching { XrayCore.aetherJobPoll(jobId) }.getOrNull()
                    val poll = reply?.let(::parsePoll)
                    if (poll?.optString("state") == "done") {
                        val result = poll.optJSONObject("result")
                        if (result != null && result.optBoolean("ok", false)) {
                            onOutput("identities ready")
                            ok = true
                        } else {
                            val error = result?.optString("error").orEmpty()
                            AppLog.e(TAG, "AetherCore: the one-shot core ended: $error")
                            onOutput(error.ifEmpty { "registration failed" })
                        }
                        break
                    }
                    delay(250)
                }
            } finally {
                runCatching { XrayCore.aetherJobCancel(jobId) }
                runCatching { XrayCore.aetherJobFree(jobId) }
            }
            return ok
        } finally {
            synchronized(this) { oneShotActive = false }
        }
    }

    /**
     * A session job: the listener the app dials, the command it runs
     * with, and the job id the core polls. [ended] is set once the
     * poll loop has seen the job go, and [exited] opens when the loop
     * itself is done.
     */
    private class Session(
        val port: Int,
        val arguments: List<String>,
        val onExit: () -> Unit,
        val jobId: Long,
    ) {
        @Volatile
        var ended: Boolean = false

        /** Whether the core said it stopped for want of an ECH key. */
        @Volatile
        var noEchKey: Boolean = false

        /** The core's words that Tor or Psiphon inside the tunnel had ended, for which the app ended it. */
        @Volatile
        var chainEnd: String? = null

        /** The core's own error, when it ended on its own for no more specific reason. */
        @Volatile
        var stoppedError: String? = null

        val exited = CountDownLatch(1)
    }
}
