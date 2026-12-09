package com.amyrmo.damavand.lite.ui.theme

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** Persian digits + one format everywhere (design spec §8.1). */
object LiteFormat {

    /**
     * 3.2.0: false in the English UI — digits and units stay Latin.
     * Set by [com.amyrmo.damavand.lite.LocaleHelper] when the locale
     * is applied; defaults to Persian (the app's first language).
     *
     * 1.0.7 (U-20): a plain var — Compose never observed it, so a
     * language change without recreate mixed Latin and Persian
     * digits. State now, so every reader recomposes on change.
     */
    var persianDigits by mutableStateOf(true)

    private val LATIN_DIGITS = "0123456789"
    private val PERSIAN_DIGITS = "۰۱۲۳۴۵۶۷۸۹"

    /** Convert Latin digits to Persian digits and '.' to '٫' — a
     *  no-op in the English UI (persianDigits = false). */
    fun toPersian(text: String): String {
        if (!persianDigits) return text
        val sb = StringBuilder(text.length)
        for (c in text) {
            when {
                c in LATIN_DIGITS -> sb.append(PERSIAN_DIGITS[LATIN_DIGITS.indexOf(c)])
                c == '.' -> sb.append('٫')
                else -> sb.append(c)
            }
        }
        return sb.toString()
    }

    private fun oneDecimal(value: Double): String {
        // 1.0.7 (U-20): the old (value * 10).toLong() TRUNCATED —
        // 12.49 read "12.4". Round instead.
        val rounded = kotlin.math.round(value * 10) / 10.0
        val s = if (rounded == rounded.toLong().toDouble()) {
            rounded.toLong().toString()
        } else {
            String.format(java.util.Locale.US, "%.1f", rounded)
        }
        return toPersian(s)
    }

    /** Bytes/sec → "۱۲٫۴ مگابیت" (Mbps) or "۱٫۲ گیگابیت" (≥ 1000 Mbps).
     *  1.0.28 (audit-1027 #266): delegates to [formatRate] so the two
     *  homes cannot drift again — Summit's StatsRow reads formatRate
     *  directly; StatsScreen still uses this single-string form. */
    fun formatSpeed(bytesPerSec: Long): String {
        val (value, unit) = formatRate(bytesPerSec)
        return "${toPersian(value)} $unit"
    }

    /** Bytes → "۳۲۴ کیلوبایت" (< 1 MB), "۱۸٫۲ مگابایت" or "۱٫۲ گیگابایت" (≥ 1024 MB).
     *  3.1.2: small live sessions used to round to "۰ مگابایت" and look dead.
     *  3.2.30: 1024-based — panels (3x-ui, Remnawave) count a "GB" as 1024^3 bytes,
     *  so 100 GiB must read "۱۰۰ گیگابایت", not "۱۰۷٫۳". Speeds stay decimal (Mbps).
     *  1.0.11 (§10.4a, ZedSecure): a "B" tier below 1 KiB, GB at two
     *  decimals, and the whole value wrapped in a left-to-right
     *  isolate so the number never reorders inside Persian text. */
    fun formatVolume(bytes: Long): String {
        val text = when {
            // 1.0.20 (audit): zero used to read Latin "0 B" in the
            // Persian UI — run it through toPersian like every tier.
            bytes <= 0 -> "${toPersian("0")} B"
            bytes < 1024 -> "${toPersian(bytes.toString())} B"
            else -> {
                val kb = bytes / 1024.0
                if (!persianDigits) {
                    if (kb < 1024) "${oneDecimal(kb)} KB"
                    else {
                        val mb = kb / 1024.0
                        if (mb >= 1024) "${twoDecimal(mb / 1024)} GB"
                        else "${oneDecimal(mb)} MB"
                    }
                } else {
                    if (kb < 1024) "${oneDecimal(kb)} کیلوبایت"
                    else {
                        val mb = kb / 1024.0
                        if (mb >= 1024) "${twoDecimal(mb / 1024)} گیگابایت"
                        else "${oneDecimal(mb)} مگابایت"
                    }
                }
            }
        }
        // Left-to-right isolate (U+2066 … U+2069): the number + unit
        // stay in order when embedded in a Persian sentence.
        return "\u2066$text\u2069"
    }

    /** Two decimals, rounded — the GB tier of [formatVolume] (1.0.11). */
    private fun twoDecimal(value: Double): String {
        val rounded = kotlin.math.round(value * 100) / 100.0
        val s = if (rounded == rounded.toLong().toDouble()) {
            rounded.toLong().toString()
        } else {
            String.format(java.util.Locale.US, "%.2f", rounded)
        }
        return toPersian(s)
    }

    /** Ping ms → "۸۱ ms" (integer). */
    fun formatPing(ms: Long): String = "${toPersian(ms.toString())} ms"

    /**
     * One ping quality rule for every chip (1.0.7, U-14): 0 good
     * (<150 ms), 1 fair (≤300 ms), 2 poor. The Home chip, the
     * Servers chip and the connection pill used three different
     * thresholds before — the same 350 ms server read red in one
     * place and grey in another.
     */
    fun pingLevel(ms: Long): Int = when {
        ms < 150 -> 0
        ms <= 300 -> 1
        else -> 2
    }

    /** Percent 0–100 — "۷۳٪" in Persian, "73%" in English. */
    fun formatPercent(percent: Int): String =
        "${toPersian(percent.toString())}${if (persianDigits) "٪" else "%"}"

    /** Seconds → "MM:SS" (or "H:MM:SS" past one hour). The caller
     *  converts digits via [toPersian] (the Portal door does). */
    fun formatElapsed(seconds: Int): String {
        val s = seconds.coerceAtLeast(0)
        val h = s / 3600
        val m = (s % 3600) / 60
        val sec = s % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, sec)
        else "%02d:%02d".format(m, sec)
    }

    /** Bytes/sec → (value, unit): ("12.4", "Mbps") / ("1.2", "Gbps").
     *  The value is raw Latin digits — the caller converts via
     *  [toPersian] (the Portal FlowMeter does). */
    fun formatRate(bytesPerSec: Long): Pair<String, String> {
        // 1.0.26: under 1 Mbps show KB/s — a slow-but-flowing tunnel
        // (tens of KB/s on DPI-throttled paths) used to round to
        // "0 Mbps" and read as dead. Mbps/Gbps above 1 Mbps unchanged.
        // 1.0.28 (audit-1027 one-liner): bytesPerSec <= 0 is not a
        // slow tunnel, it is no traffic — the Mbps tier ("0 مگابیت"),
        // not "0 کیلوبایت/ثانیه".
        val mbps = bytesPerSec * 8.0 / 1_000_000.0
        if (bytesPerSec > 0 && mbps < 1.0) {
            val kbs = bytesPerSec / 1024.0
            val rounded = kotlin.math.round(kbs * 10) / 10.0
            val value = if (rounded == rounded.toLong().toDouble()) rounded.toLong().toString()
            else String.format(java.util.Locale.US, "%.1f", rounded)
            val unit = if (persianDigits) "کیلوبایت/ثانیه" else "KB/s"
            return value to unit
        }
        val raw = if (mbps >= 1000) mbps / 1000 else mbps
        // 1.0.7 (U-20): round, not truncate (same fix as oneDecimal).
        val rounded = kotlin.math.round(raw * 10) / 10.0
        val value = if (rounded == rounded.toLong().toDouble()) rounded.toLong().toString()
        else String.format(java.util.Locale.US, "%.1f", rounded)
        val unit = if (mbps >= 1000) {
            if (persianDigits) "گیگابیت" else "Gbps"
        } else {
            if (persianDigits) "مگابیت" else "Mbps"
        }
        return value to unit
    }
}
