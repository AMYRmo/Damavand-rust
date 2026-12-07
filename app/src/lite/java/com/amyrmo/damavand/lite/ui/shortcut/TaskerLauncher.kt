package com.amyrmo.damavand.lite.ui.shortcut

import android.content.Context
import android.content.Intent
import android.net.VpnService
import com.amyrmo.damavand.lite.AppLog
import com.amyrmo.damavand.lite.LiteVpnService
import com.amyrmo.damavand.lite.MainActivity
import com.amyrmo.damavand.lite.ProfileRepository
import com.amyrmo.damavand.lite.SettingsStore
import com.amyrmo.damavand.lite.StartIntent

/**
 * Tasker + shortcuts (3.2.11, PattNG ui/shortcut): the Tasker plugin
 * (TaskerActivity + TaskerReceiver) and the start/stop/switch shortcut
 * activities all go through here.
 *
 * Lite adaptations:
 * - PattNG's LauncherManager starts the selected server from MMKV;
 *   Lite starts it the way the quick-settings tile does
 *   (LiteTileService.connect): the selected profile, else the five
 *   fastest tested ones, else the first profile.
 * - No :daemon process: Lite's service runs in the main process, so
 *   the shortcut activities run there too (PattNG runs them in :daemon).
 * - Aether profiles get EXTRA_AETHER, the way the ViewModel starts them.
 * - Root mode skips the VPN-permission check, the way MainActivity does.
 * - Whether the service runs is read from the tile state the service
 *   persists ("lite_tile"), the same state the tile itself shows.
 */
object TaskerLauncher {

    const val TASKER_EXTRA_BUNDLE = "com.twofortyfouram.locale.intent.extra.BUNDLE"
    const val TASKER_EXTRA_STRING_BLURB = "com.twofortyfouram.locale.intent.extra.BLURB"
    const val TASKER_EXTRA_BUNDLE_SWITCH = "tasker_extra_bundle_switch"
    const val TASKER_EXTRA_BUNDLE_GUID = "tasker_extra_bundle_guid"
    const val TASKER_DEFAULT_GUID = "Default"

    /**
     * Whether the tunnel is up. The tile prefs ("lite_tile") used to
     * be the only source — but a service that stops without updating
     * them left Start doing nothing and Switch pointing the wrong
     * way. The service's own broadcast flag is the truth now (1.0.7,
     * U-18): the tunnel being up always implies a broadcast ran
     * (startTunnel broadcasts), so a false flag means the tunnel is
     * down — no prefs fallback, or the stale flags would win again.
     */
    fun isRunning(context: Context): Boolean = LiteVpnService.tunnelRunning

    /** Starts the profile [guid] names, or the selected one for a null or default guid; false when nothing starts. */
    // 1.0.7 (D-1): suspend — the DataStore reads used to runBlocking
    // on the caller's thread (the Tasker receiver's ~10 s onReceive
    // budget, and the shortcut activities' main thread).
    suspend fun start(context: Context, guid: String?): Boolean {
        val store = SettingsStore(context)
        val repo = ProfileRepository(context)
        val (rootMode, testUrl, killSwitch) =
            Triple(store.rootModeNow(), store.testUrlNow(), store.killSwitchNow())
        // No VPN permission yet → the app owns that flow (root mode needs none).
        // 1.0.20 (audit): opening the app used to lose a NAMED profile
        // — MainActivity connected the selected one instead. Carry the
        // guid along so the app connects the task's profile.
        if (!rootMode && VpnService.prepare(context) != null) {
            openApp(context, guid)
            return false
        }
        val profiles = repo.loadProfiles()
        // 1.0.1.2 (#105): a task naming a profile that was deleted used
        // to do nothing at all. Fall back to the selected profile
        // (the Default path) and log why — the automation keeps
        // working instead of silently failing.
        val named = if (guid != null && guid != TASKER_DEFAULT_GUID) {
            profiles.firstOrNull { it.id == guid }.also {
                if (it == null) AppLog.w(
                    "TaskerLauncher",
                    "Tasker profile $guid is gone; using the selected profile",
                )
            }
        } else {
            null
        }
        val intent: Intent = if (named != null) {
            val profile = named
            Intent(context, LiteVpnService::class.java).apply {
                action = LiteVpnService.ACTION_START
                putExtra(LiteVpnService.EXTRA_LINK, profile.link)
                if (profile.isAether) putExtra(LiteVpnService.EXTRA_AETHER, true)
                putExtra(LiteVpnService.EXTRA_TEST_URL, testUrl)
                putExtra(LiteVpnService.EXTRA_KILL_SWITCH, killSwitch)
            }
        } else {
            val selectedId = store.selectedProfileIdNow()
            // 3.2.16 (#50): a selected chain/Auto entry connects as
            // itself instead of falling back to the fastest five.
            StartIntent.build(context, selectedId)
                ?: Intent(context, LiteVpnService::class.java).apply {
                    action = LiteVpnService.ACTION_START
                    val candidates = profiles.filter { it.lastPingMs > 0 }
                        .sortedBy { it.lastPingMs }.take(5).map { it.link }
                    if (candidates.isNotEmpty()) {
                        putStringArrayListExtra(LiteVpnService.EXTRA_CANDIDATES, ArrayList(candidates))
                    } else {
                        profiles.firstOrNull()?.let {
                            putExtra(LiteVpnService.EXTRA_LINK, it.link)
                            if (it.isAether) putExtra(LiteVpnService.EXTRA_AETHER, true)
                        } ?: run { openApp(context); return false }
                    }
                    putExtra(LiteVpnService.EXTRA_TEST_URL, testUrl)
                    putExtra(LiteVpnService.EXTRA_KILL_SWITCH, killSwitch)
                }
        }
        return try {
            context.startForegroundService(intent)
            true
        } catch (_: Exception) {
            openApp(context)
            false
        }
    }

    fun stop(context: Context) {
        try {
            context.startService(
                Intent(context, LiteVpnService::class.java).setAction(LiteVpnService.ACTION_STOP)
            )
        } catch (_: Exception) {
        }
    }

    private fun openApp(context: Context, guid: String? = null) {
        try {
            val intent = Intent(context, MainActivity::class.java).apply {
                putExtra("lite_action", "connect")
                // 1.0.20 (audit): a Tasker task naming a profile keeps
                // its target through the VPN-permission detour.
                if (guid != null && guid != TASKER_DEFAULT_GUID) {
                    putExtra("lite_profile_id", guid)
                }
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            context.startActivity(intent)
        } catch (_: Exception) {
        }
    }
}
