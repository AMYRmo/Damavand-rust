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
 * DMcore asset directory on first use, so they sat on the phone twice.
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
 *
 * Wave B (item 3): the default source is the FDeghy Iran-v2ray-rules
 * fork instead — see [GeoSource] in the companion object. The
 * per-source URL sets live there; [download] takes the source.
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

    // Audit (#25): the swap lock. Every swapIn/cleanup path holds it;
    // the declaration was dropped in the audit fix round, leaving
    // three unresolved references.
    private val downloadLock = Any()

    // Audit (#65): one shared cancel flag was reset by ANY new
    // download (un-cancelling an in-flight one) and one download's
    // cancel killed an unrelated concurrent download. Each download
    // now gets its own token; cancel() cancels every active one.
    private val downloadIdSeq = java.util.concurrent.atomic.AtomicInteger(0)
    private val activeDownloads =
        java.util.Collections.synchronizedSet(mutableSetOf<Int>())
    private val cancelledDownloads =
        java.util.Collections.synchronizedSet(mutableSetOf<Int>())

    private fun beginDownload(): Int {
        val id = downloadIdSeq.incrementAndGet()
        activeDownloads += id
        return id
    }

    private fun endDownload(id: Int) {
        activeDownloads -= id
        cancelledDownloads -= id
    }

    private fun isCancelled(id: Int): Boolean = id in cancelledDownloads

    fun cancel() {
        cancelledDownloads += activeDownloads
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
        // Audit (#71): any well-formed protobuf passed before. Real
        // geo files are GeoIPList/GeoSiteList: top-level field 1
        // entries only, each entry a message whose first field is a
        // non-empty field-1 (country code / site name). Require that.
        var entries = 0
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
            // Only field 1 exists at the top level of a geo list.
            if ((tag shr 3) != 1L) return false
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
                    // The entry's first inner field must be a
                    // non-empty field 1 (country code / site name).
                    if (len < 2 || !hasNonEmptyField1(bytes, pos, len.toInt())) return false
                    entries++
                    pos += len.toInt()
                }
                5 -> pos += 4
                else -> return false
            }
            if (pos > bytes.size) return false
        }
        return pos == bytes.size && entries > 0
    }

    /** True when the message at [start] (length [len]) starts with a
     * non-empty field-1 length-delimited value. */
    private fun hasNonEmptyField1(bytes: ByteArray, start: Int, len: Int): Boolean {
        if (len < 2) return false
        var pos = start
        val end = start + len
        var tag = 0L
        var shift = 0
        while (true) {
            if (pos >= end || shift >= 64) return false
            val b = bytes[pos++].toInt() and 0xFF
            tag = tag or ((b and 0x7F).toLong() shl shift)
            if (b and 0x80 == 0) break
            shift += 7
        }
        if ((tag shr 3) != 1L || (tag and 0x7) != 2L) return false
        var vlen = 0L
        var s2 = 0
        while (true) {
            if (pos >= end || s2 >= 64) return false
            val b = bytes[pos++].toInt() and 0xFF
            vlen = vlen or ((b and 0x7F).toLong() shl s2)
            if (b and 0x80 == 0) break
            s2 += 7
        }
        return vlen > 0 && pos + vlen <= end
    }

    /**
     * Streaming form of [isValidProtobuf] (audit #67): validates a
     * geo file from an InputStream without loading it into heap.
     * Checks the same shape — top-level field-1 entries, each
     * starting with a non-empty inner field 1.
     */
    private fun isValidProtobufStream(stream: java.io.InputStream): Boolean {
        return try {
            val buf = ByteArray(8 * 1024)
            var pos = 0L
            fun readVarint(firstByte: Int): Long? {
                var value = (firstByte and 0x7F).toLong()
                var shift = 7
                var b = firstByte
                while (b and 0x80 != 0) {
                    b = stream.read()
                    if (b < 0 || shift >= 64) return null
                    pos++
                    value = value or ((b and 0x7F).toLong() shl shift)
                    shift += 7
                }
                return value
            }
            fun skip(n: Long): Boolean {
                var left = n
                while (left > 0) {
                    val chunk = minOf(left, buf.size.toLong()).toInt()
                    val read = stream.read(buf, 0, chunk)
                    if (read < 0) return false
                    left -= read
                    pos += read
                }
                return true
            }
            var entries = 0
            while (true) {
                val first = stream.read()
                if (first < 0) break
                pos++
                val tag = readVarint(first) ?: return false
                if (tag == 0L || (tag shr 3) != 1L) return false
                when ((tag and 0x7).toInt()) {
                    0 -> {
                        while (true) {
                            val v = stream.read()
                            if (v < 0) return false
                            pos++
                            if (v and 0x80 == 0) break
                        }
                    }
                    1 -> if (!skip(8)) return false
                    2 -> {
                        val lenFirst = stream.read()
                        if (lenFirst < 0) return false
                        pos++
                        val len = readVarint(lenFirst) ?: return false
                        if (len < 2) return false
                        val innerStart = pos
                        val innerFirst = stream.read()
                        if (innerFirst < 0) return false
                        pos++
                        val innerTag = readVarint(innerFirst) ?: return false
                        if ((innerTag shr 3) != 1L || (innerTag and 0x7) != 2L) return false
                        val innerLenFirst = stream.read()
                        if (innerLenFirst < 0) return false
                        pos++
                        val innerLen = readVarint(innerLenFirst) ?: return false
                        val consumedInside = pos - innerStart
                        if (innerLen <= 0 || innerLen > len - consumedInside) return false
                        if (!skip(len - consumedInside)) return false
                        entries++
                    }
                    5 -> if (!skip(4)) return false
                    else -> return false
                }
            }
            entries > 0
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Download one asset file from a URL the user gave (3.2.11, PattNG UserAssetUrlActivity):
     * geoip.dat / geosite.dat go over the files in the geo dir, psiphon_servers.dat over the copy in
     * the asset dir — but only once the download reads as the asset it claims to be: a geo file must
     * be non-empty, a Psiphon list must unpack and verify (PsiphonServerList.unpack). The previous
     * good file stays until the new one verifies. Returns true on success.
     */
    fun downloadFromUrl(url: String, kind: String): Boolean {
        // Audit (#72): reject an unknown kind BEFORE downloading up
        // to 64 MB for it.
        if (kind !in setOf("geoip", "geosite", "psiphon")) return false
        val token = beginDownload()
        // 1.0.4 (C-13): a unique scratch dir per download — concurrent
        // downloads used to share geo-tmp/asset-url.tmp.
        val tmpDir = File(context.cacheDir, "geo-tmp-" + System.nanoTime()).apply { mkdirs() }
        return try {
            val tmp = File(tmpDir, "asset-url.tmp")
            downloadFrom(url, tmp, null, token) {}
            when (kind) {
                "geoip", "geosite" -> {
                    // Validate BEFORE replacing the good file (issue
                    // #96): the previous good file stays until the new
                    // one proves to be a real geo file. Audit (#67):
                    // validate by streaming, not readBytes().
                    val valid = tmp.inputStream().use { isValidProtobufStream(it) }
                    if (tmp.length() == 0L || !valid) return false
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
                        tmp.inputStream().use { HttpFetch.readBytesCapped(it, 64 * 1024 * 1024) }
                            ?: return false,
                        com.amyrmo.damavand.lite.aether.PsiphonServerList.SIGNING_KEY,
                    )
                    geoDir.mkdirs()
                    val copy = File(geoDir, com.amyrmo.damavand.lite.aether.PsiphonServerList.SERVERS_DAT)
                    swapIn(tmp, copy)
                    // A download from now beats the bundled list until a bundle published after it ships.
                    copy.setLastModified(System.currentTimeMillis())
                    // Audit (#64): this copy is user-picked (a custom
                    // URL download) — the bundled list must not
                    // overwrite it on the next app update.
                    com.amyrmo.damavand.lite.aether.PsiphonServerList.markKeptByUser(geoDir, true)
                }
            }
            true
        } catch (_: Exception) {
            false
        } finally {
            endDownload(token)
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
        // Audit (#64): never refresh over a user-picked list.
        if (com.amyrmo.damavand.lite.aether.PsiphonServerList.isKeptByUser(geoDir)) return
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
                    // Audit (#70): stamp with the time AFTER the
                    // download, not the time before it started.
                    copy.setLastModified(System.currentTimeMillis())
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
            // Audit (#64): a user-picked copy is protected by the
            // marker file — the bundled list never goes over it.
            val keptByUser = com.amyrmo.damavand.lite.aether.PsiphonServerList.isKeptByUser(geoDir)
            if (!com.amyrmo.damavand.lite.aether.PsiphonServerList.bundledListGoesOver(copy, publishedAt, keptByUser = keptByUser)) {
                // 1.0.7 (A-10): a bundled list that is already current
                // still goes stale with age — refresh it in the background.
                if (copy.isFile) maybeRefreshPsiphonList(copy)
                return copy.isFile
            }
            geoDir.mkdirs()
            // Audit (#22): the bundled list used to be copied straight
            // onto the live file (truncating it first) with no
            // validation — a kill mid-copy left a truncated list that
            // still reported present. Validate, then stage + swap.
            val bytes = context.assets.open(com.amyrmo.damavand.lite.aether.PsiphonServerList.SERVERS_DAT).use {
                HttpFetch.readBytesCapped(it, 64 * 1024 * 1024)
            } ?: return false
            com.amyrmo.damavand.lite.aether.PsiphonServerList.unpack(
                bytes, com.amyrmo.damavand.lite.aether.PsiphonServerList.SIGNING_KEY,
            )
            val tmp = File(context.cacheDir, "psiphon_servers.dat.bundled-" + System.nanoTime())
            try {
                tmp.writeBytes(bytes)
                swapIn(tmp, copy)
            } finally {
                runCatching { tmp.delete() }
            }
            if (publishedAt > 0) copy.setLastModified(publishedAt)
            com.amyrmo.damavand.lite.aether.PsiphonServerList.markKeptByUser(geoDir, false)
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
            if ((meta.geoipSize > 0 && geoipFile.length() != meta.geoipSize) ||
                (meta.geositeSize > 0 && geositeFile.length() != meta.geositeSize)
            ) {
                // Audit (#24): a failed / interrupted meta write used
                // to poison readiness forever via stale sizes, forcing
                // a full re-download of valid files. The live files
                // are here and non-empty — repair the meta from the
                // actual sizes instead.
                val repaired = writeMeta(
                    Meta(
                        version = meta.version,
                        downloadedAt = meta.downloadedAt,
                        geoipSize = geoipFile.length(),
                        geositeSize = geositeFile.length(),
                    )
                )
                return repaired
            }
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

    // Audit (#24): returns whether the meta was actually written
    // (callers used to swallow the failure silently), and writes
    // atomically via temp + rename.
    private fun writeMeta(meta: Meta): Boolean {
        return try {
            val tmp = File(metaFile.parent, metaFile.name + ".tmp-" + System.nanoTime())
            tmp.writeText(json.encodeToString(meta))
            if (tmp.renameTo(metaFile)) true else {
                tmp.delete()
                false
            }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Atomically install a verified download: stage beside the target
     * (same filesystem) and rename. A failure leaves the previous good
     * file in place instead of a truncated one (M11).
     */
    private fun swapIn(tmp: File, target: File) {
        // Audit (#25): the stage name was fixed ("<target>.tmp") and
        // the lock was held on only one of four swap paths, so two
        // concurrent swaps interleaved and installed the wrong bytes.
        // Every swap now holds the lock and stages to a unique name.
        synchronized(downloadLock) {
            val stage = File(target.parent, target.name + ".tmp-" + System.nanoTime())
            try {
                tmp.copyTo(stage, overwrite = true)
                if (!stage.renameTo(target)) {
                    stage.delete()
                    throw java.io.IOException("geo swap failed for ${target.name}")
                }
            } catch (e: Exception) {
                runCatching { stage.delete() }
                throw e
            }
        }
    }

    /** Atomically restore [target] from its .bak (audit #23). */
    private fun restoreFromBak(bak: File, target: File) {
        val stage = File(target.parent, target.name + ".tmp-" + System.nanoTime())
        bak.copyTo(stage, overwrite = true)
        if (!stage.renameTo(target)) {
            stage.delete()
            throw java.io.IOException("geo restore failed for ${target.name}")
        }
    }

    // Audit (#66): .bak / .tmp files left by a kill mid-swap are
    // never reclaimed (~24 MB). Drop them when a download starts.
    private fun cleanupStaleGeoFiles() {
        // Hold the swap lock: a concurrent swap's stage file must
        // not be deleted out from under it.
        synchronized(downloadLock) {
        runCatching {
            geoDir.listFiles()?.forEach { f ->
                if (f.name.endsWith(".bak") || f.name.endsWith(".tmp") ||
                    (f.name.contains(".tmp-"))
                ) f.delete()
            }
            metaFile.parentFile?.listFiles()?.forEach { f ->
                if (f.name.startsWith("geo-meta.json.tmp-")) f.delete()
            }
        }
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
     *
     * Wave B (item 3): [source] picks which set downloads — FDeghy
     * (the Iran-v2ray-rules fork) is the default, Loyalsoldier and
     * v2fly are the other choices. A per-asset custom URL set in
     * Settings still wins for that single file (downloadAssetUrl),
     * but the pair download here always follows the selected source.
     */
    suspend fun download(
        source: GeoSource = GeoSource.FDEGHY,
        onProgress: (Int) -> Unit = {},
    ): Boolean {
        val token = beginDownload()
        cleanupStaleGeoFiles()
        val wasReady = isReady()
        _state.value = State.Downloading(0)
        // 1.0.4 (C-13): a unique scratch dir per download — two
        // concurrent downloads used to share geo-tmp/ and overwrite
        // each other's partial files.
        val tmpDir = File(context.cacheDir, "geo-tmp-" + System.nanoTime()).apply { mkdirs() }
        return try {
            val geoipTmp = File(tmpDir, "geoip.dat")
            val geositeTmp = File(tmpDir, "geosite.dat")
            val geoipSources = GEOIP_SOURCES_BY_SOURCE[source] ?: GEOIP_SOURCES_BY_SOURCE[GeoSource.FDEGHY].orEmpty()
            val geositeSources = GEOSITE_SOURCES_BY_SOURCE[source] ?: GEOSITE_SOURCES_BY_SOURCE[GeoSource.FDEGHY].orEmpty()
            val geoipSha = downloadOne(geoipSources, geoipTmp, token) { p ->
                _state.value = State.Downloading((p / 2).coerceIn(0, 100))
                onProgress(p / 2)
            }
            if (isCancelled(token)) throw InterruptedException("cancelled")
            val geositeSha = downloadOne(geositeSources, geositeTmp, token) { p ->
                _state.value = State.Downloading((50 + p / 2).coerceIn(0, 100))
                onProgress(50 + p / 2)
            }
            if (isCancelled(token)) throw InterruptedException("cancelled")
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
                val hadGeoip = geoipFile.exists()
                val hadGeosite = geositeFile.exists()
                try {
                    if (hadGeoip) geoipFile.copyTo(geoipBak, overwrite = true)
                    if (hadGeosite) geositeFile.copyTo(geositeBak, overwrite = true)
                    swapIn(geoipTmp, geoipFile)
                    swapIn(geositeTmp, geositeFile)
                } catch (e: Exception) {
                    // Audit (#23): the rollback used to be non-atomic
                    // (copyTo over the live file) and never restored
                    // a fresh install at all — a failed second swap
                    // left the new geoip beside the old/missing
                    // geosite. Restore atomically, and delete a file
                    // that did not exist before the swap.
                    if (hadGeoip) runCatching { restoreFromBak(geoipBak, geoipFile) }
                    else runCatching { geoipFile.delete() }
                    if (hadGeosite) runCatching { restoreFromBak(geositeBak, geositeFile) }
                    else runCatching { geositeFile.delete() }
                    throw e
                } finally {
                    runCatching { geoipBak.delete() }
                    runCatching { geositeBak.delete() }
                }
            }
            // Audit (#68): the version is the download date PLUS the
            // checksums of what actually installed — two different
            // upstream releases downloaded on the same day are now
            // distinguishable.
            val version = java.text.SimpleDateFormat(
                "yyyy-MM-dd", java.util.Locale.US
            ).format(java.util.Date()) + "-" +
                (geoipSha?.take(8) ?: "nocheck") + "-" +
                (geositeSha?.take(8) ?: "nocheck")
            writeMeta(
                Meta(
                    version = version,
                    downloadedAt = System.currentTimeMillis(),
                    geoipSize = geoipFile.length(),
                    geositeSize = geositeFile.length(),
                )
            )
            _state.value = State.Ready(version)
            endDownload(token)
            runCatching { tmpDir.deleteRecursively() }
            true
        } catch (e: InterruptedException) {
            endDownload(token)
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
            endDownload(token)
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
     * Returns the checksum the installed file verified against, or
     * null when it installed on the weaker protobuf check. Audit
     * (#69): a source that verifies weakly is only a FALLBACK — a
     * later source that verifies by checksum wins over it, instead
     * of the first weak source installing immediately.
     */
    private fun downloadOne(
        sources: List<Pair<String, String?>>,
        out: File,
        cancelToken: Int,
        onProgress: (Int) -> Unit
    ): String? {
        var lastError: Exception? = null
        var weakFallback: File? = null
        for ((url, shaUrl) in sources) {
            if (isCancelled(cancelToken)) throw InterruptedException("cancelled")
            val tmp = File(out.parent, out.name + ".src-" + System.nanoTime())
            try {
                val checksum = downloadFrom(url, tmp, shaUrl, cancelToken, onProgress)
                if (checksum != null) {
                    // Checksum-verified: install it first — the weak
                    // fallback is deleted only after the verified
                    // copy is in place (audit-1027: deleting it
                    // before copyTo left nothing usable when the
                    // install failed).
                    tmp.copyTo(out, overwrite = true)
                    weakFallback?.let { runCatching { it.delete() } }
                    return checksum
                }
                // Weak (protobuf-only) verification: keep as fallback
                // and try the next source for a verified copy.
                if (weakFallback == null) weakFallback = tmp else tmp.delete()
            } catch (e: InterruptedException) {
                runCatching { tmp.delete() }
                throw e
            } catch (e: Exception) {
                runCatching { tmp.delete() }
                lastError = e
            }
        }
        val fallback = weakFallback
        if (fallback != null) {
            AppLog.w(TAG, "GeoDownloader: installed without checksum verification")
            fallback.copyTo(out, overwrite = true)
            runCatching { fallback.delete() }
            return null
        }
        throw lastError ?: java.io.IOException("download failed")
    }

    /**
     * Download one URL to [out] and verify it. Returns the expected
     * SHA-256 when the download verified against a fetched checksum,
     * null when it verified by protobuf only. Throws on mismatch or
     * invalid data.
     */
    private fun downloadFrom(
        url: String, out: File, shaUrl: String?, cancelToken: Int, onProgress: (Int) -> Unit
    ): String? {
        // Audit (#69): fetch the checksum BEFORE the download, so a
        // mismatch fails fast instead of wasting the whole download,
        // and log the downgrade when it cannot be fetched.
        val expected = fetchChecksum(shaUrl)
        if (shaUrl != null && expected == null) {
            AppLog.w(TAG, "GeoDownloader: checksum unfetchable for $url — protobuf-only verification")
        }
        // HttpFetch tries the default route, then every non-VPN network
        // underneath it (2.0.2): geo must download whether the VPN is
        // on or off, even when one path is broken. Audit (#29): an
        // overall deadline (5 min) and the download's cancel token.
        val outcome = HttpFetch.openConnectionDetailed(
            context, url, 20_000, 120_000, "DamavandLite/2.0.2",
            deadlineMs = 300_000L, isCancelled = { isCancelled(cancelToken) },
        )
        val conn = (outcome as? HttpFetch.Outcome.Ok)?.connection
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
                        if (isCancelled(cancelToken)) throw InterruptedException("cancelled")
                        fos.write(buf, 0, read)
                        digest.update(buf, 0, read)
                        done += read
                        if (done > MAX_DOWNLOAD_BYTES) throw java.io.IOException("download too large")
                        if (total > 0) onProgress(((done * 100) / total).toInt().coerceIn(0, 100))
                    }
                    // Audit (#26): a connection ending early without
                    // throwing (proxy/server closing a fixed-length
                    // body) used to install a truncated file.
                    if (total > 0 && done != total) {
                        throw java.io.IOException("incomplete download: $done of $total bytes")
                    }
                }
            }
        } finally {
            // 1.0.7 (C-23): disconnect even when the download throws
            // mid-stream — the old code leaked the socket until GC.
            conn.disconnect()
        }
        if (out.length() == 0L) throw java.io.IOException("empty file")
        // Verify the checksum when it was fetched; otherwise fall
        // back to the protobuf format check (1.0.5).
        if (expected != null) {
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            if (!actual.equals(expected, ignoreCase = true)) {
                throw java.io.IOException("checksum mismatch")
            }
            return expected
        }
        if (shaUrl != null) {
            // Audit (#67): stream-validate instead of readBytes().
            val valid = out.inputStream().use { isValidProtobufStream(it) }
            if (!valid) throw java.io.IOException("invalid geodata file")
        }
        return null
    }

    private fun fetchChecksum(shaUrl: String?): String? {
        if (shaUrl.isNullOrBlank()) return null
        return try {
            // Audit (#79): use the detailed outcome so an HTTP error
            // (dead checksum URL) is not confused with a transport
            // failure — the caller logs which one it was.
            val outcome = HttpFetch.openConnectionDetailed(
                context, shaUrl, 10_000, 10_000, "DamavandLite/2.0.2",
            )
            val conn = (outcome as? HttpFetch.Outcome.Ok)?.connection ?: run {
                when (outcome) {
                    is HttpFetch.Outcome.HttpError ->
                        AppLog.w(TAG, "GeoDownloader: checksum URL returned HTTP ${outcome.status}")
                    else ->
                        AppLog.w(TAG, "GeoDownloader: checksum fetch failed (transport)")
                }
                return null
            }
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

        /**
         * Where the geo files come from (Wave B, item 3). The FDeghy
         * fork of Iran-v2ray-rules is the DEFAULT: its geosite.dat
         * carries the Iran lists the built-in bypass-Iran mode uses
         * (`geosite:category-ir` 57,585 domains and `geoip:ir`, vs
         * Loyalsoldier's 190-domain `category-ir`), and its
         * `geosite:category-ads` (858 domains) is the rewrite target
         * of the 200k-domain cap workaround (see DMcoreConfig) — the
         * fork's `category-ads-all` (258,048 domains, verified
         * 2026-12-11 against release 202612102003) is over the
         * DMcore 200,000-domain per-entry cap, exactly like
         * Loyalsoldier's (212,101), so the emit-time rewrite still
         * applies and the default stays safe. Loyalsoldier stays
         * available as a source choice, and v2fly is the upstream
         * fallback. Verified URLs (2026-12-11):
         * - FDeghy release: https://github.com/FDeghy/Iran-v2ray-rules/releases/latest/download/{geoip,geosite}.dat
         * - FDeghy jsDelivr: https://cdn.jsdelivr.net/gh/FDeghy/Iran-v2ray-rules@release/{geoip,geosite}.dat
         *   (both .sha256sum files served too, HTTP 200).
         */
        enum class GeoSource(val id: String) {
            FDEGHY("fdeghy"),
            LOYALSOLDIER("loyalsoldier"),
            V2FLY("v2fly");

            companion object {
                fun fromId(id: String?): GeoSource =
                    values().firstOrNull { it.id == id } ?: FDEGHY
            }
        }

        /** The URL each asset downloads from unless the user set another (3.2.11, PattNG UserAssetUrlActivity). */
        const val DEFAULT_GEOIP_URL = "https://cdn.jsdelivr.net/gh/FDeghy/Iran-v2ray-rules@release/geoip.dat"
        const val DEFAULT_GEOSITE_URL = "https://cdn.jsdelivr.net/gh/FDeghy/Iran-v2ray-rules@release/geosite.dat"
        /** The previous default (Loyalsoldier), still a source choice. */
        const val LOYALSOLDIER_GEOIP_URL = "https://cdn.jsdelivr.net/gh/Loyalsoldier/v2ray-rules-dat@release/geoip.dat"
        const val LOYALSOLDIER_GEOSITE_URL = "https://cdn.jsdelivr.net/gh/Loyalsoldier/v2ray-rules-dat@release/geosite.dat"

        /**
         * Per file, per source: (download URL, checksum URL or null).
         * First entry is the jsDelivr mirror, second is GitHub itself.
         * - geoip.dat: https://github.com/v2fly/geoip/releases/latest/download/geoip.dat
         * - geosite.dat: https://github.com/v2fly/domain-list-community/releases/latest/download/dlc.dat
         *   (dlc.dat IS the geosite.dat file, renamed on save)
         */
        private val GEOIP_SOURCES_BY_SOURCE: Map<GeoSource, List<Pair<String, String?>>> = mapOf(
            GeoSource.FDEGHY to listOf(
                "https://cdn.jsdelivr.net/gh/FDeghy/Iran-v2ray-rules@release/geoip.dat" to
                    "https://cdn.jsdelivr.net/gh/FDeghy/Iran-v2ray-rules@release/geoip.dat.sha256sum",
                "https://github.com/FDeghy/Iran-v2ray-rules/releases/latest/download/geoip.dat" to
                    "https://github.com/FDeghy/Iran-v2ray-rules/releases/latest/download/geoip.dat.sha256sum",
            ),
            GeoSource.LOYALSOLDIER to listOf(
                // 1.0.1.2 (#95): jsDelivr publishes the .sha256sum files
                // too (verified live) — the primary mirror is now verified
                // like the GitHub source.
                "https://cdn.jsdelivr.net/gh/Loyalsoldier/v2ray-rules-dat@release/geoip.dat" to
                    "https://cdn.jsdelivr.net/gh/Loyalsoldier/v2ray-rules-dat@release/geoip.dat.sha256sum",
                "https://github.com/v2fly/geoip/releases/latest/download/geoip.dat" to
                    "https://github.com/v2fly/geoip/releases/latest/download/geoip.dat.sha256sum",
            ),
            GeoSource.V2FLY to listOf(
                // No jsDelivr fallback: the v2fly repos' jsDelivr
                // release-branch mirror was not verified, so the
                // single GitHub source stands on its own.
                "https://github.com/v2fly/geoip/releases/latest/download/geoip.dat" to
                    "https://github.com/v2fly/geoip/releases/latest/download/geoip.dat.sha256sum",
            ),
        )
        private val GEOSITE_SOURCES_BY_SOURCE: Map<GeoSource, List<Pair<String, String?>>> = mapOf(
            GeoSource.FDEGHY to listOf(
                "https://cdn.jsdelivr.net/gh/FDeghy/Iran-v2ray-rules@release/geosite.dat" to
                    "https://cdn.jsdelivr.net/gh/FDeghy/Iran-v2ray-rules@release/geosite.dat.sha256sum",
                "https://github.com/FDeghy/Iran-v2ray-rules/releases/latest/download/geosite.dat" to
                    "https://github.com/FDeghy/Iran-v2ray-rules/releases/latest/download/geosite.dat.sha256sum",
            ),
            GeoSource.LOYALSOLDIER to listOf(
                "https://cdn.jsdelivr.net/gh/Loyalsoldier/v2ray-rules-dat@release/geosite.dat" to
                    "https://cdn.jsdelivr.net/gh/Loyalsoldier/v2ray-rules-dat@release/geosite.dat.sha256sum",
                "https://github.com/v2fly/domain-list-community/releases/latest/download/dlc.dat" to
                    "https://github.com/v2fly/domain-list-community/releases/latest/download/dlc.dat.sha256sum",
            ),
            GeoSource.V2FLY to listOf(
                // No jsDelivr fallback: the v2fly repos' jsDelivr
                // release-branch mirror was not verified, so the
                // single GitHub source stands on its own.
                "https://github.com/v2fly/domain-list-community/releases/latest/download/dlc.dat" to
                    "https://github.com/v2fly/domain-list-community/releases/latest/download/dlc.dat.sha256sum",
            ),
        )
    }
}
