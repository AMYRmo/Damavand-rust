package com.amyrmo.damavand.lite

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import com.amyrmo.damavand.lite.ui.theme.LiteFormat
import kotlinx.coroutines.runBlocking
import java.util.Locale

/**
 * App language (3.2.0): automatic Persian/English selection.
 * Stored choice is "auto" (system language), "fa" or "en".
 * "auto" resolves to fa only when the phone language is Persian;
 * anything else falls back to English.
 */
object LocaleHelper {

    /** The resolved language ("fa"/"en") the UI was last wrapped with. */
    @Volatile
    private var currentLanguage: String? = null

    fun resolveLanguage(stored: String): String {
        if (stored == "fa" || stored == "en") return stored
        // "auto" follows the PHONE language. Not Locale.getDefault():
        // wrap() overwrites that with the last forced choice, so going
        // back to Auto kept the old language until the process died.
        // Audit (#94): an empty locale list used to throw here.
        val locales = Resources.getSystem().configuration.locales
        if (locales.size() == 0) return "en"
        val system = locales[0]
        return if (system.language == "fa") "fa" else "en"
    }

    /** Wrap [base] with the resolved locale; also sets the default
     *  locale and the digit style used by [LiteFormat]. */
    fun wrap(base: Context, language: String): Context {
        currentLanguage = language
        val locale = Locale(language)
        Locale.setDefault(locale)
        LiteFormat.persianDigits = language == "fa"
        val config = Configuration(base.resources.configuration)
        config.setLocale(locale)
        return base.createConfigurationContext(config)
    }

    /**
     * The application context in the in-app language, for text resolved
     * outside the Activity (the ViewModel's status/error text, the VPN
     * service's status and notification text). Those used the plain
     * application context, so they followed the system language.
     */
    fun localized(base: Context): Context {
        // Audit (#93): in a process started without an Activity
        // (boot, tile, service), the stored choice was ignored and
        // the system language was cached for the process lifetime.
        // LiteApp already loaded the stored choice once at process
        // start — consult it first.
        val language = currentLanguage
            ?: resolveLanguage(
                if (LiteApp.startupLoaded) LiteApp.startupLanguage else storedLanguage(base)
            ).also { currentLanguage = it }
        // 1.0.20: the cached Context went stale after a font-scale /
        // night-mode change (service/notification strings kept the old
        // configuration) — build a fresh one each call; it is cheap.
        val app = base.applicationContext ?: base
        val config = Configuration(app.resources.configuration)
        config.setLocale(Locale(language))
        return app.createConfigurationContext(config)
    }

    /** The stored choice, for a process started without the Activity (boot, tile). */
    private fun storedLanguage(context: Context): String = try {
        // 1.0.20: runBlocking on the main thread blocked the UI for
        // a DataStore read — on main, fall back to "auto" (the
        // Activity pre-warms currentLanguage off the main thread).
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) "auto"
        else runBlocking { SettingsStore(context).languageNow() }
    } catch (_: Exception) {
        "auto"
    }
}
