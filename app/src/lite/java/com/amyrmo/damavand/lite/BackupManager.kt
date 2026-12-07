package com.amyrmo.damavand.lite

import android.content.Context
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Backup & restore (3.1.0, PattNG): one JSON bundle holding the
 * profiles, chains, subscriptions, routing, per-app list and the
 * connection settings. Export writes it to a user-chosen file;
 * import replaces the app's data with it. Settings are applied
 * through the DataStore; a missing key keeps its current value.
 */
object BackupManager {

    private const val VERSION = 1

    /** Build the bundle JSON from the app's current data. */
    // 1.0.7 (D-1): suspend — the settings read used to runBlocking
    // with no try around it, so a DataStore error killed the whole
    // export. Callers already run on IO.
    suspend fun exportJson(context: Context): String {
        val filesDir = context.filesDir
        // 1.0.20: an unparseable live file used to be silently
        // replaced with an empty array/object, so the export
        // "succeeded" with a backup that WIPES all data on restore.
        // Fail the export instead — a missing file is still empty.
        fun read(name: String): JSONArray {
            val f = File(filesDir, name)
            if (!f.exists()) return JSONArray()
            return JSONArray(f.readText())
        }
        fun readObj(name: String): JSONObject {
            val f = File(filesDir, name)
            if (!f.exists()) return JSONObject()
            return JSONObject(f.readText())
        }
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
            // 3.2.0: every new setting, so a restore is complete.
            runCatching { settings.put("socks_port", store.socksPort.first()) }
            runCatching { settings.put("socks_user", store.socksUser.first()) }
            runCatching { settings.put("socks_pass", store.socksPass.first()) }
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
            // 3.2.7: the theme + the balancer groups were missing —
            // a restore used to lose both.
            runCatching { settings.put("theme_mode", store.themeMode.first()) }
            // 1.0.1.18 (#87): the home design was the only setting
            // missing from backups — a restore silently reset Portal
            // back to Damavand.
            runCatching { settings.put("home_design", store.homeDesign.first()) }
            runCatching { settings.put("balancer_groups", JSONArray(store.balancerGroups.first().toList())) }
            runCatching { settings.put("double_column", store.doubleColumn.first()) }
            // 3.2.8: the Auto group + tuning were missing too.
            runCatching { store.selectedGroup.first()?.let { settings.put("selected_group", it) } }
            runCatching { settings.put("auto_probe_url", store.autoProbeUrl.first()) }
            runCatching { settings.put("auto_check_seconds", store.autoCheckSeconds.first()) }
            runCatching { settings.put("auto_sweep_minutes", store.autoSweepMinutes.first()) }
            runCatching { settings.put("auto_switch_margin", store.autoSwitchMargin.first()) }
            runCatching { settings.put("auto_retry", store.autoRetry.first()) }
            // 3.2.9: dynamic color, local proxy, HEV tun.
            runCatching { settings.put("dynamic_color", store.dynamicColor.first()) }
            // 1.0.16 (audit DATA-3): the palette, the ads toggle and
            // the subscription interval were missing — a restore reset
            // the palette to red, re-enabled ads blocking and reset
            // the interval to 12 h.
            runCatching { settings.put("accent_palette", store.accentPalette.first()) }
            runCatching { settings.put("block_ads", store.blockAds.first()) }
            runCatching { settings.put("sub_update_interval", store.subUpdateIntervalHours.first()) }
            runCatching { settings.put("local_proxy", store.localProxy.first()) }
            runCatching { settings.put("use_hev_tun", store.useHev.first()) }
            runCatching { settings.put("root_mode", store.rootMode.first()) }
            runCatching { settings.put("root_lan_share", store.rootLanShare.first()) }
            // 1.0.1.2 (#87): the selected profile, Auto picks, the
            // connection toggles and the Aether/IPv6/asset settings
            // were missing — a restore silently changed what the app
            // connects with and which profile boot/tile picks.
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
        // 1.0.4 (C-2): the file reads run under the process-wide lock,
        // or a concurrent refresh / ping save hands export a half-old,
        // half-new snapshot.
        return synchronized(ProfileRepository.FILE_LOCK) {
            JSONObject()
                .put("version", VERSION)
                .put("profiles", read("profiles.json"))
                .put("chains", read("chains.json"))
                .put("subscriptions", read("subscriptions.json"))
                .put("routing", readObj("routing.json"))
                .put("perapp", readObj("perapp.json"))
                .put("usage", readObj("usage.json"))
                // 1.0.1.2 (#87): the deleted-links blocklist — without it
                // a restore resurrects profiles the user deleted on the
                // next subscription refresh.
                .put("deleted_links", read("deleted-links.json"))
                // 1.0.1.2 (#87): the Aether work dir (identity + configs)
                // as base64, so Aether identities survive a restore.
                .put("aether_files", aetherFiles(File(filesDir, "aether")))
                .put("settings", settings)
                .toString(2)
        }
    }

    /**
     * The Aether work dir as {relative path: base64}. Files over 1 MB
     * are skipped (downloaded Psiphon data is re-fetched on demand).
     */
    private fun aetherFiles(dir: File): JSONObject {
        val out = JSONObject()
        try {
            if (!dir.isDirectory) return out
            dir.walkTopDown().filter { it.isFile }.forEach { f ->
                try {
                    if (f.length() > 1_048_576L) return@forEach
                    val rel = f.relativeTo(dir).path.replace(File.separatorChar, '/')
                    out.put(rel, android.util.Base64.encodeToString(f.readBytes(), android.util.Base64.NO_WRAP))
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
        }
        return out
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
        )
        val strings = setOf(
            "test_url", "dns_servers", "socks_port", "socks_user", "socks_pass",
            "mtu", "iface_addr", "core_loglevel", "domain_strategy",
            "mux_concurrency", "mux_xudp_concurrency", "domestic_dns",
            "dns_hosts", "real_ping_concurrency", "ip_api_url", "language",
            "hev_loglevel", "hev_rw_timeout", "theme_mode", "home_design", "selected_group",
            "auto_probe_url", "auto_check_seconds", "auto_sweep_minutes",
            "auto_switch_margin", "aether_listen_port", "aether_keys_settings",
            "asset_geoip_url", "asset_geosite_url", "asset_psiphon_url",
            "routing_mode", "perapp_mode", "selected_profile_id",
            "last_winner_link", "auto_last_pick", "accent_palette",
        )
        // 1.0.16 (audit DATA-3): validateSettings had no int branch
        // at all — sub_update_interval needs one.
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
            // 1.0.4 (C-18): a JSON null used to pass validation and then
            // throw in getBoolean mid-apply — after the data files were
            // already swapped in. Null is not a value for a known key.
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
        val bg = settings.opt("balancer_groups")
        if (bg != null && bg !== JSONObject.NULL && bg !is JSONArray) {
            throw IllegalArgumentException("balancer_groups is not an array")
        }
        val picks = settings.opt("auto_last_pick")
        if (picks is String) JSONObject(picks) // throws when not an object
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
            val filesDir = context.filesDir
            // 1.0.4 (C-2): the whole stage+swap runs under the
            // process-wide lock. BackupManager never used FILE_LOCK, so
            // a subscription refresh or a ping save could land in the
            // middle of a restore and resurrect pre-restore data — and
            // the staged "<file>.tmp" names collided with
            // ProfileRepository's own temp files. (The lock is held
            // across the whole block, so a refresh merge that re-reads
            // under the same lock sees the restored files.)
            synchronized(ProfileRepository.FILE_LOCK) {
                // Stage every file to a temp first; a failure here leaves
                // the live data untouched.
                val staged = mutableListOf<Pair<File, File>>()
                fun stage(name: String, value: Any?) {
                    if (value == null) return
                    val tmp = File(filesDir, "$name.tmp")
                    tmp.writeText(value.toString())
                    staged += tmp to File(filesDir, name)
                }
                try {
                    stage("profiles.json", bundle.optJSONArray("profiles"))
                    stage("chains.json", bundle.optJSONArray("chains"))
                    stage("subscriptions.json", bundle.optJSONArray("subscriptions"))
                    stage("routing.json", bundle.optJSONObject("routing"))
                    stage("perapp.json", bundle.optJSONObject("perapp"))
                    stage("usage.json", bundle.optJSONObject("usage"))
                    stage("deleted-links.json", bundle.optJSONArray("deleted_links"))
                } catch (_: Exception) {
                    staged.forEach { (tmp, _) -> runCatching { tmp.delete() } }
                    return false
                }
                // All staged — swap them in. Each live file is backed up
                // first, so a failure mid-swap rolls back to the previous
                // generation instead of leaving mixed data (1.0.1.18, #88).
                val swapped = mutableListOf<Pair<File, File>>()
                // 1.0.20: files created fresh by the restore (no
                // .bak) must be deleted on rollback too, or the
                // restore leaves a mixed half-restored state.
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
                    swapped.forEach { (backup, _) -> runCatching { backup.delete() } }
                } catch (_: Exception) {
                    swapped.forEach { (backup, target) ->
                        runCatching {
                            target.delete()
                            backup.renameTo(target)
                        }
                    }
                    created.forEach { target -> runCatching { target.delete() } }
                    staged.forEach { (tmp, _) -> runCatching { tmp.delete() } }
                    return false
                }
            }
            // 1.0.1.2 (#87): the Aether work dir. Paths are confined
            // to the aether dir — a crafted bundle must not write
            // outside it.
            bundle.optJSONObject("aether_files")?.let { obj ->
                val dir = File(filesDir, "aether")
                // 1.0.20: files in aether/ that the bundle does not
                // contain are stale — deleted identities used to
                // resurrect after a restore. Delete them (after the
                // bundle was validated above).
                val bundleKeys = HashSet<String>()
                val bkeys = obj.keys()
                while (bkeys.hasNext()) bundleKeys += bkeys.next()
                if (dir.isDirectory) {
                    dir.walkTopDown().filter { it.isFile }.forEach { f ->
                        val rel = f.relativeTo(dir).path.replace(File.separatorChar, '/')
                        if (rel !in bundleKeys) runCatching { f.delete() }
                    }
                }
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val rel = keys.next()
                    val b64 = obj.optString(rel)
                    if (b64.isEmpty()) continue
                    try {
                        val target = File(dir, rel)
                        if (!target.canonicalPath.startsWith(dir.canonicalPath + File.separator)) continue
                        val bytes = android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
                        // 1.0.1.18 (#88): export skips files over 1 MB —
                        // import must cap the same way, or a crafted
                        // bundle can write unbounded data here.
                        if (bytes.size > 1_048_576) continue
                        target.parentFile?.mkdirs()
                        // Stage + rename, like the data files above.
                        val tmp = File(target.parent, target.name + ".tmp")
                        tmp.writeBytes(bytes)
                        if (!tmp.renameTo(target)) {
                            tmp.copyTo(target, overwrite = true)
                            tmp.delete()
                        }
                    } catch (_: Exception) {
                    }
                }
            }
            // 1.0.20: one failing setter used to skip every later
            // setting while the restore still reported success.
            // Apply per key, collect failures, report them.
            var settingsFailed = false
            if (settings != null) {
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
                    // 3.2.0.
                    if (settings.has("socks_port")) applySetting { store.setSocksPort(settings.getString("socks_port")) }
                    if (settings.has("socks_user")) applySetting { store.setSocksUser(settings.getString("socks_user")) }
                    if (settings.has("socks_pass")) applySetting { store.setSocksPass(settings.getString("socks_pass")) }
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
                    // 3.2.7.
                    if (settings.has("theme_mode")) applySetting { store.setThemeMode(settings.getString("theme_mode") ?: "system") }
                    // 1.0.1.18 (#87): only damavand/portal are valid.
                    if (settings.has("home_design")) applySetting {
                        settings.optString("home_design").takeIf {
                            it == HOME_DESIGN_DAMAVAND || it == HOME_DESIGN_PORTAL
                        }?.let { store.setHomeDesign(it) }
                    }
                    if (settings.has("balancer_groups")) applySetting {
                        val arr = settings.optJSONArray("balancer_groups")
                        val keys = (0 until (arr?.length() ?: 0))
                            .mapNotNull { arr?.optString(it) }.toSet()
                        store.setBalancerGroups(keys)
                    }
                    if (settings.has("double_column")) applySetting { store.setDoubleColumn(settings.getBoolean("double_column")) }
                    // 3.2.8 (Auto).
                    if (settings.has("selected_group")) applySetting { store.setSelectedGroup(settings.optString("selected_group").takeIf { it.isNotEmpty() }) }
                    if (settings.has("auto_probe_url")) applySetting { store.setAutoProbeUrl(settings.getString("auto_probe_url")) }
                    if (settings.has("auto_check_seconds")) applySetting { store.setAutoCheckSeconds(settings.getString("auto_check_seconds")) }
                    if (settings.has("auto_sweep_minutes")) applySetting { store.setAutoSweepMinutes(settings.getString("auto_sweep_minutes")) }
                    if (settings.has("auto_switch_margin")) applySetting { store.setAutoSwitchMargin(settings.getString("auto_switch_margin")) }
                    if (settings.has("auto_retry")) applySetting { store.setAutoRetry(settings.getBoolean("auto_retry")) }
                    // 3.2.9.
                    if (settings.has("dynamic_color")) applySetting { store.setDynamicColor(settings.getBoolean("dynamic_color")) }
                    // 1.0.16 (audit DATA-3): the palette, the ads
                    // toggle and the subscription interval.
                    if (settings.has("accent_palette")) applySetting { store.setAccentPalette(settings.optString("accent_palette") ?: "") }
                    if (settings.has("block_ads")) applySetting { store.setBlockAds(settings.getBoolean("block_ads")) }
                    if (settings.has("sub_update_interval")) applySetting { store.setSubUpdateIntervalHours(settings.optInt("sub_update_interval", 12)) }
                    if (settings.has("local_proxy")) applySetting { store.setLocalProxy(settings.getBoolean("local_proxy")) }
                    if (settings.has("use_hev_tun")) applySetting { store.setUseHev(settings.getBoolean("use_hev_tun")) }
                    if (settings.has("root_mode")) applySetting { store.setRootMode(settings.getBoolean("root_mode")) }
                    if (settings.has("root_lan_share")) applySetting { store.setRootLanShare(settings.getBoolean("root_lan_share")) }
                    // 1.0.1.2 (#87).
                    if (settings.has("selected_profile_id")) applySetting { store.setSelectedProfileId(settings.optString("selected_profile_id").takeIf { it.isNotEmpty() }) }
                    if (settings.has("last_winner_link")) applySetting { store.setLastWinnerLink(settings.optString("last_winner_link").takeIf { it.isNotEmpty() }) }
                    if (settings.has("auto_last_pick")) applySetting {
                        val picks = JSONObject(settings.optString("auto_last_pick") ?: "{}")
                        val keys = picks.keys()
                        while (keys.hasNext()) {
                            val id = keys.next()
                            store.setAutoLastPick(id, picks.optString(id))
                        }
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
                }
            }
            !settingsFailed
        } catch (_: Exception) {
            false
        }
    }
}
