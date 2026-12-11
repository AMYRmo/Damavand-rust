package com.amyrmo.damavand.lite

import android.content.Context
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Backup & restore (3.1.0, PattNG): one JSON bundle holding the
 * profiles, chains, subscriptions, routing, per-app list and the
 * connection settings. Export writes it to a user-chosen file;
 * import replaces the app's data with it. Settings are applied
 * through the DataStore; a missing key keeps its current value.
 */
object BackupManager {

    private const val VERSION = 1

    /** The single entry a backup zip holds (Wave B 1.0.31). */
    const val ZIP_ENTRY_NAME = "backup.json"

    /** True when [bytes] start with the zip magic (PK\x03\x04) —
     * the file-name-independent zip sniff [LiteViewModel.importBackup]
     * and the WebDAV restore share (Wave B 1.0.31). */
    fun isZipBytes(bytes: ByteArray): Boolean =
        bytes.size >= 4 && bytes[0] == 0x50.toByte() &&
            bytes[1] == 0x4B.toByte() && bytes[2] == 0x03.toByte() &&
            bytes[3] == 0x04.toByte()

    /** Zip-bomb guard (Wave B 1.0.31): the JSON bundle itself is
     * capped at 10 MB on export, so a zip over 16 MB total or an
     * entry over 10 MB cannot be a backup we wrote. */
    private const val ZIP_MAX_TOTAL_BYTES = 16 * 1024 * 1024L
    private const val ZIP_MAX_ENTRY_BYTES = 10 * 1024 * 1024L

    /**
     * Zip export (Wave B 1.0.31): the same JSON bundle [exportJson]
     * builds, as the single `backup.json` entry of a zip — the
     * Aether sidecar files are already inside that JSON (base64),
     * so the zip needs no extra entries.
     */
    suspend fun exportZip(context: Context): ByteArray {
        return zipBackupJson(exportJson(context))
    }

    internal fun zipBackupJson(json: String): ByteArray {
        val bytes = json.toByteArray(Charsets.UTF_8)
        require(bytes.size <= ZIP_MAX_ENTRY_BYTES) {
            "Backup JSON exceeds the ${ZIP_MAX_ENTRY_BYTES / (1024 * 1024)} MiB import limit"
        }
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry(ZIP_ENTRY_NAME))
            zip.write(bytes)
            zip.closeEntry()
        }
        return out.toByteArray()
    }

    /**
     * Zip import (Wave B 1.0.31): validates the archive BEFORE
     * anything is applied, then delegates to [importJson] (which
     * validates the JSON bundle itself before writing). Rejected:
     * an oversized archive/entry, more than one entry, any entry
     * not named exactly `backup.json` (unknown names, absolute
     * paths and `..` traversal — zip-slip — all fail the name
     * check), a missing `backup.json`, or unreadable zip data.
     * Nothing is ever extracted to disk: the entry is read into
     * memory and handed to [importJson] as text.
     */
    suspend fun importZip(context: Context, bytes: ByteArray): Boolean {
        return try {
            if (bytes.size > ZIP_MAX_TOTAL_BYTES) return false
            var jsonText: String? = null
            var entries = 0
            ZipInputStream(bytes.inputStream().buffered()).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    entries++
                    if (entries > 1) return false
                    val name = entry.name
                    if (name != ZIP_ENTRY_NAME) return false
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(32 * 1024)
                    var total = 0L
                    while (true) {
                        val n = zip.read(buf)
                        if (n == -1) break
                        total += n
                        if (total > ZIP_MAX_ENTRY_BYTES) return false
                        out.write(buf, 0, n)
                    }
                    jsonText = String(out.toByteArray(), Charsets.UTF_8)
                    zip.closeEntry()
                }
            }
            if (entries != 1) return false
            val text = jsonText ?: return false
            importJson(context, text)
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Audit-1029 (M25): routing rules dropped by the last import
     * validation for failing isValidRoutingPattern (or an unknown
     * action) — reported in the log, and readable here after
     * importJson returns.
     */
    @Volatile
    var droppedRoutingRules: Int = 0
        private set

    /** Build the bundle JSON from the app's current data. */
    // 1.0.7 (D-1): suspend — the settings read used to runBlocking
    // with no try around it, so a DataStore error killed the whole
    // export. Callers already run on IO.
    suspend fun exportJson(context: Context): String {
        val filesDir = context.filesDir
        // Audit (#47): the settings snapshot cannot be taken under
        // FILE_LOCK — the settings reads suspend (DataStore .first()),
        // and a Java monitor cannot span a suspension point (Kotlin
        // 2.x errors on it). FILE_LOCK never guarded settings anyway:
        // DataStore writes don't take it, only the JSON file writers
        // (ProfileRepository, RoutingStore) do. So settings are read
        // first (suspend), then the file reads run under the lock.
        val settings = readSettingsSnapshot(context)
        return synchronized(ProfileRepository.FILE_LOCK) {
            exportFilesLocked(context, filesDir, settings)
        }
    }

    private suspend fun readSettingsSnapshot(context: Context): JSONObject {
        val settings = JSONObject()
        // 1.0.7 (D-1): a DataStore failure must not kill the whole
        // export — the profiles/chains still back up; settings just
        // stay out of the bundle.
        runCatching {
            val store = SettingsStore(context)
            runCatching { settings.put("kill_switch", store.killSwitchNow()) }
            runCatching { settings.put("auto_connect", store.autoConnectNow()) }
            runCatching { settings.put("battery_saver", store.batterySaverNow()) }
            runCatching { settings.put("sub_auto_update", store.subAutoUpdateNow()) }
            runCatching { settings.put("test_url", store.testUrlNow()) }
            runCatching { settings.put("dns_servers", store.dnsServersNow()) }
            runCatching { settings.put("socks_port", store.socksPort.first()) }
            runCatching { settings.put("socks_user", store.socksUser.first()) }
            runCatching { settings.put("socks_pass", store.socksPass.first()) }
            // Wave B (1.0.31): WebDAV backup target.
            runCatching { settings.put("webdav_url", store.webdavUrl.first()) }
            runCatching { settings.put("webdav_user", store.webdavUser.first()) }
            runCatching { settings.put("webdav_pass", store.webdavPass.first()) }
            runCatching { settings.put("socks_udp", store.socksUdp.first()) }
            runCatching { settings.put("socks_share_lan", store.socksShareLan.first()) }
            runCatching { settings.put("socks_dynamic_port", store.socksDynamicPort.first()) }
            runCatching { settings.put("mtu", store.mtu.first()) }
            runCatching { settings.put("iface_addr", store.ifaceAddr.first()) }
            runCatching { settings.put("http_proxy", store.httpProxy.first()) }
            runCatching { settings.put("fake_dns", store.fakeDns.first()) }
            runCatching { settings.put("local_dns", store.localDns.first()) }
            runCatching { settings.put("route_only", store.routeOnly.first()) }
            runCatching { settings.put("core_loglevel", store.coreLogLevel.first()) }
            runCatching { settings.put("domain_strategy", store.domainStrategy.first()) }
            runCatching { settings.put("mux_concurrency", store.muxConcurrency.first()) }
            runCatching { settings.put("mux_xudp_concurrency", store.muxXudpConcurrency.first()) }
            runCatching { settings.put("mux_xudp_quic", store.muxXudpQuic.first()) }
            runCatching { settings.put("domestic_dns", store.domesticDns.first()) }
            runCatching { settings.put("dns_hosts", store.dnsHosts.first()) }
            // Wave B (item 13): DNS guard + per-country DNS (stored
            // as the JSON string the setting itself keeps).
            runCatching { settings.put("dns_guard", store.dnsGuard.first()) }
            runCatching { settings.put("country_dns", countryDnsJson(store.countryDnsNow())) }
            runCatching { settings.put("real_ping_concurrency", store.realPingConcurrency.first()) }
            runCatching { settings.put("ip_api_url", store.ipApiUrl.first()) }
            runCatching { settings.put("proxy_only", store.proxyOnly.first()) }
            runCatching { settings.put("show_speed_notif", store.showSpeedNotif.first()) }
            runCatching { settings.put("confirm_delete", store.confirmDelete.first()) }
            runCatching { settings.put("show_all_groups", store.showAllGroups.first()) }
            runCatching { settings.put("language", store.language.first()) }
            runCatching { settings.put("auto_start_boot", store.autoStartBoot.first()) }
            runCatching { settings.put("sub_auto_test", store.subAutoTest.first()) }
            runCatching { settings.put("sub_auto_sort", store.subAutoSort.first()) }
            runCatching { settings.put("sub_auto_remove_invalid", store.subAutoRemoveInvalid.first()) }
            runCatching { settings.put("hev_loglevel", store.hevLogLevel.first()) }
            runCatching { settings.put("hev_rw_timeout", store.hevRwTimeout.first()) }
            runCatching { settings.put("theme_mode", store.themeMode.first()) }
            runCatching { settings.put("home_design", store.homeDesign.first()) }
            runCatching { settings.put("balancer_groups", JSONArray(store.balancerGroups.first().toList())) }
            runCatching { settings.put("double_column", store.doubleColumn.first()) }
            runCatching { store.selectedGroup.first()?.let { settings.put("selected_group", it) } }
            runCatching { settings.put("auto_probe_url", store.autoProbeUrl.first()) }
            runCatching { settings.put("auto_check_seconds", store.autoCheckSeconds.first()) }
            runCatching { settings.put("auto_sweep_minutes", store.autoSweepMinutes.first()) }
            runCatching { settings.put("auto_switch_margin", store.autoSwitchMargin.first()) }
            runCatching { settings.put("auto_retry", store.autoRetry.first()) }
            runCatching { settings.put("auto_speed_drop", store.autoSpeedDrop.first()) }
            runCatching { settings.put("auto_speed_drop_kbps", store.autoSpeedDropKbps.first()) }
            runCatching { settings.put("auto_speed_drop_seconds", store.autoSpeedDropSeconds.first()) }
            // Wave B item 6: the Auto country-exclusion set.
            runCatching { settings.put("auto_excluded_countries", JSONArray(store.autoExcludedCountriesNow().toList())) }
            runCatching { settings.put("dynamic_color", store.dynamicColor.first()) }
            runCatching { settings.put("accent_palette", store.accentPalette.first()) }
            runCatching { settings.put("block_ads", store.blockAds.first()) }
            runCatching { settings.put("sub_update_interval", store.subUpdateIntervalHours.first()) }
            runCatching { settings.put("sub_refresh_actions_pending", store.subActionsPendingNow()) }
            runCatching { settings.put("local_proxy", store.localProxy.first()) }
            runCatching { settings.put("use_hev_tun", store.useHev.first()) }
            runCatching { settings.put("root_mode", store.rootMode.first()) }
            runCatching { settings.put("root_lan_share", store.rootLanShare.first()) }
            runCatching { store.selectedProfileId.first()?.let { settings.put("selected_profile_id", it) } }
            runCatching { store.lastWinnerLink.first()?.let { settings.put("last_winner_link", it) } }
            runCatching { settings.put("auto_last_pick", store.autoLastPickRawNow()) }
            runCatching { settings.put("mux", store.mux.first()) }
            runCatching { settings.put("sniffing", store.sniffing.first()) }
            runCatching { settings.put("fragment", store.fragment.first()) }
            runCatching { settings.put("routing_mode", store.routingMode.first()) }
            runCatching { settings.put("perapp_mode", RoutingStore(context).loadPerApp().mode) }
            runCatching { settings.put("ipv6_enabled", store.ipv6Enabled.first()) }
            runCatching { settings.put("prefer_ipv6", store.preferIpv6.first()) }
            runCatching { settings.put("aether_listen_port", store.aetherListenPort.first()) }
            runCatching { settings.put("aether_keys_settings", store.aetherKeysSettings.first()) }
            runCatching { settings.put("asset_geoip_url", store.assetGeoipUrl.first()) }
            runCatching { settings.put("asset_geosite_url", store.assetGeositeUrl.first()) }
            runCatching { settings.put("asset_psiphon_url", store.assetPsiphonUrl.first()) }
        }
        return settings
    }

    private fun exportFilesLocked(context: Context, filesDir: File, settings: JSONObject): String {
        // 1.0.20: an unparseable live file used to be silently
        // replaced with an empty array/object, so the export
        // "succeeded" with a backup that WIPES all data on restore.
        // Fail the export instead — a missing file is still empty.
        // Audit (#48): reads are capped at 10 MB.
        fun read(name: String): JSONArray {
            val f = File(filesDir, name)
            if (!f.exists()) return JSONArray()
            if (f.length() > 10 * 1024 * 1024L) throw java.io.IOException("backup file too large: $name")
            return JSONArray(f.readText())
        }
        fun readObj(name: String): JSONObject {
            val f = File(filesDir, name)
            if (!f.exists()) return JSONObject()
            if (f.length() > 10 * 1024 * 1024L) throw java.io.IOException("backup file too large: $name")
            return JSONObject(f.readText())
        }
        val (aether, aetherErrors) = aetherFiles(File(filesDir, "aether"))
        val bundle = JSONObject()
            .put("version", VERSION)
            .put("profiles", read("profiles.json"))
            .put("chains", read("chains.json"))
            .put("subscriptions", read("subscriptions.json"))
            .put("routing", readObj("routing.json"))
            .put("perapp", readObj("perapp.json"))
            .put("usage", readObj("usage.json"))
            .put("deleted_links", read("deleted-links.json"))
            .put("aether_files", aether)
            // Audit (#1): an empty aether_files object is ambiguous —
            // a backup taken before Aether was ever used exports {}.
            // Record whether the export actually held Aether files, so
            // import can tell "no Aether data" from "empty Aether set".
            .put("aether_had_files", aether.length() > 0)
            .put("settings", settings)
        // Audit (#48): a failed Aether file read is recorded in the
        // bundle instead of silently omitted — the 1.0.20 stale
        // deletion would otherwise destroy that live identity on
        // restore. Import ignores this key.
        if (aetherErrors.isNotEmpty()) {
            bundle.put("aether_read_errors", JSONArray(aetherErrors))
        }
        return bundle.toString(2)
    }

    /**
     * The Aether work dir as {relative path: base64}. Files over 1 MB
     * are skipped (downloaded Psiphon data is re-fetched on demand).
     */
    /**
     * The Aether work dir as {relative path: base64}. Files over 1 MB
     * are skipped (downloaded Psiphon data is re-fetched on demand).
     * Returns the object plus the relative paths that FAILED to read,
     * so the export can record them instead of silently omitting an
     * identity (audit #48).
     */
    private fun aetherFiles(dir: File): Pair<JSONObject, List<String>> {
        val out = JSONObject()
        val errors = mutableListOf<String>()
        try {
            if (!dir.isDirectory) return out to errors
            dir.walkTopDown().filter { it.isFile }.forEach { f ->
                try {
                    if (f.length() > 1_048_576L) return@forEach
                    val rel = f.relativeTo(dir).path.replace(File.separatorChar, '/')
                    out.put(rel, android.util.Base64.encodeToString(f.readBytes(), android.util.Base64.NO_WRAP))
                } catch (_: Exception) {
                    runCatching { errors += f.relativeTo(dir).path.replace(File.separatorChar, '/') }
                }
            }
        } catch (_: Exception) {
        }
        return out to errors
    }

    /**
     * Type-check every known settings key; throws on a wrong type, so
     * importJson can validate the whole bundle before writing anything
     * (issue #88). Unknown keys are ignored (forward compatibility).
     */
    private fun validateSettings(settings: JSONObject) {
        val booleans = setOf(
            "kill_switch", "auto_connect", "battery_saver", "sub_auto_update",
            "socks_udp", "socks_share_lan", "socks_dynamic_port", "http_proxy",
            "fake_dns", "local_dns", "route_only", "mux_xudp_quic", "proxy_only",
            "show_speed_notif", "confirm_delete", "show_all_groups",
            "auto_start_boot", "sub_auto_test", "sub_auto_sort",
            "sub_auto_remove_invalid", "double_column", "auto_retry",
            "dynamic_color", "local_proxy", "use_hev_tun", "root_mode",
            "root_lan_share", "mux", "sniffing", "fragment",
            "ipv6_enabled", "prefer_ipv6", "block_ads",
            "sub_refresh_actions_pending", "dns_guard",
        )
        val strings = setOf(
            "test_url", "dns_servers", "socks_port", "socks_user", "socks_pass",
            "webdav_url", "webdav_user", "webdav_pass",
            "mtu", "iface_addr", "core_loglevel", "domain_strategy",
            "mux_concurrency", "mux_xudp_concurrency", "domestic_dns",
            "dns_hosts", "real_ping_concurrency", "ip_api_url", "language",
            "hev_loglevel", "hev_rw_timeout", "theme_mode", "home_design", "selected_group",
            "auto_probe_url", "auto_check_seconds", "auto_sweep_minutes",
            "auto_switch_margin", "auto_speed_drop_kbps", "auto_speed_drop_seconds",
            "aether_listen_port", "aether_keys_settings",
            "asset_geoip_url", "asset_geosite_url", "asset_psiphon_url",
            "routing_mode", "perapp_mode", "selected_profile_id",
            "last_winner_link", "auto_last_pick", "accent_palette",
            "country_dns",
        )
        val ints = setOf("sub_update_interval")
        for (key in ints) {
            val v = settings.opt(key)
            if (v === JSONObject.NULL) {
                throw IllegalArgumentException("setting $key is null")
            }
            if (v != null && v !is Int) {
                throw IllegalArgumentException("setting $key is not an int")
            }
        }
        for (key in booleans) {
            val v = settings.opt(key)
            if (v === JSONObject.NULL) {
                throw IllegalArgumentException("setting $key is null")
            }
            if (v != null && v !is Boolean) {
                throw IllegalArgumentException("setting $key is not a boolean")
            }
        }
        for (key in strings) {
            val v = settings.opt(key)
            if (v === JSONObject.NULL) {
                throw IllegalArgumentException("setting $key is null")
            }
            if (v != null && v !is String) {
                throw IllegalArgumentException("setting $key is not a string")
            }
        }
        // Audit (#15): a JSON null for balancer_groups used to pass
        // validation and then wipe every group on apply.
        val bg = settings.opt("balancer_groups")
        if (bg === JSONObject.NULL) {
            throw IllegalArgumentException("balancer_groups is null")
        }
        if (bg != null && bg !is JSONArray) {
            throw IllegalArgumentException("balancer_groups is not an array")
        }
        // Audit (#49): every element must be a string.
        if (bg is JSONArray) {
            for (i in 0 until bg.length()) {
                if (bg.get(i) !is String) {
                    throw IllegalArgumentException("balancer_groups element $i is not a string")
                }
            }
        }
        // Wave B item 6: same shape as balancer_groups — an array of
        // strings, nothing else.
        val excluded = settings.opt("auto_excluded_countries")
        if (excluded === JSONObject.NULL) {
            throw IllegalArgumentException("auto_excluded_countries is null")
        }
        if (excluded != null && excluded !is JSONArray) {
            throw IllegalArgumentException("auto_excluded_countries is not an array")
        }
        if (excluded is JSONArray) {
            for (i in 0 until excluded.length()) {
                if (excluded.get(i) !is String) {
                    throw IllegalArgumentException("auto_excluded_countries element $i is not a string")
                }
            }
        }
        // Audit (#46): auto_last_pick may be a JSON object (not only
        // a string holding one) — accept both forms.
        val picks = settings.opt("auto_last_pick")
        if (picks is String) JSONObject(picks) // throws when not an object
        else if (picks != null && picks !== JSONObject.NULL && picks !is JSONObject) {
            throw IllegalArgumentException("auto_last_pick is not an object")
        } else if (picks === JSONObject.NULL) {
            throw IllegalArgumentException("auto_last_pick is null")
        }
        // Audit (#50): type-only validation let invalid VALUES restore
        // cleanly (bad ports, languages, modes). Reject them here, so
        // the import fails before anything is written.
        fun bad(key: String): Nothing =
            throw IllegalArgumentException("setting $key has an invalid value")
        settings.optString("language").takeIf { it.isNotEmpty() }?.let {
            if (it !in setOf("auto", "fa", "en")) bad("language")
        }
        settings.optString("theme_mode").takeIf { it.isNotEmpty() }?.let {
            if (it !in setOf("system", "dark", "light")) bad("theme_mode")
        }
        settings.optString("home_design").takeIf { it.isNotEmpty() }?.let {
            if (it != HOME_DESIGN_DAMAVAND && it != HOME_DESIGN_PORTAL && it != HOME_DESIGN_PEAK) bad("home_design")
        }
        settings.optString("routing_mode").takeIf { it.isNotEmpty() }?.let {
            if (it !in setOf("global", "bypass_lan", "bypass_ir", "bypass_lan_ir", "custom")) bad("routing_mode")
        }
        settings.optString("perapp_mode").takeIf { it.isNotEmpty() }?.let {
            if (it !in setOf("off", "bypass", "allow_only")) bad("perapp_mode")
        }
        settings.optString("socks_port").takeIf { it.isNotEmpty() }?.let {
            if (it.toIntOrNull() !in 1..65535) bad("socks_port")
        }
        settings.optString("aether_listen_port").takeIf { it.isNotEmpty() }?.let {
            if (it.toIntOrNull() !in 1..65535) bad("aether_listen_port")
        }
        settings.optString("mtu").takeIf { it.isNotEmpty() }?.let {
            if (it.toIntOrNull() !in 576..9000) bad("mtu")
        }
        settings.optString("auto_check_seconds").takeIf { it.isNotEmpty() }?.let {
            if (it.toIntOrNull() == null || it.toInt() < 0) bad("auto_check_seconds")
        }
        settings.optString("auto_speed_drop_kbps").takeIf { it.isNotEmpty() }?.let {
            if (it.toIntOrNull() !in 10..10000) bad("auto_speed_drop_kbps")
        }
        settings.optString("auto_speed_drop_seconds").takeIf { it.isNotEmpty() }?.let {
            if (it.toIntOrNull() !in 5..120) bad("auto_speed_drop_seconds")
        }
        settings.optString("core_loglevel").takeIf { it.isNotEmpty() }?.let {
            if (it.lowercase() !in setOf("error", "warning", "info", "debug", "none")) bad("core_loglevel")
        }
        settings.optString("hev_loglevel").takeIf { it.isNotEmpty() }?.let {
            if (it.lowercase() !in setOf("error", "warning", "info", "debug", "none")) bad("hev_loglevel")
        }
        settings.optString("domain_strategy").takeIf { it.isNotEmpty() }?.let {
            if (it !in setOf("AsIs", "IPIfNonMatch", "IPOnDemand")) bad("domain_strategy")
        }
    }

    /**
     * Audit (#11): schema validation of the data sections, before
     * anything is written. A bundle whose profiles/routing hold
     * wrong-typed elements used to stage verbatim and wipe the data
     * on the next load. Throws on the first bad section.
     */
    private fun validateDataSections(bundle: JSONObject) {
        droppedRoutingRules = 0
        fun bad(section: String): Nothing =
            throw IllegalArgumentException("backup section $section is malformed")
        // 1.0.28 (audit-1027): duplicate profile ids — reject, so
        // one profile cannot hide another after restore.
        val seenProfileIds = mutableSetOf<String>()
        for (key in listOf("profiles", "chains", "subscriptions", "deleted_links")) {
            val v = bundle.opt(key)
            if (v != null && v !== JSONObject.NULL && v !is JSONArray) bad(key)
            if (v is JSONArray) {
                for (i in 0 until v.length()) {
                    val el = v.get(i)
                    when (key) {
                        "profiles" -> if (el !is JSONObject ||
                            el.optString("id").isEmpty() || el.optString("link").isEmpty() ||
                            !seenProfileIds.add(el.optString("id"))
                        ) bad(key)
                        "chains" -> if (el !is JSONObject ||
                            el.optString("id").isEmpty() || el.optJSONArray("memberIds") == null
                        ) bad(key)
                        "subscriptions" -> if (el !is JSONObject ||
                            el.optString("url").isEmpty()
                        ) bad(key)
                        "deleted_links" -> if (el !is String) bad(key)
                    }
                }
            }
        }
        for (key in listOf("routing", "perapp", "usage", "aether_files")) {
            val v = bundle.opt(key)
            if (v != null && v !== JSONObject.NULL && v !is JSONObject) bad(key)
        }
        val routing = bundle.optJSONObject("routing")
        if (routing != null) {
            val rules = routing.opt("rules")
            if (rules != null && rules !== JSONObject.NULL && rules !is JSONArray) bad("routing.rules")
            if (rules is JSONArray) {
                // Audit-1029 (M25): a restored rule is validated
                // the same way the dialog and addRules validate
                // one — a bad pattern (ext:geosite.dat, port:443,
                // an invalid IP) or action is DROPPED, not staged,
                // or it would kill every connect after the restore.
                // Malformed (non-object / missing fields) rules still
                // fail the whole import, as before.
                val kept = JSONArray()
                var dropped = 0
                for (i in 0 until rules.length()) {
                    val r = rules.get(i)
                    if (r !is JSONObject || r.optString("id").isEmpty() ||
                        r.optString("pattern").isEmpty() || r.optString("action").isEmpty()
                    ) bad("routing.rules")
                    if (!isValidRoutingPattern(r.optString("pattern")) ||
                        r.optString("action") !in setOf("proxy", "direct", "block")
                    ) {
                        dropped++
                        continue
                    }
                    kept.put(r)
                }
                droppedRoutingRules = dropped
                if (dropped > 0) {
                    AppLog.w(
                        "BackupManager",
                        "backup restore: dropped $dropped invalid routing rule(s)",
                    )
                    routing.put("rules", kept)
                }
            }
            val mode = routing.opt("mode")
            if (mode != null && mode !== JSONObject.NULL && mode !is String) bad("routing.mode")
        }
        val perapp = bundle.optJSONObject("perapp")
        if (perapp != null) {
            val pkgs = perapp.opt("packages")
            if (pkgs != null && pkgs !== JSONObject.NULL && pkgs !is JSONArray) bad("perapp.packages")
            if (pkgs is JSONArray) {
                for (i in 0 until pkgs.length()) {
                    if (pkgs.get(i) !is String) bad("perapp.packages")
                }
            }
        }
        val usage = bundle.optJSONObject("usage")
        if (usage != null) {
            val keys = usage.keys()
            while (keys.hasNext()) {
                val day = usage.opt(keys.next())
                if (day != null && day !== JSONObject.NULL && day !is JSONObject) bad("usage")
                if (day is JSONObject) {
                    val ks = day.keys()
                    while (ks.hasNext()) {
                        if (day.opt(ks.next()) !is Number) bad("usage")
                    }
                }
            }
        }
    }

    /**
     * Replace the app's data with the bundle. Returns false when the
     * text is not a Lite backup at all; a bundle that parses is
     * applied even if some section is missing.
     *
     * 1.0.1.2 (#88): the import is atomic — the whole bundle,
     * including every settings value, is validated BEFORE anything
     * is written, and the data files are staged to temp files and
     * swapped in only when all of them staged. A malformed bundle
     * used to report failure AFTER the live profiles were already
     * replaced, with no rollback.
     */
    // 1.0.7 (D-1): suspend, like exportJson — the settings apply
    // used to runBlocking. The caller already runs on IO.
    suspend fun importJson(context: Context, text: String): Boolean {
        return try {
            val bundle = JSONObject(text)
            if (bundle.optInt("version", 0) < 1) return false
            if (!bundle.has("profiles") && !bundle.has("subscriptions")) return false
            val settings = bundle.optJSONObject("settings")
            if (settings != null) validateSettings(settings)
            // Audit (#10, #11): wrong-typed sections and malformed
            // data elements fail the import BEFORE anything is
            // written, instead of staging verbatim and wiping data
            // on the next load.
            validateDataSections(bundle)
            // 1.0.28 (audit-1027 #273): a restored selection naming
            // a profile/chain/subscription the bundle does not hold
            // is dangling — drop it (and stale auto_last_pick
            // entries) before the settings are applied, instead of
            // leaving a selection that matches nothing.
            if (settings != null) dropDanglingSelection(settings, bundle)
            val filesDir = context.filesDir
            // Preserve pre-import settings in case any later part of the
            // restore fails. Applying a settings bundle can itself fail
            // partway through, so that path needs rollback too.
            val previousSettings = if (settings != null) readSettingsSnapshot(context) else null
            suspend fun rollbackSettings() {
                val snapshot = previousSettings ?: return
                if (applySettings(context, snapshot)) {
                    android.util.Log.e("BackupManager", "restore failed and settings rollback was incomplete")
                }
            }
            if (settings != null && applySettings(context, settings)) {
                rollbackSettings()
                return false
            }
            // Audit (#13): the stage+swap AND the Aether apply run
            // under FILE_LOCK together, so a concurrent RoutingStore
            // write cannot interleave and resurrect pre-restore data.
            // The swap backups are kept until the Aether apply
            // finishes, so an Aether failure rolls the data back too.
            val dataApplied = runCatching {
                synchronized(ProfileRepository.FILE_LOCK) restore@{
                val staged = mutableListOf<Pair<File, File>>()
                fun stage(name: String, value: Any?) {
                    if (value == null) return
                    val tmp = File(filesDir, "$name.tmp")
                    tmp.writeText(value.toString())
                    staged += tmp to File(filesDir, name)
                }
                try {
                    // Audit (#12): a section ABSENT from the bundle is
                    // staged as empty, not left as the live file — a
                    // restore is the backup, not a mix of backup and
                    // pre-restore state. aether_files is the exception
                    // (see #1 below): absence means "no Aether data".
                    stage("profiles.json", bundle.optJSONArray("profiles") ?: JSONArray())
                    stage("chains.json", bundle.optJSONArray("chains") ?: JSONArray())
                    stage("subscriptions.json", bundle.optJSONArray("subscriptions") ?: JSONArray())
                    stage("routing.json", bundle.optJSONObject("routing") ?: JSONObject())
                    stage("perapp.json", bundle.optJSONObject("perapp") ?: JSONObject())
                    stage("usage.json", bundle.optJSONObject("usage") ?: JSONObject())
                    stage("deleted-links.json", bundle.optJSONArray("deleted_links") ?: JSONArray())
                } catch (_: Exception) {
                    staged.forEach { (tmp, _) -> runCatching { tmp.delete() } }
                    return@restore false
                }
                val swapped = mutableListOf<Pair<File, File>>()
                val created = mutableListOf<File>()
                try {
                    staged.forEach { (tmp, target) ->
                        val backup = if (target.exists()) File(filesDir, target.name + ".bak") else null
                        if (backup != null) {
                            if (!target.renameTo(backup)) throw java.io.IOException("backup failed for ${target.name}")
                            swapped += backup to target
                        } else {
                            created += target
                        }
                        if (!tmp.renameTo(target)) {
                            tmp.copyTo(target, overwrite = true)
                            tmp.delete()
                        }
                    }
                } catch (_: Exception) {
                    swapped.forEach { (backup, target) ->
                        runCatching {
                            target.delete()
                            backup.renameTo(target)
                        }
                    }
                    created.forEach { target -> runCatching { target.delete() } }
                    staged.forEach { (tmp, _) -> runCatching { tmp.delete() } }
                    return@restore false
                }
                // Aether, inside the same lock. Audit (#1): only a
                // bundle that actually held Aether files (non-empty
                // object, or the aether_had_files flag) may delete
                // stale files — an empty object from a backup taken
                // before Aether was used must NOT wipe the current
                // identities. A missing key is also "no Aether data".
                var aetherFailed = false
                val aetherObj = bundle.optJSONObject("aether_files")
                val aetherHadFiles = bundle.optBoolean("aether_had_files", false)
                if (aetherObj != null && (aetherHadFiles || aetherObj.length() > 0)) {
                    aetherFailed = !applyAetherFiles(filesDir, aetherObj)
                }
                if (aetherFailed) {
                    swapped.forEach { (backup, target) ->
                        runCatching {
                            target.delete()
                            backup.renameTo(target)
                        }
                    }
                    created.forEach { target -> runCatching { target.delete() } }
                    staged.forEach { (tmp, _) -> runCatching { tmp.delete() } }
                    return@restore false
                }
                swapped.forEach { (backup, _) -> runCatching { backup.delete() } }
                // The restored files are a new generation: any corrupt
                // flag held from the pre-restore files must not block
                // future saves of the restored data.
                runCatching { ProfileRepository(context).clearCorruptFlags() }
                    true
                }
            }.getOrDefault(false)
            if (!dataApplied) {
                rollbackSettings()
                return false
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    /** Apply the bundle's Aether files; false when any file failed. */
    private fun applyAetherFiles(filesDir: File, obj: JSONObject): Boolean {
        val dir = File(filesDir, "aether")
        val staged = File(filesDir, "aether.restore.tmp")
        val backup = File(filesDir, "aether.restore.bak")
        return try {
            // Recover a previous interrupted directory swap, then remove
            // stale staging/backup data before creating a new generation.
            if (backup.exists()) {
                if (!dir.exists()) {
                    if (!backup.renameTo(dir)) return false
                } else if (!backup.deleteRecursively()) {
                    return false
                }
            }
            if (staged.exists() && !staged.deleteRecursively()) return false
            if (!staged.mkdirs() && !staged.isDirectory) return false

            val keys = obj.keys()
            while (keys.hasNext()) {
                val rel = keys.next()
                val encoded = obj.opt(rel)
                if (rel.isBlank() || encoded !is String) {
                    staged.deleteRecursively()
                    return false
                }
                val target = File(staged, rel)
                if (!target.canonicalPath.startsWith(staged.canonicalPath + File.separator)) {
                    staged.deleteRecursively()
                    return false
                }
                val bytes = try {
                    android.util.Base64.decode(encoded, android.util.Base64.DEFAULT)
                } catch (_: Exception) {
                    staged.deleteRecursively()
                    return false
                }
                if (bytes.size > 1_048_576) {
                    staged.deleteRecursively()
                    return false
                }
                val parent = target.parentFile ?: run {
                    staged.deleteRecursively()
                    return false
                }
                if (!parent.exists() && !parent.mkdirs()) {
                    staged.deleteRecursively()
                    return false
                }
                target.writeBytes(bytes)
            }

            val hadPrevious = dir.exists()
            if (hadPrevious && !dir.renameTo(backup)) {
                staged.deleteRecursively()
                return false
            }
            if (!staged.renameTo(dir)) {
                if (hadPrevious) backup.renameTo(dir)
                staged.deleteRecursively()
                return false
            }
            if (backup.exists() && !backup.deleteRecursively()) {
                android.util.Log.w("BackupManager", "restored Aether data but could not remove old backup directory")
            }
            true
        } catch (_: Exception) {
            runCatching { staged.deleteRecursively() }
            if (backup.exists() && !dir.exists()) runCatching { backup.renameTo(dir) }
            false
        }
    }

    /**
     * 1.0.28 (audit-1027 #273): drop a selected_profile_id (and
     * auto_last_pick entries) naming ids absent from the bundle's
     * own profiles/chains/subscriptions, so a restore can never
     * leave a dangling selection. A plain id is checked against
     * the profiles, a chain: id against the chains, an auto: id
     * against the subscriptions (id or pre-1.0.11 URL key);
     * auto:all / auto:manual need no subscription. auto_last_pick
     * maps auto ids to profile ids — entries whose picked profile
     * is absent are dropped.
     */
    private fun dropDanglingSelection(settings: JSONObject, bundle: JSONObject) {
        fun idsOf(key: String, field: String): Set<String> {
            val arr = bundle.optJSONArray(key) ?: return emptySet()
            return (0 until arr.length()).mapNotNull {
                arr.optJSONObject(it)?.optString(field)?.takeIf { s -> s.isNotEmpty() }
            }.toSet()
        }
        val profileIds = idsOf("profiles", "id")
        val chainIds = idsOf("chains", "id")
        val subKeys = idsOf("subscriptions", "id") + idsOf("subscriptions", "url")
        val sel = settings.optString("selected_profile_id").takeIf { it.isNotEmpty() }
        if (sel != null) {
            val keep = when {
                AutoSelectIds.isAuto(sel) -> {
                    val groupKey = runCatching { AutoSelectIds.groupKeyOf(sel) }.getOrNull()
                    groupKey == "__all__" || groupKey == "" || (groupKey != null && groupKey in subKeys)
                }
                sel.startsWith("chain:") -> sel.removePrefix("chain:") in chainIds
                else -> sel in profileIds
            }
            if (!keep) settings.remove("selected_profile_id")
        }
        val picksObj = when (val picks = settings.opt("auto_last_pick")) {
            is JSONObject -> picks
            is String -> runCatching { JSONObject(picks) }.getOrNull()
            else -> null
        }
        if (picksObj != null) {
            val keys = picksObj.keys()
            val drop = mutableListOf<String>()
            while (keys.hasNext()) {
                val k = keys.next()
                if (picksObj.optString(k) !in profileIds) drop += k
            }
            drop.forEach { picksObj.remove(it) }
            // A string-held map was parsed into a fresh object —
            // write the filtered copy back.
            settings.put("auto_last_pick", picksObj)
        }
    }

    /**
     * Apply the bundle's settings through the DataStore, per key.
     * Returns true when any setter failed (the caller then reports
     * failure before any data file is touched).
     */
    private suspend fun applySettings(context: Context, settings: JSONObject): Boolean {
        var settingsFailed = false
        runCatching {
            val store = SettingsStore(context)
            suspend fun applySetting(block: suspend () -> Unit) {
                try { block() } catch (_: Exception) { settingsFailed = true }
            }
            if (settings.has("kill_switch")) applySetting { store.setKillSwitch(settings.getBoolean("kill_switch")) }
            if (settings.has("auto_connect")) applySetting { store.setAutoConnect(settings.getBoolean("auto_connect")) }
            if (settings.has("battery_saver")) applySetting { store.setBatterySaver(settings.getBoolean("battery_saver")) }
            if (settings.has("sub_auto_update")) applySetting { store.setSubAutoUpdate(settings.getBoolean("sub_auto_update")) }
            if (settings.has("test_url")) applySetting { store.setTestUrl(settings.getString("test_url")) }
            if (settings.has("dns_servers")) applySetting { store.setDnsServers(settings.getString("dns_servers")) }
            if (settings.has("socks_port")) applySetting { store.setSocksPort(settings.getString("socks_port")) }
            if (settings.has("socks_user")) applySetting { store.setSocksUser(settings.getString("socks_user")) }
            if (settings.has("socks_pass")) applySetting { store.setSocksPass(settings.getString("socks_pass")) }
            if (settings.has("webdav_url")) applySetting { store.setWebdavUrl(settings.getString("webdav_url")) }
            if (settings.has("webdav_user")) applySetting { store.setWebdavUser(settings.getString("webdav_user")) }
            if (settings.has("webdav_pass")) applySetting { store.setWebdavPass(settings.getString("webdav_pass")) }
            if (settings.has("socks_udp")) applySetting { store.setSocksUdp(settings.getBoolean("socks_udp")) }
            if (settings.has("socks_share_lan")) applySetting { store.setSocksShareLan(settings.getBoolean("socks_share_lan")) }
            if (settings.has("socks_dynamic_port")) applySetting { store.setSocksDynamicPort(settings.getBoolean("socks_dynamic_port")) }
            if (settings.has("mtu")) applySetting { store.setMtu(settings.getString("mtu")) }
            if (settings.has("iface_addr")) applySetting { store.setIfaceAddr(settings.getString("iface_addr")) }
            if (settings.has("http_proxy")) applySetting { store.setHttpProxy(settings.getBoolean("http_proxy")) }
            if (settings.has("fake_dns")) applySetting { store.setFakeDns(settings.getBoolean("fake_dns")) }
            if (settings.has("local_dns")) applySetting { store.setLocalDns(settings.getBoolean("local_dns")) }
            if (settings.has("route_only")) applySetting { store.setRouteOnly(settings.getBoolean("route_only")) }
            if (settings.has("core_loglevel")) applySetting { store.setCoreLogLevel(settings.getString("core_loglevel")) }
            if (settings.has("domain_strategy")) applySetting { store.setDomainStrategy(settings.getString("domain_strategy")) }
            if (settings.has("mux_concurrency")) applySetting { store.setMuxConcurrency(settings.getString("mux_concurrency")) }
            if (settings.has("mux_xudp_concurrency")) applySetting { store.setMuxXudpConcurrency(settings.getString("mux_xudp_concurrency")) }
            if (settings.has("mux_xudp_quic")) applySetting { store.setMuxXudpQuic(settings.getBoolean("mux_xudp_quic")) }
            if (settings.has("domestic_dns")) applySetting { store.setDomesticDns(settings.getString("domestic_dns")) }
            if (settings.has("dns_hosts")) applySetting { store.setDnsHosts(settings.getString("dns_hosts")) }
            // Wave B (item 13): DNS guard + per-country DNS (the
            // setter re-validates the map, so a tampered backup
            // cannot smuggle in an unknown country or a bad server).
            if (settings.has("dns_guard")) applySetting { store.setDnsGuard(settings.getBoolean("dns_guard")) }
            if (settings.has("country_dns")) applySetting { store.setCountryDns(parseCountryDns(settings.getString("country_dns"))) }
            if (settings.has("real_ping_concurrency")) applySetting { store.setRealPingConcurrency(settings.getString("real_ping_concurrency")) }
            if (settings.has("ip_api_url")) applySetting { store.setIpApiUrl(settings.getString("ip_api_url")) }
            if (settings.has("proxy_only")) applySetting { store.setProxyOnly(settings.getBoolean("proxy_only")) }
            if (settings.has("show_speed_notif")) applySetting { store.setShowSpeedNotif(settings.getBoolean("show_speed_notif")) }
            if (settings.has("confirm_delete")) applySetting { store.setConfirmDelete(settings.getBoolean("confirm_delete")) }
            if (settings.has("show_all_groups")) applySetting { store.setShowAllGroups(settings.getBoolean("show_all_groups")) }
            if (settings.has("language")) applySetting { store.setLanguage(settings.getString("language") ?: "auto") }
            if (settings.has("auto_start_boot")) applySetting { store.setAutoStartBoot(settings.getBoolean("auto_start_boot")) }
            if (settings.has("sub_auto_test")) applySetting { store.setSubAutoTest(settings.getBoolean("sub_auto_test")) }
            if (settings.has("sub_auto_sort")) applySetting { store.setSubAutoSort(settings.getBoolean("sub_auto_sort")) }
            if (settings.has("sub_auto_remove_invalid")) applySetting { store.setSubAutoRemoveInvalid(settings.getBoolean("sub_auto_remove_invalid")) }
            if (settings.has("hev_loglevel")) applySetting { store.setHevLogLevel(settings.getString("hev_loglevel")) }
            if (settings.has("hev_rw_timeout")) applySetting { store.setHevRwTimeout(settings.getString("hev_rw_timeout")) }
            if (settings.has("theme_mode")) applySetting { store.setThemeMode(settings.getString("theme_mode") ?: "system") }
            if (settings.has("home_design")) applySetting {
                settings.optString("home_design").takeIf {
                    it == HOME_DESIGN_DAMAVAND || it == HOME_DESIGN_PORTAL || it == HOME_DESIGN_PEAK
                }?.let { store.setHomeDesign(it) }
            }
            if (settings.has("balancer_groups")) applySetting {
                val arr = settings.optJSONArray("balancer_groups")
                if (arr != null) {
                    val keys = (0 until arr.length())
                        .mapNotNull { if (arr.get(it) is String) arr.getString(it) else null }.toSet()
                    store.setBalancerGroups(keys)
                }
            }
            if (settings.has("double_column")) applySetting { store.setDoubleColumn(settings.getBoolean("double_column")) }
            if (settings.has("selected_group")) applySetting { store.setSelectedGroup(settings.optString("selected_group").takeIf { it.isNotEmpty() }) }
            if (settings.has("auto_probe_url")) applySetting { store.setAutoProbeUrl(settings.getString("auto_probe_url")) }
            if (settings.has("auto_check_seconds")) applySetting { store.setAutoCheckSeconds(settings.getString("auto_check_seconds")) }
            if (settings.has("auto_sweep_minutes")) applySetting { store.setAutoSweepMinutes(settings.getString("auto_sweep_minutes")) }
            if (settings.has("auto_switch_margin")) applySetting { store.setAutoSwitchMargin(settings.getString("auto_switch_margin")) }
            if (settings.has("auto_retry")) applySetting { store.setAutoRetry(settings.getBoolean("auto_retry")) }
            if (settings.has("auto_speed_drop")) applySetting { store.setAutoSpeedDrop(settings.getBoolean("auto_speed_drop")) }
            if (settings.has("auto_speed_drop_kbps")) applySetting { store.setAutoSpeedDropKbps(settings.getString("auto_speed_drop_kbps")) }
            if (settings.has("auto_speed_drop_seconds")) applySetting { store.setAutoSpeedDropSeconds(settings.getString("auto_speed_drop_seconds")) }
            // Wave B item 6: the Auto country-exclusion set (the
            // setter normalises to uppercase 2-letter codes).
            if (settings.has("auto_excluded_countries")) applySetting {
                val arr = settings.optJSONArray("auto_excluded_countries")
                if (arr != null) {
                    val codes = (0 until arr.length())
                        .mapNotNull { if (arr.get(it) is String) arr.getString(it) else null }.toSet()
                    store.setAutoExcludedCountries(codes)
                }
            }
            if (settings.has("dynamic_color")) applySetting { store.setDynamicColor(settings.getBoolean("dynamic_color")) }
            if (settings.has("accent_palette")) applySetting { store.setAccentPalette(settings.optString("accent_palette") ?: "") }
            if (settings.has("block_ads")) applySetting { store.setBlockAds(settings.getBoolean("block_ads")) }
            if (settings.has("sub_update_interval")) applySetting { store.setSubUpdateIntervalHours(settings.optInt("sub_update_interval", 12)) }
            if (settings.has("sub_refresh_actions_pending")) applySetting { store.setSubActionsPending(settings.getBoolean("sub_refresh_actions_pending")) }
            if (settings.has("local_proxy")) applySetting { store.setLocalProxy(settings.getBoolean("local_proxy")) }
            if (settings.has("use_hev_tun")) applySetting { store.setUseHev(settings.getBoolean("use_hev_tun")) }
            if (settings.has("root_mode")) applySetting { store.setRootMode(settings.getBoolean("root_mode")) }
            if (settings.has("root_lan_share")) applySetting { store.setRootLanShare(settings.getBoolean("root_lan_share")) }
            if (settings.has("selected_profile_id")) applySetting { store.setSelectedProfileId(settings.optString("selected_profile_id").takeIf { it.isNotEmpty() }) }
            if (settings.has("last_winner_link")) applySetting { store.setLastWinnerLink(settings.optString("last_winner_link").takeIf { it.isNotEmpty() }) }
            if (settings.has("auto_last_pick")) applySetting {
                // Audit (#46): accept a JSON-object value as well as
                // a string holding one, and REPLACE the whole map —
                // picks for ids absent from the bundle used to linger.
                val picksObj = when (val v = settings.opt("auto_last_pick")) {
                    is JSONObject -> v
                    is String -> JSONObject(v)
                    else -> JSONObject()
                }
                val map = mutableMapOf<String, String>()
                val keys = picksObj.keys()
                while (keys.hasNext()) {
                    val id = keys.next()
                    map[id] = picksObj.optString(id)
                }
                store.setAutoLastPickMap(map)
            }
            if (settings.has("mux")) applySetting { store.setMux(settings.getBoolean("mux")) }
            if (settings.has("sniffing")) applySetting { store.setSniffing(settings.getBoolean("sniffing")) }
            if (settings.has("fragment")) applySetting { store.setFragment(settings.getBoolean("fragment")) }
            if (settings.has("routing_mode")) applySetting { store.setRoutingMode(settings.getString("routing_mode") ?: "bypass_lan") }
            if (settings.has("perapp_mode")) applySetting { RoutingStore(context).setPerAppMode(settings.getString("perapp_mode") ?: "bypass") }
            if (settings.has("ipv6_enabled")) applySetting { store.setIpv6Enabled(settings.getBoolean("ipv6_enabled")) }
            if (settings.has("prefer_ipv6")) applySetting { store.setPreferIpv6(settings.getBoolean("prefer_ipv6")) }
            if (settings.has("aether_listen_port")) applySetting { store.setAetherListenPort(settings.getString("aether_listen_port")) }
            if (settings.has("aether_keys_settings")) applySetting { store.setAetherKeysSettings(settings.getString("aether_keys_settings")) }
            if (settings.has("asset_geoip_url")) applySetting { store.setAssetGeoipUrl(settings.getString("asset_geoip_url")) }
            if (settings.has("asset_geosite_url")) applySetting { store.setAssetGeositeUrl(settings.getString("asset_geosite_url")) }
            if (settings.has("asset_psiphon_url")) applySetting { store.setAssetPsiphonUrl(settings.getString("asset_psiphon_url")) }
        }.onFailure { settingsFailed = true }
        return settingsFailed
    }
}
