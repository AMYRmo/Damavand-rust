package com.amyrmo.damavand.lite

import android.content.Context
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * WebDAV backup/restore (Wave B 1.0.31, low priority): the JSON
 * backup bundle ([BackupManager.exportJson]) uploaded to / downloaded
 * from a user-configured WebDAV server, plus a file listing.
 *
 * - The server is configured in Settings (URL + username/password,
 *   stored in the same DataStore as the SOCKS password — the app's
 *   existing credential storage; never hardcoded, never logged).
 * - The URL may be a folder (`https://host/dav/backup/`) or a full
 *   file URL (`https://host/dav/backup/damavand-lite-backup.json`);
 *   a folder gets the default file name appended.
 * - Upload is PUT, download is GET, listing is PROPFIND (Depth: 1);
 *   a server without PROPFIND just yields an empty list.
 * - Auth is Basic (RFC 7617). Credentials and any userinfo in the
 *   URL are never written to the log; only the host and the HTTP
 *   status are.
 * - Downloads are capped at 17 MB (the zip-import cap is 16 MB) and
 *   are restored through the same sniff as a file import (zip magic
 *   → [BackupManager.importZip], else [BackupManager.importJson]).
 * - This client uses plain HttpURLConnection on the default route
 *   (direct, not through the tunnel): a backup server is usually
 *   reachable directly, and routing it through the tunnel would
 *   need the tunnel up at backup time.
 */
object WebDavBackup {

    const val DEFAULT_FILE_NAME = "damavand-lite-backup.json"

    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 30_000
    private const val MAX_DOWNLOAD_BYTES = 17 * 1024 * 1024L

    data class Config(val url: String, val user: String, val pass: String) {
        val isConfigured: Boolean get() = url.isNotBlank()
    }

    /** The file URL a [Config] resolves to: a folder URL gets the
     * default file name; a URL already naming a file is used as-is.
     * Only credential-safe HTTPS URLs without userinfo are accepted. */
    fun fileUrl(config: Config): String? {
        val raw = config.url.trim()
        if (raw.isEmpty()) return null
        val parsed = runCatching { java.net.URI(raw) }.getOrNull() ?: return null
        if (parsed.scheme?.equals("https", ignoreCase = true) != true || parsed.host.isNullOrBlank()) return null
        if (parsed.rawUserInfo != null || parsed.rawQuery != null || parsed.rawFragment != null) return null
        val url = runCatching { URL(raw) }.getOrNull() ?: return null
        val path = url.path
        if (path.endsWith(".json", ignoreCase = true) || path.endsWith(".zip", ignoreCase = true)) return raw
        return raw.trimEnd('/') + "/" + DEFAULT_FILE_NAME
    }

    /** The folder URL a PROPFIND lists: the file URL's parent, or
     * the configured URL itself when it is a folder. */
    fun folderUrl(config: Config): String? {
        val file = fileUrl(config) ?: return null
        return file.substringBeforeLast('/', "")
            .takeIf { it.isNotEmpty() }?.let { "$it/" }
            ?: config.url.trim().trimEnd('/') + "/"
    }

    private fun open(url: String, method: String, config: Config): HttpURLConnection? {
        return try {
            val conn = URL(url).openConnection() as HttpURLConnection
            setMethod(conn, method)
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = READ_TIMEOUT_MS
            // Never forward Basic credentials to a redirect target.
            // The user can configure the final HTTPS URL directly.
            conn.instanceFollowRedirects = false
            if (config.user.isNotEmpty()) {
                val creds = "${config.user}:${config.pass}"
                val encoded = Base64.encodeToString(
                    creds.toByteArray(Charsets.UTF_8), Base64.NO_WRAP,
                )
                conn.setRequestProperty("Authorization", "Basic $encoded")
            }
            conn
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Review fix: HttpURLConnection.setRequestMethod only accepts the
     * RFC 7231 verbs and throws ProtocolException for "PROPFIND", so
     * the listing silently always came back empty. For a WebDAV verb
     * the protected `method` field (public SDK API, not a hidden one)
     * is set directly; Android's HttpURLConnection implementation
     * sends whatever that field holds.
     */
    private fun setMethod(conn: HttpURLConnection, method: String) {
        try {
            conn.requestMethod = method
        } catch (e: java.net.ProtocolException) {
            val field = HttpURLConnection::class.java.getDeclaredField("method")
            field.isAccessible = true
            field.set(conn, method)
        }
    }

    /** PUT the backup bytes to the configured file. True only on a
     * 2xx answer. */
    fun upload(config: Config, bytes: ByteArray): Boolean {
        val target = fileUrl(config) ?: return false
        val conn = open(target, "PUT", config) ?: return false
        return try {
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setFixedLengthStreamingMode(bytes.size)
            conn.outputStream.use { it.write(bytes) }
            conn.responseCode in 200..299
        } catch (_: Exception) {
            false
        } finally {
            conn.disconnect()
        }
    }

    /** GET the backup file. Null when the server did not answer 200
     * or the body exceeds the cap. */
    fun download(config: Config): ByteArray? {
        val target = fileUrl(config) ?: return null
        val conn = open(target, "GET", config) ?: return null
        return try {
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return null
            val out = ByteArrayOutputStream()
            val buf = ByteArray(32 * 1024)
            var total = 0L
            conn.inputStream.use { stream ->
                while (true) {
                    val n = stream.read(buf)
                    if (n == -1) break
                    total += n
                    if (total > MAX_DOWNLOAD_BYTES) return null
                    out.write(buf, 0, n)
                }
            }
            out.toByteArray()
        } catch (_: Exception) {
            null
        } finally {
            conn.disconnect()
        }
    }

    /** List the files in the configured folder (PROPFIND, Depth 1).
     * Returns file names (last path segment, URL-decoded); empty on
     * any failure, including a server without PROPFIND support. */
    fun list(config: Config): List<String> {
        val target = folderUrl(config) ?: return emptyList()
        val conn = open(target, "PROPFIND", config) ?: return emptyList()
        return try {
            conn.setRequestProperty("Depth", "1")
            conn.setRequestProperty("Content-Type", "application/xml")
            if (conn.responseCode !in 200..299) return emptyList()
            val body = conn.inputStream.use { HttpFetch.readTextCapped(it, 1024 * 1024) }
                ?: return emptyList()
            // Minimal PROPFIND parsing: every <D:href> / <d:href> is
            // one entry; the folder itself (equal to the target path)
            // is dropped, the rest are shown by file name.
            val hrefs = Regex("<(?:[A-Za-z]+:)?href>([^<]+)</(?:[A-Za-z]+:)?href>")
                .findAll(body)
                .map { it.groupValues[1].trim() }
                .map { runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrNull() ?: it }
                .map { it.trimEnd('/') }
                .filter { it.isNotEmpty() }
                .toList()
            val selfPath = runCatching { URL(target).path.trimEnd('/') }.getOrNull().orEmpty()
            hrefs.mapNotNull { href ->
                val path = runCatching { URL(URL(target), href).path.trimEnd('/') }.getOrNull()
                    ?: href
                if (path == selfPath) null else path.substringAfterLast('/')
            }.filter { it.isNotEmpty() }.distinct()
        } catch (_: Exception) {
            emptyList()
        } finally {
            conn.disconnect()
        }
    }

    /** Read the configured target from SettingsStore. */
    suspend fun loadConfig(context: Context): Config {
        val store = SettingsStore(context)
        return Config(
            url = runCatching { store.webdavUrlNow() }.getOrDefault(""),
            user = runCatching { store.webdavUserNow() }.getOrDefault(""),
            pass = runCatching { store.webdavPassNow() }.getOrDefault(""),
        )
    }
}
