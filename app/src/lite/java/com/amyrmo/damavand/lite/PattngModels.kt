package com.amyrmo.damavand.lite

import kotlinx.serialization.Serializable

/**
 * A subscription (3.1.0, PattNG; rewritten 1.0.9 from ZedSecure
 * 3.2.0; id linkage 1.0.11): a URL with its own name, last refresh
 * time and auto-update flag. Profiles remember which subscription
 * they came from via [Profile.subscriptionId] — the subscription's
 * [id], NOT its URL — so a URL edit touches only this row (ZedSecure
 * `editSubscription`). A manual group is a subscription whose `url`
 * is `""` in ZedSecure; Damavand keeps its `group://<id>` marker URL
 * as the group discriminator (the id is the group's identity either
 * way) — see [ProfileRepository.loadSubscriptions].
 */
@Serializable
data class Subscription(
    /** Stable identity (UUID); "" on files written before 1.0.9 —
     * [ProfileRepository.loadSubscriptions] assigns one on load. */
    val id: String = "",
    val url: String,
    val name: String = "",
    val lastUpdated: Long = 0,
    val autoUpdate: Boolean = true,
    /** Servers added by the last successful update (ZedSecure
     * `serverCount`); 0 = not yet updated. */
    val serverCount: Int = 0,
    // 1.0.9 (ZedSecure): usage from the `subscription-userinfo`
    // response header — null = "the panel did not report it", which
    // is different from 0. [used] is derived, never stored.
    val upload: Long? = null,
    val download: Long? = null,
    val total: Long? = null,
    /** Expiry, epoch MILLISECONDS (ZedSecure `expireAt`); null =
     * not reported. */
    val expireAt: Long? = null,
    /** Per-subscription update interval from the
     * `profile-update-interval` header, hours, clamped ≤ 168;
     * null = use the global interval. */
    val updateIntervalHours: Int? = null,
    /** Wave B (1.0.31): the USER's own per-subscription update
     * interval, hours, clamped 1..168; null = no override (the
     * panel header above, else the global interval, applies).
     * Kept separate from [updateIntervalHours] on purpose: the
     * panel header rewrites that field on every refresh, which
     * would silently discard a hand-set interval. */
    val updateIntervalOverrideHours: Int? = null,
    /** Wave B (1.0.31): fetch this subscription through the
     * local HTTP proxy (the live tunnel) instead of the direct
     * route — for panels the direct route cannot reach. Only
     * honoured while the tunnel is up; with no live proxy the
     * update fails instead of silently going direct. */
    val updateViaProxy: Boolean = false,
    /** Per-subscription link rewrite, applied to every imported
     * link on every update (ZedSecure `SubscriptionPreset`). */
    val preset: SubscriptionPreset = SubscriptionPreset(),
    // 3.2.1: provider links from their own response headers
    // (`profile-web-page-url` / `support-url`); "" = not reported.
    val websiteUrl: String = "",
    val supportUrl: String = "",
    // 3.2.27 (ZedSecure Subscription.title): the panel's
    // `profile-title` response header, base64-decoded; the card
    // shows title ?: name. "" = not reported.
    val title: String = "",
    /**
     * LEGACY (pre-1.0.9): expiry in epoch SECONDS, the old `expire`
     * field. Files written before 1.0.9 decode it here and
     * [ProfileRepository.loadSubscriptions] converts it once into
     * [expireAt] (× 1000) and clears it. Never set on new objects.
     */
    val expire: Long = 0,
) {
    val displayName: String
        get() = name.ifBlank {
            // Audit (#43): strip embedded userinfo — a token or
            // password in the subscription URL used to show as the
            // card title.
            url.substringAfter("://").substringBefore("/").substringBefore("?")
                .substringAfterLast('@', "")
                .ifBlank { url.substringAfter("://").substringBefore("/").substringBefore("?") }
                .ifBlank { url }
        }
    /** Bytes used in total (upload + download), per the panel —
     * null when the panel reported neither. */
    val used: Long?
        get() = if (upload == null && download == null) null
        // Audit (#43): saturate instead of overflowing on absurd
        // panel figures.
        else {
            val u = upload ?: 0L
            val d = download ?: 0L
            if (u > 0 && d > Long.MAX_VALUE - u) Long.MAX_VALUE else u + d
        }
    /** A manual group, not a fetchable subscription. */
    val isGroup: Boolean get() = url.isBlank() || url.startsWith("group://")
}

/**
 * Parsed subscription response headers (1.0.9, ZedSecure
 * `SubscriptionHeaders.parse`): `subscription-userinfo` for the
 * numbers, `profile-title` for the title,
 * `profile-update-interval` for the interval, `support-url` /
 * `profile-web-page-url` for the provider links. All fields null
 * when the panel did not send them — a partial header must not
 * zero the stored figures (1.0.1.2 #89).
 */
data class SubUserInfo(
    val upload: Long? = null,
    val download: Long? = null,
    val total: Long? = null,
    /** Expiry, epoch MILLISECONDS. */
    val expireAt: Long? = null,
    val updateIntervalHours: Int? = null,
    val websiteUrl: String = "",
    val supportUrl: String = "",
    val title: String = "",
    /**
     * Audit (#38b): true when the response actually carried a
     * subscription-userinfo header — withMeta clears usage/expiry
     * only then; a missing header must not zero stored figures.
     */
    val userinfoReported: Boolean = false,
) {
    val isEmpty: Boolean
        get() = upload == null && download == null && total == null &&
            expireAt == null && updateIntervalHours == null &&
            websiteUrl.isBlank() && supportUrl.isBlank() && title.isBlank()
}

/**
 * One custom routing rule (3.1.0, PattNG): [pattern] is a domain
 * (example.com, *.example.com, geosite:…), an IP or a CIDR
 * (1.2.3.4, 10.0.0.0/8, geoip:…); [action] is one of
 * "proxy" / "direct" / "block".
 *
 * Wave B (item 4): a rule imported from a ruleset may also carry
 * [port] / [network] / [protocol] / [process] (PattNG ruleset
 * fields). They are stored on the rule and emitted into the DMcore
 * routing rule (port / network / protocol) so an import survives
 * the round-trip instead of being flattened away. [process] is the
 * exception: DMcore routing has no process condition, so it is
 * preserved on the rule (copy/paste + backup round-trip, shown in
 * the row) but never emitted — a process-only ruleset item still
 * cannot become a live rule.
 */
@Serializable
data class RoutingRule(
    val id: String,
    val name: String,
    val pattern: String,
    val action: String,
    val enabled: Boolean = true,
    // 1.0.6 (PattNG P76, ruleset import): a rule imported from a
    // ruleset with locked=true. Locked rules survive re-imports
    // (an import never deletes or overwrites them) and the UI
    // hides their delete button. Default false, so stored rules
    // without the key load unchanged.
    val locked: Boolean = false,
    // Wave B item 5 (routing rules by network type): the network
    // this rule applies on — "any" (every network), "wifi",
    // "mobile" or "ethernet". Default "any", so stored rules
    // without the key load unchanged and keep applying everywhere.
    // Enforced app-side at config build (DMcoreConfig.assemble drops
    // rules whose type does not match the current network); the
    // core has no such condition (its rule "network" means tcp/udp),
    // so this field is named networkType, not network.
    val networkType: String = NetworkType.ANY,
    /** Destination port(s), DMcore routing `port` — "443", "80,443" or a range "8000-8100". Null = any port. */
    val port: String? = null,
    /** DMcore routing `network` — "tcp", "udp" or "tcp,udp". Null = both. */
    val network: String? = null,
    /** DMcore routing `protocol` matchers, e.g. ["http", "tls"]. Null/empty = any protocol. */
    val protocol: List<String>? = null,
    /** Process names from the ruleset. Stored, never emitted (see above). */
    val process: List<String>? = null,
)

@Serializable
data class RoutingConfig(
    val mode: String = "bypass_lan", // global | bypass_lan | bypass_ir | bypass_lan_ir (custom = legacy, behaves like bypass_lan)
    val rules: List<RoutingRule> = emptyList(),
)

@Serializable
data class PerAppConfig(
    val mode: String = "bypass", // off | bypass | allow_only
    val packages: Set<String> = emptySet(),
)
