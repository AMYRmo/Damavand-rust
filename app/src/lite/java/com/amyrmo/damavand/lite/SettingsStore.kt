package com.amyrmo.damavand.lite

import android.content.Context
import androidx.datastore.core.DataStore
import com.amyrmo.damavand.lite.aether.AetherKeysSettings
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

// Audit (#28): a torn lite_settings.preferences_pb used to throw
// CorruptionException out of every data.first() and brick the app
// at launch. Replace a corrupt file with empty preferences (settings
// reset to defaults) instead of crashing — data files are untouched.
private val Context.liteDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "lite_settings",
    corruptionHandler = androidx.datastore.core.handlers.ReplaceFileCorruptionHandler { emptyPreferences() },
)

/** Home interface choice (1.0.1.9 Portal port, 1.0.24 Peak port):
 *  "damavand" is the Summit home, "portal" is the old v1 Portal home
 *  design, "peak" is design 3 «قلهٔ لمسی» — the mountain is the button.
 *  Peak is the default: a fresh install (or an install whose setting
 *  was never touched) opens on Peak. */
const val HOME_DESIGN_DAMAVAND = "damavand"
const val HOME_DESIGN_PORTAL = "portal"
const val HOME_DESIGN_PEAK = "peak"

/**
 * Audit-1029 (m28): whether one DNS server entry is usable — an IP,
 * an IP:port, a bracketed IPv6 [IP]:port, or a DoH/DoT URL shape the
 * core's parser accepts (https://, https+local://, tcp://,
 * tcp+local://, tls://, quic+local://). "localhost" / "fakedns" are
 * hard parse errors in the core, so they are rejected here with a
 * field error instead of failing every connect; the TUN-reserved
 * 198.18.0.1 / 198.18.0.2 are rejected the same way. A bare
 * hostname is NOT accepted — the parser would silently treat it as
 * a domain server resolved via the system fallback.
 */
fun isValidDnsServer(raw: String): Boolean {
    val value = raw.trim()
    if (value.isEmpty() || value.any { it.isWhitespace() }) return false
    if (value.equals("localhost", ignoreCase = true) || value.equals("fakedns", ignoreCase = true)) return false
    val lower = value.lowercase()
    for (scheme in listOf("https://", "https+local://", "tcp://", "tcp+local://", "tls://", "quic+local://")) {
        if (lower.startsWith(scheme)) {
            val rest = value.substring(scheme.length)
            return rest.isNotEmpty() && !rest.contains('#') && rest.substringBefore('/').isNotEmpty()
        }
    }
    if (value.startsWith("[")) {
        // [IPv6] or [IPv6]:port.
        val close = value.indexOf(']')
        if (close < 0) return false
        val ip = value.substring(1, close)
        if (!isValidIpv6(ip)) return false
        val tail = value.substring(close + 1)
        if (tail.isEmpty()) return true
        if (!tail.startsWith(':')) return false
        val port = tail.substring(1).toIntOrNull() ?: return false
        return port in 1..65535
    }
    val colonCount = value.count { it == ':' }
    if (colonCount > 1) return isValidIpv6(value)
    if (colonCount == 1) {
        val host = value.substringBefore(':')
        val port = value.substringAfter(':').toIntOrNull() ?: return false
        return port in 1..65535 && isValidIpv4(host) && host !in setOf("198.18.0.1", "198.18.0.2")
    }
    return isValidIpv4(value) && value !in setOf("198.18.0.1", "198.18.0.2")
}

private fun isValidIpv4(value: String): Boolean {
    val parts = value.split('.')
    if (parts.size != 4) return false
    return parts.all { it.toIntOrNull() in 0..255 && it == it.toInt().toString() }
}

private fun isValidIpv6(value: String): Boolean {
    if (value.isEmpty() || value.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' && it != ':' && it != '.' }) return false
    val halves = value.split("::")
    if (halves.size > 2) return false
    fun groupsOf(part: String): List<String> = if (part.isEmpty()) emptyList() else part.split(':')
    val groups = groupsOf(halves[0]) + if (halves.size == 2) groupsOf(halves[1]) else emptyList()
    var count = 0
    for ((index, group) in groups.withIndex()) {
        count += when {
            '.' in group -> if (index == groups.lastIndex && isValidIpv4(group)) 2 else return false
            group.isNotEmpty() && group.length <= 4 -> 1
            else -> return false
        }
    }
    return if (halves.size == 2) count <= 7 else count == 8
}

/**
 * Audit-1029 (m28): the validated, capped DNS server list for one
 * raw setting — the SAME list the config emitter and the VPN
 * interface's addDnsServer use, so the system DNS and the core DNS
 * can never disagree. At most two servers: Android takes two.
 */
fun validatedDnsServers(raw: String): List<String> =
    raw.split(",").map { it.trim() }.filter { it.isNotEmpty() && isValidDnsServer(it) }.take(2)

/**
 * Lite settings (DataStore). Defaults follow the design spec:
 * kill switch OFF, auto-connect OFF, battery saver ON, subscription
 * auto-update ON, preferred core AUTO.
 */
class SettingsStore(private val context: Context) {

    companion object {
        val KEY_KILL_SWITCH = booleanPreferencesKey("kill_switch")
        val KEY_AUTO_CONNECT = booleanPreferencesKey("auto_connect")
        val KEY_BATTERY_SAVER = booleanPreferencesKey("battery_saver")
        val KEY_SUB_AUTO_UPDATE = booleanPreferencesKey("sub_auto_update")
        // 1.0.9 (ZedSecure `subscriptionUpdateIntervalHours`): the
        // global subscription update interval, hours; a subscription's
        // own interval (from its header) never exceeds this one.
        val KEY_SUB_UPDATE_INTERVAL = intPreferencesKey("sub_update_interval")
        // 1.0.11 (§7c): set by the background worker when a refresh
        // added servers — the next app-alive moment runs the deferred
        // post-update auto-actions (test/sort/remove) and clears it.
        val KEY_SUB_ACTIONS_PENDING = booleanPreferencesKey("sub_refresh_actions_pending")
        val KEY_SELECTED_PROFILE_ID = stringPreferencesKey("selected_profile_id")
        val KEY_LAST_WINNER_LINK = stringPreferencesKey("last_winner_link")
        // 3.1.0 (PattNG): connection settings.
        val KEY_TEST_URL = stringPreferencesKey("test_url")
        val KEY_MUX = booleanPreferencesKey("mux")
        val KEY_SNIFFING = booleanPreferencesKey("sniffing")
        val KEY_FRAGMENT = booleanPreferencesKey("fragment")
        val KEY_DNS_SERVERS = stringPreferencesKey("dns_servers")
        val KEY_ROUTING_MODE = stringPreferencesKey("routing_mode")
        // 1.0.5 (ZedSecure): ads blocking is an opt-in toggle.
        val KEY_BLOCK_ADS = booleanPreferencesKey("block_ads")
        // 3.2.0 (PattNG parity): SOCKS / VPN / core / mux / DNS / misc.
        val KEY_SOCKS_PORT = stringPreferencesKey("socks_port")
        // 1.0.1.9 (Portal): which home interface the connect page shows.
        val KEY_HOME_DESIGN = stringPreferencesKey("home_design")
        val KEY_SOCKS_USER = stringPreferencesKey("socks_user")
        val KEY_SOCKS_PASS = stringPreferencesKey("socks_pass")
        // Wave B (1.0.31): WebDAV backup target. Stored in the same
        // DataStore as the SOCKS password — the app's existing
        // credential storage (plain prefs, like socks_user/pass);
        // never logged, never hardcoded.
        val KEY_WEBDAV_URL = stringPreferencesKey("webdav_url")
        val KEY_WEBDAV_USER = stringPreferencesKey("webdav_user")
        val KEY_WEBDAV_PASS = stringPreferencesKey("webdav_pass")
        val KEY_SOCKS_UDP = booleanPreferencesKey("socks_udp")
        val KEY_SOCKS_SHARE_LAN = booleanPreferencesKey("socks_share_lan")
        val KEY_SOCKS_DYNAMIC_PORT = booleanPreferencesKey("socks_dynamic_port")
        val KEY_MTU = stringPreferencesKey("mtu")
        val KEY_IFACE_ADDR = stringPreferencesKey("iface_addr")
        val KEY_HTTP_PROXY = booleanPreferencesKey("http_proxy")
        val KEY_FAKE_DNS = booleanPreferencesKey("fake_dns")
        val KEY_LOCAL_DNS = booleanPreferencesKey("local_dns")
        val KEY_ROUTE_ONLY = booleanPreferencesKey("route_only")
        val KEY_CORE_LOGLEVEL = stringPreferencesKey("core_loglevel")
        val KEY_DOMAIN_STRATEGY = stringPreferencesKey("domain_strategy")
        val KEY_MUX_CONCURRENCY = stringPreferencesKey("mux_concurrency")
        val KEY_MUX_XUDP_CONCURRENCY = stringPreferencesKey("mux_xudp_concurrency")
        val KEY_MUX_XUDP_QUIC = booleanPreferencesKey("mux_xudp_quic")
        val KEY_DOMESTIC_DNS = stringPreferencesKey("domestic_dns")
        val KEY_DNS_HOSTS = stringPreferencesKey("dns_hosts")
        // Wave B (item 13): DNS guard (force all DNS through the
        // configured resolvers while the VPN is on) + per-country
        // local DNS (country → DNS server JSON, see DnsTools.kt).
        val KEY_DNS_GUARD = booleanPreferencesKey("dns_guard")
        val KEY_COUNTRY_DNS = stringPreferencesKey("country_dns")
        val KEY_REAL_PING_CONCURRENCY = stringPreferencesKey("real_ping_concurrency")
        val KEY_IP_API_URL = stringPreferencesKey("ip_api_url")
        val KEY_PROXY_ONLY = booleanPreferencesKey("proxy_only")
        val KEY_SHOW_SPEED_NOTIF = booleanPreferencesKey("show_speed_notif")
        val KEY_CONFIRM_DELETE = booleanPreferencesKey("confirm_delete")
        val KEY_SHOW_ALL_GROUPS = booleanPreferencesKey("show_all_groups")
        val KEY_DOUBLE_COLUMN = booleanPreferencesKey("double_column")
        val KEY_LANGUAGE = stringPreferencesKey("language")
        val KEY_THEME_MODE = stringPreferencesKey("theme_mode")
        val KEY_AUTO_START_BOOT = booleanPreferencesKey("auto_start_boot")
        val KEY_SUB_AUTO_TEST = booleanPreferencesKey("sub_auto_test")
        val KEY_SUB_AUTO_SORT = booleanPreferencesKey("sub_auto_sort")
        val KEY_SUB_AUTO_REMOVE_INVALID = booleanPreferencesKey("sub_auto_remove_invalid")
        val KEY_HEV_LOGLEVEL = stringPreferencesKey("hev_loglevel")
        val KEY_HEV_RW_TIMEOUT = stringPreferencesKey("hev_rw_timeout")
        val KEY_BALANCER_GROUPS = stringSetPreferencesKey("balancer_groups")
        // 3.2.8 (Auto, Damavand-faithful): the group selected in the
        // Servers tab (group key: "__all__" / "" / subscription URL),
        // shared with Home so fastest-connect tests that group's
        // configs; + the Auto tuning (Damavand's defaults) and the
        // last Auto pick per auto id (the "initial" member).
        val KEY_SELECTED_GROUP = stringPreferencesKey("selected_group")
        val KEY_AUTO_PROBE_URL = stringPreferencesKey("auto_probe_url")
        val KEY_AUTO_CHECK_SECONDS = stringPreferencesKey("auto_check_seconds")
        val KEY_AUTO_SWEEP_MINUTES = stringPreferencesKey("auto_sweep_minutes")
        val KEY_AUTO_SWITCH_MARGIN = stringPreferencesKey("auto_switch_margin")
        val KEY_AUTO_RETRY = booleanPreferencesKey("auto_retry")
        // 1.0.23 (speed-drop switch): live-throughput switch settings.
        val KEY_AUTO_SPEED_DROP = booleanPreferencesKey("auto_speed_drop")
        val KEY_AUTO_SPEED_DROP_KBPS = stringPreferencesKey("auto_speed_drop_kbps")
        val KEY_AUTO_SPEED_DROP_SECONDS = stringPreferencesKey("auto_speed_drop_seconds")
        val KEY_AUTO_LAST_PICK = stringPreferencesKey("auto_last_pick")
        // Wave B item 6 (Auto-select country exclusion): the
        // uppercase 2-letter country codes whose servers never join
        // an Auto group. A profile with no known country (blank
        // countryCode) is never excluded — there is nothing to match
        // it against — so the filter only ever removes known-country
        // members.
        val KEY_AUTO_EXCLUDED_COUNTRIES = stringSetPreferencesKey("auto_excluded_countries")
        // 3.2.9 (PattNG, the rest): dynamic color, local proxy, HEV tun.
        val KEY_DYNAMIC_COLOR = booleanPreferencesKey("dynamic_color")
        // 1.0.10: a fixed accent palette (20 hand-picked accents) —
        // picking one turns dynamic color off (the VM enforces it).
        val KEY_ACCENT_PALETTE = stringPreferencesKey("accent_palette")
        val KEY_LOCAL_PROXY = booleanPreferencesKey("local_proxy")
        val KEY_USE_HEV = booleanPreferencesKey("use_hev_tun")
        // 3.2.10 (PattNG root mode): system-wide routing via iptables + hev tun.
        val KEY_ROOT_MODE = booleanPreferencesKey("root_mode")
        val KEY_ROOT_LAN_SHARE = booleanPreferencesKey("root_lan_share")
        // 3.2.11 (PattNG full parity): IPv6 (PattNG PREF_IPV6_ENABLED,
        // default true) + prefer-IPv6 (default false) + the Aether
        // listen port (PattNG title_pref_aether_listen_port, 10829).
        val KEY_IPV6_ENABLED = booleanPreferencesKey("ipv6_enabled")
        val KEY_PREFER_IPV6 = booleanPreferencesKey("prefer_ipv6")
        val KEY_AETHER_LISTEN_PORT = stringPreferencesKey("aether_listen_port")
        // 3.2.11 (PattNG full parity): the WARP keys page's settings,
        // one JSON string (PattNG keeps them in MMKV; Lite has none).
        val KEY_AETHER_KEYS_SETTINGS = stringPreferencesKey("aether_keys_settings")
        // 3.2.11 (PattNG full parity): the URL each asset file downloads
        // from (PattNG UserAssetUrlActivity); blank means the built-in one.
        val KEY_ASSET_GEOIP_URL = stringPreferencesKey("asset_geoip_url")
        val KEY_ASSET_GEOSITE_URL = stringPreferencesKey("asset_geosite_url")
        val KEY_ASSET_PSIPHON_URL = stringPreferencesKey("asset_psiphon_url")
        // Wave B (item 3): which geo-file source the pair download
        // uses — "fdeghy" (default), "loyalsoldier" or "v2fly".
        val KEY_GEO_SOURCE = stringPreferencesKey("geo_source")
    }

    val killSwitch: Flow<Boolean> = context.liteDataStore.data.map { it[KEY_KILL_SWITCH] ?: false }
    val autoConnect: Flow<Boolean> = context.liteDataStore.data.map { it[KEY_AUTO_CONNECT] ?: false }
    val batterySaver: Flow<Boolean> = context.liteDataStore.data.map { it[KEY_BATTERY_SAVER] ?: true }
    val subAutoUpdate: Flow<Boolean> = context.liteDataStore.data.map { it[KEY_SUB_AUTO_UPDATE] ?: true }
    val subUpdateIntervalHours: Flow<Int> =
        context.liteDataStore.data.map { (it[KEY_SUB_UPDATE_INTERVAL] ?: 12).coerceIn(1, 168) }
    val subActionsPending: Flow<Boolean> =
        context.liteDataStore.data.map { it[KEY_SUB_ACTIONS_PENDING] ?: false }
    val selectedProfileId: Flow<String?> = context.liteDataStore.data.map { it[KEY_SELECTED_PROFILE_ID] }
    val lastWinnerLink: Flow<String?> = context.liteDataStore.data.map { it[KEY_LAST_WINNER_LINK] }
    // 3.1.0.
    val testUrl: Flow<String> = context.liteDataStore.data.map {
        it[KEY_TEST_URL] ?: "https://www.google.com/generate_204"
    }
    val mux: Flow<Boolean> = context.liteDataStore.data.map { it[KEY_MUX] ?: false }
    val sniffing: Flow<Boolean> = context.liteDataStore.data.map { it[KEY_SNIFFING] ?: true }
    val fragment: Flow<Boolean> = context.liteDataStore.data.map { it[KEY_FRAGMENT] ?: false }
    val dnsServers: Flow<String> = context.liteDataStore.data.map { it[KEY_DNS_SERVERS] ?: "8.8.8.8,1.1.1.1" }
    val routingMode: Flow<String> = context.liteDataStore.data.map { it[KEY_ROUTING_MODE] ?: "bypass_lan" }
    // 3.2.0. Rust variant (RUST_CORE): the local SOCKS port defaults
    // to 1082, not 1080 — Damavand (Go core) already listens on 1080,
    // and the two apps install side by side, so sharing the port made
    // the rust core fail at startup with "Address already in use"
    // whenever Damavand's service was alive (seen on-device 1.0.0).
    // Audit (#74, #77): the Flow exposes the COERCED value the
    // connection builder actually uses, not the raw stored string —
    // 'abc' showed in Settings while 1082 was used. A stored 1080
    // from the Go variant is migrated to 1082 in this variant, or
    // the rust core hits the same port conflict the default was
    // introduced to prevent.
    val socksPort: Flow<String> = context.liteDataStore.data.map {
        val raw = it[KEY_SOCKS_PORT]?.toIntOrNull()?.coerceIn(1, 65535)
        when {
            raw == null -> if (DMcoreConfig.RUST_CORE) "1082" else "1080"
            raw == 1080 && DMcoreConfig.RUST_CORE -> "1082"
            else -> raw.toString()
        }
    }
    // 1.0.1.9 (Portal): persisted home-interface choice.
    // 1.0.24 (Peak): the default is Peak now — design 3, «قلهٔ لمسی».
    val homeDesign: Flow<String> = context.liteDataStore.data.map {
        it[KEY_HOME_DESIGN]?.takeIf { v ->
            v == HOME_DESIGN_DAMAVAND || v == HOME_DESIGN_PORTAL || v == HOME_DESIGN_PEAK
        } ?: HOME_DESIGN_PEAK
    }
    val socksUser: Flow<String> = context.liteDataStore.data.map { it[KEY_SOCKS_USER] ?: "" }
    val socksPass: Flow<String> = context.liteDataStore.data.map { it[KEY_SOCKS_PASS] ?: "" }
    // Wave B (1.0.31): WebDAV backup target — "" = not configured.
    val webdavUrl: Flow<String> = context.liteDataStore.data.map { it[KEY_WEBDAV_URL] ?: "" }
    val webdavUser: Flow<String> = context.liteDataStore.data.map { it[KEY_WEBDAV_USER] ?: "" }
    val webdavPass: Flow<String> = context.liteDataStore.data.map { it[KEY_WEBDAV_PASS] ?: "" }
    val socksUdp: Flow<Boolean> = context.liteDataStore.data.map { it[KEY_SOCKS_UDP] ?: true }
    val socksShareLan: Flow<Boolean> = context.liteDataStore.data.map { it[KEY_SOCKS_SHARE_LAN] ?: false }
    val socksDynamicPort: Flow<Boolean> = context.liteDataStore.data.map { it[KEY_SOCKS_DYNAMIC_PORT] ?: false }
    val mtu: Flow<String> = context.liteDataStore.data.map {
        it[KEY_MTU]?.toIntOrNull()?.coerceIn(576, 9000)?.toString() ?: "1500"
    }
    val ifaceAddr: Flow<String> = context.liteDataStore.data.map { it[KEY_IFACE_ADDR] ?: "10.8.0.2" }
    val httpProxy: Flow<Boolean> = context.liteDataStore.data.map { it[KEY_HTTP_PROXY] ?: false }
    val fakeDns: Flow<Boolean> = context.liteDataStore.data.map { it[KEY_FAKE_DNS] ?: false }
    val localDns: Flow<Boolean> = context.liteDataStore.data.map { it[KEY_LOCAL_DNS] ?: true }
    val routeOnly: Flow<Boolean> = context.liteDataStore.data.map { it[KEY_ROUTE_ONLY] ?: false }
    // 1.0.5 (ZedSecure): ads blocking toggle; default true preserves
    // the previous always-on behaviour.
    val blockAds: Flow<Boolean> = context.liteDataStore.data.map { it[KEY_BLOCK_ADS] ?: true }
    val coreLogLevel: Flow<String> = context.liteDataStore.data.map {
        it[KEY_CORE_LOGLEVEL]?.lowercase()?.takeIf { v -> v in setOf("error", "warning", "info", "debug", "none") } ?: "warning"
    }
    val domainStrategy: Flow<String> = context.liteDataStore.data.map {
        it[KEY_DOMAIN_STRATEGY]?.takeIf { v -> v in setOf("AsIs", "IPIfNonMatch", "IPOnDemand") } ?: "IPIfNonMatch"
    }
    val muxConcurrency: Flow<String> = context.liteDataStore.data.map {
        it[KEY_MUX_CONCURRENCY]?.toIntOrNull()?.coerceIn(1, 1024)?.toString() ?: "8"
    }
    val muxXudpConcurrency: Flow<String> = context.liteDataStore.data.map {
        it[KEY_MUX_XUDP_CONCURRENCY]?.toIntOrNull()?.coerceIn(1, 1024)?.toString() ?: "8"
    }
    val muxXudpQuic: Flow<Boolean> = context.liteDataStore.data.map { it[KEY_MUX_XUDP_QUIC] ?: false }
    val domesticDns: Flow<String> = context.liteDataStore.data.map { it[KEY_DOMESTIC_DNS] ?: "" }
    val dnsHosts: Flow<String> = context.liteDataStore.data.map { it[KEY_DNS_HOSTS] ?: "" }
    // Wave B (item 13): DNS guard off by default (it changes what
    // the domestic DNS is used for — see DMcoreConfig), per-country
    // DNS empty by default (no country mapped).
    val dnsGuard: Flow<Boolean> = context.liteDataStore.data.map { it[KEY_DNS_GUARD] ?: false }
    val countryDns: Flow<Map<String, String>> =
        context.liteDataStore.data.map { parseCountryDns(it[KEY_COUNTRY_DNS] ?: "") }
    val realPingConcurrency: Flow<String> = context.liteDataStore.data.map {
        it[KEY_REAL_PING_CONCURRENCY]?.toIntOrNull()?.coerceIn(1, 20)?.toString() ?: "5"
    }
    val ipApiUrl: Flow<String> = context.liteDataStore.data.map { it[KEY_IP_API_URL] ?: "https://ipinfo.io/json" }
    val proxyOnly: Flow<Boolean> = context.liteDataStore.data.map { it[KEY_PROXY_ONLY] ?: false }
    val showSpeedNotif: Flow<Boolean> = context.liteDataStore.data.map { it[KEY_SHOW_SPEED_NOTIF] ?: true }
    val confirmDelete: Flow<Boolean> = context.liteDataStore.data.map { it[KEY_CONFIRM_DELETE] ?: true }
    val showAllGroups: Flow<Boolean> = context.liteDataStore.data.map { it[KEY_SHOW_ALL_GROUPS] ?: false }
    // 3.2.7 (PattNG): two-column server list, off by default so the
    // Summit UI stays exactly as it is unless the user turns it on.
    val doubleColumn: Flow<Boolean> = context.liteDataStore.data.map { it[KEY_DOUBLE_COLUMN] ?: false }

    // 3.2.0: app language — "auto" (system), "fa" or "en".
    val language: Flow<String> = context.liteDataStore.data.map {
        it[KEY_LANGUAGE]?.takeIf { v -> v in setOf("auto", "fa", "en") } ?: "auto"
    }
    // 3.2.5: day/night theme — "system" (follow the device), "dark" or "light".
    val themeMode: Flow<String> = context.liteDataStore.data.map {
        it[KEY_THEME_MODE]?.takeIf { v -> v in setOf("system", "dark", "light") } ?: "system"
    }
    val autoStartBoot: Flow<Boolean> = context.liteDataStore.data.map { it[KEY_AUTO_START_BOOT] ?: false }
    val subAutoTest: Flow<Boolean> = context.liteDataStore.data.map { it[KEY_SUB_AUTO_TEST] ?: true }
    val subAutoSort: Flow<Boolean> = context.liteDataStore.data.map { it[KEY_SUB_AUTO_SORT] ?: false }
    val subAutoRemoveInvalid: Flow<Boolean> = context.liteDataStore.data.map { it[KEY_SUB_AUTO_REMOVE_INVALID] ?: false }
    val hevLogLevel: Flow<String> = context.liteDataStore.data.map {
        it[KEY_HEV_LOGLEVEL]?.lowercase()?.takeIf { v -> v in setOf("error", "warning", "info", "debug", "none") } ?: "warning"
    }
    val hevRwTimeout: Flow<String> = context.liteDataStore.data.map {
        it[KEY_HEV_RW_TIMEOUT]?.toIntOrNull()?.takeIf { v -> v >= 0 }?.toString() ?: "0"
    }
    // 3.2.0 (PattNG): groups flagged as leastPing balancers (keys are
    // subscription URLs; "" is the manual group).
    val balancerGroups: Flow<Set<String>> =
        context.liteDataStore.data.map { it[KEY_BALANCER_GROUPS] ?: emptySet() }

    // 1.0.20: synchronous read for the URL→id key migration in editSubscription.
    suspend fun balancerGroupsNow(): Set<String> = balancerGroups.first()

    // 3.2.8 (Auto): the selected group, shared by Servers + Home.
    // Audit (#76): null, "" and "__all__" all meant "all groups"
    // depending on the writer — normalise all three to null on read.
    val selectedGroup: Flow<String?> =
        context.liteDataStore.data.map {
            when (val v = it[KEY_SELECTED_GROUP]) {
                null, "", "__all__" -> null
                else -> v
            }
        }
    // 3.2.8 (Auto tuning — Damavand's defaults: check 30 s, sweep
    // 10 min, switch margin 30%, retry on).
    val autoProbeUrl: Flow<String> =
        context.liteDataStore.data.map { it[KEY_AUTO_PROBE_URL] ?: "" }
    val autoCheckSeconds: Flow<String> =
        context.liteDataStore.data.map {
            it[KEY_AUTO_CHECK_SECONDS]?.toIntOrNull()?.coerceIn(10, 600)?.toString() ?: "30"
        }
    val autoSweepMinutes: Flow<String> =
        context.liteDataStore.data.map {
            it[KEY_AUTO_SWEEP_MINUTES]?.toIntOrNull()?.coerceIn(1, 120)?.toString() ?: "10"
        }
    val autoSwitchMargin: Flow<String> =
        context.liteDataStore.data.map {
            it[KEY_AUTO_SWITCH_MARGIN]?.toIntOrNull()?.coerceIn(5, 90)?.toString() ?: "30"
        }
    val autoRetry: Flow<Boolean> =
        context.liteDataStore.data.map { it[KEY_AUTO_RETRY] ?: true }
    // 1.0.23 (speed-drop switch): enabled by default; switch when
    // the live throughput stays under 100 KB/s for 10 s.
    val autoSpeedDrop: Flow<Boolean> =
        context.liteDataStore.data.map { it[KEY_AUTO_SPEED_DROP] ?: true }
    val autoSpeedDropKbps: Flow<String> =
        context.liteDataStore.data.map {
            it[KEY_AUTO_SPEED_DROP_KBPS]?.toIntOrNull()?.coerceIn(10, 10000)?.toString() ?: "100"
        }
    val autoSpeedDropSeconds: Flow<String> =
        context.liteDataStore.data.map {
            it[KEY_AUTO_SPEED_DROP_SECONDS]?.toIntOrNull()?.coerceIn(5, 120)?.toString() ?: "10"
        }
    // Wave B item 6: normalised to uppercase 2-letter codes on read,
    // so a hand-edited or restored value can never carry junk.
    val autoExcludedCountries: Flow<Set<String>> =
        context.liteDataStore.data.map {
            (it[KEY_AUTO_EXCLUDED_COUNTRIES] ?: emptySet())
                .map { code -> code.trim().uppercase() }
                .filter { code -> code.length == 2 && code.all { ch -> ch.isLetter() } }
                .toSet()
        }

    // 3.2.9 (PattNG): dynamic color (off — Damavand Red stays the
    // default), local proxy (on — the SOCKS inbound other apps use),
    // HEV tunnel (on — Lite's current tun path; off is DMcore's own
    // tun inbound reading the VPN fd).
    val dynamicColor: Flow<Boolean> =
        context.liteDataStore.data.map { it[KEY_DYNAMIC_COLOR] ?: false }
    // 1.0.10: the chosen accent palette id ("" = Damavand Red).
    val accentPalette: Flow<String> =
        context.liteDataStore.data.map { it[KEY_ACCENT_PALETTE] ?: "" }
    val localProxy: Flow<Boolean> =
        context.liteDataStore.data.map { it[KEY_LOCAL_PROXY] ?: true }
    val useHev: Flow<Boolean> =
        context.liteDataStore.data.map { it[KEY_USE_HEV] ?: true }
    // 3.2.10 (PattNG root mode): off by default — needs a rooted phone.
    val rootMode: Flow<Boolean> =
        context.liteDataStore.data.map { it[KEY_ROOT_MODE] ?: false }
    // 3.2.11 (PattNG full parity): IPv6 on by default (PattNG's
    // DEFAULT_IPV6_ENABLED), prefer-IPv6 off, Aether listen port 10829.
    val ipv6Enabled: Flow<Boolean> =
        context.liteDataStore.data.map { it[KEY_IPV6_ENABLED] ?: true }
    val preferIpv6: Flow<Boolean> =
        context.liteDataStore.data.map { it[KEY_PREFER_IPV6] ?: false }
    val aetherListenPort: Flow<String> =
        context.liteDataStore.data.map {
            it[KEY_AETHER_LISTEN_PORT]?.toIntOrNull()?.coerceIn(1024, 65535)?.toString() ?: "10829"
        }
    val aetherKeysSettings: Flow<String> =
        context.liteDataStore.data.map { it[KEY_AETHER_KEYS_SETTINGS] ?: "" }
    val assetGeoipUrl: Flow<String> =
        context.liteDataStore.data.map { it[KEY_ASSET_GEOIP_URL] ?: "" }
    val assetGeositeUrl: Flow<String> =
        context.liteDataStore.data.map { it[KEY_ASSET_GEOSITE_URL] ?: "" }
    val assetPsiphonUrl: Flow<String> =
        context.liteDataStore.data.map { it[KEY_ASSET_PSIPHON_URL] ?: "" }
    // Wave B (item 3): the geo-file source id ("fdeghy" default) —
    // an unknown stored value falls back to the default, never to a
    // dead source.
    val geoSource: Flow<String> =
        context.liteDataStore.data.map {
            it[KEY_GEO_SOURCE]?.takeIf { v ->
                v in setOf("fdeghy", "loyalsoldier", "v2fly")
            } ?: "fdeghy"
        }
    val rootLanShare: Flow<Boolean> =
        context.liteDataStore.data.map { it[KEY_ROOT_LAN_SHARE] ?: false }

    suspend fun setKillSwitch(v: Boolean) = context.liteDataStore.edit { it[KEY_KILL_SWITCH] = v }
    suspend fun setAutoConnect(v: Boolean) = context.liteDataStore.edit { it[KEY_AUTO_CONNECT] = v }
    suspend fun setBatterySaver(v: Boolean) = context.liteDataStore.edit { it[KEY_BATTERY_SAVER] = v }
    suspend fun setSubAutoUpdate(v: Boolean) = context.liteDataStore.edit { it[KEY_SUB_AUTO_UPDATE] = v }
    suspend fun setSubUpdateIntervalHours(v: Int) =
        context.liteDataStore.edit { it[KEY_SUB_UPDATE_INTERVAL] = v.coerceIn(1, 168) }
    suspend fun setSubActionsPending(v: Boolean) =
        context.liteDataStore.edit { it[KEY_SUB_ACTIONS_PENDING] = v }
    suspend fun setSelectedProfileId(v: String?) {
        context.liteDataStore.edit {
            if (v == null) it.remove(KEY_SELECTED_PROFILE_ID) else it[KEY_SELECTED_PROFILE_ID] = v
        }
    }
    suspend fun setLastWinnerLink(v: String?) {
        context.liteDataStore.edit {
            if (v == null) it.remove(KEY_LAST_WINNER_LINK) else it[KEY_LAST_WINNER_LINK] = v
        }
    }

    // 3.1.0 (PattNG): connection settings.
    // Audit (#73): string setters validate (or coerce) instead of
    // storing any garbage verbatim — a corrupt/restored value used
    // to flow straight into the DMcore config or the UI. Invalid
    // input is ignored, keeping the previous good value.
    suspend fun setTestUrl(v: String) {
        val t = v.trim()
        if (t.isEmpty() || t.startsWith("http://") || t.startsWith("https://")) {
            context.liteDataStore.edit { it[KEY_TEST_URL] = v }
        }
    }
    suspend fun setMux(v: Boolean) = context.liteDataStore.edit { it[KEY_MUX] = v }
    suspend fun setSniffing(v: Boolean) = context.liteDataStore.edit { it[KEY_SNIFFING] = v }
    suspend fun setFragment(v: Boolean) = context.liteDataStore.edit { it[KEY_FRAGMENT] = v }
    // Audit-1029 (m28): only validated servers are stored — an
    // invalid entry (localhost, a typo, a third server) never
    // reaches the config. A value with nothing valid in it keeps
    // the previous setting instead of storing an empty one.
    suspend fun setDnsServers(v: String) {
        val clean = validatedDnsServers(v)
        if (clean.isEmpty()) return
        context.liteDataStore.edit { it[KEY_DNS_SERVERS] = clean.joinToString(",") }
    }
    suspend fun setRoutingMode(v: String) {
        if (v in setOf("global", "bypass_lan", "bypass_ir", "bypass_lan_ir", "custom")) {
            context.liteDataStore.edit { it[KEY_ROUTING_MODE] = v }
        }
    }
    suspend fun setBlockAds(v: Boolean) = context.liteDataStore.edit { it[KEY_BLOCK_ADS] = v }

    // 3.2.0 (PattNG parity).
    suspend fun setSocksPort(v: String) {
        val t = v.trim()
        if (t.isEmpty() || t.toIntOrNull() in 1..65535) {
            context.liteDataStore.edit { it[KEY_SOCKS_PORT] = v }
        }
    }
    suspend fun setHomeDesign(v: String) {
        if (v == HOME_DESIGN_DAMAVAND || v == HOME_DESIGN_PORTAL || v == HOME_DESIGN_PEAK) {
            context.liteDataStore.edit { it[KEY_HOME_DESIGN] = v }
        }
    }
    suspend fun setSocksUser(v: String) = context.liteDataStore.edit { it[KEY_SOCKS_USER] = v }
    suspend fun setSocksPass(v: String) = context.liteDataStore.edit { it[KEY_SOCKS_PASS] = v }
    // Wave B (1.0.31): WebDAV backup target.
    suspend fun setWebdavUrl(v: String) = context.liteDataStore.edit { it[KEY_WEBDAV_URL] = v.trim() }
    suspend fun setWebdavUser(v: String) = context.liteDataStore.edit { it[KEY_WEBDAV_USER] = v }
    suspend fun setWebdavPass(v: String) = context.liteDataStore.edit { it[KEY_WEBDAV_PASS] = v }
    suspend fun setSocksUdp(v: Boolean) = context.liteDataStore.edit { it[KEY_SOCKS_UDP] = v }
    suspend fun setSocksShareLan(v: Boolean) = context.liteDataStore.edit { it[KEY_SOCKS_SHARE_LAN] = v }
    suspend fun setSocksDynamicPort(v: Boolean) = context.liteDataStore.edit { it[KEY_SOCKS_DYNAMIC_PORT] = v }
    suspend fun setMtu(v: String) {
        val t = v.trim()
        if (t.isEmpty() || t.toIntOrNull() in 576..9000) {
            context.liteDataStore.edit { it[KEY_MTU] = v }
        }
    }
    suspend fun setIfaceAddr(v: String) = context.liteDataStore.edit { it[KEY_IFACE_ADDR] = v }
    suspend fun setHttpProxy(v: Boolean) = context.liteDataStore.edit { it[KEY_HTTP_PROXY] = v }
    suspend fun setFakeDns(v: Boolean) = context.liteDataStore.edit { it[KEY_FAKE_DNS] = v }
    suspend fun setLocalDns(v: Boolean) = context.liteDataStore.edit { it[KEY_LOCAL_DNS] = v }
    suspend fun setRouteOnly(v: Boolean) = context.liteDataStore.edit { it[KEY_ROUTE_ONLY] = v }
    suspend fun setCoreLogLevel(v: String) {
        if (v.lowercase() in setOf("error", "warning", "info", "debug", "none")) {
            context.liteDataStore.edit { it[KEY_CORE_LOGLEVEL] = v.lowercase() }
        }
    }
    suspend fun setDomainStrategy(v: String) {
        if (v in setOf("AsIs", "IPIfNonMatch", "IPOnDemand")) {
            context.liteDataStore.edit { it[KEY_DOMAIN_STRATEGY] = v }
        }
    }
    suspend fun setMuxConcurrency(v: String) {
        val t = v.trim()
        if (t.isEmpty() || t.toIntOrNull() in 1..1024) {
            context.liteDataStore.edit { it[KEY_MUX_CONCURRENCY] = v }
        }
    }
    suspend fun setMuxXudpConcurrency(v: String) {
        val t = v.trim()
        if (t.isEmpty() || t.toIntOrNull() in 1..1024) {
            context.liteDataStore.edit { it[KEY_MUX_XUDP_CONCURRENCY] = v }
        }
    }
    suspend fun setMuxXudpQuic(v: Boolean) = context.liteDataStore.edit { it[KEY_MUX_XUDP_QUIC] = v }
    suspend fun setDomesticDns(v: String) = context.liteDataStore.edit { it[KEY_DOMESTIC_DNS] = v }
    suspend fun setDnsHosts(v: String) = context.liteDataStore.edit { it[KEY_DNS_HOSTS] = v }
    // Wave B (item 13).
    suspend fun setDnsGuard(v: Boolean) = context.liteDataStore.edit { it[KEY_DNS_GUARD] = v }
    suspend fun setCountryDns(v: Map<String, String>) {
        // parseCountryDns drops unknown countries and invalid
        // servers, so a stored map can never carry either.
        val clean = parseCountryDns(countryDnsJson(v))
        context.liteDataStore.edit { it[KEY_COUNTRY_DNS] = countryDnsJson(clean) }
    }
    /** Set (or, with a blank server, remove) one country's DNS. */
    suspend fun setCountryDnsEntry(code: String, server: String) {
        val cur = countryDnsNow().toMutableMap()
        if (server.isBlank()) cur.remove(code) else cur[code] = server.trim()
        setCountryDns(cur)
    }
    suspend fun setRealPingConcurrency(v: String) {
        val t = v.trim()
        if (t.isEmpty() || t.toIntOrNull() in 1..20) {
            context.liteDataStore.edit { it[KEY_REAL_PING_CONCURRENCY] = v }
        }
    }
    suspend fun setIpApiUrl(v: String) = context.liteDataStore.edit { it[KEY_IP_API_URL] = v }
    suspend fun setProxyOnly(v: Boolean) = context.liteDataStore.edit { it[KEY_PROXY_ONLY] = v }
    suspend fun setShowSpeedNotif(v: Boolean) = context.liteDataStore.edit { it[KEY_SHOW_SPEED_NOTIF] = v }
    suspend fun setConfirmDelete(v: Boolean) = context.liteDataStore.edit { it[KEY_CONFIRM_DELETE] = v }
    suspend fun setShowAllGroups(v: Boolean) = context.liteDataStore.edit { it[KEY_SHOW_ALL_GROUPS] = v }
    suspend fun setDoubleColumn(v: Boolean) = context.liteDataStore.edit { it[KEY_DOUBLE_COLUMN] = v }

    suspend fun setLanguage(v: String) {
        if (v in setOf("auto", "fa", "en")) {
            context.liteDataStore.edit { it[KEY_LANGUAGE] = v }
        }
    }
    suspend fun setThemeMode(v: String) {
        if (v in setOf("system", "dark", "light")) {
            context.liteDataStore.edit { it[KEY_THEME_MODE] = v }
        }
    }
    suspend fun setAutoStartBoot(v: Boolean) = context.liteDataStore.edit { it[KEY_AUTO_START_BOOT] = v }
    suspend fun setSubAutoTest(v: Boolean) = context.liteDataStore.edit { it[KEY_SUB_AUTO_TEST] = v }
    suspend fun setSubAutoSort(v: Boolean) = context.liteDataStore.edit { it[KEY_SUB_AUTO_SORT] = v }
    suspend fun setSubAutoRemoveInvalid(v: Boolean) = context.liteDataStore.edit { it[KEY_SUB_AUTO_REMOVE_INVALID] = v }
    suspend fun setHevLogLevel(v: String) {
        if (v.lowercase() in setOf("error", "warning", "info", "debug", "none")) {
            context.liteDataStore.edit { it[KEY_HEV_LOGLEVEL] = v.lowercase() }
        }
    }
    suspend fun setHevRwTimeout(v: String) {
        val t = v.trim()
        if (t.isEmpty() || (t.toIntOrNull() ?: -1) >= 0) {
            context.liteDataStore.edit { it[KEY_HEV_RW_TIMEOUT] = v }
        }
    }
    suspend fun setBalancerGroup(key: String, on: Boolean) {
        context.liteDataStore.edit {
            val cur = (it[KEY_BALANCER_GROUPS] ?: emptySet()).toMutableSet()
            if (on) cur.add(key) else cur.remove(key)
            it[KEY_BALANCER_GROUPS] = cur
        }
    }

    // 3.2.8 (Auto).
    suspend fun setSelectedGroup(v: String?) {
        // Audit (#76): "" and "__all__" normalise to null ("all").
        context.liteDataStore.edit {
            if (v == null || v.isEmpty() || v == "__all__") it.remove(KEY_SELECTED_GROUP)
            else it[KEY_SELECTED_GROUP] = v
        }
    }

    suspend fun setAutoProbeUrl(v: String) = context.liteDataStore.edit { it[KEY_AUTO_PROBE_URL] = v }
    suspend fun setAutoCheckSeconds(v: String) {
        val t = v.trim()
        if (t.isEmpty() || (t.toIntOrNull() ?: -1) >= 0) {
            context.liteDataStore.edit { it[KEY_AUTO_CHECK_SECONDS] = v }
        }
    }
    suspend fun setAutoSweepMinutes(v: String) {
        val t = v.trim()
        if (t.isEmpty() || t.toIntOrNull() in 1..120) {
            context.liteDataStore.edit { it[KEY_AUTO_SWEEP_MINUTES] = v }
        }
    }
    suspend fun setAutoSwitchMargin(v: String) {
        val t = v.trim()
        if (t.isEmpty() || t.toIntOrNull() in 5..90) {
            context.liteDataStore.edit { it[KEY_AUTO_SWITCH_MARGIN] = v }
        }
    }
    suspend fun setAutoRetry(v: Boolean) = context.liteDataStore.edit { it[KEY_AUTO_RETRY] = v }
    // 1.0.23 (speed-drop switch).
    suspend fun setAutoSpeedDrop(v: Boolean) = context.liteDataStore.edit { it[KEY_AUTO_SPEED_DROP] = v }
    suspend fun setAutoSpeedDropKbps(v: String) {
        context.liteDataStore.edit { it[KEY_AUTO_SPEED_DROP_KBPS] = v }
    }
    suspend fun setAutoSpeedDropSeconds(v: String) {
        context.liteDataStore.edit { it[KEY_AUTO_SPEED_DROP_SECONDS] = v }
    }
    // Wave B item 6: store one country's exclusion, or clear it.
    // The value is normalised here too, so the stored set only ever
    // holds uppercase 2-letter codes.
    suspend fun setAutoExcludedCountry(code: String, excluded: Boolean) {
        val clean = code.trim().uppercase()
        if (clean.length != 2 || !clean.all { it.isLetter() }) return
        context.liteDataStore.edit {
            val cur = (it[KEY_AUTO_EXCLUDED_COUNTRIES] ?: emptySet()).toMutableSet()
            if (excluded) cur.add(clean) else cur.remove(clean)
            it[KEY_AUTO_EXCLUDED_COUNTRIES] = cur
        }
    }
    /** Replace the whole exclusion set (backup restore). */
    suspend fun setAutoExcludedCountries(codes: Set<String>) {
        val clean = codes.map { it.trim().uppercase() }
            .filter { it.length == 2 && it.all { ch -> ch.isLetter() } }.toSet()
        context.liteDataStore.edit { it[KEY_AUTO_EXCLUDED_COUNTRIES] = clean }
    }
    // 3.2.9 (PattNG, the rest).
    suspend fun setDynamicColor(v: Boolean) = context.liteDataStore.edit { it[KEY_DYNAMIC_COLOR] = v }
    // 1.0.10: the chosen accent palette id ("" = Damavand Red).
    suspend fun setAccentPalette(v: String) = context.liteDataStore.edit { it[KEY_ACCENT_PALETTE] = v }
    suspend fun setLocalProxy(v: Boolean) = context.liteDataStore.edit { it[KEY_LOCAL_PROXY] = v }
    suspend fun setUseHev(v: Boolean) = context.liteDataStore.edit { it[KEY_USE_HEV] = v }
    // 3.2.10 (PattNG root mode).
    suspend fun setRootMode(v: Boolean) = context.liteDataStore.edit { it[KEY_ROOT_MODE] = v }
    suspend fun setRootLanShare(v: Boolean) = context.liteDataStore.edit { it[KEY_ROOT_LAN_SHARE] = v }
    // 3.2.11 (PattNG full parity).
    suspend fun setIpv6Enabled(v: Boolean) = context.liteDataStore.edit { it[KEY_IPV6_ENABLED] = v }
    suspend fun setPreferIpv6(v: Boolean) = context.liteDataStore.edit { it[KEY_PREFER_IPV6] = v }
    suspend fun setAetherListenPort(v: String) {
        val t = v.trim()
        if (t.isEmpty() || t.toIntOrNull() in 1..65535) {
            context.liteDataStore.edit { it[KEY_AETHER_LISTEN_PORT] = v }
        }
    }
    suspend fun setAetherKeysSettings(v: String) = context.liteDataStore.edit { it[KEY_AETHER_KEYS_SETTINGS] = v }
    suspend fun setAssetGeoipUrl(v: String) = context.liteDataStore.edit { it[KEY_ASSET_GEOIP_URL] = v }
    suspend fun setAssetGeositeUrl(v: String) = context.liteDataStore.edit { it[KEY_ASSET_GEOSITE_URL] = v }
    suspend fun setAssetPsiphonUrl(v: String) = context.liteDataStore.edit { it[KEY_ASSET_PSIPHON_URL] = v }
    // Wave B (item 3): only the three known source ids persist.
    suspend fun setGeoSource(v: String) {
        val id = v.trim().lowercase()
        if (id in setOf("fdeghy", "loyalsoldier", "v2fly")) {
            context.liteDataStore.edit { it[KEY_GEO_SOURCE] = id }
        }
    }
    suspend fun rootModeNow(): Boolean = rootMode.first()
    suspend fun rootLanShareNow(): Boolean = rootLanShare.first()
    suspend fun socksUserNow(): String = socksUser.first()
    suspend fun socksPassNow(): String = socksPass.first()
    // Wave B (1.0.31): WebDAV backup target.
    suspend fun webdavUrlNow(): String = webdavUrl.first()
    suspend fun webdavUserNow(): String = webdavUser.first()
    suspend fun webdavPassNow(): String = webdavPass.first()

    /** Remember the Auto pick for one auto id (the "initial" member). */
    suspend fun setAutoLastPick(autoId: String, profileId: String) {
        context.liteDataStore.edit {
            val cur = try {
                org.json.JSONObject(it[KEY_AUTO_LAST_PICK] ?: "{}")
            } catch (_: Exception) {
                // Audit (#75): a corrupt entry used to wipe the whole
                // map on the next save — salvage the intact pairs.
                salvageAutoPicks(it[KEY_AUTO_LAST_PICK])
            }
            cur.put(autoId, profileId)
            it[KEY_AUTO_LAST_PICK] = cur.toString()
        }
    }

    private fun salvageAutoPicks(raw: String?): org.json.JSONObject {
        val out = org.json.JSONObject()
        if (raw.isNullOrBlank()) return out
        val regex = Regex("\"([^\"]+)\"\\s*:\\s*\"([^\"]*)\"")
        for (m in regex.findAll(raw)) {
            runCatching { out.put(m.groupValues[1], m.groupValues[2]) }
        }
        return out
    }

    /** Replace the whole auto-pick map (backup restore, audit #46). */
    suspend fun setAutoLastPickMap(map: Map<String, String>) {
        context.liteDataStore.edit {
            val obj = org.json.JSONObject()
            map.forEach { (k, v) -> obj.put(k, v) }
            it[KEY_AUTO_LAST_PICK] = obj.toString()
        }
    }

    /** Drop every auto pick pointing at one of [profileIds] (audit #9). */
    suspend fun removeAutoLastPickValues(profileIds: Set<String>) {
        if (profileIds.isEmpty()) return
        context.liteDataStore.edit {
            val raw = it[KEY_AUTO_LAST_PICK] ?: return@edit
            val cur = try {
                org.json.JSONObject(raw)
            } catch (_: Exception) {
                salvageAutoPicks(raw)
            }
            var changed = false
            val keys = cur.keys()
            val toRemove = mutableListOf<String>()
            while (keys.hasNext()) {
                val k = keys.next()
                if (cur.optString(k) in profileIds) toRemove += k
            }
            toRemove.forEach { cur.remove(it); changed = true }
            if (changed) it[KEY_AUTO_LAST_PICK] = cur.toString()
        }
    }

    // 3.2.7: bulk restore for backups.
    suspend fun setBalancerGroups(keys: Set<String>) =
        context.liteDataStore.edit { it[KEY_BALANCER_GROUPS] = keys }

    suspend fun killSwitchNow(): Boolean = killSwitch.first()
    suspend fun autoConnectNow(): Boolean = autoConnect.first()
    suspend fun batterySaverNow(): Boolean = batterySaver.first()
    suspend fun subAutoUpdateNow(): Boolean = subAutoUpdate.first()
    suspend fun subUpdateIntervalHoursNow(): Int = subUpdateIntervalHours.first()
    suspend fun subActionsPendingNow(): Boolean = subActionsPending.first()
    suspend fun selectedProfileIdNow(): String? = selectedProfileId.first()
    suspend fun testUrlNow(): String = testUrl.first()
    suspend fun dnsServersNow(): String = dnsServers.first()
    // 3.2.0. (Rust variant default 1082 — see the socksPort Flow above.)
    suspend fun socksPortNow(): Int = socksPort.first().toIntOrNull()?.coerceIn(1, 65535) ?: if (DMcoreConfig.RUST_CORE) 1082 else 1080
    suspend fun homeDesignNow(): String = homeDesign.first()
    suspend fun mtuNow(): Int = mtu.first().toIntOrNull()?.coerceIn(576, 9000) ?: 1500
    suspend fun ifaceAddrNow(): String = ifaceAddr.first().trim().ifEmpty { "10.8.0.2" }
    suspend fun proxyOnlyNow(): Boolean = proxyOnly.first()
    suspend fun socksShareLanNow(): Boolean = socksShareLan.first()
    suspend fun socksDynamicPortNow(): Boolean = socksDynamicPort.first()
    suspend fun localDnsNow(): Boolean = localDns.first()
    suspend fun dnsGuardNow(): Boolean = dnsGuard.first()
    suspend fun countryDnsNow(): Map<String, String> = countryDns.first()
    suspend fun ipApiUrlNow(): String = ipApiUrl.first().trim().ifEmpty { "https://ipinfo.io/json" }
    suspend fun realPingConcurrencyNow(): Int =
        realPingConcurrency.first().toIntOrNull()?.coerceIn(1, 20) ?: 5
    suspend fun subAutoTestNow(): Boolean = subAutoTest.first()
    suspend fun subAutoSortNow(): Boolean = subAutoSort.first()
    suspend fun subAutoRemoveInvalidNow(): Boolean = subAutoRemoveInvalid.first()
    suspend fun autoStartBootNow(): Boolean = autoStartBoot.first()
    suspend fun hevLogLevelNow(): String = hevLogLevel.first()
    suspend fun hevRwTimeoutNow(): String = hevRwTimeout.first()
    // 3.2.9 (PattNG, the rest).
    suspend fun dynamicColorNow(): Boolean = dynamicColor.first()
    // 1.0.11: the notification takes the picked palette accent too.
    suspend fun accentPaletteNow(): String = accentPalette.first()
    suspend fun localProxyNow(): Boolean = localProxy.first()
    suspend fun useHevNow(): Boolean = useHev.first()
    // 3.2.11 (PattNG full parity).
    suspend fun ipv6EnabledNow(): Boolean = ipv6Enabled.first()
    suspend fun preferIpv6Now(): Boolean = preferIpv6.first()
    suspend fun aetherListenPortNow(): Int =
        aetherListenPort.first().toIntOrNull()?.coerceIn(1024, 65535) ?: 10829
    suspend fun aetherKeysSettingsNow(): AetherKeysSettings =
        AetherKeysSettings.fromJson(aetherKeysSettings.first()) ?: AetherKeysSettings()
    suspend fun showSpeedNotifNow(): Boolean = showSpeedNotif.first()
    suspend fun confirmDeleteNow(): Boolean = confirmDelete.first()
    suspend fun showAllGroupsNow(): Boolean = showAllGroups.first()

    suspend fun selectedGroupNow(): String? = selectedGroup.first()

    suspend fun autoLastPickNow(autoId: String): String? {
        val raw = context.liteDataStore.data.first()[KEY_AUTO_LAST_PICK] ?: return null
        return try {
            org.json.JSONObject(raw).optString(autoId).takeIf { it.isNotEmpty() }
        } catch (_: Exception) {
            null
        }
    }

    /** Wave B item 6: the exclusion set, normalised like the Flow. */
    suspend fun autoExcludedCountriesNow(): Set<String> = autoExcludedCountries.first()

    /** The whole auto-pick map as stored (for backups, issue #87). */
    suspend fun autoLastPickRawNow(): String =
        context.liteDataStore.data.first()[KEY_AUTO_LAST_PICK] ?: "{}"

    /** The Auto tuning snapshot for one connection build. */
    suspend fun autoTuningNow(): AutoSelectTuning {
        // Audit (#27): ONE DataStore read — five separate reads used
        // to let an edit land mid-build and produce a torn mix.
        val prefs = context.liteDataStore.data.first()
        return AutoSelectTuning(
            probeUrl = (prefs[KEY_AUTO_PROBE_URL] ?: "").trim(),
            activeIntervalSec = prefs[KEY_AUTO_CHECK_SECONDS]?.toIntOrNull()?.coerceIn(10, 600) ?: 30,
            sweepIntervalMin = prefs[KEY_AUTO_SWEEP_MINUTES]?.toIntOrNull()?.coerceIn(1, 120) ?: 10,
            switchMarginPercent = prefs[KEY_AUTO_SWITCH_MARGIN]?.toIntOrNull()?.coerceIn(5, 90) ?: 30,
            retry = prefs[KEY_AUTO_RETRY] ?: true,
            speedDropEnabled = prefs[KEY_AUTO_SPEED_DROP] ?: true,
            speedDropThresholdKbps = prefs[KEY_AUTO_SPEED_DROP_KBPS]?.toIntOrNull()?.coerceIn(10, 10000) ?: 100,
            speedDropWindowSec = prefs[KEY_AUTO_SPEED_DROP_SECONDS]?.toIntOrNull()?.coerceIn(5, 120) ?: 10,
        )
    }

    suspend fun languageNow(): String = language.first()

    suspend fun themeModeNow(): String = themeMode.first()

    /**
     * Language + theme + dynamic color in ONE DataStore read (1.0.7,
     * D-1): the process-start values MainActivity needs before its
     * first frame. Three separate *Now() calls were three
     * runBlocking blocks in attachBaseContext on every activity
     * creation; LiteApp reads this once and caches it.
     */
    suspend fun startupNow(): Triple<String, String, Boolean> {
        val prefs = context.liteDataStore.data.first()
        return Triple(
            prefs[KEY_LANGUAGE] ?: "auto",
            prefs[KEY_THEME_MODE] ?: "system",
            prefs[KEY_DYNAMIC_COLOR] ?: false,
        )
    }

    /** The full DMcore settings snapshot for one connection build. */
    suspend fun dmcoreSettingsNow(routingStore: RoutingStore): DMcoreConfig.DMcoreSettings {
        // Audit (#27): ONE DataStore read for the whole snapshot —
        // the old code called .first() ~25 times, so an edit landing
        // mid-build produced a torn mix (new SOCKS port with old mux,
        // fragment and DNS) in a single connection.
        val prefs = context.liteDataStore.data.first()
        val routing = routingStore.loadRouting()
        val hosts = (prefs[KEY_DNS_HOSTS] ?: "").split(",").mapNotNull { entry ->
            val parts = entry.split("=").map { it.trim() }
            if (parts.size == 2 && parts[0].isNotEmpty() && parts[1].isNotEmpty()) parts[0] to parts[1] else null
        }.toMap()
        val socksPortRaw = prefs[KEY_SOCKS_PORT]?.toIntOrNull()?.coerceIn(1, 65535)
        val socksPort = when {
            socksPortRaw == null -> if (DMcoreConfig.RUST_CORE) 1082 else 1080
            socksPortRaw == 1080 && DMcoreConfig.RUST_CORE -> 1082
            else -> socksPortRaw
        }
        return DMcoreConfig.DMcoreSettings(
            muxEnabled = prefs[KEY_MUX] ?: false,
            sniffingEnabled = prefs[KEY_SNIFFING] ?: true,
            fragmentEnabled = prefs[KEY_FRAGMENT] ?: false,
            // Audit-1029 (m28): the same validated, capped list
            // the VPN interface gets (addDnsServer takes two) —
            // a stale stored value with a bad entry is filtered
            // here too, not only at save time.
            dnsServers = validatedDnsServers(prefs[KEY_DNS_SERVERS] ?: "8.8.8.8,1.1.1.1")
                .ifEmpty { listOf("8.8.8.8", "1.1.1.1") },
            routingMode = prefs[KEY_ROUTING_MODE]?.takeIf { it in setOf("global", "bypass_lan", "bypass_ir", "bypass_lan_ir", "custom") } ?: "bypass_lan",
            customRules = routing.rules,
            // Wave B item 5: the live network type, so custom rules
            // scoped to one type apply only on that network.
            networkType = NetworkType.current(context),
            socksPort = socksPort,
            socksUser = (prefs[KEY_SOCKS_USER] ?: "").trim(),
            socksPass = prefs[KEY_SOCKS_PASS] ?: "",
            socksUdp = prefs[KEY_SOCKS_UDP] ?: true,
            socksShareLan = prefs[KEY_SOCKS_SHARE_LAN] ?: false,
            httpProxyEnabled = prefs[KEY_HTTP_PROXY] ?: false,
            fakeDnsEnabled = prefs[KEY_FAKE_DNS] ?: false,
            routeOnly = prefs[KEY_ROUTE_ONLY] ?: false,
            blockAds = prefs[KEY_BLOCK_ADS] ?: true,
            coreLogLevel = prefs[KEY_CORE_LOGLEVEL]?.lowercase()?.takeIf { it in setOf("error", "warning", "info", "debug", "none") } ?: "warning",
            domainStrategy = prefs[KEY_DOMAIN_STRATEGY]?.takeIf { it in setOf("AsIs", "IPIfNonMatch", "IPOnDemand") } ?: "IPIfNonMatch",
            muxConcurrency = prefs[KEY_MUX_CONCURRENCY]?.toIntOrNull()?.coerceIn(1, 1024) ?: 8,
            muxXudpConcurrency = prefs[KEY_MUX_XUDP_CONCURRENCY]?.toIntOrNull()?.coerceIn(1, 1024) ?: 8,
            muxXudpQuic = prefs[KEY_MUX_XUDP_QUIC] ?: false,
            domesticDns = (prefs[KEY_DOMESTIC_DNS] ?: "").trim(),
            dnsHosts = hosts,
            // Wave B (item 13): per-country DNS + the guard flag.
            countryDns = parseCountryDns(prefs[KEY_COUNTRY_DNS] ?: ""),
            dnsGuard = prefs[KEY_DNS_GUARD] ?: false,
            mtu = prefs[KEY_MTU]?.toIntOrNull()?.coerceIn(576, 9000) ?: 1500,
            ifaceAddr = (prefs[KEY_IFACE_ADDR] ?: "").trim().ifEmpty { "10.8.0.2" },
            ipv6Enabled = prefs[KEY_IPV6_ENABLED] ?: true,
            tunMode = !(prefs[KEY_USE_HEV] ?: true),
            localProxyEnabled = prefs[KEY_LOCAL_PROXY] ?: true,
        )
    }
}
