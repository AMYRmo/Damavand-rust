package com.amyrmo.damavand.lite

import android.app.Application
import android.util.Log
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Lite application — deliberately does almost nothing at launch.
 *
 * 2.0.0 (full rewrite): the 1.1.x builds died on launch twice with a
 * black screen and no UI. The launch path now contains NO native-code
 * loading at all: the DMcore core (libxray_ffi) is loaded lazily on the first
 * connect / ping test, via DMcoreController.start(). A broken native lib
 * can therefore never kill the launch — it can only fail a connect
 * attempt, with a readable error. The only work done here is installing
 * the global crash handler (which writes crash-<time>.txt) and handing
 * the application context to the controller for that lazy init.
 */
class LiteApp : Application() {

    companion object {
        /**
         * 1.0.7 (D-1): the process-start settings, read ONCE in
         * onCreate (one DataStore read) and cached here, so
         * MainActivity.attachBaseContext — which runs on every
         * activity creation, including rotations — never blocks on
         * the DataStore. Defaults apply until the read lands.
         */
        @Volatile var startupLanguage: String = "auto"
        @Volatile var startupThemeMode: String = "system"
        @Volatile var startupDynamicColor: Boolean = false
        @Volatile var startupLoaded: Boolean = false
    }

    override fun onCreate() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                val text = "thread=${thread.name}\n${sw}\n"
                runCatching { File(filesDir, "crash-$stamp.txt").writeText(text) }
                runCatching {
                    val ext = getExternalFilesDir(null)
                    if (ext != null) File(ext, "crash-$stamp.txt").writeText(text)
                }
                Log.e("LiteCrash", text)
            } catch (_: Throwable) {
                // Never let the reporter itself crash.
            }
            previous?.uncaughtException(thread, throwable)
        }
        super.onCreate()
        // 1.0.33 (crash logging): the in-memory log dies with the
        // process, so persist it — init first, before anything logs.
        AppLog.init(this)
        // Context only — no native code is touched here (see class doc).
        DMcoreController.setAppContext(this)
        // 1.0.1.2 (#113): the digit style used to be set only by the
        // Activity (LocaleHelper.wrap) — when the service ran without
        // it (tile, Tasker, boot, process restart) the notification
        // digits stayed Persian even in the English UI. Initialise it
        // from the persisted language here, at process start.
        // 1.0.7 (D-1): one DataStore read for language + theme +
        // dynamic color (was: this read here, plus three more in
        // MainActivity.attachBaseContext on every activity creation).
        runCatching {
            val (stored, theme, dynamic) =
                kotlinx.coroutines.runBlocking { SettingsStore(this@LiteApp).startupNow() }
            startupLanguage = stored
            startupThemeMode = theme
            startupDynamicColor = dynamic
            startupLoaded = true
            com.amyrmo.damavand.lite.ui.theme.LiteFormat.persianDigits =
                LocaleHelper.resolveLanguage(stored) == "fa"
        }
        // 1.0.1.2 (#85): the service runs in this same process, so if
        // the process is starting fresh the service cannot be running —
        // a low-memory kill or crash may have left a stale
        // "connected" tile/shortcut state behind. Reset it here; the
        // service re-asserts the true state via broadcastStatus() as
        // soon as it starts a tunnel.
        runCatching {
            getSharedPreferences("lite_tile", MODE_PRIVATE)
                .edit().putBoolean("connected", false)
                .putBoolean("connecting", false).apply()
        }
    }
}
