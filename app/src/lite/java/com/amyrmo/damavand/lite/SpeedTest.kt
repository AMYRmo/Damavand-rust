package com.amyrmo.damavand.lite

import android.os.SystemClock
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Speed test through the LIVE tunnel (Wave B, items 2 + 9).
 *
 * Everything runs through the tunnel's own SOCKS port — the same
 * live-SOCKS path the service's health probe uses — so the numbers
 * are the tunnel's throughput, never the phone's direct internet.
 * There is deliberately no "test outside the tunnel" mode: when
 * the tunnel is down the ViewModel refuses to run at all, and the
 * screen says so instead of measuring the wrong thing.
 *
 * Download is a capped Cloudflare speed-test fetch (25 MB / 15 s,
 * whichever ends first); upload is a chunked POST to the matching
 * Cloudflare endpoint (16 MB / 10 s). Latency is the median of
 * three tiny generate_204 fetches through the same proxy. An upload
 * that fails outright reads as -1 (shown as "—"), not as a failed
 * test — the download is the measurement that matters.
 *
 * All network calls run on Dispatchers.IO (the ViewModel's job);
 * the loops check cancellation per chunk, so cancelling ends the
 * test promptly while data is flowing (a stalled read still waits
 * out its socket timeout).
 */
object SpeedTest {

    enum class Phase { LATENCY, DOWNLOAD, UPLOAD }

    data class Result(
        val downBytesPerSec: Long,
        val upBytesPerSec: Long,
        val pingMs: Long,
    )

    private const val DOWNLOAD_URL = "https://speed.cloudflare.com/__down?bytes=25000000"
    private const val UPLOAD_URL = "https://speed.cloudflare.com/__up"
    private const val PING_URL = "https://www.google.com/generate_204"
    private const val DOWNLOAD_MAX_MS = 15_000L
    private const val UPLOAD_MAX_MS = 10_000L
    private const val UPLOAD_MAX_BYTES = 16L * 1024 * 1024
    private const val CHUNK = 64 * 1024

    private fun proxy(port: Int) =
        Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port))

    /** Latency: median of three tiny fetches through the tunnel, -1 when all fail. */
    private suspend fun measureLatency(port: Int): Long {
        val samples = mutableListOf<Long>()
        repeat(3) {
            currentCoroutineContext().ensureActive()
            try {
                val conn = URL(PING_URL).openConnection(proxy(port)) as HttpURLConnection
                conn.connectTimeout = 5000
                conn.readTimeout = 5000
                conn.instanceFollowRedirects = false
                try {
                    val t0 = SystemClock.elapsedRealtime()
                    val code = conn.responseCode
                    if (code == 204 || code == 200) {
                        samples += SystemClock.elapsedRealtime() - t0
                    }
                } finally {
                    conn.disconnect()
                }
            } catch (_: Exception) {
                // One failed sample is not a failed test — the median
                // of the rest still says something.
            }
        }
        val sorted = samples.sorted()
        return sorted.getOrNull(sorted.size / 2) ?: -1
    }

    /** Timed download through the tunnel; [onRate] gets the live bytes/sec. */
    private suspend fun measureDownload(port: Int, onRate: (Long) -> Unit): Long {
        val conn = URL(DOWNLOAD_URL).openConnection(proxy(port)) as HttpURLConnection
        conn.connectTimeout = 8000
        conn.readTimeout = 8000
        conn.instanceFollowRedirects = true
        var total = 0L
        val t0 = SystemClock.elapsedRealtime()
        try {
            conn.inputStream.use { input ->
                val buf = ByteArray(CHUNK)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    if (SystemClock.elapsedRealtime() - t0 >= DOWNLOAD_MAX_MS) break
                    val n = input.read(buf)
                    if (n <= 0) break
                    total += n
                    val dt = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1)
                    onRate(total * 1000 / dt)
                }
            }
        } finally {
            conn.disconnect()
        }
        val dtMs = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1)
        return total * 1000 / dtMs
    }

    /** Timed chunked upload through the tunnel; [onRate] gets the live bytes/sec. */
    private suspend fun measureUpload(port: Int, onRate: (Long) -> Unit): Long {
        val conn = URL(UPLOAD_URL).openConnection(proxy(port)) as HttpURLConnection
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.setChunkedStreamingMode(CHUNK)
        conn.connectTimeout = 8000
        conn.readTimeout = 8000
        val chunk = ByteArray(CHUNK)
        var written = 0L
        val t0 = SystemClock.elapsedRealtime()
        try {
            conn.outputStream.use { out ->
                while (written < UPLOAD_MAX_BYTES) {
                    currentCoroutineContext().ensureActive()
                    if (SystemClock.elapsedRealtime() - t0 >= UPLOAD_MAX_MS) break
                    out.write(chunk)
                    written += CHUNK
                    val dt = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1)
                    onRate(written * 1000 / dt)
                }
                out.flush()
            }
            // Drain the response so the POST is not cut off mid-flight.
            runCatching { conn.responseCode }
        } finally {
            conn.disconnect()
        }
        val dtMs = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1)
        return written * 1000 / dtMs
    }

    /**
     * Full test: latency, then download, then upload. [onProgress]
     * reports the phase plus the live down/up rates so the screen can
     * show movement while the test runs.
     */
    suspend fun run(port: Int, onProgress: (Phase, Long, Long) -> Unit): Result {
        onProgress(Phase.LATENCY, 0, 0)
        val ping = measureLatency(port)
        onProgress(Phase.DOWNLOAD, 0, 0)
        val down = measureDownload(port) { rate -> onProgress(Phase.DOWNLOAD, rate, 0) }
        onProgress(Phase.UPLOAD, down, 0)
        val up = runCatching {
            measureUpload(port) { rate -> onProgress(Phase.UPLOAD, down, rate) }
        }.getOrDefault(-1)
        return Result(down, up, ping)
    }
}
