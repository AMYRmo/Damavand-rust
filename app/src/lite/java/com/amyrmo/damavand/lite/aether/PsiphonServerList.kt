package com.amyrmo.damavand.lite.aether

import android.content.Context
import android.util.Base64
import com.amyrmo.damavand.lite.AppLog
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Locale
import java.util.zip.InflaterInputStream
import org.json.JSONObject

/**
 * The server list Psiphon's client starts with (3.2.11, PattNG full
 * parity — a faithful port of PattNG's PsiphonServerList). It is the
 * signed, compressed list the client downloads for itself, kept in the
 * app's asset folder as psiphon_servers.dat: every build ships the
 * newest one, and the Asset files screen updates or replaces it like
 * the geo files. The client takes it only as a plain file of server
 * entries, so the list is checked and unpacked beside the identity
 * files once per version of the file. A list without Psiphon's
 * signature is not handed on: the client trusts what it is given, and
 * the file can be replaced by hand.
 *
 * Lite adaptations:
 * - org.json instead of Gson (Lite has no Gson dependency).
 * - android.util.Base64 instead of kotlin.io.encoding.Base64.
 * - The region memory (PattNG's MMKV PREF_PSIPHON_REGIONS) is not
 *   kept: Lite has no store for it, and the exit-location field is
 *   free text. The pure region readers are kept.
 */
object PsiphonServerList {
    private const val TAG = "PsiphonServerList"

    /** Cap on the decompressed server list (audit root #10). */
    private const val MAX_UNPACKED_BYTES = 64 * 1024 * 1024L

    /** Psiphon's public key for its server list, the one its client checks downloads with; the core carries the same key. */
    internal const val SIGNING_KEY =
        "MIICIDANBgkqhkiG9w0BAQEFAAOCAg0AMIICCAKCAgEAt7Ls+/39r+T6zNW7GiVpJfzq/xvL9SBH" +
        "5rIFnk0RXYEYavax3WS6HOD35eTAqn8AniOwiH+DOkvgSKF2caqk/y1dfq47Pdymtwzp9ikpB1C5" +
        "OfAysXzBiwVJlCdajBKvBZDerV1cMvRzCKvKwRmvDmHgphQQ7WfXIGbRbmmk6opMBh3roE42Kcot" +
        "LFtqp0RRwLtcBRNtCdsrVsjiI1Lqz/lH+T61sGjSjQ3CHMuZYSQJZo/KrvzgQXpkaCTdbObxHqb6" +
        "/+i1qaVOfEsvjoiyzTxJADvSytVtcTjijhPEV6XskJVHE1Zgl+7rATr/pDQkw6DPCNBS1+Y6fy7G" +
        "stZALQXwEDN/qhQI9kWkHijT8ns+i1vGg00Mk/6J75arLhqcodWsdeG/M/moWgqQAnlZAGVtJI1O" +
        "geF5fsPpXu4kctOfuZlGjVZXQNW34aOzm8r8S0eVZitPlbhcPiR4gT/aSMz/wd8lZlzZYsje/Jr8" +
        "u/YtlwjjreZrGRmG8KMOzukV3lLmMppXFMvl4bxv6YFEmIuTsOhbLTwFgh7KYNjodLj/LsqRVfwz" +
        "31PgWQFTEPICV7GCvgVlPRxnofqKSjgTWI4mxDhBpVcATvaoBl1L/6WLbFvBsoAUBItWwctO2xal" +
        "KxF5szhGm8lccoc5MZr8kfE0uxMgsxz4er68iCID+rsCAQM="
    const val SERVERS_DAT = "psiphon_servers.dat"
    const val SERVERS_STAMP = "psiphon_servers.stamp"

    /** The address the Psiphon client downloads its server list from (PattNG AppConfig.PSIPHON_SERVERS_URL). */
    const val PSIPHON_SERVERS_URL = "https://s3.amazonaws.com//psiphon/web/mjr4-p23r-puwl/server_list_compressed"

    private const val ENTRIES_FILE = "psiphon-servers.txt"

    /** The core's line with what Psiphon reported as AvailableEgressRegions: the countries of every server it knows. */
    private val leavesFrom = Regex("""psiphon can leave from: ([A-Z]{2}(?: [A-Z]{2})*)\s*$""")
    private const val SOURCE_MARK = "psiphon-servers.source"

    /** Serialises entriesFile(): startProcess (lifecycle executor) and psiphonRegions (IO thread) unpack concurrently. */
    private val entriesLock = Any()

    /**
     * The entries file for the list in [assetDir], unpacked into [workDir] when the list is new
     * or has changed since; the entries kept from before when the list there cannot be used, with
     * the reason given to [onProblem], and null when there is no list at all.
     */
    fun entriesFile(assetDir: File, workDir: File, signingKey: String = SIGNING_KEY, onProblem: (IOException) -> Unit = {}): File? {
        // 1.0.20 (audit): two concurrent unpacks used to race the
        // rename — the loser's `entries.delete()` removed the
        // winner's freshly installed file, leaving NO entries file
        // for a core starting right after. Serialise the whole
        // unpack and move atomically.
        synchronized(entriesLock) {
            return entriesFileLocked(assetDir, workDir, signingKey, onProblem)
        }
    }

    private fun entriesFileLocked(assetDir: File, workDir: File, signingKey: String = SIGNING_KEY, onProblem: (IOException) -> Unit = {}): File? {
        val source = File(assetDir, SERVERS_DAT)
        if (!source.isFile) return null
        val entries = File(workDir, ENTRIES_FILE)
        val mark = File(workDir, SOURCE_MARK)
        val stamp = "${source.length()}:${source.lastModified()}"
        // 1.0.7 (A-9): a matching stamp used to return the cached
        // entries with NO content check — a truncated/corrupt file
        // was used forever. Validate first; a bad cache falls
        // through to a fresh unpack.
        if (entries.isFile && mark.isFile && runCatching { mark.readText() }.getOrNull() == stamp) {
            if (isValidEntries(runCatching { entries.readText() }.getOrNull())) return entries
            AppLog.w(TAG, "PsiphonServerList: cached entries failed validation; re-unpacking")
        }
        return try {
            val text = unpack(source.readBytes(), signingKey)
            // The daemon and the editor may both unpack a new list; each writes under a name of its own.
            val fresh = File(workDir, "$ENTRIES_FILE.${System.nanoTime()}.new")
            try {
                fresh.writeText(text)
                java.nio.file.Files.move(
                    fresh.toPath(), entries.toPath(),
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                )
            } finally {
                // A failed move leaves the temp behind; never leave a
                // half-installed file for the next unpack to trip on.
                runCatching { if (fresh.exists()) fresh.delete() }
            }
            mark.writeText(stamp)
            entries
        } catch (e: IOException) {
            onProblem(e)
            // 1.0.7 (A-9): the old fallback returned the cached
            // entries unchecked — only keep them when they validate.
            entries.takeIf { it.isFile && isValidEntries(runCatching { it.readText() }.getOrNull()) }
        }
    }

    /**
     * Whether [text] reads as a Psiphon entries file (1.0.7, A-9): at
     * least one entry, and every non-blank line a hex-encoded
     * "address port secret certificate {json}" line. A truncated or
     * half-written file fails this.
     */
    internal fun isValidEntries(text: String?): Boolean {
        if (text.isNullOrBlank()) return false
        var valid = 0
        var total = 0
        for (line in text.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            total++
            if (isEntryLine(trimmed)) valid++
        }
        return valid > 0 && valid == total
    }

    private fun isEntryLine(line: String): Boolean {
        if (line.isEmpty() || line.length % 2 != 0) return false
        val bytes = ByteArray(line.length / 2)
        for (index in bytes.indices) {
            val high = Character.digit(line[2 * index], 16)
            val low = Character.digit(line[2 * index + 1], 16)
            if (high < 0 || low < 0) return false
            bytes[index] = ((high shl 4) or low).toByte()
        }
        return bytes.toString(Charsets.UTF_8).split(' ', limit = 5).size == 5
    }

    /**
     * When the bundled list was published, from the stamp the build writes beside it: the seconds
     * since the epoch of the download's Last-Modified header, as millis; 0 without a usable stamp.
     */
    fun publishedAt(stamp: String?): Long = stamp?.trim()?.toLongOrNull()?.takeIf { it > 0 }?.times(1000) ?: 0L

    /**
     * Whether the bundled list, published at [publishedAt], goes over [copy] in the asset folder:
     * when there is no copy, or when the list was published after the copy was made and the copy
     * is not a file the user picked. A copy's time is when it was downloaded or, for one the app
     * copied out, when its list was published; a download holds the list as published up to that
     * moment, so a later publication is a newer list and an earlier one is not.
     */
    fun bundledListGoesOver(copy: File, publishedAt: Long, keptByUser: Boolean): Boolean =
        !copy.exists() || (!keptByUser && publishedAt > copy.lastModified())

    /**
     * Audit (#64): the user-picked marker. GeoDownloader records
     * whether the copy in the asset dir came from a user-picked
     * download (custom URL) in a sidecar file, so a newer bundled
     * list never silently replaces a deliberately chosen one.
     */
    private const val USER_PICKED_MARKER = "psiphon_servers.dat.user-picked"

    fun isKeptByUser(assetDir: File): Boolean =
        File(assetDir, USER_PICKED_MARKER).exists()

    fun markKeptByUser(assetDir: File, kept: Boolean) {
        runCatching {
            val marker = File(assetDir, USER_PICKED_MARKER)
            if (kept) {
                assetDir.mkdirs()
                marker.writeText("user-picked")
            } else {
                marker.delete()
            }
        }
    }

    /**
     * The exit countries the servers in [entries] offer, as ISO 3166-1 alpha-2 codes, sorted. An
     * entry is one hex-encoded line, "address port secret certificate {json}", with the region in
     * the JSON; a line that does not read is skipped. Psiphon reports the same set, from the
     * servers it knows, as AvailableEgressRegions, and takes one of them as EgressRegion.
     */
    fun regions(entries: String): Set<String> = entries.lineSequence().mapNotNullTo(sortedSetOf()) { regionOf(it.trim()) }

    private fun regionOf(line: String): String? {
        if (line.isEmpty() || line.length % 2 != 0) return null
        val bytes = ByteArray(line.length / 2)
        for (index in bytes.indices) {
            val high = Character.digit(line[2 * index], 16)
            val low = Character.digit(line[2 * index + 1], 16)
            if (high < 0 || low < 0) return null
            bytes[index] = ((high shl 4) or low).toByte()
        }
        val json = bytes.toString(Charsets.UTF_8).split(' ', limit = 5).getOrNull(4) ?: return null
        val region = try {
            JSONObject(json).optString("region").takeIf { it.isNotEmpty() }
        } catch (_: Exception) {
            null
        }
        return region?.trim()?.uppercase(Locale.ROOT)?.takeIf { it.length == 2 && it.all(Char::isLetter) }
    }

    /**
     * The countries in [line] when it is the core's report of what Psiphon can leave from, else
     * null. Psiphon reports them at every start, from every server it knows, discovered ones
     * included, so they can name countries the app's own list does not.
     */
    fun regionsOf(line: String): List<String>? = leavesFrom.find(line)?.groupValues?.get(1)?.split(' ')

    /**
     * The region memory (3.2.25, PattNG PsiphonServerList.remember/
     * remembered/forgetRemembered, whose MMKV PREF_PSIPHON_REGIONS
     * Lite does not have): what the core last reported it can leave
     * from, kept in the "aether" prefs as one comma-joined sorted
     * set, in place of the one before — the report is the whole set,
     * so the last one is the truth. Empty before the first report.
     */
    private const val PREFS_NAME = "aether"
    private const val REGIONS_KEY = "psiphon_regions"

    /** Keeps [regions] as Psiphon's last report, in place of the one before. */
    fun remember(context: Context, regions: Collection<String>) {
        val kept = regions.mapNotNull { it.trim().uppercase(Locale.ROOT).takeIf { code -> code.length == 2 && code.all(Char::isLetter) } }.toSortedSet()
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(REGIONS_KEY, kept.joinToString(",")).apply()
    }

    /** Psiphon's last report of the countries it can leave from; empty before the first. */
    fun remembered(context: Context): Set<String> =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(REGIONS_KEY, "").orEmpty().split(',')
            .filterTo(sortedSetOf()) { it.length == 2 }

    /** Forgets the last report, for when the datastore it described is cleared. */
    fun forgetRemembered(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .remove(REGIONS_KEY).apply()
    }

    /**
     * The exit countries the editor offers (3.2.25, PattNG
     * AetherEditorRepository.psiphonRegions): the regions the bundled
     * list's servers offer, plus what the core last reported it can
     * leave from (which can name countries the bundled list does
     * not), sorted, deduped. Runs on IO: it unpacks the list when
     * the stamp changed and reads every entry.
     */
    fun psiphonRegions(context: Context): List<String> {
        val entries = entriesFile(File(context.filesDir, "assets"), AetherEngine.workDir(context))
        val listed = entries?.let { file -> runCatching { regions(file.readText()) }.getOrDefault(emptySet()) }.orEmpty()
        return (listed + remembered(context)).toSortedSet().toList()
    }

    /**
     * The server entries inside [packed], a signed, compressed list as Psiphon writes it; throws
     * when it is not one, or is not signed with [signingKey]. Psiphon names the key by the digest
     * of its text as written, not of the key's bytes, and signs the entry text with it.
     */
    @Throws(IOException::class)
    internal fun unpack(packed: ByteArray, signingKey: String): String {
        // Audit (root #10): the list file is user-replaceable, so
        // decompression must be capped — a small crafted payload
        // could otherwise expand to gigabytes before the signature
        // check and OOM the app. 64 MB matches the download cap and
        // is far above any real server list.
        val text = try {
            InflaterInputStream(ByteArrayInputStream(packed)).use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(32 * 1024)
                var total = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > MAX_UNPACKED_BYTES) {
                        throw IOException("the unpacked list is too large")
                    }
                    out.write(buf, 0, n)
                }
                out.toByteArray().toString(Charsets.UTF_8)
            }
        } catch (e: IOException) {
            if (e.message == "the unpacked list is too large") throw e
            throw IOException("the list is not compressed the way Psiphon writes it", e)
        }
        val json = try {
            JSONObject(text)
        } catch (e: Exception) {
            throw IOException("the list is not the package Psiphon writes", e)
        }
        val data = json.optString("data").takeIf { it.isNotEmpty() } ?: throw IOException("the list carries no entries")
        val keyDigest = json.optString("signingPublicKeyDigest").takeIf { it.isNotEmpty() } ?: throw IOException("the list names no key")
        val signature = json.optString("signature").takeIf { it.isNotEmpty() } ?: throw IOException("the list is not signed")
        try {
            val expected = MessageDigest.getInstance("SHA-256").digest(signingKey.toByteArray(Charsets.US_ASCII))
            if (!Base64.decode(keyDigest, Base64.DEFAULT).contentEquals(expected)) throw IOException("the list is signed with another key")
            val key = KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(Base64.decode(signingKey, Base64.DEFAULT)))
            val verifier = Signature.getInstance("SHA256withRSA")
            verifier.initVerify(key)
            verifier.update(data.toByteArray(Charsets.UTF_8))
            if (!verifier.verify(Base64.decode(signature, Base64.DEFAULT))) throw IOException("the signature of the list does not check out")
        } catch (e: GeneralSecurityException) {
            throw IOException("the signature of the list cannot be checked", e)
        } catch (e: IllegalArgumentException) {
            throw IOException("the list is not encoded the way Psiphon writes it", e)
        }
        if (data.lineSequence().none { it.isNotBlank() }) throw IOException("the list is empty")
        return data
    }
}
