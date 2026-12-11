package com.amyrmo.damavand.lite

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Resources
import android.net.VpnService
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.service.quicksettings.TileService
import androidx.compose.ui.graphics.toArgb
import androidx.core.app.NotificationCompat
import com.amyrmo.damavand.lite.aether.AetherArgs
import com.amyrmo.damavand.lite.aether.AetherCore
import com.amyrmo.damavand.lite.aether.AetherEngine
import com.amyrmo.damavand.lite.aether.AetherExit
import com.amyrmo.damavand.lite.aether.AetherPsiphon
import com.amyrmo.damavand.lite.aether.AetherSettings
import com.amyrmo.damavand.lite.aether.AetherTor
import com.amyrmo.damavand.lite.root.RootProxyManager
import com.amyrmo.damavand.lite.ui.theme.AccentPalettes
import com.amyrmo.damavand.lite.ui.theme.LiteFormat
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.URL
import kotlin.math.max

/**
 * Damavand Lite — minimal VPN service (DMcore core + hev tun bridge).
 *
 * Lite rules (see the design spec):
 * - No wake lock (wake lock off by default; the foreground service keeps
 *   the process alive, the CPU may sleep — that is the battery story).
 * - Quiet notification: IMPORTANCE_MIN + setOnlyAlertOnce, session total.
 * - Screen-off freeze: the poller keeps a slow health-check tick while the
 *   screen is off but does not repaint the notification.
 * - Kill switch: on an UNEXPECTED tunnel drop with the kill switch on, the
 *   tun stays established (traffic entering it is dropped) while the
 *   service reconnects up to three times with backoff. An intentional disconnect closes the tun.
 * - One core per connection (DMcore only).
 */
class LiteVpnService : VpnService() {

    // Status, log and notification text in the in-app language: every
    // getString() goes through getResources(), and the plain service
    // context followed the system language.
    override fun getResources(): Resources =
        if (baseContext == null) super.getResources()
        else LocaleHelper.localized(baseContext).resources

    companion object {
        const val ACTION_START = "com.amyrmo.damavand.lite.START"
        const val ACTION_STOP = "com.amyrmo.damavand.lite.STOP"
        const val ACTION_QUERY = "com.amyrmo.damavand.lite.QUERY"
        // 3.2.21: re-fetch the exit location/IP/ISP (the pill's
        // refresh button) — only while connected.
        const val ACTION_REFRESH_LOCATION = "com.amyrmo.damavand.lite.REFRESH_LOCATION"
        const val ACTION_STATUS = "com.amyrmo.damavand.lite.STATUS"
        const val ACTION_LOG = "com.amyrmo.damavand.lite.LOG"

        /**
         * Whether the tunnel is up, as the service last broadcast it
         * (1.0.7, U-18): the in-process truth for readers that cannot
         * wait for a broadcast (Tasker, the tile). Synced in
         * [LiteVpnService.broadcastStatus] on every state change.
         */
        @Volatile
        var tunnelRunning = false

        /**
         * Whether the tunnel passed its real test and is carrying
         * traffic (1.0.20 audit: tunnelRunning is true while merely
         * connecting, so Tasker/the tile could not tell the two
         * apart). Synced in [LiteVpnService.broadcastStatus].
         */
        @Volatile
        var tunnelConnected = false

        /**
         * Wave B (item 7): the SOCKS port the live tunnel actually
         * listens on. With a dynamic port this is the random
         * per-session port, not the setting — the DNS scanner reads
         * it to reach the tunnel. 0 = no tunnel has published a
         * port yet (or the tunnel is down). Synced where
         * activeSocksPort is set, cleared in broadcastStatus when
         * the tunnel is not running.
         */
        @Volatile
        var liveSocksPort = 0

        /**
         * The live local HTTP proxy port (socksPort+1) while the
         * tunnel is up, or null when there is none (Wave B 1.0.31:
         * per-subscription update-via-proxy). Set when a connect
         * resolves its ports, cleared by [stopTunnel]/[onDestroy].
         * Readers (ProfileRepository) treat null as "no proxy" and
         * fail a via-proxy fetch instead of going direct.
         */
        @Volatile
        var activeLocalHttpPort: Int? = null

        /** The local HTTP proxy's Basic credential (user to pass), or
         * null when the inbound runs without auth. Same lifetime as
         * [activeLocalHttpPort]. */
        @Volatile
        var activeLocalProxyAuth: Pair<String, String>? = null

        // 3.2.26 (Oblivion GeoService._providers/_ispProviders): the
        // location chain — Cloudflare trace first, then ipwho.is,
        // ipinfo.io, ipapi.co, ip-api.com. One endpoint is not
        // enough: any single one can be blocked or slow through the
        // exit, and then the pill stayed "Unknown" and no flag
        // showed at all.
        private const val TRACE_URL = "https://www.cloudflare.com/cdn-cgi/trace"
        private val LOCATION_PROVIDERS = listOf(
            TRACE_URL,
            "https://ipwho.is/",
            "https://ipinfo.io/json",
            "https://ipapi.co/json/",
            "http://ip-api.com/json/?fields=status,country,countryCode,city,isp,query",
        )
        private val ISP_PROVIDERS = listOf(
            "https://ipwho.is/",
            "http://ip-api.com/json/?fields=status,country,countryCode,city,isp,query",
            "https://ipinfo.io/json",
        )

        const val EXTRA_LINK = "link"
        const val EXTRA_LINKS = "links"
        const val EXTRA_KILL_SWITCH = "kill_switch"
        /** 3.1.0: fastest-connect candidates, in preference order. */
        const val EXTRA_CANDIDATES = "candidates"
        // 3.2.8 (Auto): the links are an autoselect group, and the id
        // of the Auto entry that started it ("auto:all" / "auto:sub:…").
        const val EXTRA_AUTO_SELECT = "auto_select"
        const val EXTRA_AUTO_ID = "auto_id"
        // 3.2.10 (Aether): the single link is an Aether profile
        // ("aether://<uuid>") — no pre-test, the core measures itself.
        const val EXTRA_AETHER = "aether"
        // 1.0.20 (audit #19/#20): a manual single pick — the user
        // tapped one named server — plus its profile id, so the
        // service can tell it from a fastest-fallback single link,
        // a single-member Auto link, a tile pick and a Tasker pick.
        // A manual pick never falls back to other servers: after
        // one retry it fails with conn_server_no_response.
        const val EXTRA_MANUAL = "manual"
        const val EXTRA_PROFILE_ID = "profile_id"
        // 1.0.20 (audit): the chain id behind an EXTRA_LINKS chain,
        // so the service need not re-resolve identity by link text.
        const val EXTRA_CHAIN_ID = "chain_id"
        // 3.2.0: the display name for a group (notification title).
        const val EXTRA_NAME = "name"
        /** 3.1.0: the URL a real tunnel test fetches. */
        const val EXTRA_TEST_URL = "test_url"

        const val STATE_DISCONNECTED = "disconnected"
        const val STATE_CONNECTING = "connecting"
        const val STATE_CONNECTED = "connected"

        private const val CHANNEL_ID = "lite"
        private const val NOTIF_ID = 1
        // 1.0.28 (audit-1027 #259): a speed-drop candidate must be
        // under this delay — switching from one terrible member to
        // another is not an improvement.
        private const val SPEED_DROP_MAX_DELAY_MS = 1000L
        private const val SOCKS_PORT = 1080
        private const val TEST_PORT = 1180

        fun formatBytes(bytes: Long): String {
            if (bytes < 1024) return "$bytes B"
            if (bytes < 1024 * 1024) return "%.1f KB".format(bytes / 1024.0)
            if (bytes < 1024 * 1024 * 1024) return "%.1f MB".format(bytes / 1024.0 / 1024.0)
            return "%.2f GB".format(bytes / 1024.0 / 1024.0 / 1024.0)
        }
    }

    // Written from the main thread (start/stop commands) and read/written
    // from the connect, reconnect and poller threads: all @Volatile.
    @Volatile private var worker: Thread? = null
    @Volatile private var poller: Thread? = null
    // 1.0.28 (audit-1027 probe one-liner): the health probe runs on
    // its own thread so it never blocks the sampling thread.
    @Volatile private var probeThread: Thread? = null
    @Volatile private var running = false
    @Volatile private var connected = false
    @Volatile private var killSwitchOn = false
    @Volatile private var intentionalStop = false
    @Volatile private var tun: ParcelFileDescriptor? = null
    // Connect-session generation: bumped on every start and stop, so a
    // connect/reconnect worker that is still blocked (in a real test, a
    // core start, establish) when the user disconnects can tell its
    // session is gone and must not bring the tunnel up afterwards.
    private val sessionGen = java.util.concurrent.atomic.AtomicInteger(0)
    // 1.0.20: serialises a connect's entry (gate decision + session
    // flags) with a stop's teardown, closing the HandoverGate race
    // where a kill-switch reconnect could revive a tunnel after an
    // intentional user stop.
    private val lifecycleLock = Any()

    // 3.2.23: a connect already running — a second runConnect (a new
    // ACTION_START, or the kill-switch reconnect thread) must never
    // overlap it: the second Aether start SIGTERMs the first core
    // mid-startup (exit 143, zero output). Claimed in startTunnel,
    // released when the connect worker returns, and defensively in
    // stopTunnel.
    private val connectInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

    // 3.2.27 (PattNG HandoverGate): the kill-switch reconnect of a
    // dropped tunnel claims its start under this gate; stopTunnel
    // closes it, so a reconnect claimed before the stop goes on and
    // none is claimed after — a stop that came meanwhile owns what
    // follows, as in PattNG's launchCore goesOn checks.
    private val handoverGate = HandoverGate()

    private fun sessionLive(gen: Int): Boolean =
        running && !intentionalStop && gen == sessionGen.get()
    // 1.0.7 (B-11): these are written on the main thread and read on
    // the reconnect/poller threads — @Volatile like the rest.
    @Volatile private var currentLinks: List<String> = emptyList()
    @Volatile private var currentCandidates: List<String> = emptyList()
    @Volatile private var currentTestUrl: String = "https://www.google.com/generate_204"

    // 1.0.7 (B-6): at most one onTunnelDropped runs at a time — the
    // poller and the core-shutdown callback could fire together and
    // spawn two reconnect threads + a double native stop.
    private val dropHandling = java.util.concurrent.atomic.AtomicBoolean(false)

    // 1.0.28 (audit-1027 #257): consecutive kill-switch reconnect
    // attempts in the current user session. A fresh user connect
    // resets the count; a reconnect never does. After 3 attempts
    // the tunnel gives up with conn_server_no_response instead of
    // looping connect -> drop forever.
    @Volatile private var killSwitchReconnectCount: Int = 0

    // 1.0.7 (B-9): the in-flight location thread, so a refresh can
    // interrupt it instead of letting it run ~30 s and race the new
    // session's fields.
    @Volatile private var locThread: Thread? = null

    @Volatile private var location = ""
    @Volatile private var countryCode = ""
    // 3.2.21 (Damavand ConnectionInfoPill): the exit IP and ISP of
    // the connected tunnel, fetched with the location above.
    @Volatile private var ip = ""
    @Volatile private var isp = ""
    @Volatile private var pingMs: Long = -1
    @Volatile private var downSpeed: Long = 0
    @Volatile private var upSpeed: Long = 0
    // 1.0.28 (audit-1027 #264): short rolling average (EMA, ~3
    // ticks) of the raw tick rate, for display only; -1 means no
    // sample yet. The raw tick value stays the speed-drop input.
    @Volatile private var downSpeedEma: Long = -1
    @Volatile private var upSpeedEma: Long = -1
    @Volatile private var totalDown: Long = 0
    @Volatile private var totalUp: Long = 0
    // 1.0.1.4: the app's Battery Saver, read once per session in
    // startTunnel (same rule as the poller cadence) — while it is on,
    // the notification shows only "Connected", never frozen zeros.
    @Volatile private var batterySaverOn: Boolean = false

    /**
     * 1.0.7 (D-1): the notification theme values, cached — notifColor
     * used to runBlocking-read them from the DataStore on EVERY
     * poller tick (and on the main thread, from startTunnel). They
     * are loaded once on a background thread in onCreate and
     * refreshed by the poller (see updateNotification); a theme
     * change applies within one tick, like before, but no tick ever
     * blocks on the DataStore.
     */
    @Volatile private var cachedNotifDynamic: Boolean = false
    @Volatile private var cachedNotifThemeMode: String = "system"
    // 1.0.11: the picked palette accent, resolved to ARGB (the
    // notification must follow the palette like the rest of the UI).
    @Volatile private var cachedNotifAccent: Int = 0xFFE5322D.toInt()
    @Volatile private var notifThemeLoaded: Boolean = false
    @Volatile private var lastDetail = ""
    // Audit-1029 (M19): the specific reason a config build failed
    // (e.g. a duplicated exit-node name) — shown in place of the
    // generic "config failed" detail when set.
    @Volatile private var aetherExitDetail: String? = null
    @Volatile private var lastError: String? = null
    @Volatile private var connectedAt: Long = 0
    @Volatile private var currentProfileName: String = ""
    // Displayed ping (3.2.0): the connected profile's tested ping, NOT the
    // live probe — the probe is a full HTTPS fetch through the tunnel
    // (page-load latency, ~10x the server ping) and is health-check only.
    @Volatile private var profilePingMs: Long = -1
    @Volatile private var probePingMs: Long = -1
    // Resolved per-connect ports (3.2.0): the configured SOCKS port, or a
    // random one when dynamic-port is on; the test port is always +100.
    @Volatile private var activeSocksPort: Int = SOCKS_PORT
    @Volatile private var activeTestPort: Int = TEST_PORT
    // Proxy-only mode (3.2.0): DMcore + SOCKS, no tun, no hev bridge.
    @Volatile private var proxyOnlyMode: Boolean = false
    // Root mode (3.2.10, PattNG): no tun either — system traffic is
    // steered into the core's SOCKS inbound by iptables + a root-run hev.
    @Volatile private var rootMode: Boolean = false
    // Auto mode (3.2.8, Damavand): the links are an autoselect group.
    @Volatile private var autoMode: Boolean = false
    @Volatile private var autoId: String? = null
    // 1.0.23 (speed-drop switch): Auto-only live-throughput monitor.
    // Armed only after the session once proved fast (peak >= 2x the
    // threshold), so a slow start or an idle tunnel never flaps
    // through members; a sustained collapse pins the best healthy
    // member — a silent in-core switch, no disconnect. Manual
    // sessions never reach the check (autoMode is false there).
    @Volatile private var speedDropEnabled: Boolean = true
    @Volatile private var speedDropThresholdBps: Long = 100L * 1024L
    @Volatile private var speedDropWindowMs: Long = 10_000L
    @Volatile private var speedDropBelowSinceMs: Long = 0L
    @Volatile private var speedDropLastSwitchMs: Long = 0L
    @Volatile private var speedDropPeakBps: Long = 0L
    @Volatile private var speedDropNoCandidateLogged: Boolean = false
    // 1.0.28 (audit-1027 #263): bytes moved since the current
    // below-threshold window started — 0 over a whole window means
    // idle, not slow, and must not trigger a switch.
    @Volatile private var speedDropWindowBytes: Long = 0L
    // Audit-1029 (M15, app side): consecutive polls where the
    // pinned member is Dead — after two, the pin is released so
    // Auto can pick a live member again.
    @Volatile private var deadPinStreak: Int = 0
    // 1.0.20 (audit #19/#20): a manual single pick — see EXTRA_MANUAL.
    // Carried across kill-switch reconnects, so a dropped manual
    // session retries the same server instead of falling back.
    @Volatile private var manualMode: Boolean = false
    @Volatile private var currentProfileId: String? = null
    @Volatile private var currentChainId: String? = null
    // Aether mode (3.2.10, PattNG): the link is an Aether profile;
    // the config is buildAether and the core process runs beside DMcore.
    @Volatile private var aetherMode: Boolean = false
    @Volatile private var autoSessionActive: Boolean = false
    private var networkWatch: android.net.ConnectivityManager.NetworkCallback? = null
    // Wave B item 5: the network type the live config was built for
    // ("wifi" / "mobile" / "ethernet" / "any") — a type change
    // rebuilds the config so network-scoped routing rules take
    // effect. Null until the watcher first registers.
    @Volatile private var lastNetworkType: String? = null
    // Show live speeds in the notification (3.2.0 setting, cached per connect).
    @Volatile private var showSpeedNotif: Boolean = true
    // Display name passed by the caller (group name).
    @Volatile private var displayName: String? = null
    // Live per-server usage (3.2.0): bytes already attributed to the exit
    // profile this session, so the Stats tab is never empty mid-session.
    @Volatile private var recordedUsage: Long = 0
    @Volatile private var usageProfileId: String? = null
    // Auto member names (3.2.8): profile id → display name, resolved
    // once at connect so the poller never reads the disk per tick.
    @Volatile private var autoMemberNames: Map<String, String> = emptyMap()

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * The system revoked the VPN (another VPN app was started, or the
     * user turned it off in Settings > VPN). The interface is already
     * gone; the default implementation only calls stopSelf(), which
     * skipped stopTunnel: no final status broadcast (the app, tile and
     * widget kept showing "connected"), no usage record, and the poller
     * kept running and could treat the dead tunnel as an unexpected drop
     * (kill-switch reconnect). Stop like a user disconnect.
     */
    override fun onRevoke() {
        broadcastLog("VPN permission revoked by the system")
        intentionalStop = true
        stopTunnel()
    }

    /**
     * Reloads the cached settings on a background thread (1.0.7,
     * D-1): the notification theme + battery saver used to be
     * runBlocking-read from the DataStore on the main thread (in
     * startTunnel, right before startForeground) and on every
     * poller tick. The cache is the only thing those paths read
     * now; this refresh runs at service start, at each session
     * start, and every 30 poller ticks, so a toggle applies within
     * a session or two — never by blocking the main thread.
     */
    private val settingsLoadRunning = java.util.concurrent.atomic.AtomicBoolean(false)

    // 1.0.20: the in-flight settings load, so startTunnel can wait
    // for it instead of posting the first "Connecting" notification
    // with the default Damavand Red.
    @Volatile private var settingsLoadLatch: java.util.concurrent.CountDownLatch? = null

    /** Reads the notification theme + battery saver into the cache. Runs inside runBlocking. */
    private suspend fun loadSettingsValues() {
        val store = SettingsStore(applicationContext)
        cachedNotifDynamic = store.dynamicColorNow()
        cachedNotifThemeMode = store.themeModeNow()
        // 1.0.11: the picked palette accent for the
        // notification (unknown id → Damavand Red).
        cachedNotifAccent = AccentPalettes.byId(store.accentPaletteNow())?.accent?.toArgb()
            ?: 0xFFE5322D.toInt()
        batterySaverOn = store.batterySaverNow()
        notifThemeLoaded = true
    }

    private fun refreshSettingsCache() {
        if (!settingsLoadRunning.compareAndSet(false, true)) return
        val latch = java.util.concurrent.CountDownLatch(1)
        settingsLoadLatch = latch
        Thread({
            try {
                kotlinx.coroutines.runBlocking { loadSettingsValues() }
                // 1.0.20: a late load (or a palette change mid-connect)
                // must repaint the live notification, or the first
                // notification keeps the default colour until the
                // poller refreshes it (~30 s, and only once connected).
                try { if (running) updateNotification() } catch (_: Exception) {}
            } catch (_: Exception) {
            } finally {
                settingsLoadLatch = null
                latch.countDown()
                settingsLoadRunning.set(false)
            }
        }, "lite-settings-load").apply { isDaemon = true }.start()
    }

    /**
     * 1.0.20 (reported bug): the first "Connecting" notification was
     * built from the still-empty cache — Damavand Red — because the
     * async load had not landed and the poller (which refreshes the
     * theme) only runs once connected. Wait briefly for a load already
     * in flight, or load inline with a short timeout, so the first
     * notification already uses the picked palette / dynamic colour.
     * The wait is capped (500 ms) so startForeground is never delayed
     * into an ANR; a DataStore read is a small file read, normally <50 ms.
     */
    private fun ensureSettingsLoaded(timeoutMs: Long = 500) {
        if (notifThemeLoaded) return
        val latch = settingsLoadLatch
        if (latch != null) {
            try { latch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS) } catch (_: Exception) {}
            if (notifThemeLoaded) return
        }
        try {
            kotlinx.coroutines.runBlocking {
                kotlinx.coroutines.withTimeoutOrNull(timeoutMs) { loadSettingsValues() }
            }
        } catch (_: Exception) {
        }
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()
        // 1.0.7 (D-1): load the notification theme + battery saver
        // once, off the main thread — onCreate runs on main, and
        // startTunnel used to runBlocking-read these on main too.
        // Defaults (Damavand Red, saver off) apply until the read
        // lands; the poller refreshes the theme values periodically.
        refreshSettingsCache()
        // 3.2.16 (#51): the ViewModel asks for the current state with
        // an ACTION_QUERY broadcast — but the service only handled it
        // in onStartCommand, so the query went nowhere and the app
        // never learned a running service existed. Answer it here.
        try {
            val filter = IntentFilter(ACTION_QUERY)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(queryReceiver, filter, RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(queryReceiver, filter)
            }
        } catch (_: Exception) {
        }
        // Rust variant: the DMcore API has no core-shutdown callback,
        // so nothing is registered here. A core that dies unexpectedly is
        // caught by the service poller (probe failures with no traffic
        // flowing, the 1.0.12 gate) instead of a callback.
    }

    private val queryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ACTION_QUERY) broadcastStatus()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                killSwitchOn = intent.getBooleanExtra(EXTRA_KILL_SWITCH, false)
                // A chain arrives as EXTRA_LINKS (entry first, exit last);
                // a single server arrives as EXTRA_LINK (2.0.2 path);
                // fastest-connect arrives as EXTRA_CANDIDATES (3.1.0).
                val links = intent.getStringArrayListExtra(EXTRA_LINKS)
                    ?: intent.getStringExtra(EXTRA_LINK)?.let { arrayListOf(it) }
                val candidates = intent.getStringArrayListExtra(EXTRA_CANDIDATES) ?: arrayListOf()
                val testUrl = intent.getStringExtra(EXTRA_TEST_URL)
                    ?.takeIf { it.isNotBlank() }
                    ?: "https://www.google.com/generate_204"
                // 3.2.8 (Auto): the links are an autoselect group.
                val autoSelect = intent.getBooleanExtra(EXTRA_AUTO_SELECT, false)
                val autoId = intent.getStringExtra(EXTRA_AUTO_ID)
                // 3.2.10 (Aether): the link is an Aether profile.
                val aether = intent.getBooleanExtra(EXTRA_AETHER, false)
                // 1.0.20 (audit #20): the manual marker + identity.
                val manual = intent.getBooleanExtra(EXTRA_MANUAL, false)
                val profileId = intent.getStringExtra(EXTRA_PROFILE_ID)
                val chainId = intent.getStringExtra(EXTRA_CHAIN_ID)
                displayName = intent.getStringExtra(EXTRA_NAME)
                // 1.0.1.2 (#94): a start request while a session runs
                // switches to it (V2rayNG: connect → stop → start)
                // instead of being silently dropped — Tasker and
                // shortcuts could never switch servers.
                // 1.0.1.18 (H2): a start while a session runs switches
                // to it — but stopTunnel() ends in stopSelf(), which
                // would destroy the service right after this
                // onStartCommand returns, tearing the new session down
                // in onDestroy(). The switch teardown must not terminate
                // the service; the new session owns it now.
                if (running) stopTunnel(stopService = false)
                startTunnel(links ?: emptyList(), candidates, testUrl, autoSelect, autoId, aether, manual, profileId, chainId)
            }
            ACTION_STOP -> {
                intentionalStop = true
                stopTunnel()
            }
            ACTION_QUERY -> broadcastStatus()
            ACTION_REFRESH_LOCATION -> if (connected) fetchLocation()
        }
        return START_NOT_STICKY
    }

    // ---- notification (3.1.2: like the main Damavand app — the
    // server name as the title, live speeds as the text, the TOTAL
    // session volume as the short-critical chip, DMcore as the
    // sub-text, a running chronometer, and a disconnect action) ----

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, getString(R.string.app_name), NotificationManager.IMPORTANCE_MIN
            )
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
    }

    /** Bytes/sec → "12.4 Mbps" / "1.2 Gbps" (Latin digits, like the main app). */
    private fun formatRateLatin(bytesPerSec: Long): String {
        // 1.0.26: same KB/s rule as LiteFormat.formatRate — a slow
        // tunnel must not read "0.0 Mbps" in the notification.
        val mbps = bytesPerSec * 8.0 / 1_000_000.0
        if (mbps < 1.0) return "%.1f KB/s".format(bytesPerSec / 1024.0)
        return if (mbps >= 1000) "%.1f Gbps".format(mbps / 1000)
        else "%.1f Mbps".format(mbps)
    }

    private fun openAppIntent(): PendingIntent {
        // 1.0.7 (D-2): getLaunchIntentForPackage can return null — a
        // null intent NPEs inside PendingIntent.getActivity and every
        // notification build (each poller tick) would crash.
        val launch = packageManager.getLaunchIntentForPackage(packageName)
            ?: Intent(this, MainActivity::class.java).apply {
                action = Intent.ACTION_MAIN
                addCategory(Intent.CATEGORY_LAUNCHER)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
        return PendingIntent.getActivity(
            this, 0, launch,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    /** The connected profile's tested ping (the exit hop for a chain). */
    private fun resolveProfilePing(links: List<String>): Long {
        return try {
            val repo = ProfileRepository(applicationContext)
            val profiles = repo.loadProfiles()
            val exitLink = links.lastOrNull() ?: return -1
            profiles.firstOrNull { it.link == exitLink }?.lastPingMs?.takeIf { it > 0 } ?: -1
        } catch (_: Exception) {
            -1
        }
    }

    /**
     * An Auto group's displayed ping: the initial member's tested
     * ping (1.0.28, audit-1027 #258). [initialTag] is the remembered
     * pick ("proxy@N"); with no remembered pick the first member is
     * the initial one. Never the group minimum — that value may be
     * days old and belong to a member that was never picked.
     */
    private fun resolveBalancerPing(links: List<String>, initialTag: String?): Long {
        return try {
            val repo = ProfileRepository(applicationContext)
            val profiles = repo.loadProfiles()
            val initialLink = initialTag?.removePrefix("proxy@")?.toIntOrNull()
                ?.let { links.getOrNull(it) }
                ?: links.firstOrNull() ?: return -1
            profiles.firstOrNull { it.link == initialLink }?.lastPingMs?.takeIf { it > 0 } ?: -1
        } catch (_: Exception) {
            -1
        }
    }

    /** The connected server's display name (the chain name for a chain). */
    private fun resolveProfileName(links: List<String>): String {
        return try {
            val repo = ProfileRepository(applicationContext)
            val profiles = repo.loadProfiles()
            if (links.size > 1) {
                val ids = links.mapNotNull { link -> profiles.firstOrNull { it.link == link }?.id }
                val chain = repo.loadChains().firstOrNull { it.memberIds == ids }
                if (chain != null) return chain.name
            }
            profiles.firstOrNull { it.link == links.firstOrNull() }?.name ?: getString(R.string.app_name)
        } catch (_: Exception) {
            getString(R.string.app_name)
        }
    }

    // 3.2.11 (his order): when Material You (dynamic color) is on, the
    // live notification takes the dynamic primary — dark system_accent1_200,
    // light system_accent1_600, the same primary LiteTheme's dynamic scheme
    // uses — so the notification and the app are one colour; otherwise
    // the picked palette accent (Damavand Red when nothing is picked).
    // 1.0.7 (D-1): reads the cached theme values (loaded in onCreate,
    // refreshed by the poller) — no DataStore read, no block, on any
    // thread. Until the cache loads, Damavand Red applies.
    private fun notifColor(): Int {
        val dynamic = cachedNotifDynamic
        if (!dynamic || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return cachedNotifAccent
        val themeMode = cachedNotifThemeMode
        val dark = when (themeMode) {
            "dark" -> true
            "light" -> false
            else -> (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
                android.content.res.Configuration.UI_MODE_NIGHT_YES
        }
        return try {
            getColor(if (dark) android.R.color.system_accent1_200 else android.R.color.system_accent1_600)
        } catch (_: Exception) {
            cachedNotifAccent
        }
    }

    private fun notification(): Notification {
        val stopIntent = Intent(this, LiteVpnService::class.java).setAction(ACTION_STOP)
        val stopPending = PendingIntent.getService(
            this, 0, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val b = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_lite)
            .setColor(notifColor())
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            // 3.2.0 (live notification, like main Damavand): promoted
            // ongoing + the total-volume chip. Needs core-ktx 1.17.0
            // (compileSdk 36) — both calls are absent in 1.13.1.
            .setRequestPromotedOngoing(true)
            .setContentIntent(openAppIntent())
        if (!connected) {
            return b
                .setContentTitle(getString(R.string.app_name))
                .setContentText(getString(R.string.notif_connecting))
                .setShowWhen(false)
                .addAction(0, getString(R.string.notif_disconnect), stopPending)
                .build()
        }
        // 1.0.1.4: with the app's Battery Saver on, the notification
        // shows only "Connected" — no speeds, no totals, no volume
        // chip. The 1.0.1.2 freeze left the numbers stuck at 0, which
        // reads as broken; a static Connected never lies.
        if (batterySaverOn) {
            return b
                .setContentTitle(currentProfileName.ifBlank { getString(R.string.app_name) })
                .setContentText(getString(R.string.notif_connected))
                .setShowWhen(connectedAt > 0)
                .setWhen(if (connectedAt > 0) connectedAt else System.currentTimeMillis())
                .setUsesChronometer(connectedAt > 0)
                .addAction(0, getString(R.string.notif_disconnect), stopPending)
                .build()
        }
        val speeds = "↓ ${formatRateLatin(downSpeed)} · ↑ ${formatRateLatin(upSpeed)}"
        val totals = getString(R.string.notif_totals, formatBytes(totalDown), formatBytes(totalUp))
        // 3.2.0: with speeds off, the notification shows the totals only.
        val contentText = if (showSpeedNotif) speeds else totals
        val bigText = if (showSpeedNotif) "$speeds\n$totals" else totals
        return b
            .setContentTitle(currentProfileName.ifBlank { getString(R.string.app_name) })
            .setContentText(contentText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(bigText))
            .setSubText(when { aetherMode -> "Aether"; else -> "DMcore" })
            // 3.2.0: the total session volume as the short critical chip
            // (status-bar chip on Android 15+ with promoted ongoing).
            .setShortCriticalText(formatBytes(totalDown + totalUp))
            .setShowWhen(connectedAt > 0)
            .setWhen(if (connectedAt > 0) connectedAt else System.currentTimeMillis())
            .setUsesChronometer(connectedAt > 0)
            .addAction(0, getString(R.string.notif_disconnect), stopPending)
            .build()
    }

    private fun updateNotification() {
        // Never repost the ongoing notification after the service stopped.
        if (!running) return
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, notification())
    }

    // ---- broadcasts ----

    private fun broadcastStatus() {
        // 1.0.7 (U-18): keep the static tunnel flag in step — it is
        // the in-process truth for Tasker/the tile.
        tunnelRunning = running
        tunnelConnected = running && connected
        // Wave B (item 7): the live SOCKS port is only meaningful
        // while the tunnel runs — clear it on the way down so a
        // scanner after a disconnect cannot probe a dead port.
        if (!running) liveSocksPort = 0
        val state = when {
            !running -> STATE_DISCONNECTED
            connected -> STATE_CONNECTED
            else -> STATE_CONNECTING
        }
        refreshTile(state)
        sendBroadcast(
            Intent(ACTION_STATUS)
                .putExtra("state", state)
                .putExtra("detail", lastDetail)
                .putExtra("location", location)
                .putExtra("countryCode", countryCode)
                .putExtra("ip", ip)
                .putExtra("isp", isp)
                .putExtra("ping", pingMs)
                // 1.0.20 (audit): the connected identity — which
                // profile/Auto entry traffic actually exits through
                // — so the UI, tile and widget can show it instead
                // of the pre-tap selection.
                .putExtra("profileId", usageProfileId ?: currentProfileId ?: "")
                .putExtra("profileName", currentProfileName)
                .putExtra("autoId", autoId ?: "")
                .putExtra("manual", manualMode)
                .putExtra("downSpeed", downSpeed)
                .putExtra("upSpeed", upSpeed)
                .putExtra("totalDown", totalDown)
                .putExtra("totalUp", totalUp)
                // 1.0.20 (audit UI-33): the service owns the real
                // connect instant — the UI's local sessionStartMs
                // restarted the elapsed timer on every app launch
                // while a tunnel was already up.
                .putExtra("connectedAt", connectedAt)
                .setPackage(packageName)
        )
    }

    // 3.2.6: the QS tile reads the last state from prefs (it cannot
    // start the service just to ask), and is woken on every change.
    @Volatile private var lastTileState: String? = null

    private fun refreshTile(state: String) {
        if (state == lastTileState) return
        lastTileState = state
        try {
            getSharedPreferences("lite_tile", MODE_PRIVATE).edit()
                .putBoolean("connected", state == STATE_CONNECTED)
                .putBoolean("connecting", state == STATE_CONNECTING)
                .apply()
        } catch (_: Exception) {
        }
        try {
            TileService.requestListeningState(
                this, ComponentName(this, LiteTileService::class.java)
            )
        } catch (_: Exception) {
        }
    }

    private fun broadcastLog(line: String) {
        AppLog.addLine(line)
        sendBroadcast(Intent(ACTION_LOG).putExtra("line", line).setPackage(packageName))
    }

    // ---- connect ----

    /**
     * Flushes the usage the poller has not recorded yet (3.1.0/3.2.0:
     * the poller records every 10 ticks, so up to 10 s can be pending).
     * The volume belongs to the exit profile (the last link). Used by
     * stopTunnel and, since 1.0.1.2 (#106), by startTunnel before it
     * zeroes the session counters on a reconnect.
     */
    private fun recordUsageRemainder() {
        if (connected && totalDown + totalUp > recordedUsage && currentLinks.isNotEmpty()) {
            try {
                val exitLink = currentLinks.last()
                val profileId = usageProfileId
                    ?: ProfileRepository(applicationContext)
                        .loadProfiles().firstOrNull { it.link == exitLink }?.id
                if (profileId != null) {
                    RoutingStore(applicationContext)
                        .recordUsage(profileId, totalDown + totalUp - recordedUsage)
                    recordedUsage = totalDown + totalUp
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun startTunnel(
        links: List<String>,
        candidates: List<String> = emptyList(),
        testUrl: String = "https://www.google.com/generate_204",
        autoSelect: Boolean = false,
        autoId: String? = null,
        aether: Boolean = false,
        manual: Boolean = false,
        profileId: String? = null,
        chainId: String? = null,
        // 1.0.20: a kill-switch reconnect must refuse when the gate
        // was closed after its claim; a user connect opens the gate.
        fromReconnect: Boolean = false,
    ) {
        // 3.2.23: never overlap two connects (see the field comment).
        if (!connectInFlight.compareAndSet(false, true)) {
            // 1.0.20 (audit): the refusal used to be a log line
            // only — a second rapid tap looked like nothing
            // happened. Surface it on the status broadcast too.
            broadcastLog("connect already in progress — ignoring")
            lastDetail = getString(R.string.conn_service_start_failed)
            broadcastStatus()
            return
        }
        // Audit-1029 (M18): a key renewal owns the core until it
        // finishes — a connect that lands now (tile, Tasker, a
        // kill-switch reconnect) would be killed by the renewal's
        // finally, or kill the renewal's exit DMcore itself. Refuse
        // before claiming anything, the way the renewal refuses
        // while connected.
        if (AetherEngine.isRenewing) {
            connectInFlight.set(false)
            lastDetail = getString(R.string.aether_keys_renewing)
            broadcastStatus()
            broadcastLog("connect refused: a key renewal is running")
            return
        }
        // 1.0.20: gate decision + session flags are one atomic step
        // under lifecycleLock (stopTunnel takes the same lock).
        val gateOk = synchronized(lifecycleLock) {
            if (fromReconnect && !handoverGate.isOpen) {
                false
            } else {
                // 3.2.27 (PattNG HandoverGate): a new session opens
                // the gate for the reconnect of a dropped tunnel;
                // stopTunnel closes it.
                handoverGate.open()
                running = true
                true
            }
        }
        if (!gateOk) {
            connectInFlight.set(false)
            return
        }
        connected = false
        intentionalStop = false
        autoMode = autoSelect
        this.autoId = autoId
        aetherMode = aether
        // 1.0.20 (audit #19/#20): a manual pick is manual only for
        // a single non-Auto, non-chain link; Auto/chain/candidates
        // sessions never carry it (their callers do not set it).
        manualMode = manual && !autoSelect && chainId == null
        currentProfileId = profileId
        currentChainId = chainId
        autoSessionActive = false
        AutoSelect.end()
        speedDropBelowSinceMs = 0L
        speedDropLastSwitchMs = 0L
        speedDropPeakBps = 0L
        speedDropNoCandidateLogged = false
        speedDropWindowBytes = 0L
        // 1.0.28 (audit-1027 #257): a fresh user connect starts a
        // new kill-switch reconnect budget; a reconnect keeps it.
        if (!fromReconnect) killSwitchReconnectCount = 0
        // 1.0.28 (audit-1027 #264): a new core means new rate samples.
        downSpeedEma = -1
        upSpeedEma = -1
        location = ""
        countryCode = ""
        ip = ""
        isp = ""
        pingMs = -1
        // 1.0.1.2 (#106): a kill-switch reconnect re-enters startTunnel
        // WITHOUT stopTunnel — flush the unrecorded remainder first,
        // or up to 10 s of Stats usage (and the notification session
        // total) is lost when the counters below are zeroed.
        recordUsageRemainder()
        // 1.0.28 (audit-1027 #278): a kill-switch reconnect is the
        // same user session — keep its totals and clock (the
        // remainder was flushed above, so recordedUsage already
        // covers the preserved totals). Only a fresh user connect
        // zeroes them.
        downSpeed = 0; upSpeed = 0
        if (!fromReconnect) {
            totalDown = 0; totalUp = 0
            connectedAt = 0
        }
        lastDetail = ""
        lastError = null
        currentProfileName = ""
        profilePingMs = -1
        probePingMs = -1
        pingMs = -1
        currentLinks = links
        currentCandidates = candidates
        currentTestUrl = testUrl
        if (!fromReconnect) recordedUsage = 0
        usageProfileId = null
        // 1.0.1.4: the battery saver is read once per session — from
        // the cache (1.0.7, D-1: no runBlocking on the main thread
        // right before startForeground). Refresh it in the
        // background for the next session; this session uses the
        // cached value. A toggle applies on the next connect.
        refreshSettingsCache()
        // 1.0.20: palette must be loaded before the first
        // notification is built (see ensureSettingsLoaded).
        ensureSettingsLoaded()
        try {
            startForeground(NOTIF_ID, notification())
        } catch (e: Exception) {
            // 1.0.7 (A-15): on Android 12+ the service may not start
            // in the foreground from the background — fail the
            // connect cleanly with a message instead of crashing the
            // process (the old code had no catch at all here).
            connectInFlight.set(false)
            running = false
            lastDetail = getString(R.string.conn_error_generic, e.message ?: "")
            lastError = e.message
            broadcastStatus()
            stopSelf()
            return
        }
        broadcastStatus()

        val gen = sessionGen.incrementAndGet()
        worker = Thread({
            try {
                runConnect(links, candidates, testUrl, gen)
            } catch (e: Exception) {
                lastDetail = getString(R.string.conn_error_generic, e.message ?: "")
                lastError = e.message
                broadcastLog("ERROR: ${e.message}")
                broadcastStatus()
                stopTunnel()
            } finally {
                // 1.0.4 (B-1): release the guard ONLY when this worker's
                // session is still the current one. The old code cleared
                // it unconditionally, so an old worker unwinding after a
                // newer connect had claimed the guard cleared the NEW
                // session's claim — and two connects ran at once.
                // (3.2.23: release only once this worker has fully
                // unwound — its failure path already ran stopTunnel — so
                // a new start claimed earlier could otherwise overlap
                // this worker's teardown and kill the new core.)
                if (sessionGen.get() == gen) connectInFlight.set(false)
            }
        }, "lite-connect").also { it.start() }
    }

    /**
     * Connect to [links] if given (one link, or a chain in entry-first
     * order), to the first candidate that passes a real tunnel test
     * when [candidates] are given (3.1.0 fastest-connect: a stale
     * fastest pick no longer kills the connect — the next candidate
     * is tried), otherwise to the fastest-tested profile from the
     * repository. A single real tunnel test validates the chosen
     * profile(s) before the tun is established.
     */
    private fun runConnect(
        links: List<String>,
        candidates: List<String> = emptyList(),
        testUrl: String = "https://www.google.com/generate_204",
        gen: Int,
    ) {
        // 3.2.0: resolve the per-connect ports before any test runs, so
        // the test port and the connect port always belong together.
        val settings0 = loadDMcoreSettings()
        val (dynamicPort, proxyOnly, root) = try {
            kotlinx.coroutines.runBlocking {
                val s = SettingsStore(applicationContext)
                Triple(s.socksDynamicPortNow(), s.proxyOnlyNow(), s.rootModeNow())
            }
        } catch (_: Exception) {
            Triple(false, false, false)
        }
        // 3.2.0: show live speeds in the notification only when enabled.
        showSpeedNotif = try {
            kotlinx.coroutines.runBlocking {
                SettingsStore(applicationContext).showSpeedNotifNow()
            }
        } catch (_: Exception) {
            true
        }
        activeSocksPort = if (dynamicPort) (20000..39900).random() else settings0.socksPort
        // Wave B (item 7): publish the port the live tunnel really
        // listens on, for the DNS scanner (dynamic port = random).
        liveSocksPort = activeSocksPort
        activeTestPort = (activeSocksPort + 100).coerceAtMost(65535)
        // Wave B (1.0.31): the HTTP inbound only exists when the
        // HTTP proxy is on and socksPort+1 is a valid port (the
        // same guard DMcoreConfig builds it under) — otherwise no
        // via-proxy fetch may claim a proxy exists.
        activeLocalHttpPort =
            if (settings0.httpProxyEnabled && activeSocksPort + 1 in 1..65535) activeSocksPort + 1
            else null
        // Review fix: the HTTP inbound now takes the SOCKS credential
        // (Basic, 407 otherwise), so in-app fetches through it
        // (update-via-proxy, ruleset import) must authenticate too.
        activeLocalProxyAuth = settings0.socksUser.takeIf { it.isNotEmpty() }
            ?.let { it to settings0.socksPass }
        proxyOnlyMode = proxyOnly
        // 3.2.10 (PattNG root mode): root wins over proxy-only — both
        // skip the tun, but root also installs the system-wide rules.
        // Aether + root are NOT combined in 3.2.10 (the Aether core
        // is a child process, not the core the root rules steer to) —
        // an Aether connect takes the tun path instead.
        rootMode = root && !aetherMode
        // 3.2.8 (Auto): the members are the config — no pre-test, the
        // autoselect group measures them itself and keeps switching.
        // 1.0.20 (audit): one member is enough — buildAutoSelect
        // already emits a direct config for a single survivor, so a
        // 1-member Auto group connects as Auto, not as a manual pick.
        if (autoMode) {
            if (links.isEmpty()) {
                lastDetail = getString(R.string.auto_no_members)
                broadcastStatus()
                stopTunnel()
                return
            }
            currentLinks = links
            broadcastLog(getString(R.string.log_connecting_selected))
            connectWinner(links, gen)
            return
        }
        val repo = ProfileRepository(applicationContext)
        var chosen: List<String> = when {
            links.isNotEmpty() -> links
            candidates.isNotEmpty() -> {
                // Fastest-connect: try candidates in order until one
                // passes a real tunnel test, with live progress on
                // Home (3.2.0: "تست سرور 1 از 5…").
                var winner: List<String>? = null
                for ((index, candidate) in candidates.withIndex()) {
                    if (!sessionLive(gen)) return
                    lastDetail = getString(
                        R.string.fastest_testing, index + 1, candidates.size,
                    )
                    broadcastStatus()
                    broadcastLog(lastDetail)
                    if (realTest(listOf(candidate), testUrl, gen)) {
                        winner = listOf(candidate)
                        break
                    }
                }
                // One retry of the best candidate: a single transient
                // failure (flaky test URL) must not kill the connect.
                if (winner == null && candidates.isNotEmpty()) {
                    lastDetail = getString(R.string.fastest_retry)
                    broadcastStatus()
                    broadcastLog(lastDetail)
                    if (realTest(listOf(candidates[0]), testUrl, gen)) {
                        winner = listOf(candidates[0])
                    }
                }
                // 1.0.18: the 10 candidates all failed the same way —
                // fall through to every other profile instead of
                // giving up (same exhaustion the 2026-12-05 log showed).
                if (winner == null) {
                    winner = tryFallback(candidates.toSet(), testUrl, gen)
                    if (!sessionLive(gen)) return
                }
                winner ?: run {
                    lastDetail = getString(R.string.conn_no_server_responded)
                    broadcastStatus()
                    stopTunnel()
                    return
                }
            }
            else -> {
                // 3.2.10 (Aether): an Aether profile has no ping and
                // no server to test — it never wins the fallback pick.
                val profiles = repo.loadProfiles().filter { !it.isAether }
                val ranked = profiles.sortedBy { it.lastPingMs.takeIf { p -> p > 0 } ?: Long.MAX_VALUE }
                ranked.firstOrNull()?.link?.let { listOf(it) } ?: emptyList()
            }
        }
        if (chosen.isEmpty()) {
            lastDetail = getString(R.string.conn_no_server)
            broadcastStatus()
            stopTunnel()
            return
        }
        currentLinks = chosen
        broadcastLog(getString(R.string.log_connecting_selected))
        if (aetherMode) {
            // 3.2.10 (Aether): no pre-test — PattNG doesn't pre-test
            // Aether either; the core measures its own endpoints and
            // the connect fails at awaitListening when it never comes up.
            connectWinner(chosen, gen)
            return
        }
        // 3.2.13 (PattNG chain + Aether): a chain with an Aether hop
        // cannot pre-test — its config needs the core, which only
        // starts beside DMcore in connectWinner — so it skips the real
        // test, as a standalone Aether profile does. (Two Aether hops
        // are refused there, with their own message.)
        val chainHasAether = chosen.size > 1 && runCatching {
            val profiles = repo.loadProfiles()
            chosen.any { link -> profiles.firstOrNull { it.link == link }?.isAether == true }
        }.getOrDefault(false)
        // 1.0.20 (audit): the no-links default pick (fastest-pinged
        // profile from the repo) used to go straight to connectWinner
        // with no realTest — a dead tunnel showed Connected, then
        // died ~30 s later. Test it like any other pick; on failure
        // it is a fastest-style pick, so the fallback may run.
        if (links.isEmpty() && candidates.isEmpty() && chosen.size == 1 && !chainHasAether) {
            if (!realTest(chosen, testUrl, gen)) {
                var winner: List<String>? = null
                lastDetail = getString(R.string.fastest_retry)
                broadcastStatus()
                broadcastLog(lastDetail)
                if (sessionLive(gen) && realTest(chosen, testUrl, gen)) {
                    winner = chosen
                }
                if (winner == null) {
                    winner = tryFallback(chosen.toSet(), testUrl, gen)
                    if (!sessionLive(gen)) return
                }
                if (winner == null) {
                    lastDetail = getString(R.string.conn_server_no_response)
                    broadcastStatus()
                    stopTunnel()
                    return
                }
                chosen = winner
                currentLinks = winner
            }
        }
        if (links.isNotEmpty() && !chainHasAether && !realTest(chosen, testUrl, gen)) {
            if (links.size > 1) {
                // A chain is the user's explicit route — it never
                // falls back to a single server. Keep the old refusal.
                lastDetail = getString(R.string.conn_server_no_response)
                broadcastStatus()
                stopTunnel()
                return
            }
            // 1.0.20 (audit #19): a MANUAL single pick is the user's
            // explicit server — one retry, then fail with
            // conn_server_no_response. It must never fall back to
            // the 10 fastest other profiles (that is fastest mode's
            // behaviour, not a manual pick's). The same holds on a
            // kill-switch reconnect, which re-enters this branch
            // with manualMode still set.
            var winner: List<String>? = null
            lastDetail = getString(R.string.fastest_retry)
            broadcastStatus()
            broadcastLog(lastDetail)
            if (sessionLive(gen) && realTest(chosen, testUrl, gen)) {
                winner = chosen
            }
            if (winner == null && !manualMode) {
                winner = tryFallback(chosen.toSet(), testUrl, gen)
                if (!sessionLive(gen)) return
            }
            if (winner == null) {
                lastDetail = getString(R.string.conn_server_no_response)
                broadcastStatus()
                stopTunnel()
                return
            }
            chosen = winner
            currentLinks = winner
        }
        if (!sessionLive(gen)) return
        connectWinner(chosen, gen)
    }

    /**
     * Fallback after the chosen server fails its tunnel test: try
     * the 10 fastest-pinged other profiles, ping-ranked with
     * never-tested last — realTest still vets each one before it
     * wins. Returns the winner link, or null when nothing won or
     * the session died (the caller re-checks sessionLive before
     * showing an error). (Trying every profile was built as 1.0.18
     * and rejected by Amir on 2026-12-05 — do not re-add it.)
     */
    private fun tryFallback(exclude: Set<String>, testUrl: String, gen: Int): List<String>? {
        // 1.0.16 (audit W10): untested profiles are included, sorted
        // last — realTest still vets each one before it wins.
        val fallback = ProfileRepository(applicationContext).loadProfiles()
            .filter { !it.isAether && it.link !in exclude }
            .sortedBy { if (it.lastPingMs > 0) it.lastPingMs else Long.MAX_VALUE }
            .take(10)
            .map { it.link }
        for ((index, candidate) in fallback.withIndex()) {
            if (!sessionLive(gen)) return null
            lastDetail = getString(R.string.fastest_testing, index + 1, fallback.size)
            broadcastStatus()
            broadcastLog(lastDetail)
            if (realTest(listOf(candidate), testUrl, gen)) {
                return listOf(candidate)
            }
        }
        return null
    }

    /** Start DMcore with [links] on the resolved test port and fetch the test URL through it. */
    private fun realTest(links: List<String>, testUrl: String, gen: Int): Boolean {
        val geoReady = GeoDownloader(applicationContext).isReady()
        // The fastest-connect probe talks SOCKS to the core, so the
        // local proxy is forced on here whatever the setting says.
        // The test inbound is private to this probe: loopback only and
        // no auth. With a SOCKS user set, the inbound would demand
        // username/password, which java.net's SOCKS client never sends,
        // so every real test (and with it every connect) would fail.
        val settings = loadDMcoreSettings().copy(
            tunMode = false, localProxyEnabled = true,
            socksUser = "", socksPass = "", socksShareLan = false, httpProxyEnabled = false,
        )
        val cfg = DMcoreConfig.buildLinks(links, activeTestPort, geoReady, settings) ?: return false
        // Audit-1029 (M24): the same geo fallback as connectWinner —
        // a bad geo rule in the test config must not fail a working
        // server; retry once without geo before giving up.
        val started = if (DMcoreController.start(cfg)) true
        else if (!geoReady) false
        else {
            AppLog.e("LiteVpnService", "real test core start failed with geo: ${DMcoreController.lastError} — retrying without geo")
            val noGeoCfg = DMcoreConfig.buildLinks(links, activeTestPort, false, settings) ?: return false
            DMcoreController.start(noGeoCfg)
        }
        if (!started) return false
        try {
            // 1.0.16 (audit M10): if the test SOCKS port never opens,
            // fail fast instead of burning the 3 s fetch timeout on a
            // core that is not listening.
            var portOpen = false
            val t0 = System.currentTimeMillis()
            while (System.currentTimeMillis() - t0 < 2000) {
                try {
                    Socket().use { it.connect(InetSocketAddress("127.0.0.1", activeTestPort), 300) }
                    portOpen = true
                    break
                } catch (_: Exception) {
                    Thread.sleep(200)
                }
            }
            if (!portOpen) return false
            val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", activeTestPort))
            val conn = URL(testUrl).openConnection(proxy) as HttpURLConnection
            conn.connectTimeout = 3000
            conn.readTimeout = 3000
            conn.instanceFollowRedirects = false
            val code = conn.responseCode
            conn.disconnect()
            // 1.0.16 (audit W14): redirects are not followed, so a
            // test URL that 301/302s (e.g. google.com → www) failed
            // the test for a working tunnel. Any 2xx/3xx proves
            // traffic flows.
            return code in 200..399
        } catch (_: Exception) {
            return false
        } finally {
            // 1.0.4 (B-3): stop the test core ONLY when this session is
            // still the current one — an old worker's finally used to
            // stop the NEW session's core mid-connect.
            if (sessionGen.get() == gen) DMcoreController.stop()
        }
    }

    /** Settings snapshot for one config build (defaults on any failure). */
    private fun loadDMcoreSettings(): DMcoreConfig.DMcoreSettings {
        return try {
            val s = kotlinx.coroutines.runBlocking {
                SettingsStore(applicationContext).dmcoreSettingsNow(RoutingStore(applicationContext))
            }
            // 3.2.0: the core error log lives in the app files dir.
            s.copy(
                errorLogPath = java.io.File(
                    applicationContext.filesDir, "dmcore-error.log"
                ).absolutePath
            )
        } catch (_: Exception) {
            DMcoreConfig.DMcoreSettings()
        }
    }

    /** The Aether config + routed core for [links]' single Aether profile, or null when it cannot be built. */
    private fun buildAetherConfig(
        links: List<String>,
        settings: DMcoreConfig.DMcoreSettings,
        geoReady: Boolean,
    ): Pair<String, AetherCore>? {
        val repo = ProfileRepository(applicationContext)
        val profiles = repo.loadProfiles()
        val profile = profiles.firstOrNull { it.link == links.firstOrNull() && it.isAether } ?: return null
        if (!AetherEngine.isSupported(this)) return null
        val aetherSettings = AetherSettings.fromJson(profile.aetherJson)
        // Exit-node outbound (PattNG): the named profile's outbound,
        // as a chain builds it, tagged "exit-node"; its link's digest
        // fills the node content of the core's exit key.
        var exitOutbound: kotlinx.serialization.json.JsonObject? = null
        var exitNodeContent: String? = null
        val exitName = aetherSettings.exitNode?.trim()?.takeIf { it.isNotEmpty() }
        if (exitName != null) {
            // Audit-1029 (M19): the renewal's strict behaviour —
            // a name matching two profiles is ambiguous, and picking
            // the first silently dials out through the wrong server.
            // Abort with a named warning instead (the renewal's
            // singleOrNull + warn, at connect time).
            val matches = profiles.filter { it.name == exitName && !it.isAether }
            val exitProfile = when {
                matches.isEmpty() -> return null
                matches.size > 1 -> {
                    aetherExitDetail = "گره خروجی «$exitName» دو بار در لیست سرورها هست؛ یکی را حذف یا تغییر نام دهید"
                    broadcastLog("aether exit node '$exitName' matches ${matches.size} profiles — refusing")
                    return null
                }
                else -> matches.single()
            }
            val parsed = DMcoreConfig.parse(exitProfile.link) ?: return null
            exitOutbound = DMcoreConfig.outbound(parsed, AetherArgs.TAG_EXIT_NODE, null, settings) ?: return null
            exitNodeContent = AetherExit.digest(exitProfile.link)
        }
        return DMcoreConfig.buildAether(
            aetherSettings,
            // 3.2.11 (PattNG): the listen port is a setting, not a constant.
            aetherPort = try {
                kotlinx.coroutines.runBlocking { SettingsStore(applicationContext).aetherListenPortNow() }
            } catch (_: Exception) {
                AetherArgs.SOCKS_PORT
            },
            socksPort = activeSocksPort,
            geoAvailable = geoReady,
            dmcoreSettings = settings,
            exitOutbound = exitOutbound,
            exitNodeContent = exitNodeContent,
        )
    }

    /**
     * What a chain's Aether hop resolved to (3.2.13, PattNG's
     * AetherDependency): [None] when the links hold no Aether profile
     * at all (an ordinary chain — buildLinks handles it),
     * [TwoAetherHops] when they hold more than one (one core runs, so
     * the connect is refused with its own message), [Ok] with the
     * chain config plus the one core beside it.
     */
    private sealed interface ChainAetherResult {
        data object None : ChainAetherResult
        data class Ok(val config: String, val core: AetherCore) : ChainAetherResult
        data object TwoAetherHops : ChainAetherResult
    }

    /**
     * The chain config + routed core for [links] when they hold an
     * Aether hop, or [ChainAetherResult.None] when they hold none (or
     * the chain cannot be built — the caller falls back to buildLinks,
     * which fails the same way). The exit-node outbound is resolved
     * only when the Aether hop IS the entry hop: then the core's own
     * exit is the named profile, as in a standalone Aether connect;
     * with an entry side the exit is the digest of that side instead
     * (DMcoreConfig.buildChainWithAether).
     */
    private fun buildChainAetherConfig(
        links: List<String>,
        settings: DMcoreConfig.DMcoreSettings,
        geoReady: Boolean,
    ): ChainAetherResult {
        if (links.size < 2) return ChainAetherResult.None
        val repo = ProfileRepository(applicationContext)
        val profiles = repo.loadProfiles()
        val members = links.mapNotNull { link -> profiles.firstOrNull { it.link == link } }
        if (members.size != links.size) return ChainAetherResult.None
        val aetherCount = members.count { it.isAether }
        if (aetherCount == 0) return ChainAetherResult.None
        if (aetherCount > 1) return ChainAetherResult.TwoAetherHops
        if (!AetherEngine.isSupported(this)) return ChainAetherResult.None
        val aetherProfile = members.first { it.isAether }
        val aetherSettings = AetherSettings.fromJson(aetherProfile.aetherJson)
        var exitOutbound: kotlinx.serialization.json.JsonObject? = null
        var exitNodeContent: String? = null
        if (members.indexOf(aetherProfile) == 0) {
            val exitName = aetherSettings.exitNode?.trim()?.takeIf { it.isNotEmpty() }
            if (exitName != null) {
                // Audit-1029 (M19): strict, as in buildAetherConfig.
                val matches = profiles.filter { it.name == exitName && !it.isAether }
                val exitProfile = when {
                    matches.isEmpty() -> return ChainAetherResult.None
                    matches.size > 1 -> {
                        aetherExitDetail = "گره خروجی «$exitName» دو بار در لیست سرورها هست؛ یکی را حذف یا تغییر نام دهید"
                        broadcastLog("aether exit node '$exitName' matches ${matches.size} profiles — refusing")
                        return ChainAetherResult.None
                    }
                    else -> matches.single()
                }
                val parsed = DMcoreConfig.parse(exitProfile.link) ?: return ChainAetherResult.None
                exitOutbound = DMcoreConfig.outbound(parsed, AetherArgs.TAG_EXIT_NODE, null, settings)
                    ?: return ChainAetherResult.None
                exitNodeContent = AetherExit.digest(exitProfile.link)
            }
        }
        val aetherPort = try {
            kotlinx.coroutines.runBlocking { SettingsStore(applicationContext).aetherListenPortNow() }
        } catch (_: Exception) {
            AetherArgs.SOCKS_PORT
        }
        val built = DMcoreConfig.buildChainWithAether(
            members,
            aetherPort = aetherPort,
            socksPort = activeSocksPort,
            geoAvailable = geoReady,
            dmcoreSettings = settings,
            exitOutbound = exitOutbound,
            exitNodeContent = exitNodeContent,
        ) ?: return ChainAetherResult.None
        return ChainAetherResult.Ok(built.first, built.second)
    }

    /**
     * Starts the Aether core process after DMcore is up and waits for its
     * listener to answer a SOCKS greeting; false when it never comes up.
     * Runs on the connect worker thread.
     * 1.0.1.2 (#64): PattNG loops awaitListening(30 s) while the core
     * runs — a scan can take minutes, and the old single wait SIGTERMed
     * a still-scanning core at 30 s. Keep waiting in 30 s slices while
     * the core is alive; only fail when it has EXITED (or this connect
     * was superseded — then leave the new session's core alone).
     */
    private fun startAether(core: AetherCore, gen: Int): Boolean {
        // 3.2.11: the Psiphon client is packaged again — this refusal
        // only fires when the binary is missing on the device's ABI.
        if (AetherArgs.psiphonModeOf(core.arguments) != AetherPsiphon.OFF && !AetherEngine.isPsiphonSupported(this)) {
            lastDetail = getString(R.string.conn_aether_no_psiphon)
            return false
        }
        // Tor without the transport binary still runs — direct Tor,
        // just no bridges where Tor is blocked; the core says so itself.
        // Audit-1029 (M18): start() now reports its refusal — a key
        // renewal owns the core, so say so instead of waiting 5
        // minutes on a core that never started.
        if (!AetherEngine.start(this, core) { onAetherExit() }) {
            lastDetail = if (AetherEngine.isRenewing) getString(R.string.aether_keys_renewing)
            else getString(R.string.conn_aether_failed)
            return false
        }
        // 1.0.4 (A-1): the old loop waited FOREVER in 30 s slices while
        // the core stayed alive — a scanning core that never listened
        // left the UI stuck on Connecting with no way out. Five minutes
        // is generous (a scan can take minutes) but the connect must
        // eventually fail instead of hanging.
        val aetherDeadlineMs = System.currentTimeMillis() + 300_000L
        while (true) {
            if (System.currentTimeMillis() > aetherDeadlineMs) break
            if (AetherEngine.awaitListening(30_000)) return true
            if (!sessionLive(gen)) return false
            if (Thread.currentThread().isInterrupted) break
            if (!AetherEngine.isRunning) break
            // Still scanning — wait another 30 s slice.
        }
        val reason = AetherEngine.stoppedMessage()
        lastDetail = if (reason != null) getString(R.string.conn_aether_stopped, reason)
        else getString(R.string.conn_aether_failed)
        AetherEngine.stop()
        return false
    }

    /** The Aether core ended on its own while connected — the tunnel is dead. */
    private fun onAetherExit() {
        // 3.2.23: the core reports its exit on its own watch thread;
        // run the teardown on the main thread, so stopTunnel's caller
        // guard (main / current worker / current poller) lets it
        // through. A newer session that already started its own core
        // must not be stopped by this old core's exit.
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            if (!connected || intentionalStop) return@post
            if (AetherEngine.isRunning) return@post
            val reason = AetherEngine.stoppedMessage()
            val detail = if (reason != null) getString(R.string.conn_aether_stopped, reason)
            else getString(R.string.conn_core_failed, "")
            // 1.0.1.18 (H6): the core dying must go through
            // onTunnelDropped, not stopTunnel — with kill switch on,
            // that keeps the tun up (traffic stays blocked) and
            // reconnects once; stopTunnel closed the tun and leaked
            // traffic direct. Restore the specific reason afterwards:
            // onTunnelDropped overwrites lastDetail with the generic
            // reconnecting text.
            onTunnelDropped()
            lastDetail = detail
            broadcastStatus()
        }
    }

    private fun connectWinner(links: List<String>, gen: Int) {
        if (!sessionLive(gen)) return
        val geoReady = GeoDownloader(applicationContext).isReady()
        val baseSettings = loadDMcoreSettings()
        // 3.2.9 (PattNG, the rest): tun mode + local-proxy switch.
        // HEV on = Lite's current path (core behind SOCKS, HEV bridges
        // the tun fd). HEV off = DMcore's own tun inbound reads the VPN
        // fd straight from the core. The local proxy is forced on in
        // VPN+HEV mode (HEV forwards into it), in proxy-only mode (it
        // IS the service) and when LAN sharing is on — PattNG's
        // effectiveLocalProxy rule.
        val (useHev0, localProxyOn) = try {
            kotlinx.coroutines.runBlocking {
                val s = SettingsStore(applicationContext)
                s.useHevNow() to s.localProxyNow()
            }
        } catch (_: Exception) {
            true to true
        }
        val useHev = useHev0
        val tunMode = !proxyOnlyMode && !rootMode && !useHev
        val effectiveLocalProxy = localProxyOn ||
            (useHev && !proxyOnlyMode) || proxyOnlyMode || baseSettings.socksShareLan || rootMode
        val settings = baseSettings.copy(tunMode = tunMode, localProxyEnabled = effectiveLocalProxy)
        // 3.2.10 (Aether): the config is buildAether and the core
        // process runs beside DMcore — it starts after DMcore below.
        val aetherResult = if (aetherMode) buildAetherConfig(links, settings, geoReady) else null
        // 3.2.13 (PattNG chain + Aether): a chain with exactly one
        // Aether hop runs on one core beside DMcore, like a standalone
        // Aether profile; two Aether hops need two cores and one runs.
        val chainAether = if (!aetherMode && !autoMode) buildChainAetherConfig(links, settings, geoReady) else ChainAetherResult.None
        if (chainAether is ChainAetherResult.TwoAetherHops) {
            lastDetail = getString(R.string.chain_two_aether)
            broadcastStatus(); stopTunnel(); return
        }
        if (chainAether is ChainAetherResult.Ok && rootMode) {
            lastDetail = getString(R.string.aether_root_unsupported)
            broadcastStatus(); stopTunnel(); return
        }
        // 3.2.8 (Auto, rust variant): the tuning + remembered pick
        // feed BOTH the config (buildAutoSelect) and the app-side
        // policy loop (AutoSelect.prepare) — computed once, here.
        var autoTuning: AutoSelectTuning? = null
        var autoInitialTag: String? = null
        if (autoMode) {
            autoTuning = try {
                kotlinx.coroutines.runBlocking {
                    SettingsStore(applicationContext).autoTuningNow()
                }
            } catch (_: Exception) {
                AutoSelectTuning()
            }
            // 1.0.23 (speed-drop switch): capture the tuning for the
            // stats-tick monitor (it must not read DataStore per tick).
            speedDropEnabled = autoTuning?.speedDropEnabled ?: true
            speedDropThresholdBps = (autoTuning?.speedDropThresholdKbps ?: 100).toLong() * 1024L
            speedDropWindowMs = (autoTuning?.speedDropWindowSec ?: 10).toLong() * 1000L
            autoInitialTag = autoId?.let { id ->
                try {
                    val picked = kotlinx.coroutines.runBlocking {
                        SettingsStore(applicationContext).autoLastPickNow(id)
                    }
                    val profiles = ProfileRepository(applicationContext).loadProfiles()
                    val idx = links.indexOfFirst { link ->
                        profiles.firstOrNull { it.link == link }?.id == picked
                    }
                    if (idx >= 0) "proxy@$idx" else null
                } catch (_: Exception) {
                    null
                }
            }
        }
        val cfg = when {
            aetherMode -> aetherResult?.first
            chainAether is ChainAetherResult.Ok -> chainAether.config
            autoMode -> {
                DMcoreConfig.buildAutoSelect(
                    links, autoTuning ?: AutoSelectTuning(), autoInitialTag,
                    activeSocksPort, geoReady, settings,
                )
            }
            else -> DMcoreConfig.buildLinks(links, activeSocksPort, geoReady, settings)
        } ?: run {
            // Audit-1029 (M19): the specific reason wins over the
            // generic "config failed" when the build named one.
            lastDetail = aetherExitDetail ?: getString(R.string.conn_config_failed)
            broadcastStatus(); stopTunnel(); return
        }
        val aetherCore = aetherResult?.second
            ?: (chainAether as? ChainAetherResult.Ok)?.core
        // Audit-1029 (M24): one bad rule (an unknown geosite code,
        // a stale ext: file) must not kill the whole connect when
        // the config without geo still works — retry once with
        // geo dropped, exactly as the !geoAvailable paths already
        // build it, and surface the core's own error so the Logs
        // screen says WHICH entry failed.
        fun startCoreWithGeoFallback(
            firstCfg: String,
            tunFd: Int = 0,
            // The interface MTU (the same value setMtu used) —
            // DMcoreController.start's own default is the lib MTU.
            mtu: Int = DMcoreController.supportedMtu(settings.mtu),
        ): Boolean {
            // One overload: start(cfg, tunFd = 0, mtu = MTU) —
            // tunFd 0 means "no fd", so the proxy-only call is the
            // same shape as the tun call.
            if (DMcoreController.start(firstCfg, tunFd, mtu)) return true
            if (!geoReady) return false
            val firstError = DMcoreController.lastError
            AppLog.e("LiteVpnService", "core start failed with geo: $firstError — retrying without geo")
            broadcastLog("core start failed (${firstError ?: "unknown"}) — retrying without geo rules")
            val noGeoCfg = when {
                aetherMode -> buildAetherConfig(links, settings, false)?.first
                chainAether is ChainAetherResult.Ok -> buildChainAetherConfig(links, settings, false)
                    .let { it as? ChainAetherResult.Ok }?.config
                autoMode -> DMcoreConfig.buildAutoSelect(
                    links, autoTuning ?: AutoSelectTuning(), autoInitialTag,
                    activeSocksPort, false, settings,
                )
                else -> DMcoreConfig.buildLinks(links, activeSocksPort, false, settings)
            } ?: return false
            val retried = DMcoreController.start(noGeoCfg, tunFd, mtu)
            if (!retried) {
                AppLog.e("LiteVpnService", "core start failed without geo too: ${DMcoreController.lastError}")
            }
            return retried
        }
        // 3.2.8 (Auto): the session maps member tags to profile ids —
        // the UI reads it to show the live exit, and the service polls
        // it for switch events. Prepared BEFORE the core starts, so
        // activate() below attaches to the running group.
        if (autoMode) {
            try {
                val profiles = ProfileRepository(applicationContext).loadProfiles()
                // buildAutoSelect skips members the core would reject
                // (bad UUID, plaintext VLESS/Trojan, unbuildable...):
                // only the tags really present in the config are
                // members, or the loop selects, pins and shows a
                // server that does not exist in the core.
                val builtTags = runCatching {
                    val outs = JSONObject(cfg).getJSONArray("outbounds")
                    (0 until outs.length()).mapNotNull { outs.optJSONObject(it)?.optString("tag") }.toSet()
                }.getOrDefault(emptySet())
                val memberProfiles = links.mapIndexedNotNull { i, link ->
                    profiles.firstOrNull { it.link == link }?.id?.let { "proxy@$i" to it }
                }.filter { (tag, _) -> builtTags.isEmpty() || tag in builtTags }.toMap()
                // 1.0.12: every member of one subscription shares its
                // name, so "AMYR -> AMYR" in the failover log hides
                // which server actually failed. When a name repeats
                // among the members, append the member's address.
                val nameCounts = memberProfiles.values.mapNotNull { pid ->
                    profiles.firstOrNull { it.id == pid }?.name
                }.groupingBy { it }.eachCount()
                autoMemberNames = memberProfiles.entries.associate { (tag, pid) ->
                    val p = profiles.firstOrNull { it.id == pid }
                    pid to when {
                        p == null -> pid
                        (nameCounts[p.name] ?: 0) > 1 && p.address.isNotBlank() -> "${p.name} • ${p.address}"
                        else -> p.name
                    }
                }
                AutoSelect.prepare(
                    autoId ?: AutoSelectIds.ALL, memberProfiles,
                    autoTuning ?: AutoSelectTuning(), autoInitialTag,
                )
            } catch (_: Exception) {
            }
        }
        val perApp = try {
            RoutingStore(applicationContext).loadPerApp()
        } catch (_: Exception) {
            PerAppConfig()
        }
        val dnsServers = settings.dnsServers.take(2).ifEmpty { listOf("8.8.8.8", "1.1.1.1") }
        val localDns = try {
            kotlinx.coroutines.runBlocking { SettingsStore(applicationContext).localDnsNow() }
        } catch (_: Exception) {
            true
        }
        // Wave B (item 13, DNS guard): when the guard is on, the
        // interface DNS is forced to the configured resolvers even
        // when Local DNS is off — the system DNS is never the
        // fallback while the VPN is on.
        val dnsGuard = try {
            kotlinx.coroutines.runBlocking { SettingsStore(applicationContext).dnsGuardNow() }
        } catch (_: Exception) {
            false
        }
        // Proxy-only mode (3.2.0): no tun at all — DMcore + SOCKS only,
        // like RakhshApp. The tun + hev bridge are skipped entirely.
        // Root mode (3.2.10): no tun either — iptables + a root-run hev
        // steer system traffic into the core's SOCKS inbound instead.
        // 3.2.11 (PattNG PREF_IPV6_ENABLED, default true): with IPv6 on,
        // the tun also takes a ULA IPv6 address (PattNG OPTION_1's
        // fc00::10:10:14:1) + the ::/0 route, and IPv6 DNS servers are
        // added; establish falls back to IPv4-only when the IPv6
        // establish fails (PattNG establishFallingBackToIpv4).
        val ipv6Enabled = try {
            kotlinx.coroutines.runBlocking { SettingsStore(applicationContext).ipv6EnabledNow() }
        } catch (_: Exception) {
            true
        }
        fun establishTun(withIpv6: Boolean): ParcelFileDescriptor? = try {
            Builder().apply {
                setSession(getString(R.string.app_name))
                // One MTU for the interface and the core: the rust lib
                // only runs 1280..9000 (DMcoreController.supportedMtu).
                setMtu(DMcoreController.supportedMtu(settings.mtu))
                addAddress(settings.ifaceAddr, 30)
                addRoute("0.0.0.0", 0)
                if (withIpv6) {
                    addAddress("fc00::10:10:14:1", 126)
                    addRoute("::", 0)
                }
                // Local DNS off: the tun uses the system DNS — unless
                // the DNS guard is on, which forces the configured
                // resolvers as the interface DNS (see above).
                // 1.0.1.18 (M4): the DNS setting is free text — a DoH
                // URL or hostname makes addDnsServer throw and aborts
                // the whole establish. Skip invalid entries instead of
                // failing every connect.
                if (localDns || dnsGuard) {
                    // Review fix (DNS guard): a DoH preset stores a URL,
                    // which addDnsServer rejects — with every entry
                    // rejected the interface had NO DNS and Android fell
                    // back to the underlying network's resolver, the very
                    // leak the guard exists to stop. Map a known DoH
                    // preset to its anycast IP (the query still enters
                    // the tunnel and the core answers it), and when the
                    // guard is on and nothing valid is left, pin 1.1.1.1.
                    val ifaceDns = dnsServers.map { server ->
                        DOH_PRESETS.firstOrNull { it.url.equals(server.trim(), ignoreCase = true) }?.ip ?: server
                    }.filter { withIpv6 || !it.contains(":") }
                    var added = 0
                    ifaceDns.forEach { server ->
                        runCatching { addDnsServer(server); added++ }.onFailure {
                            AppLog.e("LiteVpnService", "ignoring invalid DNS server: $server")
                        }
                    }
                    if (added == 0 && dnsGuard) runCatching { addDnsServer("1.1.1.1") }
                }
                // Per-app proxy (3.1.0, PattNG): bypass mode excludes
                // the listed apps; allow-only mode includes only them.
                // 1.0.1.2 (#64): PattNG's configurePerAppProxy NEVER
                // disallows the app itself in allow-only mode — the
                // app bypasses by simply not being in the allow list.
                // The old code disallowed it FIRST, so every
                // addAllowedApplication threw (allow + disallow lists
                // cannot mix) and the allow list was silently ignored.
                // 1.0.5: "off" disables the feature — only the app
                // itself is disallowed (it must never route through
                // its own tunnel), everything else goes through it.
                when (perApp.mode) {
                    "off" -> {
                        runCatching { addDisallowedApplication(packageName) }
                    }
                    "allow_only" -> {
                        // An empty allow list means "not configured":
                        // with zero addAllowedApplication calls Android
                        // would route NO app through the tunnel, the
                        // opposite of Root mode (issue #83). Only apply
                        // the allow list when it names at least one app;
                        // with an empty list the app itself still bypasses.
                        if (perApp.packages.isNotEmpty()) {
                            perApp.packages.forEach { pkg ->
                                runCatching { addAllowedApplication(pkg) }
                            }
                        } else {
                            runCatching { addDisallowedApplication(packageName) }
                        }
                    }
                    else -> {
                        runCatching { addDisallowedApplication(packageName) }
                        perApp.packages.forEach { pkg ->
                            runCatching { addDisallowedApplication(pkg) }
                        }
                    }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) setMetered(false)
            }.establish()
        } catch (e: Exception) {
            AppLog.e("LiteVpnService", "establish failed", e)
            null
        }
        val descriptor: ParcelFileDescriptor?
        // Whether the tun that was actually established carries IPv6
        // (issue #82): the IPv6 establish can fall back to IPv4-only,
        // so the setting alone does not say what the tun has.
        var tunHasIpv6 = false
        descriptor = if (proxyOnlyMode || rootMode) {
            null
        } else {
            establishTun(ipv6Enabled)?.also { tunHasIpv6 = ipv6Enabled }
                ?: if (ipv6Enabled) establishTun(false) else null
        }
        if (!sessionLive(gen)) {
            // Disconnected while this worker was setting up: never hand
            // a fresh VPN interface to a stopped service.
            try { descriptor?.close() } catch (_: Exception) {}
            return
        }
        if (descriptor == null && !proxyOnlyMode && !rootMode) {
            lastDetail = getString(R.string.conn_vpn_iface_failed)
            broadcastStatus(); stopTunnel(); return
        }
        if (rootMode) {
            // 3.2.10 (PattNG root mode): no tun — the core starts first,
            // then the root rules steer system traffic into its SOCKS
            // inbound (PattNG's CoreRootService order). The SOCKS inbound
            // is forced on above (effectiveLocalProxy), because the
            // root-run hev forwards into it.
            if (!startCoreWithGeoFallback(cfg, 0, DMcoreController.supportedMtu(settings.mtu))) {
                lastDetail = getString(R.string.conn_core_failed, DMcoreController.lastError ?: "")
                broadcastStatus(); stopTunnel(); return
            }
            // hev must dial the SOCKS inbound this core really has: the
            // per-session port (random with dynamic port on) and the
            // same credentials the inbound was built with.
            if (!RootProxyManager.start(this, activeSocksPort, settings.socksUser, settings.socksPass)) {
                lastDetail = getString(R.string.conn_root_failed)
                broadcastStatus(); stopTunnel(); return
            }
        } else if (!proxyOnlyMode) {
            // A kill-switch reconnect keeps the previous tun open until
            // the new one exists (no leak window); establish() has now
            // replaced that interface, so close the old descriptor here
            // or it leaks one fd + a dead interface per reconnect.
            val previousTun = tun
            tun = descriptor
            if (previousTun != null && previousTun !== descriptor) {
                try { previousTun.close() } catch (_: Exception) {}
            }
            // DMcore-tun mode (3.2.9): hand the VPN fd to the core — the
            // rust fd is Borrowed, so the descriptor stays owned here
            // and closes normally in stopTunnel. HEV mode keeps the
            // bridge. The MTU must match the interface (see setMtu).
            val tunFd = if (tunMode) descriptor!!.fd else 0
            if (!startCoreWithGeoFallback(cfg, tunFd, DMcoreController.supportedMtu(settings.mtu))) {
                lastDetail = getString(R.string.conn_core_failed, DMcoreController.lastError ?: "")
                broadcastStatus(); stopTunnel(); return
            }
            // 3.2.10 (Aether): DMcore is up — start the core now, before
            // the tun bridge forwards traffic into the SOCKS inbound.
            if (aetherCore != null && !startAether(aetherCore, gen)) {
                broadcastStatus(); stopTunnel(); return
            }
            if (!tunMode) {
                // 3.2.0: hev log level + rw timeout from settings.
                val (hevLog, hevTimeout) = try {
                    kotlinx.coroutines.runBlocking {
                        val s = SettingsStore(applicationContext)
                        s.hevLogLevelNow() to s.hevRwTimeoutNow()
                    }
                } catch (_: Exception) {
                    "warning" to "0"
                }
                // descriptor is non-null here: the null check above returns
                // when !proxyOnlyMode; in proxy-only mode the fd is unused.
                if (!HevTunCore.start(
                        // The interface MTU (setMtu above), not the raw
                        // setting: supportedMtu() replaces a value the
                        // rust lib cannot run (below 1280, or any value
                        // when the lib lacks TunMtu) with 1500, and hev
                        // must read packets of the size the interface
                        // really carries.
                        this, descriptor!!, activeSocksPort, DMcoreController.supportedMtu(settings.mtu),
                        settings.ifaceAddr,
                        if (tunHasIpv6) "fc00::10:10:14:1" else null,
                        pipeline = true,
                        logLevel = hevLog, rwTimeout = hevTimeout,
                        socksUser = settings.socksUser,
                        socksPass = settings.socksPass,
                    )
                ) {
                    lastDetail = getString(R.string.conn_tunnel_bridge_failed)
                    broadcastStatus(); stopTunnel(); return
                }
            }
        } else {
            if (!startCoreWithGeoFallback(cfg)) {
                lastDetail = getString(R.string.conn_core_failed, DMcoreController.lastError ?: "")
                broadcastStatus(); stopTunnel(); return
            }
            // 3.2.10 (Aether): DMcore is up — start the core now.
            if (aetherCore != null && !startAether(aetherCore, gen)) {
                broadcastStatus(); stopTunnel(); return
            }
        }
        connected = true
        if (!sessionLive(gen)) {
            // A stop arrived while the cores were starting: stopTunnel
            // may already have run, so undo what this worker started.
            abandonConnect(descriptor)
            return
        }
        // 1.0.28 (audit-1027 #278): a kill-switch reconnect keeps
        // the original session clock (startTunnel preserved it);
        // only a fresh connect stamps a new one. The same flag
        // guards the recordedUsage reset below.
        val freshSession = connectedAt == 0L
        if (freshSession) connectedAt = System.currentTimeMillis()
        // 3.2.8 (Auto): attach the prepared session to the running
        // group and re-measure every member when the network changes.
        if (autoMode) {
            autoSessionActive = AutoSelect.activate()
            if (autoSessionActive) {
                broadcastLog(
                    getString(
                        R.string.log_auto_started,
                        AutoSelect.session.value?.memberProfiles?.size ?: 0,
                    )
                )
                watchNetworkChanges()
            }
        }
        currentProfileName = displayName?.takeIf { it.isNotBlank() }
            ?: resolveProfileName(links)
        // 1.0.28 (audit-1027 #258): an Auto group's displayed ping
        // is the initial member's tested ping — not the best ping
        // across the group, which may be days old and belong to a
        // member that was never picked.
        profilePingMs = if (autoMode) {
            resolveBalancerPing(links, autoInitialTag)
        } else {
            resolveProfilePing(links)
        }
        // Live per-server usage (3.2.0): resolve the exit profile once.
        // 1.0.20 (audit): prefer the profile id the caller sent over
        // a link-equality lookup — two profiles can share one link.
        usageProfileId = currentProfileId?.takeIf { id ->
            runCatching {
                ProfileRepository(applicationContext).loadProfiles().any { it.id == id }
            }.getOrDefault(false)
        } ?: try {
            val exitLink = links.lastOrNull()
            ProfileRepository(applicationContext).loadProfiles()
                .firstOrNull { it.link == exitLink }?.id
        } catch (_: Exception) {
            null
        }
        if (freshSession) recordedUsage = 0
        pingMs = if (profilePingMs > 0) profilePingMs else -1
        lastDetail = ""
        updateNotification()
        broadcastStatus()
        fetchLocation()
        startPoller()
    }

    /**
     * 3.2.25: one attempt at connect time is not enough on Aether —
     * the core's SOCKS answers a greeting before its exit carries
     * traffic, so the first fetch can fail while the tunnel is still
     * settling (which is why the pill stayed "Unknown location / No
     * IP yet" and no flag showed even though the flag asset exists).
     * Retry with backoff until the location is known or the tunnel
     * ends; Refresh re-runs the same loop, and its first attempt
     * always runs even when a location is already known.
     */
    private fun fetchLocation() {
        // 1.0.7 (B-9): interrupt the previous location thread — a
        // refresh used to spawn a new one every time and let the old
        // ones run ~30 s, racing the shared geo fields.
        locThread?.interrupt()
        val gen = sessionGen.get()
        val thread = Thread({
            val delays = listOf(0L, 5_000L, 15_000L, 30_000L)
            for ((index, delay) in delays.withIndex()) {
                if (index > 0) {
                    if (location.isNotBlank() && ip.isNotBlank()) return@Thread
                    try {
                        Thread.sleep(delay)
                    } catch (_: InterruptedException) {
                        return@Thread
                    }
                }
                if (!running || !connected || gen != sessionGen.get()) return@Thread
                if (tryFetchLocation(gen)) return@Thread
            }
            AppLog.w("LiteVpnService", "location: still unknown after ${delays.size} attempts")
        }, "lite-loc").also { it.start() }
        locThread = thread
    }

    /** One location attempt through the tunnel's SOCKS proxy; true when a provider answered with an exit IP and a country code. */
    private fun tryFetchLocation(gen: Int): Boolean {
        val configured = try {
            kotlinx.coroutines.runBlocking {
                SettingsStore(applicationContext).ipApiUrlNow()
            }
        } catch (_: Exception) {
            ""
        }.trim()
        val providers = (listOfNotNull(configured.takeIf { it.isNotBlank() }) + LOCATION_PROVIDERS).distinct()
        for (url in providers) {
            val geo = try {
                fetchGeo(url)
            } catch (_: Exception) {
                null
            } ?: continue
            // 1.0.7 (B-9): a stale location thread (interrupted
            // mid-fetch, or overtaken by a new session) must not
            // write another session's fields — check the generation
            // at write time, not just at loop time.
            if (gen != sessionGen.get() || !running || !connected) return false
            ip = geo.ip
            isp = geo.isp
            countryCode = geo.countryCode
            location = listOf(geo.city, geo.country).filter { it.isNotBlank() }
                .joinToString(if (LiteFormat.persianDigits) "، " else ", ")
            broadcastStatus()
            // Wave B item 6: the exit country of THIS session belongs
            // to the exit profile — record it, so Auto's country
            // exclusion has data even without a RealPing sweep.
            persistExitCountry(geo.countryCode)
            return true
        }
        return false
    }

    /**
     * Wave B item 6 — record the live exit country on the profile
     * the traffic actually exits through: the single manual profile,
     * the Auto group's currently selected member, or a chain's exit
     * (last link). A 2-letter code only, and only when it differs —
     * the write is a no-op for a profile that already knows it.
     * Runs on the location thread; the repo write is atomic.
     */
    private fun persistExitCountry(code: String) {
        if (code.length != 2) return
        val profileId = when {
            manualMode && currentLinks.size == 1 -> currentProfileId
            autoMode -> AutoSelect.session.value?.selectedProfileId
            currentChainId != null && currentLinks.isNotEmpty() -> runCatching {
                ProfileRepository(applicationContext).loadProfiles()
                    .firstOrNull { it.link == currentLinks.last() }?.id
            }.getOrNull()
            else -> null
        } ?: return
        runCatching {
            ProfileRepository(applicationContext).updateProfiles { list ->
                list.map {
                    if (it.id == profileId && it.countryCode != code) it.copy(countryCode = code) else it
                }
            }
        }
    }

    /** The exit's IP, country, city and ISP as one provider reported them. */
    private data class ExitGeo(
        val ip: String,
        val country: String,
        val countryCode: String,
        val city: String,
        val isp: String,
    )

    private fun fetchGeo(url: String): ExitGeo? {
        val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", activeSocksPort))
        val conn = URL(url).openConnection(proxy) as HttpURLConnection
        conn.setRequestProperty("User-Agent", "Damavand")
        conn.connectTimeout = 8000
        conn.readTimeout = 8000
        try {
            // 1.0.7 (C-20/B-9): the geo answer is a few KB — cap the
            // read at 1 MB, and always disconnect, even when the read
            // throws (the old code leaked the connection then).
            val body = conn.inputStream.use { HttpFetch.readTextCapped(it, 1024 * 1024) }
                ?: return null
            return if (url == TRACE_URL) parseTraceGeo(body)?.let { mergeIsp(it) } else parseJsonGeo(url, body)
        } finally {
            conn.disconnect()
        }
    }

    /** Cloudflare's trace format (Oblivion GeoService.parseTrace): ip=, loc= (country code), colo=. */
    private fun parseTraceGeo(body: String): ExitGeo? {
        val fields = mutableMapOf<String, String>()
        for (line in body.split('\n')) {
            val sep = line.indexOf('=')
            if (sep <= 0) continue
            fields[line.substring(0, sep).trim()] = line.substring(sep + 1).trim()
        }
        val ip = fields["ip"].orEmpty()
        val code = fields["loc"].orEmpty().uppercase()
        if (ip.isBlank() || code.length != 2) return null
        return ExitGeo(ip = ip, country = code, countryCode = code, city = fields["colo"].orEmpty(), isp = "")
    }

    /** A trace answer carries no ISP (Oblivion GeoService._lookupIsp): take the first ISP provider that has one. */
    private fun mergeIsp(trace: ExitGeo): ExitGeo {
        var isp = ""
        var city = ""
        var country = ""
        for (url in ISP_PROVIDERS) {
            val geo = try {
                fetchGeo(url)
            } catch (_: Exception) {
                null
            } ?: continue
            if (isp.isBlank()) isp = geo.isp
            if (city.isBlank()) city = geo.city
            if (country.isBlank()) country = geo.country
            if (isp.isNotBlank() && city.isNotBlank() && country.isNotBlank()) break
        }
        // 1.0.1.2 (#78): the trace's colo= (e.g. FRA) is a
        // data-centre code, not a city — take the real city (and
        // country name) from the ISP provider instead of presenting
        // colo as the city. With no real city known, the city stays
        // empty and the pill shows just the country.
        return trace.copy(
            isp = isp.ifBlank { trace.isp },
            city = city,
            country = country.ifBlank { trace.country },
        )
    }

    private fun parseJsonGeo(url: String, body: String): ExitGeo? {
        val j = JSONObject(body)
        val geo = when {
            url.contains("ip-api.com") -> {
                if (j.optString("status") == "fail") return null
                ExitGeo(
                    ip = j.optString("query"),
                    country = j.optString("country"),
                    countryCode = j.optString("countryCode").uppercase(),
                    city = j.optString("city"),
                    isp = j.optString("isp"),
                )
            }
            url.contains("ipwho.is") -> {
                if (j.optBoolean("success", true) == false) return null
                ExitGeo(
                    ip = j.optString("ip"),
                    country = j.optString("country"),
                    countryCode = j.optString("country_code").uppercase(),
                    city = j.optString("city"),
                    isp = j.optJSONObject("connection")?.optString("isp")
                        .orEmpty().ifBlank { j.optJSONObject("connection")?.optString("org").orEmpty() },
                )
            }
            url.contains("ipapi.co") -> ExitGeo(
                ip = j.optString("ip"),
                country = j.optString("country_name").ifBlank { j.optString("country") },
                countryCode = j.optString("country_code").uppercase(),
                city = j.optString("city"),
                isp = j.optString("org"),
            )
            else -> ExitGeo(
                // ipinfo.io and any custom URL (ipinfo shape):
                // "country" already is the 2-letter code.
                ip = j.optString("ip"),
                country = j.optString("country"),
                countryCode = j.optString("country").uppercase(),
                city = j.optString("city"),
                isp = j.optString("org").ifBlank {
                    j.optJSONObject("connection")?.optString("org") ?: ""
                },
            )
        }
        // An answer without an exit IP or a 2-letter code is not
        // usable for the pill or the flag — try the next provider.
        if (geo.ip.isBlank() || geo.countryCode.length != 2) return null
        return geo
    }

    /**
     * Listener-driven speed loop with the screen-off freeze: while the
     * screen is on, tick every 1 s and repaint the notification; while the
     * screen is off, tick every 10 s for tunnel health-check only and do
     * not repaint the notification (it freezes). On screen-on the UI
     * re-reads the live values on resume.
     *
     * 1.0.1.2 (#93): Battery Saver runs the poller at the screen-off
     * cadence (10 s) even with the screen on, and skips the
     * notification repaint + Auto status poll. The tunnel probe keeps
     * its 10 s cadence so a dead tunnel is still dropped in ~30 s.
     */
    private fun startPoller() {
        // 1.0.1.4: single source of truth — read once per session in
        // startTunnel, before the first notification is built.
        val batterySaver = batterySaverOn
        // 1.0.4 (B-2): the poller belongs to ONE session generation.
        // The old loop ran on `running && connected` alone, so after a
        // kill-switch reconnect the OLD poller kept ticking beside the
        // new one — doubled stats, and its 3x probe failure dropped a
        // healthy new tunnel.
        val gen = sessionGen.get()
        // 1.0.28 (audit-1027 probe one-liner): the health probe runs
        // on its own thread — inline it blocked the sampling thread,
        // diluting the next rate sample and stretching dead-tunnel
        // detection to ~45 s.
        startProbeThread(gen)
        poller = Thread({
            var lastTime = System.currentTimeMillis()
            // 1.0.28 (audit-1027 #279): periodic work is keyed to
            // elapsed time, not tick count — screen-off ticks are
            // 10 s, so a tick count stretched every interval 10x.
            var lastUsageFlushMs = lastTime
            var lastSettingsRefreshMs = lastTime
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            while (running && connected && sessionGen.get() == gen) {
                val screenOn = pm.isInteractive
                try {
                    Thread.sleep(if (screenOn && !batterySaver) 1000 else 10_000)
                } catch (_: InterruptedException) {
                    break
                }
                if (!running || !connected || sessionGen.get() != gen) break
                // 3.1.1: a tick must never kill the poller silently —
                // a dead poller freezes the Stats tab at 0 while the
                // pill still says "connected" (3.1.0 on-device).
                try {
                    // Rust variant: readTrafficDelta() already returns
                    // the bytes moved SINCE THE PREVIOUS CALL (it keeps
                    // its own baseline), unlike the Go core's cumulative
                    // counters — so use it as-is. Differencing it again
                    // turned the speed into the change of speed and
                    // the session total into the sum of speed-ups.
                    val (down, up) = DMcoreController.readTrafficDelta()
                    // Audit-1029 (m39): the core's fd pump died —
                    // the tun fd's read/write loops exited, so no
                    // packet will ever move again. Drop the tunnel
                    // now instead of showing "connected" with zero
                    // traffic. No tun-mode gate: in HEV/proxy-only
                    // mode the core never pumps an fd, so the
                    // counters stay 0 there.
                    if (DMcoreController.tunFdLoopExits() > 0) {
                        AppLog.e("LiteVpnService", "tun fd loop exited — dropping tunnel")
                        broadcastLog("tun fd loop exited — dropping tunnel")
                        onTunnelDropped()
                        break
                    }
                    val now = System.currentTimeMillis()
                    val dt = max(1, now - lastTime) / 1000.0
                    // 1.0.28 (audit-1027 #264): display a short
                    // rolling average (EMA, ~3 ticks) so bursty
                    // traffic does not read 0 KB/s between bursts.
                    // The raw tick rate is kept for the speed-drop
                    // check only.
                    val rawDownSpeed = (down / dt).toLong().coerceAtLeast(0)
                    val rawUpSpeed = (up / dt).toLong().coerceAtLeast(0)
                    downSpeedEma = if (downSpeedEma < 0) rawDownSpeed
                        else (downSpeedEma * 2 + rawDownSpeed) / 3
                    upSpeedEma = if (upSpeedEma < 0) rawUpSpeed
                        else (upSpeedEma * 2 + rawUpSpeed) / 3
                    downSpeed = downSpeedEma
                    upSpeed = upSpeedEma
                    totalDown += max(0, down)
                    totalUp += max(0, up)
                    lastTime = now
                    // 1.0.23 (speed-drop switch): Auto only — the pin
                    // runs before pollAutoSelect in the same tick, so
                    // the switch is picked up immediately.
                    if (autoMode && autoSessionActive) {
                        checkSpeedDrop(rawDownSpeed + rawUpSpeed, down + up)
                    }
                    // 1.0.7 (D-1): refresh the cached notification
                    // theme + battery saver every 30 s, so a theme
                    // toggle still follows live without any tick
                    // blocking on the DataStore. 1.0.28 (#279):
                    // elapsed time, not tick count — the raw-stats
                    // log rides the same 30 s cadence.
                    if (now - lastSettingsRefreshMs >= 30_000L) {
                        refreshSettingsCache()
                        AppLog.e("LiteVpnService", "raw stats: ${DMcoreController.rawStats()}")
                        lastSettingsRefreshMs = now
                    }
                    // 3.2.8 (Auto): poll the group's live status — the
                    // notification follows the live exit member.
                    // Rust variant: this poll IS the Auto policy loop
                    // (probes, failover, switching — DMcore has no
                    // autoselect outbound of its own), so it must run
                    // under Battery Saver too, at the slower 10 s tick.
                    // Skipping it (the Go-era #93 rule) pinned Auto to
                    // its first member for the whole session.
                    if (autoMode && autoSessionActive) {
                        pollAutoSelect()
                    }
                    // Live per-server usage (3.2.0): attribute the session
                    // volume to the exit profile every 10 s, so the Stats
                    // tab shows usage mid-session — not only on disconnect.
                    // 1.0.28 (audit-1027 #279): flush every 10 s of
                    // elapsed time, not every 10th tick.
                    if (now - lastUsageFlushMs >= 10_000L && usageProfileId != null) {
                        val sessionBytes = totalDown + totalUp
                        val delta = sessionBytes - recordedUsage
                        if (delta > 0) {
                            try {
                                RoutingStore(applicationContext)
                                    .recordUsage(usageProfileId!!, delta)
                                recordedUsage = sessionBytes
                            } catch (_: Exception) {
                            }
                        }
                        lastUsageFlushMs = now
                    }
                    // 1.0.28 (audit-1027 probe one-liner): the
                    // health probe now runs on its own thread
                    // (startProbeThread), on a 10 s elapsed-time
                    // cadence, so it never blocks this tick.
                    // Screen off: freeze the notification (health-check only).
                    // Battery Saver (issue #93): same freeze while on.
                    // 1.0.28 (audit-1027 #260): the broadcast feeds
                    // the ViewModel/home — freeze only the
                    // notification, never the broadcast.
                    if (pm.isInteractive && !batterySaver) updateNotification()
                    broadcastStatus()
                } catch (e: Exception) {
                    AppLog.e("LiteVpnService", "poller tick failed", e)
                }
            }
        }, "lite-poll").also { it.start() }
    }

    /**
     * Health probe on its own thread (1.0.28, audit-1027 probe
     * one-liner): a full HTTPS fetch through the tunnel, every 10 s
     * of elapsed time. Inline in the poller it blocked the sampling
     * thread — the next rate sample was diluted by the probe time
     * and dead-tunnel detection stretched to ~45 s.
     */
    private fun startProbeThread(gen: Int) {
        probeThread?.interrupt()
        probeThread = Thread({
            var probeFailStreak = 0
            // 1.0.12: session volume when the current probe-fail streak
            // started — the probe goes through the CURRENT Auto pick, so
            // during a failover storm it can fail while other members
            // still carry traffic.
            var probeFailBytes = -1L
            var nextProbeAt = System.currentTimeMillis() + 10_000L
            while (running && connected && sessionGen.get() == gen) {
                val waitMs = nextProbeAt - System.currentTimeMillis()
                if (waitMs > 0) {
                    try {
                        Thread.sleep(waitMs)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
                if (!running || !connected || sessionGen.get() != gen) break
                nextProbeAt = System.currentTimeMillis() + 10_000L
                try {
                    // Health-check only (3.2.0): the probe is a full
                    // HTTPS fetch through the tunnel, so its ms must
                    // never become the displayed ping — it only fills
                    // in when the profile has no tested ping yet.
                    // DMcore (Auto): probe through the group outbound
                    // itself, so the verdict is about the tunnel as
                    // users see it — the core fails over inside the
                    // probe dial if the selected member is dead.
                    val probe = if (autoMode && autoSessionActive) {
                        DMcoreController.probeOutbound(currentTestUrl, 5_000, "proxy")
                    } else {
                        DMcoreController.measureDelay(currentTestUrl)
                    }
                    if (probe >= 0) {
                        probePingMs = probe
                        if (profilePingMs <= 0) pingMs = probe
                        probeFailStreak = 0
                        probeFailBytes = -1L
                    } else {
                        if (probeFailStreak == 0) probeFailBytes = totalDown + totalUp
                        probeFailStreak++
                        // 1.0.12: how many Auto members are still
                        // alive, so the next log shows whether the
                        // probe is failing on a dead group or on a
                        // storm between live members.
                        val alive = if (autoMode) AutoSelect.session.value?.status?.members?.let { ms ->
                            ms.count { it.health == AutoSelect.Health.Alive } to ms.size
                        } else null
                        AppLog.e(
                            "LiteVpnService",
                            "tunnel probe failed ($probeFailStreak/3" +
                                (alive?.let { ", alive ${it.first}/${it.second}" } ?: "") + ")"
                        )
                        if (probeFailStreak >= 3) {
                            if (totalDown + totalUp > probeFailBytes) {
                                // 1.0.12: traffic flowed during the
                                // streak — the tunnel is alive, the
                                // probe just kept landing on dead
                                // picks. Keep the tunnel instead of
                                // dropping it (the old rule dropped
                                // a working tunnel mid-storm).
                                AppLog.e(
                                    "LiteVpnService",
                                    "probe failing but traffic flowing — keeping tunnel"
                                )
                                probeFailStreak = 0
                                probeFailBytes = -1L
                            } else {
                                // Tunnel up but carrying nothing: drop
                                // it (reconnect with kill-switch,
                                // else stop) instead of showing a fake
                                // "connected" with zero stats.
                                AppLog.e(
                                    "LiteVpnService",
                                    "probe failing 3x — dropping tunnel"
                                )
                                // 1.0.4 (B-2): only the CURRENT session's
                                // probe may drop the tunnel.
                                if (sessionGen.get() == gen) onTunnelDropped()
                                break
                            }
                        }
                    }
                } catch (e: Exception) {
                    AppLog.e("LiteVpnService", "probe failed", e)
                }
            }
        }, "lite-probe").also { it.start() }
    }

    /**
     * 1.0.23 (speed-drop switch): called from the stats tick with the
     * live total throughput (down + up, bytes/s). Tracks how long the
     * rate has stayed under the threshold; once the window expires it
     * pins the best healthy member. Armed only after the session once
     * proved fast (peak >= 2x threshold) — a slow start never flaps,
     * and at most one switch per 60 s cooldown.
     */
    private fun checkSpeedDrop(rateBps: Long, tickBytes: Long) {
        if (!speedDropEnabled) return
        if (rateBps > speedDropPeakBps) speedDropPeakBps = rateBps
        // Audit-1029 (M17): the peak gate assumed a session starts
        // fast and then degrades — a DPI-throttled-from-start
        // session never sees a fast peak, so the switch never armed.
        // The live degraded flag (the selected member's delay past
        // maxPickDelayMs) arms it too: a session that is slow AND
        // on a slow member may switch. The ceiling (candidate under
        // 1000 ms and faster than the current), the idle-window
        // check and the 60 s cooldown below are unchanged. A session
        // with no delay sample yet still cannot arm — degraded
        // needs a sample (see AutoSelect.poll).
        val degraded = AutoSelect.session.value?.status?.degraded == true
        if (speedDropPeakBps < speedDropThresholdBps * 2 && !degraded) return
        val now = System.currentTimeMillis()
        if (rateBps >= speedDropThresholdBps) {
            speedDropBelowSinceMs = 0L
            speedDropWindowBytes = 0L
            speedDropNoCandidateLogged = false
            return
        }
        if (speedDropBelowSinceMs == 0L) {
            speedDropBelowSinceMs = now
            speedDropWindowBytes = tickBytes
            return
        }
        speedDropWindowBytes += tickBytes
        if (now - speedDropBelowSinceMs < speedDropWindowMs) return
        if (now - speedDropLastSwitchMs < 60_000L) return
        speedDropBelowSinceMs = 0L
        // 1.0.28 (audit-1027 #263): nothing moved during the whole
        // window — idle, not slow. Reset the timer, do not switch.
        if (speedDropWindowBytes == 0L) {
            speedDropWindowBytes = 0L
            return
        }
        speedDropWindowBytes = 0L
        trySpeedDropSwitch()
    }

    private fun trySpeedDropSwitch() {
        val session = AutoSelect.session.value ?: return
        val status = session.status ?: return
        val current = status.selected
        // Best healthy member that is not the current exit: Alive
        // first, then Suspect; lowest score wins, then lowest delay.
        // Dead and Unknown members are never picked.
        // 1.0.28 (audit-1027 #259): the candidate must also be under
        // the delay ceiling — a switch from one terrible member to
        // another is not an improvement.
        val best = status.members
            .filter { it.tag != current && it.health != AutoSelect.Health.Dead && it.health != AutoSelect.Health.Unknown && it.delayMs > 0 && it.delayMs <= SPEED_DROP_MAX_DELAY_MS }
            .sortedWith(
                compareBy(
                    { it.health != AutoSelect.Health.Alive },
                    { if (it.score >= 0) it.score else Double.MAX_VALUE },
                    { if (it.delayMs > 0) it.delayMs else Long.MAX_VALUE },
                ),
            )
            .firstOrNull()
        if (best == null) {
            if (!speedDropNoCandidateLogged) {
                speedDropNoCandidateLogged = true
                broadcastLog("I/Auto-select: speed-drop, no healthy member to switch to")
            }
            return
        }
        // 1.0.28 (audit-1027 #259): relatively better, not just
        // under the ceiling — never switch to a slower member than
        // the current one (when the current delay is known).
        val currentDelay = status.member(current)?.delayMs ?: -1
        if (currentDelay > 0 && best.delayMs >= currentDelay) {
            if (!speedDropNoCandidateLogged) {
                speedDropNoCandidateLogged = true
                broadcastLog("I/Auto-select: speed-drop, no faster member under ${SPEED_DROP_MAX_DELAY_MS} ms")
            }
            return
        }
        val from = session.memberProfiles[current]?.let { autoMemberNames[it] } ?: current
        val to = session.memberProfiles[best.tag]?.let { autoMemberNames[it] } ?: best.tag
        if (!AutoSelect.pin(best.tag)) return
        speedDropLastSwitchMs = System.currentTimeMillis()
        AutoSelect.noteSpeedDropSwitch(from, to)
        broadcastLog("I/Auto-select: speed-drop $from -> $to")
    }

    /**
     * Auto polling (3.2.8, Damavand's pollAutoSelect): read the core's
     * status, remember the pick (the "initial" member next connect),
     * and move the notification + displayed ping to the live exit
     * whenever the group switches members. Switch events go to the
     * log, like Damavand's "I/Auto-select: failover A -> B".
     */
    private fun pollAutoSelect() {
        val events = try {
            AutoSelect.poll()
        } catch (_: Exception) {
            return
        }
        val session = AutoSelect.session.value ?: return
        // Audit-1029 (M15, app side): a pinned member that stays
        // Dead pins Auto to a corpse forever (the core-side
        // fall-through is another batch's job). Two consecutive
        // Dead observations release the pin — pin("") returns to
        // automatic selection — and the poller picks a live member.
        val pinned = session.status?.pinned
        if (pinned != null && session.status?.member(pinned)?.health == AutoSelect.Health.Dead) {
            deadPinStreak++
            if (deadPinStreak >= 2) {
                deadPinStreak = 0
                broadcastLog("I/Auto-select: pinned member $pinned is dead — unpinning")
                AutoSelect.pin("")
            }
        } else {
            deadPinStreak = 0
        }
        val selectedId = session.selectedProfileId ?: return
        val name = autoMemberNames[selectedId] ?: return
        val label = getString(R.string.auto_notif_remark, name)
        // 1.0.28 (audit-1027 #258): always show the selected
        // member's live delay — not only when the member name
        // changes, and never a stale group-minimum test value.
        val delay = session.status?.member(session.status?.selected ?: "")?.delayMs
        if (delay != null && delay > 0) {
            profilePingMs = delay
            pingMs = delay
        }
        if (label != currentProfileName) {
            currentProfileName = label
            usageProfileId = selectedId
            // Remember the pick (the "initial" member next connect).
            autoId?.let { id ->
                try {
                    kotlinx.coroutines.runBlocking {
                        SettingsStore(applicationContext).setAutoLastPick(id, selectedId)
                    }
                } catch (_: Exception) {
                }
            }
            updateNotification()
        }
        events.forEach { e ->
            val from = session.memberProfiles[e.from]?.let { autoMemberNames[it] } ?: e.from
            val to = session.memberProfiles[e.to]?.let { autoMemberNames[it] } ?: e.to
            broadcastLog("I/Auto-select: ${e.reason} $from -> $to")
        }
    }

    /** Re-measure every Auto member when the device changes network (Damavand's watchNetworkChanges). */
    private fun watchNetworkChanges() {
        if (networkWatch != null) return
        // Wave B item 5: the type the live config was built for.
        lastNetworkType = NetworkType.current(this)
        val cm = getSystemService(android.net.ConnectivityManager::class.java) ?: return
        val callback = object : android.net.ConnectivityManager.NetworkCallback() {
            private var current: android.net.Network? = null
            private var pending: Thread? = null

            override fun onAvailable(network: android.net.Network) {
                val previous = current
                current = network
                if (previous == null || previous == network) return
                pending?.interrupt()
                pending = Thread({
                    try {
                        Thread.sleep(3000)
                        broadcastLog(getString(R.string.log_auto_network_changed))
                        AutoSelect.networkChanged()
                        // Wave B item 5: a TYPE change (Wi-Fi →
                        // mobile) also rebuilds the config, so
                        // network-scoped routing rules take effect.
                        onNetworkTypeMaybeChanged()
                    } catch (_: Exception) {
                    }
                }, "lite-netwatch").also { it.start() }
            }
        }
        runCatching { cm.registerDefaultNetworkCallback(callback) }
            .onSuccess { networkWatch = callback }
            .onFailure { android.util.Log.w("LiteVpnService", "network watch unavailable", it) }
    }

    /**
     * Wave B item 5 — rebuild the config when the network TYPE
     * changed: the config was built for the old type, so rules
     * scoped to one type are wrong until a fresh config is built.
     * Only when at least one ENABLED rule is actually network-scoped
     * — the common case (no scoped rules) never restarts. The
     * rebuild re-enters startTunnel with fromReconnect=true, the
     * same proven path the kill-switch drop handler uses (cores
     * stopped first, same links/mode flags, usage remainder
     * flushed there); the connect-in-flight guard serialises it
     * with any drop-handler reconnect the poller may fire at the
     * same moment.
     */
    private fun onNetworkTypeMaybeChanged() {
        val gen = sessionGen.get()
        if (!sessionLive(gen) || currentLinks.isEmpty()) return
        val now = NetworkType.current(this)
        val last = lastNetworkType
        lastNetworkType = now
        if (last == null || last == now) return
        val scoped = runCatching {
            RoutingStore(applicationContext).loadRouting().rules
                .any { it.enabled && it.networkType != NetworkType.ANY }
        }.getOrDefault(false)
        if (!scoped) return
        broadcastLog(getString(R.string.log_network_type_changed))
        try { HevTunCore.stop() } catch (_: Exception) {}
        try { DMcoreController.stop() } catch (_: Exception) {}
        try { AetherEngine.stop() } catch (_: Exception) {}
        handoverGate.runClaimed(
            { sessionLive(gen) && currentLinks.isNotEmpty() },
            {
                startTunnel(
                    currentLinks, currentCandidates, currentTestUrl,
                    autoMode, autoId, aetherMode, manualMode,
                    currentProfileId, currentChainId, fromReconnect = true,
                )
            },
        )
    }

    private fun stopAutoSelectSession() {
        networkWatch?.let { cb ->
            runCatching {
                getSystemService(android.net.ConnectivityManager::class.java)
                    ?.unregisterNetworkCallback(cb)
            }
        }
        networkWatch = null
        if (autoSessionActive) AutoSelect.end()
        autoSessionActive = false
        autoMode = false
        autoId = null
        autoMemberNames = emptyMap()
    }

    // ---- tunnel drop / kill switch ----

    /**
     * Audit-1029 (M28): the terminal stop of a dropped tunnel, on
     * the main thread — stopTunnel's caller guard admits only the
     * main thread, the current worker or the current poller, and
     * onTunnelDropped runs on the probe thread, so a direct call
     * was silently refused and the service never stopped. Posted
     * like onAetherExit already does; the dropHandling guard still
     * protects against a stale worker.
     */
    private fun postTerminalStop() {
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            try {
                stopTunnel()
            } finally {
                dropHandling.set(false)
            }
        }
    }

    private fun onTunnelDropped() {
        // 1.0.7 (B-6): at most one drop handler runs at a time — the
        // poller and the core-shutdown callback could fire together
        // and spawn two reconnect threads + a double native stop.
        if (!dropHandling.compareAndSet(false, true)) return
        if (!running || intentionalStop) {
            dropHandling.set(false)
            return
        }
        // 1.0.1.18 (#106): flush the unrecorded usage remainder
        // BEFORE clearing connected — recordUsageRemainder() is gated
        // on it, so the 1.0.1.2 flush in startTunnel could never run
        // on this path and up to 10 s of usage was lost per reconnect.
        recordUsageRemainder()
        connected = false
        lastDetail = getString(R.string.conn_dropped_reconnecting)
        broadcastStatus()
        // 1.0.20: the poller is dead while disconnected, so without
        // this the system notification keeps showing the last
        // "Connected" speeds until the reconnect reposts it.
        try { updateNotification() } catch (_: Exception) {}
        if (killSwitchOn) {
            // Kill switch: keep the tun established so traffic entering it
            // is dropped (hev/DMcore are stopped, nothing reads the tun),
            // and reconnect up to three times with backoff. The tun is
            // only closed on an intentional disconnect (or when the
            // service itself is destroyed).
            try { HevTunCore.stop() } catch (_: Exception) {}
            try { DMcoreController.stop() } catch (_: Exception) {}
            // Audit-1029 (M32): the Aether core was left running —
            // stop it here, mirroring stopTunnel, before the
            // reconnect is scheduled (or the terminal stop below).
            try { AetherEngine.stop() } catch (_: Exception) {}
            val gen = sessionGen.get()
            // 1.0.28 (audit-1027 #257): "reconnect once" was an
            // unbounded loop — no counter, fixed 2 s sleep. Count
            // consecutive reconnects in this user session and stop
            // after 3, with exponential backoff 2 s -> 5 s -> 15 s.
            killSwitchReconnectCount++
            if (killSwitchReconnectCount > 3) {
                lastDetail = getString(R.string.conn_server_no_response)
                broadcastStatus()
                // Audit-1029 (M28): stop on the main thread — a
                // direct stopTunnel() from the probe thread was
                // refused by the caller guard.
                postTerminalStop()
                return
            }
            val backoffMs = when (killSwitchReconnectCount) {
                1 -> 2_000L
                2 -> 5_000L
                else -> 15_000L
            }
            worker = Thread({
                try {
                    Thread.sleep(backoffMs)
                    // 3.2.23: go through startTunnel like any other
                    // connect, so the in-flight guard serialises it
                    // with the worker: a reconnect that ran runConnect
                    // directly could overlap a fresh user connect, and
                    // its Aether start killed the other core (143).
                    // 3.2.27 (PattNG HandoverGate): the reconnect
                    // claims under the gate — a stop that closed it
                    // meanwhile refuses the claim outright.
                    handoverGate.runClaimed(
                        { sessionLive(gen) && currentLinks.isNotEmpty() },
                        {
                            // 1.0.7 (B-10): re-check the gate inside
                            // the work — a stop that closed it after
                            // the claim must not revive the service.
                            // 1.0.20 (audit #19): the reconnect
                            // re-enters with the session's own mode
                            // flags — manualMode included — so a
                            // dropped manual session retries the SAME
                            // server instead of falling back to others.
                            startTunnel(currentLinks, currentCandidates, currentTestUrl, autoMode, autoId, aetherMode, manualMode, currentProfileId, currentChainId, fromReconnect = true)
                        },
                    )
                } catch (_: Exception) {
                } finally {
                    dropHandling.set(false)
                }
            }, "lite-reconnect").also { it.start() }
        } else {
            // Audit-1029 (M28): see above — post, do not call.
            postTerminalStop()
        }
    }

    // ---- stop ----

    /**
     * 1.0.16 (audit UI-6/UI-7): reset the session's visible values so
     * the final DISCONNECTED broadcast carries no stale ping, speeds,
     * totals or exit — and no stale "dropped, reconnecting" detail
     * after an intentional stop (the VM promotes DISCONNECTED +
     * detail to ERROR). Called after recordUsageRemainder() has
     * flushed the totals.
     */
    private fun clearSessionStats() {
        pingMs = -1
        downSpeed = 0
        upSpeed = 0
        totalDown = 0
        totalUp = 0
        profilePingMs = -1
        location = ""
        countryCode = ""
        ip = ""
        isp = ""
        if (intentionalStop) lastDetail = ""
    }

    private fun stopTunnel(stopService: Boolean = true) {
        // 3.2.23: a stale worker unwinding after a newer connect
        // started must never tear the new session down: only the main
        // thread (a user/system stop), the current connect worker, or
        // the current poller (a tunnel drop) may stop the tunnel. A
        // stale "lite-connect" worker whose failure path runs after a
        // newer start would otherwise AetherEngine.stop() the new core
        // mid-startup. (onAetherExit posts to the main thread, so it
        // passes this guard.)
        val caller = Thread.currentThread()
        if (caller !== worker && caller !== poller && android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) return
        // Per-server usage (3.1.0): attribute the session volume to
        // the exit profile (the last link) before tearing down.
        // 3.2.0: only the remainder not yet recorded live (see poller).
        recordUsageRemainder()
        // 1.0.20: gate-close + session flags are atomic with a
        // reconnect's entry (lifecycleLock): either the reconnect
        // entered first (this stop then tears the new session down
        // through the full path below) or this stop closed the gate
        // first and the reconnect refuses.
        val wasRunning: Boolean
        synchronized(lifecycleLock) {
            // 3.2.27 (PattNG HandoverGate): close the gate first — no
            // new reconnect claims begin from here.
            handoverGate.close()
            connectInFlight.set(false)
            wasRunning = running || tun != null
            running = false
            connected = false
            // Wave B (1.0.31): the local HTTP proxy dies with the
            // tunnel — a stale port would send via-proxy fetches
            // at a dead listener.
            activeLocalHttpPort = null; activeLocalProxyAuth = null
            manualMode = false
            currentProfileId = null
            currentChainId = null
            sessionGen.incrementAndGet()
        }
        if (!wasRunning) {
            // 3.2.16 (#51): a stale tile tap (or a Tasker stop) lands
            // here with no tunnel up — still reset the persisted tile
            // state and broadcast, or the tile stays "connected"
            // forever and can never connect again.
            clearSessionStats()
            broadcastStatus()
            if (stopService) stopSelf()
            return
        }
        stopAutoSelectSession()
        // 3.2.10 (Aether): end the core process with the session.
        try { AetherEngine.stop() } catch (_: Exception) {}
        aetherMode = false
        try { worker?.interrupt() } catch (_: Exception) {}
        try { poller?.interrupt() } catch (_: Exception) {}
        try { probeThread?.interrupt() } catch (_: Exception) {}
        worker = null; poller = null; probeThread = null
        // 3.2.10 (PattNG root mode): remove the root rules BEFORE stopping
        // the core, so traffic is never redirected to a dead listener.
        // Guarded by the connect-time flag: on a non-root session there
        // are no rules to remove (and no su to run).
        if (rootMode) {
            try { RootProxyManager.stop(this) } catch (_: Exception) {}
        }
        // 1.0.7 (B-4): only close the tun once hev has really
        // stopped — otherwise the close waits on a background thread.
        val hevStopped = try { HevTunCore.stop() } catch (_: Exception) { false }
        try { DMcoreController.stop() } catch (_: Exception) {}
        val descriptor = tun
        tun = null
        closeTunAfterHev(descriptor, hevStopped)
        stopForeground(STOP_FOREGROUND_REMOVE)
        clearSessionStats()
        broadcastStatus()
        if (stopService) stopSelf()
    }

    /**
     * Closes a tun fd only once hev has really stopped (1.0.7, B-4):
     * when the native stop is still running, the close waits on a
     * background thread instead of racing the native reader
     * (use-after-close). A fd that never gets its close (hev hung
     * forever) stays open until the process dies — still safer than
     * closing it under a live reader.
     */
    private fun closeTunAfterHev(descriptor: ParcelFileDescriptor?, hevStopped: Boolean) {
        if (descriptor == null) return
        if (hevStopped) {
            try { descriptor.close() } catch (_: Exception) {}
            return
        }
        Thread({
            HevTunCore.awaitStopped(30_000)
            try { descriptor.close() } catch (_: Exception) {}
        }, "hev-tun-close").start()
    }

    /**
     * Undo a connect whose session was stopped while it was starting.
     * The cores are global singletons, so they are only stopped when no
     * newer session is running (a newer start replaces them itself).
     */
    private fun abandonConnect(descriptor: ParcelFileDescriptor?) {
        connected = false
        if (!running) {
            if (rootMode) {
                try { RootProxyManager.stop(this) } catch (_: Exception) {}
            }
            try { AetherEngine.stop() } catch (_: Exception) {}
            // 1.0.7 (B-4): same rule as stopTunnel — the descriptor
            // must not be closed under a still-stopping hev.
            val hevStopped = try { HevTunCore.stop() } catch (_: Exception) { false }
            try { DMcoreController.stop() } catch (_: Exception) {}
            if (descriptor != null) {
                if (tun === descriptor) tun = null
                closeTunAfterHev(descriptor, hevStopped)
            }
            return
        }
        if (descriptor != null) {
            if (tun === descriptor) tun = null
            // 1.0.20 (audit): a newer session is running — the old
            // worker may already have started HevTunCore on this
            // descriptor, so close it only once hev has really
            // stopped (closeTunAfterHev), never directly under a
            // live reader.
            closeTunAfterHev(descriptor, false)
        }
    }

    override fun onDestroy() {
        // 1.0.28 (audit-1027 #279): flush the unrecorded usage
        // remainder first — it is gated on `connected`, which the
        // teardown below clears.
        recordUsageRemainder()
        // 1.0.20: a service killed without stopTunnel left the poller
        // running, the foreground notification posted and the tile
        // "connected". Tear the session state down first (idempotent:
        // after a clean stopTunnel these are already cleared).
        running = false
        connected = false
        // Wave B (1.0.31): see stopTunnel — the proxy port dies
        // with the service even on an unclean kill.
        activeLocalHttpPort = null; activeLocalProxyAuth = null
        sessionGen.incrementAndGet()
        try { worker?.interrupt() } catch (_: Exception) {}
        try { poller?.interrupt() } catch (_: Exception) {}
        try { probeThread?.interrupt() } catch (_: Exception) {}
        try { locThread?.interrupt() } catch (_: Exception) {}
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
        try { broadcastStatus() } catch (_: Exception) {}
        try { unregisterReceiver(queryReceiver) } catch (_: Exception) {}
        stopAutoSelectSession()
        // 3.2.27 (PattNG HandoverGate): no reconnect claims after
        // the service dies, even without a clean stopTunnel.
        handoverGate.close()
        // 3.2.10 (Aether): the core dies with the service, even when
        // it is killed without a clean stopTunnel.
        try { AetherEngine.stop() } catch (_: Exception) {}
        aetherMode = false
        manualMode = false
        currentProfileId = null
        currentChainId = null
        // 1.0.20 (audit): drop the controller's retained VpnService
        // handle with the service, or a recreated service hands a
        // stale, destroyed instance to the next core.
        DMcoreController.clearVpnService()
        // 3.2.10 (PattNG root mode): rules out before the core dies,
        // even when the service is killed without a clean stopTunnel.
        if (rootMode) {
            try { RootProxyManager.stop(this) } catch (_: Exception) {}
        }
        // 1.0.7 (B-4): only close the tun once hev has really
        // stopped — otherwise the close waits on a background thread.
        val hevStopped = try { HevTunCore.stop() } catch (_: Exception) { false }
        try { DMcoreController.stop() } catch (_: Exception) {}
        val descriptor = tun
        tun = null
        closeTunAfterHev(descriptor, hevStopped)
        super.onDestroy()
    }
}
