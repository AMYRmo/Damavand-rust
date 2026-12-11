package com.amyrmo.damavand.lite

/**
 * Subscription response-header parsing + update scheduling (1.0.9,
 * ZedSecure 3.2.0 `domain/config/SubscriptionHeaders.kt`, ported
 * verbatim except for the Damavand package and the [SubUserInfo]
 * meta type — the rules are ZedSecure's, including the ones
 * Damavand used to get wrong:
 *
 * - `subscription-userinfo` splits on `;` AND `,`; numbers parse as
 *   Double then toLong (panels send `1.5e9`-style values); NaN /
 *   negative / ≥ Long.MAX_VALUE are dropped, not clamped.
 * - `total <= 0` is dropped (not reported); `expire <= 0` dropped.
 * - `expire` is seconds by default, milliseconds when ≥ 10¹¹ — the
 *   stored `expireAt` is always ms; this is the one place the
 *   seconds→ms conversion happens.
 * - `support-url` / `profile-web-page-url` are SEPARATE headers
 *   (Damavand 3.2.1 used to read them from inside the userinfo
 *   value, which panels never send).
 * - `profile-title` decodes exactly like ZedSecure's `decodeTitle`
 *   (Damavand already had this verbatim as `decodeProfileTitle` —
 *   it now lives here, as [decodeTitle]).
 */
object SubscriptionHeaders {

    /** Parse every subscription header from one response. The
     * [headers] map is keyed case-insensitively (header names are
     * lowercased first). */
    fun parse(headers: Map<String, String>): SubUserInfo {
        val byName = headers.entries.associate { (k, v) -> k.trim().lowercase() to v }
        val info = byName["subscription-userinfo"]?.let { parseUserInfo(it).copy(userinfoReported = true) }
        return SubUserInfo(
            upload = info?.upload,
            download = info?.download,
            total = info?.total,
            expireAt = info?.expireAt,
            title = byName["profile-title"]?.let(::decodeTitle).orEmpty(),
            updateIntervalHours = byName["profile-update-interval"]?.let(::parseInterval),
            supportUrl = byName["support-url"]?.let(::httpUrlOrNull).orEmpty(),
            websiteUrl = byName["profile-web-page-url"]?.let(::httpUrlOrNull).orEmpty(),
        )
    }

    /** Parse a `subscription-userinfo` header value. */
    fun parseUserInfo(value: String): SubUserInfo {
        val fields = value.split(';', ',')
            .mapNotNull { part ->
                val eq = part.indexOf('=')
                if (eq <= 0) return@mapNotNull null
                val key = part.substring(0, eq).trim().lowercase()
                val raw = part.substring(eq + 1).trim()
                // Audit (#45): parse integers as Long first — Double
                // loses exactness above 2^53 — and reject absurd
                // values instead of letting them wrap later.
                val number = raw.toLongOrNull()?.takeIf { it >= 0 }
                    ?: raw.toDoubleOrNull()
                        ?.takeIf { !it.isNaN() && it >= 0 && it < Long.MAX_VALUE.toDouble() }
                        ?.toLong()
                    ?: return@mapNotNull null
                key to number
            }
            .toMap()
        return SubUserInfo(
            upload = fields["upload"],
            download = fields["download"],
            total = fields["total"]?.takeIf { it > 0 },
            expireAt = fields["expire"]?.takeIf { it > 0 }?.let { seconds ->
                // A value ≥ 100_000_000_000 is already milliseconds.
                // Audit (#45): seconds * 1000 must not wrap negative.
                if (seconds >= 100_000_000_000L) seconds
                else if (seconds > Long.MAX_VALUE / 1000) Long.MAX_VALUE
                else seconds * 1000
            },
        )
    }

    /** Decode a `profile-title` header value (ZedSecure verbatim):
     * a `base64:` prefix decodes as standard Base64, then URL-safe;
     * a Latin-1 string with high bytes re-decodes as UTF-8; anything
     * else is used raw. At most 60 chars, whitespace collapsed.
     * 1.0.5: a decoded title must never carry the replacement
     * character — a panel that sends a mangled emoji (bad UTF-8 in
     * the base64 payload) showed as "NIGHTLINE ◆? FREE". A base64
     * decode that yields U+FFFD falls through to the other decoder,
     * and any U+FFFD left in the result is stripped, so the name
     * reads clean instead of showing a broken glyph. */
    fun decodeTitle(value: String): String? {
        val raw = value.trim()
        if (raw.isEmpty()) return null
        val decoded = if (raw.startsWith("base64:", ignoreCase = true)) {
            val payload = raw.substring("base64:".length).trim()
            val std = runCatching {
                java.util.Base64.getDecoder().decode(payload).decodeToString()
            }.getOrNull()?.takeIf { '\uFFFD' !in it }
            std ?: runCatching {
                java.util.Base64.getUrlDecoder().decode(payload).decodeToString()
            }.getOrNull()?.takeIf { '\uFFFD' !in it } ?: return null
        } else if (raw.all { it.code < 256 } && raw.any { it.code >= 128 }) {
            val bytes = ByteArray(raw.length) { raw[it].code.toByte() }
            // 1.0.16 (audit DATA-11): when the UTF-8 re-decode of a
            // Latin-1-mojibake title yields U+FFFD, the old code fell
            // back to the mojibake itself — return null like the
            // base64 branch, so the previous clean title is kept.
            bytes.decodeToString().takeIf { '�' !in it } ?: return null
        } else {
            raw
        }
        val cleaned = decoded.trim().replace(Regex("\\s+"), " ").replace("\uFFFD", "")
        // Audit (#44): .take(60) can split a surrogate pair and
        // leave a lone surrogate in the title — truncate by code
        // point instead.
        val truncated = buildString {
            var count = 0
            var i = 0
            while (i < cleaned.length && count < MAX_TITLE) {
                val cp = cleaned.codePointAt(i)
                appendCodePoint(cp)
                i += Character.charCount(cp)
                count++
            }
        }
        return truncated.takeIf { it.isNotEmpty() }
    }

    // Audit (#44): a sub-hour interval (0.5 h) used to parse to 0
    // and be dropped — clamp to the 1 h minimum instead.
    private fun parseInterval(value: String): Int? {
        val hours = value.trim().toDoubleOrNull() ?: return null
        if (hours <= 0) return null
        return if (hours < 1) 1 else hours.toInt().coerceAtMost(168)
    }

    private fun httpUrlOrNull(value: String): String? {
        val v = value.trim()
        return v.takeIf {
            (it.startsWith("https://", ignoreCase = true) || it.startsWith("http://", ignoreCase = true)) &&
                it.length > "https://".length && it.none(Char::isWhitespace)
        }
    }

    private const val MAX_TITLE = 60
}

/**
 * Per-subscription update scheduling (1.0.9, ZedSecure 3.2.0
 * `SubscriptionSchedule`, verbatim): a sub's interval never exceeds
 * the global one, clamped 1..168 h; a sub is due 10 minutes before
 * its interval elapses, so the periodic worker usually catches it;
 * the background period is the minimum interval across enabled subs.
 *
 * Wave B (1.0.31): a user-set [Subscription.updateIntervalOverrideHours]
 * wins outright (clamped 1..168) — it is the one interval the user
 * chose for this subscription, so neither the panel header nor the
 * global setting may shrink it. Without an override the ZedSecure
 * rule stands: min(panel header, global).
 */
object SubscriptionSchedule {
    private const val EARLY_SLACK_MS = 10 * 60 * 1000L

    fun intervalHours(sub: Subscription, globalHours: Int): Int =
        sub.updateIntervalOverrideHours?.coerceIn(1, 168)
            ?: minOf(sub.updateIntervalHours ?: globalHours, globalHours).coerceIn(1, 168)

    fun isDue(sub: Subscription, globalHours: Int, nowMs: Long): Boolean {
        if (!sub.autoUpdate || sub.url.isBlank() || sub.isGroup) return false
        if (sub.lastUpdated <= 0L) return true
        return nowMs - sub.lastUpdated >= intervalHours(sub, globalHours) * 3_600_000L - EARLY_SLACK_MS
    }

    fun periodHours(subscriptions: List<Subscription>, globalHours: Int): Int =
        subscriptions.filter { it.autoUpdate && !it.isGroup }
            .minOfOrNull { intervalHours(it, globalHours) }
            ?: globalHours.coerceIn(1, 168)
}
