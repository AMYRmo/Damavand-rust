package com.amyrmo.damavand.lite.ui

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.net.VpnService
import android.os.Build
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.amyrmo.damavand.lite.AppLog
import com.amyrmo.damavand.lite.AppNotificationManager
import com.amyrmo.damavand.lite.AutoSelect
import com.amyrmo.damavand.lite.AutoSelectIds
import com.amyrmo.damavand.lite.DnsLeakCheck
import com.amyrmo.damavand.lite.SpeedTest
import com.amyrmo.damavand.lite.aether.AetherArgs
import com.amyrmo.damavand.lite.aether.AetherDelayTester
import com.amyrmo.damavand.lite.aether.AetherEngine
import com.amyrmo.damavand.lite.aether.AetherIdentity
import com.amyrmo.damavand.lite.aether.AetherIdentityManager
import com.amyrmo.damavand.lite.aether.AetherKey
import com.amyrmo.damavand.lite.aether.AetherKeys
import com.amyrmo.damavand.lite.aether.AetherKeysSettings
import com.amyrmo.damavand.lite.aether.AetherSettings
import com.amyrmo.damavand.lite.aether.PsiphonServerList
import com.amyrmo.damavand.lite.BackupManager
import com.amyrmo.damavand.lite.DnsScanner
import com.amyrmo.damavand.lite.GeoDownloader
import com.amyrmo.damavand.lite.GeoDownloader.Companion.GeoSource
import com.amyrmo.damavand.lite.HotspotShare
import com.amyrmo.damavand.lite.LiteVpnService
import com.amyrmo.damavand.lite.LoopbackSocksAuth
import com.amyrmo.damavand.lite.LocaleHelper
import com.amyrmo.damavand.lite.PingTester
import com.amyrmo.damavand.lite.Profile
import com.amyrmo.damavand.lite.Chain
import com.amyrmo.damavand.lite.ProfileRepository
import com.amyrmo.damavand.lite.R
import com.amyrmo.damavand.lite.RoutingRule
import com.amyrmo.damavand.lite.SubscriptionPreset
import com.amyrmo.damavand.lite.SubscriptionSchedule
import com.amyrmo.damavand.lite.RoutingStore
import com.amyrmo.damavand.lite.RulesetImporter
import com.amyrmo.damavand.lite.SettingsStore
import com.amyrmo.damavand.lite.WebDavBackup
import com.amyrmo.damavand.lite.Subscription
import com.amyrmo.damavand.lite.DMcoreConfig
import com.amyrmo.damavand.lite.DMcoreController
import com.amyrmo.damavand.lite.ui.screens.SortMode
import com.amyrmo.damavand.lite.ui.theme.AccentPalettes
import com.amyrmo.damavand.lite.ui.theme.LiteColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/** Connection states (design spec §4). */
enum class ConnState { DISCONNECTED, CONNECTING, CONNECTED, ERROR }

data class ConnectionUiState(
    val state: ConnState = ConnState.DISCONNECTED,
    val detail: String = "",
    val location: String = "",
    val countryCode: String = "",
    // 3.2.21 (Damavand ConnectionInfoPill): the exit IP + ISP of
    // the connected tunnel, from the service's fetchLocation.
    val ip: String = "",
    val isp: String = "",
    val pingMs: Long = -1,
    val downSpeed: Long = 0,
    val upSpeed: Long = 0,
    val totalDown: Long = 0,
    val totalUp: Long = 0,
    // 1.0.20 (audit): the connected identity — which profile (or
    // Auto entry) traffic actually exits through, as the service
    // broadcasts it. Without it the UI could show one server as
    // selected while traffic exited through another, with no way
    // to tell which was live.
    val connectedProfileId: String? = null,
    val connectedProfileName: String? = null,
    val connectedAutoId: String? = null,
    // 1.0.1.9 (Portal): seconds since this CONNECTED session started
    // (the door timer); 0 while disconnected.
    val elapsedSeconds: Int = 0,
)

/**
 * LiteViewModel — the single state holder for all four Summit tabs.
 * It owns the service broadcasts, the profile list, the settings, the
 * geo download state and the 60-second live chart buffer.
 */
/** Stats range (3.2.29): Today / This week / This month. `days` is the
 * rolling window size — Today is 1 day, Week is the last 7 days,
 * Month is the last 30 days. Nothing older than 30 days is stored. */
enum class StatsRange(val days: Int) { TODAY(1), WEEK(7), MONTH(30) }

/** A subscription error shown under its card: a string plus an
 *  optional number (the HTTP status, 1.0.1.2 #111). */
data class SubError(val resId: Int, val arg: Int? = null)

/** Bytes kept free below the measured path MTU for the proxy's own
 * encapsulation of relayed UDP (IPv4/UDP + QUIC/WireGuard-class framing). */
private const val MTU_ENCAP_ALLOWANCE = 80

/** Speed test phases (Wave B, items 2 + 9). */
enum class SpeedTestPhase { LATENCY, DOWNLOAD, UPLOAD }

/** In-tunnel speed test state (Wave B, items 2 + 9). */
sealed interface SpeedTestState {
    data object Idle : SpeedTestState
    data class Running(val phase: SpeedTestPhase, val downBytesPerSec: Long, val upBytesPerSec: Long) : SpeedTestState
    data class Done(val downBytesPerSec: Long, val upBytesPerSec: Long, val pingMs: Long) : SpeedTestState
    data object Failed : SpeedTestState
}

/** DNS leak check verdict (Wave B, item 9). */
enum class DnsLeakVerdict { NO_LEAK, LEAK, UNKNOWN }

/** DNS leak check state (Wave B, item 9). */
sealed interface DnsLeakState {
    data object Idle : DnsLeakState
    data object Running : DnsLeakState
    data class Done(val exitIp: String, val tunnelResolverIp: String?, val systemResolverIp: String?, val verdict: DnsLeakVerdict) : DnsLeakState
    data object Failed : DnsLeakState
}

class LiteViewModel(app: Application) : AndroidViewModel(app) {

    private val context: Context get() = getApplication<Application>().applicationContext
    // Status/error text in the in-app language, not the system one.
    private val strings: Context get() = LocaleHelper.localized(context)
    private val repo = ProfileRepository(context)
    private val settings = SettingsStore(context)
    private val routingStore = RoutingStore(context)
    private val geo = GeoDownloader(context)

    // ---- connection ----
    private val _connection = MutableStateFlow(ConnectionUiState())
    val connection: StateFlow<ConnectionUiState> = _connection.asStateFlow()

    // ---- profiles ----
    private val _profiles = MutableStateFlow<List<Profile>>(emptyList())
    val profiles: StateFlow<List<Profile>> = _profiles.asStateFlow()

    private val _selectedId = MutableStateFlow<String?>(null)
    val selectedId: StateFlow<String?> = _selectedId.asStateFlow()

    /** The single fastest profile by last test (lowest ping > 0).
     * 1.0.20 (audit UI-27): Aether profiles never join — they have no
     * ping and no server to test, so a stale fastest pick used to hand
     * an Aether link to the DMcore path. */
    val fastestProfile: Profile?
        get() = _profiles.value.filter { !it.isAether && it.lastPingMs > 0 }.minByOrNull { it.lastPingMs }

    val selectedProfile: Profile?
        get() {
            // A chain or Auto selection is not a profile selection.
            if (_selectedId.value?.startsWith("chain:") == true) return null
            if (AutoSelectIds.isAuto(_selectedId.value)) return null
            return _profiles.value.firstOrNull { it.id == _selectedId.value }
            // 1.0.4 (C-3): the old fallback returned the FIRST profile
            // when the id was not found, so the home card showed — and
            // a connect used — a server the user never picked. No
            // selection is better than the wrong one.
        }

    /** The selected Auto entry ("auto:all" / "auto:sub:<url>" / "auto:manual"), if any. */
    val selectedAutoId: String?
        get() = _selectedId.value?.takeIf { AutoSelectIds.isAuto(it) }

    /** The live Auto session (the core's measured members + switches). */
    val autoSession: StateFlow<AutoSelect.Session?> = AutoSelect.session

    fun selectAuto(id: String) {
        _selectedId.value = id
        viewModelScope.launch { settings.setSelectedProfileId(id) }
    }

    /** Pin one Auto member as the exit ("" = back to automatic). */
    fun pinAutoMember(tag: String) {
        viewModelScope.launch(Dispatchers.IO) {
            // 1.0.20 (audit): AutoSelect.pin returns false with no
            // live Auto session (or a dead core) — the old call
            // discarded it, so the UI could show a pinned state the
            // core never applied. Only pin into a live session.
            if (AutoSelect.session.value == null) {
                AppLog.w("LiteViewModel", "pin ignored: no live Auto session")
                return@launch
            }
            if (!AutoSelect.pin(tag)) {
                AppLog.w("LiteViewModel", "pin failed: core not running")
            }
        }
    }

    fun unpinAutoMember() {
        viewModelScope.launch(Dispatchers.IO) {
            if (AutoSelect.session.value == null) return@launch
            AutoSelect.pin("")
        }
    }

    // ---- chains (3.0.0, PattNG PROXYCHAIN) ----
    private val _chains = MutableStateFlow<List<Chain>>(emptyList())
    val chains: StateFlow<List<Chain>> = _chains.asStateFlow()

    /** The selected chain, when the selection is "chain:<id>". */
    val selectedChain: Chain?
        get() {
            val raw = _selectedId.value ?: return null
            if (!raw.startsWith("chain:")) return null
            val id = raw.removePrefix("chain:")
            return _chains.value.firstOrNull { it.id == id }
        }

    fun refreshChains() {
        _chains.value = repo.loadChains()
    }

    /** Profiles picked for a new chain, in tap order (entry first, exit last). */
    private val _chainPick = MutableStateFlow<List<String>>(emptyList())
    val chainPick: StateFlow<List<String>> = _chainPick.asStateFlow()

    fun toggleChainPick(id: String) {
        _chainPick.update { pick ->
            if (id in pick) pick - id else pick + id
        }
    }

    fun cancelChainPick() {
        _chainPick.value = emptyList()
    }

    /** Servers tab search + sort, kept across tab switches. */
    val serversSearchQuery = mutableStateOf("")
    internal val serversSortMode = mutableStateOf(SortMode.FASTEST)

    fun createChainFromPick() {
        val pick = _chainPick.value
        if (pick.size < 2) return
        viewModelScope.launch(Dispatchers.IO) {
            repo.addChain(pick)
            withContext(Dispatchers.Main) {
                _chainPick.value = emptyList()
                refreshChains()
            }
        }
    }

    // ---- settings ----
    val killSwitch = settings.killSwitch
    val autoConnect = settings.autoConnect
    val batterySaver = settings.batterySaver
    val subAutoUpdate = settings.subAutoUpdate
    val subUpdateIntervalHours = settings.subUpdateIntervalHours
    // 3.1.0 (PattNG): connection settings.
    val testUrl = settings.testUrl
    val mux = settings.mux
    val sniffing = settings.sniffing
    val fragment = settings.fragment
    val dnsServers = settings.dnsServers
    // 1.0.5 (ZedSecure): the "custom" mode is gone from the picker —
    // a stored "custom" behaves like bypass_lan (custom rules now
    // apply in every mode), so it reads back as bypass_lan.
    val routingMode = settings.routingMode.map {
        if (it == "custom") "bypass_lan" else it
    }
    val blockAds = settings.blockAds
    // 3.2.0 (PattNG parity).
    val socksPort = settings.socksPort
    val socksUser = settings.socksUser
    val socksPass = settings.socksPass
    // Wave B (1.0.31): WebDAV backup target.
    val webdavUrl = settings.webdavUrl
    val webdavUser = settings.webdavUser
    val webdavPass = settings.webdavPass
    val socksUdp = settings.socksUdp
    val socksShareLan = settings.socksShareLan
    val socksDynamicPort = settings.socksDynamicPort
    val mtu = settings.mtu
    val ifaceAddr = settings.ifaceAddr
    val httpProxy = settings.httpProxy
    val fakeDns = settings.fakeDns
    val localDns = settings.localDns
    val routeOnly = settings.routeOnly
    val coreLogLevel = settings.coreLogLevel
    val domainStrategy = settings.domainStrategy
    val muxConcurrency = settings.muxConcurrency
    val muxXudpConcurrency = settings.muxXudpConcurrency
    val muxXudpQuic = settings.muxXudpQuic
    val domesticDns = settings.domesticDns
    val dnsHosts = settings.dnsHosts
    val realPingConcurrency = settings.realPingConcurrency
    val ipApiUrl = settings.ipApiUrl
    val proxyOnly = settings.proxyOnly
    // 3.2.10 (PattNG root mode).
    val rootMode = settings.rootMode
    val rootLanShare = settings.rootLanShare
    // 3.2.11 (PattNG full parity): IPv6 + prefer-IPv6 + Aether listen port.
    val ipv6Enabled = settings.ipv6Enabled
    val preferIpv6 = settings.preferIpv6
    val aetherListenPort = settings.aetherListenPort
    // 3.2.11 (PattNG full parity): the WARP keys page's state — its
    // settings (loaded from SettingsStore), the keys in use, the log of
    // the renewal run, and whether one is running.
    private val _aetherKeysSettings = MutableStateFlow(AetherKeysSettings())
    val aetherKeysSettings = _aetherKeysSettings.asStateFlow()
    private val _aetherKeysLog = MutableStateFlow<List<String>>(emptyList())
    val aetherKeysLog = _aetherKeysLog.asStateFlow()
    private val _aetherKeysRenewing = MutableStateFlow(false)
    val aetherKeysRenewing = _aetherKeysRenewing.asStateFlow()
    private val _aetherKeysNotice = MutableStateFlow<String?>(null)
    val aetherKeysNotice = _aetherKeysNotice.asStateFlow()
    private val _aetherKeysCoreAvailable = MutableStateFlow(true)
    val aetherKeysCoreAvailable = _aetherKeysCoreAvailable.asStateFlow()
    // 3.2.25 (PattNG ServerAetherViewModel.psiphonRegions): the Exit
    // country list — regions the bundled Psiphon list offers plus
    // what the core last reported, loaded on IO when the Aether
    // editor opens (the unpack + entry parse are file work).
    private val _psiphonRegions = MutableStateFlow<List<String>>(emptyList())
    val psiphonRegions = _psiphonRegions.asStateFlow()

    fun loadPsiphonRegions() {
        viewModelScope.launch(Dispatchers.IO) {
            // 1.0.1.2 (#66): the regions come from the filesDir copy
            // of the bundled Psiphon list, which used to exist only
            // after a connect (ensurePsiphonList runs in isReady) — a
            // fresh install saw only "Any country". Make the copy now
            // so the editor shows the bundled list's regions before
            // the first connect.
            geo.ensurePsiphonList()
            _psiphonRegions.value = PsiphonServerList.psiphonRegions(context)
        }
    }
    private var aetherKeysRenewJob: Job? = null
    /** The identity of each key file as the log last showed it. */
    private val aetherKeysShown = mutableMapOf<String, AetherIdentity?>()
    val showSpeedNotif = settings.showSpeedNotif
    val confirmDelete = settings.confirmDelete
    val showAllGroups = settings.showAllGroups
    // 3.2.7 (PattNG): two-column server list.
    val doubleColumn = settings.doubleColumn
    // 3.2.0: app language — "auto" (system), "fa" or "en".
    val language = settings.language
    // 3.2.5: day/night theme — "system", "dark" or "light".
    val themeMode = settings.themeMode
    // 3.2.8 (Auto): the selected group (Servers tab ↔ Home, shared so
    // fastest-connect tests that group's configs), + Auto tuning.
    val selectedGroupKey: StateFlow<String?> =
        settings.selectedGroup.stateIn(viewModelScope, SharingStarted.Eagerly, null)
    val autoProbeUrl = settings.autoProbeUrl
    val autoCheckSeconds = settings.autoCheckSeconds
    val autoSweepMinutes = settings.autoSweepMinutes
    val autoSwitchMargin = settings.autoSwitchMargin
    val autoRetry = settings.autoRetry
    // Wave B item 6: countries whose servers never join an Auto group.
    val autoExcludedCountries = settings.autoExcludedCountries
    // 1.0.23 (speed-drop switch): live-throughput switch settings +
    // the last switch it caused (from AutoSelect, same process).
    val autoSpeedDrop = settings.autoSpeedDrop
    val autoSpeedDropKbps = settings.autoSpeedDropKbps
    val autoSpeedDropSeconds = settings.autoSpeedDropSeconds
    val speedDropLastSwitch = AutoSelect.speedDropLastSwitch
    // 1.0.23 (hotspot sharing): refreshed on demand from Settings.
    private val _hotspotInfo = MutableStateFlow<HotspotShare.Info?>(null)
    val hotspotInfo: StateFlow<HotspotShare.Info?> = _hotspotInfo.asStateFlow()

    fun refreshHotspot() = viewModelScope.launch(Dispatchers.IO) {
        val port = runCatching { settings.socksPortNow() }.getOrElse { 1082 }
        val httpOn = runCatching { settings.httpProxy.first() }.getOrElse { false }
        val shareOn = runCatching { settings.socksShareLan.first() }.getOrElse { false }
        val addr = HotspotShare.hotspotAddress()
        _hotspotInfo.value = HotspotShare.Info(
            shareLanOn = shareOn,
            socksPort = port,
            httpPort = if (httpOn && port + 1 in 1..65535) port + 1 else null,
            address = addr,
            devices = HotspotShare.devices(addr?.iface),
            // 1.0.28 (audit #270): the SOCKS/HTTP inbounds exist only
            // inside the per-connect core config — the card must not
            // advertise the proxy address while the tunnel is down.
            connected = _connection.value.state == ConnState.CONNECTED,
        )
    }

    // 3.2.9 (PattNG, the rest): dynamic color, local proxy, HEV tun.
    val dynamicColor = settings.dynamicColor
    // 1.0.10: the chosen accent palette id ("" = Damavand Red).
    val accentPalette = settings.accentPalette
    val localProxy = settings.localProxy
    // 1.0.1.9 (Portal): which home interface the connect page shows.
    val homeDesign = settings.homeDesign
    val useHev = settings.useHev

    fun selectGroup(key: String?) =
        viewModelScope.launch { settings.setSelectedGroup(key) }

    /**
     * The group fastest-connect (and Auto) works on: the selected
     * profile's subscription first — picking a profile from
     * subscription B while the group picker still says A must
     * sweep B, not A — then the stored group, else every config
     * ("__all__"). 1.0.20 (audit): the old order put the stored
     * group first, so the ring and the fastest button could sweep
     * different groups for the same on-screen selection.
     */
    fun effectiveGroupKey(): String {
        val id = _selectedId.value
        val profile = _profiles.value.firstOrNull { it.id == id }
        if (profile != null) return profile.subscriptionId
        selectedGroupKey.value?.let { return it }
        return "__all__"
    }

    /** The profiles of one group ("__all__" = every config). */
    fun profilesForGroup(groupKey: String): List<Profile> =
        if (groupKey == "__all__") _profiles.value
        else _profiles.value.filter { it.subscriptionId == groupKey }

    fun setAutoProbeUrl(v: String) = viewModelScope.launch { settings.setAutoProbeUrl(v) }
    fun setAutoCheckSeconds(v: String) = viewModelScope.launch { settings.setAutoCheckSeconds(v) }
    fun setAutoSweepMinutes(v: String) = viewModelScope.launch { settings.setAutoSweepMinutes(v) }
    fun setAutoSwitchMargin(v: String) = viewModelScope.launch { settings.setAutoSwitchMargin(v) }
    fun setAutoRetry(v: Boolean) = viewModelScope.launch { settings.setAutoRetry(v) }
    // Wave B item 6: exclude (or re-include) one country from Auto.
    fun setAutoExcludedCountry(code: String, excluded: Boolean) =
        viewModelScope.launch { settings.setAutoExcludedCountry(code, excluded) }
    fun setAutoSpeedDrop(v: Boolean) = viewModelScope.launch { settings.setAutoSpeedDrop(v) }
    fun setAutoSpeedDropKbps(v: String) = viewModelScope.launch { settings.setAutoSpeedDropKbps(v) }
    fun setAutoSpeedDropSeconds(v: String) = viewModelScope.launch { settings.setAutoSpeedDropSeconds(v) }
    // 1.0.10: dynamic color and a fixed palette exclude each other —
    // picking a palette turns dynamic off, turning dynamic on clears
    // the palette, so the accent in use is never ambiguous.
    fun setDynamicColor(v: Boolean) = viewModelScope.launch {
        settings.setDynamicColor(v)
        if (v) settings.setAccentPalette("")
    }
    fun setAccentPalette(id: String) = viewModelScope.launch {
        settings.setAccentPalette(id)
        settings.setDynamicColor(false)
    }
    fun setLocalProxy(v: Boolean) = viewModelScope.launch { settings.setLocalProxy(v) }
    fun setHomeDesign(v: String) = viewModelScope.launch { settings.setHomeDesign(v) }
    fun setUseHev(v: Boolean) = viewModelScope.launch { settings.setUseHev(v) }
    val autoStartBoot = settings.autoStartBoot
    val subAutoTest = settings.subAutoTest
    val subAutoSort = settings.subAutoSort
    val subAutoRemoveInvalid = settings.subAutoRemoveInvalid
    val hevLogLevel = settings.hevLogLevel
    val hevRwTimeout = settings.hevRwTimeout

    // ---- subscriptions (3.1.0, PattNG) ----
    private val _subscriptions = MutableStateFlow<List<Subscription>>(emptyList())
    val subscriptions: StateFlow<List<Subscription>> = _subscriptions.asStateFlow()

    fun refreshSubscriptions() {
        _subscriptions.value = repo.loadSubscriptions()
        // 1.0.11 (§7b): every sub-list change re-syncs the background
        // schedule — the period follows the new minimum interval.
        // The re-sync is deduped on (auto-update, period, any enabled),
        // so a plain refresh costs no re-enqueue.
        resyncSubRefresh(_subscriptions.value)
    }

    // 1.0.11 (ZedSecure `SubscriptionUpdateScheduler.sync`): the
    // background period follows the minimum interval across enabled
    // subscriptions (per-sub intervals included) — `periodHours × 15
    // min`, floored at WorkManager's 15 min minimum. Re-enqueued only
    // when (auto-update, period, any-enabled) changes (ZedSecure's
    // `distinctUntilChangedBy`); no enabled sub (or auto-update off)
    // cancels the work.
    private var lastSubSyncKey: Triple<Boolean, Int, Boolean>? = null

    private fun resyncSubRefresh(subs: List<Subscription>? = null) {
        viewModelScope.launch {
            runCatching {
                val autoOn = settings.subAutoUpdateNow()
                val list = subs ?: withContext(Dispatchers.IO) { repo.loadSubscriptions() }
                val global = settings.subUpdateIntervalHoursNow().coerceIn(1, 168)
                val period = SubscriptionSchedule.periodHours(list, global)
                val anyEnabled = list.any { it.autoUpdate && !it.isGroup }
                val key = Triple(autoOn, period, anyEnabled)
                if (key == lastSubSyncKey) return@launch
                lastSubSyncKey = key
                if (!autoOn || !anyEnabled) {
                    cancelSubRefresh()
                    return@launch
                }
                val periodMinutes = maxOf(15, period * 15).toLong()
                val request = PeriodicWorkRequestBuilder<SubRefreshWorker>(periodMinutes, TimeUnit.MINUTES)
                    .setConstraints(
                        Constraints.Builder()
                            .setRequiredNetworkType(NetworkType.UNMETERED)
                            .build()
                    )
                    .build()
                WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                    "lite-sub-refresh", ExistingPeriodicWorkPolicy.REPLACE, request
                )
            }
        }
    }

    // ---- routing + per-app + usage (3.1.0, PattNG) ----
    private val _routingRules = MutableStateFlow<List<RoutingRule>>(emptyList())
    val routingRules: StateFlow<List<RoutingRule>> = _routingRules.asStateFlow()

    private val _perAppPackages = MutableStateFlow<Set<String>>(emptySet())
    val perAppPackages: StateFlow<Set<String>> = _perAppPackages.asStateFlow()
    private val _perAppMode = MutableStateFlow("bypass")
    val perAppMode: StateFlow<String> = _perAppMode.asStateFlow()

    private val _usageDays = MutableStateFlow<Map<String, Map<String, Long>>>(emptyMap())
    val usageDays: StateFlow<Map<String, Map<String, Long>>> = _usageDays.asStateFlow()

    private val _statsRange = MutableStateFlow(StatsRange.TODAY)
    val statsRange: StateFlow<StatsRange> = _statsRange.asStateFlow()

    fun selectStatsRange(range: StatsRange) {
        _statsRange.value = range
    }

    fun refreshRouting() {
        _routingRules.value = routingStore.loadRouting().rules
    }

    fun refreshPerApp() {
        val perApp = routingStore.loadPerApp()
        _perAppMode.value = perApp.mode
        _perAppPackages.value = perApp.packages
    }

    fun refreshUsage() {
        _usageDays.value = routingStore.loadUsageDays()
    }

    /** 3.2.30: reset all recorded usage (Stats reset button). */
    fun clearUsage() {
        routingStore.clearUsage()
        _usageDays.value = emptyMap()
    }

    // ---- logs (3.1.0, PattNG) ----
    val logLines = AppLog.lines

    fun clearLogs() = AppLog.clear()

    // ---- core error log (3.2.0): the DMcore error log file, written by
    // the core itself (log.error in the generated config). ----
    private val _coreLogLines = MutableStateFlow<List<String>>(emptyList())
    val coreLogLines: StateFlow<List<String>> = _coreLogLines.asStateFlow()

    fun refreshCoreLog() {
        viewModelScope.launch(Dispatchers.IO) {
            val lines = try {
                val f = java.io.File(context.filesDir, "dmcore-error.log")
                if (!f.exists()) emptyList()
                else f.readLines().takeLast(300)
            } catch (_: Exception) {
                emptyList()
            }
            _coreLogLines.value = lines
        }
    }

    fun clearCoreLog() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                java.io.File(context.filesDir, "dmcore-error.log").writeText("")
            } catch (_: Exception) {
            }
            _coreLogLines.value = emptyList()
        }
    }

    // ---- crash files (1.0.33): the uncaught-exception handler in
    // LiteApp writes crash-<stamp>.txt to filesDir; the Logs tab's
    // Crash source shows the newest one so it can be shared after
    // a crash instead of vanishing with the in-memory log. ----
    private val _crashLogLines = MutableStateFlow<List<String>>(emptyList())
    val crashLogLines: StateFlow<List<String>> = _crashLogLines.asStateFlow()

    fun refreshCrashLog() {
        viewModelScope.launch(Dispatchers.IO) {
            val lines = try {
                val files = context.filesDir.listFiles()
                    ?.filter { it.isFile && it.name.startsWith("crash-") && it.name.endsWith(".txt") }
                    ?.sortedByDescending { it.lastModified() }
                    .orEmpty()
                if (files.isEmpty()) {
                    emptyList()
                } else {
                    val newest = files.first()
                    val header = "${newest.name} (newest of ${files.size})"
                    listOf(header) + newest.readLines().takeLast(300)
                }
            } catch (_: Exception) {
                emptyList()
            }
            _crashLogLines.value = lines
        }
    }

    fun clearCrashLogs() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                context.filesDir.listFiles()
                    ?.filter { it.isFile && it.name.startsWith("crash-") && it.name.endsWith(".txt") }
                    ?.forEach { runCatching { it.delete() } }
            } catch (_: Exception) {
            }
            _crashLogLines.value = emptyList()
        }
    }

    // ---- update check (3.2.8): compare with the newest v* release
    // of AMYRmo/DamavandLite — the app's own repo since the 2026-11-16
    // move (the old Damavand repo + lite-v* tags never match again). ----
    sealed interface UpdateCheckState {
        data object Idle : UpdateCheckState
        data object Checking : UpdateCheckState
        data class Result(
            val updateAvailable: Boolean,
            val tag: String,
            val url: String
        ) : UpdateCheckState
        data class Failed(val message: String) : UpdateCheckState
    }

    private val _updateCheck =
        MutableStateFlow<UpdateCheckState>(UpdateCheckState.Idle)
    val updateCheck: StateFlow<UpdateCheckState> = _updateCheck.asStateFlow()

    fun checkForUpdate() {
        if (_updateCheck.value is UpdateCheckState.Checking) return
        _updateCheck.value = UpdateCheckState.Checking
        viewModelScope.launch(Dispatchers.IO) {
            try {
                // 1.0.5: the rust variant checks its own repo (tags
                // rust-vX.Y.Z), not the Lite repo (tags vX.Y.Z).
                val rust = DMcoreConfig.RUST_CORE
                val repo = if (rust) "AMYRmo/Damavand-rust" else "AMYRmo/Damavand"
                val url = java.net.URL(
                    "https://api.github.com/repos/$repo/releases?per_page=20"
                )
                val conn = url.openConnection() as java.net.HttpURLConnection
                conn.connectTimeout = 10_000
                conn.readTimeout = 10_000
                conn.setRequestProperty("Accept", "application/vnd.github+json")
                val body = conn.inputStream.bufferedReader().readText()
                conn.disconnect()
                // Releases come newest-first; take the first tag.
                val tagPattern = if (rust) "rust-v[0-9.]+" else "v[0-9.]+"
                val tag = Regex("\"tag_name\"\\s*:\\s*\"($tagPattern)\"")
                    .find(body)?.groupValues?.getOrNull(1)
                if (tag == null) {
                    _updateCheck.value = UpdateCheckState.Failed(strings.getString(R.string.update_not_found))
                } else {
                    val latest = tag.removePrefix("rust-v").removePrefix("v")
                    val current = com.amyrmo.damavand.lite.BuildConfig.VERSION_NAME
                    val available = compareVersions(latest, current) > 0
                    _updateCheck.value = UpdateCheckState.Result(
                        updateAvailable = available,
                        tag = tag,
                        url = "https://github.com/$repo/releases/tag/$tag"
                    )
                }
            } catch (e: Exception) {
                _updateCheck.value =
                    UpdateCheckState.Failed(e.message ?: strings.getString(R.string.update_error))
            }
        }
    }

    private fun compareVersions(a: String, b: String): Int {
        val pa = a.split('.').map { it.toIntOrNull() ?: 0 }
        val pb = b.split('.').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val d = (pa.getOrNull(i) ?: 0) - (pb.getOrNull(i) ?: 0)
            if (d != 0) return d
        }
        return 0
    }

    // ---- Wave B (items 7, 8, 13): DNS tools + MTU finder ----

    val dnsGuard = settings.dnsGuard
    val countryDns = settings.countryDns

    fun setDnsGuard(v: Boolean) = viewModelScope.launch { settings.setDnsGuard(v) }
    fun setCountryDns(v: Map<String, String>) =
        viewModelScope.launch { settings.setCountryDns(v) }
    fun setCountryDnsEntry(code: String, server: String) =
        viewModelScope.launch { settings.setCountryDnsEntry(code, server) }

    /** One scanner row for the UI. */
    data class DnsProbeUi(
        val server: String,
        val transport: String,
        val viaTunnel: Boolean,
        val latencyMs: Long,
        val ok: Boolean,
        val detail: String,
    )

    sealed interface DnsScanState {
        data object Idle : DnsScanState
        data class Running(val titleRes: Int, val done: Int, val total: Int, val results: List<DnsProbeUi>) : DnsScanState
        data class Done(val titleRes: Int, val results: List<DnsProbeUi>) : DnsScanState
        data object NoTunnel : DnsScanState
    }

    private val _dnsScanState = MutableStateFlow<DnsScanState>(DnsScanState.Idle)
    val dnsScanState: StateFlow<DnsScanState> = _dnsScanState.asStateFlow()
    private var dnsScanJob: Job? = null

    /** The live tunnel's SOCKS port (0 when the service never published one). */
    private suspend fun liveSocksPort(): Int {
        val live = LiteVpnService.liveSocksPort
        if (live > 0) return live
        return runCatching { settings.socksPortNow() }.getOrElse { 1082 }
    }

    private fun isTunnelUp(): Boolean =
        _connection.value.state == ConnState.CONNECTED || LiteVpnService.tunnelConnected

    /** Test the configured resolvers end-to-end through the live tunnel. */
    fun runConfiguredDnsScan() {
        if (dnsScanJob?.isActive == true) return
        if (!isTunnelUp()) {
            _dnsScanState.value = DnsScanState.NoTunnel
            return
        }
        dnsScanJob = viewModelScope.launch(Dispatchers.IO) {
            val servers = runCatching { settings.dnsServersNow() }.getOrElse { "" }
                .split(",").map { it.trim() }.filter { it.isNotEmpty() }
            runDnsScan(R.string.dns_scan_configured_title, servers)
        }
    }

    /** Test the built-in list of well-known public resolvers through the tunnel. */
    fun runResolverScan() {
        if (dnsScanJob?.isActive == true) return
        if (!isTunnelUp()) {
            _dnsScanState.value = DnsScanState.NoTunnel
            return
        }
        dnsScanJob = viewModelScope.launch(Dispatchers.IO) {
            runDnsScan(R.string.dns_scan_builtin_title, DnsScanner.BUILTIN_RESOLVERS)
        }
    }

    fun cancelDnsScan() {
        dnsScanJob?.cancel()
    }

    /** Text for the "resolver applied" toast (the screen has no Context). */
    fun dnsScanAppliedText(): String = strings.getString(R.string.dns_scan_applied)

    private suspend fun runDnsScan(titleRes: Int, servers: List<String>) {
        val port = liveSocksPort()
        val user = runCatching { settings.socksUserNow() }.getOrElse { "" }
        val pass = runCatching { settings.socksPassNow() }.getOrElse { "" }
        DnsScanner.socksCredentials = if (user.isNotEmpty()) user to pass else null
        val results = mutableListOf<DnsProbeUi>()
        _dnsScanState.value = DnsScanState.Running(titleRes, 0, servers.size, emptyList())
        try {
            for (server in servers) {
                currentCoroutineContext().ensureActive()
                val r = DnsScanner.probe(server, port)
                results += DnsProbeUi(r.server, r.transport, r.viaTunnel, r.latencyMs, r.ok, r.detail)
                _dnsScanState.value = DnsScanState.Running(titleRes, results.size, servers.size, results.toList())
            }
            _dnsScanState.value = DnsScanState.Done(titleRes, results)
        } catch (e: CancellationException) {
            // Cancel keeps the partial results — the user still sees
            // what finished, and Run starts a fresh scan.
            _dnsScanState.value = DnsScanState.Done(titleRes, results)
            throw e
        } finally {
            DnsScanner.socksCredentials = null
        }
    }

    // ---- MTU finder (item 8) ----

    sealed interface MtuFinderState {
        data object Idle : MtuFinderState
        data class Running(val candidate: Int, val best: Int, val tested: Int, val total: Int) : MtuFinderState
        data class Done(val best: Int) : MtuFinderState
        data class Failed(val reasonRes: Int) : MtuFinderState
        data object NoTunnel : MtuFinderState
    }

    private val _mtuFinderState = MutableStateFlow<MtuFinderState>(MtuFinderState.Idle)
    val mtuFinderState: StateFlow<MtuFinderState> = _mtuFinderState.asStateFlow()
    private var mtuFinderJob: Job? = null

    /**
     * Binary-search the largest MTU (1280..9000, the core's supported
     * range) that still carries traffic. Each candidate is applied
     * and the tunnel is restarted, then probed through the live core
     * — the MTU only exists on the live TUN interface, so there is
     * no cheaper way to test a value. The user starts this
     * explicitly; it takes a few minutes and reconnects repeatedly.
     * The previous MTU is restored on cancel or failure.
     */
    fun startMtuFinder() {
        if (mtuFinderJob?.isActive == true) return
        if (!isTunnelUp()) {
            _mtuFinderState.value = MtuFinderState.NoTunnel
            return
        }
        mtuFinderJob = viewModelScope.launch(Dispatchers.IO) {
            val originalMtu = runCatching { settings.mtuNow() }.getOrElse { 1500 }
            // Proxy-only / root mode have no TUN — the MTU setting
            // does nothing there, so there is nothing to find.
            if (runCatching { settings.proxyOnlyNow() }.getOrElse { false } ||
                runCatching { settings.rootModeNow() }.getOrElse { false }
            ) {
                _mtuFinderState.value = MtuFinderState.Failed(R.string.mtu_finder_no_tun)
                return@launch
            }
            // Review fix: the old search restarted the tunnel per
            // candidate and probed with probeOutbound — but that probe
            // is dialled by the core itself and never crosses the TUN
            // (the app is excluded from its own VPN), so every
            // candidate "passed" and the search always ended on the
            // maximum. What a TUN MTU can actually break is relayed
            // UDP (QUIC, calls) once a datagram plus the proxy's
            // encapsulation exceeds the physical path MTU. So the
            // search now measures that path MTU directly: DF-set
            // pings (the app's own traffic goes over the physical
            // network) to the selected server, binary search on the
            // payload size, then one restart at path MTU minus a
            // fixed encapsulation allowance.
            var host = selectedProfile?.address?.trim()?.removePrefix("[")?.removeSuffix("]")
                ?.takeIf { it.isNotEmpty() && !(selectedProfile?.isAether ?: false) }
                ?: "1.1.1.1"
            val lo0 = DMcoreController.supportedMtu(1280)
            val hi0 = DMcoreController.supportedMtu(1500)
            val total = 8 // ceil(log2(1500 - 1280)) pings at most
            var lo = lo0
            var hi = hi0
            var best = -1
            var tested = 0
            var lastTested = originalMtu
            var liveMtu = originalMtu
            suspend fun restoreAndReconnect() {
                runCatching {
                    settings.setMtu(originalMtu.toString())
                    if (!isTunnelUp() || liveMtu != originalMtu) {
                        disconnect()
                        delay(300)
                        connect()
                    }
                }
            }
            try {
                suspend fun testCandidate(pathMtu: Int): Boolean {
                    currentCoroutineContext().ensureActive()
                    _mtuFinderState.value = MtuFinderState.Running(pathMtu, best, tested, total)
                    tested++
                    return pingDf(host, pathMtu)
                }
                // The minimum must pass, or the host does not answer
                // ICMP at all (nothing to measure — keep the MTU).
                if (!testCandidate(lo0)) {
                    // Many servers drop ICMP: fall back to a public
                    // anycast host on the same physical path.
                    if (host == "1.1.1.1") throw IllegalStateException("path mtu probe failed")
                    host = "1.1.1.1"
                    if (!testCandidate(lo0)) throw IllegalStateException("path mtu probe failed")
                }
                best = lo0
                while (lo < hi) {
                    val mid = (lo + hi + 1) / 2
                    if (testCandidate(mid)) {
                        best = mid
                        lo = mid
                    } else {
                        hi = mid - 1
                    }
                }
                best = (best - MTU_ENCAP_ALLOWANCE).coerceAtLeast(lo0)
                best = DMcoreController.supportedMtu(best)
                // Apply the result with one clean restart (skipped when
                // the tunnel already runs at that MTU).
                if (lastTested != best || !isTunnelUp()) {
                    settings.setMtu(best.toString())
                    if (!disconnectAndWait() && LiteVpnService.tunnelRunning) {
                        throw IllegalStateException("mtu restart refused")
                    }
                    delay(300)
                    connect()
                    if (!awaitConnected(25_000L)) {
                        throw IllegalStateException("mtu reconnect timed out")
                    }
                    liveMtu = best
                }
                _mtuFinderState.value = MtuFinderState.Done(best)
            } catch (e: CancellationException) {
                withContext(NonCancellable) { restoreAndReconnect() }
                _mtuFinderState.value = MtuFinderState.Idle
                throw e
            } catch (_: Exception) {
                withContext(NonCancellable) { restoreAndReconnect() }
                _mtuFinderState.value = MtuFinderState.Failed(R.string.mtu_finder_failed)
            }
        }
    }

    fun cancelMtuFinder() {
        mtuFinderJob?.cancel()
    }

    /**
     * One DF-set ICMP echo of a [pathMtu]-byte IPv4 packet to [host]
     * (payload = pathMtu - 28). Uses the system ping (unprivileged
     * ICMP sockets); the app is excluded from its own VPN, so this
     * measures the physical path. False on any failure.
     */
    private suspend fun pingDf(host: String, pathMtu: Int): Boolean = withContext(Dispatchers.IO) {
        val payload = (pathMtu - 28).coerceAtLeast(0)
        var proc: Process? = null
        try {
            proc = ProcessBuilder(
                "/system/bin/ping", "-c", "1", "-W", "2", "-M", "do",
                "-s", payload.toString(), host,
            ).redirectErrorStream(true).start()
            val done = proc.waitFor(4, java.util.concurrent.TimeUnit.SECONDS)
            done && proc.exitValue() == 0
        } catch (_: Exception) {
            false
        } finally {
            runCatching { proc?.destroy() }
        }
    }

    /** Wait until the connection state reports CONNECTED (or timeout). */
    private suspend fun awaitConnected(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (_connection.value.state == ConnState.CONNECTED || LiteVpnService.tunnelConnected) return true
            currentCoroutineContext().ensureActive()
            delay(250)
        }
        return _connection.value.state == ConnState.CONNECTED || LiteVpnService.tunnelConnected
    }

    // ---- geo ----
    val geoState = geo.state

    // Wave B (item 3): the selected geo-file source ("fdeghy"
    // default) — Settings shows the picker, downloadGeo uses it.
    val geoSource = settings.geoSource

    fun setGeoSource(id: String) {
        viewModelScope.launch { settings.setGeoSource(id) }
    }

    // 1.0.6 (PattNG P76, 0a55a90f): which asset file is downloading
    // from its URL right now (geoip / geosite / psiphon), or null.
    // The Settings row for that asset shows a spinner while set.
    private val _downloadingAsset = MutableStateFlow<String?>(null)
    val downloadingAsset: StateFlow<String?> = _downloadingAsset.asStateFlow()

    // ---- chart (60 s download history, bytes/sec, sampled 1 Hz while the
    // Stats tab is visible and connected; gaps are not back-filled). ----
    private val _chart = MutableStateFlow<List<Long>>(emptyList())
    val chart: StateFlow<List<Long>> = _chart.asStateFlow()
    private var statsVisible = false
    private var chartJob: Job? = null

    // ---- test-all ----
    private val _isTesting = MutableStateFlow(false)
    val isTesting: StateFlow<Boolean> = _isTesting.asStateFlow()
    private val _testProgress = MutableStateFlow(0 to 0)
    val testProgress: StateFlow<Pair<Int, Int>> = _testProgress.asStateFlow()
    /** Profile ids currently being ping-tested (rows show «…»). */
    private val _testingIds = MutableStateFlow<Set<String>>(emptySet())
    val testingIds: StateFlow<Set<String>> = _testingIds.asStateFlow()
    // 3.2.18 (#62): the running test-all job, so the user can cancel
    // it — before this the sweep kept no handle at all and the pill
    // was disabled while testing, so a long real test could not be
    // stopped. Set on the main thread (all entry points run there).
    private var testJob: Job? = null

    // The running real-ping sweep (testAllRealPing), if any. It drives
    // the process-wide DMcoreController — every profile it tests starts
    // a core (which stops the running one) and stops it afterwards —
    // so it must be finished before the VPN service starts its own
    // core, or the sweep kills the freshly connected tunnel.
    private var realPingJob: Job? = null

    /** Cancel a running test-all / real-test-all (3.2.18, #62). */
    fun cancelTestAll() {
        testJob?.cancel()
    }

    // ---- speed test + DNS leak check (Wave B, items 2 + 9) ----

    private val _speedTest = MutableStateFlow<SpeedTestState>(SpeedTestState.Idle)
    val speedTest: StateFlow<SpeedTestState> = _speedTest.asStateFlow()
    private var speedTestJob: Job? = null

    private val _dnsLeak = MutableStateFlow<DnsLeakState>(DnsLeakState.Idle)
    val dnsLeak: StateFlow<DnsLeakState> = _dnsLeak.asStateFlow()

    /**
     * Run the in-tunnel speed test for the current session. Refused
     * while disconnected — without a live tunnel there is nothing to
     * measure through, and testing the phone's direct internet would
     * report a speed that is not the VPN's. The live SOCKS port comes
     * from the service (the random-port setting changes it per
     * connect), not from settings.
     */
    fun runSpeedTest() {
        if (_speedTest.value is SpeedTestState.Running) return
        if (_connection.value.state != ConnState.CONNECTED) return
        speedTestJob?.cancel()
        speedTestJob = viewModelScope.launch(Dispatchers.IO) {
            val port = liveSocksPort()
            _speedTest.value = SpeedTestState.Running(SpeedTestPhase.LATENCY, 0, 0)
            // Review fix: with a SOCKS user set the inbound refuses
            // unauthenticated clients, so the test always failed.
            runCatching { LoopbackSocksAuth.use(settings.socksUserNow(), settings.socksPassNow()) }
            try {
                val result = SpeedTest.run(port) { phase, down, up ->
                    _speedTest.value = SpeedTestState.Running(
                        when (phase) {
                            SpeedTest.Phase.LATENCY -> SpeedTestPhase.LATENCY
                            SpeedTest.Phase.DOWNLOAD -> SpeedTestPhase.DOWNLOAD
                            SpeedTest.Phase.UPLOAD -> SpeedTestPhase.UPLOAD
                        },
                        down,
                        up
                    )
                }
                withContext(Dispatchers.Main) {
                    _speedTest.value = SpeedTestState.Done(
                        result.downBytesPerSec,
                        result.upBytesPerSec,
                        result.pingMs
                    )
                }
            } catch (e: CancellationException) {
                withContext(NonCancellable + Dispatchers.Main) {
                    _speedTest.value = SpeedTestState.Idle
                }
                throw e
            } catch (_: Exception) {
                withContext(Dispatchers.Main) {
                    _speedTest.value = SpeedTestState.Failed
                }
            }
        }
    }

    /** Cancel a running speed test (the state returns to Idle). */
    fun cancelSpeedTest() {
        speedTestJob?.cancel()
    }

    /**
     * Run the DNS leak check: the test hostname resolved through the
     * tunnel's configured resolver and through the system resolver,
     * then compared. Refused while disconnected — with no tunnel the
     * comparison has no "inside the tunnel" side to compare against.
     * The verdict compares resolver IPs with each other: same
     * resolver → no leak; different resolvers → leak; either side
     * unanswered, or a FakeDNS placeholder answer (198.18/19.x.x),
     * → inconclusive, never a leak verdict.
     */
    fun runDnsLeakCheck() {
        if (_dnsLeak.value is DnsLeakState.Running) return
        if (_connection.value.state != ConnState.CONNECTED) return
        viewModelScope.launch(Dispatchers.IO) {
            _dnsLeak.value = DnsLeakState.Running
            val exitIp = _connection.value.ip
            val resolver = try {
                settings.dnsServersNow()
            } catch (_: Exception) {
                "8.8.8.8,1.1.1.1"
            }.split(",")
                .map { it.trim() }
                .firstOrNull { it.matches(Regex("[0-9.:]+")) }
                ?: "8.8.8.8"
            runCatching { LoopbackSocksAuth.use(settings.socksUserNow(), settings.socksPassNow()) }
            val result = runCatching { DnsLeakCheck.run(resolver, liveSocksPort()) }.getOrNull()
            withContext(Dispatchers.Main) {
                if (result == null) {
                    _dnsLeak.value = DnsLeakState.Failed
                    return@withContext
                }
                // Review fix: the tunnel side now really goes through
                // the exit, and the system side is the phone's own
                // network resolver (the app is outside its VPN). So the
                // check reads: if the configured resolver, asked
                // THROUGH the tunnel, is still seen by the authoritative
                // server from the same recursive egress as the ISP's
                // resolver, DNS is not leaving via the tunnel -> LEAK.
                // A different egress -> NO_LEAK. Either side missing or
                // a FakeDNS placeholder -> inconclusive.
                val verdict = when {
                    result.tunnelResolverIp == null || result.systemResolverIp == null -> DnsLeakVerdict.UNKNOWN
                    result.systemResolverIp.startsWith("198.18.") ||
                        result.systemResolverIp.startsWith("198.19.") -> DnsLeakVerdict.UNKNOWN
                    result.tunnelResolverIp == result.systemResolverIp -> DnsLeakVerdict.LEAK
                    else -> DnsLeakVerdict.NO_LEAK
                }
                _dnsLeak.value = DnsLeakState.Done(
                    exitIp,
                    result.tunnelResolverIp,
                    result.systemResolverIp,
                    verdict
                )
            }
        }
    }

    // ---- subscription import ----
    private val _subImport = MutableStateFlow<SubImportState>(SubImportState.Idle)
    val subImport: StateFlow<SubImportState> = _subImport.asStateFlow()

    /**
     * 2.0.1: the failure carries its reason (a strings.xml message;
     * [Failed.count] fills %1$d when > 0) so the dialog can say WHY
     * the import failed instead of one generic error.
     */
    sealed interface SubImportState {
        data object Idle : SubImportState
        data object Adding : SubImportState
        // 1.0.20 (audit): Added used to carry nothing, so the screen
        // re-matched the sub by raw URL — a normalized URL (github
        // blob vs raw) missed, and the toast named the wrong sub
        // with 0 servers. The name + count ride with the state.
        // `single` marks a pasted config link (no subscription row):
        // the toast must not call it a "subscription".
        data class Added(val name: String, val count: Int, val single: Boolean = false) : SubImportState
        // 1.0.11 (§8, ZedSecure sheet semantics): the sub was saved
        // first and the fetch failed on the network — the empty sub
        // stays, and the caller reports it as saved-but-unreachable
        // instead of a plain failure.
        data class SavedUnreachable(val name: String) : SubImportState
        data class Failed(val resId: Int, val count: Int = 0) : SubImportState
    }

    // 1.0.1.9 (Portal): when the current CONNECTED session started,
    // so the door timer (elapsedSeconds) can tick from broadcasts.
    private var sessionStartMs = 0L

    /**
     * 1.0.7 (U-7/U-8): when the SERVICE last reported itself stopped.
     * disconnect() sets the UI state to DISCONNECTED optimistically
     * (1.0.4, U-4), so that state says nothing about whether the
     * tunnel is actually down — only the service's own stopped
     * broadcast (stopTunnel ends with one) does. disconnectAndWait
     * waits on this timestamp, not on the UI state.
     */
    private var lastServiceStoppedMs = 0L

    /**
     * Disconnects and waits until the service reports itself stopped
     * (or [timeoutMs] passes). True when the service acked the stop;
     * false on timeout — the caller still proceeds, since the service
     * may already be dead, but the wait makes the common case (a
     * slow DMcore stop) land before the next step runs.
     */
    private suspend fun disconnectAndWait(timeoutMs: Long = 8_000L): Boolean {
        val before = System.currentTimeMillis()
        disconnect()
        val deadline = before + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (lastServiceStoppedMs >= before) return true
            kotlinx.coroutines.delay(100)
        }
        return lastServiceStoppedMs >= before
    }

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, intent: Intent?) {
            if (intent?.action != LiteVpnService.ACTION_STATUS) return
            // 1.0.16 (audit UI-4): the connect watchdog's liveness
            // signal — a service that broadcasts is alive, even if
            // its connect is slow (Aether can take minutes).
            lastStatusBroadcastMs = System.currentTimeMillis()
            val state = when (intent.getStringExtra("state")) {
                LiteVpnService.STATE_CONNECTED -> ConnState.CONNECTED
                LiteVpnService.STATE_CONNECTING -> ConnState.CONNECTING
                else -> ConnState.DISCONNECTED
            }
            val ping = intent.getLongExtra("ping", -1)
            val detail = intent.getStringExtra("detail") ?: ""
            val wasConnected = _connection.value.state == ConnState.CONNECTED
            // 1.0.1.9 (Portal door timer): broadcasts arrive with each
            // poller tick (1 s while the screen is on), so the elapsed
            // seconds can be derived here — no extra ticker job.
            // 1.0.20 (audit UI-33): derive from the service's
            // connectedAt, not a local sessionStartMs that restarted
            // the timer on every app launch while connected.
            val elapsedSeconds = if (state == ConnState.CONNECTED) {
                val at = intent.getLongExtra("connectedAt", 0L)
                if (at > 0L) {
                    ((System.currentTimeMillis() - at) / 1000).toInt().coerceAtLeast(0)
                } else {
                    if (sessionStartMs == 0L) sessionStartMs = System.currentTimeMillis()
                    ((System.currentTimeMillis() - sessionStartMs) / 1000).toInt()
                }
            } else {
                sessionStartMs = 0L
                0
            }
            _connection.update {
                it.copy(
                    state = if (state == ConnState.DISCONNECTED && detail.isNotBlank()) ConnState.ERROR else state,
                    detail = detail,
                    location = intent.getStringExtra("location") ?: "",
                    countryCode = intent.getStringExtra("countryCode") ?: "",
                    ip = intent.getStringExtra("ip") ?: "",
                    isp = intent.getStringExtra("isp") ?: "",
                    pingMs = ping,
                    downSpeed = intent.getLongExtra("downSpeed", 0),
                    upSpeed = intent.getLongExtra("upSpeed", 0),
                    totalDown = intent.getLongExtra("totalDown", 0),
                    totalUp = intent.getLongExtra("totalUp", 0),
                    // 1.0.20 (audit): the live exit identity, from
                    // the service — cleared when the tunnel is down.
                    connectedProfileId = intent.getStringExtra("profileId")
                        ?.takeIf { s -> s.isNotBlank() },
                    connectedProfileName = intent.getStringExtra("profileName")
                        ?.takeIf { s -> s.isNotBlank() },
                    connectedAutoId = intent.getStringExtra("autoId")
                        ?.takeIf { s -> s.isNotBlank() },
                    elapsedSeconds = elapsedSeconds,
                )
            }
            // 1.0.11 (§7d): 8 s after a NEW connection session, run
            // the due-check (ZedSecure AppContainer) — a fresh tunnel
            // is the moment a stale subscription is most worth
            // refreshing. Broadcasts tick every second while
            // connected, so only the DISCONNECTED→CONNECTED edge fires.
            if (state == ConnState.CONNECTED && !wasConnected) {
                subAfterConnectJob?.cancel()
                subAfterConnectJob = viewModelScope.launch {
                    delay(8_000)
                    runDueSubscriptions()
                }
            }
            if (state == ConnState.CONNECTED && ping > 0) {
                val best = _bestSessionPing.value
                if (best < 0 || ping < best) _bestSessionPing.value = ping
            } else if (state == ConnState.DISCONNECTED) {
                // 1.0.16 (audit UI-25): cancel the 8 s after-connect
                // job on disconnect — without this it fired 6 s after
                // a 2 s connection and refreshed subscriptions (and
                // ran auto-test/sort/remove) while the user was
                // disconnected and browsing.
                subAfterConnectJob?.cancel()
                subAfterConnectJob = null
                // 1.0.7 (U-7/U-8): the service itself says it stopped.
                lastServiceStoppedMs = System.currentTimeMillis()
                _bestSessionPing.value = -1
                // 1.0.7 (U-15): the chart is the CURRENT session's —
                // without this, the old session's tail showed as the
                // new session's history after a reconnect.
                _chart.value = emptyList()
            }
            updateChartSampling()
        }
    }

    init {
        // 2.0.0: every step is guarded — a failure in any one of them
        // (receiver, DataStore, WorkManager, broadcast) must never kill
        // the launch. Each is best-effort; the UI works without it.
        runCatching {
            val filter = IntentFilter(LiteVpnService.ACTION_STATUS)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(statusReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                context.registerReceiver(statusReceiver, filter)
            }
        }
        viewModelScope.launch {
            runCatching {
                _selectedId.value = settings.selectedProfileIdNow()
                // 1.0.11: migrate a stored Auto-Select selection from
                // the URL form to the id form (see migrateSelectedAutoId).
                migrateSelectedAutoId()
            }
        }
        // 1.0.7 (D-1): keep the root-mode cache warm (see isRootModeNow).
        viewModelScope.launch {
            settings.rootMode.collect { rootModeCache = it }
        }
        // Wave B item 6: keep the Auto country-exclusion cache warm.
        viewModelScope.launch {
            settings.autoExcludedCountries.collect { autoExcludedCache = it }
        }
        // 1.0.11: apply the accent palette HERE, the moment the stored
        // pick changes — not only from MainActivity's SideEffect. The
        // pick itself is saved (the ✓ in Settings proves the flow
        // emits), but on 1.0.10 the colour never reached the screens:
        // both home interfaces — and even Settings' own accent-coloured
        // values — stayed Damavand Red after picking mint, then blue.
        // Collecting the flow in the ViewModel applies the palette the
        // instant it is tapped, on every screen, with no composition
        // timing in between; the SideEffect in MainActivity stays as
        // a second, idempotent application.
        // 1.0.14: distinctUntilChanged — the DataStore flow emits on
        // ANY write to the settings file, so without it this collector
        // re-applied (and re-logged) the palette on every connect,
        // ping save and usage write, ~15 times in one session.
        viewModelScope.launch {
            settings.accentPalette.distinctUntilChanged().collect {
                LiteColors.applyPalette(AccentPalettes.byId(it))
                // 1.0.20 (audit): mirror the palette id into the
                // widget's SharedPreferences — the widget runs on the
                // main thread and must not runBlocking a DataStore
                // read there (ANR risk) to tint its connect button.
                runCatching {
                    context.getSharedPreferences("lite_tile", Context.MODE_PRIVATE)
                        .edit().putString("accent_palette", it).apply()
                }
                AppLog.i("LiteViewModel", "Accent palette applied: $it")
            }
        }
        // 1.0.7 (U-11): six disk reads ran on the main thread at
        // launch (one JSON file each) — a launch freeze. Load them
        // on IO instead; the StateFlow assignments are thread-safe,
        // and the UI fills in as each list lands.
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { refreshProfiles() }
            runCatching { refreshChains() }
            runCatching { refreshSubscriptions() }
            runCatching { refreshRouting() }
            runCatching { refreshPerApp() }
            runCatching { refreshUsage() }
            runCatching { geo.refreshState() }
            // 1.0.11 (§7c): a background worker refresh may have landed
            // while the app was dead — run its deferred auto-actions now
            // that the lists are loaded.
            runCatching { runPendingSubActionsIfAny() }
        }
        resyncSubRefresh()
        // 1.0.11 (§7d): the in-process due-check loop (ZedSecure
        // AppContainer) — first 20 s after launch, then every 15 min.
        startSubDueLoop()
        // 1.0.3: the built-in "Psiphon" group is removed — delete
        // its subscription and profiles once, on IO so the launch
        // never waits on disk; the lists refresh after it, so an
        // upgrade drops the group at once.
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { repo.removeBuiltInPsiphon() }
            withContext(Dispatchers.Main) {
                refreshProfiles()
                refreshSubscriptions()
            }
        }
        // Ask the service for its current state (in case it is already running).
        runCatching {
            context.sendBroadcast(Intent(LiteVpnService.ACTION_QUERY).setPackage(context.packageName))
        }
    }

    override fun onCleared() {
        try { context.unregisterReceiver(statusReceiver) } catch (_: Exception) {}
        chartJob?.cancel()
        super.onCleared()
    }

    // ---- profiles ----

    fun refreshProfiles() {
        _profiles.value = repo.loadProfiles()
    }

    fun selectProfile(id: String) {
        // 1.0.20 (audit): the old code persisted any id, so a Tasker
        // task naming a deleted profile stored a bogus selection
        // that fed the dangling-selection fallback. Refuse an id
        // the loaded list does not know — unless the list is still
        // empty (profiles not loaded yet), when the id cannot be
        // judged and is kept for connect() to validate.
        if (_profiles.value.isNotEmpty() && _profiles.value.none { it.id == id }) {
            AppLog.w("LiteViewModel", "selectProfile ignored: unknown id $id")
            return
        }
        _selectedId.value = id
        viewModelScope.launch { settings.setSelectedProfileId(id) }
    }

    /**
     * 1.0.11 (ZedSecure, id linkage): one-time migration of a stored
     * Auto-Select selection from the URL form (`auto:sub:<URL>`) to
     * the id form (`auto:sub:<id>`). A key that already is a known
     * subscription id, or that matches no subscription at all, is
     * left alone; a restored old backup self-heals on the next
     * launch because this runs every launch.
     */
    private suspend fun migrateSelectedAutoId() {
        val stored = _selectedId.value ?: return
        if (!AutoSelectIds.isAuto(stored)) return
        if (stored == AutoSelectIds.ALL || stored == AutoSelectIds.MANUAL) return
        val key = AutoSelectIds.groupKeyOf(stored)
        val subs = withContext(Dispatchers.IO) { repo.loadSubscriptions() }
        if (subs.any { it.id == key }) return
        val resolved = subs.firstOrNull { it.url == key }?.id ?: return
        val migrated = AutoSelectIds.ofGroup(resolved)
        settings.setSelectedProfileId(migrated)
        _selectedId.value = migrated
    }

    fun selectChain(id: String) {
        _selectedId.value = "chain:$id"
        viewModelScope.launch { settings.setSelectedProfileId("chain:$id") }
    }

    /**
     * Report a connect refusal as an ERROR state (1.0.7, U-15): the
     * old sites set ERROR directly, so the previous session's best
     * ping leaked into the next session — the broadcast path resets
     * it on DISCONNECTED, but these refusals never broadcast.
     */
    private fun setConnectionError(detail: String) {
        _bestSessionPing.value = -1
        _connection.update { it.copy(state = ConnState.ERROR, detail = detail) }
    }

    /** Start the service with one link, a chain, fastest candidates, or an Auto group. */
    // 3.2.23: when the last connect request went out — a ring tap
    // while CONNECTING must not fire another one (each new attempt's
    // Aether start SIGTERMs the previous core mid-startup). The
    // window is the core's 30 s listen budget: after that a stuck
    // CONNECTING state may be retried.
    private var lastConnectAt = 0L

    // 1.0.16 (audit UI-4): when the last status broadcast arrived —
    // the watchdog's proof the service is alive.
    @Volatile
    private var lastStatusBroadcastMs = 0L

    private fun startService(
        links: List<String>,
        candidates: List<String> = emptyList(),
        autoSelect: Boolean = false,
        autoId: String? = null,
        displayName: String? = null,
        // 3.2.10 (Aether): the single link is an Aether profile.
        aether: Boolean = false,
        // 1.0.20 (audit #20): a manual single pick — the user tapped
        // one named server — plus its identity, so the service can
        // refuse to fall back to other servers on failure.
        manual: Boolean = false,
        profileId: String? = null,
        chainId: String? = null,
    ) {
        // 1.0.20 (audit): contradictory inputs at the single choke
        // point all connect paths share — candidates were silently
        // dropped when links were also passed, and an empty start
        // was sent bare and fell back to the service's fastest repo
        // pick. Refuse both instead of sending a bare intent.
        if (links.isNotEmpty() && candidates.isNotEmpty()) {
            AppLog.w("LiteViewModel", "startService: links and candidates both given; dropping candidates")
        }
        if (links.isEmpty() && candidates.isEmpty() && !autoSelect) {
            setConnectionError(strings.getString(R.string.conn_no_server))
            return
        }
        // Audit-1029 (M18): a key renewal owns the core until it
        // finishes — a connect started now would be killed by the
        // renewal's finally, or kill the renewal's exit DMcore. The
        // service gate covers tile/Tasker paths; this is the VM
        // choke point every UI connect path shares.
        if (_aetherKeysRenewing.value) {
            setConnectionError(strings.getString(R.string.aether_keys_renewing))
            return
        }
        if (_connection.value.state == ConnState.CONNECTING &&
            System.currentTimeMillis() - lastConnectAt < 30_000
        ) {
            // 1.0.20 (audit): the old silent return left a second
            // rapid tap looking like nothing happened.
            AppLog.w("LiteViewModel", "connect ignored: already connecting")
            return
        }
        // 1.0.20 (audit): the attempt timestamp is captured HERE,
        // synchronously, before the async launch — the old code
        // captured it inside the launch after cancelAndJoin, so
        // two rapid connects could share one timestamp and the
        // watchdog could not tell them apart. The dedup check and
        // this write are one synchronous step, so two racing taps
        // cannot send their intents out of order.
        val attemptAt = System.currentTimeMillis()
        lastConnectAt = attemptAt
        // Optimistic CONNECTING now (not inside the launch below), so
        // a second tap in the same frame already sees it.
        _connection.update { it.copy(state = ConnState.CONNECTING, detail = "") }
        viewModelScope.launch {
            // Stop a real-ping sweep first (and wait for its finally,
            // which stops its test core): otherwise its next profile
            // restarts DMcoreController and its finally stops it —
            // tearing down the core the service just connected with.
            realPingJob?.takeIf { it.isActive }?.cancelAndJoin()
            val kill = settings.killSwitchNow()
            val testUrl = settings.testUrlNow()
            val intent = Intent(context, LiteVpnService::class.java).apply {
                action = LiteVpnService.ACTION_START
                if (links.size == 1) {
                    putExtra(LiteVpnService.EXTRA_LINK, links[0])
                } else if (links.isNotEmpty()) {
                    putStringArrayListExtra(LiteVpnService.EXTRA_LINKS, ArrayList(links))
                } else if (candidates.isNotEmpty()) {
                    putStringArrayListExtra(LiteVpnService.EXTRA_CANDIDATES, ArrayList(candidates))
                }
                putExtra(LiteVpnService.EXTRA_TEST_URL, testUrl)
                putExtra(LiteVpnService.EXTRA_KILL_SWITCH, kill)
                // 3.2.8 (Auto): the service builds the autoselect
                // group from these links + the auto id.
                if (autoSelect) {
                    putExtra(LiteVpnService.EXTRA_AUTO_SELECT, true)
                    autoId?.let { putExtra(LiteVpnService.EXTRA_AUTO_ID, it) }
                }
                // 3.2.10 (Aether): the service builds the Aether
                // config and starts the core beside DMcore.
                if (aether) putExtra(LiteVpnService.EXTRA_AETHER, true)
                if (manual) putExtra(LiteVpnService.EXTRA_MANUAL, true)
                profileId?.let { putExtra(LiteVpnService.EXTRA_PROFILE_ID, it) }
                chainId?.let { putExtra(LiteVpnService.EXTRA_CHAIN_ID, it) }
                displayName?.let { putExtra(LiteVpnService.EXTRA_NAME, it) }
            }
            // 1.0.7 (A-15): startForegroundService, like the tile,
            // boot and Tasker paths — the old startService could be
            // refused from the background on Android 12+.
            // 1.0.16 (audit UI-4): both starts used to fail silently
            // — the UI sat on optimistic CONNECTING forever. Report it,
            // and arm a watchdog: if the service never broadcasts (it
            // crashed on start), CONNECTING must not sit forever. A
            // newer attempt moves lastConnectAt, so only this attempt
            // can trip it; a live-but-slow service keeps broadcasting,
            // which also holds the watchdog off.
            val started = runCatching { context.startForegroundService(intent) }
                .recoverCatching { context.startService(intent) }
                .isSuccess
            if (!started) {
                AppLog.e("LiteViewModel", "service start failed")
                withContext(Dispatchers.Main) {
                    setConnectionError(strings.getString(R.string.conn_service_start_failed))
                }
            } else {
                viewModelScope.launch {
                    delay(30_000)
                    if (_connection.value.state == ConnState.CONNECTING &&
                        lastConnectAt == attemptAt &&
                        System.currentTimeMillis() - lastStatusBroadcastMs > 30_000
                    ) {
                        // 1.0.28 (audit-1027 #262): ERROR must be
                        // truthful — stop the attempt first, or a
                        // retry hits the service's connectInFlight
                        // refusal while the first attempt still runs.
                        disconnect()
                        setConnectionError(strings.getString(R.string.conn_service_start_failed))
                    }
                }
                // 1.0.20 (audit): the 30 s watchdog above is held
                // off indefinitely by ANY status broadcast, so a
                // service stuck broadcasting while looping its
                // fallback never tripped it. An absolute cap: no
                // connect may sit on CONNECTING past 90 s, alive
                // broadcasts or not.
                viewModelScope.launch {
                    delay(90_000)
                    if (_connection.value.state == ConnState.CONNECTING &&
                        lastConnectAt == attemptAt
                    ) {
                        // 1.0.28 (audit-1027 #262): stop the attempt
                        // first, so ERROR is truthful (see 30 s
                        // watchdog above).
                        disconnect()
                        setConnectionError(strings.getString(R.string.conn_service_start_failed))
                    }
                }
            }
        }
    }

    /**
     * Connect to the SELECTED entry (the ring's job): an Auto entry
     * connects through its group, a chain through its members, a
     * profile directly. Only when nothing is selected does it fall
     * back to the fastest tested candidates.
     */
    fun connect() {
        // 1.0.20 (audit): no CONNECTED guard — a widget, tile or
        // Tasker connect while already connected silently switched
        // servers via the service's stop-and-start. Already
        // connected means there is nothing to connect to.
        // 1.0.28 (audit-1027): the ViewModel state is stale right
        // after a cold start — also read the service's own flag,
        // or a fast tap tears down a live tunnel.
        if (_connection.value.state == ConnState.CONNECTED || LiteVpnService.tunnelConnected) {
            AppLog.w("LiteViewModel", "connect ignored: already connected")
            return
        }
        val autoId = selectedAutoId
        if (autoId != null) {
            connectToAuto(autoId)
            return
        }
        val chain = selectedChain
        if (chain != null) {
            connectToChain(chain)
            return
        }
        // 1.0.20 (audit UI-30): a dangling "chain:<id>" selection
        // (chain deleted/pruned) silently fell back to the fastest
        // profile — the user tapped a chain and got a random server.
        // Report it and clear the stale selection instead.
        if (_selectedId.value?.startsWith("chain:") == true) {
            clearSelection()
            setConnectionError(strings.getString(R.string.err_generic))
            return
        }
        val profile = selectedProfile
        if (profile != null && _selectedId.value == profile.id) {
            // 3.2.10 (Aether): no pre-test, no ping — the core
            // measures its own endpoints. Root mode and Aether are
            // not combined in 3.2.10: refuse with a plain message.
            if (profile.isAether) {
                if (isRootModeNow()) {
                    setConnectionError(strings.getString(R.string.aether_root_unsupported))
                    return
                }
                startService(listOf(profile.link), aether = true, manual = true, profileId = profile.id)
                return
            }
            startService(listOf(profile.link), manual = true, profileId = profile.id)
            return
        }
        // 1.0.20 (audit #21): the same shape for a dangling PROFILE
        // selection — deleted by a refresh or dedupe, id renamed, or
        // a Tasker id that never existed. Error and clear the stale
        // selection instead of connecting the fastest profile. (This
        // runs after the live-profile branch above, so a selection
        // naming a profile that still exists never reaches it.)
        // The old else branch below was dead code (profile is null
        // here whenever the selection names a profile that is gone).
        if (_selectedId.value != null) {
            clearSelection()
            setConnectionError(strings.getString(R.string.conn_profile_gone))
            return
        }
        // Nothing selected: fastest candidates, scoped to the
        // effective group like connectFastest (1.0.20 audit: the
        // old code swept ALL profiles here while connectFastest
        // swept only the group, so the two could connect different
        // groups for the same on-screen selection).
        val candidates = profilesForGroup(effectiveGroupKey())
            .filter { !it.isAether && it.lastPingMs > 0 }
            .sortedBy { it.lastPingMs }
            // 1.0.14: ten candidates, not five — the top five by TCP
            // ping are usually the Cloudflare members, whose TLS the
            // operator kills, so five can all fail the tunnel test
            // while a direct member further down would pass.
            .take(10)
            .map { it.link }
        if (candidates.isNotEmpty()) {
            startService(emptyList(), candidates)
        } else {
            // 1.0.20 (audit): the old fall-through returned
            // silently when nothing could be picked — the user
            // tapped connect and nothing happened.
            setConnectionError(strings.getString(R.string.fastest_none))
        }
    }

    /**
     * Clear the stored selection (1.0.20 audit): a dangling or
     * deleted selection is cleared to nothing — the old sites
     * re-selected the first profile in list order, so the next
     * ring tap connected an arbitrary server the user never picked.
     */
    private fun clearSelection() {
        _selectedId.value = null
        viewModelScope.launch { settings.setSelectedProfileId(null) }
    }

    /**
     * REAL fastest-connect (3.2.0 fix, 3.2.8 scope). The old fastest
     * path trusted stale lastPingMs — and worse, the Home "fastest"
     * button called connect(), which prefers the SELECTED profile, so
     * it never picked the fastest at all. This runs a FRESH parallel
     * ping sweep, saves the fresh pings once (batched, atomic — the
     * 3.1.1 fix), then sends the top 5 by FRESH ping as candidates
     * for the service's real tunnel test. Live progress shows on Home
     * while it sweeps.
     *
     * 3.2.8: the sweep covers ONLY the selected subscription's
     * configs (the group the user is looking at — Home's card /
     * the Servers tab's group), never every config in the app.
     * "All" sweeps everything.
     */
    fun connectFastest() {
        if (_isTesting.value) return
        if (_connection.value.state == ConnState.CONNECTING) return
        if (_connection.value.state == ConnState.CONNECTED) return
        // 3.2.10 (Aether): Aether profiles have no server to ping —
        // they never join the sweep.
        val list = profilesForGroup(effectiveGroupKey()).filter { !it.isAether }
        if (list.isEmpty()) {
            setConnectionError(strings.getString(R.string.fastest_none))
            return
        }
        _isTesting.value = true
        _testProgress.value = 0 to list.size
        _testingIds.value = list.map { it.id }.toSet()
        _connection.update {
            it.copy(
                state = ConnState.CONNECTING,
                detail = strings.getString(R.string.fastest_sweep, 0, list.size),
            )
        }
        // 1.0.4 (U-5): the sweep job is kept in testJob now, so the
        // "cancel test" pill actually cancels it — the old code never
        // stored the job, and a cancelled/failed sweep left _isTesting
        // true forever. The try/finally below resets the state on every
        // exit path, like testAll does.
        testJob = viewModelScope.launch(Dispatchers.IO) {
            // Declared BEFORE the try: a `finally` block cannot see
            // variables declared inside the try (1.0.4 CI fix — the
            // first push failed to compile on `results` here).
            val results = java.util.concurrent.ConcurrentHashMap<String, Long>()
            // 1.0.16 (audit UI-2): whether the sweep handed off to
            // startService — the finally below must not clear a
            // CONNECTING that belongs to a live handoff.
            var handedOff = false
            try {
            val concurrency = try {
                settings.realPingConcurrencyNow()
            } catch (_: Exception) {
                5
            }
            // 3.2.11 (PattNG prefer-IPv6): resolved once per sweep.
            val preferIpv6 = try {
                settings.preferIpv6Now()
            } catch (_: Exception) {
                false
            }
            val semaphore = kotlinx.coroutines.sync.Semaphore(concurrency)
            val jobs = list.map { profile ->
                launch {
                    semaphore.withPermit {
                        val ping = PingTester.ping(profile, preferIpv6)
                        results[profile.id] = ping
                        withContext(Dispatchers.Main) {
                            _testingIds.update { it - profile.id }
                            val (done, total) = _testProgress.value
                            val next = (done + 1) to total
                            _testProgress.value = next
                            _connection.update {
                                it.copy(detail = strings.getString(R.string.fastest_sweep, next.first, next.second))
                            }
                        }
                    }
                }
            }
            jobs.forEach { it.join() }
            repo.updatePings(results)
            withContext(Dispatchers.Main) {
                refreshProfiles()
                _testingIds.value = emptySet()
                _isTesting.value = false
                // 3.2.8: rank only the swept scope, never every profile.
                val sweptIds = list.map { it.id }.toSet()
                val ranked = _profiles.value
                    .filter { it.id in sweptIds && it.lastPingMs > 0 }
                    .sortedBy { it.lastPingMs }
                if (ranked.isEmpty()) {
                    setConnectionError(strings.getString(R.string.fastest_none))
                    return@withContext
                }
                // 1.0.14: ten candidates, not five — same reason as
                // connect() above: the top five by TCP ping can all
                // be Cloudflare members whose TLS is killed.
                // 1.0.16 (audit UI-3): the sweep itself set CONNECTING
                // and startService's 30 s dedup guard would swallow
                // this handoff when the last tap was recent — the
                // sweep IS the fresh intent, so the guard resets.
                lastConnectAt = 0L
                handedOff = true
                startService(emptyList(), ranked.take(10).map { it.link })
            }
            } finally {
                // 1.0.4 (U-5): the testing state always resets — even
                // when the sweep is cancelled or fails — and the
                // results measured so far are kept, like testAll does.
                // The Main switch is NonCancellable so the reset itself
                // is not skipped by the cancel.
                if (results.isNotEmpty()) repo.updatePings(results)
                withContext(NonCancellable + Dispatchers.Main) {
                    refreshProfiles()
                    _testingIds.value = emptySet()
                    _isTesting.value = false
                    testJob = null
                    // 1.0.16 (audit UI-2): a cancelled sweep used to
                    // leave the UI stuck on CONNECTING forever — no
                    // service was ever started, so no broadcast would
                    // clear it. Reset only when nothing handed off.
                    if (!handedOff && _connection.value.state == ConnState.CONNECTING) {
                        _connection.update { it.copy(state = ConnState.DISCONNECTED, detail = "") }
                    }
                }
            }
        }
    }

    // ---- Auto (3.2.8, Damavand-faithful) ----
    /** The display label of one group (for the Auto card + notification). */
    fun groupLabel(groupKey: String): String = when (groupKey) {
        "__all__" -> strings.getString(R.string.servers_group_all)
        "" -> strings.getString(R.string.servers_group_manual)
        else -> _subscriptions.value.firstOrNull { it.id == groupKey }?.displayName
            ?: _subscriptions.value.firstOrNull { it.url == groupKey }?.displayName
            ?: groupKey.substringAfter("://").substringBefore("/")
    }

    /**
     * Connect through an Auto entry: the core measures the group's
     * members itself and keeps switching to the healthiest one.
     * One member still connects as Auto (1.0.20 audit B-4): the
     * service's Auto branch accepts a single member now, so the
     * group keeps its Auto identity and never falls back to other
     * servers outside the group.
     */
    fun connectToAuto(autoId: String) {
        val groupKey = try {
            AutoSelectIds.groupKeyOf(autoId)
        } catch (_: IllegalArgumentException) {
            // 1.0.20 (audit): an invalid Auto id silently did
            // nothing — the user tapped Auto and nothing happened.
            setConnectionError(strings.getString(R.string.err_generic))
            return
        }
        // Only profiles that can be an autoselect member outbound: an
        // Aether profile (aether://) or a full custom JSON config has no
        // single outbound, and buildAutoSelect refuses the WHOLE group
        // when one member does not build — so one Aether/custom profile
        // in "All" (or a sub) made every Auto connect fail.
        val members = profilesForGroup(groupKey).filter { !it.isAether && it.proto != "custom" }
        if (members.isEmpty()) {
            // 1.0.20 (audit): a group holding only Aether profiles
            // used to report fastest_none ("no server") — the lone
            // Aether member connects fine through the Aether path.
            val aetherOnly = profilesForGroup(groupKey).filter { it.isAether }
            if (aetherOnly.size == 1) {
                selectAuto(autoId)
                startService(
                    listOf(aetherOnly[0].link),
                    // 1.0.28 (audit-1027): keep the Auto identity
                    // like StartIntent does — without it the lone
                    // member connected as a manual pick.
                    autoSelect = true,
                    autoId = autoId,
                    aether = true,
                    profileId = aetherOnly[0].id,
                    displayName = strings.getString(R.string.auto_card_title, groupLabel(groupKey)),
                )
                return
            }
            if (aetherOnly.size > 1) {
                setConnectionError(strings.getString(R.string.conn_auto_aether_multi))
                return
            }
            setConnectionError(strings.getString(R.string.fastest_none))
            return
        }
        // Wave B item 6: drop members whose exit country the user
        // excluded. A member with no known country (blank
        // countryCode) is never dropped — there is nothing to match
        // it against. When the exclusion would empty the group,
        // refuse with a plain message instead of connecting a group
        // the user explicitly ruled out (and before selectAuto, so
        // the refused tap does not change the selection).
        val eligible = members.filter { p ->
            p.countryCode.isBlank() || p.countryCode.uppercase() !in autoExcludedCache
        }
        if (eligible.isEmpty()) {
            setConnectionError(strings.getString(R.string.auto_no_members_after_exclusion))
            return
        }
        selectAuto(autoId)
        startService(
            eligible.map { it.link },
            autoSelect = true,
            autoId = autoId,
            displayName = strings.getString(R.string.auto_card_title, groupLabel(groupKey)),
        )
    }

    /** Connect to one specific profile (used by the Servers tab). */
    fun connectTo(profile: Profile) {
        selectProfile(profile.id)
        // 1.0.20 (audit UI-29): connect() refuses Aether in root mode
        // and starts Aether through its own path — connectTo() ignored
        // both and handed every link to DMcore. Mirror connect() here.
        if (profile.isAether) {
            if (isRootModeNow()) {
                setConnectionError(strings.getString(R.string.aether_root_unsupported))
                return
            }
            startService(listOf(profile.link), aether = true, manual = true, profileId = profile.id)
            return
        }
        startService(listOf(profile.link), manual = true, profileId = profile.id)
    }

    /** Connect to a chain: its member links, in entry-first order.
     * 1.0.20 (audit UI-28): a chain is all-or-nothing — a missing
     * member used to be silently dropped (mapNotNull) and a chain
     * pruned below two members silently did nothing. Report both
     * instead of connecting a shorter chain than the user picked. */
    fun connectToChain(chain: Chain) {
        selectChain(chain.id)
        val members = chain.memberIds.map { id ->
            _profiles.value.firstOrNull { it.id == id }
        }
        if (members.any { it == null }) {
            setConnectionError(strings.getString(R.string.chain_broken))
            return
        }
        val links = members.filterNotNull().map { it.link }
        if (links.size < 2) {
            setConnectionError(strings.getString(R.string.err_generic))
            return
        }
        // 1.0.20 (audit): the chain path never checked root mode
        // for an Aether hop, unlike connect() and connectTo() — an
        // Aether hop in root mode is refused the same way.
        if (members.filterNotNull().any { it.isAether } && isRootModeNow()) {
            setConnectionError(strings.getString(R.string.aether_root_unsupported))
            return
        }
        startService(links, chainId = chain.id, displayName = chain.name)
    }

    fun disconnect() {
        // 1.0.4 (U-4): reset the state optimistically — the old code
        // waited for the service broadcast, so a dead service left the
        // UI showing a frozen CONNECTED forever. The service still
        // broadcasts its own state afterwards, which wins if it differs.
        sessionStartMs = 0L
        _bestSessionPing.value = -1
        _connection.update {
            // 1.0.16 (audit UI-6): the old copy kept the last session's
            // ping, speeds, totals and exit — Home showed "84 ms" and
            // "1.2 GB session" while DISCONNECTED until the next
            // connect. (The service clears its own copies in
            // stopTunnel, so its final broadcast cannot resurrect them.)
            it.copy(
                state = ConnState.DISCONNECTED, detail = "", elapsedSeconds = 0,
                pingMs = -1, downSpeed = 0, upSpeed = 0, totalDown = 0, totalUp = 0,
                location = "", countryCode = "", ip = "", isp = "",
                connectedProfileId = null, connectedProfileName = null,
                connectedAutoId = null,
            )
        }
        val intent = Intent(context, LiteVpnService::class.java).apply {
            action = LiteVpnService.ACTION_STOP
        }
        context.startService(intent)
    }

    /** True when the system VPN permission is already granted. */
    fun vpnPrepared(): Boolean = VpnService.prepare(context) == null

    // autoConnectOnce() ran already for this ViewModel (it outlives
    // activity recreation).
    private var autoConnectTried = false

    /** One auto-connect attempt on launch (spec §7.1): once, then stop on failure.
     * 1.0.20 (audit UI-26): the flag used to be consumed before the
     * async profile load and the service's ACTION_QUERY reply — an
     * empty profile list or a not-yet-arrived "already connected"
     * state made it no-op for the whole process lifetime, or tore
     * down a live tunnel. Wait for the first profile load (5 s cap)
     * and read the service's in-process static flag instead of
     * trusting a reply that may not have arrived yet. */
    fun autoConnectOnce() {
        if (autoConnectTried) return
        viewModelScope.launch {
            if (!settings.autoConnectNow()) {
                autoConnectTried = true
                return@launch
            }
            val deadline = System.currentTimeMillis() + 5_000
            while (_profiles.value.isEmpty() && System.currentTimeMillis() < deadline) {
                kotlinx.coroutines.delay(100)
            }
            autoConnectTried = true
            // 1.0.20 (audit): the old code silently gave up when
            // profiles were still empty after the 5 s cap and
            // consumed the once-flag — auto-connect on with no
            // servers said nothing at all.
            if (_profiles.value.isEmpty()) {
                setConnectionError(strings.getString(R.string.fastest_none))
                return@launch
            }
            if (LiteVpnService.tunnelRunning) return@launch
            if (_connection.value.state != ConnState.DISCONNECTED) return@launch
            // 1.0.20 (audit): the old code unconditionally called
            // connectFastest, ignoring a deliberately selected
            // profile, chain or Auto entry on launch. Honour the
            // selection the way the ring does.
            connect()
        }
    }

    // ---- test all ----

    fun testAll(onDone: (() -> Unit)? = null) {
        if (_isTesting.value) return
        // 3.2.12 (Amir): test ONLY the selected group's configs — the
        // subscription (or Manual) the user is looking at — not every
        // config in the app. ("__all__" still means every config.)
        val list = profilesForGroup(effectiveGroupKey())
        if (list.isEmpty()) return
        _isTesting.value = true
        _testProgress.value = 0 to list.size
        _testingIds.value = list.map { it.id }.toSet()
        // 3.2.18 (#62): the job is kept so the user can cancel the
        // sweep — see cancelTestAll().
        testJob = viewModelScope.launch(Dispatchers.IO) {
            // 3.2.0: cap the parallel tests (PattNG real-ping concurrency).
            val concurrency = try {
                settings.realPingConcurrencyNow()
            } catch (_: Exception) {
                5
            }
            val semaphore = kotlinx.coroutines.sync.Semaphore(concurrency)
            // 3.2.11 (PattNG prefer-IPv6): resolved once per test-all run.
            val preferIpv6 = try {
                settings.preferIpv6Now()
            } catch (_: Exception) {
                false
            }
            // 3.2.13 (PattNG AetherDelayTester): the Aether listen port
            // and the delay-test URL, once per run, for the Aether
            // profiles the sweep now measures through a test tunnel.
            val aetherPort = try {
                settings.aetherListenPortNow()
            } catch (_: Exception) {
                AetherArgs.SOCKS_PORT
            }
            val testUrl = try {
                settings.testUrlNow()
            } catch (_: Exception) {
                "https://www.google.com/generate_204"
            }
            // 3.1.1 — ping in parallel, but collect the results and
            // save ONCE at the end: per-profile updatePing from parallel
            // coroutines raced on profiles.json and wiped every config
            // on-device (3.1.0). The file itself is also locked +
            // atomically written now (ProfileRepository).
            val results = java.util.concurrent.ConcurrentHashMap<String, Long>()
            try {
                val jobs = list.map { profile ->
                    launch {
                        semaphore.withPermit {
                            // 1.0.16 (audit UI-23): beside a live Aether
                            // session an Aether profile is UNTESTABLE,
                            // not failed — recording -1 painted the row
                            // red and could even get it deleted as
                            // "invalid". Record nothing for it.
                            val ping: Long? = if (profile.isAether) {
                                // 3.2.13 (PattNG AetherDelayTester): measured
                                // through a test tunnel, not the server ping
                                // — the core has no server to ping. Refused
                                // beside a live Aether session; the tester
                                // serialises the Aether profiles itself.
                                if (aetherSessionLive()) null
                                else AetherDelayTester.measure(
                                    context,
                                    AetherSettings.fromJson(profile.aetherJson),
                                    aetherPort,
                                    testUrl,
                                )
                            } else {
                                PingTester.ping(profile, preferIpv6)
                            }
                            if (ping != null) results[profile.id] = ping
                            withContext(Dispatchers.Main) {
                                _testingIds.update { it - profile.id }
                                val (done, total) = _testProgress.value
                                _testProgress.value = (done + 1) to total
                            }
                        }
                    }
                }
                jobs.forEach { it.join() }
            } finally {
                // 3.2.18 (#62): results measured so far are kept even
                // when cancelled, and the testing state always resets
                // — without this a cancel would leave the pill stuck
                // on "Testing…". The Main switch is NonCancellable so
                // the reset itself is not skipped by the cancel.
                if (results.isNotEmpty()) repo.updatePings(results)
                withContext(NonCancellable + Dispatchers.Main) {
                    refreshProfiles()
                    _testingIds.value = emptySet()
                    _isTesting.value = false
                    testJob = null
                }
            }
            // Reached only on a full run — a cancel throws out of the
            // try above, so post-test actions (onDone) are skipped.
            withContext(Dispatchers.Main) { onDone?.invoke() }
        }
    }

    /**
     * Test all with REAL ping (3.2.0, PattNG TestAllRealPing): a real
     * tunnel test per profile — the delay-test URL fetched through the
     * profile's own DMcore instance. Sequential (the core is a singleton)
     * and refused while connected, because starting a test instance
     * would stop the live tunnel.
     *
     * Wave B (item 2): [onDone] runs after a full sweep, like
     * [testAll]'s — the subscription auto-actions (sort / remove)
     * now hang off the RealPing results instead of the TCP sweep.
     */
    fun testAllRealPing(onDone: (() -> Unit)? = null) {
        if (_isTesting.value) return
        if (_connection.value.state == ConnState.CONNECTED ||
            _connection.value.state == ConnState.CONNECTING
        ) return
        // 3.2.10 (Aether): Aether profiles have no server to test.
        // 3.2.12 (Amir): same scoping as testAll — only the selected
        // group's configs, not every config in the app.
        val list = profilesForGroup(effectiveGroupKey()).filter { !it.isAether }
        if (list.isEmpty()) return
        _isTesting.value = true
        _testProgress.value = 0 to list.size
        _testingIds.value = list.map { it.id }.toSet()
        // 3.2.18 (#62): the job is kept so the user can cancel the
        // sweep — see cancelTestAll().
        testJob = viewModelScope.launch(Dispatchers.IO) {
            val geoReady = GeoDownloader(context).isReady()
            val settingsSnapshot = try {
                settings.dmcoreSettingsNow(RoutingStore(context))
            } catch (_: Exception) {
                DMcoreConfig.DMcoreSettings()
            }
            val testUrl = try { settings.testUrlNow() } catch (_: Exception) {
                "https://www.google.com/generate_204"
            }
            // Wave B item 6: the geo provider for the exit-country
            // lookup realPingOne does per profile (the same provider
            // as the home pill's exit lookup).
            val ipApiUrl = try { settings.ipApiUrlNow() } catch (_: Exception) {
                "https://ipinfo.io/json"
            }
            val results = mutableMapOf<String, Long>()
            val countries = mutableMapOf<String, String>()
            try {
                for (profile in list) {
                    // 3.2.18 (#62): stop between profiles when cancelled.
                    currentCoroutineContext().ensureActive()
                    val (ping, country) = realPingOne(profile, geoReady, settingsSnapshot, testUrl, ipApiUrl)
                    results[profile.id] = ping
                    if (country.isNotBlank()) countries[profile.id] = country
                    withContext(Dispatchers.Main) {
                        _testingIds.update { it - profile.id }
                        val (done, total) = _testProgress.value
                        _testProgress.value = (done + 1) to total
                    }
                }
            } finally {
                // 3.2.18 (#62): results measured so far are kept even
                // when cancelled, and the testing state always resets
                // (same shape as testAll above).
                if (results.isNotEmpty()) repo.updatePings(results)
                // Wave B item 6: the exit countries measured alongside
                // the pings land in the same batched save.
                if (countries.isNotEmpty()) repo.updateProfileCountries(countries)
                withContext(NonCancellable + Dispatchers.Main) {
                    refreshProfiles()
                    _testingIds.value = emptySet()
                    _isTesting.value = false
                    testJob = null
                }
            }
            // Reached only on a full run — a cancel throws out of the
            // try above, so post-test actions (onDone) are skipped.
            withContext(Dispatchers.Main) { onDone?.invoke() }
        }
        realPingJob = testJob
    }

    /** One real tunnel test: fetch the test URL through this profile.
     * Returns the ping plus the exit country code ("", when the ping
     * failed or the country is already known — Wave B item 6: a
     * RealPing sweep is what first learns a profile's exit country,
     * from the same tunnel the ping just used). */
    // 3.2.18 (#62): this is now a SUSPEND function and cooperative —
    // a cancel ends the SOCKS wait and aborts the in-flight fetch
    // instead of blocking up to the 8 s read timeout. The finally
    // below still stops the test DMcore core on every path.
    private suspend fun realPingOne(
        profile: Profile,
        geoReady: Boolean,
        settingsSnapshot: DMcoreConfig.DMcoreSettings,
        testUrl: String,
        ipApiUrl: String,
    ): Pair<Long, String> {
        currentCoroutineContext().ensureActive()
        // The service is not running here (testAllRealPing refuses while
        // connected), so the fixed test port 1180 cannot collide.
        val cfg = DMcoreConfig.buildLinks(listOf(profile.link), 1180, geoReady, settingsSnapshot)
            ?: return -1L to ""
        if (!DMcoreController.start(cfg)) return -1L to ""
        return try {
            val t0 = System.currentTimeMillis()
            while (System.currentTimeMillis() - t0 < 3000) {
                try {
                    java.net.Socket().use {
                        it.connect(java.net.InetSocketAddress("127.0.0.1", 1180), 300)
                    }
                    break
                } catch (_: Exception) {
                    delay(200)
                }
            }
            currentCoroutineContext().ensureActive()
            val fetchStart = System.currentTimeMillis()
            val proxy = java.net.Proxy(
                java.net.Proxy.Type.SOCKS,
                java.net.InetSocketAddress("127.0.0.1", 1180)
            )
            val conn = java.net.URL(testUrl).openConnection(proxy) as java.net.HttpURLConnection
            conn.connectTimeout = 8000
            conn.readTimeout = 8000
            conn.instanceFollowRedirects = false
            // 3.2.18 (#62): responseCode is a blocking call, so the
            // fetch runs inside suspendCancellableCoroutine — cancelling
            // the test disconnects the connection at once instead of
            // waiting out the read timeout. (Only the resume(value,
            // onCancellation) member exists in coroutines 1.8.1 — there
            // is no resumeWithException — so a failed fetch resumes
            // with a non-2xx sentinel, which reads as "no ping".)
            val code = suspendCancellableCoroutine { cont ->
                cont.invokeOnCancellation {
                    try { conn.disconnect() } catch (_: Exception) { }
                }
                try {
                    val c = conn.responseCode
                    if (cont.isActive) cont.resume(c, null)
                } catch (_: Exception) {
                    if (cont.isActive) cont.resume(-1, null)
                }
            }
            conn.disconnect()
            if (code == 204 || code == 200) {
                val ping = System.currentTimeMillis() - fetchStart
                // Wave B item 6: the tunnel is up — ask where it exits,
                // but only when this profile has no country yet, so a
                // repeat sweep costs no extra fetch per profile.
                val country = if (profile.countryCode.isBlank()) {
                    fetchExitCountryCode(proxy, ipApiUrl)
                } else ""
                ping to country
            } else -1L to ""
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            -1L to ""
        } finally {
            DMcoreController.stop()
        }
    }

    /**
     * Wave B item 6 — the exit country of one RealPing test, through
     * the same SOCKS proxy the test just used. The configured ipApiUrl
     * goes first (the provider the user already trusts for the home
     * pill's exit lookup); ip-api.com is the fallback. Any failure
     * returns "" — a missing country never fails the ping.
     */
    private fun fetchExitCountryCode(proxy: java.net.Proxy, ipApiUrl: String): String {
        val urls = listOfNotNull(
            ipApiUrl.trim().takeIf { it.isNotBlank() },
            "http://ip-api.com/json/?fields=status,countryCode",
        ).distinct()
        for (url in urls) {
            val code = try {
                val conn = java.net.URL(url).openConnection(proxy) as java.net.HttpURLConnection
                conn.connectTimeout = 5000
                conn.readTimeout = 5000
                conn.setRequestProperty("User-Agent", "Damavand")
                try {
                    if (conn.responseCode != 200) continue
                    // 8 KiB cap: the answer is a few hundred bytes
                    // (a bounded manual read — readNBytes needs API 33).
                    val body = conn.inputStream.use { stream ->
                        val out = java.io.ByteArrayOutputStream()
                        val buf = ByteArray(1024)
                        var remaining = 8192
                        while (remaining > 0) {
                            val n = stream.read(buf, 0, minOf(buf.size, remaining))
                            if (n < 0) break
                            out.write(buf, 0, n)
                            remaining -= n
                        }
                        String(out.toByteArray(), Charsets.UTF_8)
                    }
                    parseExitCountryCode(url, body)
                } finally {
                    conn.disconnect()
                }
            } catch (_: Exception) {
                null
            } ?: continue
            if (code.length == 2) return code
        }
        return ""
    }

    /** One geo answer → its uppercase 2-letter country code, or null. */
    private fun parseExitCountryCode(url: String, body: String): String? {
        val j = try {
            org.json.JSONObject(body)
        } catch (_: Exception) {
            return null
        }
        val code = when {
            url.contains("ip-api.com") -> {
                if (j.optString("status") == "fail") return null
                j.optString("countryCode")
            }
            url.contains("ipwho.is") -> j.optString("country_code")
            url.contains("ipapi.co") -> j.optString("country_code")
            else -> j.optString("country") // ipinfo.io + custom (ipinfo shape)
        }.trim().uppercase()
        return code.takeIf { it.length == 2 && it.all { ch -> ch.isLetter() } }
    }

    // ---- 3.2.0 (PattNG more menu) ----

    /** Restart the service with the current selection (PattNG RestartService). */
    fun restartService() {
        val wasActive = _connection.value.state == ConnState.CONNECTED ||
            _connection.value.state == ConnState.CONNECTING
        if (!wasActive) {
            connect()
            return
        }
        viewModelScope.launch {
            // 1.0.7 (U-7): the old code waited a fixed 1.5 s and only
            // reconnected when the state was exactly DISCONNECTED —
            // a slow DMcore stop (or an ERROR state) meant the restart
            // silently never happened. Wait for the service's own
            // stopped broadcast, then reconnect unconditionally: a
            // failed reconnect reports itself through the connection
            // state, so there is always feedback now.
            // 1.0.20 (audit): the wait result was discarded — on an
            // 8 s stop timeout it reconnected while the old tunnel
            // might still be stopping. Refuse instead of stacking
            // two sessions.
            if (!disconnectAndWait()) {
                setConnectionError(strings.getString(R.string.conn_service_start_failed))
                return@launch
            }
            connect()
        }
    }

    /** Delete every profile and chain (PattNG DeleteAll). */
    fun deleteAllProfiles() {
        val ids = _profiles.value.map { it.id }.toSet()
        if (ids.isEmpty()) return
        val isActive = _connection.value.state == ConnState.CONNECTED ||
            _connection.value.state == ConnState.CONNECTING
        viewModelScope.launch {
            // 1.0.7 (U-8): the tunnel must be down BEFORE the delete —
            // disconnect() is async, and deleting first left the live
            // selection deleted while the tunnel still ran on it.
            // 1.0.28 (audit-1027 #261): mirror restartService() — a
            // stop that never acks while the tunnel is still up
            // refuses the delete instead of deleting under it.
            if (isActive && !disconnectAndWait() && LiteVpnService.tunnelRunning) {
                setConnectionError(strings.getString(R.string.conn_service_start_failed))
                return@launch
            }
            withContext(Dispatchers.IO) {
                ids.forEach { repo.deleteProfile(it) }
                repo.loadChains().forEach { repo.deleteChain(it.id) }
                withContext(Dispatchers.Main) {
                    _selectedId.value = null
                    viewModelScope.launch { settings.setSelectedProfileId(null) }
                    refreshProfiles()
                    refreshChains()
                }
            }
        }
    }

    /** Delete duplicate profiles, keeping the first of each link (PattNG DeleteDuplicate). */
    fun deleteDuplicateProfiles() {
        val seen = mutableSetOf<String>()
        val dupIds = _profiles.value.filter { !seen.add(it.link) }.map { it.id }.toSet()
        deleteProfiles(dupIds)
    }

    /**
     * Delete invalid profiles (PattNG DeleteInvalid): unparseable links
     * only. 1.0.16 (audit DATA-1): the old second condition deleted any
     * profile that merely failed its last ping sweep (ping -1) — a
     * temporarily-down server was permanently deleted AND blocklisted,
     * so a refresh could never bring it back. A failed ping is not an
     * invalid profile.
     */
    fun deleteInvalidProfiles() {
        val badIds = _profiles.value.filter {
            // 3.2.10 (Aether): an Aether profile's link is not a
            // share link — it is never invalid by the parser.
            !it.isAether && DMcoreConfig.parse(it.link) == null
        }.map { it.id }.toSet()
        deleteProfiles(badIds)
    }

    /** All profile links, one per line, for the share sheet (PattNG ExportAll). */
    fun exportAllText(): String = _profiles.value.joinToString("\n") { it.link }

    /** Persist the stored order fastest-first (PattNG auto-sort after test). */
    fun sortProfilesByPing() {
        viewModelScope.launch(Dispatchers.IO) {
            // 3.2.16 (#53): one atomic load-transform-save, so a
            // subscription refresh landing mid-sort is not lost.
            repo.updateProfiles { profiles ->
                profiles.sortedWith(
                    compareBy<Profile> { it.lastPingMs <= 0 }.thenBy { it.lastPingMs }
                )
            }
            withContext(Dispatchers.Main) { refreshProfiles() }
        }
    }

    /**
     * True while the live session runs on an Aether core (3.2.13): an
     * Aether delay test must not start then — AetherEngine.start stops
     * any running session first and would kill the tunnel.
     */
    private fun aetherSessionLive(): Boolean {
        val state = _connection.value.state
        if (state != ConnState.CONNECTED && state != ConnState.CONNECTING) return false
        if (selectedProfile?.isAether == true) return true
        val chain = selectedChain ?: return false
        return chain.memberIds.any { id ->
            _profiles.value.firstOrNull { it.id == id }?.isAether == true
        }
    }

    /** Ping one profile (3.0.0, PattNG per-config test). */
    fun testOne(profile: Profile) {
        if (profile.id in _testingIds.value) return
        _testingIds.update { it + profile.id }
        viewModelScope.launch(Dispatchers.IO) {
            // 1.0.16 (audit UI-23): see testAll — an untestable Aether
            // profile records nothing, not a -1 failure.
            val ping: Long? = if (profile.isAether) {
                // 3.2.13 (PattNG AetherDelayTester): a test tunnel on
                // the Aether listen port; refused beside a live Aether
                // session, whose core holds that port.
                if (aetherSessionLive()) null
                else AetherDelayTester.measure(
                    context,
                    AetherSettings.fromJson(profile.aetherJson),
                    try { settings.aetherListenPortNow() } catch (_: Exception) { AetherArgs.SOCKS_PORT },
                    try { settings.testUrlNow() } catch (_: Exception) { "https://www.google.com/generate_204" },
                )
            } else {
                // 3.2.11 (PattNG prefer-IPv6).
                val preferIpv6 = try {
                    settings.preferIpv6Now()
                } catch (_: Exception) {
                    false
                }
                PingTester.ping(profile, preferIpv6)
            }
            if (ping != null) repo.updatePing(profile.id, ping)
            withContext(Dispatchers.Main) {
                refreshProfiles()
                _testingIds.update { it - profile.id }
            }
        }
    }

    /** Delete one profile (3.0.0, PattNG delete): disconnect first when
     *  it is the active selection, then delete + fix the selection. */
    fun deleteProfile(profile: Profile) {
        val isSelected = _selectedId.value == profile.id
        val isActive = _connection.value.state == ConnState.CONNECTED ||
            _connection.value.state == ConnState.CONNECTING
        if (isSelected && isActive) disconnect()
        viewModelScope.launch(Dispatchers.IO) {
            repo.deleteProfile(profile.id)
            withContext(Dispatchers.Main) {
                if (isSelected) {
                    // 1.0.20 (audit): deleting the selected profile
                    // used to re-select the first profile in list
                    // order — the next ring tap connected a server
                    // the user never picked. Clear it instead.
                    clearSelection()
                }
                refreshProfiles()
                refreshChains()
                // The selected chain may have lost a member (or been
                // deleted by the prune); clear a stale chain selection.
                if (_selectedId.value?.startsWith("chain:") == true && selectedChain == null) {
                    clearSelection()
                }
            }
        }
    }

    /** Delete a chain (3.0.0, PattNG delete). */
    fun deleteChain(id: String) {
        val isSelected = _selectedId.value == "chain:$id"
        val isActive = _connection.value.state == ConnState.CONNECTED ||
            _connection.value.state == ConnState.CONNECTING
        if (isSelected && isActive) disconnect()
        viewModelScope.launch(Dispatchers.IO) {
            repo.deleteChain(id)
            withContext(Dispatchers.Main) {
                if (isSelected) {
                    clearSelection()
                }
                refreshChains()
            }
        }
    }

    /**
     * Replace a chain's members (1.0.6, PattNG P76 chain detail
     * editor). Fewer than two members left deletes the chain
     * instead — a one-member chain is just the profile itself
     * (same rule as pruneChains).
     */
    fun updateChainMembers(id: String, memberIds: List<String>) {
        if (memberIds.size < 2) {
            deleteChain(id)
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            repo.updateChain(id, memberIds)
            withContext(Dispatchers.Main) { refreshChains() }
        }
    }

    // ---- subscriptions ----

    fun addSubscription(url: String, name: String = "") {
        if (_subImport.value == SubImportState.Adding) return
        _subImport.value = SubImportState.Adding
        viewModelScope.launch(Dispatchers.IO) {
            val result = repo.addSubscription(url, name)
            // 1.0.11 (§8): save-first — a NetworkError may mean the
            // sub was saved and the fetch failed. The list on disk
            // decides which it is; read it here, on IO, not on Main.
            val savedUnreachableName =
                if (result is ProfileRepository.FetchResult.NetworkError) {
                    repo.loadSubscriptions()
                        .firstOrNull { it.url == url.trim() }
                        ?.let { it.name.ifBlank { it.displayName } }
                } else null
            // 1.0.20 (audit): the Added toast's name + count, resolved
            // here on IO against the NORMALIZED stored URL — the raw
            // typed URL may not match the stored one. A pasted config
            // link has no subscription row at all: mark it single so
            // the toast does not call it a "subscription".
            val isSingleLink = !url.trim().startsWith("http://") &&
                !url.trim().startsWith("https://")
            val addedNameCount =
                if (result is ProfileRepository.FetchResult.Ok) {
                    if (isSingleLink) {
                        "" to result.profiles.size
                    } else {
                        val norm = repo.normalizeSubUrl(url.trim())
                        val sub = repo.loadSubscriptions()
                            .firstOrNull { it.url == norm }
                        (sub?.let { it.name.ifBlank { it.displayName } }.orEmpty()) to result.profiles.size
                    }
                } else null
            withContext(Dispatchers.Main) {
                _subImport.value = when (result) {
                    is ProfileRepository.FetchResult.Ok -> SubImportState.Added(
                        addedNameCount?.first.orEmpty(),
                        addedNameCount?.second ?: 0,
                        single = isSingleLink
                    )
                    ProfileRepository.FetchResult.NetworkError ->
                        if (savedUnreachableName != null) {
                            SubImportState.SavedUnreachable(savedUnreachableName)
                        } else {
                            SubImportState.Failed(R.string.sub_import_failed_network)
                        }
                    is ProfileRepository.FetchResult.HttpError ->
                        SubImportState.Failed(R.string.sub_import_failed_http, result.status)
                    is ProfileRepository.FetchResult.NoUsableLinks ->
                        if (result.skippedUnsupported > 0) {
                            SubImportState.Failed(
                                R.string.sub_import_failed_unsupported,
                                result.skippedUnsupported
                            )
                        } else {
                            SubImportState.Failed(R.string.sub_import_failed_empty)
                        }
                    ProfileRepository.FetchResult.SingleLinkInvalid ->
                        SubImportState.Failed(R.string.sub_import_failed_single)
                }
                if (result is ProfileRepository.FetchResult.Ok ||
                    _subImport.value is SubImportState.SavedUnreachable
                ) {
                    refreshProfiles()
                    refreshSubscriptions()
                }
            }
        }
    }

    fun resetSubImport() {
        _subImport.value = SubImportState.Idle
    }

    /** Add one hand-built config link (3.2.0 manual editor): goes
     * straight to the link parser, never through the subscription
     * fetcher — so http:// proxy links are not mistaken for subs. */
    fun addManualLink(link: String, onResult: (Boolean) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val result = repo.addSingleLinks(link.trim())
            val ok = result is ProfileRepository.FetchResult.Ok &&
                (result as ProfileRepository.FetchResult.Ok).profiles.isNotEmpty()
            if (ok) refreshProfiles()
            withContext(Dispatchers.Main) { onResult(ok) }
        }
    }

    /** Add a standalone Aether profile (3.2.10): its link is
     * "aether://<uuid>" and its settings ride in aetherJson — the
     * link parser never sees it. */
    fun addAetherProfile(name: String, settings: AetherSettings, onResult: (Profile?) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val profile = Profile.aether(
                name.trim().ifEmpty { "Aether" },
                AetherSettings.toJson(settings),
            )
            repo.updateProfiles { it + profile }
            withContext(Dispatchers.Main) {
                refreshProfiles()
                onResult(profile)
            }
        }
    }

    /** Update an Aether profile's name and settings (3.2.10). */
    fun updateAetherProfile(id: String, name: String, settings: AetherSettings) {
        viewModelScope.launch(Dispatchers.IO) {
            val old = repo.loadProfiles().firstOrNull { it.id == id } ?: return@launch
            repo.updateProfile(
                old.copy(
                    name = name.trim().ifEmpty { old.name },
                    aetherJson = AetherSettings.toJson(settings),
                )
            )
            withContext(Dispatchers.Main) { refreshProfiles() }
        }
    }

    // -- WARP keys (3.2.11, PattNG ServerAetherKeysActivity) ------------

    /** The SOCKS port of the DMcore the keys renewal dials out through, when it names an exit-node profile. */
    private val renewExitPort = 10825

    /** Loads the keys page's settings and the keys in use (call when the keys dialog opens). The log starts fresh,
     * like PattNG's page, and the keys in use are its first lines. */
    fun loadAetherKeys() {
        viewModelScope.launch(Dispatchers.IO) {
            _aetherKeysSettings.value = settings.aetherKeysSettingsNow()
            _aetherKeysCoreAvailable.value = AetherEngine.isSupported(context)
            _aetherKeysLog.value = emptyList()
            aetherKeysShown.clear()
            showAetherKeys(AetherIdentityManager.keys(context), onlyChanges = false)
        }
    }

    /** Saves one change of the keys page's settings (the dialog calls this on every edit). While a run is going,
     * what it was started with stays on show. */
    fun setAetherKeysSettings(next: AetherKeysSettings) {
        if (_aetherKeysRenewing.value) return
        if (next == _aetherKeysSettings.value) return
        _aetherKeysSettings.value = next
        viewModelScope.launch { settings.setAetherKeysSettings(next.toJson()) }
    }

    /** Takes [command] as written by hand; written back to the one the settings give, it follows the settings again. */
    fun setAetherKeysCommand(command: String) {
        val current = _aetherKeysSettings.value
        setAetherKeysSettings(current.copy(command = if (command.trim() == AetherKeys.builtCommand(current)) "" else command))
    }

    /** Drops the command written by hand, so that the settings make the command again. */
    fun useAetherKeysSettings() {
        setAetherKeysSettings(_aetherKeysSettings.value.copy(command = ""))
    }

    /** Shows each of [keys], or with [onlyChanges] only those whose identity is not the one the log showed last. */
    private fun showAetherKeys(keys: List<AetherKey>, onlyChanges: Boolean) {
        for (key in keys) {
            if (onlyChanges && key.file in aetherKeysShown && aetherKeysShown[key.file] == key.identity) continue
            aetherKeysShown[key.file] = key.identity
            aetherKeysAppendLog(aetherKeyLine(key))
        }
    }

    /** The log line of [key], named after its file: its device and addresses, or that there is none yet. */
    private fun aetherKeyLine(key: AetherKey): String {
        val readyRes: Int
        val missingRes: Int
        when (key.file) {
            AetherIdentityManager.WIREGUARD_FILE -> {
                readyRes = R.string.aether_log_wireguard_key_ready
                missingRes = R.string.aether_log_wireguard_key_missing
            }
            AetherIdentityManager.WIREGUARD_INNER_FILE -> {
                readyRes = R.string.aether_log_wireguard_inner_key_ready
                missingRes = R.string.aether_log_wireguard_inner_key_missing
            }
            AetherIdentityManager.MASQUE_FILE -> {
                readyRes = R.string.aether_log_masque_key_ready
                missingRes = R.string.aether_log_masque_key_missing
            }
            AetherIdentityManager.MASQUE_INNER_FILE -> {
                readyRes = R.string.aether_log_masque_inner_key_ready
                missingRes = R.string.aether_log_masque_inner_key_missing
            }
            else -> {
                readyRes = R.string.aether_log_gool_key_ready
                missingRes = R.string.aether_log_gool_key_missing
            }
        }
        val identity = key.identity
        return if (identity == null) {
            strings.getString(missingRes)
        } else {
            val device = identity.deviceId.let { if (it.length > 8) it.take(8) + "…" else it }
            strings.getString(readyRes, device, identity.ipv4, identity.ipv6)
        }
    }

    /** Clears the keys page's notice (the dialog calls this once shown). */
    fun clearAetherKeysNotice() {
        _aetherKeysNotice.value = null
    }

    private fun aetherKeysAppendLog(line: String) {
        _aetherKeysLog.update { (it + line).takeLast(200) }
    }

    /**
     * Gets new keys as the settings say: registers them with a run of the core, which dials out through the exit-node
     * of the settings, and puts them in place of the keys in use once all of them are ready.
     *
     * Lite adaptations (PattNG renews through a second DMcore instance; Lite has none):
     * - While a tunnel is connected the renewal is refused: the exit DMcore the run needs would end the tunnel, and
     *   the keys in use belong to the running session.
     * - With an exit-node profile named, the exit runs on Lite's own DMcoreController on [renewExitPort] and is
     *   stopped again after the run, whatever the outcome.
     */
    fun renewAetherKeys() {
        if (_aetherKeysRenewing.value) return
        val current = _aetherKeysSettings.value
        AetherKeys.problem(current)?.let { problem ->
            _aetherKeysNotice.value = strings.getString(
                when (problem) {
                    AetherKeys.Problem.INVALID_ENROLL_ADDRESS -> R.string.aether_keys_invalid_enroll_address
                    AetherKeys.Problem.INVALID_API_SNI -> R.string.aether_keys_invalid_api_sni
                    AetherKeys.Problem.INVALID_API_HOST -> R.string.aether_keys_invalid_api_host
                    AetherKeys.Problem.INVALID_FRAGMENT -> R.string.aether_keys_invalid_fragment
                    AetherKeys.Problem.INVALID_ECH_DNS -> R.string.aether_keys_invalid_ech_dns
                    AetherKeys.Problem.INVALID_ECH_DOMAIN -> R.string.aether_keys_invalid_ech_domain
                    AetherKeys.Problem.INVALID_FINAL_MASK -> R.string.aether_keys_invalid_final_mask
                    AetherKeys.Problem.INVALID_COMMAND -> R.string.aether_keys_invalid_command
                }
            )
            return
        }
        val arguments = AetherKeys.runArguments(current)
        val kind = AetherKeys.kindOf(arguments) ?: return
        _aetherKeysRenewing.value = true
        aetherKeysRenewJob = viewModelScope.launch {
            // Audit-1029 (M18): the generation of the exit DMcore this
            // renewal starts — the finally stops it only while it is
            // still that generation, never a tunnel a connect started
            // after it (DMcoreController.generation bumps on start).
            var exitGeneration = -1L
            try {
                if (_connection.value.state == ConnState.CONNECTED || _connection.value.state == ConnState.CONNECTING) {
                    _aetherKeysNotice.value = strings.getString(R.string.aether_keys_renew_blocked)
                    return@launch
                }
                // The profile chosen as the exit-node may be renamed or gone since the page opened, or share its name
                // with another by now; the run would reach WARP without it.
                val node = current.exitNode.trim()
                var exitPort: Int? = null
                if (node.isNotEmpty()) {
                    val matches = profiles.value.filter { it.name == node }
                    val exitProfile = matches.singleOrNull()
                    if (exitProfile == null || exitProfile.isAether) {
                        _aetherKeysNotice.value = strings.getString(R.string.aether_keys_exit_missing, node)
                        return@launch
                    }
                    val cfg = DMcoreConfig.build(
                        exitProfile.link,
                        renewExitPort,
                        geoAvailable = false,
                        settings = settings.dmcoreSettingsNow(RoutingStore(context)),
                    )
                    if (cfg == null || !DMcoreController.start(cfg)) {
                        _aetherKeysNotice.value = strings.getString(R.string.aether_keys_exit_failed, node)
                        return@launch
                    }
                    exitGeneration = DMcoreController.generation
                    exitPort = renewExitPort
                }
                aetherKeysAppendLog(strings.getString(R.string.aether_keys_renewing))
                val keys = AetherIdentityManager.renew(
                    context = context,
                    kind = kind,
                    arguments = arguments,
                    exitPort = exitPort,
                    onOutput = ::aetherKeysAppendLog,
                )
                if (keys == null) {
                    aetherKeysAppendLog(strings.getString(R.string.aether_keys_renew_failed))
                } else {
                    // By now the core and the exit it dialled out through have ended, and the new keys are in place.
                    aetherKeysAppendLog(strings.getString(R.string.aether_keys_renewed))
                    // Audit-1029 (M21): only the keys that actually
                    // changed are logged — the final line names what
                    // the renewal did, instead of re-listing every key.
                    showAetherKeys(keys, onlyChanges = true)
                    _aetherKeysNotice.value = strings.getString(R.string.aether_keys_renewed)
                }
            } catch (e: CancellationException) {
                // By now the core and what it started have ended. A run cancelled once every new key was ready has put
                // them in place all the same, so the keys in use are shown where they changed.
                withContext(NonCancellable) { showAetherKeys(AetherIdentityManager.keys(context), onlyChanges = true) }
                throw e
            } finally {
                // Audit-1029 (M18): stop the exit DMcore only when it
                // is still the core this renewal started — a connect
                // that began after it must keep its tunnel.
                if (exitGeneration >= 0) DMcoreController.stopIfGeneration(exitGeneration)
                _aetherKeysRenewing.value = false
            }
        }
    }

    /**
     * Stops getting new keys: the core that registers them ends, with whatever it started, and until then the run
     * shows as going on. The keys in use stay, unless every new key was ready already.
     */
    fun cancelAetherKeysRenewal() {
        val job = aetherKeysRenewJob ?: return
        if (!_aetherKeysRenewing.value || job.isCancelled) return
        aetherKeysAppendLog(strings.getString(R.string.aether_keys_renew_cancelled))
        job.cancel()
    }

    /** Re-fetch every auto-update subscription from the network. */
    // 1.0.20 (audit UI-31): refresh-all had no single-flight guard —
    // a double tap (or a widget + Home tap racing) ran two full
    // refreshes that raced on profiles.json. The same guard now
    // covers the due-check loop too (see runDueSubscriptions) —
    // the manual refresh-all, the 15-minute loop and the
    // after-connect trigger are one flight, not three.
    private val refreshAllRunning = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * After any refresh, a selection naming something the refresh
     * pruned is dangling — clear it instead of leaving it to feed
     * the silent fastest fallback on the next ring tap (1.0.20
     * audit). An Auto entry is only cleared when its subscription
     * itself is gone; an empty group stays selectable and reports
     * its own error on connect.
     */
    private fun validateSelectionAfterRefresh() {
        val sel = _selectedId.value ?: return
        when {
            AutoSelectIds.isAuto(sel) -> {
                val key = runCatching { AutoSelectIds.groupKeyOf(sel) }.getOrNull() ?: return
                if (key == "__all__" || key == "") return
                val subGone = _subscriptions.value.none { it.id == key || it.url == key }
                if (subGone) clearSelection()
            }
            sel.startsWith("chain:") -> {
                if (selectedChain == null) clearSelection()
            }
            else -> {
                if (_profiles.value.none { it.id == sel }) clearSelection()
            }
        }
    }

    fun refreshAllSubscriptions() {
        // 1.0.28 (audit-1027 #272): the single-flight guard was
        // one-directional — updateSubscription refuses while a
        // refresh-all runs, but a refresh-all racing a single
        // refresh let the older fetch win. Refuse while any
        // single refresh is running.
        if (_updatingSubs.value.isNotEmpty()) {
            AppLog.w("LiteViewModel", "refreshAllSubscriptions deferred: single refresh running")
            return
        }
        if (!refreshAllRunning.compareAndSet(false, true)) return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                // Manual "update all" (Servers ⋮ menu): refreshes every
                // subscription, including ones with auto-update off —
                // the flag only gates background/due refreshes.
                val result = repo.refreshAllDetailed(manual = true)
                result.perSub.forEach { (id, fetch) -> recordSubResult(id, fetch) }
                withContext(Dispatchers.Main) {
                    refreshProfiles()
                    refreshSubscriptions()
                    validateSelectionAfterRefresh()
                    // 1.0.11 (§12): auto-actions run only when at least
                    // one subscription refreshed successfully — an
                    // all-failed update-all must not auto-test, auto-sort
                    // or auto-remove anything.
                    if (result.perSub.values.any { it is ProfileRepository.FetchResult.Ok }) {
                        runSubscriptionAutoActions()
                    }
                }
                // 1.0.9 (ZedSecure `subs_updated`): a manual update-all
                // reports how many servers it brought in — and says so
                // plainly when every subscription failed.
                if (result.added > 0) {
                    AppNotificationManager.show(
                        context.getString(R.string.subs_updated, result.added)
                    )
                } else if (result.perSub.values.any { it !is ProfileRepository.FetchResult.Ok }) {
                    AppNotificationManager.show(context.getString(R.string.subs_failed))
                } else {
                    // 1.0.20 (audit): a fully successful refresh that
                    // adds nothing used to produce no feedback at all.
                    AppNotificationManager.show(context.getString(R.string.subs_updated_none))
                }
            } finally {
                refreshAllRunning.set(false)
            }
        }
    }

    /** Re-fetch ONE subscription from the network (by id). */
    // 3.2.21 (Damavand BentoProviderCard): the set of subscription
    // ids currently updating — the card shows a spinner instead of
    // the sync button for those.
    private val _updatingSubs = MutableStateFlow<Set<String>>(emptySet())
    val updatingSubs: StateFlow<Set<String>> = _updatingSubs.asStateFlow()

    // 1.0.1.2 (#98): the last refresh failure per subscription id
    // (string resource id) — the card shows it until the next
    // successful refresh. A failed refresh used to be completely
    // silent: the spinner stopped and nothing had changed.
    private val _subErrors = MutableStateFlow<Map<String, SubError>>(emptyMap())
    val subErrors: StateFlow<Map<String, SubError>> = _subErrors.asStateFlow()

    private fun recordSubResult(id: String, result: ProfileRepository.FetchResult) {
        val err = when (result) {
            is ProfileRepository.FetchResult.Ok -> null
            ProfileRepository.FetchResult.NetworkError -> SubError(R.string.sub_import_failed_network)
            is ProfileRepository.FetchResult.HttpError -> SubError(R.string.sub_import_failed_http, result.status)
            is ProfileRepository.FetchResult.NoUsableLinks -> SubError(R.string.sub_import_failed_empty)
            ProfileRepository.FetchResult.SingleLinkInvalid -> SubError(R.string.sub_import_failed_single)
        }
        _subErrors.update { cur ->
            if (err == null) cur - id else cur + (id to err)
        }
    }

    fun updateSubscription(id: String) {
        // 1.0.11 (§12, ZedSecure single-flight): a second tap while
        // this sub is already refreshing is ignored — the spinner
        // already shows. The set update is atomic, so two racing
        // taps cannot both pass the guard.
        // 1.0.20 (audit): a full refresh-all running at the same
        // time races this one on profiles.json — wait for it by
        // refusing the single refresh while it runs (the spinner
        // never started, so nothing looks stuck).
        if (refreshAllRunning.get()) {
            AppLog.w("LiteViewModel", "updateSubscription $id deferred: refresh-all running")
            return
        }
        var alreadyRunning = false
        _updatingSubs.update { cur ->
            if (id in cur) {
                alreadyRunning = true
                cur
            } else cur + id
        }
        if (alreadyRunning) return
        viewModelScope.launch(Dispatchers.IO) {
            var result: ProfileRepository.FetchResult? = null
            try {
                result = repo.refreshOne(id)
                recordSubResult(id, result)
                // 1.0.11 (§12, ZedSecure): a manual refresh reports
                // the stored count with `servers_imported` — except
                // for groups, which have no servers to fetch and no
                // count to report.
                if (result is ProfileRepository.FetchResult.Ok) {
                    val sub = _subscriptions.value.firstOrNull { it.id == id }
                    if (sub?.isGroup != true) {
                        AppNotificationManager.show(
                            context.getString(R.string.servers_imported, result.profiles.size)
                        )
                    }
                }
            } finally {
                _updatingSubs.update { it - id }
            }
            withContext(Dispatchers.Main) {
                refreshProfiles()
                refreshSubscriptions()
                validateSelectionAfterRefresh()
                // 1.0.11 (§12): auto-actions run only after a
                // successful refresh — a failed one must not
                // auto-test, auto-sort or auto-remove anything.
                if (result is ProfileRepository.FetchResult.Ok) {
                    runSubscriptionAutoActions()
                }
            }
        }
    }

    /** Re-fetch the exit location/IP/ISP (the Home pill's refresh). */
    fun refreshLocation() {
        context.startService(
            Intent(context, LiteVpnService::class.java).apply {
                action = LiteVpnService.ACTION_REFRESH_LOCATION
            }
        )
    }

    /**
     * PattNG subscription post-update actions (3.2.0): auto-test after
     * an update, then auto-sort and auto-remove-invalid once the test
     * finishes. Each toggle is independent.
     *
     * Wave B (item 2): the test is RealPing — a real tunnel test per
     * profile — so the sort orders by real-traffic pings and the
     * remove step runs on RealPing results. RealPing starts its own
     * core per profile and refuses while connected, so beside a live
     * tunnel the TCP sweep ([testAll]) stays as the fallback. The
     * remove step itself is unchanged and parse-based: a failed ping
     * is not an invalid profile (1.0.16, audit DATA-1).
     */
    private fun runSubscriptionAutoActions() {
        viewModelScope.launch {
            val autoTest = try { settings.subAutoTestNow() } catch (_: Exception) { true }
            val autoSort = try { settings.subAutoSortNow() } catch (_: Exception) { false }
            val autoRemove = try { settings.subAutoRemoveInvalidNow() } catch (_: Exception) { false }
            if (!autoTest && !autoSort && !autoRemove) return@launch
            val afterTest = {
                if (autoSort) sortProfilesByPing()
                if (autoRemove) deleteInvalidProfiles()
            }
            if (autoTest) {
                val connected = _connection.value.state == ConnState.CONNECTED ||
                    _connection.value.state == ConnState.CONNECTING
                if (connected) {
                    // RealPing cannot run beside a live tunnel —
                    // fall back to the TCP sweep for this update.
                    testAll { afterTest() }
                } else {
                    testAllRealPing { afterTest() }
                }
            } else {
                afterTest()
            }
        }
    }

    // ---- in-process due-checks (1.0.11, ZedSecure AppContainer) ----

    private var subDueLoopJob: Job? = null
    private var subAfterConnectJob: Job? = null

    /** The 15-minute in-process loop — first tick 20 s after launch. */
    private fun startSubDueLoop() {
        subDueLoopJob?.cancel()
        subDueLoopJob = viewModelScope.launch {
            delay(20_000)
            while (isActive) {
                runDueSubscriptions()
                delay(15 * 60_000)
            }
        }
    }

    /**
     * Due-only refresh + post-update actions (ZedSecure
     * `SubscriptionAutoUpdate.runDue`): refreshes only the
     * subscriptions whose interval has elapsed, then runs the
     * auto-test/sort/remove only when the refresh actually updated
     * something. Shared by the in-process loop and the 8-seconds-
     * after-connect trigger.
     */
    private suspend fun runDueSubscriptions() {
        // 1.0.20 (audit): the due-check loop ran refreshAllDetailed
        // with no coordination against a manual refresh-all — share
        // its single-flight guard instead of racing it.
        // 1.0.28 (audit-1027 #272): like refreshAllSubscriptions —
        // refuse while a single refresh is running.
        if (_updatingSubs.value.isNotEmpty()) return
        if (!refreshAllRunning.compareAndSet(false, true)) return
        try {
            runCatching {
                if (!settings.subAutoUpdateNow()) return
                // A background worker refresh may have landed while the
                // app was alive — run its deferred auto-actions first.
                runPendingSubActionsIfAny()
                val interval = settings.subUpdateIntervalHoursNow()
                val result = withContext(Dispatchers.IO) {
                    repo.refreshAllDetailed(onlyDue = true, globalHours = interval)
                }
                result.perSub.forEach { (id, fetch) -> recordSubResult(id, fetch) }
                withContext(Dispatchers.Main) {
                    refreshProfiles()
                    refreshSubscriptions()
                    validateSelectionAfterRefresh()
                }
                if (result.added > 0) runSubscriptionAutoActions()
            }
        } finally {
            refreshAllRunning.set(false)
        }
    }

    /**
     * 1.0.11 (§7c): the worker cannot run the auto-test itself (it
     * has no ViewModel), so a background refresh that added servers
     * leaves a flag — the next app-alive moment clears it and runs
     * the post-update actions. The flag lives in SettingsStore so
     * the worker (a plain Context) can set it.
     */
    private suspend fun runPendingSubActionsIfAny() {
        if (!settings.subActionsPendingNow()) return
        settings.setSubActionsPending(false)
        runSubscriptionAutoActions()
    }

    fun renameSubscription(id: String, name: String) {
        viewModelScope.launch(Dispatchers.IO) {
            repo.renameSubscription(id, name)
            withContext(Dispatchers.Main) { refreshSubscriptions() }
        }
    }

    fun setSubscriptionAutoUpdate(id: String, autoUpdate: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            repo.setSubscriptionAutoUpdate(id, autoUpdate)
            withContext(Dispatchers.Main) { refreshSubscriptions() }
        }
    }

    /**
     * Edit a subscription (1.0.9, ZedSecure `editSubscription`;
     * 1.0.10: no User-Agent — the picker is gone): name, URL and
     * preset. When the preset changed, the subscription is
     * re-fetched right away — the preset applies to every link on
     * every update.
     */
    fun editSubscription(
        id: String,
        name: String,
        url: String,
        preset: SubscriptionPreset,
        // Wave B (1.0.31): per-sub update options.
        updateIntervalOverrideHours: Int? = null,
        updateViaProxy: Boolean = false,
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            val presetChanged = repo.editSubscription(id, name, url, preset, updateIntervalOverrideHours, updateViaProxy)
            withContext(Dispatchers.Main) {
                refreshProfiles()
                refreshSubscriptions()
            }
            if (presetChanged) updateSubscription(id)
        }
    }

    /** Reorder the subscription list (1.0.9). */
    fun moveSubscription(fromId: String, toId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            repo.moveSubscription(fromId, toId)
            withContext(Dispatchers.Main) { refreshSubscriptions() }
        }
    }

    /** Create a manual group (1.0.9, ZedSecure `addGroup`). */
    fun addGroup(name: String) {
        viewModelScope.launch(Dispatchers.IO) {
            repo.addGroup(name)
            withContext(Dispatchers.Main) { refreshSubscriptions() }
        }
    }

    /** Move profiles into a group (or back to Manual with ""). */
    fun moveToGroup(profileIds: Set<String>, groupId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            repo.moveToGroup(profileIds, groupId)
            withContext(Dispatchers.Main) { refreshProfiles() }
        }
    }

    /** Delete a subscription and every profile that came from it. */
    fun deleteSubscription(id: String) {
        val sub = _subscriptions.value.firstOrNull { it.id == id } ?: return
        val isActive = _connection.value.state == ConnState.CONNECTED ||
            _connection.value.state == ConnState.CONNECTING
        val selected = _selectedId.value
        // 1.0.20 (audit UI-53): selectedIsGone only checked whether
        // the selected profile belonged to the deleted subscription —
        // a selection of auto:sub:<deleted-id> (or a chain whose
        // members were pruned) was left behind, and the next connect
        // ran connectToAuto on an empty group. All three shapes are
        // gone with the subscription.
        val selectedIsGone = when {
            selected == null -> false
            AutoSelectIds.isAuto(selected) ->
                runCatching { AutoSelectIds.groupKeyOf(selected) }.getOrNull() == id
            selected.startsWith("chain:") ->
                _chains.value.firstOrNull { "chain:${it.id}" == selected }
                    ?.memberIds?.any { mid ->
                        _profiles.value.firstOrNull { it.id == mid }?.subscriptionId == id
                    } == true
            else ->
                _profiles.value.firstOrNull { it.id == selected }?.subscriptionId == sub.id
        }
        viewModelScope.launch {
            // 1.0.7 (U-8): same wait as the profile deletes — the
            // tunnel must be down before its subscription goes.
            // 1.0.28 (audit-1027 #261): mirror restartService() —
            // refuse when the stop never acks and the tunnel is
            // still up.
            if (isActive && selectedIsGone && !disconnectAndWait() && LiteVpnService.tunnelRunning) {
                setConnectionError(strings.getString(R.string.conn_service_start_failed))
                return@launch
            }
            withContext(Dispatchers.IO) {
                repo.removeSubscription(id)
                withContext(Dispatchers.Main) {
                    refreshProfiles()
                    refreshChains()
                    refreshSubscriptions()
                    // 1.0.16 (audit UI-20): deleting the selected
                    // subscription left a stale group key — "Test all"
                    // then silently tested nothing. Fall back to All.
                    if (selectedGroupKey.value == id) selectGroup("__all__")
                    // A chain that lost a member to the delete is
                    // pruned by refreshChains; a dangling chain (or
                    // Auto entry) left over is cleared, not
                    // re-pointed at the first profile (1.0.20 audit).
                    // 1.0.28 (audit-1027): "gone" is computed from
                    // the post-prune lists — the pre-delete
                    // selectedIsGone cleared a chain selection when
                    // ANY member belonged to the deleted sub, even
                    // when the chain survived the prune.
                    val selAfter = _selectedId.value
                    val goneAfterPrune = when {
                        selAfter == null -> false
                        AutoSelectIds.isAuto(selAfter) ->
                            runCatching { AutoSelectIds.groupKeyOf(selAfter) }.getOrNull() == id
                        selAfter.startsWith("chain:") -> selectedChain == null
                        else -> _profiles.value.none { it.id == selAfter }
                    }
                    if (goneAfterPrune) {
                        clearSelection()
                    }
                }
            }
        }
    }

    // ---- profile management (3.1.0, PattNG) ----

    fun duplicateProfile(profile: Profile) {
        viewModelScope.launch(Dispatchers.IO) {
            repo.duplicateProfile(profile)
            withContext(Dispatchers.Main) { refreshProfiles() }
        }
    }

    fun renameProfile(id: String, name: String) {
        viewModelScope.launch(Dispatchers.IO) {
            repo.renameProfile(id, name)
            withContext(Dispatchers.Main) { refreshProfiles() }
        }
    }

    /** Replace a profile's link; returns false when it does not parse. */
    fun updateProfileLink(id: String, newLink: String, onResult: (Boolean) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val ok = repo.updateProfileLink(id, newLink)
            withContext(Dispatchers.Main) {
                if (ok) refreshProfiles()
                onResult(ok)
            }
        }
    }

    fun moveProfile(id: String, subscriptionId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            repo.moveProfile(id, subscriptionId)
            withContext(Dispatchers.Main) { refreshProfiles() }
        }
    }

    /** Delete several profiles at once (multi-select). */
    fun deleteProfiles(ids: Set<String>) {
        if (ids.isEmpty()) return
        val isActive = _connection.value.state == ConnState.CONNECTED ||
            _connection.value.state == ConnState.CONNECTING
        viewModelScope.launch {
            // 1.0.7 (U-8): wait for the tunnel to actually stop before
            // deleting the profile it runs on.
            // 1.0.28 (audit-1027 #261): mirror restartService() —
            // refuse when the stop never acks and the tunnel is
            // still up.
            if (isActive && _selectedId.value in ids && !disconnectAndWait() && LiteVpnService.tunnelRunning) {
                setConnectionError(strings.getString(R.string.conn_service_start_failed))
                return@launch
            }
            withContext(Dispatchers.IO) {
                ids.forEach { repo.deleteProfile(it) }
                withContext(Dispatchers.Main) {
                    if (_selectedId.value in ids) {
                        // 1.0.7 (U-8): the old pick read the STALE list
                        // (refresh runs after), so the "first" profile
                        // could be one just deleted. Exclude them.
                        // 1.0.20 (audit): and a deleted selection is
                        // cleared to nothing, not re-pointed at the
                        // first surviving profile.
                        clearSelection()
                    }
                    refreshProfiles()
                    refreshChains()
                }
            }
        }
    }

    // ---- routing (3.1.0, PattNG) ----

    fun setRoutingMode(mode: String) {
        // 1.0.5: normalize a legacy "custom" to bypass_lan at write
        // time (see routingMode above).
        val normalized = if (mode == "custom") "bypass_lan" else mode
        viewModelScope.launch {
            settings.setRoutingMode(normalized)
            routingStore.setRoutingMode(normalized)
        }
    }

    fun setBlockAds(v: Boolean) {
        viewModelScope.launch { settings.setBlockAds(v) }
    }

    fun addRoutingRule(name: String, pattern: String, action: String, networkType: String = "any") {
        viewModelScope.launch(Dispatchers.IO) {
            routingStore.addRule(
                RoutingRule(
                    // 1.0.16 (audit UI-1): the old millisecond id
                    // collided when two rules were added in the same
                    // millisecond (the second overwrote the first).
                    id = "rule-" + java.util.UUID.randomUUID().toString(),
                    name = name.trim().ifEmpty { pattern.trim() },
                    pattern = pattern.trim(),
                    action = action,
                    // Wave B item 5: the network scope from the rule
                    // editor — "any" when the caller does not pass
                    // one. (Fully qualified: this file imports
                    // androidx.work.NetworkType for WorkManager.)
                    networkType = networkType.takeIf {
                        it in com.amyrmo.damavand.lite.NetworkType.ALL
                    } ?: "any",
                )
            )
            withContext(Dispatchers.Main) { refreshRouting() }
        }
    }

    fun toggleRoutingRule(rule: RoutingRule) {
        viewModelScope.launch(Dispatchers.IO) {
            routingStore.updateRule(rule.copy(enabled = !rule.enabled))
            withContext(Dispatchers.Main) { refreshRouting() }
        }
    }

    fun deleteRoutingRule(id: String) {
        viewModelScope.launch(Dispatchers.IO) {
            routingStore.deleteRule(id)
            withContext(Dispatchers.Main) { refreshRouting() }
        }
    }

    /** Edit a rule in place (1.0.6, rule editor). */
    fun updateRoutingRule(rule: RoutingRule) {
        viewModelScope.launch(Dispatchers.IO) {
            routingStore.updateRule(rule)
            withContext(Dispatchers.Main) { refreshRouting() }
        }
    }

    /** Lock / unlock a rule (1.0.6, rule editor). */
    fun setRoutingRuleLocked(rule: RoutingRule, locked: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            routingStore.updateRule(rule.copy(locked = locked))
            withContext(Dispatchers.Main) { refreshRouting() }
        }
    }

    /** Persist a drag-reorder drop (1.0.6, rule editor). */
    fun moveRoutingRule(fromId: String, toId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            routingStore.moveRule(fromId, toId)
            withContext(Dispatchers.Main) { refreshRouting() }
        }
    }

    /** Persist a drag-reorder drop onto the last slot (audit UI #65). */
    fun moveRoutingRuleToEnd(fromId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            routingStore.moveRuleToEnd(fromId)
            withContext(Dispatchers.Main) { refreshRouting() }
        }
    }

    /**
     * Import rules from pasted text (1.0.6, clipboard import): fresh
     * ids for every rule, content-deduped by RoutingStore.addRules.
     */
    fun importRules(rules: List<RoutingRule>, onDone: (Int) -> Unit = {}) {
        viewModelScope.launch(Dispatchers.IO) {
            // 1.0.16 (audit UI-1): the old id was millisecond +
            // hashCode — two identical pasted rules got the SAME id
            // and the Routing screen crashed on the duplicate Compose
            // key. A UUID per rule (as RulesetImporter already does).
            val fresh = rules.map {
                it.copy(id = "rule-" + java.util.UUID.randomUUID().toString())
            }
            // 1.0.20 (audit): report how many actually landed —
            // addRules dedupes, so the old toast lied about it.
            val added = routingStore.addRules(fresh)
            withContext(Dispatchers.Main) {
                refreshRouting()
                onDone(added)
            }
        }
    }

    /**
     * Import a predefined routing ruleset (3.2.0, PattNG): bypass-Iran
     * (Iranian domains + IPs direct), bypass-Russia, or block-ads.
     * Existing patterns are not duplicated.
     *
     * 1.0.5: the Iran preset is the full PattNG WHITE_IRAN set
     * (geosite:geolocation-ir + geoip:ir were already there; domain:ir
     * + geosite:category-ir are new) and the Russia preset is new
     * (PattNG WHITE_RUSSIA). The preset's other rules — bittorrent,
     * ads, UDP/443, LAN — are already built into the config
     * (assemble), so they are not duplicated here; RoutingRule cannot
     * express a port rule, so the UDP/443 block stays out.
     */
    fun importRoutingPreset(preset: String) {
        val rules: List<Triple<String, String, String>> = when (preset) {
            "bypass_ir" -> listOf(
                Triple(strings.getString(R.string.routing_preset_iran_domains), "geosite:geolocation-ir", "direct"),
                Triple(strings.getString(R.string.routing_preset_iran_ips), "geoip:ir", "direct"),
                Triple(strings.getString(R.string.routing_preset_iran_domain_ir), "domain:ir", "direct"),
                Triple(strings.getString(R.string.routing_preset_iran_category), "geosite:category-ir", "direct"),
            )
            "bypass_ru" -> listOf(
                Triple(strings.getString(R.string.routing_preset_russia_domains), "geosite:category-ru", "direct"),
                Triple(strings.getString(R.string.routing_preset_russia_ips), "geoip:ru", "direct"),
            )
            "bypass_lan" -> listOf(
                Triple(strings.getString(R.string.routing_preset_lan_ips), "geoip:private", "direct"),
                Triple(strings.getString(R.string.routing_preset_lan_domains), "geosite:private", "direct"),
            )
            "block_ads" -> listOf(
                Triple(strings.getString(R.string.routing_preset_ads), "geosite:category-ads-all", "block"),
            )
            else -> return
        }
        viewModelScope.launch(Dispatchers.IO) {
            // 1.0.20 (audit): the preset used to read the live list,
            // filter, then add one rule at a time — a double tap raced
            // two launches past the filter and duplicated the preset,
            // and the tap gave no feedback at all. One atomic addRules
            // call (dedupes under the store lock) + a toast with the
            // real added count.
            val fresh = rules.map { (name, pattern, action) ->
                RoutingRule(
                    id = "rule-" + java.util.UUID.randomUUID().toString(),
                    name = name,
                    pattern = pattern,
                    action = action,
                )
            }
            val added = routingStore.addRules(fresh)
            withContext(Dispatchers.Main) {
                refreshRouting()
                AppNotificationManager.show(
                    context.getString(R.string.routing_ruleset_imported, added)
                )
            }
        }
    }

    /**
     * Import a routing ruleset from a URL (1.0.6, PattNG P76,
     * 43c8b43e): fetch the JSON array, convert each item to
     * ordinary routing rules, merge without duplicating. The fetch
     * goes direct first and falls back to the local HTTP proxy
     * (socksPort+1) while the VPN is up. The result reaches the
     * caller on the main thread: Imported(added, profileTargets),
     * Failed, or Empty (fetched fine, nothing usable in it).
     */
    fun importRulesetFromUrl(url: String, onDone: (RulesetImporter.ImportResult) -> Unit) {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) {
            onDone(RulesetImporter.ImportResult.Failed)
            return
        }
        if (_rulesetImport.value == RulesetImportState.Importing) return
        _rulesetImport.value = RulesetImportState.Importing
        viewModelScope.launch(Dispatchers.IO) {
            val connected = _connection.value.state == ConnState.CONNECTED
            val proxyOn = settings.httpProxy.first()
            val proxyPort = settings.socksPortNow() + 1
            val profileNames = _profiles.value.map { it.name }.toSet()
            val result = RulesetImporter.fetchAndImport(
                context, routingStore, trimmed, profileNames,
                connected, proxyOn, proxyPort,
            )
            withContext(Dispatchers.Main) {
                refreshRouting()
                publishRulesetResult(result)
                onDone(result)
            }
        }
    }

    // ---- ruleset import via QR (Wave B, item 4) ----
    private val _rulesetImport = MutableStateFlow<RulesetImportState>(RulesetImportState.Idle)
    val rulesetImport: StateFlow<RulesetImportState> = _rulesetImport.asStateFlow()

    sealed interface RulesetImportState {
        data object Idle : RulesetImportState
        data object Importing : RulesetImportState
        data class Imported(val result: RulesetImporter.ImportResult.Imported) : RulesetImportState
        data object Failed : RulesetImportState
        data object Empty : RulesetImportState
    }

    fun resetRulesetImport() {
        _rulesetImport.value = RulesetImportState.Idle
    }

    private fun publishRulesetResult(result: RulesetImporter.ImportResult) {
        _rulesetImport.value = when (result) {
            is RulesetImporter.ImportResult.Imported -> RulesetImportState.Imported(result)
            RulesetImporter.ImportResult.Failed -> RulesetImportState.Failed
            RulesetImporter.ImportResult.Empty -> RulesetImportState.Empty
        }
    }

    /**
     * Import a ruleset from raw JSON text (Wave B, item 4): the QR
     * path — a scanned QR code can carry the ruleset JSON itself
     * instead of a URL. Same conversion + merge as the URL import.
     */
    fun importRulesetText(text: String, onDone: (RulesetImporter.ImportResult) -> Unit = {}) {
        if (_rulesetImport.value == RulesetImportState.Importing) return
        _rulesetImport.value = RulesetImportState.Importing
        viewModelScope.launch(Dispatchers.IO) {
            val items = RulesetImporter.parse(text)
            val result = if (items == null) {
                RulesetImporter.ImportResult.Failed
            } else {
                RulesetImporter.importItems(
                    routingStore, items,
                    _profiles.value.map { it.name }.toSet(),
                )
            }
            withContext(Dispatchers.Main) {
                refreshRouting()
                publishRulesetResult(result)
                onDone(result)
            }
        }
    }

    // ---- per-app proxy (3.1.0, PattNG) ----

    // 1.0.5: the mode is a RoutingStore state flow now — the mode used
    // to live in TWO places (DataStore for the UI, the RoutingStore
    // file for the service) and the two could drift. The file is the
    // single source of truth; the backup still round-trips it (see
    // BackupManager).
    fun setPerAppMode(mode: String) {
        viewModelScope.launch {
            routingStore.setPerAppMode(mode)
            refreshPerApp()
        }
    }

    fun togglePerAppPackage(packageName: String) {
        viewModelScope.launch(Dispatchers.IO) {
            routingStore.togglePerAppPackage(packageName)
            withContext(Dispatchers.Main) { refreshPerApp() }
        }
    }

    /** Replace the whole per-app package set (1.0.5: bulk actions). */
    fun setPerAppPackages(packages: Set<String>) {
        viewModelScope.launch(Dispatchers.IO) {
            routingStore.setPerAppPackages(packages)
            withContext(Dispatchers.Main) { refreshPerApp() }
        }
    }

    /**
     * Every installed app, sorted by label, for the per-app picker.
     * 1.0.1.2 (#103): PattNG lists every installed package
     * (AppManagerUtil.getInstalledPackages) — the old launcher-only
     * query hid apps with no launcher icon (browsers' helpers, VPN
     * apps, work-profile apps) that the user may still want to route.
     * One row per package, sorted by label.
     * 1.0.5: the third element marks system apps (a system app that
     * was never updated) so the picker can hide them by default.
     */
    fun installedApps(): List<Triple<String, String, Boolean>> {
        return try {
            val pm = context.packageManager
            val apps = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledApplications(0)
            }
            apps.mapNotNull { info ->
                val pkg = info.packageName
                if (pkg == context.packageName) return@mapNotNull null
                val label = info.loadLabel(pm)?.toString()?.ifBlank { pkg } ?: pkg
                val isSystem = (info.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0 &&
                    (info.flags and android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0
                Triple(label, pkg, isSystem)
            }
                .distinctBy { it.second }
                .sortedBy { it.first.lowercase() }
        } catch (_: Exception) {
            emptyList()
        }
    }

    // ---- backup & restore (3.1.0, PattNG) ----

    fun exportBackup(uri: Uri, onResult: (Boolean) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val ok = try {
                val text = BackupManager.exportJson(context)
                // 1.0.16 (audit UI-26): openOutputStream() returning
                // null used to report success — the user discovered
                // the missing file only when they needed the restore.
                val out = context.contentResolver.openOutputStream(uri)
                if (out == null) {
                    false
                } else {
                    out.use { it.write(text.toByteArray(Charsets.UTF_8)) }
                    true
                }
            } catch (_: Exception) {
                false
            }
            withContext(Dispatchers.Main) { onResult(ok) }
        }
    }

    /** Zip backup export (Wave B 1.0.31): same bundle as
     * [exportBackup], as a `.zip` holding `backup.json`. */
    fun exportBackupZip(uri: Uri, onResult: (Boolean) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val ok = try {
                val bytes = BackupManager.exportZip(context)
                val out = context.contentResolver.openOutputStream(uri)
                if (out == null) {
                    false
                } else {
                    out.use { it.write(bytes) }
                    true
                }
            } catch (_: Exception) {
                false
            }
            withContext(Dispatchers.Main) { onResult(ok) }
        }
    }

    // 3.2.11 (PattNG ImportConfigLocal): import configs from a local
    // file — share links (one per line, plain or base64) or a full raw
    // DMcore JSON config (stored as a custom:// profile, like the manual
    // editor). onResult gets the number of newly added profiles, or -1
    // when nothing usable was found.
    fun importFile(uri: Uri, onResult: (Int) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val added = try {
                val text = context.contentResolver.openInputStream(uri)?.bufferedReader()?.readText().orEmpty()
                val trimmed = text.trim()
                val links = when {
                    trimmed.isEmpty() -> ""
                    trimmed.startsWith("{") -> {
                        val b64 = android.util.Base64.encodeToString(
                            trimmed.toByteArray(Charsets.UTF_8),
                            android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP
                        )
                        "custom://$b64"
                    }
                    trimmed.contains("://") -> trimmed
                    else -> {
                        // A base64 subscription body (standard, then URL-safe).
                        var decoded = trimmed
                        for (flags in listOf(android.util.Base64.DEFAULT, android.util.Base64.URL_SAFE)) {
                            try {
                                val d = String(android.util.Base64.decode(trimmed, flags), Charsets.UTF_8)
                                if (d.contains("://")) { decoded = d; break }
                            } catch (_: Exception) {
                            }
                        }
                        decoded
                    }
                }
                if (links.isEmpty()) -1 else when (val r = repo.addSingleLinks(links)) {
                    is ProfileRepository.FetchResult.Ok -> r.profiles.size
                    else -> -1
                }
            } catch (_: Exception) {
                -1
            }
            withContext(Dispatchers.Main) {
                if (added > 0) refreshProfiles()
                onResult(added)
            }
        }
    }

    fun importBackup(uri: Uri, onResult: (Boolean) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val ok = try {
                // Wave B (1.0.31): a `.zip` backup is detected by
                // its magic bytes (PK\x03\x04), not by the file
                // name — pickers and shares do not always keep the
                // extension. Anything else is the JSON bundle. The
                // read is capped (17 MB): a zip over the import cap
                // fails here instead of OOMing the app first.
                val bytes = context.contentResolver.openInputStream(uri)?.use { stream ->
                    val out = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(32 * 1024)
                    var total = 0L
                    while (true) {
                        val n = stream.read(buf)
                        if (n == -1) break
                        total += n
                        if (total > 17 * 1024 * 1024L) {
                            return@launch withContext(Dispatchers.Main) { onResult(false) }
                        }
                        out.write(buf, 0, n)
                    }
                    out.toByteArray()
                } ?: return@launch withContext(Dispatchers.Main) { onResult(false) }
                val isZip = BackupManager.isZipBytes(bytes)
                if (isZip) BackupManager.importZip(context, bytes)
                else BackupManager.importJson(context, String(bytes, Charsets.UTF_8))
            } catch (_: Exception) {
                false
            }
            withContext(Dispatchers.Main) {
                if (ok) {
                    refreshProfiles()
                    refreshChains()
                    refreshSubscriptions()
                    refreshRouting()
                    refreshPerApp()
                    // 1.0.1.2 (#88): the imported usage and selection
                    // are new data — refresh the Stats tab and re-read
                    // the restored selected id, or Stats keeps showing
                    // pre-import usage until restart.
                    refreshUsage()
                    runCatching { _selectedId.value = settings.selectedProfileIdNow() }
                    // 1.0.28 (audit-1027 #273): a restored selection
                    // naming a profile/chain/subscription the bundle
                    // did not hold is dangling — clear it instead of
                    // leaving a selection that matches nothing.
                    validateSelectionAfterRefresh()
                }
                onResult(ok)
            }
        }
    }

    // ---- WebDAV backup/restore (Wave B 1.0.31, low priority) ----

    /** Upload the current JSON backup to the configured WebDAV
     * server. False when unconfigured or the PUT failed. */
    fun webDavUpload(onResult: (Boolean) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val ok = try {
                val config = WebDavBackup.loadConfig(context)
                if (!config.isConfigured) false
                else WebDavBackup.upload(config, BackupManager.exportJson(context).toByteArray(Charsets.UTF_8))
            } catch (_: Exception) {
                false
            }
            withContext(Dispatchers.Main) { onResult(ok) }
        }
    }

    /** Download the backup from the configured WebDAV server and
     * restore it (same validation as a file import). False when
     * unconfigured, unreachable, or the bundle is invalid. */
    fun webDavDownload(onResult: (Boolean) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val ok = try {
                val config = WebDavBackup.loadConfig(context)
                if (!config.isConfigured) false
                else {
                    val bytes = WebDavBackup.download(config)
                    if (bytes == null) false
                    else if (BackupManager.isZipBytes(bytes)) BackupManager.importZip(context, bytes)
                    else BackupManager.importJson(context, String(bytes, Charsets.UTF_8))
                }
            } catch (_: Exception) {
                false
            }
            withContext(Dispatchers.Main) {
                if (ok) {
                    refreshProfiles()
                    refreshChains()
                    refreshSubscriptions()
                    refreshRouting()
                    refreshPerApp()
                    refreshUsage()
                    runCatching { _selectedId.value = settings.selectedProfileIdNow() }
                    validateSelectionAfterRefresh()
                }
                onResult(ok)
            }
        }
    }

    /** List the files in the configured WebDAV folder. Empty when
     * unconfigured, unreachable, or the server has no PROPFIND. */
    fun webDavList(onResult: (List<String>) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val files = try {
                val config = WebDavBackup.loadConfig(context)
                if (!config.isConfigured) emptyList()
                else WebDavBackup.list(config)
            } catch (_: Exception) {
                emptyList()
            }
            withContext(Dispatchers.Main) { onResult(files) }
        }
    }

    // ---- settings ----

    fun setKillSwitch(v: Boolean) = viewModelScope.launch { settings.setKillSwitch(v) }
    fun setAutoConnect(v: Boolean) = viewModelScope.launch { settings.setAutoConnect(v) }
    fun setBatterySaver(v: Boolean) = viewModelScope.launch { settings.setBatterySaver(v) }
    fun setSubAutoUpdate(v: Boolean) {
        viewModelScope.launch {
            settings.setSubAutoUpdate(v)
            resyncSubRefresh()
        }
    }

    // 3.1.0 (PattNG): connection settings.
    fun setTestUrl(v: String) = viewModelScope.launch { settings.setTestUrl(v) }
    fun setMux(v: Boolean) = viewModelScope.launch { settings.setMux(v) }
    fun setSniffing(v: Boolean) = viewModelScope.launch { settings.setSniffing(v) }
    fun setFragment(v: Boolean) = viewModelScope.launch { settings.setFragment(v) }
    fun setDnsServers(v: String) = viewModelScope.launch { settings.setDnsServers(v) }

    // 3.2.0 (PattNG parity).
    fun setSocksPort(v: String) = viewModelScope.launch { settings.setSocksPort(v) }
    fun setSocksUser(v: String) = viewModelScope.launch { settings.setSocksUser(v) }
    fun setSocksPass(v: String) = viewModelScope.launch { settings.setSocksPass(v) }
    // Wave B (1.0.31): WebDAV backup target.
    fun setWebdavUrl(v: String) = viewModelScope.launch { settings.setWebdavUrl(v) }
    fun setWebdavUser(v: String) = viewModelScope.launch { settings.setWebdavUser(v) }
    fun setWebdavPass(v: String) = viewModelScope.launch { settings.setWebdavPass(v) }
    fun setSocksUdp(v: Boolean) = viewModelScope.launch { settings.setSocksUdp(v) }
    fun setSocksShareLan(v: Boolean) = viewModelScope.launch { settings.setSocksShareLan(v) }
    fun setSocksDynamicPort(v: Boolean) = viewModelScope.launch { settings.setSocksDynamicPort(v) }
    fun setMtu(v: String) = viewModelScope.launch { settings.setMtu(v) }
    fun setIfaceAddr(v: String) = viewModelScope.launch { settings.setIfaceAddr(v) }
    fun setHttpProxy(v: Boolean) = viewModelScope.launch { settings.setHttpProxy(v) }
    fun setFakeDns(v: Boolean) = viewModelScope.launch { settings.setFakeDns(v) }
    fun setLocalDns(v: Boolean) = viewModelScope.launch { settings.setLocalDns(v) }
    fun setRouteOnly(v: Boolean) = viewModelScope.launch { settings.setRouteOnly(v) }
    fun setCoreLogLevel(v: String) = viewModelScope.launch { settings.setCoreLogLevel(v) }
    fun setDomainStrategy(v: String) = viewModelScope.launch { settings.setDomainStrategy(v) }
    fun setMuxConcurrency(v: String) = viewModelScope.launch { settings.setMuxConcurrency(v) }
    fun setMuxXudpConcurrency(v: String) = viewModelScope.launch { settings.setMuxXudpConcurrency(v) }
    fun setMuxXudpQuic(v: Boolean) = viewModelScope.launch { settings.setMuxXudpQuic(v) }
    fun setDomesticDns(v: String) = viewModelScope.launch { settings.setDomesticDns(v) }
    fun setDnsHosts(v: String) = viewModelScope.launch { settings.setDnsHosts(v) }
    fun setRealPingConcurrency(v: String) = viewModelScope.launch { settings.setRealPingConcurrency(v) }
    fun setIpApiUrl(v: String) = viewModelScope.launch { settings.setIpApiUrl(v) }
    fun setProxyOnly(v: Boolean) = viewModelScope.launch { settings.setProxyOnly(v) }
    // 3.2.10 (PattNG root mode): turning it ON probes for su first;
    // without root the setting stays off and the caller shows the toast.
    fun setRootMode(v: Boolean, onDenied: () -> Unit = {}) = viewModelScope.launch {
        if (v) {
            if (com.amyrmo.damavand.lite.root.RootManager.refresh()) {
                settings.setRootMode(true)
            } else {
                onDenied()
            }
        } else {
            settings.setRootMode(false)
        }
    }
    fun setRootLanShare(v: Boolean) = viewModelScope.launch { settings.setRootLanShare(v) }
    // 3.2.11 (PattNG full parity).
    fun setIpv6Enabled(v: Boolean) = viewModelScope.launch { settings.setIpv6Enabled(v) }
    fun setPreferIpv6(v: Boolean) = viewModelScope.launch { settings.setPreferIpv6(v) }
    fun setAetherListenPort(v: String) = viewModelScope.launch { settings.setAetherListenPort(v) }
    /** Synchronous read for MainActivity's connect gate (DataStore is cached). */
    /**
     * 1.0.7 (D-1): the root-mode flag, cached from the settings
     * flow — isRootModeNow() used to runBlocking-read the DataStore
     * on the main thread on EVERY connect tap. The flow emits within
     * milliseconds of launch; a tap before the first emission reads
     * the default (off), which only risks a spurious VPN-permission
     * dialog — connect() re-checks the same flag.
     */
    @Volatile
    private var rootModeCache: Boolean = false

    fun isRootModeNow(): Boolean = rootModeCache

    /**
     * Wave B item 6: the Auto country-exclusion set, cached from
     * the settings flow like rootModeCache — connectToAuto reads it
     * on the main thread without a DataStore round-trip.
     */
    @Volatile
    private var autoExcludedCache: Set<String> = emptySet()
    fun setShowSpeedNotif(v: Boolean) = viewModelScope.launch { settings.setShowSpeedNotif(v) }
    fun setConfirmDelete(v: Boolean) = viewModelScope.launch { settings.setConfirmDelete(v) }
    fun setShowAllGroups(v: Boolean) = viewModelScope.launch { settings.setShowAllGroups(v) }
    fun setDoubleColumn(v: Boolean) = viewModelScope.launch { settings.setDoubleColumn(v) }
    fun setLanguage(v: String) = viewModelScope.launch { settings.setLanguage(v) }

    /**
     * Change the language and restart the activity once the DataStore
     * write has actually landed (1.0.7, U-10): the old code waited a
     * fixed 400 ms and recreated — a slow write meant the activity
     * restarted in the OLD language and the change was lost, and
     * leaving Settings within 400 ms cancelled the recreate
     * altogether. This runs in the ViewModel scope, so it survives
     * leaving the screen.
     */
    fun applyLanguage(language: String, activity: android.app.Activity) {
        viewModelScope.launch {
            settings.setLanguage(language)
            activity.recreate()
        }
    }
    fun setThemeMode(v: String) = viewModelScope.launch { settings.setThemeMode(v) }
    fun setAutoStartBoot(v: Boolean) = viewModelScope.launch { settings.setAutoStartBoot(v) }
    fun setSubAutoTest(v: Boolean) = viewModelScope.launch { settings.setSubAutoTest(v) }
    fun setSubAutoSort(v: Boolean) = viewModelScope.launch { settings.setSubAutoSort(v) }
    fun setSubAutoRemoveInvalid(v: Boolean) = viewModelScope.launch { settings.setSubAutoRemoveInvalid(v) }
    fun setHevLogLevel(v: String) = viewModelScope.launch { settings.setHevLogLevel(v) }
    fun setHevRwTimeout(v: String) = viewModelScope.launch { settings.setHevRwTimeout(v) }

    /** Change the global subscription update interval (1.0.9) and
     * re-schedule the background refresh to match. */
    fun setSubUpdateIntervalHours(v: Int) {
        viewModelScope.launch {
            settings.setSubUpdateIntervalHours(v)
            resyncSubRefresh()
        }
    }

    private fun cancelSubRefresh() {
        runCatching {
            WorkManager.getInstance(context).cancelUniqueWork("lite-sub-refresh")
        }
    }

    // ---- geo ----

    fun downloadGeo() {
        viewModelScope.launch {
            // Wave B (item 3): the pair downloads from the selected
            // source — FDeghy by default.
            val source = GeoSource.fromId(settings.geoSource.first())
            geo.download(source) { percent ->
                // Progress is reflected in geo.state (Downloading).
            }
        }
    }

    fun cancelGeoDownload() {
        geo.cancel()
    }

    // 3.2.0 (PattNG): import a user-supplied geoip.dat / geosite.dat.
    fun importGeoFile(uri: android.net.Uri, kind: String, onDone: (Boolean) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val ok = geo.importFile(uri, kind)
            // 1.0.4 (U-1): onDone shows a Toast in MainActivity — it
            // MUST run on Main. The old code called it on IO, so every
            // geo import crashed with "Can't create handler inside
            // thread that has not called Looper.prepare()".
            withContext(Dispatchers.Main) { onDone(ok) }
        }
    }

    // ---- asset URLs (3.2.11, PattNG UserAssetUrlActivity) ----

    /** The URL each asset file downloads from, or its built-in one when the user set none. */
    val assetGeoipUrl = settings.assetGeoipUrl
    val assetGeositeUrl = settings.assetGeositeUrl
    val assetPsiphonUrl = settings.assetPsiphonUrl

    /** The built-in URL an asset downloads from when the user set none — per the selected geo source (Wave B, item 3). */
    fun defaultAssetUrl(kind: String, source: String = "fdeghy"): String = when (kind) {
        "geoip" -> when (GeoSource.fromId(source)) {
            GeoSource.LOYALSOLDIER -> GeoDownloader.LOYALSOLDIER_GEOIP_URL
            GeoSource.V2FLY -> "https://github.com/v2fly/geoip/releases/latest/download/geoip.dat"
            else -> GeoDownloader.DEFAULT_GEOIP_URL
        }
        "geosite" -> when (GeoSource.fromId(source)) {
            GeoSource.LOYALSOLDIER -> GeoDownloader.LOYALSOLDIER_GEOSITE_URL
            GeoSource.V2FLY -> "https://github.com/v2fly/domain-list-community/releases/latest/download/dlc.dat"
            else -> GeoDownloader.DEFAULT_GEOSITE_URL
        }
        "psiphon" -> com.amyrmo.damavand.lite.aether.PsiphonServerList.PSIPHON_SERVERS_URL
        else -> ""
    }

    /** Saves the URL an asset file downloads from (blank restores the built-in one). */
    fun setAssetUrl(kind: String, url: String) {
        viewModelScope.launch {
            when (kind) {
                "geoip" -> settings.setAssetGeoipUrl(url)
                "geosite" -> settings.setAssetGeositeUrl(url)
                "psiphon" -> settings.setAssetPsiphonUrl(url)
            }
        }
    }

    /** Downloads one asset file from [url], and reports whether the new file verified. */
    fun downloadAssetUrl(kind: String, url: String, onDone: (Boolean) -> Unit) {
        if (url.isBlank()) {
            onDone(false)
            return
        }
        // 1.0.6 (PattNG P76, 0a55a90f): the row shows a spinner while
        // its asset downloads — before this the only feedback was the
        // toast/notification when it finished.
        _downloadingAsset.value = kind
        viewModelScope.launch(Dispatchers.IO) {
            val ok = geo.downloadFromUrl(url, kind)
            withContext(Dispatchers.Main) {
                _downloadingAsset.value = null
                onDone(ok)
            }
        }
    }

    // ---- chart ----

    fun setStatsVisible(visible: Boolean) {
        statsVisible = visible
        updateChartSampling()
    }

    private fun updateChartSampling() {
        val shouldSample = statsVisible && _connection.value.state == ConnState.CONNECTED
        if (shouldSample && chartJob == null) {
            chartJob = viewModelScope.launch {
                while (true) {
                    delay(1000)
                    val down = _connection.value.downSpeed
                    val next = (_chart.value + down).takeLast(60)
                    _chart.value = next
                }
            }
        } else if (!shouldSample) {
            chartJob?.cancel()
            chartJob = null
        }
    }

    /** Best (lowest) ping of the current session. */
    private val _bestSessionPing = MutableStateFlow(-1L)
    val bestSessionPing: StateFlow<Long> = _bestSessionPing.asStateFlow()
}
