package com.amyrmo.damavand.lite.ui

import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.amyrmo.damavand.lite.AppLog
import com.amyrmo.damavand.lite.MainActivity
import com.amyrmo.damavand.lite.ProfileRepository
import com.amyrmo.damavand.lite.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Deep links (3.2.11, PattNG ui/UrlSchemeActivity): the app opens for
 * shared text and for damavandlite:// links.
 *
 * - ACTION_SEND with text/plain shares a config link (or a subscription
 *   URL) into the app.
 * - damavandlite://install-config?url=<link> installs one config;
 *   damavandlite://install-sub?url=<sub-url> adds a subscription.
 * The text is URL-decoded, the fragment is appended when the link has
 * none of its own, and the import reports success or failure with a
 * toast before the main screen opens.
 *
 * Lite adaptations: the import goes through ProfileRepository —
 * addSingleLinks for configs (a "{" body is wrapped as custom://,
 * the way the file import does it) and addSubscription for subs —
 * and the activity is a plain ComponentActivity, not a Compose one.
 */
class UrlSchemeActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            // 1.0.1.2 (#92): a .dmv file opened from a file manager
            // (scheme content/file, not a damavand:// deep link).
            val data = intent.data
            if (intent.action == Intent.ACTION_VIEW &&
                (data?.scheme == "content" || data?.scheme == "file")
            ) {
                importFile(data)
                return
            }
            // The import runs first and the main screen opens after it:
            // finishing here would cancel the import with the activity.
            // The translucent theme keeps this activity invisible meanwhile.
            val (text, isSub) = intent.let {
                when {
                    it.action == Intent.ACTION_SEND && "text/plain" == it.type ->
                        it.getStringExtra(Intent.EXTRA_TEXT) to false
                    it.action == Intent.ACTION_VIEW && it.data?.host == "install-config" ->
                        it.data?.getQueryParameter("url") to false
                    it.action == Intent.ACTION_VIEW && it.data?.host == "install-sub" ->
                        it.data?.getQueryParameter("url") to true
                    else -> null to false
                }
            }
            val fragment = intent.data?.fragment
            if (text.isNullOrEmpty()) {
                toastFailure()
                openMain()
                return
            }
            parseUri(text, fragment, isSub)
        } catch (e: Exception) {
            AppLog.w("UrlScheme", "error processing URL scheme: ${e.message}")
            // Audit (#95): a failed import used to open Main silently
            // with no failure toast.
            toastFailure()
            openMain()
        }
    }

    private fun openMain() {
        startActivity(Intent(this, MainActivity::class.java))
        finish()
    }

    private fun parseUri(uriString: String?, fragment: String?, isSub: Boolean = false) {
        if (uriString.isNullOrEmpty()) {
            return
        }
        // 1.0.20: never log the full URI — it holds config links
        // (UUIDs/passwords) that land in logcat and the Logs tab.
        // Scheme + host only.
        runCatching {
            val u = android.net.Uri.parse(uriString)
            AppLog.i("UrlScheme", "${u.scheme}://${u.host ?: ""}")
        }

        // getQueryParameter() has already decoded a deep link's url, and
        // shared text is not URL-encoded. Decoding again turned every '+'
        // of a base64 link (vmess://, ss://) into a space and threw on a
        // literal '%' — so only decode text that is still fully encoded
        // ("vless%3A%2F%2F…"), and only the %XX escapes, never '+'.
        // Audit (#95): URLDecoder is form-decoding; a bare base64 blob
        // was corrupted to spaces before parsing.
        var decodedUrl = if ("://" in uriString) uriString else percentDecodeOnly(uriString)
        val uri = Uri.parse(decodedUrl)
        if (uri != null) {
            // Audit (#98): the fragment is percent-encoded, and never
            // appended to an install-sub URL (it became part of the
            // stored subscription URL).
            if (uri.fragment.isNullOrEmpty() && !fragment.isNullOrEmpty() && !isSub) {
                decodedUrl += "#" + java.net.URLEncoder.encode(fragment, "UTF-8").replace("+", "%20")
            }
            // Audit (#96): an exported deep link / shared text used to
            // import (and network-fetch) immediately with no user
            // confirmation — a malicious page could plant configs.
            showImportConfirmation(isBackupText(decodedUrl)) {
                lifecycleScope.launch(Dispatchers.IO) {
                    val repo = ProfileRepository(applicationContext)
                    val ok = if (isSub) {
                        repo.addSubscription(decodedUrl) is ProfileRepository.FetchResult.Ok
                    } else if (isBackupText(decodedUrl)) {
                        // Audit (#97): a backup JSON shared as text
                        // restores like the same file opened from a
                        // file manager, instead of being misrouted to
                        // the custom-link path.
                        com.amyrmo.damavand.lite.BackupManager.importJson(
                            applicationContext, decodedUrl.trim()
                        )
                    } else {
                        val normalized = normalize(decodedUrl)
                        when (repo.addSingleLinks(normalized)) {
                            is ProfileRepository.FetchResult.Ok -> true
                            else -> {
                                // A shared subscription URL arrives as plain text too.
                                val trimmed = decodedUrl.trim()
                                (trimmed.startsWith("http://") || trimmed.startsWith("https://")) &&
                                    repo.addSubscription(trimmed) is ProfileRepository.FetchResult.Ok
                            }
                        }
                    }
                    withContext(Dispatchers.Main) {
                        Toast.makeText(
                            this@UrlSchemeActivity,
                            getString(
                                if (ok) R.string.import_subscription_success
                                else R.string.import_subscription_failure
                            ),
                            Toast.LENGTH_SHORT
                        ).show()
                        openMain()
                    }
                }
            }
        }
    }

    /** Percent-decode %XX escapes only — '+' stays literal (audit #95). */
    private fun percentDecodeOnly(text: String): String {
        val out = StringBuilder()
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '%' && i + 2 < text.length &&
                Character.digit(text[i + 1], 16) >= 0 && Character.digit(text[i + 2], 16) >= 0
            ) {
                out.append((Character.digit(text[i + 1], 16) * 16 +
                    Character.digit(text[i + 2], 16)).toChar())
                i += 3
            } else {
                out.append(c)
                i++
            }
        }
        return out.toString()
    }

    /** True when the text is a Lite backup bundle (same check as importFile). */
    private fun isBackupText(text: String): Boolean {
        val trimmed = text.trim()
        if (!trimmed.startsWith("{")) return false
        return try {
            val obj = org.json.JSONObject(trimmed)
            obj.optInt("version", 0) >= 1 &&
                (obj.optJSONArray("profiles") != null || obj.optJSONArray("subscriptions") != null)
        } catch (_: Exception) {
            false
        }
    }

    /** Audit (#96): confirm before any import from outside the app. */
    private fun showImportConfirmation(isBackup: Boolean, onConfirm: () -> Unit) {
        AlertDialog.Builder(this)
            .setTitle(R.string.import_confirm_title)
            .setMessage(
                if (isBackup) R.string.import_confirm_backup_message
                else R.string.import_confirm_message
            )
            .setPositiveButton(R.string.dialog_ok) { _, _ -> onConfirm() }
            .setNegativeButton(R.string.action_cancel) { _, _ ->
                toastFailure()
                openMain()
            }
            .setOnCancelListener {
                toastFailure()
                openMain()
            }
            .show()
    }

    /**
     * A .dmv file (1.0.1.2, #92): a Lite backup bundle, or plain link
     * text — one config per line, or a single raw DMcore JSON config.
     */
    private fun importFile(uri: Uri?) {
        if (uri == null) {
            toastFailure()
            openMain()
            return
        }
        lifecycleScope.launch(Dispatchers.IO) {
            // 1.0.7 (C-20): a .dmv file is capped at 10 MB — never
            // readText() an unbounded file into memory.
            val text = try {
                contentResolver.openInputStream(uri)?.use {
                    com.amyrmo.damavand.lite.HttpFetch.readTextCapped(it, 10 * 1024 * 1024)
                }
            } catch (_: Exception) {
                null
            }
            val ok = if (text.isNullOrBlank()) {
                false
            } else {
                val trimmed = text.trim()
                // 1.0.20: a raw DMcore JSON config holding "version"
                // + a "profiles"/"subscriptions" key used to be
                // misdetected as a backup and "successfully" import
                // nothing — require real JSON arrays.
                val isBackup = try {
                    val obj = org.json.JSONObject(trimmed)
                    obj.optInt("version", 0) >= 1 &&
                        (obj.optJSONArray("profiles") != null || obj.optJSONArray("subscriptions") != null)
                } catch (_: Exception) {
                    false
                }
                if (isBackup) {
                    // Audit (#96): a backup restore from a file also
                    // confirms — it replaces all current data. The
                    // dialog runs on the main thread; the import runs
                    // after it.
                    val confirmed = withContext(Dispatchers.Main) {
                        kotlinx.coroutines.suspendCancellableCoroutine<Boolean> { cont ->
                            AlertDialog.Builder(this@UrlSchemeActivity)
                                .setTitle(R.string.import_confirm_title)
                                .setMessage(R.string.import_confirm_backup_message)
                                .setPositiveButton(R.string.dialog_ok) { _, _ -> cont.resume(true, null) }
                                .setNegativeButton(R.string.action_cancel) { _, _ -> cont.resume(false, null) }
                                .setOnCancelListener { cont.resume(false, null) }
                                .show()
                        }
                    }
                    if (!confirmed) false else {
                        com.amyrmo.damavand.lite.BackupManager.importJson(applicationContext, trimmed)
                    }
                } else {
                    val repo = ProfileRepository(applicationContext)
                    repo.addSingleLinks(normalize(trimmed)) is ProfileRepository.FetchResult.Ok
                }
            }
            withContext(Dispatchers.Main) {
                Toast.makeText(
                    this@UrlSchemeActivity,
                    getString(
                        if (ok) R.string.import_subscription_success
                        else R.string.import_subscription_failure
                    ),
                    Toast.LENGTH_SHORT
                ).show()
                openMain()
            }
        }
    }

    /** A "{" body is a raw custom config: wrap it as custom://, the way the file import does. */
    private fun normalize(text: String): String {
        val trimmed = text.trim()
        if (!trimmed.startsWith("{")) return trimmed
        val b64 = android.util.Base64.encodeToString(
            trimmed.toByteArray(Charsets.UTF_8),
            android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP
        )
        return "custom://$b64"
    }

    private fun toastFailure() {
        Toast.makeText(this, getString(R.string.import_subscription_failure), Toast.LENGTH_SHORT).show()
    }
}
