package com.amyrmo.damavand.lite

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/**
 * Auto-select (DMcore) — a thin status reader, exactly like
 * ZedSecure's core/AutoSelect.kt. The policy (probe schedule,
 * scoring, switch hysteresis, failover) lives inside DMcore's
 * `autoselect` outbound, ported from the upstream autoselect implementation
 * `proxy/autoselect`; this object only polls the core's status JSON,
 * tracks the selected member and switch history for the UI, pins a
 * member on request, and reports network changes.
 *
 * Auto is a SELECTABLE server, not a toggle: one pseudo-profile per
 * scope — "auto:all" (every config), "auto:sub:<subscription id>"
 * (one subscription), "auto:manual" (hand-added configs). Tapping it
 * selects it; the ring connects through it.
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
    // 1.0.23 (speed-drop switch): when the live throughput stays
    // below speedDropThresholdKbps for speedDropWindowSec, the
    // service pins the best healthy member — a silent switch with
    // no disconnect. Only Auto sessions; manual never switches.
    val speedDropEnabled: Boolean = true,
    val speedDropThresholdKbps: Int = 100,
    val speedDropWindowSec: Int = 10,
    // 1.0.28 (audit #259): absolute delay ceiling for the pick —
    // a selected member slower than this is degraded, however
    // much better relatively than its peers (the old switchRatio
    // alone lets Auto sit on a ~1500 ms pick). Emitted into the
    // group settings by DMcoreConfig.buildAutoSelect; the service's
    // speed-drop candidate must also be under it (service file).
    val maxPickDelayMs: Int = 1000,
)

object AutoSelect {
    var supportsPinning: Boolean = true

    // Settings shows the effective probe URL when the stored override
    // is blank (the row looked empty).
    internal const val DEFAULT_PROBE_URL = "https://www.gstatic.com/generate_204"

    private const val GROUP_TAG = "proxy"

    data class Session(
        val profileId: String,
        val memberProfiles: Map<String, String>,
        val status: Status? = null,
        /** The remembered pick, already in the config's group settings. */
        val initialTag: String? = null,
        /** The tuning the config was built with (for the degraded flag). */
        val tuning: AutoSelectTuning = AutoSelectTuning(),
    ) {
        val selectedProfileId: String? get() = status?.selected?.let { memberProfiles[it] }

        val exitGeneration: Int get() = ((status?.switches ?: 0) - 1).coerceAtLeast(0)
    }

    fun exitGeneration(): Int = _session.value?.exitGeneration ?: 0

    private val _session = MutableStateFlow<Session?>(null)
    val session: StateFlow<Session?> = _session.asStateFlow()

    /** Last server switch caused by a sustained speed drop (Settings UI). */
    data class SpeedDropSwitch(val from: String, val to: String, val atMs: Long)

    private val _speedDropLastSwitch = MutableStateFlow<SpeedDropSwitch?>(null)
    val speedDropLastSwitch: StateFlow<SpeedDropSwitch?> = _speedDropLastSwitch.asStateFlow()

    fun noteSpeedDropSwitch(from: String, to: String) {
        _speedDropLastSwitch.value = SpeedDropSwitch(from, to, System.currentTimeMillis())
    }

    @Volatile
    private var pending: Session? = null

    // 1.0.20 (audit): activate/end/poll race — end() between
    // poll()'s read and its write re-published the just-ended
    // session. All session publishes go through this lock, and
    // poll() only writes back when the session is still the one
    // it read.
    private val sessionLock = Any()

    fun prepare(
        profileId: String,
        memberProfiles: Map<String, String>,
        tuning: AutoSelectTuning = AutoSelectTuning(),
        initialTag: String? = null,
    ) {
        // Tuning and the remembered pick already went into the config
        // (DMcoreConfig.buildAutoSelect); the reader keeps the tuning
        // too, for the degraded flag (audit #259).
        pending = Session(profileId, memberProfiles, null, initialTag, tuning)
    }

    fun clearPrepared() {
        pending = null
    }

    fun activate(): Boolean {
        synchronized(sessionLock) {
            val next = pending ?: return false
            pending = null
            _session.value = next
            return true
        }
    }

    fun end() {
        synchronized(sessionLock) {
            _session.value = null
            // 1.0.20: a stale pending session survived end() and could
            // be activated by the NEXT connect (wrong members/initial
            // tag) when prepare() failed before running.
            pending = null
            seenEventCounts = emptyMap()
        }
    }

    /**
     * One poll tick (called ~every second by the service poller):
     * read the core's status, publish it, and return the switch
     * events since the last poll, for the log + notification.
     */
    fun poll(): List<Event> {
        val current = _session.value ?: return emptyList()
        if (!DMcoreController.isRunning) return emptyList()
        val rawStatus = DMcoreController.autoselectStatusJson()
        val status = parse(rawStatus)
            .firstOrNull { it.tag == GROUP_TAG }
            // The ago fields change every poll; zero them so an
            // unchanged status does not republish (ZedSecure parity).
            ?.let { s ->
                s.copy(members = s.members.map {
                    it.copy(lastProbeAgoMs = -1, lastSuccessAgoMs = -1)
                })
            }
            ?: run {
                // 1.0.20 (audit): a status with no "proxy" group
                // used to leave the session frozen on the previous
                // member with nothing logged. Say so, instead of
                // silently showing the wrong exit.
                if (!rawStatus.isNullOrBlank()) {
                    AppLog.w("AutoSelect", "autoselect status has no proxy group")
                }
                return emptyList()
            }
        val previous = current.status
        // 1.0.20 (audit): a core tag the session does not know used
        // to leave the displayed exit frozen with nothing logged.
        if (status.selected.isNotBlank() && status.selected !in current.memberProfiles) {
            AppLog.w("AutoSelect", "autoselect selected unknown tag: ${status.selected}")
        }
        // 1.0.20 (audit): only publish when this session is still
        // live — end() between the read above and this write used
        // to resurrect the ended session in the UI.
        // 1.0.28 (audit #259): the selected member is degraded when
        // its live delay is over the tuning ceiling — the core
        // reports no such flag, so the reader computes it from the
        // selected member's delay (delayMs, else the last measured
        // one) and publishes it on the status payload.
        val degraded = run {
            val selected = status.members.firstOrNull { it.tag == status.selected } ?: return@run false
            val delay = selected.delayMs.takeIf { it > 0 } ?: selected.lastDelayMs
            delay > 0 && delay > current.tuning.maxPickDelayMs
        }
        val enriched = status.copy(degraded = degraded)
        if (enriched != previous) {
            synchronized(sessionLock) {
                if (_session.value === current) _session.value = current.copy(status = enriched)
            }
        }
        // The core just started, so its events ARE this session's —
        // the startup pick included. The old baseline seeded the
        // keys and returned nothing, so the pick never reached the
        // log. Report them once, then dedup by identity below.
        if (previous == null) {
            seenEventCounts = enriched.events.groupingBy { it.key }.eachCount()
            return enriched.events
        }
        // 1.0.25 (failover-storm log spam): the core keeps only the last
        // 16 events, so the old index-keyed dedup ("key#index") re-reported
        // the whole window on every new event — the index of every surviving
        // event shifts when the oldest drains out, so one genuine switch
        // arrived as ~16 log lines and the notification/pick bookkeeping
        // re-ran each time. Count occurrences per key instead: an event is
        // fresh only when this poll holds more copies of its key than the
        // last poll did. That keeps the 1.0.20 property (two genuine
        // switches with the same endpoints in the same millisecond both
        // report, as count 2 > seen 1) without re-reporting history.
        val running = mutableMapOf<String, Int>()
        val fresh = enriched.events.filter { e ->
            val n = (running[e.key] ?: 0) + 1
            running[e.key] = n
            n > (seenEventCounts[e.key] ?: 0)
        }
        seenEventCounts = enriched.events.groupingBy { it.key }.eachCount()
        return fresh
    }

    // 1.0.20: the set of switch events already reported, counted by
    // identity (atMs + from + to + reason) — see poll(). 1.0.25: counts,
    // not an index-keyed set, so a shifting event window never re-reports.
    @Volatile
    private var seenEventCounts: Map<String, Int> = emptyMap()

    /** Pin every new connection onto one member; "" returns to automatic selection. */
    fun pin(memberTag: String): Boolean {
        // 1.0.20 (audit): pin used to fire unconditionally and
        // discard the result — with no Auto session (or after the
        // core died) it silently did nothing while the UI showed a
        // pinned state, and in a manual session the plain "proxy"
        // outbound is not an autoselect group at all. Refuse
        // unless an Auto session is live.
        if (_session.value == null || !DMcoreController.isRunning) return false
        // 1.0.20: no poll() here — the old call advanced the event
        // baseline past the pin's own switch event, so pinning never
        // logged its switch. The service poller picks it up ~1 s later.
        return DMcoreController.autoselectPin(GROUP_TAG, memberTag)
    }

    /** The network changed: the core re-measures every member now. */
    fun networkChanged() {
        // 1.0.20 (audit): fire-and-forget with no session check —
        // a report with no core running vanished silently. Only
        // report into a live Auto session.
        if (_session.value == null || !DMcoreController.isRunning) return
        DMcoreController.autoselectNetworkChanged()
    }

    /**
     * Tunnel-probe evidence from the service poller. The core already
     * records every real dial outcome itself, so there is nothing to
     * feed it; the service's own traffic gate still uses the probe.
     */
    fun noteTunnelProbe(success: Boolean) = Unit

    fun parse(raw: String?): List<Status> {
        if (raw.isNullOrBlank()) return emptyList()
        // 1.0.20: one bad element used to kill the whole parse (the
        // UI then showed a stale status until the next clean poll);
        // bad elements are now skipped individually.
        return runCatching {
            val array = JSONArray(raw)
            buildList {
                for (i in 0 until array.length()) {
                    runCatching { parseStatus(array.getJSONObject(i)) }.onSuccess { add(it) }
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun parseStatus(obj: JSONObject): Status = Status(
        tag = obj.optString("tag"),
        selected = obj.optString("selected"),
        pinned = obj.optString("pinned").ifEmpty { null },
        state = obj.optString("state", "starting"),
        switches = obj.optInt("switches"),
        events = obj.optJSONArray("events")?.let { events ->
            buildList {
                for (i in 0 until events.length()) {
                    runCatching {
                        val e = events.getJSONObject(i)
                        Event(
                            from = e.optString("from"),
                            to = e.optString("to"),
                            reason = e.optString("reason"),
                            atMs = e.optLong("atMs"),
                        )
                    }.onSuccess { add(it) }
                }
            }
        } ?: emptyList(),
        members = obj.optJSONArray("members")?.let { members ->
            buildList {
                for (i in 0 until members.length()) {
                    runCatching {
                        val m = members.getJSONObject(i)
                Member(
                    tag = m.optString("tag"),
                    state = m.optString("state", "unknown"),
                    delayMs = m.optLong("delayMs", -1),
                    lastDelayMs = m.optLong("lastDelayMs", -1),
                    jitterMs = m.optLong("jitterMs"),
                    samples = m.optInt("samples"),
                    score = m.optDouble("score", -1.0),
                    failRatio = m.optDouble("failRatio"),
                    connections = m.optInt("connections"),
                    lastProbeAgoMs = m.optLong("lastProbeAgoMs", -1),
                    lastSuccessAgoMs = m.optLong("lastSuccessAgoMs", -1),
                    lastError = m.optString("lastError").ifEmpty { null },
                )
                    }.onSuccess { add(it) }
                }
            }
        } ?: emptyList(),
    )

    data class Status(
        val tag: String = "",
        val selected: String = "",
        val pinned: String? = null,
        val state: String = "starting",
        val switches: Int = 0,
        val events: List<Event> = emptyList(),
        val members: List<Member> = emptyList(),
        /** 1.0.28 (audit #259): the selected member's delay is over tuning.maxPickDelayMs. Set by poll(), not the core. */
        val degraded: Boolean = false,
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
        /** Identity key for poll dedup (see poll()). */
        val key: String get() = "$atMs|$from|$to|$reason"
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
