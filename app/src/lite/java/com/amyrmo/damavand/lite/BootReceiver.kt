package com.amyrmo.damavand.lite

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.runBlocking

/**
 * Boot auto-start (3.2.0, PattNG): after a reboot, reconnect the last
 * selected profile/chain — only when the user enabled it in Settings.
 * The VPN permission persists across reboots once granted; if it was
 * never granted the service fails gracefully (no tun, no crash).
 *
 * 3.2.16 (#50): the selection is resolved by StartIntent, so a
 * selected chain or Auto entry now reconnects as itself (BootReceiver
 * used to handle `chain:` but not `auto:`, so Auto + boot did
 * nothing). 3.2.16 (#51): when boot auto-start is OFF, the persisted
 * tile state is reset here — otherwise the tile still showed
 * "connected" after a reboot while no tunnel existed, and a tap
 * could never connect again.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        // 1.0.20: on direct-boot devices only LOCKED_BOOT_COMPLETED
        // fires before first unlock — BOOT_COMPLETED alone left
        // auto-start waiting until unlock. QUICKBOOT_POWERON covers
        // the fast-boot path on some devices.
        if (intent.action != Intent.ACTION_BOOT_COMPLETED &&
            intent.action != Intent.ACTION_LOCKED_BOOT_COMPLETED &&
            intent.action != "android.intent.action.QUICKBOOT_POWERON" &&
            // Audit (#101): an app update stops the running VPN and
            // nothing restarted it — handle the replace broadcast too
            // (the manifest still needs the MY_PACKAGE_REPLACED
            // action added; see report).
            intent.action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) return
        // 1.0.7 (B-12/D-1): no runBlocking on the receiver thread —
        // onReceive has a ~10 s ANR budget and the DataStore reads
        // below can block it. goAsync() + a worker thread instead.
        val pending = goAsync()
        // Audit (#99): on LOCKED_BOOT_COMPLETED the device is still
        // locked and everything this receiver needs lives in
        // credential-encrypted storage. Use the device-protected
        // context for the attempt, so the start is at least tried
        // with the right context — a full fix needs the DataStore
        // and profile files moved to device-protected storage (see
        // report); until then auto-start still effectively waits
        // for BOOT_COMPLETED after unlock.
        val workContext = if (intent.action == Intent.ACTION_LOCKED_BOOT_COMPLETED) {
            runCatching { context.createDeviceProtectedStorageContext() }.getOrNull() ?: context
        } else {
            context
        }
        Thread({
            try {
                runBlocking {
                    val store = SettingsStore(workContext)
                    // No tunnel after this reboot (auto-start off, no selection
                    // left, or the selection no longer resolves): the tile and
                    // shortcuts must not keep showing the pre-reboot
                    // "connected" state (issue #85). Every early return below
                    // resets it first.
                    val selected = if (store.autoStartBootNow()) store.selectedProfileIdNow() else null
                    val svc = selected?.let { StartIntent.build(workContext, it) }
                    if (svc == null) {
                        resetTile(context)
                        return@runBlocking
                    }
                    try {
                        workContext.startForegroundService(svc)
                    } catch (e: Exception) {
                        // Audit (#100): log boot failures — a silent
                        // never-firing auto-start was undiagnosable.
                        AppLog.w("Boot", "auto-start failed: ${e.message}")
                        resetTile(context)
                    }
                }
            } catch (e: Exception) {
                // Audit (#100).
                AppLog.w("Boot", "boot auto-start failed: ${e.message}")
                resetTile(context)
            } finally {
                pending.finish()
            }
        }, "lite-boot").start()
    }

    private fun resetTile(context: Context) {
        try {
            context.getSharedPreferences("lite_tile", Context.MODE_PRIVATE)
                .edit().putBoolean("connected", false)
                .putBoolean("connecting", false).apply()
        } catch (_: Exception) {
        }
    }
}
