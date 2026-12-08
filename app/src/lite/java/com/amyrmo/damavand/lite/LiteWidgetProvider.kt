package com.amyrmo.damavand.lite

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import androidx.compose.ui.graphics.toArgb

/**
 * Home-screen widget (3.2.0, PattNG): status + speeds, connect /
 * disconnect buttons. Connect opens the app (it owns the VPN
 * permission flow); disconnect stops the service directly. The widget
 * refreshes on every service status broadcast.
 */
class LiteWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        manager: AppWidgetManager,
        ids: IntArray
    ) {
        ids.forEach { updateWidget(context, manager, it, null) }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action == LiteVpnService.ACTION_STATUS) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(
                ComponentName(context, LiteWidgetProvider::class.java)
            )
            ids.forEach { updateWidget(context, manager, it, intent) }
        }
    }

    private fun updateWidget(
        context: Context,
        manager: AppWidgetManager,
        id: Int,
        status: Intent?
    ) {
        val views = RemoteViews(context.packageName, R.layout.lite_widget)
        val state = status?.getStringExtra("state")
        // 1.0.1.2 (#104): onUpdate arrives with no status (e.g. the
        // widget was just added while the VPN is connected) — fall back
        // to the persisted tile state instead of showing "Disconnected".
        // 1.0.20 (audit): that fallback lied after a process kill —
        // the prefs still said "connected" while the service was dead.
        // Trust them only while the service is actually running.
        val tile = context.getSharedPreferences("lite_tile", Context.MODE_PRIVATE)
        val serviceAlive = LiteVpnService.tunnelRunning
        val connected = state == LiteVpnService.STATE_CONNECTED ||
            (state == null && serviceAlive && tile.getBoolean("connected", false))
        val connecting = state == LiteVpnService.STATE_CONNECTING ||
            (state == null && serviceAlive && tile.getBoolean("connecting", false))
        // 1.0.20 (audit): the connect button was hardcoded Damavand
        // Red — paint it with the picked palette accent instead. The
        // id is mirrored into these prefs by LiteViewModel, so the
        // widget reads it synchronously — no runBlocking DataStore
        // read on the widget's main thread.
        runCatching {
            val paletteId = tile.getString("accent_palette", null)
            val palette = paletteId?.let { com.amyrmo.damavand.lite.ui.theme.AccentPalettes.byId(it) }
            val accent = palette?.accent ?: androidx.compose.ui.graphics.Color(0xFFE5322D)
            val onAccent = palette?.onAccent ?: androidx.compose.ui.graphics.Color.White
            views.setColorStateList(
                R.id.widget_connect,
                "setBackgroundTintList",
                android.content.res.ColorStateList.valueOf(accent.toArgb())
            )
            views.setTextColor(R.id.widget_connect, onAccent.toArgb())
        }
        views.setTextViewText(
            R.id.widget_status,
            when {
                // 1.0.20 (audit): the widget never showed WHICH
                // server was connected — show the live exit name
                // the service broadcasts, so a silent fallback is
                // visible at the surface the user tapped.
                connected -> status?.getStringExtra("profileName")
                    ?.takeIf { it.isNotBlank() }
                    ?: context.getString(R.string.widget_connected)
                connecting -> context.getString(R.string.widget_connecting)
                else -> context.getString(R.string.widget_disconnected)
            }
        )
        // 1.0.20 (audit): Connect and Disconnect were both always
        // shown — tapping Connect while connected silently tore
        // the live session down and reconnected to the selected
        // profile. Show only the action that applies (the VM's
        // CONNECTED guard is the backstop).
        views.setViewVisibility(
            R.id.widget_connect,
            if (connected || connecting) android.view.View.GONE else android.view.View.VISIBLE
        )
        views.setViewVisibility(
            R.id.widget_disconnect,
            if (connected || connecting) android.view.View.VISIBLE else android.view.View.GONE
        )
        val down = status?.getLongExtra("downSpeed", 0L) ?: 0L
        val up = status?.getLongExtra("upSpeed", 0L) ?: 0L
        views.setTextViewText(
            R.id.widget_speed,
            if (connected) {
                "↓ ${LiteVpnService.formatBytes(down)}/s  ↑ ${LiteVpnService.formatBytes(up)}/s"
            } else {
                status?.getStringExtra("detail") ?: context.getString(R.string.app_name)
            }
        )

        val connectIntent = Intent(context, MainActivity::class.java).apply {
            putExtra("lite_action", "connect")
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        views.setOnClickPendingIntent(
            R.id.widget_connect,
            PendingIntent.getActivity(
                context, 0, connectIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        )
        val stopIntent = Intent(context, LiteVpnService::class.java).apply {
            action = LiteVpnService.ACTION_STOP
        }
        views.setOnClickPendingIntent(
            R.id.widget_disconnect,
            PendingIntent.getService(
                context, 1, stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        )
        manager.updateAppWidget(id, views)
    }
}
