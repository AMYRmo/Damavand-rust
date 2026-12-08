package com.amyrmo.damavand.lite.aether

import android.content.Context
import com.amyrmo.damavand.lite.AppLog
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Runs the Aether core as a standalone child process, ported from PattNG's
 * AetherCoreManager session path (3.2.10): [start] spawns the binary with
 * the environment PattNG gives it, [watch] streams its output to the log
 * and watches for the ready word / the ECH-key stop / a carrier ending,
 * [awaitListening] waits for the listener the app dials to answer a SOCKS
 * greeting, and [stop] ends the process and whatever it started.
 *
 * Lite adaptations:
 * - One session at a time (a singleton, like the service's single core);
 *   no scans or standalone test cores — those are PattNG's test/scan
 *   features, not the session path. Key renewals DO run here now
 *   (3.2.11): [runOneShot] is the one-shot run a renewal uses.
 * - No AetherIdentityManager: the WARP identity files live at
 *   <filesDir>/aether/{aether,masque,wg}.toml, as Damavand's engine did;
 *   the core creates and reads them itself.
 * - 3.2.11 (PattNG full parity): the Psiphon server list IS shipped
 *   now (psiphon_servers.dat in assets, unpacked by PsiphonServerList
 *   into the work dir), and libpsiphon-tunnel-core.so + liblyrebird.so
 *   are packaged again — so Psiphon modes and Tor bridges work.
 * - The readiness probe is a plain SOCKS5 greeting (PattNG's SocksAnswers
 *   does the same over one connection per port at a time).
 */
object AetherEngine {

    private const val TAG = "AetherEngine"

    const val BINARY_NAME = "libaether.so"
    const val PSIPHON_BINARY_NAME = "libpsiphon-tunnel-core.so"
    const val TRANSPORT_BINARY_NAME = "liblyrebird.so"

    const val OWNER_ENV = "PATTNG_AETHER_OWNER"
    const val SESSION_ENV = "PATTNG_AETHER_SESSION"
    const val EXIT_ENV = "PATTNG_AETHER_EXIT"
    const val PSIPHON_BIN_ENV = "AETHER_PSIPHON_BIN"
    const val TOR_PT_ENV = "AETHER_TOR_PT"
    const val CERT_DIR_ENV = "SSL_CERT_DIR"
    const val PSIPHON_CONFIG_ENV = "AETHER_PSIPHON_CONFIG"
    const val PSIPHON_DIR_ENV = "AETHER_PSIPHON_DIR"

    /** The transports lyrebird speaks, as the core names them. */
    private val torTransports = listOf("obfs4", "snowflake", "webtunnel", "meek_lite", "obfs3", "scramblesuit")

    private val androidCertificateDirectories = listOf(
        "/apex/com.android.conscrypt/cacerts",
        "/system/etc/security/cacerts",
    )

    /** The Psiphon overlay: resolvers of its own, since Android has no resolver config a Linux-built program could read. */
    private const val PSIPHON_OVERLAY_FILE = "psiphon-overlay.json"
    private const val PSIPHON_OVERLAY = """{"DNSResolverAlternateServers": ["1.1.1.1", "1.0.0.1", "8.8.8.8", "8.8.4.4"]}"""

    private const val READY_POLL_MS = 500L
    private const val EXIT_WAIT_MS = 2_000L
    private const val PROBE_TIMEOUT_MS = 500L

    private val psiphonReady = Regex("""psiphon is ready""")
    private val noEchKey = Regex("""ECH is on but there is no ECH key to offer""")
    private val errorLabel = Regex("""^(?:io|quic|h3|tls|ech|masque|capsule|api|other|identity refused): """)

    /** The levels at which the core writes its info lines, the ready word among them. */
    private val infoLevels = setOf("info", "debug", "trace")

    private val lifecycle = Executors.newSingleThreadExecutor { task ->
        Thread(task, "aether-core").apply { isDaemon = true }
    }

    /** One session at a time. */
    @Volatile
    private var session: Session? = null

    /** Whether the session core that ended on its own last stopped for want of an ECH key. */
    @Volatile
    private var stoppedForEchKey = false

    /** The core's words that Tor or Psiphon inside the tunnel had ended, when that is why the session ended. */
    @Volatile
    private var stoppedChainEnd: String? = null

    val isRunning: Boolean get() = session != null

    /** What to tell the user of the session core that ended on its own last. */
    fun stoppedMessage(): String? = stoppedChainEnd ?: if (stoppedForEchKey) {
        "ECH is on but there is no ECH key to offer"
    } else {
        null
    }

    fun binary(context: Context): File = File(context.applicationInfo.nativeLibraryDir, BINARY_NAME)

    fun isSupported(context: Context): Boolean = binary(context).canExecute()

    /** Whether this build ships the Psiphon client; without it a profile with Psiphon cannot connect. */
    fun isPsiphonSupported(context: Context): Boolean =
        File(context.applicationInfo.nativeLibraryDir, PSIPHON_BINARY_NAME).canExecute()

    /** Whether this build ships the pluggable transport; without it Tor has no bridges where it is blocked. */
    fun isTorTransportsSupported(context: Context): Boolean =
        File(context.applicationInfo.nativeLibraryDir, TRANSPORT_BINARY_NAME).canExecute()

    /** The work dir: the core's identity files and the Psiphon state live here. */
    fun workDir(context: Context): File = File(context.filesDir, "aether")

    /**
     * Starts [core]'s process. Any running session is stopped first —
     * on the core's executor, and waited for — so a start that follows
     * comes up only once the old core is gone (3.2.23: the old code
     * only QUEUED the stop behind open(new), so with two overlapping
     * starts the queued end ran after open(old) had already started
     * the old core and SIGTERMed it microseconds after it started —
     * exit 143, zero output). [onExit] runs when the process ends on
     * its own (not when [stop] ends it — the caller already knows
     * then).
     */
    @Synchronized
    fun start(context: Context, core: AetherCore, onExit: () -> Unit) {
        startLocked(context, core, onExit)
    }

    /**
     * [start], but only when no session is running: the check and the
     * start happen atomically under this object's lock, so no real
     * connect can slip in between them. The delay tester uses this —
     * a plain isRunning check followed by start() was a TOCTOU: a
     * connect landing in the window lost its fresh tunnel to the
     * test's start(), which ends any running session first. Returns
     * false (and starts nothing) when a session is already up.
     */
    @Synchronized
    fun startIfIdle(context: Context, core: AetherCore, onExit: () -> Unit): Boolean {
        if (session != null) return false
        startLocked(context, core, onExit)
        return true
    }

    private fun startLocked(context: Context, core: AetherCore, onExit: () -> Unit) {
        // 3.2.23: end the old core on the lifecycle executor and WAIT
        // for it, before the new session is assigned. The executor is
        // single-threaded, so the end task runs after any already
        // queued open(old) — which returns early now that the session
        // moved — and before open(next) below: the old core is always
        // gone before the new one starts, and a new connect never
        // kills the previous core microseconds after its own start.
        // start() runs on the service worker, open()/end() on the
        // executor, so the wait cannot deadlock; end() waits on the
        // process itself, never on the watch thread.
        val old = session
        session = null
        if (old != null) {
            val done = lifecycle.submit { old.process?.let { end(it, old.context) } }
            try {
                // 1.0.21 (audit): the unbounded done.get() stalled the
                // service worker thread during a connect/reconnect
                // when end()'s /proc scans ran long on a busy device.
                // 15 s, like stop()/stopToken(); end() itself is
                // bounded (2 s + 2 s waits plus the scans), so a
                // timeout here means the old core is genuinely stuck
                // and the new session starts anyway.
                done.get(15, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (_: Exception) {
            }
        }
        val appContext = context.applicationContext
        var logLevel = coreLogLevel()
        // The ready word is an info line; a quieter setting must not leave a Psiphon session waiting for it.
        if (readyNeedsWord(core.arguments) && logLevel !in infoLevels) logLevel = AetherArgs.DEFAULT_LOG_LEVEL
        val arguments = withLogLevel(core.arguments, logLevel)
        val next = Session(
            core.port,
            arguments,
            needsWord = readyNeedsWord(arguments) && showsInfo(arguments),
            context = appContext,
            onExit = onExit,
        )
        session = next
        stoppedForEchKey = false
        stoppedChainEnd = null
        lifecycle.execute { open(next, appContext, arguments, core.exit.key) }
    }

    /** True when the listener the app dials is Psiphon's, inside the tunnel or alone: it answers the greeting before it carries anything, so readiness needs the core's word as well. */
    private fun readyNeedsWord(arguments: List<String>): Boolean = when (AetherArgs.aloneOf(arguments)) {
        "PSIPHON" -> true
        "TOR" -> false
        else -> AetherArgs.psiphonModeOf(arguments) == AetherPsiphon.CHAIN
    }

    /** True when [line] is the core's word that the listener the app dials carries traffic now. */
    private fun isReadyWord(line: String): Boolean = psiphonReady.containsMatchIn(line)

    /** True when [line] is the core's word that it stopped for want of an ECH key. */
    private fun isNoEchKeyWord(line: String): Boolean = noEchKey.containsMatchIn(line)

    /**
     * PattNG: the core's words, as "tor: ..." or "psiphon: ...", when [line] says that Tor or Psiphon inside the
     * tunnel, whose listener a session started with [arguments] is dialled on, has ended or could not start; null
     * for any other line, and for a session dialled on the core's own listener.
     */
    private fun chainEndWords(line: String, arguments: List<String>): String? {
        val header = logHeader(line.trim()) ?: return null
        if (header[1] != "ERROR" || header[2] != "aether") return null
        val carrier = when (AetherArgs.listenerFlagOf(arguments)) {
            AetherArgs.TOR_BIND -> "tor"
            AetherArgs.PSIPHON_BIND -> "psiphon"
            else -> return null
        }
        val message = outputMessage(line)
        val prefix = "[-] $carrier: "
        if (!message.startsWith(prefix)) return null
        return "$carrier: " + message.removePrefix(prefix).replaceFirst(errorLabel, "")
    }

    /** The log header of [line]: its time, level and target, as the core writes them. */
    private fun logHeader(line: String): List<String>? {
        // The core's lines start with "2026-11-16T11:00:00.000Z  INFO aether: ..." — split on whitespace.
        val parts = line.split(' ').filter { it.isNotEmpty() }
        if (parts.size < 3) return null
        val level = parts[1]
        if (level !in setOf("ERROR", "WARN", "INFO", "DEBUG", "TRACE")) return null
        return listOf(parts[0], level, parts[2].removeSuffix(":"))
    }

    /** The message of [line], after its header. */
    private fun outputMessage(line: String): String {
        val parts = line.split(' ').filter { it.isNotEmpty() }
        return if (parts.size > 3) parts.drop(3).joinToString(" ") else line
    }

    /** True when a core started with [arguments] writes its info lines, at the level named or at the default. */
    private fun showsInfo(arguments: List<String>): Boolean =
        "--verbose" in arguments || (AetherArgs.valueAfter(arguments, "--log-level") ?: AetherArgs.DEFAULT_LOG_LEVEL) in infoLevels

    /** The core's log level: the app's core log level, mapped onto the levels the core accepts. */
    private fun coreLogLevel(): String = AetherArgs.DEFAULT_LOG_LEVEL

    private fun withLogLevel(arguments: List<String>, logLevel: String): List<String> =
        if (showsInfo(arguments)) arguments else AetherArgs.withoutOption(arguments, "--log-level") + listOf("--log-level", logLevel)

    /**
     * Stops the session core and whatever it started. The work runs on the core's executor, so a
     * start that follows queues behind it and comes up only once the old core and its helpers are
     * gone, with their listeners and Psiphon's datastore lock.
     *
     * 1.0.7 (A-5): stop() used to only QUEUE the end and return — the
     * service then closed the tunnel and started the next session
     * while the old core was still dying. It now waits (bounded) for
     * the end to finish. Safe: no caller runs on the lifecycle
     * executor itself (service main/worker threads + the tester).
     */
    @Synchronized
    fun stop() {
        val current = session ?: return
        session = null
        val done = lifecycle.submit { current.process?.let { end(it, current.context) } }
        try {
            done.get(15, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (_: Exception) {
        }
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
        val done = lifecycle.submit { current.process?.let { end(it, current.context) } }
        try {
            done.get(15, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (_: Exception) {
        }
    }

    /**
     * Waits until the session's listener answers a SOCKS greeting (and the
     * core has said its ready word, where one is needed), or [timeoutMs]
     * passes, or the core exits. Call from the service's worker thread.
     */
    fun awaitListening(timeoutMs: Long): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            val current = session
            if (current == null) {
                AppLog.i(TAG, "AetherCore: the session ended while waiting for the listener")
                return false
            }
            if (current.wordSeen && answersSocks(current.port) && listenerIsOurs(current)) return true
            // 3.2.24: the process is assigned by open() on the
            // lifecycle executor, which runs AFTER start() returns —
            // a null process here means "not started yet", not "dead".
            // The old check (`process?.isAlive != true`) treated null
            // as dead, so the first poll — milliseconds after start(),
            // long before open() finished its /proc scan and fork —
            // returned false at once; startAether then stop()ed the
            // core microseconds after open() had started it (exit 143,
            // same second, every start, since 3.2.10). Only give up
            // once a process exists AND has exited.
            val proc = current.process
            if (proc != null && !proc.isAlive && session === current) {
                val code = runCatching { proc.exitValue() }.getOrNull()
                AppLog.e(TAG, "AetherCore: the core exited before listening (code $code)")
                return false
            }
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
     * 1.0.7 (A-2): a bare SOCKS greeting proves nothing — ANY SOCKS
     * on this port answers it (a stale core, another app's SOCKS).
     * True when the process listening on the session's port is our
     * session's core, or when the owner cannot be determined at all
     * (fail-open: the greeting still counts, as before). False only
     * when the listener is positively a DIFFERENT process. The
     * verdict is cached per session: a foreign listener stays
     * foreign, and our core stays ours.
     */
    private fun listenerIsOurs(session: Session): Boolean {
        session.listenerVerdict?.let { return it }
        // 1.0.20 (audit): an INCONCLUSIVE verdict used to be cached
        // as "ours" — a stale/foreign SOCKS listener answering the
        // first poll was then trusted for the whole session. Only a
        // definitive verdict is cached; inconclusive answers stay
        // uncached so the next poll re-checks once the process exists.
        val proc = session.process ?: return true
        val owner = listenerPid(session.port) ?: return true
        val verdict = runCatching {
            // The core is our direct child, so the listener's parent
            // must be this app. (Process.pid() is unusable from Kotlin
            // 2.0.20 — reproduced locally with the exact compiler,
            // against android.jar 36 and plain JDK 21; javac resolves
            // it fine. The ppid check is the workaround, and it is
            // arguably stronger: it proves parentage, not just a number.)
            parentPid(owner) == android.os.Process.myPid()
        }.getOrDefault(true)
        session.listenerVerdict = verdict
        return verdict
    }

    /** The parent pid of [pid], from /proc/[pid]/stat field 4; null when unreadable. */
    private fun parentPid(pid: Int): Int? {
        val stat = runCatching { java.io.File("/proc/$pid/stat").readText() }.getOrNull()
            ?: return null
        // Field 2 (comm) is parenthesised and may contain spaces —
        // cut after its closing paren, then field 3 is state and
        // field 4 is ppid.
        val fields = stat.substringAfterLast(')').trim().split(' ')
        return fields.getOrNull(1)?.toIntOrNull()
    }

    /** The pid listening on [port] (TCP/TCP6, LISTEN state), via /proc; null when none can be found. */
    private fun listenerPid(port: Int): Int? {
        val inodes = HashSet<Long>()
        for (file in listOf(File("/proc/net/tcp"), File("/proc/net/tcp6"))) {
            val lines = runCatching { file.readLines() }.getOrNull() ?: continue
            for (line in lines.drop(1)) {
                val fields = line.trim().split(Regex("\\s+"))
                if (fields.size < 10) continue
                if (fields[3] != "0A") continue
                val portHex = fields[1].substringAfter(':', "")
                if (portHex.toIntOrNull(16) != port) continue
                fields[9].toLongOrNull()?.let { inodes += it }
            }
        }
        if (inodes.isEmpty()) return null
        val entries = File("/proc").listFiles() ?: return null
        for (entry in entries) {
            val pid = entry.name.toIntOrNull() ?: continue
            if (pid == android.os.Process.myPid()) continue
            val fds = runCatching { File(entry, "fd").listFiles() }.getOrNull() ?: continue
            for (fd in fds) {
                val target = runCatching { java.nio.file.Files.readSymbolicLink(fd.toPath()).toString() }.getOrNull() ?: continue
                if (target.startsWith("socket:[")) {
                    val inode = target.removePrefix("socket:[").removeSuffix("]").toLongOrNull()
                    if (inode != null && inode in inodes) return pid
                }
            }
        }
        return null
    }

    private fun open(target: Session, context: Context, arguments: List<String>, exitKey: String) {
        if (session !== target) return
        // 3.2.21: the exact command the session runs with, so a core
        // that dies before printing anything can still be diagnosed
        // from the log. No secrets ride in the arguments (identities
        // reach the core through its environment, not its flags).
        AppLog.i(TAG, "AetherCore: starting: ${AetherCore.COMMAND_NAME} ${arguments.joinToString(" ")}")
        // 1.0.20 (audit): finish any interrupted key renewal before
        // the core reads its identity files — a core spawned between
        // settle()'s per-file moves read a mixed old/new identity
        // set for a two-hop tunnel. settle() is a no-op when nothing
        // waits, and serialised with every other settle.
        runCatching { AetherIdentityManager.settle(context) }
        reapStale(context, AetherArgs.listenerAddressOf(arguments))
        val process = try {
            startProcess(context, arguments, exitKey = exitKey)
        } catch (e: IOException) {
            AppLog.e(TAG, "AetherCore: failed to launch the core", e)
            if (release(target)) target.onExit()
            return
        }
        target.process = process
        thread(name = "aether-core-output", isDaemon = true) { watch(target, process) }
    }

    private fun startProcess(
        context: Context,
        arguments: List<String>,
        exitKey: String?,
        identityDir: File? = null,
        session: Boolean = true,
    ): Process {
        val workDir = workDir(context).apply { mkdirs() }
        // A one-shot run (a key renewal) writes its identity files into
        // its own folder, not the folder in use; a session writes them
        // into the work dir.
        val identityDir = (identityDir ?: workDir).apply { mkdirs() }
        // 3.2.11 (PattNG AetherCoreManager.startProcess): the word
        // "shipped-list" after --psiphon-server-entries gives way to the
        // app's unpacked list, or the flag goes when there is no such
        // file. A file of the command's own is left as written.
        val shippedList = if (AetherArgs.PSIPHON_SERVER_ENTRIES in arguments) {
            PsiphonServerList.entriesFile(File(context.filesDir, "assets"), workDir) { problem ->
                AppLog.w(TAG, "psiphon_servers.dat is not a usable Psiphon list; the entries kept from before stay: $problem")
            }
        } else {
            null
        }
        val builder = ProcessBuilder(listOf(binary(context).absolutePath) + withShippedList(arguments, shippedList))
            .directory(workDir)
            .redirectErrorStream(true)
        builder.environment().apply {
            // 1.0.21 (audit): one-shot cores (key renewal) used to get
            // no OWNER_ENV, so reapStale/reapOrphans could never tell
            // a leaked one from a live one — a renewal core that
            // survived destroyForcibly() (or whose app died
            // mid-renewal) kept holding the listen port across app
            // restarts. The owner is set for every core now; only
            // SESSION_ENV stays session-only, so the bind-address
            // match in reapStale still never fires on a live one-shot.
            put(OWNER_ENV, android.os.Process.myPid().toString())
            if (session) {
                put(SESSION_ENV, "1")
            }
            exitKey?.let { put(EXIT_ENV, it) }
            File(context.applicationInfo.nativeLibraryDir, PSIPHON_BINARY_NAME)
                .takeIf { it.canExecute() }?.let { put(PSIPHON_BIN_ENV, it.absolutePath) }
            File(context.applicationInfo.nativeLibraryDir, TRANSPORT_BINARY_NAME)
                .takeIf { it.canExecute() }?.let { transport ->
                    put(TOR_PT_ENV, torTransports.joinToString(";") { "$it=${transport.absolutePath}" })
                }
            androidCertificateDirectories.filter { File(it).isDirectory }
                .takeIf { it.isNotEmpty() }?.joinToString(":")?.let { put(CERT_DIR_ENV, it) }
            psiphonOverlay(workDir)?.let { put(PSIPHON_CONFIG_ENV, it.absolutePath) }
            put(PSIPHON_DIR_ENV, File(workDir, "psiphon").absolutePath)
            put("HOME", workDir.absolutePath)
            put("TMPDIR", context.cacheDir.absolutePath)
            put("AETHER_CONFIG", File(identityDir, "aether.toml").absolutePath)
            put("AETHER_MASQUE_CONFIG", File(identityDir, "masque.toml").absolutePath)
            put("AETHER_WG_CONFIG", File(identityDir, "wg.toml").absolutePath)
        }
        return builder.start()
    }

    /**
     * Runs the core once on [arguments] and ends it: the one-shot runs PattNG uses for scans, tests and key
     * registrations (3.2.11: the WARP keys renewal). Unlike the session path it is not owned by this process
     * and writes its identity files into [identityDir]. Returns the line [match] picks, or null when the core
     * ends or [timeoutMs] passes first; [onOutput] sees every line. The process is ended on every path out.
     * Blocking: call it off the main thread.
     */
    /**
     * One run of the core that ends by itself: it starts the process,
     * watches its output for the line [match] picks, and ends the
     * process once it appears or [timeoutMs] passes. Returns the
     * matched line, or null on timeout/failure.
     *
     * 3.2.17 (#60): this is a SUSPEND function. The old plain version
     * blocked its caller on `done.await()` for up to 4 minutes (10
     * through Tor/Psiphon), and the renewal ran it on the MAIN thread,
     * so getting WARP keys froze the UI and Android raised an ANR.
     * The wait is now a cancellable poll (PattNG waits on a flow with
     * `withTimeoutOrNull`); cancelling the renewal job destroys the
     * core at once instead of waiting out the timeout.
     */
    internal suspend fun runOneShot(
        context: Context,
        arguments: List<String>,
        identityDir: File,
        exitKey: String?,
        timeoutMs: Long,
        onOutput: (String) -> Unit,
        match: (String) -> String?,
    ): String? {
        val process = try {
            startProcess(context, arguments, exitKey, identityDir = identityDir, session = false)
        } catch (e: IOException) {
            AppLog.e(TAG, "AetherCore: failed to launch the one-shot core", e)
            return null
        }
        val result = AtomicReference<String?>(null)
        val done = CountDownLatch(1)
        thread(name = "aether-one-shot-output", isDaemon = true) {
            try {
                process.inputStream.bufferedReader().forEachLine { line ->
                    val text = line.trim()
                    if (text.isNotEmpty()) {
                        AppLog.i(TAG, "[aether] $text")
                        onOutput(text)
                    }
                    match(text)?.let { if (result.compareAndSet(null, it)) done.countDown() }
                }
            } catch (_: IOException) {
                // The process ended under the reader; the latch below settles it.
            } finally {
                done.countDown()
            }
        }
        // Cancellable wait: poll the latch in short slices so a
        // cancelled renewal ends the core now, and never wait past
        // the timeout.
        val deadline = System.currentTimeMillis() + timeoutMs
        var matched = false
        try {
            while (System.currentTimeMillis() < deadline) {
                if (done.await(200, TimeUnit.MILLISECONDS)) {
                    matched = true
                    break
                }
                currentCoroutineContext().ensureActive()
            }
        } finally {
            try {
                process.destroy()
            } catch (_: Exception) {
            }
        }
        try {
            if (!process.waitFor(2, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                // 1.0.21 (audit): the old code never checked this
                // second waitFor and said nothing — a renewal core
                // that survived SIGKILL leaked with no log line,
                // making the held-port failure it caused hard to
                // diagnose. Say so loudly, like end() does; the
                // next start's reapStale (owner-dead match) is the
                // rescue for the held port.
                if (!process.waitFor(2, TimeUnit.SECONDS)) {
                    AppLog.e(TAG, "AetherCore: one-shot core survived SIGKILL; its port may stay held until the next start")
                }
            }
        } catch (_: Exception) {
        }
        // 1.0.20 (audit): the one-shot core's Psiphon/Tor children
        // and its streams used to leak on timeout/cancel/match — the
        // finally only destroyed the core itself. Reap this core's
        // children and close all three streams.
        runCatching { processPid(process)?.let { reapChildren(context, it) } }
        runCatching { process.inputStream.close() }
        runCatching { process.outputStream.close() }
        runCatching { process.errorStream.close() }
        return if (matched) result.get() else null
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

    private fun watch(target: Session, process: Process) {
        try {
            process.inputStream.bufferedReader().forEachLine { line ->
                val text = line.trim()
                if (text.isNotEmpty()) AppLog.i(TAG, "[aether] $text")
                // 3.2.25 (PattNG AetherCoreManager.relay): Psiphon's
                // report of the countries it can leave from is kept
                // for the editor's Exit country list.
                PsiphonServerList.regionsOf(text)?.let { PsiphonServerList.remember(target.context, it) }
                if (!target.wordSeen && isReadyWord(line)) target.wordSeen = true
                if (isNoEchKeyWord(line)) target.noEchKey = true
                // A core the app stopped, or one a new start replaced, is no longer the session's to end.
                if (target.chainEnd == null && session === target) {
                    chainEndWords(line, target.arguments)?.let { words ->
                        target.chainEnd = words
                        // The core ends on this line itself; ending it here as well does not wait for that, and its
                        // exit stops the session as an exit on its own does.
                        AppLog.w(TAG, "AetherCore: ending the session core, Tor or Psiphon inside the tunnel has ended")
                        process.destroy()
                    }
                }
            }
        } catch (e: IOException) {
            AppLog.i(TAG, "AetherCore: output closed: ${e.message}")
        }
        val exitCode = process.waitFor()
        // 3.2.22: the exit code is logged BEFORE release(), so it is
        // never swallowed when a new start replaced this session: the
        // code is what tells a death on its own (1/2 a startup error,
        // 101 a Rust panic, 134/139 abort/segfault) from a stop by the
        // app (143 SIGTERM, 137 SIGKILL).
        if (target.chainEnd != null) {
            AppLog.e(TAG, "AetherCore: the core was ended with code $exitCode, Tor or Psiphon inside the tunnel had ended")
        } else {
            AppLog.e(TAG, "AetherCore: the core exited on its own with code $exitCode")
        }
        if (!release(target)) return
        // 1.0.20 (audit): the chain end used to leak the Psiphon/Tor
        // children — reapChildren() only ran from end(), and a later
        // stop() is a no-op once watch() released the session, so the
        // children kept their ports and drained battery. Scoped to
        // this core's descendants, so a new session's children (a
        // fresh start may already be up) are never touched.
        runCatching { processPid(process)?.let { reapChildren(target.context, it) } }
        reapOrphans(target.context)
        target.onExit()
    }

    @Synchronized
    private fun release(target: Session): Boolean {
        if (session !== target) return false
        // Set before the session goes and the exit is reported, which reads them: the warm-up wait reports the exit
        // too, as soon as it sees no session. The core has written its last line by now.
        stoppedForEchKey = target.noEchKey
        stoppedChainEnd = target.chainEnd
        session = null
        return true
    }

    /** Ends [process] and whatever it started: SIGTERM, then force after [EXIT_WAIT_MS]. Returns whether it actually died. */
    private fun end(process: Process, context: Context): Boolean {
        // 3.2.22: say when the app itself ends a core that is still
        // alive, so the log tells an app stop from a death on its own.
        if (process.isAlive) AppLog.i(TAG, "AetherCore: stopping the live session core")
        try {
            process.destroy()
            if (!process.waitFor(EXIT_WAIT_MS, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly()
                // 1.0.7 (A-4): the old code ignored this waitFor's
                // result and returned as if the core were dead — a
                // stubborn core kept its port forever (reapOrphans
                // only kills when the owner is dead, and the owner
                // is this app, alive). Say so loudly; the next
                // start's reapStale (bind-address match) is the
                // rescue for the held port.
                if (!process.waitFor(EXIT_WAIT_MS, TimeUnit.MILLISECONDS)) {
                    AppLog.e(TAG, "AetherCore: core survived SIGKILL; its port may stay held until the next start")
                }
            }
        } catch (_: Exception) {
        }
        reapOrphans(context)
        processPid(process)?.let { reapChildren(context, it) }
        return !process.isAlive
    }

    /**
     * 1.0.20 (audit): Kotlin cannot resolve java.lang.Process.pid() /
     * Process.toHandle() from this codebase (same class of failure as
     * the 1.0.7 CI lesson — Process.pid() is unresolved from Kotlin),
     * so the pid comes from reflection on the public pid() method,
     * present on Android since API 26. Returns null when it cannot
     * be read; callers then skip the scoped reap instead of guessing.
     */
    private fun processPid(process: Process): Long? = runCatching {
        (process.javaClass.getMethod("pid").invoke(process) as? Number)?.toLong()
    }.getOrNull()

    /**
     * Whether [pid] descends from [ancestorPid], walking the ppid
     * chain in /proc. A dead ancestor still matches: the child's own
     * ppid field keeps the ancestor's pid after it exits, so the
     * walk finds it on the first hop.
     */
    private fun isDescendantOf(pid: Int, ancestorPid: Long): Boolean {
        var current = pid
        var hops = 0
        while (hops++ < 64) {
            val ppid = parentPid(current) ?: return false
            if (ppid.toLong() == ancestorPid) return true
            if (ppid <= 1) return false
            current = ppid
        }
        return false
    }

    /**
     * Kill [pid] only if its argv[0] is still [expectedArgv0] when
     * re-read — the read-then-kill gap is a PID-reuse window, and a
     * recycled pid must never be killed on a stale reading.
     */
    private fun killIfStill(pid: Int, expectedArgv0: String?) {
        val argv = readNulSeparated(File("/proc/$pid/cmdline")) ?: return
        if (argv.firstOrNull() != expectedArgv0) return
        runCatching { android.os.Process.killProcess(pid) }
    }

    /**
     * 1.0.4 (A-3): the core's children — the Psiphon client and the Tor
     * pluggable transport — used to survive the core's death: end()
     * only reaped libaether.so itself, so libpsiphon-tunnel-core.so /
     * liblyrebird.so kept running, holding ports and draining battery.
     * They are killed here, on the lifecycle executor (serialised with
     * the next open(), so no live session's children are in scope).
     *
     * 1.0.20 (audit): the reap is scoped to descendants of [corePid]
     * — the unscoped version killed a concurrent renewal one-shot's
     * children too — and the cmdline is re-read immediately before
     * each kill, so a recycled pid is never killed on a stale reading.
     */
    private fun reapChildren(context: Context, corePid: Long) {
        val binaries = setOf(
            File(context.applicationInfo.nativeLibraryDir, PSIPHON_BINARY_NAME).absolutePath,
            File(context.applicationInfo.nativeLibraryDir, TRANSPORT_BINARY_NAME).absolutePath,
        )
        val procDir = File("/proc")
        val entries = procDir.listFiles() ?: return
        for (entry in entries) {
            val pid = entry.name.toIntOrNull() ?: continue
            if (pid == android.os.Process.myPid()) continue
            val argv = readNulSeparated(File(entry, "cmdline")) ?: continue
            val argv0 = argv.firstOrNull()
            if (argv0 !in binaries) continue
            if (!isDescendantOf(pid, corePid)) continue
            killIfStill(pid, argv0)
            AppLog.w(TAG, "AetherCore: reaped child $argv0 pid $pid")
        }
    }

    /**
     * A core process is stale when its owner is known to be dead or it holds the address we are about to bind.
     * Runs before a start, so a core left behind by a crashed app cannot keep the listen port.
     *
     * 1.0.20 (audit): the bind-address match used to kill a LIVE
     * delay-test / renewal one-shot core on the same port — those are
     * short-lived, non-session cores (no SESSION_ENV), so the match
     * only applies to session cores, whose owner being alive while
     * the port is held means a previous end() failed to kill it.
     * The cmdline is re-read before the kill (PID-reuse window).
     */
    private fun reapStale(context: Context, bindAddress: String?) {
        val binary = binary(context).absolutePath
        val procDir = File("/proc")
        val entries = procDir.listFiles() ?: return
        for (entry in entries) {
            val pid = entry.name.toIntOrNull() ?: continue
            if (pid == android.os.Process.myPid()) continue
            val argv = readNulSeparated(File(entry, "cmdline")) ?: continue
            if (argv.firstOrNull() != binary) continue
            val environ = readNulSeparated(File(entry, "environ"))
            val ownerAlive = environ?.firstOrNull { it.startsWith("$OWNER_ENV=") }
                ?.substringAfter('=')?.toIntOrNull()?.let { File(procDir, it.toString()).isDirectory }
            val sessionMarked = environ?.any { it.startsWith("$SESSION_ENV=") } == true
            val stale = ownerAlive == false ||
                (sessionMarked && bindAddress != null && AetherArgs.listenerAddressOf(argv) == bindAddress)
            if (stale) {
                killIfStill(pid, binary)
                AppLog.w(TAG, "AetherCore: reaped stale core pid $pid")
            }
        }
    }

    /** Ends cores of this app whose owner is dead (after a session core ends on its own).
     * 1.0.21 (audit): the session-mark requirement let leaked
     * one-shot cores through — they carry no SESSION_ENV, so a
     * renewal core orphaned by a dead app was never reaped here.
     * ownerAlive == false alone is the test now: a live one-shot
     * of THIS app has a living owner and is never touched. */
    private fun reapOrphans(context: Context) {
        val binary = binary(context).absolutePath
        val procDir = File("/proc")
        val entries = procDir.listFiles() ?: return
        for (entry in entries) {
            val pid = entry.name.toIntOrNull() ?: continue
            if (pid == android.os.Process.myPid()) continue
            val argv = readNulSeparated(File(entry, "cmdline")) ?: continue
            if (argv.firstOrNull() != binary) continue
            val environ = readNulSeparated(File(entry, "environ"))
            val ownerAlive = environ?.firstOrNull { it.startsWith("$OWNER_ENV=") }
                ?.substringAfter('=')?.toIntOrNull()?.let { File(procDir, it.toString()).isDirectory }
            if (ownerAlive == false) {
                runCatching { android.os.Process.killProcess(pid) }
            }
        }
    }

    private fun readNulSeparated(file: File): List<String>? = try {
        file.readBytes().toString(Charsets.UTF_8).split('\u0000').filter { it.isNotEmpty() }
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }

    /**
     * A session core started with [arguments]. [wordSeen] starts true where no word is needed, so the listener alone
     * decides there.
     */
    private class Session(
        val port: Int,
        val arguments: List<String>,
        needsWord: Boolean,
        val context: Context,
        val onExit: () -> Unit,
    ) {
        // 1.0.1.2 (#64): read from the lifecycle executor AND the
        // watch thread — volatile like its siblings below.
        @Volatile
        var process: Process? = null

        @Volatile
        var wordSeen: Boolean = !needsWord

        /** Whether the core said it stopped for want of an ECH key. */
        @Volatile
        var noEchKey: Boolean = false

        /** The core's words that Tor or Psiphon inside the tunnel had ended, for which the app ended it. */
        @Volatile
        var chainEnd: String? = null

        /** 1.0.7 (A-2): cached listener-identity verdict — true when the listener is our core (or unknowable), false when positively foreign. */
        @Volatile
        var listenerVerdict: Boolean? = null
    }
}
