package com.amyrmo.damavand.lite

import android.content.Context
import android.net.VpnService
import org.xrayrust.mobile.XrayCore
import org.xrayrust.mobile.XrayGeodataSearchPolicy
import org.xrayrust.mobile.XrayOutboundHealthSnapshot
import org.xrayrust.mobile.XrayOutboundSelectionSnapshot
import org.xrayrust.mobile.XrayTunFileDescriptor
import org.xrayrust.mobile.XrayTunInterface
import java.io.File

/**
 * Thin wrapper over DMcore (dmcore-mobile-0.10.1-dmcore.1.aar): start/stop
 * one Xray core. Replaces the Go libv2ray controller (1.0.12 and older).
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
object XrayController {
    private const val TAG = "XrayController"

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
     * Starts the core. [tunFd] is the VPN interface fd for Xray-tun
     * mode (3.2.9); 0 means the HEV bridge. [mtu] must be the same value
     * the interface was established with — see [supportedMtu].
     */
    @Synchronized
    fun start(configJson: String, tunFd: Int = 0, mtu: Int = XrayTunInterface.MTU): Boolean {
        stopQuietly()
        lastError = null
        val ctx = appContext
        if (ctx == null) {
            lastError = "no app context"
            return false
        }
        return try {
            val geoDir = File(ctx.filesDir, "assets").apply { mkdirs() }
            val c = XrayCore.create(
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
            c.start()
            core = c
            running = true
            lastDown = 0L
            lastUp = 0L
            true
        } catch (e: Exception) {
            AppLog.e(TAG, "DMcore start failed", e)
            lastError = e.message?.takeIf { it.isNotBlank() } ?: e.toString()
            stopQuietly()
            false
        }
    }

    @Synchronized
    fun stop() = stopQuietly()

    @Synchronized
    private fun stopQuietly() {
        val c = core
        core = null
        running = false
        if (c == null) return
        runCatching { c.stop() }.onFailure { AppLog.e(TAG, "core stop failed", it) }
        runCatching { c.close() }.onFailure { AppLog.e(TAG, "core close failed", it) }
    }

    /** The raw stats string (for diagnostics in AppLog). */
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
            val tag = entry.outboundTag ?: continue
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

    /** Delay in ms for fetching [url] through the running core, -1 on failure. */
    fun measureDelay(url: String): Long =
        runCatching { core?.probeOutboundUrl(url, timeoutMs = 5_000)?.delayMs ?: -1L }
            .getOrDefault(-1L)

    // ---- Auto-select (DMcore): the policy lives inside the core ----
    // DMcore carries the autoselect outbound (the ZedSecure policy,
    // ported to Rust); the app only reads its status JSON, pins a
    // member, and reports network changes. No core restart on a switch.

    /** Raw autoselect status JSON (array of groups), null when unavailable. */
    fun autoselectStatusJson(): String? =
        runCatching { core?.autoselectStatusJson() }.getOrNull()

    /** Pin a group to one member; "" returns to automatic selection. */
    fun autoselectPin(groupTag: String, memberTag: String): Boolean =
        runCatching { core?.autoselectPin(groupTag, memberTag) ?: false }
            .getOrDefault(false)

    /** Tell every autoselect group the network changed. */
    fun autoselectNetworkChanged() {
        runCatching { core?.autoselectNetworkChanged() }
    }

    fun outboundHealthSnapshot(): XrayOutboundHealthSnapshot? =
        runCatching { core?.outboundHealthSnapshot() }.getOrNull()

    fun outboundSelectionSnapshot(): XrayOutboundSelectionSnapshot? =
        runCatching { core?.outboundSelectionSnapshot() }.getOrNull()

    fun setOutboundSelectorOverride(groupTag: String, outboundTag: String): Boolean =
        // 1.0.20: the old body returned true with no core running
        // (the safe call skipped, no error) — a caller believed the
        // override was applied when nothing was running.
        runCatching {
            core?.let { it.setOutboundSelectorOverride(groupTag, outboundTag); true } ?: false
        }.getOrDefault(false)

    fun clearOutboundSelectorOverride(groupTag: String) {
        runCatching { core?.clearOutboundSelectorOverride(groupTag) }
    }

    /** Delay in ms for fetching [url] through one member, -1 on failure. */
    fun probeOutbound(url: String, timeoutMs: Long = 5_000, outboundTag: String? = null): Long =
        runCatching { probeOutboundResult(url, timeoutMs, outboundTag)?.delayMs ?: -1L }
            .getOrDefault(-1L)

    /**
     * Full probe result for one member (delay or typed failure kind).
     * Null only when the core is not running. A missing probe
     * capability throws (IllegalStateException) — the caller treats
     * that as "probing is unavailable", not as a member failure.
     */
    fun probeOutboundResult(
        url: String,
        timeoutMs: Long = 5_000,
        outboundTag: String? = null,
    ): org.xrayrust.mobile.XrayOutboundProbeResult? {
        val c = core ?: return null
        return c.probeOutboundUrl(url, timeoutMs, outboundTag)
    }

    /** (down, up) payload bytes per outbound tag, completed + active. */
    fun trafficByTag(): Map<String, Pair<Long, Long>> {
        val snap = runCatching { core?.outboundAccountingSnapshot() }.getOrNull()
            ?: return emptyMap()
        return snap.outbounds.mapNotNull { e ->
            val tag = e.outboundTag ?: return@mapNotNull null
            tag to ((e.downlinkBytes + (e.activeDownlinkBytes ?: 0L)) to
                (e.uplinkBytes + (e.activeUplinkBytes ?: 0L)))
        }.toMap()
    }

    /** Live connection counts per outbound tag (0 when unavailable). */
    fun activeConnectionsByTag(): Map<String, Int> {
        val snap = runCatching { core?.connectionSnapshot() }.getOrNull()
            ?: return emptyMap()
        return snap.connections.mapNotNull { it.outboundTag }
            .groupingBy { it }.eachCount()
    }

    /** Ends the probeOutboundUrl calls already running on this core. */
    fun cancelProbes() {
        runCatching { core?.cancelOutboundProbes() }
    }
}
