package com.amyrmo.damavand.lite

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.abs
import kotlin.math.max

/**
 * Auto-select (3.2.8) — a faithful port of Damavand's Auto-select
 * (ZedSecure's "Auto"), which itself is the autoselect outbound of
 * CluvexStudio's Xray-core fork. The model is copied from Damavand's
 * core/AutoSelect.kt + domain/config/AutoSelectConfig.kt:
 *
 * - Auto is a SELECTABLE server, not a toggle: one pseudo-profile per
 *   scope — "auto:all" (every config), "auto:sub:<subscription id>"
 *   (one subscription), "auto:manual" (hand-added configs). Tapping it
 *   selects it; the ring connects through it.
 * - The core measures every member (probe every 30 s while active, a
 *   full sweep every 10 min) and switches the exit only when another
 *   member is clearly faster (30% + 60 ms, after 1 min on the current
 *   one) or the current one fails — transparently, without closing
 *   working connections. A failed connection is retried on the next
 *   member without the app noticing.
 * - The loop polls the live status, tracks the selected member, the
 *   switch history and per-member health, and the UI shows the live
 *   line ("<member> · <delay> ms") exactly like Damavand.
 *
 * Rust variant: the fork's autoselect outbound does NOT exist in
 * xray-rust, so the policy that lived inside the core now runs HERE,
 * app-side, driving the core through the selector API: the config
 * holds one routing balancer group ("proxy", leastPing) over the
 * member outbounds (proxy@N), and this loop pins the winner with
 * setOutboundSelectorOverride — no core restart on a switch. The
 * policy mirrors proxy/autoselect/group.go + member.go + monitor.go
 * of the fork (commit 7b4c3ceb1534) rule for rule: same probe
 * schedule (selected 30 s, standby 2 min, sweep 10 min, suspect
 * re-check 1.5 s, dead backoff), same score (median + half the mean
 * absolute deviation + 800 × fail ratio + 1500 when suspect + 150
 * when stale), same switch hysteresis (30% + 60 ms, 1 min dwell,
 * 20 s startup grace), same 2-in-30-s suspect / 3rd dead rule, same
 * 8 s stall guard (bytes still arriving means "not dead").
 *
 * What the app cannot mirror: per-connection failover and hedging
 * (the core's balancer picks per connection; the override pins one
 * member for all of them) and cutting stalled connections on a dead
 * member (the rust connection snapshot carries no per-connection
 * last-activity, so a stalled flow waits for its own timeout). The
 * tunnel probe (LiteVpnService poller) feeds real-traffic failures
 * into the loop instead — see noteTunnelProbe.
 */
object AutoSelectIds {
    const val ALL = "auto:all"
    const val MANUAL = "auto:manual"
    private const val SUBSCRIPTION = "auto:sub:"

    /** The auto id for a group key ("__all__" = all, "" = manual, else a subscription id). */
    fun ofGroup(groupKey: String): String = when (groupKey) {
        "__all__" -> ALL
        "" -> MANUAL
        else -> SUBSCRIPTION + groupKey
    }

    fun of(subscriptionId: String?): String = when (subscriptionId) {
        null -> ALL
        "" -> MANUAL
        else -> SUBSCRIPTION + subscriptionId
    }

    fun isAuto(id: String?): Boolean = id != null &&
        (id == ALL || id == MANUAL || (id.startsWith(SUBSCRIPTION) && id.length > SUBSCRIPTION.length))

    /** The group key ("__all__" / "" / subscription id) behind an auto id. */
    fun groupKeyOf(id: String): String = when {
        id == ALL -> "__all__"
        id == MANUAL -> ""
        id.startsWith(SUBSCRIPTION) -> id.removePrefix(SUBSCRIPTION)
        else -> throw IllegalArgumentException("not an auto-select id: $id")
    }
}

/** Tuning for one auto-select group — Damavand's defaults. */
data class AutoSelectTuning(
    val probeUrl: String = "",
    val probeTimeoutSec: Int = 5,
    val activeIntervalSec: Int = 30,
    val sweepIntervalMin: Int = 10,
    val switchMarginPercent: Int = 30,
    val retry: Boolean = true,
    val initialProfileId: String? = null,
)

object AutoSelect {
    var supportsPinning: Boolean = true

    // ---- Policy constants (fork settings.go) ----
    private const val STARTUP_GRACE_MS = 20_000L
    private const val FAILURE_WINDOW_MS = 30_000L
    private const val SUSPECT_RECHECK_MS = 1_500L
    private const val STALE_AFTER_MS = 15 * 60_000L
    private const val DELAY_SAMPLES = 6
    private const val OUTCOME_SAMPLES = 12
    private const val OUTCOME_LIFETIME_MS = 5 * 60_000L
    private const val EVENTS_KEPT = 16
    private const val IDLE_AFTER_MS = 3 * 60_000L
    private const val STALLED_AFTER_MS = 8_000L
    private const val STANDBY_INTERVAL_MS = 2 * 60_000L
    private const val STANDBY_COUNT = 2
    private const val PROBE_CONCURRENCY = 8
    private val DEAD_BACKOFF_MS = longArrayOf(15_000, 30_000, 60_000, 120_000, 300_000, 600_000)
    private val ALL_DOWN_BACKOFF_MS = longArrayOf(5_000, 10_000, 20_000, 30_000)
    // 1.0.5: internal so Settings shows the effective probe URL when
    // the stored override is blank (the row looked empty).
    internal const val DEFAULT_PROBE_URL = "https://www.gstatic.com/generate_204"
    private const val FALLBACK_PROBE_URL = "https://cp.cloudflare.com/generate_204"

    data class Session(
        val profileId: String,
        val memberProfiles: Map<String, String>,
        val status: Status? = null,
        /** The remembered pick, applied as the first override after start. */
        val initialTag: String? = null,
    ) {
        val selectedProfileId: String? get() = status?.selected?.let { memberProfiles[it] }

        val exitGeneration: Int get() = ((status?.switches ?: 0) - 1).coerceAtLeast(0)
    }

    fun exitGeneration(): Int = _session.value?.exitGeneration ?: 0

    private val _session = MutableStateFlow<Session?>(null)
    val session: StateFlow<Session?> = _session.asStateFlow()

    @Volatile
    private var pending: Session? = null

    @Volatile
    private var pendingTuning: AutoSelectTuning = AutoSelectTuning()

    fun prepare(
        profileId: String,
        memberProfiles: Map<String, String>,
        tuning: AutoSelectTuning = AutoSelectTuning(),
        initialTag: String? = null,
    ) {
        pending = Session(profileId, memberProfiles, null, initialTag)
        pendingTuning = tuning
    }

    fun clearPrepared() {
        pending = null
    }

    // ---- Loop state (guarded by lock, mirroring Group.mu) ----
    private val lock = ReentrantLock()
    private var tuning: AutoSelectTuning = AutoSelectTuning()
    private var members: List<MemberState> = emptyList()
    private var selectedTag: String? = null
    private var pinnedTag: String? = null
    private var graceStart: Long = 0L
    private var lastSwitch: Long = 0L
    private var switches: Int = 0
    private val events = ArrayDeque<Event>()
    private var idle: Boolean = false
    private var lastTrafficAt: Long = 0L
    private var probesUnavailable: Boolean = false
    private var probePool = Executors.newCachedThreadPool { r -> Thread(r, "auto-probe") }
    private val probeSem = Semaphore(PROBE_CONCURRENCY)

    fun activate(): Boolean = lock.withLock {
        val next = pending ?: return false
        pending = null
        tuning = pendingTuning
        val now = System.currentTimeMillis()
        members = next.memberProfiles.keys.sorted().mapIndexed { i, tag ->
            MemberState(tag, i)
        }
        selectedTag = null
        pinnedTag = null
        graceStart = now
        lastSwitch = 0L
        switches = 0
        events.clear()
        idle = false
        lastTrafficAt = now
        probesUnavailable = false
        _session.value = next
        // First pick now, before any probe answers: the remembered
        // member (or the first usable one) carries the first
        // connections, exactly like the fork's startup selection.
        selectLocked(now)
        publishLocked(now)
        true
    }

    fun end() = lock.withLock {
        XrayController.cancelProbes()
        runCatching { XrayController.clearOutboundSelectorOverride("proxy") }
        probePool.shutdownNow()
        probePool = Executors.newCachedThreadPool { r -> Thread(r, "auto-probe") }
        members = emptyList()
        selectedTag = null
        pinnedTag = null
        events.clear()
        _session.value = null
    }

    /**
     * One loop tick (called ~every second by the service poller):
     * sample traffic + the core's dial health, launch due probes,
     * re-evaluate the selection and publish. Returns the new switch
     * events since the last poll, for the log + notification.
     */
    fun poll(): List<Event> = lock.withLock {
        val current = _session.value ?: return emptyList()
        val previous = current.status
        val now = System.currentTimeMillis()
        if (!XrayController.isRunning) return emptyList()
        sampleTrafficLocked(now)
        sampleHealthLocked(now)
        launchDueProbesLocked(now)
        selectLocked(now)
        publishLocked(now)
        // 1.0.7 (C-21): with no previous events there is no baseline
        // — the old code used Long.MIN_VALUE, so the core's HISTORIC
        // events were reported as new on the first poll that saw any.
        // Skipping one poll's events is the honest price; the current
        // status itself is still saved above.
        val previousEvents = previous?.events.orEmpty()
        if (previous == null || previousEvents.isEmpty()) return emptyList()
        val seenUntil = previousEvents.maxOf { it.atMs }
        val status = _session.value?.status ?: return emptyList()
        return status.events.filter { it.atMs > seenUntil }
    }

    /** Pin every new connection onto one member; "" returns to automatic selection. */
    fun pin(memberTag: String): Boolean = lock.withLock {
        if (memberTag.isNotEmpty() && members.none { it.tag == memberTag }) return false
        pinnedTag = memberTag.ifEmpty { null }
        val now = System.currentTimeMillis()
        selectLocked(now)
        publishLocked(now)
        true
    }

    /** The network changed: re-measure every member now, dead ones included. */
    fun networkChanged() = lock.withLock {
        val now = System.currentTimeMillis()
        graceStart = now
        for (m in members) {
            m.nextProbeAt = now
            if (m.state == Health.Dead) m.probeFailStreak = 0
        }
        idle = false
        lastTrafficAt = now
        selectLocked(now)
        publishLocked(now)
    }

    /**
     * Real-traffic evidence from the service poller's tunnel probe
     * (the fork's recordOutcome path — a failed connection is a
     * member verdict, not a probe schedule): a failed tunnel probe
     * counts as a hard failure of the selected member, a good one as
     * a success through it.
     */
    fun noteTunnelProbe(success: Boolean) = lock.withLock {
        val sel = members.firstOrNull { it.tag == selectedTag } ?: return
        val now = System.currentTimeMillis()
        if (success) recordOutcomeLocked(sel, OutcomeKind.Success, now) else {
            recordOutcomeLocked(sel, OutcomeKind.HardFailure, now)
        }
        selectLocked(now)
        publishLocked(now)
    }

    // ---- Traffic + dial-health sampling ----

    private fun sampleTrafficLocked(now: Long) {
        val byTag = XrayController.trafficByTag()
        var anyTraffic = false
        for (m in members) {
            val total = byTag[m.tag]?.let { it.first + it.second } ?: continue
            if (total != m.lastBytesTotal) {
                if (total > 0) {
                    m.lastBytesAt = now
                    lastTrafficAt = now
                    anyTraffic = true
                }
                m.lastBytesTotal = total
            }
        }
        // Leaving idle restarts the probes of the members that matter
        // right now, so a network that changed while nobody was using
        // it is re-measured immediately.
        if (idle && anyTraffic) {
            idle = false
            for (m in members) {
                if (m.tag == selectedTag || isStandbyLocked(m, now) || m.state == Health.Unknown) {
                    m.nextProbeAt = now
                }
            }
        } else if (!idle && now - lastTrafficAt >= IDLE_AFTER_MS) {
            idle = true
        }
    }

    private fun sampleHealthLocked(now: Long) {
        val snap = XrayController.outboundHealthSnapshot() ?: return
        for (entry in snap.outbounds) {
            val m = members.firstOrNull { it.tag == entry.tag } ?: continue
            val lastTry = entry.lastTryUnixMs ?: 0L
            val lastSeen = entry.lastSeenUnixMs ?: 0L
            when (entry.state) {
                org.xrayrust.mobile.XrayOutboundHealthState.Unhealthy -> {
                    // The core's own dials through this member failed
                    // (the probe API never updates the snapshot, so
                    // this is dial evidence, not probe evidence). Feed
                    // it once per new failure count, like recordOutcome.
                    if (entry.consecutiveFailures >= 2 &&
                        now - lastTry < 60_000L &&
                        entry.consecutiveFailures != m.lastHealthFailures
                    ) {
                        m.lastHealthFailures = entry.consecutiveFailures
                        recordOutcomeLocked(m, OutcomeKind.HardFailure, now)
                    }
                }
                org.xrayrust.mobile.XrayOutboundHealthState.Healthy -> {
                    // A member the loop has dead is dialling fine
                    // again — recover it, as a good probe would.
                    if (m.state == Health.Dead && now - lastSeen < 60_000L) {
                        recordOutcomeLocked(m, OutcomeKind.Success, now)
                    }
                }
                else -> Unit
            }
        }
    }

    // ---- Probing ----

    private fun launchDueProbesLocked(now: Long) {
        if (idle || probesUnavailable) return
        for (m in members) {
            if (m.probing || now < m.nextProbeAt) continue
            if (m.tag == selectedTag && m.state == Health.Alive &&
                (now - m.lastPassiveOkAt < activeIntervalMs() || now - m.lastBytesAt < activeIntervalMs())
            ) {
                // Real traffic already proved it works; a probe
                // would add nothing but bytes.
                m.nextProbeAt = now + activeIntervalMs()
                continue
            }
            if (!probeSem.tryAcquire()) continue
            m.probing = true
            m.probeStarted = now
            val tag = m.tag
            try {
                probePool.execute {
                    try {
                        probeMember(tag)
                    } finally {
                        probeSem.release()
                    }
                }
            } catch (_: Exception) {
                // The pool was shut down mid-tick (end() raced poll):
                // give the permit back and leave the probe due.
                m.probing = false
                probeSem.release()
            }
        }
    }

    private fun probeMember(tag: String) {
        val timeoutMs = tuning.probeTimeoutSec.coerceIn(2, 20) * 1000L
        val url = tuning.probeUrl.ifBlank { DEFAULT_PROBE_URL }
        val result = try {
            XrayController.probeOutboundResult(url, timeoutMs, tag)
        } catch (e: IllegalStateException) {
            // The probe capability is absent from this core build —
            // disable probing (the balancer's own LeastPing then
            // decides) instead of failing every member.
            lock.withLock {
                if (!probesUnavailable) {
                    probesUnavailable = true
                    AppLog.e("AutoSelect", "outbound probe unavailable, leaving selection to the balancer")
                    runCatching { XrayController.clearOutboundSelectorOverride("proxy") }
                }
            }
            return
        } catch (e: Exception) {
            recordProbe(tag, null, e.message ?: e.toString())
            return
        }
        if (result == null) return // core stopped mid-probe
        if (result.isReachable) {
            recordProbe(tag, result.delayMs, null)
            return
        }
        if (url != FALLBACK_PROBE_URL) {
            val fallback = try {
                XrayController.probeOutboundResult(FALLBACK_PROBE_URL, timeoutMs, tag)
            } catch (_: Exception) {
                null
            }
            if (fallback != null && fallback.isReachable) {
                recordProbe(tag, fallback.delayMs, null)
                return
            }
        }
        val kind = result.failureKind?.name ?: "failed"
        val detail = result.httpStatus?.let { "$kind ($it)" } ?: kind
        recordProbe(tag, null, detail)
    }

    private fun recordProbe(tag: String, delayMs: Long?, error: String?) = lock.withLock {
        val m = members.firstOrNull { it.tag == tag } ?: return
        val now = System.currentTimeMillis()
        m.probing = false
        m.lastProbeAt = now
        if (error == null && delayMs != null) {
            m.addDelay(delayMs)
            m.lastProbeOkAt = now
            m.lastSuccessAt = now
            m.failStreak = 0
            m.probeFailStreak = 0
            m.recentFailures.clear()
            m.lastError = null
            val wasDown = m.state == Health.Dead
            m.state = Health.Alive
            if (wasDown) {
                val sel = members.firstOrNull { it.tag == selectedTag }
                if (sel != null && sel.state == Health.Dead && sel.tag != m.tag) {
                    setSelectedLocked(m, Reason.Recovered, now)
                }
            }
        } else {
            m.probeFailStreak++
            m.failStreak++
            m.lastError = error
            when (m.state) {
                Health.Alive -> m.state = Health.Suspect
                Health.Suspect, Health.Unknown -> {
                    // Real traffic that went through moments ago says
                    // the probe host is the problem, not the member,
                    // so stop short of declaring it dead.
                    if (m.lastPassiveOkAt != 0L && now - m.lastPassiveOkAt < activeIntervalMs()) {
                        m.state = Health.Suspect
                    } else {
                        markDeadLocked(m, now)
                    }
                }
                Health.Dead -> Unit
            }
        }
        m.nextProbeAt = nextProbeLocked(m, now)
        selectLocked(now)
        publishLocked(now)
    }

    private enum class OutcomeKind { Success, HardFailure, Slow }

    private fun recordOutcomeLocked(m: MemberState, kind: OutcomeKind, now: Long) {
        when (kind) {
            OutcomeKind.Success -> {
                m.pushOutcome(now, 0.0)
                m.lastSuccessAt = now
                m.lastPassiveOkAt = now
                m.failStreak = 0
                if (m.state != Health.Alive) {
                    // Real traffic just went through, which outranks
                    // any probe verdict. It carries no delay sample,
                    // though, so measure it again soon.
                    val wasDown = m.state == Health.Dead
                    m.state = Health.Alive
                    m.probeFailStreak = 0
                    m.nextProbeAt = now
                    if (wasDown) {
                        val sel = members.firstOrNull { it.tag == selectedTag }
                        if (sel != null && sel.state == Health.Dead && sel.tag != m.tag) {
                            setSelectedLocked(m, Reason.Recovered, now)
                        }
                    }
                }
            }
            OutcomeKind.Slow -> {
                m.pushOutcome(now, 0.5)
            }
            OutcomeKind.HardFailure -> {
                m.pushOutcome(now, 1.0)
                m.failStreak++
                val recent = m.noteHardFailure(now)
                when (m.state) {
                    Health.Alive, Health.Unknown -> {
                        if (recent >= 2) {
                            m.state = Health.Suspect
                            m.nextProbeAt = now
                        } else if (now < m.nextProbeAt) {
                            // One failure is not a verdict, but it is
                            // a reason not to wait for the schedule.
                            m.nextProbeAt = now
                        }
                    }
                    Health.Suspect -> {
                        if (recent >= 3) markDeadLocked(m, now)
                    }
                    Health.Dead -> Unit
                }
            }
        }
    }

    private fun markDeadLocked(m: MemberState, now: Long) {
        if (m.state == Health.Dead) return
        if (m.lastBytesAt != 0L && now - m.lastBytesAt < STALLED_AFTER_MS) {
            // Data is still arriving through it, so whatever just
            // failed, the member is not dead.
            m.state = Health.Suspect
            return
        }
        m.state = Health.Dead
        // The fork cuts stalled connections on a dead member here;
        // the rust connection snapshot carries no per-connection
        // last-activity, so there is nothing safe to cut — a stalled
        // flow waits for its own timeout instead.
    }

    private fun nextProbeLocked(m: MemberState, now: Long): Long {
        return when {
            m.state == Health.Unknown -> now
            m.state == Health.Suspect -> now + SUSPECT_RECHECK_MS
            m.state == Health.Dead -> {
                val table = if (allDownLocked()) ALL_DOWN_BACKOFF_MS else DEAD_BACKOFF_MS
                var i = (m.probeFailStreak - 1).coerceAtLeast(0)
                if (i >= table.size) i = table.size - 1
                now + jittered(table[i])
            }
            m.tag == selectedTag -> now + activeIntervalMs()
            isStandbyLocked(m, now) -> now + jittered(STANDBY_INTERVAL_MS)
            else -> now + jittered(sweepIntervalMs())
        }
    }

    private fun allDownLocked(): Boolean =
        members.none { it.state == Health.Alive || it.state == Health.Suspect }

    // ---- Selection (mirrors group.go selectLocked) ----

    private fun selectLocked(now: Long) {
        if (members.isEmpty()) return
        if (pinnedTag != null) {
            val m = members.firstOrNull { it.tag == pinnedTag }
            if (m != null) {
                setSelectedLocked(m, Reason.Pinned, now)
                applyOverrideLocked()
            }
            return
        }
        val cur = members.firstOrNull { it.tag == selectedTag }
        val best = bestAliveLocked(now)
        when {
            cur == null -> {
                var pick = _session.value?.initialTag
                    ?.let { tag -> members.firstOrNull { it.tag == tag } }
                    ?.takeIf { it.state != Health.Dead }
                if (pick == null) pick = best
                if (pick == null) pick = firstUsableLocked(null)
                if (pick != null) setSelectedLocked(pick, Reason.Startup, now)
            }
            cur.state == Health.Dead || cur.state == Health.Suspect -> {
                if (best != null && best != cur) {
                    setSelectedLocked(best, Reason.Failover, now)
                } else if (cur.state == Health.Dead) {
                    // Nothing measured alive: move to a member not
                    // known dead, if there is one. When every member
                    // is dead the selection stays put rather than
                    // rotating among them.
                    val alt = firstUsableLocked(cur)
                    if (alt != null && alt.state != Health.Dead) {
                        setSelectedLocked(alt, Reason.Failover, now)
                    }
                }
            }
            best != null && best != cur && shouldPreferLocked(cur, best, now) -> {
                val reason = when {
                    cur.score(now) == null -> Reason.Startup
                    cur.failStreak > 0 -> Reason.Failover
                    else -> Reason.Faster
                }
                setSelectedLocked(best, reason, now)
            }
        }
        applyOverrideLocked()
    }

    private fun shouldPreferLocked(cur: MemberState, best: MemberState, now: Long): Boolean {
        val bestScore = best.score(now) ?: return false
        val grace = now - graceStart < STARTUP_GRACE_MS
        val curScore = cur.score(now)
        if (curScore == null) {
            // The current pick was a guess that has not been measured
            // yet. Give its own first probe the chance to answer
            // before trading it for whoever answered first.
            if (cur.probing && now - cur.probeStarted < tuning.probeTimeoutSec.coerceIn(2, 20) * 1000L) {
                return false
            }
            return true
        }
        if (best.delays.size < 2 && !grace) return false
        val ratio = tuning.switchMarginPercent.coerceIn(5, 90) / 100.0
        if (bestScore > curScore * (1 - ratio)) return false
        if (curScore - bestScore < 60.0) return false
        if (!grace && now - lastSwitch < 60_000L) return false
        return true
    }

    private fun bestAliveLocked(now: Long): MemberState? {
        var best: MemberState? = null
        var bestScore = Double.POSITIVE_INFINITY
        for (m in members) {
            if (m.state != Health.Alive) continue
            val s = m.score(now) ?: continue
            if (s < bestScore || (s == bestScore && best != null && m.order < best.order)) {
                best = m
                bestScore = s
            }
        }
        return best
    }

    private fun firstUsableLocked(except: MemberState?): MemberState? {
        for (m in members) {
            if (m != except && m.state != Health.Dead) return m
        }
        var pick: MemberState? = null
        for (m in members) {
            if (m == except) continue
            if (pick == null || m.lastSuccessAt > pick.lastSuccessAt) pick = m
        }
        return pick
    }

    private data class Ranked(val m: MemberState, val tier: Int, val score: Double)

    private fun alternativesLocked(now: Long, sel: MemberState?): List<MemberState> {
        val list = ArrayList<Ranked>()
        for (m in members) {
            if (m == sel) continue
            val s = m.score(now)
            when {
                m.state == Health.Alive && s != null -> list.add(Ranked(m, 0, s))
                m.state == Health.Alive || m.state == Health.Unknown ->
                    list.add(Ranked(m, 1, m.order.toDouble()))
                m.state == Health.Suspect -> list.add(Ranked(m, 2, s ?: 0.0))
            }
        }
        if (list.isEmpty()) {
            for (m in members) {
                if (m != sel) list.add(Ranked(m, 3, -m.lastSuccessAt.toDouble()))
            }
        }
        list.sortWith(compareBy<Ranked> { it.tier }.thenBy { it.score })
        return list.map { it.m }
    }

    private fun isStandbyLocked(m: MemberState, now: Long): Boolean {
        if (m.tag == selectedTag || m.state == Health.Dead) return false
        val sel = members.firstOrNull { it.tag == selectedTag }
        val alts = alternativesLocked(now, sel)
        for (i in alts.indices) {
            if (i >= STANDBY_COUNT) break
            if (alts[i] == m) return true
        }
        return false
    }

    private fun setSelectedLocked(m: MemberState?, reason: Reason, now: Long) {
        if (m == null || m.tag == selectedTag) return
        val from = selectedTag ?: ""
        var r = reason
        if (r == Reason.Failover && from.isEmpty()) r = Reason.Startup
        selectedTag = m.tag
        lastSwitch = now
        switches++
        events.add(Event(from = from, to = m.tag, reason = r.name.lowercase(), atMs = now))
        if (events.size > EVENTS_KEPT) events.removeFirst()
        // A change of selection changes who counts as standby, so
        // bring the new neighbours forward.
        m.nextProbeAt = minOf(m.nextProbeAt, now + activeIntervalMs())
    }

    private fun applyOverrideLocked() {
        val tag = selectedTag ?: return
        if (probesUnavailable) return
        runCatching { XrayController.setOutboundSelectorOverride("proxy", tag) }
            .onFailure { AppLog.e("AutoSelect", "selector override failed for $tag", it) }
    }

    // ---- Status publishing ----

    private fun publishLocked(now: Long) {
        val current = _session.value ?: return
        val connections = XrayController.activeConnectionsByTag()
        val status = Status(
            tag = "proxy",
            selected = selectedTag ?: "",
            pinned = pinnedTag,
            state = phaseLocked(now),
            switches = switches,
            events = events.toList(),
            members = members.map { m ->
                Member(
                    tag = m.tag,
                    state = m.state.name.lowercase(),
                    delayMs = m.typicalDelayMs(),
                    lastDelayMs = m.lastDelayMs,
                    jitterMs = m.jitterMs(),
                    samples = m.delays.size,
                    score = m.score(now)?.let { kotlin.math.round(it).toDouble() } ?: -1.0,
                    failRatio = kotlin.math.round(m.failRatio(now) * 100) / 100.0,
                    connections = connections[m.tag] ?: 0,
                    lastProbeAgoMs = if (m.lastProbeAt == 0L) -1 else now - m.lastProbeAt,
                    lastSuccessAgoMs = if (m.lastSuccessAt == 0L) -1 else now - m.lastSuccessAt,
                    lastError = m.lastError,
                )
            },
        )
        _session.value = current.copy(status = status)
    }

    private fun phaseLocked(now: Long): String {
        if (idle) return "idle"
        if (selectedTag == null) return "starting"
        if (allDownLocked()) {
            if (now - graceStart < STARTUP_GRACE_MS) {
                for (m in members) {
                    if (m.state == Health.Unknown) return "starting"
                }
            }
            return "down"
        }
        val sel = members.firstOrNull { it.tag == selectedTag }
        if (sel != null && (sel.state == Health.Suspect || sel.state == Health.Dead)) {
            return "degraded"
        }
        if (sel != null && sel.score(now) == null && now - graceStart < STARTUP_GRACE_MS) {
            return "starting"
        }
        return "ok"
    }

    private fun activeIntervalMs(): Long =
        tuning.activeIntervalSec.coerceIn(10, 600) * 1000L

    private fun sweepIntervalMs(): Long =
        tuning.sweepIntervalMin.coerceIn(1, 120) * 60_000L

    private fun jittered(d: Long): Long {
        val delta = ((Math.random() * 0.2 - 0.1) * d).toLong()
        return max(0L, d + delta)
    }

    /** One member's learned state, mirroring the fork's member struct. */
    private class MemberState(val tag: String, val order: Int) {
        var state: Health = Health.Unknown
        val delays = ArrayDeque<Long>()
        var lastDelayMs: Long = -1
        var lastProbeAt: Long = 0L
        var lastProbeOkAt: Long = 0L
        var probeStarted: Long = 0L
        var probing: Boolean = false
        var nextProbeAt: Long = 0L
        var lastSuccessAt: Long = 0L
        var lastPassiveOkAt: Long = 0L
        var lastBytesAt: Long = 0L
        var lastBytesTotal: Long = 0L
        var failStreak: Int = 0
        var probeFailStreak: Int = 0
        val recentFailures = ArrayDeque<Long>()
        val outcomes = ArrayDeque<OutcomeRecord>()
        var lastError: String? = null
        var lastHealthFailures: Long = -1L

        fun addDelay(d: Long) {
            lastDelayMs = d
            delays.addLast(d)
            if (delays.size > DELAY_SAMPLES) delays.removeFirst()
        }

        fun pushOutcome(now: Long, weight: Double) {
            outcomes.addLast(OutcomeRecord(now, weight))
            if (outcomes.size > OUTCOME_SAMPLES) outcomes.removeFirst()
        }

        fun noteHardFailure(now: Long): Int {
            val kept = recentFailures.filter { now - it < FAILURE_WINDOW_MS }
            recentFailures.clear()
            recentFailures.addAll(kept)
            recentFailures.addLast(now)
            return recentFailures.size
        }

        fun failRatio(now: Long): Double {
            var total = 0.0
            var bad = 0.0
            for (o in outcomes) {
                if (now - o.at > OUTCOME_LIFETIME_MS) continue
                total++
                bad += o.weight
            }
            if (total == 0.0) return 0.0
            return bad / max(total, 4.0)
        }

        fun typicalDelayMs(): Long {
            if (delays.isEmpty()) return -1
            return medianMs(delays).toLong()
        }

        fun jitterMs(): Long {
            if (delays.size < 2) return 0
            val med = medianMs(delays)
            return meanAbsDevMs(delays, med).toLong()
        }

        /** The expected cost, in ms, of the next connection; null when unranked. */
        fun score(now: Long): Double? {
            if (state == Health.Dead || delays.isEmpty()) return null
            val med = medianMs(delays)
            var s = med + 0.5 * meanAbsDevMs(delays, med)
            s += 800 * failRatio(now)
            if (state == Health.Suspect) s += 1500
            var fresh = lastProbeOkAt
            if (lastPassiveOkAt > fresh) fresh = lastPassiveOkAt
            if (lastBytesAt > fresh) fresh = lastBytesAt
            if (now - fresh > STALE_AFTER_MS) s += 150
            return s
        }
    }

    private data class OutcomeRecord(val at: Long, val weight: Double)

    private fun medianMs(values: Collection<Long>): Double {
        val sorted = values.map { it.toDouble() }.sorted()
        val n = sorted.size
        if (n == 0) return 0.0
        return if (n % 2 == 1) sorted[n / 2] else (sorted[n / 2 - 1] + sorted[n / 2]) / 2
    }

    private fun meanAbsDevMs(values: Collection<Long>, center: Double): Double {
        if (values.isEmpty()) return 0.0
        var sum = 0.0
        for (v in values) sum += abs(v.toDouble() - center)
        return sum / values.size
    }

    data class Status(
        val tag: String = "",
        val selected: String = "",
        val pinned: String? = null,
        val state: String = "starting",
        val switches: Int = 0,
        val events: List<Event> = emptyList(),
        val members: List<Member> = emptyList(),
    ) {
        val phase: Phase get() = Phase.of(state)

        fun member(tag: String): Member? = members.firstOrNull { it.tag == tag }
    }

    data class Event(
        val from: String = "",
        val to: String = "",
        val reason: String = "",
        val atMs: Long = 0,
    ) {
        val kind: Reason get() = Reason.of(reason)
    }

    data class Member(
        val tag: String = "",
        val state: String = "unknown",
        val delayMs: Long = -1,
        val lastDelayMs: Long = -1,
        val jitterMs: Long = 0,
        val samples: Int = 0,
        val score: Double = -1.0,
        val failRatio: Double = 0.0,
        val connections: Int = 0,
        val lastProbeAgoMs: Long = -1,
        val lastSuccessAgoMs: Long = -1,
        val lastError: String? = null,
    ) {
        val health: Health get() = Health.of(state)
    }

    enum class Phase {
        Starting, Ok, Degraded, Down, Idle;

        companion object {
            fun of(s: String) = when (s) {
                "ok" -> Ok
                "degraded" -> Degraded
                "down" -> Down
                "idle" -> Idle
                else -> Starting
            }
        }
    }

    enum class Health {
        Unknown, Alive, Suspect, Dead;

        companion object {
            fun of(s: String) = when (s) {
                "alive" -> Alive
                "suspect" -> Suspect
                "dead" -> Dead
                else -> Unknown
            }
        }
    }

    enum class Reason {
        Startup, Failover, Faster, Pinned, Recovered;

        companion object {
            fun of(s: String) = when (s) {
                "failover" -> Failover
                "faster" -> Faster
                "pinned" -> Pinned
                "recovered" -> Recovered
                else -> Startup
            }
        }
    }
}
