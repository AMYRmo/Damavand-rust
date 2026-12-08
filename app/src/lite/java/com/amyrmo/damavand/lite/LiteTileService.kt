package com.amyrmo.damavand.lite

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.drawable.Icon
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import kotlinx.coroutines.runBlocking

/**
 * Quick settings tile (3.2.6) — the control-center button, like
 * Damavand Test / PattNG / Windscribe have.
 *
 * Tap to toggle: connected → stop; disconnected → connect to the
 * selected profile (or the fastest tested ones, like the ring's
 * connect). When the VPN permission was never granted, the app
 * opens instead — it owns that flow. The tile state follows the
 * service: live broadcasts while the panel is open, and the last
 * state persisted by the service (see LiteVpnService.refreshTile)
 * when the panel opens later.
 */
class LiteTileService : TileService() {

    companion object {
        // 1.0.20 (audit): no connect debounce on the tile, unlike
        // the ring — a rapid double tap spawned two ACTION_STARTs
        // and tore the in-flight connect down (including its Aether
        // core). Static: the service instance is recreated per tap.
        @Volatile
        private var lastTileConnectAt = 0L
    }

    // The last state the tile actually showed (1.0.20 audit): the
    // QS tile state conflates CONNECTING with CONNECTED (both
    // ACTIVE), so a tap during connecting used to abort the connect.
    // The tap decision reads this, not the tile state.
    @Volatile
    private var lastKnownState: String? = null

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == LiteVpnService.ACTION_STATUS) {
                updateTile(
                    intent.getStringExtra("state"),
                    intent.getStringExtra("profileName"),
                )
            }
        }
    }

    override fun onStartListening() {
        super.onStartListening()
        val filter = IntentFilter(LiteVpnService.ACTION_STATUS)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(receiver, filter, RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(receiver, filter)
            }
        } catch (_: Exception) {
        }
        // Last known state — the service persists it on every change,
        // so the tile is right even before the first broadcast.
        // 1.0.20 (audit): the prefs lied after a process kill while
        // connected — they still said "connected" with no tunnel.
        // Trust them only while the service is actually running
        // (the same guard the widget got in 1.0.20).
        val prefs = getSharedPreferences("lite_tile", MODE_PRIVATE)
        val serviceAlive = LiteVpnService.tunnelRunning
        val state = when {
            serviceAlive && prefs.getBoolean("connected", false) -> LiteVpnService.STATE_CONNECTED
            serviceAlive && prefs.getBoolean("connecting", false) -> LiteVpnService.STATE_CONNECTING
            else -> LiteVpnService.STATE_DISCONNECTED
        }
        updateTile(state, null)
    }

    override fun onStopListening() {
        try {
            unregisterReceiver(receiver)
        } catch (_: Exception) {
        }
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        // 1.0.20 (audit): the tap decision used to read the QS tile
        // state, which conflates CONNECTING with CONNECTED — a tap
        // during connecting aborted the connect, and a tap on a
        // stale-ACTIVE tile stopped nothing and never connected.
        // Decide from the last broadcast state instead.
        when (lastKnownState) {
            LiteVpnService.STATE_CONNECTED -> {
                // Connected → stop the tunnel.
                try {
                    startService(
                        Intent(this, LiteVpnService::class.java)
                            .setAction(LiteVpnService.ACTION_STOP)
                    )
                } catch (_: Exception) {
                }
            }
            LiteVpnService.STATE_CONNECTING -> {
                // Connecting → a tap does nothing; stopping here
                // would abort the connect the user just started.
            }
            else -> connect()
        }
    }

    private fun updateTile(state: String?, profileName: String? = null) {
        lastKnownState = state
        try {
            val tile = qsTile ?: return
            tile.icon = Icon.createWithResource(this, R.drawable.ic_lite)
            // 1.0.20 (audit): the label was always the app name —
            // show the connected server while connected, so a silent
            // fallback is visible at the surface the user tapped.
            tile.label = if (state == LiteVpnService.STATE_CONNECTED &&
                !profileName.isNullOrBlank()
            ) {
                profileName
            } else {
                getString(R.string.app_name)
            }
            tile.state = when (state) {
                LiteVpnService.STATE_CONNECTED -> Tile.STATE_ACTIVE
                LiteVpnService.STATE_CONNECTING -> Tile.STATE_ACTIVE
                else -> Tile.STATE_INACTIVE
            }
            tile.updateTile()
        } catch (_: Exception) {
        }
    }

    private fun connect() {
        // 1.0.20 (audit): no debounce — a rapid double tap spawned
        // two ACTION_STARTs and tore the in-flight connect down.
        val now = System.currentTimeMillis()
        if (now - lastTileConnectAt < 3_000) return
        lastTileConnectAt = now
        // 1.0.20 (audit): the tile ignored root mode — it opened the
        // app whenever VpnService.prepare() was non-null, but root
        // mode needs no VPN permission at all. Check the mode first
        // (on the worker thread — DataStore reads stay off main).
        Thread({
            try {
                val store = SettingsStore(applicationContext)
                if (runBlocking { store.rootModeNow() }) {
                    connectInRootMode(store)
                    return@Thread
                }
                // No VPN permission yet → the app owns that flow.
                if (VpnService.prepare(this) != null) {
                    openApp()
                    return@Thread
                }
                connectNormal(store)
            } catch (_: Exception) {
                openApp()
            }
        }, "lite-tile-connect").start()
    }

    private fun connectInRootMode(store: SettingsStore) {
        // Root mode: no VpnService.prepare() needed — the service
        // starts the tunnel through the root proxy instead.
        val repo = ProfileRepository(applicationContext)
        val selectedId = runBlocking { store.selectedProfileIdNow() }
        val intent = runBlocking { StartIntent.build(applicationContext, selectedId) }
            ?: run {
                // 1.0.20 (audit): build()==null used to fall back to
                // the FIRST profile in list order — even when the
                // selection was unresolvable (deleted profile, chain
                // with a missing member, empty Auto group). That
                // fallback is only correct when nothing was ever
                // selected; a dangling selection opens the app
                // instead, where connect() reports it.
                if (!selectedId.isNullOrEmpty()) {
                    openApp(selectedId)
                    return
                }
                val profiles = repo.loadProfiles()
                val first = profiles.firstOrNull()
                if (first == null) {
                    openApp()
                    return
                }
                // 1.0.20 (audit): the fallback used to omit the
                // test-url / kill-switch extras — the service then
                // defaulted kill-switch to OFF, so a tile connect in
                // root mode silently ignored the user's setting.
                // Mirror connectNormal's fallback extras here.
                val (testUrl, killSwitch) = runBlocking {
                    store.testUrlNow() to store.killSwitchNow()
                }
                Intent(this, LiteVpnService::class.java).apply {
                    action = LiteVpnService.ACTION_START
                    putExtra(LiteVpnService.EXTRA_LINK, first.link)
                    if (first.isAether) putExtra(LiteVpnService.EXTRA_AETHER, true)
                    putExtra(LiteVpnService.EXTRA_TEST_URL, testUrl)
                    putExtra(LiteVpnService.EXTRA_KILL_SWITCH, killSwitch)
                }
            }
        try {
            startForegroundService(intent)
        } catch (_: Exception) {
            openApp(selectedId)
        }
    }

    private fun connectNormal(store: SettingsStore) {
        // 1.0.7 (B-12/D-1): the DataStore reads ran in runBlocking on
        // the tile's main thread; do them on a worker thread instead
        // — a QS tap is a user interaction, so the foreground-service
        // start from here stays allowed.
        try {
            val repo = ProfileRepository(applicationContext)
            val selectedId = runBlocking { store.selectedProfileIdNow() }
            // 3.2.16 (#50): a selected chain/Auto entry now connects
            // as itself instead of falling back to the fastest five.
            // 1.0.7 (D-1): build is suspend — this is the worker
            // thread, so runBlocking here is fine.
            val intent = runBlocking { StartIntent.build(applicationContext, selectedId) }
                ?: run {
                    // 1.0.20 (audit): same rule as connectInRootMode
                    // — the fastest-5 fallback is only correct when
                    // nothing was ever selected. A dangling selection
                    // opens the app, where connect() reports it.
                    if (!selectedId.isNullOrEmpty()) {
                        openApp(selectedId)
                        return
                    }
                    val profiles = repo.loadProfiles()
                    val (testUrl, killSwitch) = runBlocking {
                        store.testUrlNow() to store.killSwitchNow()
                    }
                    val candidates = profiles.filter { !it.isAether && it.lastPingMs > 0 }
                        .sortedBy { it.lastPingMs }.take(5).map { it.link }
                    val first = profiles.firstOrNull()
                    if (candidates.isEmpty() && first == null) {
                        openApp()
                        return
                    }
                    Intent(this, LiteVpnService::class.java).apply {
                        action = LiteVpnService.ACTION_START
                        if (candidates.isNotEmpty()) {
                            putStringArrayListExtra(
                                LiteVpnService.EXTRA_CANDIDATES, ArrayList(candidates)
                            )
                        } else {
                            first?.let {
                                putExtra(LiteVpnService.EXTRA_LINK, it.link)
                                if (it.isAether) putExtra(LiteVpnService.EXTRA_AETHER, true)
                            }
                        }
                        putExtra(LiteVpnService.EXTRA_TEST_URL, testUrl)
                        putExtra(LiteVpnService.EXTRA_KILL_SWITCH, killSwitch)
                    }
                }
            // QS tile taps are a user interaction, so starting the
            // foreground service from here is allowed; if it ever
            // fails, fall back to opening the app.
            startForegroundService(intent)
        } catch (_: Exception) {
            openApp()
        }
    }

    private fun openApp(selectedId: String? = null) {
        val intent = Intent(this, MainActivity::class.java).apply {
            putExtra("lite_action", "connect")
            // 1.0.20 (audit): the VPN-permission detour used to
            // discard the tile's selection — the app then connected
            // whatever was selected (or the fastest) instead of the
            // tile's target. Carry a plain profile id along; the
            // app selects it before connecting (like the Tasker
            // detour). Auto/chain ids are left out — the app's own
            // stored selection already names them.
            if (!selectedId.isNullOrEmpty() &&
                !selectedId.startsWith("chain:") &&
                !AutoSelectIds.isAuto(selectedId)
            ) {
                putExtra("lite_profile_id", selectedId)
            }
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        try {
            startActivityAndCollapse(intent)
        } catch (_: Exception) {
        }
    }
}
