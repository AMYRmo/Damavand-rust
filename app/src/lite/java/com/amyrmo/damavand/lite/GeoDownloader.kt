package com.amyrmo.damavand.lite

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Geo data (geoip.dat + geosite.dat).
 *
 * 3.2.20: the official v2fly files are NOT bundled in the APK any
 * more — they were 26 MB inside it, and the app copied them into the
 * Xray asset directory on first use, so they sat on the phone twice.
 * They download on demand instead (Settings → Geo, or the update
 * path below), from jsDelivr first and GitHub second, checksum-
 * verified. Connecting is never blocked on geo: when geo is Missing
 * the core runs the minimal config (no geo rules); when Ready, the
 * config gains the geo-based rule.
 *
 * Download sources (v2fly):
 * - geoip.dat: https://github.com/v2fly/geoip/releases/latest/download/geoip.dat
 * - geosite.dat: https://github.com/v2fly/domain-list-community/releases/latest/download/dlc.dat
 *   (dlc.dat IS the geosite.dat file, renamed on save)
 */
class GeoDownloader(private val context: Context) {

    sealed interface State {
        data object Missing : State
        data class Downloading(val percent: Int) : State
        data class Ready(val version: String) : State
        data class Error(val reason: String, val wasReady: Boolean) : State
    }

    @Serializable
    private data class Meta(
        val version: String,
        val downloadedAt: Long,
        // 1.0.1.18 (M11): expected sizes — a truncated file left by an
        // interrupted swap must not report Ready. Defaults 0, so metas
        // written before 1.0.1.18 still load (size check skipped).
        val geoipSize: Long = 0,
        val geositeSize: Long = 0,
    )

    private val _state = MutableStateFlow<State>(State.Missing)
    val state: StateFlow<State> = _state.asStateFlow()

    private val json = Json { ignoreUnknownKeys = true }
    private val geoDir: File get() = File(context.filesDir, "assets")
    private val geoipFile: File get() = File(geoDir, "geoip.dat")
    private val geositeFile: File get() = File(geoDir, "geosite.dat")
    private val metaFile: File get() = File(context.filesDir, "geo-meta.json")

    @Volatile
    private var cancelRequested = false

    /** 1.0.4 (C-13): serialises the swap sections of concurrent downloads. */
    private val downloadLock = Any()

    fun cancel() {
        cancelRequested = true
    }

    /**
     * Import a user-supplied geo file (3.2.0, PattNG): copies the picked
     * file over geoip.dat / geosite.dat in the geo dir and marks the set
     * as custom. The other file (bundled or downloaded) stays as-is.
     */
    fun importFile(uri: android.net.Uri, kind: String): Boolean {
        return try {
            val target = when (kind) {
                "geoip" -> geoipFile
                "geosite" -> geositeFile
                else -> return false
            }
            geoDir.mkdirs()
            // 1.0.7 (C-20): a user-picked geo file is capped at 64 MB
            // (geoip.dat ~8 MB, geosite.dat ~15 MB) — never readBytes()
            // an unbounded file into memory.
            val bytes = context.contentResolver.openInputStream(uri)?.use {
                HttpFetch.readBytesCapped(it, 64 * 1024 * 1024)
            } ?: return false
            // Validate BEFORE replacing the good file (issue #96): a
            // wrong file used to overwrite the working geo data and
            // break every geo-routed connect until re-downloaded.
            if (bytes.isEmpty() || !isValidProtobuf(bytes)) return false
            // 1.0.4 (C-12): the old code wrote the live file in place —
            // an interruption left a truncated geo file that still
            // reported Ready. Stage + rename instead, and record the
            // real sizes so the size check in filesPresent() applies.
            val tmp = File(context.cacheDir, "geo-import-${System.nanoTime()}.tmp")
            tmp.writeBytes(bytes)
            try {
                swapIn(tmp, target)
            } finally {
                runCatching { tmp.delete() }
            }
            writeMeta(
                Meta(
                    version = "custom",
                    downloadedAt = System.currentTimeMillis(),
                    geoipSize = geoipFile.length(),
                    geositeSize = geositeFile.length(),
                ),
            )
            refreshState()
            true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Minimal protobuf validity check (issue #96): walk the bytes as a
     * sequence of fields (tag varint + wire type) and require the walk
     * to end exactly at EOF. Both real geo files (GeoIPList /
     * GeoSiteList) start with a length-delimited field 1 (0x0A); a
     * text/HTML error page or a truncated download fails this.
     */
    private fun isValidProtobuf(bytes: ByteArray): Boolean {
        if (bytes.size < 8 || bytes[0] != 0x0A.toByte()) return false
        var pos = 0
        while (pos < bytes.size) {
            var tag = 0L
            var shift = 0
            while (true) {
                if (pos >= bytes.size || shift >= 64) return false
                val b = bytes[pos++].toInt() and 0xFF
                tag = tag or ((b and 0x7F).toLong() shl shift)
                if (b and 0x80 == 0) break
                shift += 7
            }
            if (tag == 0L) return false
            when ((tag and 0x7).toInt()) {
                0 -> {
                    while (true) {
                        if (pos >= bytes.size) return false
                        if (bytes[pos++].toInt() and 0x80 == 0) break
                    }
                }
                1 -> pos += 8
                2 -> {
                    var len = 0L
                    var s2 = 0
                    while (true) {
                        if (pos >= bytes.size || s2 >= 64) return false
                        val b = bytes[pos++].toInt() and 0xFF
                        len = len or ((b and 0x7F).toLong() shl s2)
                        if (b and 0x80 == 0) break
                        s2 += 7
                    }
                    if (len < 0 || len > bytes.size - pos) return false
                    pos += len.toInt()
                }
                5 -> pos += 4
                else -> return false
            }
            if (pos > bytes.size) return false
        }
        return pos == bytes.size
    }

    /**
     * Download one asset file from a URL the user gave (3.2.11, PattNG UserAssetUrlActivity):
     * geoip.dat / geosite.dat go over the files in the geo dir, psiphon_servers.dat over the copy in
     * the asset dir — but only once the download reads as the asset it claims to be: a geo file must
     * be non-empty, a Psiphon list must unpack and verify (PsiphonServerList.unpack). The previous
     * good file stays until the new one verifies. Returns true on success.
     */
    fun downloadFromUrl(url: String, kind: String): Boolean {
        cancelRequested = false
        // 1.0.4 (C-13): a unique scratch dir per download — concurrent
        // downloads used to share geo-tmp/asset-url.tmp.
        val tmpDir = File(context.cacheDir, "geo-tmp-" + System.nanoTime()).apply { mkdirs() }
        return try {
            val tmp = File(tmpDir, "asset-url.tmp")
            downloadFrom(url, tmp, null) {}
            when (kind) {
                "geoip", "geosite" -> {
                    // Validate BEFORE replacing the good file (issue
                    // #96): the previous good file stays until the new
                    // one proves to be a real geo file.
                    val bytes = tmp.readBytes()
                    if (bytes.isEmpty() || !isValidProtobuf(bytes)) return false
                    val target = if (kind == "geoip") geoipFile else geositeFile
                    geoDir.mkdirs()
                    // 1.0.4 (C-12): stage + rename, never copyTo over
                    // the live file — and record the real sizes.
                    swapIn(tmp, target)
                    writeMeta(
                        Meta(
                            version = "custom",
                            downloadedAt = System.currentTimeMillis(),
                            geoipSize = geoipFile.length(),
                            geositeSize = geositeFile.length(),
                        ),
                    )
                    refreshState()
                }
                "psiphon" -> {
                    // The list must unpack and verify before it replaces the copy in use.
                    com.amyrmo.damavand.lite.aether.PsiphonServerList.unpack(
                        tmp.readBytes(),
                        com.amyrmo.damavand.lite.aether.PsiphonServerList.SIGNING_KEY,
                    )
                    geoDir.mkdirs()
                    val copy = File(geoDir, com.amyrmo.damavand.lite.aether.PsiphonServerList.SERVERS_DAT)
                    swapIn(tmp, copy)
                    // A download from now beats the bundled list until a bundle published after it ships.
                    copy.setLastModified(System.currentTimeMillis())
                }
                else -> return false
            }
            true
        } catch (_: Exception) {
            false
        } finally {
            runCatching { tmpDir.deleteRecursively() }
        }
    }

    fun refreshState() {
        _state.value = currentState()
    }

    /**
     * Copy the Psiphon server list bundled in the APK (3.2.11, PattNG
     * PsiphonServerList) into the asset dir when the bundled list goes
     * over the copy there: no copy yet, or the bundled list was
     * published after the copy was made (and the copy is not one the
     * user picked). The copy's time is set to the list's publication
     * time, so a later bundle is newer and an earlier one is not. A
     * no-op when the copy is already current.
     */
    private val psiphonRefreshRunning = AtomicBoolean(false)

    /**
     * The bundled Psiphon list never changes until the app is updated
     * (1.0.7, A-10): the server list in a user who never updates
     * goes stale — its servers die one by one. When the list on disk
     * is older than a week, refresh it in the background: the
     * official URL, signature-checked by
     * [PsiphonServerList.unpack], swapped in atomically. Best
     * effort — it never blocks a connect, and any failure quietly
     * keeps the old list.
     */
    private fun maybeRefreshPsiphonList(copy: File) {
        val now = System.currentTimeMillis()
        if (now - copy.lastModified() < 7 * 24 * 60 * 60 * 1000L) return
        if (!psiphonRefreshRunning.compareAndSet(false, true)) return
        Thread({
            try {
                val conn = HttpFetch.openConnection(
                    context, com.amyrmo.damavand.lite.aether.PsiphonServerList.PSIPHON_SERVERS_URL,
                    15_000, 60_000, "DamavandLite/2.0.2",
                ) ?: return@Thread
                try {
                    // 1.0.7 (C-20 fix): the cap is an Int, not a Long.
                    val bytes = HttpFetch.readBytesCapped(conn.inputStream, 64 * 1024 * 1024)
                        ?: return@Thread
                    // Throws unless the download is a valid, signed list.
                    // 1.0.20: the unpacked TEXT used to be written into
                    // the file the reader expects PACKED (deflate +
                    // signed JSON) — after the weekly refresh every
                    // Psiphon connect fell back to stale entries or
                    // failed outright. Write the raw downloaded bytes.
                    com.amyrmo.damavand.lite.aether.PsiphonServerList.unpack(
                        bytes, com.amyrmo.damavand.lite.aether.PsiphonServerList.SIGNING_KEY,
                    )
                    val tmp = File(context.cacheDir, "psiphon_servers.dat.refresh")
                    tmp.writeBytes(bytes)
                    swapIn(tmp, copy)
                    // The bundled copy is older than this one; don't let
                    // bundledListGoesOver overwrite the fresh list next run.
                    copy.setLastModified(now)
                    AppLog.i(TAG, "GeoDownloader: refreshed the Psiphon server list")
                } finally {
                    conn.disconnect()
                }
            } catch (_: Exception) {
            } finally {
                psiphonRefreshRunning.set(false)
            }
        }, "psiphon-refresh").apply { isDaemon = true }.start()
    }

    fun ensurePsiphonList(): Boolean {
        return try {
            val copy = File(geoDir, com.amyrmo.damavand.lite.aether.PsiphonServerList.SERVERS_DAT)
            val stamp = try {
                context.assets.open(com.amyrmo.damavand.lite.aether.PsiphonServerList.SERVERS_STAMP)
                    .bufferedReader().readText().trim()
            } catch (_: Exception) {
                null
            }
            val publishedAt = com.amyrmo.damavand.lite.aether.PsiphonServerList.publishedAt(stamp)
            if (!com.amyrmo.damavand.lite.aether.PsiphonServerList.bundledListGoesOver(copy, publishedAt, keptByUser = false)) {
                // 1.0.7 (A-10): a bundled list that is already current
                // still goes stale with age — refresh it in the background.
                if (copy.isFile) maybeRefreshPsiphonList(copy)
                return copy.isFile
            }
            geoDir.mkdirs()
            context.assets.open(com.amyrmo.damavand.lite.aether.PsiphonServerList.SERVERS_DAT).use { input ->
                FileOutputStream(copy).use { input.copyTo(it) }
            }
            if (publishedAt > 0) copy.setLastModified(publishedAt)
            copy.isFile
        } catch (_: Exception) {
            false
        }
    }

    /**
     * True when the geo files are already in the core asset dir (3.2.20:
     * nothing is bundled any more, so this only answers whether a
     * download — or an import — put them there). The download in
     * Settings is what fills the dir now.
     */
    private fun ensurePresent(): Boolean = filesPresent()

    private fun filesPresent(): Boolean {
        if (!geoipFile.exists() || !geositeFile.exists()) return false
        if (geoipFile.length() == 0L || geositeFile.length() == 0L) return false
        // 1.0.1.18 (M11): a truncated file left by an interrupted swap
        // used to report Ready — existence is not enough. When the
        // download recorded the expected sizes, they must match.
        val meta = readMeta()
        if (meta != null) {
            if (meta.geoipSize > 0 && geoipFile.length() != meta.geoipSize) return false
            if (meta.geositeSize > 0 && geositeFile.length() != meta.geositeSize) return false
        }
        return true
    }

    private fun currentState(): State {
        if (filesPresent()) {
            // 1.0.1.2 (#114): the FILES are what the core uses — a
            // missing meta file (old files, a restored backup) used to
            // report "Missing" while geo routing was live. Report Ready
            // with an unknown version instead.
            val version = readMeta()?.version
                ?: context.getString(R.string.geo_version_unknown)
            return State.Ready(version)
        }
        return State.Missing
    }

    private fun readMeta(): Meta? {
        return try {
            if (!metaFile.exists()) null else json.decodeFromString<Meta>(metaFile.readText())
        } catch (_: Exception) {
            null
        }
    }

    private fun writeMeta(meta: Meta) {
        try {
            metaFile.writeText(json.encodeToString(meta))
        } catch (_: Exception) {
        }
    }

    /**
     * Atomically install a verified download: stage beside the target
     * (same filesystem) and rename. A failure leaves the previous good
     * file in place instead of a truncated one (M11).
     */
    private fun swapIn(tmp: File, target: File) {
        val stage = File(target.parent, target.name + ".tmp")
        tmp.copyTo(stage, overwrite = true)
        if (!stage.renameTo(target)) {
            stage.delete()
            throw java.io.IOException("geo swap failed for ${target.name}")
        }
    }

    /** True when both geo files are present (the core may use geo rules). */
    fun isReady(): Boolean {
        // 3.2.11: the Psiphon list rides along — the Aether core needs
        // it unpacked before the first Psiphon connect, and isReady()
        // is asked on every connect.
        ensurePsiphonList()
        // 3.2.20: no bundled files any more — a fresh install answers
        // false until the user downloads geo from Settings, and the
        // core runs its minimal config until then.
        return ensurePresent()
    }

    /**
     * Download both files (geoip.dat + dlc.dat as geosite.dat), verifying
     * the SHA-256 checksum from the release when it is available, then
     * swap them in. The previous good version stays usable until the new
     * one verifies. Returns true on success.
     *
     * 2.0.1: each file is tried from jsDelivr first (Loyalsoldier's
     * release branch, byte-identical to the v2fly release) and then
     * from GitHub — on-device 2.0.0 could not reach github.com at all
     * without a VPN, so a single GitHub-only source meant the download
     * could never succeed. Read timeout is 120 s: the files are ~12–24 MB.
     */
    suspend fun download(onProgress: (Int) -> Unit = {}): Boolean {
        cancelRequested = false
        val wasReady = isReady()
        _state.value = State.Downloading(0)
        // 1.0.4 (C-13): a unique scratch dir per download — two
        // concurrent downloads used to share geo-tmp/ and overwrite
        // each other's partial files.
        val tmpDir = File(context.cacheDir, "geo-tmp-" + System.nanoTime()).apply { mkdirs() }
        return try {
            val geoipTmp = File(tmpDir, "geoip.dat")
            val geositeTmp = File(tmpDir, "geosite.dat")
            downloadOne(GEOIP_SOURCES, geoipTmp) { p ->
                _state.value = State.Downloading((p / 2).coerceIn(0, 100))
                onProgress(p / 2)
            }
            if (cancelRequested) throw InterruptedException("cancelled")
            downloadOne(GEOSITE_SOURCES, geositeTmp) { p ->
                _state.value = State.Downloading((50 + p / 2).coerceIn(0, 100))
                onProgress(50 + p / 2)
            }
            if (cancelRequested) throw InterruptedException("cancelled")
            geoDir.mkdirs()
            // 1.0.4 (C-7): the pair swaps as ONE unit. The old code
            // swapped geoip and then geosite with nothing between them,
            // so a failure on the second swap left a half-new pair (new
            // geoip + old geosite) with a meta matching neither — and
            // swapIn already stages + renames each file, so an
            // interruption no longer truncates the live file in place
            // (1.0.1.18, M11). Back both live files up first; a failure
            // rolls the first swap back. The swap section is locked
            // (C-13), so two downloads cannot interleave their swaps.
            synchronized(downloadLock) {
                val geoipBak = File(geoDir, "geoip.dat.bak")
                val geositeBak = File(geoDir, "geosite.dat.bak")
                try {
                    if (geoipFile.exists()) geoipFile.copyTo(geoipBak, overwrite = true)
                    if (geositeFile.exists()) geositeFile.copyTo(geositeBak, overwrite = true)
                    swapIn(geoipTmp, geoipFile)
                    swapIn(geositeTmp, geositeFile)
                } catch (e: Exception) {
                    runCatching { if (geoipBak.exists()) geoipBak.copyTo(geoipFile, overwrite = true) }
                    runCatching { if (geositeBak.exists()) geositeBak.copyTo(geositeFile, overwrite = true) }
                    throw e
                } finally {
                    runCatching { geoipBak.delete() }
                    runCatching { geositeBak.delete() }
                }
            }
            val version = java.text.SimpleDateFormat(
                "yyyy-MM-dd", java.util.Locale.US
            ).format(java.util.Date())
            writeMeta(
                Meta(
                    version = version,
                    downloadedAt = System.currentTimeMillis(),
                    geoipSize = geoipFile.length(),
                    geositeSize = geositeFile.length(),
                )
            )
            _state.value = State.Ready(version)
            runCatching { tmpDir.deleteRecursively() }
            true
        } catch (e: InterruptedException) {
            runCatching { tmpDir.deleteRecursively() }
            _state.value = if (wasReady) {
                val meta = readMeta()
                if (meta != null) State.Ready(meta.version) else State.Missing
            } else {
                State.Missing
            }
            false
        } catch (e: Exception) {
            // 1.0.16 (audit DATA-6): cleanupPartial() deletes only the
            // legacy shared "geo-tmp" dir — the real scratch dir is
            // "geo-tmp-<nanoTime>" and used to leak up to ~24 MB per
            // failed download. Delete this run's dir too.
            runCatching { tmpDir.deleteRecursively() }
            cleanupPartial()
            val reason = when {
                e.message?.contains("checksum", ignoreCase = true) == true ||
                    e.message?.contains("invalid geodata", ignoreCase = true) == true ->
                    context.getString(R.string.geo_file_corrupt)
                else ->
                    context.getString(R.string.geo_download_failed)
            }
            _state.value = State.Error(reason, wasReady)
            false
        }
    }

    private fun cleanupPartial() {
        try {
            File(context.cacheDir, "geo-tmp").deleteRecursively()
        } catch (_: Exception) {
        }
    }

    /**
     * Download one file, trying each (url, shaUrl) source in order.
     * Every built-in source pins a checksum (issue #95); a source
     * whose checksum cannot be fetched falls back to a protobuf
     * format check instead of failing (1.0.5). Throws when every
     * source fails.
     */
    private fun downloadOne(
        sources: List<Pair<String, String?>>,
        out: File,
        onProgress: (Int) -> Unit
    ) {
        var lastError: Exception? = null
        for ((url, shaUrl) in sources) {
            if (cancelRequested) throw InterruptedException("cancelled")
            try {
                downloadFrom(url, out, shaUrl, onProgress)
                return
            } catch (e: InterruptedException) {
                throw e
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw lastError ?: java.io.IOException("download failed")
    }

    private fun downloadFrom(url: String, out: File, shaUrl: String?, onProgress: (Int) -> Unit) {
        // HttpFetch tries the default route, then every non-VPN network
        // underneath it (2.0.2): geo must download whether the VPN is
        // on or off, even when one path is broken.
        val conn = HttpFetch.openConnection(context, url, 20_000, 120_000, "DamavandLite/2.0.2")
            ?: throw java.io.IOException("connection failed")
        // 1.0.7 (C-23 fix): the digest lives OUTSIDE the try — the
        // checksum check below the finally block reads it.
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            val total = conn.contentLengthLong
            // 1.0.20: no size cap — a user-supplied URL (or a redirect
            // to any https host) could fill storage, and the callers'
            // unbounded readBytes() after it could OOM. Cap at 64 MB
            // like importFile().
            if (total > MAX_DOWNLOAD_BYTES) throw java.io.IOException("download too large")
            FileOutputStream(out).use { fos ->
                conn.inputStream.use { input ->
                    val buf = ByteArray(32 * 1024)
                    var read: Int
                    var done = 0L
                    while (input.read(buf).also { read = it } != -1) {
                        if (cancelRequested) throw InterruptedException("cancelled")
                        fos.write(buf, 0, read)
                        digest.update(buf, 0, read)
                        done += read
                        if (done > MAX_DOWNLOAD_BYTES) throw java.io.IOException("download too large")
                        if (total > 0) onProgress(((done * 100) / total).toInt().coerceIn(0, 100))
                    }
                }
            }
        } finally {
            // 1.0.7 (C-23): disconnect even when the download throws
            // mid-stream — the old code leaked the socket until GC.
            conn.disconnect()
        }
        // Verify the checksum. Every built-in source pins one (issue
        // #95); when it can be fetched, a mismatch still fails the
        // download. But a checksum that cannot be fetched must not
        // fail it (1.0.5): the .sha256sum fetch is a separate network
        // round-trip that can fail while the file itself downloads
        // fine — that is why the single Retry/Update button kept
        // failing while the per-file rows (no checksum) worked. In
        // that case the file is format-validated as protobuf instead
        // (the same check the per-file path applies).
        // A null shaUrl means a user-supplied URL with no checksum to
        // check (custom asset URLs) — those are format-validated by
        // the caller instead.
        val expected = fetchChecksum(shaUrl)
        if (expected != null) {
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            if (!actual.equals(expected, ignoreCase = true)) {
                throw java.io.IOException("checksum mismatch")
            }
        } else if (shaUrl != null) {
            // Checksum unfetchable: validate the format instead of
            // installing blind bytes.
            val bytes = out.readBytes()
            if (bytes.isEmpty() || !isValidProtobuf(bytes)) {
                throw java.io.IOException("invalid geodata file")
            }
        }
        if (out.length() == 0L) throw java.io.IOException("empty file")
    }

    private fun fetchChecksum(shaUrl: String?): String? {
        if (shaUrl.isNullOrBlank()) return null
        return try {
            val conn = HttpFetch.openConnection(context, shaUrl, 10_000, 10_000, "DamavandLite/2.0.2")
                ?: return null
            try {
                // 1.0.7 (C-20/C-23): a .sha256sum file is < 100 bytes;
                // cap the read and always disconnect, even on failure.
                val text = conn.inputStream.use { HttpFetch.readTextCapped(it, 64 * 1024) }
                    ?: return null
                // Format: "<sha256>  <filename>" (first token).
                // 1.0.20: an uppercase .sha256sum was treated as
                // unfetchable (downgrading verification to the weaker
                // protobuf check) — lowercase before validating.
                text.trim().split(Regex("\\s+")).firstOrNull()?.lowercase()
                    ?.takeIf { it.length == 64 && it.all { c -> c.isDigit() || c in 'a'..'f' } }
            } finally {
                conn.disconnect()
            }
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        private const val TAG = "GeoDownloader"
        // 1.0.20: download size cap (see downloadFrom).
        private const val MAX_DOWNLOAD_BYTES = 64L * 1024 * 1024

        /** The URL each asset downloads from unless the user set another (3.2.11, PattNG UserAssetUrlActivity). */
        const val DEFAULT_GEOIP_URL = "https://cdn.jsdelivr.net/gh/Loyalsoldier/v2ray-rules-dat@release/geoip.dat"
        const val DEFAULT_GEOSITE_URL = "https://cdn.jsdelivr.net/gh/Loyalsoldier/v2ray-rules-dat@release/geosite.dat"

        /**
         * Per file: (download URL, checksum URL or null). First entry is
         * the jsDelivr mirror of the v2fly release (Loyalsoldier's
         * release branch, same bytes), second is GitHub itself.
         * - geoip.dat: https://github.com/v2fly/geoip/releases/latest/download/geoip.dat
         * - geosite.dat: https://github.com/v2fly/domain-list-community/releases/latest/download/dlc.dat
         *   (dlc.dat IS the geosite.dat file, renamed on save)
         */
        private val GEOIP_SOURCES = listOf(
            // 1.0.1.2 (#95): jsDelivr publishes the .sha256sum files
            // too (verified live) — the primary mirror is now verified
            // like the GitHub source.
            "https://cdn.jsdelivr.net/gh/Loyalsoldier/v2ray-rules-dat@release/geoip.dat" to
                "https://cdn.jsdelivr.net/gh/Loyalsoldier/v2ray-rules-dat@release/geoip.dat.sha256sum",
            "https://github.com/v2fly/geoip/releases/latest/download/geoip.dat" to
                "https://github.com/v2fly/geoip/releases/latest/download/geoip.dat.sha256sum",
        )
        private val GEOSITE_SOURCES = listOf(
            "https://cdn.jsdelivr.net/gh/Loyalsoldier/v2ray-rules-dat@release/geosite.dat" to
                "https://cdn.jsdelivr.net/gh/Loyalsoldier/v2ray-rules-dat@release/geosite.dat.sha256sum",
            "https://github.com/v2fly/domain-list-community/releases/latest/download/dlc.dat" to
                "https://github.com/v2fly/domain-list-community/releases/latest/download/dlc.dat.sha256sum",
        )
    }
}
