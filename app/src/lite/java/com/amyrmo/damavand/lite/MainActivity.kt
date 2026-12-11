package com.amyrmo.damavand.lite

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import java.util.Locale
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Alignment
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.core.view.WindowCompat
import com.amyrmo.damavand.lite.ui.ConnState
import com.amyrmo.damavand.lite.ui.ConnectionUiState
import com.amyrmo.damavand.lite.ui.LiteViewModel
import com.amyrmo.damavand.lite.ui.components.LiteBottomBar
import com.amyrmo.damavand.lite.ui.components.LiteHeader
import com.amyrmo.damavand.lite.ui.screens.DnsToolsScreen
import com.amyrmo.damavand.lite.ui.screens.ConnectionDetailsScreen
import com.amyrmo.damavand.lite.ui.screens.LogsScreen
import com.amyrmo.damavand.lite.ui.screens.PerAppScreen
import com.amyrmo.damavand.lite.ui.screens.PeakHomeScreen
import com.amyrmo.damavand.lite.ui.screens.PortalHomeScreen
import com.amyrmo.damavand.lite.ui.screens.RoutingScreen
import com.amyrmo.damavand.lite.ui.screens.ScannerScreen
import com.amyrmo.damavand.lite.ui.screens.ServersScreen
import com.amyrmo.damavand.lite.ui.screens.SettingsScreen
import com.amyrmo.damavand.lite.ui.screens.StatsScreen
import com.amyrmo.damavand.lite.ui.screens.SubScreen
import com.amyrmo.damavand.lite.ui.screens.SubscriptionsScreen
import com.amyrmo.damavand.lite.ui.screens.SummitHomeScreen
import com.amyrmo.damavand.lite.ui.theme.AccentPalettes
import com.amyrmo.damavand.lite.ui.theme.LiteColors
import com.amyrmo.damavand.lite.ui.theme.Vazirmatn
import com.amyrmo.damavand.lite.ui.theme.isSystemDark
import com.amyrmo.damavand.lite.ui.theme.resolveDark

/**
 * Damavand Lite — single activity, four Summit tabs (Home / Servers /
 * Stats / Settings). No onboarding, no login. The Home tab has two
 * interfaces — Damavand (Summit) and Portal — chosen in Settings.
 * Android back from any tab goes to Home; back from Home exits.
 *
 * 2.0.0: only the VISIBLE tab is composed. The 1.1.x build composed all
 * four tabs at once (invisible ones at alpha 0), so a composition crash
 * in ANY tab killed the launch. Each tab's scroll state is hoisted here
 * so tabs still keep their scroll position across switches.
 */
class MainActivity : ComponentActivity() {

    // 3.2.0: apply the stored app language (auto/fa/en) before any
    // resource is loaded, so the right strings + layout direction win.
    // 1.0.7 (D-1): no runBlocking here any more — the values come
    // from LiteApp's process-start cache (one read, in onCreate).
    // attachBaseContext runs on every activity creation, including
    // rotations, so three DataStore reads here were three blocks per
    // creation. Defaults apply if the cache is not loaded yet.
    override fun attachBaseContext(newBase: Context) {
        val stored = LiteApp.startupLanguage
        // 3.2.5: apply the stored theme (system/dark/light) before any
        // frame, so a light theme never flashes dark on cold start.
        LiteColors.applyDark(resolveDark(LiteApp.startupThemeMode, isSystemDark(newBase)))
        // 3.2.9: dynamic color flag (the palette itself resolves
        // once Compose runs — until then the fixed tokens apply).
        LiteColors.applyDynamic(
            LiteApp.startupDynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        )
        super.attachBaseContext(
            LocaleHelper.wrap(newBase, LocaleHelper.resolveLanguage(stored))
        )
    }

    private val vm: LiteViewModel by viewModels()

    // The connect action waiting on the system VPN consent dialog. Saved
    // in onSaveInstanceState, so it survives the process being killed
    // while the dialog is up.
    private var pendingConnect = false
    private var pendingFastest = false

    private val vpnPrepareLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val connect = pendingConnect
        val fastest = pendingFastest
        pendingConnect = false
        pendingFastest = false
        // Cancel on the "Connection request" dialog: don't start a
        // connection that can only fail with "VPN interface failed".
        if (result.resultCode != RESULT_OK) {
            if (connect || fastest) {
                AppNotificationManager.show(getString(R.string.vpn_permission_denied))
            }
            return@registerForActivityResult
        }
        if (connect) {
            vm.connect()
        } else if (fastest) {
            vm.connectFastest()
        }
    }

    override fun onResume() {
        super.onResume()
        // 1.0.4 (U-4): re-query the service on every resume — a dead
        // service left the UI showing a stale CONNECTED forever, with
        // no re-query or watchdog anywhere.
        runCatching {
            sendBroadcast(Intent(LiteVpnService.ACTION_QUERY).setPackage(packageName))
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_PENDING_CONNECT, pendingConnect)
        outState.putBoolean(STATE_PENDING_FASTEST, pendingFastest)
        // 1.0.20 (audit): the geo kind picked before the file picker
        // opened was lost on rotation — the import then landed in
        // the wrong geo slot.
        outState.putString(STATE_PENDING_GEO_KIND, pendingGeoKind)
    }

    // 3.2.0 (PattNG): custom geo import file picker.
    private var pendingGeoKind = "geoip"

    private val importGeoLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            vm.importGeoFile(uri, pendingGeoKind) { ok ->
                AppNotificationManager.show(if (ok) getString(R.string.geo_import_ok) else getString(R.string.geo_import_fail))
            }
        }
    }
    private val exportBackupLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            vm.exportBackup(uri) { ok ->
                AppNotificationManager.show(if (ok) getString(R.string.backup_export_ok) else getString(R.string.backup_export_fail))
            }
        }
    }

    // Wave B (1.0.31): the same bundle as a `.zip`.
    private val exportBackupZipLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        if (uri != null) {
            vm.exportBackupZip(uri) { ok ->
                AppNotificationManager.show(if (ok) getString(R.string.backup_export_ok) else getString(R.string.backup_export_fail))
            }
        }
    }

    private val importBackupLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            vm.importBackup(uri) { ok ->
                AppNotificationManager.show(if (ok) getString(R.string.backup_import_ok) else getString(R.string.backup_import_fail))
            }
        }
    }

    // 3.2.11 (PattNG ImportConfigLocal): import configs from a file.
    private val importFileLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            vm.importFile(uri) { added ->
                AppNotificationManager.show(if (added >= 0) getString(R.string.import_file_ok, added) else getString(R.string.import_file_fail))
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            pendingConnect = savedInstanceState.getBoolean(STATE_PENDING_CONNECT)
            pendingFastest = savedInstanceState.getBoolean(STATE_PENDING_FASTEST)
            pendingGeoKind = savedInstanceState.getString(STATE_PENDING_GEO_KIND, "geoip")
        }
        // 2.0.0: if the first Compose frame throws, show a plain error
        // view instead of dying — and the crash handler in LiteApp has
        // already written the full stack trace to crash-<time>.txt.
        try {
            setContent {
                // 3.2.5: the theme follows the stored mode + the system,
                // live — changing the setting or the system theme
                // re-applies it, and the system bars follow the theme.
                val themeMode by vm.themeMode.collectAsState(initial = "system")
                val systemDark = isSystemInDarkTheme()
                val isDark = resolveDark(themeMode, systemDark)
                // 3.2.9 (PattNG dynamicColor): Android 12+ only — the
                // wallpaper palette, resolved in composition (the
                // dynamic*ColorScheme calls are @Composable).
                val dynamicColor by vm.dynamicColor.collectAsState(initial = false)
                // 1.0.10: the fixed accent palette id ("" = Damavand Red).
                val accentPalette by vm.accentPalette.collectAsState(initial = "")
                val useDynamic = dynamicColor &&
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                val dynamicScheme = if (useDynamic) {
                    if (isDark) dynamicDarkColorScheme(this) else dynamicLightColorScheme(this)
                } else null
                SideEffect {
                    LiteColors.applyDark(isDark)
                    LiteColors.applyDynamic(useDynamic)
                    // 1.0.2: the whole dynamic palette (LiteColors
                    // derives every token from the scheme, so no
                    // surface stays on the fixed tokens).
                    LiteColors.applyDynamicScheme(dynamicScheme)
                    // 1.0.10: the fixed accent palette — the accent
                    // getter prefers dynamic, then the palette.
                    LiteColors.applyPalette(AccentPalettes.byId(accentPalette))
                    window.statusBarColor = LiteColors.bg.toArgb()
                    window.navigationBarColor = LiteColors.bg.toArgb()
                    WindowCompat.getInsetsController(window, window.decorView).apply {
                        isAppearanceLightStatusBars = !LiteColors.dark
                        isAppearanceLightNavigationBars = !LiteColors.dark
                    }
                }
                MaterialTheme(
                    // 1.0.2: dynamic on — the wallpaper scheme IS the
                    // Material scheme, so secondary/tertiary/error/
                    // outline stop falling back to Material defaults.
                    colorScheme = if (dynamicScheme != null) dynamicScheme
                    else if (LiteColors.dark) androidx.compose.material3.darkColorScheme(
                        background = LiteColors.bg,
                        surface = LiteColors.surface,
                        onBackground = LiteColors.text,
                        onSurface = LiteColors.text,
                        primary = LiteColors.accent,
                    ) else androidx.compose.material3.lightColorScheme(
                        background = LiteColors.bg,
                        surface = LiteColors.surface,
                        onBackground = LiteColors.text,
                        onSurface = LiteColors.text,
                        primary = LiteColors.accent,
                    ),
                    typography = androidx.compose.material3.Typography(
                        bodyLarge = androidx.compose.ui.text.TextStyle(fontFamily = Vazirmatn),
                        bodyMedium = androidx.compose.ui.text.TextStyle(fontFamily = Vazirmatn),
                        bodySmall = androidx.compose.ui.text.TextStyle(fontFamily = Vazirmatn),
                        titleLarge = androidx.compose.ui.text.TextStyle(fontFamily = Vazirmatn),
                        titleMedium = androidx.compose.ui.text.TextStyle(fontFamily = Vazirmatn),
                        titleSmall = androidx.compose.ui.text.TextStyle(fontFamily = Vazirmatn),
                        labelLarge = androidx.compose.ui.text.TextStyle(fontFamily = Vazirmatn),
                        labelMedium = androidx.compose.ui.text.TextStyle(fontFamily = Vazirmatn),
                        labelSmall = androidx.compose.ui.text.TextStyle(fontFamily = Vazirmatn),
                    )
                ) {
                    LiteRoot(
                        vm = vm,
                        onConnectRequest = { requestConnect() },
                        onFastestRequest = { requestFastestConnect() },
                        onExportBackup = { exportBackupLauncher.launch("damavand-lite-backup.json") },
                        onExportBackupZip = { exportBackupZipLauncher.launch("damavand-lite-backup.zip") },
                        // Wave B (1.0.31): the picker accepts both
                        // backup forms — importBackup sniffs the zip
                        // magic bytes, so the extension need not be
                        // trusted.
                        onImportBackup = { importBackupLauncher.launch(arrayOf("application/json", "application/zip")) },
                        onImportFile = { importFileLauncher.launch(arrayOf("*/*")) },
                        onImportGeo = { kind ->
                            pendingGeoKind = kind
                            importGeoLauncher.launch(arrayOf("*/*"))
                        },
                    )
                }
            }
        } catch (t: Throwable) {
            val tv = android.widget.TextView(this)
            tv.text = "Damavand Lite failed to start.\n\n$t\n\nSee crash-*.txt in the app files folder."
            tv.setPadding(48, 48, 48, 48)
            setContentView(tv)
            return
        }
        // One auto-connect attempt on launch (spec §7.1) — unless a
        // shortcut/widget action already decided what to do (3.2.0).
        // No savedInstanceState guard (issue #84): after process death
        // Android restores the saved state, so a fresh widget/tile/
        // shortcut tap that just created the process would be dropped
        // with no connect, no toast, no error. The guard is unnecessary
        // — consumeLiteAction removes the extra, so a config-change
        // recreation cannot replay it, and autoConnectOnce() is
        // once-guarded in the ViewModel (which outlives recreations).
        when (consumeLiteAction(intent)) {
            "connect" -> {
                // 1.0.20 (audit): a Tasker task naming a profile
                // arrives here when the VPN permission was missing —
                // select it first, or the app would connect the
                // selected profile instead of the task's.
                // 1.0.28 (audit-1027): a chain:/auto: id is not a
                // profile id — selectProfile would refuse it and
                // the Tasker target was lost on this detour. Route
                // it to selectChain/selectAuto instead.
                intent.getStringExtra("lite_profile_id")?.takeIf { it.isNotBlank() }?.let { id ->
                    when {
                        id.startsWith("chain:") -> vm.selectChain(id.removePrefix("chain:"))
                        AutoSelectIds.isAuto(id) -> vm.selectAuto(id)
                        else -> vm.selectProfile(id)
                    }
                }
                intent.removeExtra("lite_profile_id")
                requestConnect()
            }
            "disconnect" -> vm.disconnect()
            else -> runCatching { vm.autoConnectOnce() }
        }
    }

    /** The shortcut/widget action, removed from the intent so it runs once. */
    private fun consumeLiteAction(intent: Intent?): String? {
        val action = intent?.getStringExtra("lite_action")
        intent?.removeExtra("lite_action")
        return action
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // 3.2.0: shortcut / widget action while the app is already open.
        when (consumeLiteAction(intent)) {
            "connect" -> {
                // 1.0.20 (audit): same named-profile carry-over as
                // onCreate — a Tasker task must not lose its target.
                // 1.0.28 (audit-1027): route chain:/auto: ids to
                // selectChain/selectAuto, not selectProfile (see
                // onCreate above).
                intent.getStringExtra("lite_profile_id")?.takeIf { it.isNotBlank() }?.let { id ->
                    when {
                        id.startsWith("chain:") -> vm.selectChain(id.removePrefix("chain:"))
                        AutoSelectIds.isAuto(id) -> vm.selectAuto(id)
                        else -> vm.selectProfile(id)
                    }
                }
                intent.removeExtra("lite_profile_id")
                requestConnect()
            }
            "disconnect" -> vm.disconnect()
        }
    }

    /** Connect, requesting the system VPN permission first if needed. */
    fun requestConnect() {
        // 3.2.10 (PattNG root mode): no VpnService at all — no consent
        // dialog to request.
        if (vm.isRootModeNow()) {
            vm.connect()
            return
        }
        val prepare = VpnService.prepare(this)
        if (prepare == null) {
            vm.connect()
        } else {
            pendingConnect = true
            pendingFastest = false
            vpnPrepareLauncher.launch(prepare)
        }
    }

    /** Real fastest-connect (3.2.0), same VPN-permission dance. */
    fun requestFastestConnect() {
        if (vm.isRootModeNow()) {
            vm.connectFastest()
            return
        }
        val prepare = VpnService.prepare(this)
        if (prepare == null) {
            vm.connectFastest()
        } else {
            pendingFastest = true
            pendingConnect = false
            vpnPrepareLauncher.launch(prepare)
        }
    }

    private companion object {
        const val STATE_PENDING_CONNECT = "pending_connect"
        const val STATE_PENDING_FASTEST = "pending_fastest"
        const val STATE_PENDING_GEO_KIND = "pending_geo_kind"
    }
}

@Composable
private fun LiteRoot(
    vm: LiteViewModel,
    onConnectRequest: () -> Unit,
    onFastestRequest: () -> Unit,
    onExportBackup: () -> Unit,
    onExportBackupZip: () -> Unit,
    onImportBackup: () -> Unit,
    onImportFile: () -> Unit,
    onImportGeo: (String) -> Unit
) {
    // Saveable: a recreation (language change, theme, process death)
    // keeps the user on the same tab / sub-screen.
    var tab by rememberSaveable { mutableIntStateOf(0) } // 0 Home, 1 Servers, 2 Stats, 3 Settings
    // 3.1.0 (PattNG): a sub-screen opened from Settings hides the tabs.
    var subScreen by rememberSaveable { mutableStateOf<SubScreen?>(null) }
    val rawConnection by vm.connection.collectAsState()
    // 1.0.20 (audit UI): ERROR keeps the dead session's ping,
    // speeds, totals, location, IP and ISP in the ViewModel state
    // (setConnectionError only copies state + detail, unlike
    // disconnect()) — the UI layer must not show them. Zero them
    // here, once, so every screen fed from this state (Summit,
    // Portal, Stats) reads a dead session as empty, not stale.
    // The ViewModel itself is untouched (another worker owns it).
    val connection = if (rawConnection.state == ConnState.ERROR) {
        rawConnection.copy(
            elapsedSeconds = 0, pingMs = -1, downSpeed = 0, upSpeed = 0,
            totalDown = 0, totalUp = 0, location = "", countryCode = "",
            ip = "", isp = "",
        )
    } else rawConnection
    val profiles by vm.profiles.collectAsState()
    val selectedId by vm.selectedId.collectAsState()
    // 1.0.1.9 (Portal): which home interface the connect page shows.
    val homeDesign by vm.homeDesign.collectAsState(initial = HOME_DESIGN_PEAK)

    // Scroll states hoisted here so each tab keeps its position while
    // only the visible tab is composed (see class doc).
    // 1.0.7 (U-16): plain remember lost them on rotation — the
    // comment promised per-tab positions, but a rotate reset every
    // tab to the top. Saveable now.
    // 1.0.20 (audit UI): one ScrollState shared by both home
    // designs kept the other layout's offset — switching design
    // could open the new home scrolled part-way down with the ring
    // off-screen. Each design keeps its own offset now.
    val summitScroll = rememberSaveable(saver = androidx.compose.foundation.ScrollState.Saver) {
        androidx.compose.foundation.ScrollState(0)
    }
    val portalScroll = rememberSaveable(saver = androidx.compose.foundation.ScrollState.Saver) {
        androidx.compose.foundation.ScrollState(0)
    }
    val peakScroll = rememberSaveable(saver = androidx.compose.foundation.ScrollState.Saver) {
        androidx.compose.foundation.ScrollState(0)
    }
    val serversList = rememberSaveable(saver = androidx.compose.foundation.lazy.LazyListState.Saver) {
        androidx.compose.foundation.lazy.LazyListState()
    }
    val statsScroll = rememberSaveable(saver = androidx.compose.foundation.ScrollState.Saver) {
        androidx.compose.foundation.ScrollState(0)
    }
    val settingsScroll = rememberSaveable(saver = androidx.compose.foundation.ScrollState.Saver) {
        androidx.compose.foundation.ScrollState(0)
    }

    // The chart only samples while the Stats tab is visible and connected.
    // (LaunchedEffect, not a call during composition.)
    LaunchedEffect(tab) { vm.setStatsVisible(tab == 2) }

    // Android 13+: POST_NOTIFICATIONS is a runtime permission. Without
    // it the connection notification (live speed, Disconnect) never
    // shows. Ask once, when a connection starts — and persist that it
    // was asked (1.0.1.2, #108): the flag used to live only in
    // rememberSaveable, so every fresh process asked again.
    val notifContext = androidx.compose.ui.platform.LocalContext.current
    val notifPermissionLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }
    val notifPrefs = notifContext.getSharedPreferences(
        "lite_tile", android.content.Context.MODE_PRIVATE
    )
    var notifAsked by androidx.compose.runtime.saveable.rememberSaveable {
        mutableStateOf(notifPrefs.getBoolean("notif_asked", false))
    }
    LaunchedEffect(connection.state) {
        if (connection.state == ConnState.CONNECTING && !notifAsked &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            androidx.core.content.ContextCompat.checkSelfPermission(
                notifContext, android.Manifest.permission.POST_NOTIFICATIONS
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            notifAsked = true
            notifPrefs.edit().putBoolean("notif_asked", true).apply()
            notifPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    // Android back from any tab goes to Home; back from Home exits the app.
    // A sub-screen closes first.
    BackHandler(enabled = subScreen != null) { subScreen = null }
    BackHandler(enabled = subScreen == null && tab != 0) { tab = 0 }

    // 2.0.1: the app was Persian-only, but the phone's system locale
    // may be English (LTR) — without this, the whole UI mirrors.
    // 3.2.0: the direction now follows the APP language — RTL for
    // Persian, LTR for English (automatic fa/en selection).
    val appRtl = Locale.getDefault().language == "fa"
    CompositionLocalProvider(
        LocalLayoutDirection provides if (appRtl) LayoutDirection.Rtl else LayoutDirection.Ltr
    ) {
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = LiteColors.bg,
    ) {
        // 1.0.6 (PattNG P76, in-app notification): the host overlays
        // the whole root, so a pill shows above whatever tab or
        // sub-screen is open.
        Box(modifier = Modifier.fillMaxSize()) {
            Column(modifier = Modifier.fillMaxSize()) {
                LiteHeader(
                    state = connection.state,
                    onErrorPillClick = { tab = 0 },
                )
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .background(LiteColors.bg)
                ) {
                    // Only the selected tab is composed (2.0.0 launch safety).
                    // A sub-screen replaces the tab content entirely.
                    val sub = subScreen
                    if (sub != null) {
                        when (sub) {
                            SubScreen.SUBSCRIPTIONS -> SubscriptionsScreen(vm = vm, onBack = { subScreen = null })
                            SubScreen.ROUTING -> RoutingScreen(vm = vm, onBack = { subScreen = null })
                            SubScreen.PER_APP -> PerAppScreen(vm = vm, onBack = { subScreen = null })
                            SubScreen.LOGS -> LogsScreen(vm = vm, onBack = { subScreen = null })
                            SubScreen.QR_SCAN -> ScannerScreen(vm = vm, onBack = { subScreen = null })
                            SubScreen.DNS_TOOLS -> DnsToolsScreen(vm = vm, onBack = { subScreen = null })
                            SubScreen.CONNECTION_DETAILS -> ConnectionDetailsScreen(vm = vm, connection = connection, onBack = { subScreen = null })
                        }
                    } else {
                        TabContent(
                            tab = tab,
                            vm = vm,
                            connection = connection,
                            profiles = profiles,
                            selectedId = selectedId,
                            homeDesign = homeDesign,
                            onConnectRequest = onConnectRequest,
                            onFastestRequest = onFastestRequest,
                            onGoToServers = { tab = 1 },
                            onGoToSettingsGeo = { tab = 3 },
                            onNavigate = { subScreen = it },
                            onExportBackup = onExportBackup,
                            onExportBackupZip = onExportBackupZip,
                            onImportBackup = onImportBackup,
                            onImportFile = onImportFile,
                            onImportGeo = onImportGeo,
                            onOpenQrScan = { subScreen = SubScreen.QR_SCAN },
                            onOpenConnectionDetails = { subScreen = SubScreen.CONNECTION_DETAILS },
                            summitScroll = summitScroll,
                            portalScroll = portalScroll,
                            peakScroll = peakScroll,
                            serversList = serversList,
                            statsScroll = statsScroll,
                            settingsScroll = settingsScroll,
                        )
                    }
            }
            if (subScreen == null) {
                LiteBottomBar(
                    selected = tab,
                    isConnected = connection.state == ConnState.CONNECTED,
                    onSelect = { tab = it },
                )
            }
            }
            AppNotificationHost(Modifier.align(Alignment.BottomCenter))
        }
    }
    } // CompositionLocalProvider (app language direction)
}

@Composable
private fun TabContent(
    tab: Int,
    vm: LiteViewModel,
    connection: ConnectionUiState,
    profiles: List<Profile>,
    selectedId: String?,
    homeDesign: String,
    onConnectRequest: () -> Unit,
    onFastestRequest: () -> Unit,
    onGoToServers: () -> Unit,
    onGoToSettingsGeo: () -> Unit,
    onNavigate: (SubScreen) -> Unit,
    onExportBackup: () -> Unit,
    onExportBackupZip: () -> Unit,
    onImportBackup: () -> Unit,
    onImportFile: () -> Unit,
    onImportGeo: (String) -> Unit,
    onOpenQrScan: () -> Unit,
    onOpenConnectionDetails: () -> Unit,
    summitScroll: androidx.compose.foundation.ScrollState,
    portalScroll: androidx.compose.foundation.ScrollState,
    peakScroll: androidx.compose.foundation.ScrollState,
    serversList: androidx.compose.foundation.lazy.LazyListState,
    statsScroll: androidx.compose.foundation.ScrollState,
    settingsScroll: androidx.compose.foundation.ScrollState,
) {
    when (tab) {
        0 -> Column(Modifier.fillMaxSize()) {
            // 1.0.1.9 (Portal): the home-interface choice now lives in
            // Settings — the connect page shows the chosen interface.
            Box(Modifier.weight(1f)) {
                // 1.0.24 (Peak): the default home is Peak now.
                if (homeDesign == HOME_DESIGN_PEAK) {
                    PeakHomeScreen(
                        vm = vm,
                        connection = connection,
                        profiles = profiles,
                        selectedId = selectedId,
                        onConnectRequest = onConnectRequest,
                        onGoToServers = onGoToServers,
                        scrollState = peakScroll,
                    )
                } else if (homeDesign == HOME_DESIGN_PORTAL) {
                    PortalHomeScreen(
                        vm = vm,
                        connection = connection,
                        profiles = profiles,
                        selectedId = selectedId,
                        onConnectRequest = onConnectRequest,
                        onGoToServers = onGoToServers,
                        scrollState = portalScroll,
                    )
                } else {
                    SummitHomeScreen(
                        vm = vm,
                        connection = connection,
                        profiles = profiles,
                        selectedId = selectedId,
                        onConnectRequest = onConnectRequest,
                        onFastestRequest = onFastestRequest,
                        onGoToServers = onGoToServers,
                        onGoToSettingsGeo = onGoToSettingsGeo,
                        scrollState = summitScroll,
                    )
                }
            }
        }
        1 -> ServersScreen(
            vm = vm,
            profiles = profiles,
            selectedId = selectedId,
            isConnected = connection.state == ConnState.CONNECTED,
            isConnecting = connection.state == ConnState.CONNECTING,
            listState = serversList,
            onConnectRequest = onConnectRequest,
            onOpenQrScan = onOpenQrScan,
            onImportFile = onImportFile,
            onOpenSubscriptions = { onNavigate(SubScreen.SUBSCRIPTIONS) },
        )
        2 -> StatsScreen(vm = vm, connection = connection, scrollState = statsScroll, onOpenConnectionDetails = onOpenConnectionDetails)
        3 -> SettingsScreen(
            vm = vm,
            scrollState = settingsScroll,
            onNavigate = onNavigate,
            onExportBackup = onExportBackup,
            onExportBackupZip = onExportBackupZip,
            onImportBackup = onImportBackup,
            onImportGeo = onImportGeo,
        )
    }
}
