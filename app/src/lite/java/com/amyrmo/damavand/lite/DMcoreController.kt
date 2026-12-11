package com.amyrmo.damavand.lite

import android.content.Context
import android.net.VpnService
import org.xrayrust.mobile.XrayCore
import org.xrayrust.mobile.XrayGeodataSearchPolicy
import org.xrayrust.mobile.XrayOutboundHealthSnapshot
import org.xrayrust.mobile.XrayOutboundSelectionSnapshot
import org.xrayrust.mobile.XrayTunStats
import org.xrayrust.mobile.XrayTunFileDescriptor
import org.xrayrust.mobile.XrayTunInterface
import java.io.File

/**
 * Thin wrapper over DMcore (dmcore-mobile-0.10.1-dmcore.2.aar): start/stop
 * one DMcore core. Replaces the Go libv2ray controller (1.0.12 and older).
 *
 * Differences from the Go controller that callers should know:
 * - Core instances are single-use: every start() creates a fresh core
 *   and closes any previous one. There is no restart of the same one.
 * - The rust API has no core-shutdown callback: a core that dies
 *   unexpectedly is caught by the service poller (probe failures with
 *   no traffic flowing, the 1.0.12 gate), not by a callback.
 * - readTrafficDelta() sums every non-excluded outbound (proxy, proxy@N
 *   members, ...) instead of the old "proxy, else busiest" rule, so Auto
 *   session totals now count all members, not just the busiest one.
 * - Accounting counts completed connections plus the live bytes of
 *   active ones (uplinkBytes + activeUplinkBytes); the delta is taken
 *   against the previous poll, like the old Go stats query.
 */
object DMcoreController {
    private const val TAG = "DMcoreController"

    /** Outbound tags that never carry user traffic. */
    private val EXCLUDED_TAGS = setOf(
        "direct", "block", "blocked", "dns-out", "dns_out", "api", "fragment",
    )

    @Volatile
    private var core: XrayCore? = null

    @Volatile
    private var running = false

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var vpnService: VpnService? = null

    @Volatile
    var lastError: String? = null
        private set

    // Audit-1029 (M18): generation of the core currently running —
    // bumped on every successful start, so a caller that started a
    // core (e.g. a keys renewal's exit DMcore) can stop it only when
    // it is still the core it started, never a newer tunnel.
    @Volatile
    private var startGeneration = 0L

    /** Generation of the core currently running (0 when none ever started). */
    val generation: Long get() = startGeneration

    // Traffic baseline for readTrafficDelta(): cumulative totals at the
    // last poll, so each call returns the bytes since the previous one.
    private var lastDown = 0L
    private var lastUp = 0L

    /**
     * Stores the application context (and the VpnService, when the
     * caller is one) for the creates below. This touches NO native code:
     * the .so loads only on the first connect or test, so a broken
     * native lib can never kill the app launch.
     */
    fun setAppContext(context: Context) {
        appContext = context.applicationContext
        if (context is VpnService) vpnService = context
    }

    /**
     * Drop the retained VpnService handle (1.0.20 audit): the
     * service calls this when it is destroyed, so a recreated
     * service never hands a stale, destroyed instance to the
     * next core. The application context is kept — it is safe
     * to retain.
     */
    fun clearVpnService() {
        vpnService = null
    }

    /**
     * The MTU the core and the VPN interface must share: the rust lib
     * only runs 1280..9000, so a smaller setting is raised to 1280.
     * Same value for the interface (setMtu) and the core (tunMtu).
     */
    fun supportedMtu(requested: Int): Int =
        runCatching { XrayCore.supportedTunMtu(requested) }
            .getOrDefault(XrayTunInterface.MTU)

    val isRunning: Boolean
        get() = running && core != null

    /**
     * Starts the core. [tunFd] is the VPN interface fd for DMcore-tun
     * mode (3.2.9); 0 means the HEV bridge. [mtu] must be the same value
     * the interface was established with — see [supportedMtu].
     */
    @Synchronized
    fun start(configJson: String, tunFd: Int = 0, mtu: Int = XrayTunInterface.MTU): Boolean {
        lastError = null
        val ctx = appContext
        if (ctx == null) {
            // 1.0.20 (audit): the old order stopped the previous
            // core FIRST and only then found there was no context
            // — a working tunnel was torn down for a connect that
            // could never start. Validate before touching it.
            lastError = "no app context"
            return false
        }
        stopQuietly()
        val geoDir = File(ctx.filesDir, "assets").apply { mkdirs() }
        // 1.0.20 (audit): create() and start() are separate steps
        // now — when start() throws, the created core is stopped
        // and closed here instead of leaking (the old catch called
        // stopQuietly, which saw core == null and did nothing,
        // leaving a half-started native core with no handle).
        val c = try {
            XrayCore.create(
                configJson = configJson,
                vpnService = vpnService,
                tunFileDescriptor = if (tunFd != 0) {
                    // Borrowed: the descriptor stays owned by the
                    // service and closes normally in stopTunnel.
                    XrayTunFileDescriptor(tunFd)
                } else {
                    null
                },
                geodataSearchDirectory = geoDir,
                geodataSearchPolicy = XrayGeodataSearchPolicy.Exclusive,
                tunMtu = mtu.coerceIn(
                    XrayTunInterface.MIN_MTU, XrayTunInterface.MAX_MTU,
                ),
            )
        } catch (e: Throwable) {
            // 1.0.33: Throwable, not Exception — a broken native lib
            // fails class init with UnsatisfiedLinkError /
            // ExceptionInInitializerError (1.0.29–1.0.32 shipped
            // without libc++_shared.so, so EVERY connect died here
            // with no readable error). A load failure must fail the
            // connect with a message, never kill the process.
            AppLog.e(TAG, "DMcore create failed", e)
            lastError = e.message?.takeIf { it.isNotBlank() } ?: e.toString()
            return false
        }
        return try {
            c.start()
            core = c
            running = true
            // Audit-1029 (M18): a new generation — the previous
            // core (if any) was stopped above, so only this one
            // answers to stopIfGeneration(generation) now.
            startGeneration++
            lastDown = 0L
            lastUp = 0L
            true
        } catch (e: Throwable) {
            // 1.0.33: Throwable, not Exception — see the create()
            // catch above; a native start failure is an Error too.
            AppLog.e(TAG, "DMcore start failed", e)
            lastError = e.message?.takeIf { it.isNotBlank() } ?: e.toString()
            runCatching { c.stop() }.onFailure { AppLog.e(TAG, "leaked core stop failed", it) }
            runCatching { c.close() }.onFailure { AppLog.e(TAG, "leaked core close failed", it) }
            false
        }
    }

    @Synchronized
    fun stop() = stopQuietly()

    /**
     * Audit-1029 (M18): stop the core only when it is still the
     * generation [gen] — a keys renewal's finally must never stop
     * a tunnel a connect started after the renewal's exit DMcore.
     * No-op (and false) when another core has since started.
     */
    @Synchronized
    fun stopIfGeneration(gen: Long): Boolean {
        if (!running || startGeneration != gen) return false
        stopQuietly()
        return true
    }

    @Synchronized
    private fun stopQuietly() {
        val c = core
        core = null
        running = false
        if (c == null) return
        // 1.0.20 (audit): no stop path ever cancelled in-flight
        // probes — end them with the core they belong to. A selector
        // override is cleared too, so it can never leak into the
        // next core's first session.
        runCatching { c.cancelOutboundProbes() }
        runCatching { c.clearOutboundSelectorOverride("proxy") }
        runCatching { c.stop() }.onFailure { AppLog.e(TAG, "core stop failed", it) }
        runCatching { c.close() }.onFailure { AppLog.e(TAG, "core close failed", it) }
    }

    /** The raw stats string (for diagnostics in AppLog). */
    @Synchronized
    fun rawStats(): String {
        val snap = runCatching { core?.outboundAccountingSnapshot() }.getOrNull() ?: return ""
        return snap.outbounds.joinToString("; ") { e ->
            val tag = e.outboundTag ?: "?"
            val down = e.downlinkBytes + (e.activeDownlinkBytes ?: 0L)
            val up = e.uplinkBytes + (e.activeUplinkBytes ?: 0L)
            "$tag,downlink,$down;$tag,uplink,$up"
        }
    }

    /** (down, up) bytes since the last call, across all user outbounds. */
    @Synchronized
    fun readTrafficDelta(): Pair<Long, Long> {
        val snap = runCatching { core?.outboundAccountingSnapshot() }.getOrNull()
            ?: return 0L to 0L
        var down = 0L
        var up = 0L
        for (entry in snap.outbounds) {
            // Audit-1029 (m11): an untagged (null) entry is user
            // traffic with no tag — count it under "untagged"
            // instead of dropping its bytes from the totals.
            val tag = entry.outboundTag ?: "untagged"
            if (tag in EXCLUDED_TAGS) continue
            down += entry.downlinkBytes + (entry.activeDownlinkBytes ?: 0L)
            up += entry.uplinkBytes + (entry.activeUplinkBytes ?: 0L)
        }
        val d = (down - lastDown).coerceAtLeast(0L)
        val u = (up - lastUp).coerceAtLeast(0L)
        lastDown = down
        lastUp = up
        return d to u
    }

    /**
     * Delay in ms for fetching [url] through the running core, -1 on failure.
     * Audit-1029 (M29): NOT @Synchronized — the probe is a network
     * call of up to 10 s, and holding the controller monitor across
     * it stalled the poller's readTrafficDelta() for the whole probe.
     * Only the core snapshot is taken under the lock; stop() still
     * cancels in-flight probes via cancelOutboundProbes().
     */
    fun measureDelay(url: String): Long {
        val c = synchronized(this) { core }
        return runCatching { c?.probeOutboundUrl(url, timeoutMs = 5_000)?.delayMs ?: -1L }
            .getOrDefault(-1L)
    }

    /**
     * Audit-1029 (m39): the core's TUN stats, or null when no core
     * is running — the loop-exit counters in it (tunFdReadLoopExits
     * / tunFdWriteLoopExits) are how the service notices a dead fd
     * pump. Null-safe: a core closing under the call returns null.
     */
    fun tunStats(): XrayTunStats? {
        val c = synchronized(this) { core }
        return runCatching { c?.stats() }.getOrNull()
    }

    /** Audit-1029 (m39): read + write fd-loop exits of the running core (0 when none). */
    fun tunFdLoopExits(): Long {
        val stats = tunStats() ?: return 0L
        return stats.tunFdReadLoopExits + stats.tunFdWriteLoopExits
    }

    // ---- Auto-select (DMcore): the policy lives inside the core ----
    // DMcore carries the autoselect outbound (the ZedSecure policy,
    // ported to Rust); the app only reads its status JSON, pins a
    // member, and reports network changes. No core restart on a switch.

    /** Raw autoselect status JSON (array of groups), null when unavailable. */
    @Synchronized
    fun autoselectStatusJson(): String? =
        runCatching { core?.autoselectStatusJson() }.getOrNull()

    /** Pin a group to one member; "" returns to automatic selection. */
    @Synchronized
    fun autoselectPin(groupTag: String, memberTag: String): Boolean =
        runCatching { core?.autoselectPin(groupTag, memberTag) ?: false }
            .getOrDefault(false)

    /** Tell every autoselect group the network changed. */
    @Synchronized
    fun autoselectNetworkChanged() {
        runCatching { core?.autoselectNetworkChanged() }
    }

    @Synchronized
    fun outboundHealthSnapshot(): XrayOutboundHealthSnapshot? =
        runCatching { core?.outboundHealthSnapshot() }.getOrNull()

    @Synchronized
    fun outboundSelectionSnapshot(): XrayOutboundSelectionSnapshot? =
        runCatching { core?.outboundSelectionSnapshot() }.getOrNull()

    @Synchronized
    fun setOutboundSelectorOverride(groupTag: String, outboundTag: String): Boolean =
        // 1.0.20: the old body returned true with no core running
        // (the safe call skipped, no error) — a caller believed the
        // override was applied when nothing was running.
        runCatching {
            core?.let { it.setOutboundSelectorOverride(groupTag, outboundTag); true } ?: false
        }.getOrDefault(false)

    @Synchronized
    fun clearOutboundSelectorOverride(groupTag: String) {
        runCatching { core?.clearOutboundSelectorOverride(groupTag) }
    }

    /**
     * Delay in ms for fetching [url] through one member, -1 on failure.
     * Audit-1029 (M29): like measureDelay, no controller monitor
     * is held across the network probe.
     */
    fun probeOutbound(url: String, timeoutMs: Long = 5_000, outboundTag: String? = null): Long =
        runCatching { probeOutboundResult(url, timeoutMs, outboundTag)?.delayMs ?: -1L }
            .getOrDefault(-1L)

    /**
     * Full probe result for one member (delay or typed failure kind).
     * Null when the core is not running or probing fails — a missing
     * probe capability is "probing is unavailable", not a member
     * failure, and never throws (the old body let native throws
     * propagate despite the doc promising null on failure).
     */
    fun probeOutboundResult(
        url: String,
        timeoutMs: Long = 5_000,
        outboundTag: String? = null,
    ): org.xrayrust.mobile.XrayOutboundProbeResult? {
        // Audit-1029 (M29): snapshot the core under a short lock,
        // then probe outside it — see measureDelay.
        val c = synchronized(this) { core } ?: return null
        return runCatching { c.probeOutboundUrl(url, timeoutMs, outboundTag) }.getOrNull()
    }

    /** (down, up) payload bytes per outbound tag, completed + active. */
    @Synchronized
    fun trafficByTag(): Map<String, Pair<Long, Long>> {
        val snap = runCatching { core?.outboundAccountingSnapshot() }.getOrNull()
            ?: return emptyMap()
        return snap.outbounds.map { e ->
            // Audit-1029 (m11): see readTrafficDelta — untagged
            // bytes are user traffic, kept under "untagged".
            val tag = e.outboundTag ?: "untagged"
            tag to ((e.downlinkBytes + (e.activeDownlinkBytes ?: 0L)) to
                (e.uplinkBytes + (e.activeUplinkBytes ?: 0L)))
        }.toMap()
    }

    /** Live connection counts per outbound tag (0 when unavailable). */
    @Synchronized
    fun activeConnectionsByTag(): Map<String, Int> {
        val snap = runCatching { core?.connectionSnapshot() }.getOrNull()
            ?: return emptyMap()
        // Audit-1029 (m11): untagged connections count under
        // "untagged" instead of vanishing from the per-tag counts.
        return snap.connections.map { it.outboundTag ?: "untagged" }
            .groupingBy { it }.eachCount()
    }

    /** Ends the probeOutboundUrl calls already running on this core. */
    @Synchronized
    fun cancelProbes() {
        runCatching { core?.cancelOutboundProbes() }
    }
}
