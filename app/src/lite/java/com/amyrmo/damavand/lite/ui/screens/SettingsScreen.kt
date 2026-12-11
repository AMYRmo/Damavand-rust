package com.amyrmo.damavand.lite.ui.screens

import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.amyrmo.damavand.lite.AppNotificationManager
import com.amyrmo.damavand.lite.AutoSelect
import com.amyrmo.damavand.lite.BuildConfig
import com.amyrmo.damavand.lite.COUNTRY_DNS_PRESETS
import com.amyrmo.damavand.lite.DOH_PRESETS
import com.amyrmo.damavand.lite.GeoDownloader
import com.amyrmo.damavand.lite.HotspotShare
import com.amyrmo.damavand.lite.HOME_DESIGN_DAMAVAND
import com.amyrmo.damavand.lite.HOME_DESIGN_PEAK
import com.amyrmo.damavand.lite.HOME_DESIGN_PORTAL
import com.amyrmo.damavand.lite.LiteTileService
import com.amyrmo.damavand.lite.R
import com.amyrmo.damavand.lite.DMcoreConfig
import com.amyrmo.damavand.lite.isValidDnsServer
import com.amyrmo.damavand.lite.ui.ConnState
import com.amyrmo.damavand.lite.ui.LiteViewModel
import com.amyrmo.damavand.lite.ui.components.ChevronDownIcon
import com.amyrmo.damavand.lite.ui.theme.AccentPalettes
import com.amyrmo.damavand.lite.ui.theme.LiteColors
import com.amyrmo.damavand.lite.ui.theme.LiteFormat
import com.amyrmo.damavand.lite.ui.theme.Vazirmatn
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Settings tab (spec §7; 3.1.0 PattNG): connection settings, the
 * subscription manager, routing + per-app proxy, battery, the core,
 * backup & restore, logs, and about. No save button, no reset row.
 */
@Composable
fun SettingsScreen(
    vm: LiteViewModel,
    scrollState: ScrollState,
    onNavigate: (SubScreen) -> Unit,
    onExportBackup: () -> Unit,
    onExportBackupZip: () -> Unit,
    onImportBackup: () -> Unit,
    onImportGeo: (String) -> Unit
) {
    val context = LocalContext.current
    val killSwitch by vm.killSwitch.collectAsState(initial = false)
    val autoConnect by vm.autoConnect.collectAsState(initial = false)
    val batterySaver by vm.batterySaver.collectAsState(initial = true)
    val subAutoUpdate by vm.subAutoUpdate.collectAsState(initial = true)
    val subUpdateIntervalHours by vm.subUpdateIntervalHours.collectAsState(initial = 12)
    val geoState by vm.geoState.collectAsState()
    // Wave B (item 3): the selected geo-file source — FDeghy by default.
    val geoSource by vm.geoSource.collectAsState(initial = "fdeghy")
    // 1.0.6 (PattNG P76, 0a55a90f): which asset is downloading from
    // its URL right now, for the row spinner.
    val downloadingAsset by vm.downloadingAsset.collectAsState()
    // 3.2.11 (PattNG UserAssetUrlActivity): the URL each asset downloads from.
    val assetGeoipUrl by vm.assetGeoipUrl.collectAsState(initial = "")
    val assetGeositeUrl by vm.assetGeositeUrl.collectAsState(initial = "")
    val assetPsiphonUrl by vm.assetPsiphonUrl.collectAsState(initial = "")
    val updateCheck by vm.updateCheck.collectAsState()
    // 3.1.0 (PattNG): connection settings.
    val testUrl by vm.testUrl.collectAsState(initial = "https://www.google.com/generate_204")
    val mux by vm.mux.collectAsState(initial = false)
    val sniffing by vm.sniffing.collectAsState(initial = true)
    val fragment by vm.fragment.collectAsState(initial = false)
    val dnsServers by vm.dnsServers.collectAsState(initial = "8.8.8.8,1.1.1.1")
    val subscriptions by vm.subscriptions.collectAsState()
    // 3.2.0 (PattNG parity).
    val socksPort by vm.socksPort.collectAsState(initial = "1080")
    val socksUser by vm.socksUser.collectAsState(initial = "")
    val socksPass by vm.socksPass.collectAsState(initial = "")
    // Wave B (1.0.31): WebDAV backup target.
    val webdavUrl by vm.webdavUrl.collectAsState(initial = "")
    val webdavUser by vm.webdavUser.collectAsState(initial = "")
    val webdavPass by vm.webdavPass.collectAsState(initial = "")
    val socksUdp by vm.socksUdp.collectAsState(initial = true)
    val socksShareLan by vm.socksShareLan.collectAsState(initial = false)
    // 1.0.23 (hotspot sharing): refresh the LAN address + devices
    // whenever the share toggle changes (and once on first open).
    val hotspotInfo by vm.hotspotInfo.collectAsState(initial = null)
    LaunchedEffect(socksShareLan) { vm.refreshHotspot() }
    val socksDynamicPort by vm.socksDynamicPort.collectAsState(initial = false)
    val mtu by vm.mtu.collectAsState(initial = "1500")
    val ifaceAddr by vm.ifaceAddr.collectAsState(initial = "10.8.0.2")
    val httpProxy by vm.httpProxy.collectAsState(initial = false)
    val fakeDns by vm.fakeDns.collectAsState(initial = false)
    val localDns by vm.localDns.collectAsState(initial = true)
    val routeOnly by vm.routeOnly.collectAsState(initial = false)
    val coreLogLevel by vm.coreLogLevel.collectAsState(initial = "warning")
    val muxConcurrency by vm.muxConcurrency.collectAsState(initial = "8")
    val muxXudpConcurrency by vm.muxXudpConcurrency.collectAsState(initial = "8")
    val muxXudpQuic by vm.muxXudpQuic.collectAsState(initial = false)
    val domesticDns by vm.domesticDns.collectAsState(initial = "")
    val dnsHosts by vm.dnsHosts.collectAsState(initial = "")
    val realPingConcurrency by vm.realPingConcurrency.collectAsState(initial = "5")
    val ipApiUrl by vm.ipApiUrl.collectAsState(initial = "https://ipinfo.io/json")
    val proxyOnly by vm.proxyOnly.collectAsState(initial = false)
    // 1.0.1.2 (#102): warn when proxy-only is on with a per-app list —
    // the selection is silently ignored in that mode.
    val perAppPackages by vm.perAppPackages.collectAsState()
    val showSpeedNotif by vm.showSpeedNotif.collectAsState(initial = true)
    val confirmDelete by vm.confirmDelete.collectAsState(initial = true)
    val language by vm.language.collectAsState(initial = "auto")
    val themeMode by vm.themeMode.collectAsState(initial = "system")
    // 1.0.1.9 (Portal): the home-interface choice — Damavand or Portal —
    // moved here from the connect-page switcher.
    val homeDesign by vm.homeDesign.collectAsState(initial = HOME_DESIGN_PEAK)
    val doubleColumn by vm.doubleColumn.collectAsState(initial = false)
    // 3.2.8 (Auto): tuning for the autoselect core.
    val autoProbeUrl by vm.autoProbeUrl.collectAsState(initial = AutoSelect.DEFAULT_PROBE_URL)
    // The tuning flows are Flow<String> — the initials must be
    // strings too (Int initials broke overload resolution and the
    // CycleRow "current" then mismatched String).
    val autoCheckSeconds by vm.autoCheckSeconds.collectAsState(initial = "30")
    val autoSweepMinutes by vm.autoSweepMinutes.collectAsState(initial = "10")
    val autoSwitchMargin by vm.autoSwitchMargin.collectAsState(initial = "30")
    val autoRetry by vm.autoRetry.collectAsState(initial = true)
    // 1.0.23 (speed-drop switch).
    val autoSpeedDrop by vm.autoSpeedDrop.collectAsState(initial = true)
    val autoSpeedDropKbps by vm.autoSpeedDropKbps.collectAsState(initial = "100")
    val autoSpeedDropSeconds by vm.autoSpeedDropSeconds.collectAsState(initial = "10")
    val speedDropLastSwitch by vm.speedDropLastSwitch.collectAsState(initial = null)
    val autoStartBoot by vm.autoStartBoot.collectAsState(initial = false)
    val subAutoTest by vm.subAutoTest.collectAsState(initial = true)
    val subAutoSort by vm.subAutoSort.collectAsState(initial = false)
    val subAutoRemoveInvalid by vm.subAutoRemoveInvalid.collectAsState(initial = false)
    val hevLogLevel by vm.hevLogLevel.collectAsState(initial = "warning")
    val hevRwTimeout by vm.hevRwTimeout.collectAsState(initial = "0")
    // 3.2.9 (PattNG, the rest): dynamic color, local proxy, HEV tun.
    val dynamicColor by vm.dynamicColor.collectAsState(initial = false)
    // 1.0.10: the chosen accent palette id ("" = Damavand Red).
    val accentPalette by vm.accentPalette.collectAsState(initial = "")
    val localProxy by vm.localProxy.collectAsState(initial = true)
    val useHev by vm.useHev.collectAsState(initial = true)
    // 3.2.10 (PattNG root mode).
    val rootMode by vm.rootMode.collectAsState(initial = false)
    val rootLanShare by vm.rootLanShare.collectAsState(initial = false)
    // 3.2.11 (PattNG full parity): IPv6 + prefer-IPv6 + Aether listen port.
    val ipv6Enabled by vm.ipv6Enabled.collectAsState(initial = true)
    val preferIpv6 by vm.preferIpv6.collectAsState(initial = false)
    val aetherListenPort by vm.aetherListenPort.collectAsState(initial = "10829")
    // Wave B (item 13): DNS guard + per-country DNS.
    val dnsGuard by vm.dnsGuard.collectAsState(initial = false)
    val countryDns by vm.countryDns.collectAsState(initial = emptyMap())
    // The per-country row's summary names (read here, at the top
    // level — stringResource cannot be called inside the
    // joinToString lambda below, which is not a composable scope).
    val countryNameIr = stringResource(R.string.country_ir)
    val countryNameCn = stringResource(R.string.country_cn)
    val countryNameRu = stringResource(R.string.country_ru)
    val countryDnsDesc = if (countryDns.isEmpty()) "—" else countryDns.entries.joinToString("، ") { (code, server) ->
        val name = when (code) {
            "ir" -> countryNameIr
            "cn" -> countryNameCn
            "ru" -> countryNameRu
            else -> code
        }
        "$name: $server"
    }
    // Wave B (item 8): MTU finder state + the live connection state.
    val connection by vm.connection.collectAsState()
    val mtuFinderState by vm.mtuFinderState.collectAsState()
    var editField by rememberSaveable { mutableStateOf<String?>(null) } // see the dialog below
    // Wave B (items 8, 13): which Wave B dialog is open, if any.
    var showCountryDns by rememberSaveable { mutableStateOf(false) }
    var showMtuFinder by rememberSaveable { mutableStateOf(false) }
    // Wave B (1.0.31): the WebDAV folder listing, once fetched.
    var webdavFiles by remember { mutableStateOf<List<String>?>(null) }
    // 3.2.11 (PattNG UserAssetUrlActivity): which asset's URL dialog is open, if any.
    var assetUrlKind by rememberSaveable { mutableStateOf<String?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(horizontal = 20.dp)
    ) {
        Spacer(Modifier.height(24.dp))
        Text(
            text = stringResource(R.string.tab_settings),
            fontSize = 16.sp,
            fontWeight = FontWeight.Bold,
            color = LiteColors.text,
            fontFamily = Vazirmatn
        )
        Spacer(Modifier.height(16.dp))

        // ---- 1. «اتصال» ----
        SettingsGroup(labelRes = R.string.settings_group_connection) {
            SwitchRow(
                titleRes = R.string.kill_switch,
                descRes = R.string.kill_switch_desc,
                checked = killSwitch,
                onCheckedChange = { vm.setKillSwitch(it) }
            )
            GroupDivider()
            SwitchRow(
                titleRes = R.string.auto_connect,
                descRes = R.string.auto_connect_desc,
                checked = autoConnect,
                onCheckedChange = { vm.setAutoConnect(it) }
            )
            // 3.1.0 (PattNG): connection settings.
            GroupDivider()
            TextEditRow(
                titleRes = R.string.test_url_title,
                desc = testUrl,
                onClick = { editField = "test_url" }
            )
            GroupDivider()
            SwitchRow(
                titleRes = R.string.sniffing_title,
                descRes = R.string.sniffing_desc,
                checked = sniffing,
                onCheckedChange = { vm.setSniffing(it) }
            )
            GroupDivider()
            SwitchRow(
                titleRes = R.string.fragment_title,
                descRes = R.string.fragment_desc,
                checked = fragment,
                onCheckedChange = { vm.setFragment(it) }
            )
        }
        Spacer(Modifier.height(24.dp))

        // ---- 1a. «خودکار» (3.2.8, Damavand Auto): the autoselect
        // core probes the group's servers and switches by itself.
        SettingsGroup(labelRes = R.string.settings_group_auto) {
            TextEditRow(
                titleRes = R.string.auto_probe_url_title,
                desc = autoProbeUrl,
                onClick = { editField = "auto_probe_url" }
            )
            GroupDivider()
            CycleRow(
                titleRes = R.string.auto_check_title,
                descRes = R.string.auto_check_desc,
                options = listOf("10", "20", "30", "60"),
                current = autoCheckSeconds,
                onSelect = { vm.setAutoCheckSeconds(it) }
            )
            GroupDivider()
            CycleRow(
                titleRes = R.string.auto_sweep_title,
                descRes = R.string.auto_sweep_desc,
                options = listOf("5", "10", "15", "30"),
                current = autoSweepMinutes,
                onSelect = { vm.setAutoSweepMinutes(it) }
            )
            GroupDivider()
            CycleRow(
                titleRes = R.string.auto_margin_title,
                descRes = R.string.auto_margin_desc,
                options = listOf("10", "20", "30", "50"),
                current = autoSwitchMargin,
                onSelect = { vm.setAutoSwitchMargin(it) }
            )
            GroupDivider()
            SwitchRow(
                titleRes = R.string.auto_retry_title,
                descRes = R.string.auto_retry_desc,
                checked = autoRetry,
                onCheckedChange = { vm.setAutoRetry(it) }
            )
            // 1.0.23 (speed-drop switch): when the live speed stays
            // low, Auto silently pins the best healthy server.
            GroupDivider()
            SwitchRow(
                titleRes = R.string.auto_speed_drop_title,
                descRes = R.string.auto_speed_drop_desc,
                checked = autoSpeedDrop,
                onCheckedChange = { vm.setAutoSpeedDrop(it) }
            )
            GroupDivider()
            CycleRow(
                titleRes = R.string.auto_speed_drop_kbps_title,
                descRes = R.string.auto_speed_drop_kbps_desc,
                options = listOf("50", "100", "250", "500"),
                current = autoSpeedDropKbps,
                onSelect = { vm.setAutoSpeedDropKbps(it) }
            )
            GroupDivider()
            CycleRow(
                titleRes = R.string.auto_speed_drop_seconds_title,
                descRes = R.string.auto_speed_drop_seconds_desc,
                options = listOf("5", "10", "20", "30"),
                current = autoSpeedDropSeconds,
                onSelect = { vm.setAutoSpeedDropSeconds(it) }
            )
            if (speedDropLastSwitch != null) {
                GroupDivider()
                InfoRow(
                    titleRes = R.string.auto_speed_drop_last_title,
                    desc = "از " + speedDropLastSwitch!!.from + " به " + speedDropLastSwitch!!.to,
                    trailing = LiteFormat.toPersian(
                        SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(speedDropLastSwitch!!.atMs)),
                    ),
                )
            }
        }
        Spacer(Modifier.height(24.dp))

        // ---- 1b. «VPN» (3.2.0, PattNG) ----
        SettingsGroup(labelRes = R.string.settings_group_vpn) {
            SwitchRow(
                titleRes = R.string.proxy_only_title,
                descRes = R.string.proxy_only_desc,
                checked = proxyOnly,
                onCheckedChange = { vm.setProxyOnly(it) }
            )
            // 1.0.1.2 (#102): proxy-only builds no tun, so the per-app
            // selection never applies — say so instead of failing silently.
            if (proxyOnly && perAppPackages.isNotEmpty()) {
                GroupDivider()
                Text(
                    text = stringResource(R.string.proxy_only_perapp_note),
                    fontSize = 12.sp,
                    color = LiteColors.error,
                    fontFamily = Vazirmatn,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                )
            }
            GroupDivider()
            SwitchRow(
                titleRes = R.string.route_only_title,
                descRes = R.string.route_only_desc,
                checked = routeOnly,
                onCheckedChange = { vm.setRouteOnly(it) }
            )
            GroupDivider()
            SwitchRow(
                titleRes = R.string.http_proxy_title,
                descRes = R.string.http_proxy_desc,
                checked = httpProxy,
                onCheckedChange = { vm.setHttpProxy(it) }
            )
            GroupDivider()
            // 3.2.9 (PattNG useHevTun): on = Lite's HEV bridge (the
            // proven path); off = DMcore's own tun inbound reading the
            // VPN fd straight from the core.
            SwitchRow(
                titleRes = R.string.use_hev_title,
                descRes = R.string.use_hev_desc,
                checked = useHev,
                onCheckedChange = { vm.setUseHev(it) }
            )
            GroupDivider()
            // 3.2.10 (PattNG root mode): system-wide routing via
            // iptables + a root-run hev, no VpnService. Turning it on
            // probes for su; without root the row stays off.
            SwitchRow(
                titleRes = R.string.root_mode_title,
                descRes = R.string.root_mode_desc,
                checked = rootMode,
                onCheckedChange = { v ->
                    vm.setRootMode(v) {
                        AppNotificationManager.show(context.getString(R.string.toast_root_required))
                    }
                }
            )
            if (rootMode) {
                GroupDivider()
                SwitchRow(
                    titleRes = R.string.root_lan_share_title,
                    descRes = R.string.root_lan_share_desc,
                    checked = rootLanShare,
                    onCheckedChange = { vm.setRootLanShare(it) }
                )
            }
            GroupDivider()
            // 3.2.11 (PattNG PREF_IPV6_ENABLED, default true): the tun
            // takes an IPv6 address + route and WireGuard keeps its
            // IPv6 addresses; prefer-IPv6 picks the IPv6 address when
            // a hostname resolves to both families.
            SwitchRow(
                titleRes = R.string.ipv6_enabled_title,
                descRes = R.string.ipv6_enabled_desc,
                checked = ipv6Enabled,
                onCheckedChange = { vm.setIpv6Enabled(it) }
            )
            if (ipv6Enabled) {
                GroupDivider()
                SwitchRow(
                    titleRes = R.string.prefer_ipv6_title,
                    descRes = R.string.prefer_ipv6_desc,
                    checked = preferIpv6,
                    onCheckedChange = { vm.setPreferIpv6(it) }
                )
            }
            GroupDivider()
            TextEditRow(
                titleRes = R.string.mtu_title,
                desc = mtu,
                onClick = { editField = "mtu" }
            )
            // Wave B (item 8): the MTU finder — binary-searches the
            // largest MTU that still carries traffic, beside the
            // manual MTU row. The row shows the live finder state.
            GroupDivider()
            TextEditRow(
                titleRes = R.string.mtu_finder_title,
                desc = when (val s = mtuFinderState) {
                    is LiteViewModel.MtuFinderState.Running -> context.getString(
                        R.string.mtu_finder_running, s.candidate,
                        if (s.best > 0) s.best.toString() else "—"
                    )
                    is LiteViewModel.MtuFinderState.Done -> context.getString(
                        R.string.mtu_finder_done, s.best
                    )
                    is LiteViewModel.MtuFinderState.Failed -> context.getString(s.reasonRes)
                    LiteViewModel.MtuFinderState.NoTunnel -> context.getString(
                        R.string.mtu_finder_no_tunnel
                    )
                    LiteViewModel.MtuFinderState.Idle -> context.getString(R.string.mtu_finder_desc)
                },
                onClick = { showMtuFinder = true }
            )
            GroupDivider()
            TextEditRow(
                titleRes = R.string.iface_addr_title,
                desc = ifaceAddr,
                onClick = { editField = "iface_addr" }
            )
            GroupDivider()
            // 3.2.11 (PattNG title_pref_aether_listen_port): the port
            // the app dials for the Aether core's SOCKS listener.
            TextEditRow(
                titleRes = R.string.aether_listen_port_title,
                desc = aetherListenPort,
                onClick = { editField = "aether_listen_port" }
            )
            GroupDivider()
            SwitchRow(
                titleRes = R.string.auto_start_boot_title,
                descRes = R.string.auto_start_boot_desc,
                checked = autoStartBoot,
                onCheckedChange = { vm.setAutoStartBoot(it) }
            )
        }
        Spacer(Modifier.height(24.dp))

        // ---- 1b2. «DNS» (1.0.5): all DNS settings in one place —
        // resolver, local DNS, FakeDNS, domestic DNS and hosts.
        // Wave B (item 13): + DoH preset chips, the DNS guard, the
        // per-country local DNS row and the DNS tools sub-screen.
        SettingsGroup(labelRes = R.string.settings_group_dns) {
            TextEditRow(
                titleRes = R.string.dns_title,
                desc = dnsServers,
                onClick = { editField = "dns" }
            )
            GroupDivider()
            DohPresetChips(current = dnsServers, onSelect = { vm.setDnsServers(it) })
            GroupDivider()
            SwitchRow(
                titleRes = R.string.local_dns_title,
                descRes = R.string.local_dns_desc,
                checked = localDns,
                onCheckedChange = { vm.setLocalDns(it) }
            )
            // Audit-1029 (C5, app side): the new core DOES support
            // config-driven FakeDNS (dns.fakeIp) — the toggle is no
            // longer hidden. Off by default, as before.
            GroupDivider()
            SwitchRow(
                titleRes = R.string.fake_dns_title,
                descRes = R.string.fake_dns_desc,
                checked = fakeDns,
                onCheckedChange = { vm.setFakeDns(it) }
            )
            GroupDivider()
            SwitchRow(
                titleRes = R.string.dns_guard_title,
                descRes = R.string.dns_guard_desc,
                checked = dnsGuard,
                onCheckedChange = { vm.setDnsGuard(it) }
            )
            GroupDivider()
            TextEditRow(
                titleRes = R.string.domestic_dns_title,
                desc = domesticDns.ifEmpty { "—" },
                onClick = { editField = "domestic_dns" }
            )
            GroupDivider()
            TextEditRow(
                titleRes = R.string.country_dns_title,
                desc = countryDnsDesc,
                onClick = { showCountryDns = true }
            )
            GroupDivider()
            TextEditRow(
                titleRes = R.string.dns_hosts_title,
                desc = dnsHosts.ifEmpty { "—" },
                onClick = { editField = "dns_hosts" }
            )
            GroupDivider()
            NavRow(
                titleRes = R.string.dns_tools_title,
                descRes = R.string.dns_tools_desc,
                onClick = { onNavigate(SubScreen.DNS_TOOLS) }
            )
        }
        Spacer(Modifier.height(24.dp))

        // ---- 1c. «SOCKS» (3.2.0, PattNG) ----
        SettingsGroup(labelRes = R.string.settings_group_socks) {
            TextEditRow(
                titleRes = R.string.socks_port_title,
                desc = socksPort,
                onClick = { editField = "socks_port" }
            )
            GroupDivider()
            TextEditRow(
                titleRes = R.string.socks_user_title,
                desc = socksUser.ifEmpty { "—" },
                onClick = { editField = "socks_user" }
            )
            GroupDivider()
            TextEditRow(
                titleRes = R.string.socks_pass_title,
                desc = if (socksPass.isEmpty()) "—" else "••••••••",
                onClick = { editField = "socks_pass" }
            )
            GroupDivider()
            SwitchRow(
                titleRes = R.string.socks_udp_title,
                descRes = R.string.socks_udp_desc,
                checked = socksUdp,
                onCheckedChange = { vm.setSocksUdp(it) }
            )
            GroupDivider()
            SwitchRow(
                titleRes = R.string.socks_share_lan_title,
                descRes = R.string.socks_share_lan_desc,
                checked = socksShareLan,
                onCheckedChange = { vm.setSocksShareLan(it) }
            )
            GroupDivider()
            SwitchRow(
                titleRes = R.string.socks_dynamic_port_title,
                descRes = R.string.socks_dynamic_port_desc,
                checked = socksDynamicPort,
                onCheckedChange = { vm.setSocksDynamicPort(it) }
            )
            // 1.0.5: moved here from VPN — the local proxy IS the
            // SOCKS/HTTP inbound other apps use.
            GroupDivider()
            SwitchRow(
                titleRes = R.string.local_proxy_title,
                descRes = R.string.local_proxy_desc,
                checked = localProxy,
                onCheckedChange = { vm.setLocalProxy(it) }
            )
        }
        Spacer(Modifier.height(24.dp))

        // ---- 1c2. «هات‌اسپات» (1.0.23): VPN sharing over the hotspot —
        // the laptop uses the phone as a LAN proxy (no root).
        SettingsGroup(labelRes = R.string.settings_group_hotspot) {
            HotspotShareCard(info = hotspotInfo, onRefresh = { vm.refreshHotspot() })
        }
        Spacer(Modifier.height(24.dp))

        // ---- 2. «اشتراک‌ها» (3.1.0, PattNG) ----
        SettingsGroup(labelRes = R.string.settings_group_subscriptions) {
            NavRow(
                titleRes = R.string.settings_subscriptions,
                descRes = R.string.settings_subscriptions_desc,
                trailing = LiteFormat.toPersian(subscriptions.size.toString()),
                onClick = { onNavigate(SubScreen.SUBSCRIPTIONS) }
            )
            GroupDivider()
            SwitchRow(
                titleRes = R.string.sub_auto_test_title,
                descRes = R.string.sub_auto_test_desc,
                checked = subAutoTest,
                onCheckedChange = { vm.setSubAutoTest(it) }
            )
            GroupDivider()
            SwitchRow(
                titleRes = R.string.sub_auto_sort_title,
                descRes = R.string.sub_auto_sort_desc,
                checked = subAutoSort,
                onCheckedChange = { vm.setSubAutoSort(it) }
            )
            GroupDivider()
            SwitchRow(
                titleRes = R.string.sub_auto_remove_invalid_title,
                descRes = R.string.sub_auto_remove_invalid_desc,
                checked = subAutoRemoveInvalid,
                onCheckedChange = { vm.setSubAutoRemoveInvalid(it) }
            )
            // 1.0.5: moved here from the Battery group — it belongs
            // with the other subscription settings.
            GroupDivider()
            SwitchRow(
                titleRes = R.string.sub_auto_update,
                descRes = R.string.sub_auto_update_desc,
                checked = subAutoUpdate,
                onCheckedChange = { vm.setSubAutoUpdate(it) }
            )
            // 1.0.11 (§9, ZedSecure SettingsScreen): the global update
            // interval — tap cycles the presets; a provider's own
            // interval, when shorter, wins (see the note below).
            GroupDivider()
            IntervalRow(
                currentHours = subUpdateIntervalHours,
                enabled = subAutoUpdate,
                onSelect = { vm.setSubUpdateIntervalHours(it) }
            )
            if (subAutoUpdate) {
                GroupDivider()
                Text(
                    text = stringResource(R.string.settings_sub_interval_provider_body),
                    fontSize = 12.sp,
                    color = LiteColors.textSecondary,
                    fontFamily = Vazirmatn,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                )
            }
        }
        Spacer(Modifier.height(24.dp))

        // ---- 3. «مسیریابی و برنامه‌ها» (3.1.0, PattNG) ----
        SettingsGroup(labelRes = R.string.settings_group_routing_apps) {
            NavRow(
                titleRes = R.string.settings_routing,
                descRes = R.string.settings_routing_desc,
                onClick = { onNavigate(SubScreen.ROUTING) }
            )
            GroupDivider()
            NavRow(
                titleRes = R.string.settings_perapp,
                descRes = R.string.settings_perapp_desc,
                onClick = { onNavigate(SubScreen.PER_APP) }
            )
        }
        Spacer(Modifier.height(24.dp))

        // ---- 3a. «فایل‌های مکان» (1.0.5): geo files + asset URLs
        // moved here from Core — they are downloads, not core tuning.
        SettingsGroup(labelRes = R.string.settings_group_assets) {
            GeoRow(
                state = geoState,
                onDownload = { vm.downloadGeo() },
                onCancel = { vm.cancelGeoDownload() },
                onImportGeo = onImportGeo
            )
            // Wave B (item 3): which source the pair downloads from —
            // FDeghy (Iran-v2ray-rules fork) is the default; the
            // per-asset rows below still take a custom URL each.
            GroupDivider()
            val fdeghyLabel = stringResource(R.string.geo_source_fdeghy)
            val loyalsoldierLabel = stringResource(R.string.geo_source_loyalsoldier)
            val v2flyLabel = stringResource(R.string.geo_source_v2fly)
            CycleRow(
                titleRes = R.string.geo_source_title,
                descRes = R.string.geo_source_desc,
                options = listOf(fdeghyLabel, loyalsoldierLabel, v2flyLabel),
                current = when (geoSource) {
                    "loyalsoldier" -> loyalsoldierLabel
                    "v2fly" -> v2flyLabel
                    else -> fdeghyLabel
                },
                onSelect = { label ->
                    vm.setGeoSource(
                        when (label) {
                            loyalsoldierLabel -> "loyalsoldier"
                            v2flyLabel -> "v2fly"
                            else -> "fdeghy"
                        }
                    )
                }
            )
            // 3.2.11 (PattNG UserAssetUrlActivity): the URL each asset
            // file downloads from — tap a row to change it or download it now.
            GroupDivider()
            AssetUrlRow(
                title = "geoip.dat",
                url = assetGeoipUrl.ifBlank { vm.defaultAssetUrl("geoip", geoSource) },
                downloading = downloadingAsset == "geoip",
                onClick = { assetUrlKind = "geoip" }
            )
            GroupDivider()
            AssetUrlRow(
                title = "geosite.dat",
                url = assetGeositeUrl.ifBlank { vm.defaultAssetUrl("geosite", geoSource) },
                downloading = downloadingAsset == "geosite",
                onClick = { assetUrlKind = "geosite" }
            )
            GroupDivider()
            AssetUrlRow(
                title = "psiphon_servers.dat",
                url = assetPsiphonUrl.ifBlank { vm.defaultAssetUrl("psiphon") },
                downloading = downloadingAsset == "psiphon",
                onClick = { assetUrlKind = "psiphon" }
            )
        }
        Spacer(Modifier.height(24.dp))

        // ---- 2. «باتری و حجم» ----
        SettingsGroup(labelRes = R.string.settings_group_battery) {
            SwitchRow(
                titleRes = R.string.battery_saver,
                descRes = R.string.battery_saver_desc,
                checked = batterySaver,
                onCheckedChange = { vm.setBatterySaver(it) }
            )
            if (!batterySaver) {
                GroupDivider()
                Text(
                    text = stringResource(R.string.battery_saver_off_note),
                    fontSize = 12.sp,
                    color = LiteColors.textMuted,
                    fontFamily = Vazirmatn,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                )
            }
        }
        Spacer(Modifier.height(24.dp))

        // ---- 3. «هسته اتصال» ----
        SettingsGroup(labelRes = R.string.settings_group_core) {
            // 3.2.0 (PattNG): core / mux details.
            CycleRow(
                titleRes = R.string.core_loglevel_title,
                descRes = R.string.core_loglevel_desc,
                options = listOf("debug", "info", "warning", "error", "none"),
                current = coreLogLevel,
                onSelect = { vm.setCoreLogLevel(it) }
            )
            GroupDivider()
            // 1.0.5: the mux master switch moved here from Connection —
            // it belongs with the mux tuning rows.
            SwitchRow(
                titleRes = R.string.mux_title,
                descRes = R.string.mux_desc,
                checked = mux,
                onCheckedChange = { vm.setMux(it) }
            )
            GroupDivider()
            TextEditRow(
                titleRes = R.string.mux_concurrency_title,
                desc = muxConcurrency,
                onClick = { editField = "mux_concurrency" }
            )
            GroupDivider()
            TextEditRow(
                titleRes = R.string.mux_xudp_concurrency_title,
                desc = muxXudpConcurrency,
                onClick = { editField = "mux_xudp_concurrency" }
            )
            GroupDivider()
            SwitchRow(
                titleRes = R.string.mux_xudp_quic_title,
                descRes = R.string.mux_xudp_quic_desc,
                checked = muxXudpQuic,
                onCheckedChange = { vm.setMuxXudpQuic(it) }
            )
            GroupDivider()
            CycleRow(
                titleRes = R.string.hev_loglevel_title,
                descRes = R.string.hev_loglevel_desc,
                options = listOf("debug", "info", "warning", "error", "none"),
                current = hevLogLevel,
                onSelect = { vm.setHevLogLevel(it) }
            )
            GroupDivider()
            TextEditRow(
                titleRes = R.string.hev_rw_timeout_title,
                desc = hevRwTimeout,
                onClick = { editField = "hev_rw_timeout" }
            )
        }
        Spacer(Modifier.height(24.dp))

        // ---- 6. «پشتیبان‌گیری» (3.1.0, PattNG) ----
        SettingsGroup(labelRes = R.string.settings_group_backup) {
            NavRow(
                titleRes = R.string.settings_backup_export,
                descRes = R.string.settings_backup_export_desc,
                onClick = onExportBackup
            )
            GroupDivider()
            // Wave B (1.0.31): the same bundle as a `.zip`.
            NavRow(
                titleRes = R.string.settings_backup_export_zip,
                descRes = R.string.settings_backup_export_zip_desc,
                onClick = onExportBackupZip
            )
            GroupDivider()
            NavRow(
                titleRes = R.string.settings_backup_import,
                descRes = R.string.settings_backup_import_desc,
                onClick = onImportBackup
            )
        }
        Spacer(Modifier.height(24.dp))

        // ---- 7. «WebDAV» (Wave B 1.0.31) ----
        SettingsGroup(labelRes = R.string.settings_group_webdav) {
            TextEditRow(
                titleRes = R.string.webdav_url_title,
                desc = webdavUrl.ifEmpty { "—" },
                onClick = { editField = "webdav_url" }
            )
            GroupDivider()
            TextEditRow(
                titleRes = R.string.webdav_user_title,
                desc = webdavUser.ifEmpty { "—" },
                onClick = { editField = "webdav_user" }
            )
            GroupDivider()
            TextEditRow(
                titleRes = R.string.webdav_pass_title,
                desc = if (webdavPass.isEmpty()) "—" else "••••••••",
                onClick = { editField = "webdav_pass" }
            )
            GroupDivider()
            NavRow(
                titleRes = R.string.webdav_upload,
                descRes = R.string.webdav_upload_desc,
                onClick = {
                    vm.webDavUpload { ok ->
                        AppNotificationManager.show(
                            context.getString(if (ok) R.string.webdav_upload_ok else R.string.webdav_upload_fail)
                        )
                    }
                }
            )
            GroupDivider()
            NavRow(
                titleRes = R.string.webdav_download,
                descRes = R.string.webdav_download_desc,
                onClick = {
                    vm.webDavDownload { ok ->
                        AppNotificationManager.show(
                            context.getString(if (ok) R.string.backup_import_ok else R.string.backup_import_fail)
                        )
                    }
                }
            )
            GroupDivider()
            NavRow(
                titleRes = R.string.webdav_list,
                descRes = R.string.webdav_list_desc,
                onClick = { vm.webDavList { files -> webdavFiles = files } }
            )
        }
        Spacer(Modifier.height(24.dp))

        // ---- 8. «لاگ‌ها» (3.1.0, PattNG) ----
        SettingsGroup(labelRes = R.string.settings_group_logs) {
            NavRow(
                titleRes = R.string.settings_logs,
                descRes = R.string.settings_logs_desc,
                onClick = { onNavigate(SubScreen.LOGS) }
            )
        }
        Spacer(Modifier.height(24.dp))

        // ---- 7a. «ظاهر» (1.0.5): appearance settings, moved out of
        // Misc so the look of the app has one home.
        SettingsGroup(labelRes = R.string.settings_group_appearance) {
            LanguageRow(
                current = language,
                onSelect = { next ->
                    // 1.0.7 (U-10): recreate only after the language
                    // write lands (see applyLanguage) — no 400 ms guess.
                    (context as? android.app.Activity)?.let { vm.applyLanguage(next, it) }
                }
            )
            GroupDivider()
            ThemeRow(
                current = themeMode,
                // 3.2.5: no restart — the theme is state, MainActivity
                // applies it live as soon as the setting changes.
                onSelect = { next -> vm.setThemeMode(next) }
            )
            GroupDivider()
            // 1.0.1.9 (Portal): the home-interface choice, moved here
            // from the connect-page switcher — tap cycles Damavand/Portal.
            // 1.0.24 (Peak): three choices now; Peak is the default.
            val damavandLabel = stringResource(R.string.app_name)
            val portalLabel = stringResource(R.string.home_design_portal)
            val peakLabel = stringResource(R.string.home_design_peak)
            CycleRow(
                titleRes = R.string.home_design_title,
                descRes = R.string.home_design_desc,
                options = listOf(damavandLabel, portalLabel, peakLabel),
                current = when (homeDesign) {
                    HOME_DESIGN_PORTAL -> portalLabel
                    HOME_DESIGN_PEAK -> peakLabel
                    else -> damavandLabel
                },
                onSelect = { label ->
                    vm.setHomeDesign(
                        when (label) {
                            portalLabel -> HOME_DESIGN_PORTAL
                            peakLabel -> HOME_DESIGN_PEAK
                            else -> HOME_DESIGN_DAMAVAND
                        }
                    )
                }
            )
            GroupDivider()
            // 3.2.7 (PattNG): two-column server list. Off by default —
            // the Summit UI stays exactly as it is unless turned on.
            SwitchRow(
                titleRes = R.string.settings_double_column_title,
                descRes = R.string.settings_double_column_desc,
                checked = doubleColumn,
                onCheckedChange = { vm.setDoubleColumn(it) }
            )
            GroupDivider()
            // 3.2.9 (PattNG dynamicColor): wallpaper-palette colors,
            // Android 12+ only — below 12 the switch is disabled and
            // Damavand Red stays the accent.
            SwitchRow(
                titleRes = R.string.dynamic_color_title,
                descRes = R.string.dynamic_color_desc,
                checked = dynamicColor,
                onCheckedChange = { vm.setDynamicColor(it) },
                enabled = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
            )
            GroupDivider()
            // 1.0.10: 20 fixed accent palettes — tap a dot to try a
            // color; picking one turns dynamic color off.
            AccentPaletteRow(
                selectedId = accentPalette,
                onSelect = { vm.setAccentPalette(it) }
            )
        }
        Spacer(Modifier.height(24.dp))

        // ---- 7a2. «اعلان‌ها» (1.0.5): notification settings, moved
        // out of Misc.
        SettingsGroup(labelRes = R.string.settings_group_notifications) {
            SwitchRow(
                titleRes = R.string.show_speed_notif_title,
                descRes = R.string.show_speed_notif_desc,
                checked = showSpeedNotif,
                onCheckedChange = { vm.setShowSpeedNotif(it) }
            )
        }
        Spacer(Modifier.height(24.dp))

        // ---- 7b. «متفرقه» (3.2.0, PattNG) ----
        SettingsGroup(labelRes = R.string.settings_group_misc) {
            TextEditRow(
                titleRes = R.string.real_ping_concurrency_title,
                desc = realPingConcurrency,
                onClick = { editField = "real_ping_concurrency" }
            )
            GroupDivider()
            TextEditRow(
                titleRes = R.string.ip_api_url_title,
                desc = ipApiUrl,
                onClick = { editField = "ip_api_url" }
            )
            GroupDivider()
            SwitchRow(
                titleRes = R.string.confirm_delete_title,
                descRes = R.string.confirm_delete_desc,
                checked = confirmDelete,
                onCheckedChange = { vm.setConfirmDelete(it) }
            )
            GroupDivider()
            // 3.2.6: add the quick settings tile (control-center
            // button) — Android 13+ prompts to add it in place.
            NavRow(
                titleRes = R.string.quick_settings_tile_title,
                descRes = R.string.quick_settings_tile_desc,
                onClick = {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        val sm = context.getSystemService(StatusBarManager::class.java)
                        sm?.requestAddTileService(
                            ComponentName(context, LiteTileService::class.java),
                            context.getString(R.string.app_name),
                            Icon.createWithResource(context, R.drawable.ic_lite),
                            context.mainExecutor
                        ) { result ->
                            val msgRes = when (result) {
                                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED ->
                                    R.string.quick_settings_tile_added
                                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED ->
                                    R.string.quick_settings_tile_already
                                else -> R.string.quick_settings_tile_not_added
                            }
                            AppNotificationManager.show(context.getString(msgRes))
                        }
                    } else {
                        AppNotificationManager.show(context.getString(R.string.quick_settings_tile_old_android))
                    }
                }
            )
            GroupDivider()
            NavRow(
                titleRes = R.string.system_vpn_settings_title,
                descRes = R.string.system_vpn_settings_desc,
                onClick = {
                    context.startActivity(
                        Intent(android.provider.Settings.ACTION_VPN_SETTINGS)
                    )
                }
            )
        }
        Spacer(Modifier.height(24.dp))

        // ---- 8. «درباره» ----
        SettingsGroup(labelRes = R.string.settings_group_about) {
            InfoRow(
                titleRes = R.string.about_version,
                desc = stringResource(R.string.about_version_code, LiteFormat.toPersian(BuildConfig.VERSION_CODE.toString())),
                trailing = LiteFormat.toPersian(BuildConfig.VERSION_NAME)
            )
            GroupDivider()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 56.dp)
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.about_package),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = LiteColors.text,
                    fontFamily = Vazirmatn,
                    modifier = Modifier.weight(1f)
                )
                SelectionContainer {
                    Text(
                        text = BuildConfig.APPLICATION_ID,
                        fontSize = 12.sp,
                        color = LiteColors.textSecondary,
                        fontFamily = Vazirmatn,
                        style = TextStyle(fontFeatureSettings = "tnum")
                    )
                }
            }
            GroupDivider()
            InfoRow(
                titleRes = R.string.about_core,
                desc = null,
                // 1.0.5: the variant runs the Rust core, not Go DMcore.
                trailing = if (DMcoreConfig.RUST_CORE) "DMcore" else "DMcore"
            )
            GroupDivider()
            val context = LocalContext.current
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 56.dp)
                    .clickable {
                        context.startActivity(
                            Intent(
                                Intent.ACTION_VIEW,
                                // 1.0.5: the variant's repo, not Lite's.
                                Uri.parse(
                                    if (DMcoreConfig.RUST_CORE) "https://github.com/AMYRmo/Damavand-rust"
                                    else "https://github.com/AMYRmo/Damavand"
                                )
                            )
                        )
                    }
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.about_repo),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = LiteColors.text,
                    fontFamily = Vazirmatn,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = stringResource(R.string.about_repo_value),
                    fontSize = 12.sp,
                    color = LiteColors.textSecondary,
                    fontFamily = Vazirmatn
                )
            }
            GroupDivider()
            // 3.2.0 (PattNG): update check — tap to check; tap again
            // when an update is available to open the release page.
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 56.dp)
                    .clickable {
                        val st = updateCheck
                        if (st is LiteViewModel.UpdateCheckState.Result && st.updateAvailable) {
                            context.startActivity(
                                Intent(Intent.ACTION_VIEW, Uri.parse(st.url))
                            )
                        } else {
                            vm.checkForUpdate()
                        }
                    }
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.update_check_title),
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = LiteColors.text,
                        fontFamily = Vazirmatn
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = when (val st = updateCheck) {
                            is LiteViewModel.UpdateCheckState.Idle ->
                                stringResource(R.string.update_check_desc)
                            is LiteViewModel.UpdateCheckState.Checking ->
                                stringResource(R.string.update_check_checking)
                            is LiteViewModel.UpdateCheckState.Result ->
                                if (st.updateAvailable) {
                                    stringResource(
                                        R.string.update_check_available,
                                        // 1.0.20 (audit UI): the tag is
                                        // rust-vX.Y.Z — strip that prefix
                                        // too, not just lite-v.
                                        LiteFormat.toPersian(
                                            st.tag.removePrefix("lite-v").removePrefix("rust-v")
                                        )
                                    )
                                } else {
                                    stringResource(R.string.update_check_latest)
                                }
                            is LiteViewModel.UpdateCheckState.Failed ->
                                stringResource(R.string.update_check_failed)
                        },
                        fontSize = 12.sp,
                        color = LiteColors.textSecondary,
                        fontFamily = Vazirmatn,
                        maxLines = 2
                    )
                }
            }
        }

        Spacer(Modifier.height(16.dp))
        Text(
            text = stringResource(R.string.about_copy),
            fontSize = 12.sp,
            color = LiteColors.textMuted,
            fontFamily = Vazirmatn,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(24.dp))
    }

    // Text-field edit dialog (3.1.0): test URL / DNS servers.
    // 3.2.0: all the new text settings use the same dialog.
    val field = editField
    if (field != null) {
        val (titleRes, descRes, initial, onSave) = when (field) {
            "dns" -> Quadruple(
                R.string.dns_title, R.string.dns_desc, dnsServers,
                { v: String ->
                    // Audit-1029 (m28): reject the whole value when
                    // any entry is not a usable server — localhost
                    // and fakedns are hard parse errors in the core,
                    // so they must never be saved. The field error
                    // names the bad entry; the stored value is kept.
                    val entries = v.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                    val bad = entries.firstOrNull { !isValidDnsServer(it) }
                    if (entries.isEmpty() || bad != null) {
                        AppNotificationManager.show(
                            if (bad != null) "سرور DNS معتبر نیست: $bad" else "سرور DNS وارد کنید"
                        )
                        false
                    } else {
                        vm.setDnsServers(v)
                        true
                    }
                }
            )
            "socks_port" -> Quadruple(
                R.string.socks_port_title, R.string.socks_port_desc, socksPort,
                { v: String ->
                    // 1.0.1.2 (#107): the SOCKS inbound and the Aether
                    // listener must not share a port — refuse and say why.
                    if (v.toIntOrNull() != null && v.toIntOrNull() == aetherListenPort.toIntOrNull()) {
                        AppNotificationManager.show(context.getString(R.string.aether_port_clash))
                        false
                    } else {
                        vm.setSocksPort(v)
                        true
                    }
                }
            )
            "socks_user" -> Quadruple(
                R.string.socks_user_title, R.string.socks_user_desc, socksUser,
                { v: String -> vm.setSocksUser(v); true }
            )
            "socks_pass" -> Quadruple(
                R.string.socks_pass_title, R.string.socks_pass_desc, socksPass,
                { v: String -> vm.setSocksPass(v); true }
            )
            // Wave B (1.0.31): WebDAV backup target.
            "webdav_url" -> Quadruple(
                R.string.webdav_url_title, R.string.webdav_url_desc, webdavUrl,
                { v: String -> vm.setWebdavUrl(v); true }
            )
            "webdav_user" -> Quadruple(
                R.string.webdav_user_title, R.string.webdav_user_desc, webdavUser,
                { v: String -> vm.setWebdavUser(v); true }
            )
            "webdav_pass" -> Quadruple(
                R.string.webdav_pass_title, R.string.webdav_pass_desc, webdavPass,
                { v: String -> vm.setWebdavPass(v); true }
            )
            "mtu" -> Quadruple(
                R.string.mtu_title, R.string.mtu_desc, mtu,
                { v: String -> vm.setMtu(v); true }
            )
            "iface_addr" -> Quadruple(
                R.string.iface_addr_title, R.string.iface_addr_desc, ifaceAddr,
                { v: String -> vm.setIfaceAddr(v); true }
            )
            "aether_listen_port" -> Quadruple(
                R.string.aether_listen_port_title, R.string.aether_listen_port_desc, aetherListenPort,
                { v: String ->
                    // 1.0.1.2 (#107): the Aether listener and the SOCKS
                    // inbound must not share a port — refuse and say why.
                    if (v.toIntOrNull() != null && v.toIntOrNull() == socksPort.toIntOrNull()) {
                        AppNotificationManager.show(context.getString(R.string.aether_port_clash))
                        false
                    } else {
                        vm.setAetherListenPort(v)
                        true
                    }
                }
            )
            "domestic_dns" -> Quadruple(
                R.string.domestic_dns_title, R.string.domestic_dns_desc, domesticDns,
                { v: String -> vm.setDomesticDns(v); true }
            )
            "dns_hosts" -> Quadruple(
                R.string.dns_hosts_title, R.string.dns_hosts_desc, dnsHosts,
                { v: String -> vm.setDnsHosts(v); true }
            )
            "mux_concurrency" -> Quadruple(
                R.string.mux_concurrency_title, R.string.mux_concurrency_desc, muxConcurrency,
                { v: String -> vm.setMuxConcurrency(v); true }
            )
            "mux_xudp_concurrency" -> Quadruple(
                R.string.mux_xudp_concurrency_title, R.string.mux_xudp_concurrency_desc, muxXudpConcurrency,
                { v: String -> vm.setMuxXudpConcurrency(v); true }
            )
            "real_ping_concurrency" -> Quadruple(
                R.string.real_ping_concurrency_title, R.string.real_ping_concurrency_desc, realPingConcurrency,
                { v: String -> vm.setRealPingConcurrency(v); true }
            )
            "ip_api_url" -> Quadruple(
                R.string.ip_api_url_title, R.string.ip_api_url_desc, ipApiUrl,
                { v: String -> vm.setIpApiUrl(v); true }
            )
            "hev_rw_timeout" -> Quadruple(
                R.string.hev_rw_timeout_title, R.string.hev_rw_timeout_desc, hevRwTimeout,
                { v: String -> vm.setHevRwTimeout(v); true }
            )
            "auto_probe_url" -> Quadruple(
                R.string.auto_probe_url_title, R.string.auto_probe_url_desc,
                // 1.0.5: the stored value is blank by default while the
                // effective probe URL is the gstatic default — the row
                // looked empty. Show the effective URL; saving stores
                // it as an explicit override (same behaviour).
                autoProbeUrl.ifBlank { AutoSelect.DEFAULT_PROBE_URL },
                { v: String ->
                    // 1.0.20 (audit UI): saving the dialog unchanged
                    // stored the literal default, freezing it — a
                    // later built-in default change was then ignored
                    // on this install. The literal default saves back
                    // as blank (i.e. "use the built-in default").
                    vm.setAutoProbeUrl(if (v.trim() == AutoSelect.DEFAULT_PROBE_URL) "" else v)
                    true
                }
            )
            else -> Quadruple(
                R.string.test_url_title, R.string.test_url_desc, testUrl,
                { v: String -> vm.setTestUrl(v); true }
            )
        }
        // Numeric fields: the ranges SettingsStore clamps to, so an
        // out-of-range value can't be saved and shown while the core
        // silently runs a different one.
        val numericRange = when (field) {
            "socks_port" -> 1..65535
            "mtu" -> 576..9000
            "aether_listen_port" -> 1024..65535
            "mux_concurrency", "mux_xudp_concurrency" -> 1..1024
            "real_ping_concurrency" -> 1..20
            else -> null
        }
        TextEditDialog(
            titleRes = titleRes,
            descRes = descRes,
            initial = initial,
            numericRange = numericRange,
            trimOnSave = field != "socks_pass" && field != "webdav_pass",
            // 1.0.16 (audit UI-27): blank is a legitimate stored state
            // for the auth/DNS/hosts/probe-URL fields (and the HEV
            // timeout, which falls back to 300/60) — without this the
            // Save button stayed greyed out and they could never be
            // cleared.
            allowBlank = field in setOf(
                "socks_user", "socks_pass", "domestic_dns", "dns_hosts",
                "auto_probe_url", "hev_rw_timeout",
                // Wave B (1.0.31): clearing the WebDAV target is
                // how the user turns WebDAV backup off.
                "webdav_url", "webdav_user", "webdav_pass",
            ),
            // 1.0.16 (audit UI-30): the HEV timeout takes "N" or
            // "N,M" with each part in 1..86400 (HevTunCore
            // .parseRwTimeout) — an arbitrary string saved fine while
            // the core silently ran 300/60.
            customValid = if (field == "hev_rw_timeout") {
                { v ->
                    v.isBlank() || v.split(',').map { it.trim() }.filter { it.isNotEmpty() }.let { parts ->
                        parts.size in 1..2 && parts.all { p -> p.toIntOrNull()?.let { it in 1..86400 } == true }
                    }
                }
            } else null,
            onDismiss = { editField = null },
            // 1.0.16 (audit UI-28): a refused save (port clash) used
            // to close the dialog anyway — stay open when it returns
            // false, so the user can fix the value in place.
            onSave = { v ->
                if (onSave(v)) editField = null
            }
        )
    }

    // Wave B (item 13): the per-country DNS editor.
    if (showCountryDns) {
        CountryDnsDialog(
            current = countryDns,
            onDismiss = { showCountryDns = false },
            onSave = { map ->
                vm.setCountryDns(map)
                showCountryDns = false
            }
        )
    }

    // Wave B (item 8): the MTU finder dialog.
    if (showMtuFinder) {
        MtuFinderDialog(
            state = mtuFinderState,
            connected = connection.state == ConnState.CONNECTED,
            onStart = { vm.startMtuFinder() },
            onCancel = { vm.cancelMtuFinder() },
            onDismiss = { showMtuFinder = false }
        )
    }

    // Wave B (1.0.31): the WebDAV folder listing, once fetched.
    val webdavList = webdavFiles
    if (webdavList != null) {
        AlertDialog(
            onDismissRequest = { webdavFiles = null },
            title = {
                Text(
                    text = stringResource(R.string.webdav_list),
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    color = LiteColors.text,
                    fontFamily = Vazirmatn
                )
            },
            text = {
                Column {
                    if (webdavList.isEmpty()) {
                        Text(
                            text = stringResource(R.string.webdav_list_empty),
                            fontSize = 14.sp,
                            color = LiteColors.textSecondary,
                            fontFamily = Vazirmatn
                        )
                    } else {
                        webdavList.forEach { name ->
                            Text(
                                text = name,
                                fontSize = 14.sp,
                                color = LiteColors.text,
                                fontFamily = Vazirmatn,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Spacer(Modifier.height(4.dp))
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { webdavFiles = null }) {
                    Text(
                        text = stringResource(R.string.dialog_ok),
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        color = LiteColors.text,
                        fontFamily = Vazirmatn
                    )
                }
            },
            containerColor = LiteColors.surface,
            shape = RoundedCornerShape(20.dp)
        )
    }

    // Asset-URL dialog (3.2.11, PattNG UserAssetUrlActivity).
    val assetKind = assetUrlKind
    if (assetKind != null) {
        val fileName = when (assetKind) {
            "geoip" -> "geoip.dat"
            "geosite" -> "geosite.dat"
            else -> "psiphon_servers.dat"
        }
        val currentUrl = when (assetKind) {
            "geoip" -> assetGeoipUrl.ifBlank { vm.defaultAssetUrl("geoip", geoSource) }
            "geosite" -> assetGeositeUrl.ifBlank { vm.defaultAssetUrl("geosite", geoSource) }
            else -> assetPsiphonUrl.ifBlank { vm.defaultAssetUrl("psiphon") }
        }
        AssetUrlDialog(
            title = fileName,
            initial = currentUrl,
            onDismiss = { assetUrlKind = null },
            onSave = { url -> vm.setAssetUrl(assetKind, url) },
            onDownload = { url ->
                vm.setAssetUrl(assetKind, url)
                vm.downloadAssetUrl(assetKind, url) { ok ->
                    AppNotificationManager.show(
                        context.getString(
                            if (ok) R.string.asset_url_downloaded else R.string.asset_url_failed
                        )
                    )
                }
                assetUrlKind = null
            }
        )
    }
}

// A four-value holder for the text-field dialog config.
private data class Quadruple(
    val titleRes: Int,
    val descRes: Int,
    val initial: String,
    // 1.0.16 (audit UI-28): the save reports whether it took — a
    // refused save (port clash) keeps the dialog open.
    val onSave: (String) -> Boolean
)

@Composable
private fun TextEditDialog(
    titleRes: Int,
    descRes: Int,
    initial: String,
    numericRange: IntRange? = null,
    allowBlank: Boolean = false,
    customValid: ((String) -> Boolean)? = null,
    // 1.0.20 (audit UI): the SOCKS password is saved verbatim —
    // a leading/trailing space is part of the password, and
    // trimming it stored a password that looks identical but
    // fails auth. Every other field still trims.
    trimOnSave: Boolean = true,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit
) {
    var value by rememberSaveable { mutableStateOf(initial) }
    // 1.0.16 (audit UI-27/UI-30): see the call site — blank is allowed
    // for the clearable fields, and hev_rw_timeout has its own shape.
    val valid = (allowBlank || value.isNotBlank()) &&
        (numericRange == null || value.trim().toIntOrNull()?.let { it in numericRange } == true) &&
        (customValid?.invoke(value) ?: true)
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = stringResource(titleRes),
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                color = LiteColors.text,
                fontFamily = Vazirmatn
            )
        },
        text = {
            Column {
                Text(
                    text = stringResource(descRes),
                    fontSize = 12.sp,
                    color = LiteColors.textSecondary,
                    fontFamily = Vazirmatn
                )
                Spacer(Modifier.height(12.dp))
                androidx.compose.material3.OutlinedTextField(
                    value = value,
                    onValueChange = { value = it },
                    singleLine = true,
                    keyboardOptions = if (numericRange != null) {
                        androidx.compose.foundation.text.KeyboardOptions(
                            keyboardType = androidx.compose.ui.text.input.KeyboardType.Number
                        )
                    } else {
                        androidx.compose.foundation.text.KeyboardOptions.Default
                    },
                    isError = value.isNotBlank() && !valid,
                    supportingText = if (numericRange != null && value.isNotBlank() && !valid) {
                        {
                            Text(
                                text = stringResource(
                                    R.string.settings_value_range,
                                    numericRange.first,
                                    numericRange.last
                                ),
                                fontSize = 12.sp,
                                color = LiteColors.error,
                                fontFamily = Vazirmatn
                            )
                        }
                    } else null,
                    textStyle = TextStyle(
                        fontFamily = Vazirmatn,
                        fontSize = 14.sp,
                        color = LiteColors.text,
                        textDirection = androidx.compose.ui.text.style.TextDirection.Ltr
                    ),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = LiteColors.hairlineStrong,
                        unfocusedBorderColor = LiteColors.hairline,
                        cursorColor = LiteColors.accent,
                        focusedContainerColor = Color.Transparent,
                        unfocusedContainerColor = Color.Transparent
                    ),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { if (valid) onSave(if (trimOnSave) value.trim() else value) },
                enabled = valid
            ) {
                Text(
                    text = stringResource(R.string.server_edit_save),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    color = LiteColors.text,
                    fontFamily = Vazirmatn
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(
                    text = stringResource(R.string.sub_import_cancel),
                    fontSize = 14.sp,
                    color = LiteColors.textSecondary,
                    fontFamily = Vazirmatn
                )
            }
        },
        containerColor = LiteColors.surface,
        shape = RoundedCornerShape(20.dp)
    )
}

/** Wave B (item 13a): one-tap DoH preset chips — tapping one writes
 * its URL into the `dns_servers` setting. The chip matching the
 * current value shows in the accent. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DohPresetChips(current: String, onSelect: (String) -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        Text(
            text = stringResource(R.string.doh_preset_title),
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
            color = LiteColors.text,
            fontFamily = Vazirmatn
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = stringResource(R.string.doh_preset_desc),
            fontSize = 12.sp,
            color = LiteColors.textSecondary,
            fontFamily = Vazirmatn
        )
        Spacer(Modifier.height(10.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            DOH_PRESETS.forEach { preset ->
                val active = current.trim() == preset.url
                Box(
                    modifier = Modifier
                        .background(
                            if (active) LiteColors.accent else LiteColors.surface2,
                            RoundedCornerShape(999.dp)
                        )
                        .border(
                            1.dp,
                            if (active) LiteColors.accent else LiteColors.hairline,
                            RoundedCornerShape(999.dp)
                        )
                        .clip(RoundedCornerShape(999.dp))
                        .clickable { onSelect(preset.url) }
                        .padding(horizontal = 14.dp, vertical = 8.dp)
                ) {
                    Text(
                        text = preset.name,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (active) LiteColors.onAccent else LiteColors.text,
                        fontFamily = Vazirmatn
                    )
                }
            }
        }
    }
}

/** Wave B (item 13b): the per-country local DNS editor — one DNS
 * server per country (blank = remove). The suggested value is that
 * country's well-known public resolver, shown as the hint. */
@Composable
private fun CountryDnsDialog(
    current: Map<String, String>,
    onDismiss: () -> Unit,
    onSave: (Map<String, String>) -> Unit
) {
    var ir by rememberSaveable { mutableStateOf(current["ir"] ?: "") }
    var cn by rememberSaveable { mutableStateOf(current["cn"] ?: "") }
    var ru by rememberSaveable { mutableStateOf(current["ru"] ?: "") }
    val invalid = listOf(ir, cn, ru)
        .firstOrNull { it.isNotBlank() && !isValidDnsServer(it.trim()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = stringResource(R.string.country_dns_title),
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                color = LiteColors.text,
                fontFamily = Vazirmatn
            )
        },
        text = {
            Column {
                Text(
                    text = stringResource(R.string.country_dns_dialog_hint),
                    fontSize = 12.sp,
                    color = LiteColors.textSecondary,
                    fontFamily = Vazirmatn
                )
                Spacer(Modifier.height(12.dp))
                CountryDnsField(
                    labelRes = R.string.country_ir,
                    value = ir,
                    hint = COUNTRY_DNS_PRESETS["ir"]?.suggestedDns ?: "",
                    onValueChange = { ir = it }
                )
                Spacer(Modifier.height(12.dp))
                CountryDnsField(
                    labelRes = R.string.country_cn,
                    value = cn,
                    hint = COUNTRY_DNS_PRESETS["cn"]?.suggestedDns ?: "",
                    onValueChange = { cn = it }
                )
                Spacer(Modifier.height(12.dp))
                CountryDnsField(
                    labelRes = R.string.country_ru,
                    value = ru,
                    hint = COUNTRY_DNS_PRESETS["ru"]?.suggestedDns ?: "",
                    onValueChange = { ru = it }
                )
                Spacer(Modifier.height(12.dp))
                Text(
                    text = stringResource(R.string.country_dns_needs_geo),
                    fontSize = 12.sp,
                    color = LiteColors.textSecondary,
                    fontFamily = Vazirmatn
                )
                if (invalid != null) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = "سرور DNS معتبر نیست: $invalid",
                        fontSize = 12.sp,
                        color = LiteColors.error,
                        fontFamily = Vazirmatn
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onSave(buildMap {
                        if (ir.isNotBlank()) put("ir", ir.trim())
                        if (cn.isNotBlank()) put("cn", cn.trim())
                        if (ru.isNotBlank()) put("ru", ru.trim())
                    })
                },
                enabled = invalid == null
            ) {
                Text(
                    text = stringResource(R.string.server_edit_save),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    color = LiteColors.text,
                    fontFamily = Vazirmatn
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(
                    text = stringResource(R.string.sub_import_cancel),
                    fontSize = 14.sp,
                    color = LiteColors.textSecondary,
                    fontFamily = Vazirmatn
                )
            }
        },
        containerColor = LiteColors.surface,
        shape = RoundedCornerShape(20.dp)
    )
}

@Composable
private fun CountryDnsField(
    labelRes: Int,
    value: String,
    hint: String,
    onValueChange: (String) -> Unit
) {
    Column {
        Text(
            text = stringResource(labelRes),
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            color = LiteColors.text,
            fontFamily = Vazirmatn
        )
        Spacer(Modifier.height(4.dp))
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            placeholder = {
                Text(
                    text = hint,
                    fontFamily = Vazirmatn,
                    style = TextStyle(textDirection = androidx.compose.ui.text.style.TextDirection.Ltr)
                )
            },
            singleLine = true,
            textStyle = TextStyle(
                fontFamily = Vazirmatn,
                fontSize = 14.sp,
                color = LiteColors.text,
                textDirection = androidx.compose.ui.text.style.TextDirection.Ltr
            ),
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = LiteColors.hairlineStrong,
                unfocusedBorderColor = LiteColors.hairline,
                cursorColor = LiteColors.accent,
                focusedContainerColor = Color.Transparent,
                unfocusedContainerColor = Color.Transparent
            ),
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.fillMaxWidth()
        )
    }
}

/** Wave B (item 8): the MTU finder dialog — progress while it runs,
 * the result when it finishes. Start is disabled without a live
 * tunnel; Cancel is offered while it runs (the previous MTU is
 * restored on cancel). */
@Composable
private fun MtuFinderDialog(
    state: LiteViewModel.MtuFinderState,
    connected: Boolean,
    onStart: () -> Unit,
    onCancel: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = stringResource(R.string.mtu_finder_title),
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                color = LiteColors.text,
                fontFamily = Vazirmatn
            )
        },
        text = {
            Column {
                when (val s = state) {
                    is LiteViewModel.MtuFinderState.Running -> {
                        Text(
                            text = stringResource(
                                R.string.mtu_finder_running, s.candidate,
                                if (s.best > 0) s.best.toString() else "—"
                            ),
                            fontSize = 13.sp,
                            color = LiteColors.text,
                            fontFamily = Vazirmatn
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = "${s.tested} / ${s.total}",
                            fontSize = 12.sp,
                            color = LiteColors.textSecondary,
                            fontFamily = Vazirmatn,
                            style = TextStyle(textDirection = androidx.compose.ui.text.style.TextDirection.Ltr)
                        )
                        Spacer(Modifier.height(12.dp))
                        CircularProgressIndicator(
                            modifier = Modifier.size(24.dp),
                            color = LiteColors.accent,
                            strokeWidth = 2.dp
                        )
                    }
                    is LiteViewModel.MtuFinderState.Done -> {
                        Text(
                            text = stringResource(R.string.mtu_finder_done, s.best),
                            fontSize = 13.sp,
                            color = LiteColors.text,
                            fontFamily = Vazirmatn
                        )
                    }
                    is LiteViewModel.MtuFinderState.Failed -> {
                        Text(
                            text = stringResource(s.reasonRes),
                            fontSize = 13.sp,
                            color = LiteColors.error,
                            fontFamily = Vazirmatn
                        )
                    }
                    LiteViewModel.MtuFinderState.NoTunnel -> {
                        Text(
                            text = stringResource(R.string.mtu_finder_no_tunnel),
                            fontSize = 13.sp,
                            color = LiteColors.text,
                            fontFamily = Vazirmatn
                        )
                    }
                    LiteViewModel.MtuFinderState.Idle -> {
                        Text(
                            text = stringResource(R.string.mtu_finder_desc),
                            fontSize = 13.sp,
                            color = LiteColors.text,
                            fontFamily = Vazirmatn
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = stringResource(R.string.mtu_finder_note),
                            fontSize = 12.sp,
                            color = LiteColors.textSecondary,
                            fontFamily = Vazirmatn
                        )
                    }
                }
            }
        },
        confirmButton = {
            when (state) {
                is LiteViewModel.MtuFinderState.Running -> {
                    TextButton(onClick = onCancel) {
                        Text(
                            text = stringResource(R.string.mtu_finder_cancel),
                            fontSize = 14.sp,
                            color = LiteColors.accent,
                            fontFamily = Vazirmatn
                        )
                    }
                }
                is LiteViewModel.MtuFinderState.Done,
                is LiteViewModel.MtuFinderState.Failed,
                LiteViewModel.MtuFinderState.NoTunnel -> {
                    TextButton(onClick = onDismiss) {
                        Text(
                            text = stringResource(R.string.mtu_finder_close),
                            fontSize = 14.sp,
                            color = LiteColors.accent,
                            fontFamily = Vazirmatn
                        )
                    }
                }
                LiteViewModel.MtuFinderState.Idle -> {
                    TextButton(onClick = onStart, enabled = connected) {
                        Text(
                            text = stringResource(R.string.mtu_finder_start),
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (connected) LiteColors.text else LiteColors.textMuted,
                            fontFamily = Vazirmatn
                        )
                    }
                }
            }
        },
        dismissButton = {
            if (state !is LiteViewModel.MtuFinderState.Running) {
                TextButton(onClick = onDismiss) {
                    Text(
                        text = stringResource(R.string.sub_import_cancel),
                        fontSize = 14.sp,
                        color = LiteColors.textSecondary,
                        fontFamily = Vazirmatn
                    )
                }
            }
        },
        containerColor = LiteColors.surface,
        shape = RoundedCornerShape(20.dp)
    )
}

/** A row that opens a sub-screen (3.1.0, PattNG). */
@Composable
private fun NavRow(
    titleRes: Int,
    descRes: Int,
    trailing: String? = null,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 56.dp)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(titleRes),
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                color = LiteColors.text,
                fontFamily = Vazirmatn
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = stringResource(descRes),
                fontSize = 12.sp,
                color = LiteColors.textSecondary,
                fontFamily = Vazirmatn,
                maxLines = 2
            )
        }
        Spacer(Modifier.width(12.dp))
        if (trailing != null) {
            Text(
                text = trailing,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                color = LiteColors.textSecondary,
                fontFamily = Vazirmatn
            )
            Spacer(Modifier.width(8.dp))
        }
        com.amyrmo.damavand.lite.ui.components.ChevronForwardIcon(
            size = 18.dp,
            color = LiteColors.textMuted
        )
    }
}

/** A row whose value is edited in a dialog (3.1.0, PattNG). */
@Composable
private fun TextEditRow(titleRes: Int, desc: String, onClick: () -> Unit) {    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 56.dp)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(titleRes),
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                color = LiteColors.text,
                fontFamily = Vazirmatn
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = desc,
                fontSize = 12.sp,
                color = LiteColors.textSecondary,
                fontFamily = Vazirmatn,
                maxLines = 1,
                style = TextStyle(textDirection = androidx.compose.ui.text.style.TextDirection.Ltr)
            )
        }
    }
}

// ---- Group chrome (§7) ----

/** A settings row that OPENS a dropdown menu with every option
 *  (1.0.2: replaces tap-to-cycle — the user sees all choices at
 *  once instead of tapping through them one by one). [options] are
 *  (value to shown label) pairs; the selected item is accent. */
@Composable
private fun DropdownRow(
    title: String,
    desc: String,
    options: List<Pair<String, String>>,
    current: String,
    onSelect: (String) -> Unit,
    enabled: Boolean = true,
    valueLtr: Boolean = false,
) {
    var expanded by remember { mutableStateOf(false) }
    val titleColor = if (enabled) LiteColors.text else LiteColors.textMuted
    val valueColor = if (enabled) LiteColors.accent else LiteColors.textMuted
    val currentLabel = options.firstOrNull { it.first == current }?.second ?: current
    val valueStyle = TextStyle(
        textDirection = if (valueLtr) androidx.compose.ui.text.style.TextDirection.Ltr
        else androidx.compose.ui.text.style.TextDirection.Content
    )
    Box(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 56.dp)
                .clickable(enabled = enabled, onClick = { expanded = true })
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = titleColor,
                    fontFamily = Vazirmatn
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = desc,
                    fontSize = 12.sp,
                    color = LiteColors.textSecondary,
                    fontFamily = Vazirmatn,
                    maxLines = 2
                )
            }
            Spacer(Modifier.width(8.dp))
            // 1.0.5: the menu anchors to the value (right side) — as a
            // child of the full-width Box it opened at the left edge.
            Box {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = currentLabel,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = valueColor,
                        fontFamily = Vazirmatn,
                        style = valueStyle
                    )
                    Spacer(Modifier.width(4.dp))
                    if (enabled) ChevronDownIcon(size = 16.dp, color = LiteColors.textSecondary)
                }
                DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            options.forEach { (value, label) ->
                val selected = value == current
                DropdownMenuItem(
                    text = {
                        Text(
                            text = label,
                            fontSize = 14.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (selected) LiteColors.accent else LiteColors.text,
                            fontFamily = Vazirmatn,
                            style = valueStyle
                        )
                    },
                    onClick = {
                        expanded = false
                        if (!selected) onSelect(value)
                    }
                )
            }
                }
            }
        }
    }
}

/** A row that cycles through a fixed set of values on tap (3.2.0). */
@Composable
private fun LanguageRow(
    current: String,
    onSelect: (String) -> Unit
) {
    // 1.0.2: opens a dropdown (was tap-to-cycle) — the options show
    // their localized labels instead of the raw values.
    DropdownRow(
        title = stringResource(R.string.language_title),
        desc = stringResource(R.string.language_desc),
        options = listOf(
            "auto" to stringResource(R.string.language_auto),
            "fa" to stringResource(R.string.language_fa),
            "en" to stringResource(R.string.language_en),
        ),
        current = current,
        onSelect = onSelect,
    )
}

@Composable
private fun ThemeRow(
    current: String,
    onSelect: (String) -> Unit
) {
    // 1.0.2: opens a dropdown (was tap-to-cycle system → night → day).
    DropdownRow(
        title = stringResource(R.string.theme_title),
        desc = stringResource(R.string.theme_desc),
        options = listOf(
            "system" to stringResource(R.string.theme_system),
            "dark" to stringResource(R.string.theme_night),
            "light" to stringResource(R.string.theme_day),
        ),
        current = current,
        onSelect = onSelect,
    )
}

@Composable
private fun IntervalRow(
    currentHours: Int,
    enabled: Boolean,
    onSelect: (Int) -> Unit
) {
    // 1.0.11 (§9, ZedSecure SettingsScreen): the global subscription
    // update interval — 1.0.2 opens a dropdown (was tap-to-cycle the
    // presets [1, 3, 6, 12, 24, 48, 72, 168] + the current value);
    // disabled while auto-update is off.
    val options = (listOf(1, 3, 6, 12, 24, 48, 72, 168) + currentHours).distinct().sorted()
    DropdownRow(
        title = stringResource(R.string.settings_sub_interval),
        desc = stringResource(R.string.settings_sub_interval_provider_title),
        options = options.map { it.toString() to subIntervalLabel(it) },
        current = currentHours.toString(),
        onSelect = { onSelect(it.toInt()) },
        enabled = enabled,
    )
}

@Composable
private fun subIntervalLabel(hours: Int): String = when {
    hours == 1 -> stringResource(R.string.settings_sub_interval_hour)
    hours == 24 -> stringResource(R.string.settings_sub_interval_day)
    hours == 168 -> stringResource(R.string.settings_sub_interval_week)
    hours % 24 == 0 -> stringResource(
        R.string.settings_sub_interval_days,
        LiteFormat.toPersian((hours / 24).toString())
    )
    else -> stringResource(
        R.string.settings_sub_interval_hours,
        LiteFormat.toPersian(hours.toString())
    )
}

@Composable
private fun CycleRow(
    titleRes: Int,
    descRes: Int,
    options: List<String>,
    current: String,
    onSelect: (String) -> Unit
) {
    // 1.0.2: opens a dropdown (was tap-to-cycle) — the values are
    // Latin codes, so they render left-to-right.
    // Audit-1027: a stored value off the preset list had no selected
    // option in the menu — include the current value, as IntervalRow
    // already does (numeric options sort numerically; named options
    // keep their order and the current value lands last).
    val allOptions = (options + current).distinct()
        .sortedBy { it.toIntOrNull() ?: Int.MAX_VALUE }
    DropdownRow(
        title = stringResource(titleRes),
        desc = stringResource(descRes),
        options = allOptions.map { it to it },
        current = current,
        onSelect = onSelect,
        valueLtr = true,
    )
}

@Composable
private fun SettingsGroup(labelRes: Int, content: @Composable ColumnScope.() -> Unit) {
    // 3.2.4: every section starts closed, and a closed section
    // keeps the same glassy container as the open one — the header
    // sits inside the surface + hairline card, only the content
    // is hidden. (The clickable stays on the header row only, so
    // tapping a switch inside never collapses the section.)
    var collapsed by rememberSaveable { mutableStateOf(true) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(LiteColors.surface, RoundedCornerShape(20.dp))
            .border(1.dp, LiteColors.hairline, RoundedCornerShape(20.dp))
            .clip(RoundedCornerShape(20.dp))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = { collapsed = !collapsed })
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(labelRes),
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = LiteColors.textSecondary,
                fontFamily = Vazirmatn,
                modifier = Modifier.weight(1f)
            )
            Box(
                modifier = Modifier.graphicsLayer {
                    rotationZ = if (collapsed) -90f else 0f
                }
            ) {
                ChevronDownIcon(size = 16.dp, color = LiteColors.textSecondary)
            }
        }
        if (!collapsed) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                content = content
            )
        }
    }
}

@Composable
private fun GroupDivider() {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .height(1.dp)
            .background(LiteColors.hairline)
    )
}

@Composable
private fun SwitchRow(
    titleRes: Int,
    descRes: Int,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean = true
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 56.dp)
            .padding(horizontal = 16.dp, vertical = 12.dp)
            // 1.0.16 (audit UI-39): only the Switch itself toggled —
            // tapping the row's title/description did nothing, unlike
            // every other settings row.
            .clickable(enabled = enabled) { onCheckedChange(!checked) },
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(titleRes),
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (enabled) LiteColors.text else LiteColors.textMuted,
                fontFamily = Vazirmatn
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = stringResource(descRes),
                fontSize = 12.sp,
                color = if (enabled) LiteColors.textSecondary else LiteColors.textMuted,
                fontFamily = Vazirmatn,
                maxLines = 2
            )
        }
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = checked,
            onCheckedChange = if (enabled) onCheckedChange else null,
            enabled = enabled,
            colors = SwitchDefaults.colors(
                checkedThumbColor = LiteColors.onAccent,
                checkedTrackColor = LiteColors.accent,
                checkedBorderColor = Color.Transparent,
                uncheckedThumbColor = LiteColors.text,
                uncheckedTrackColor = LiteColors.surface2,
                uncheckedBorderColor = LiteColors.hairlineStrong
            )
        )
    }
}

/** 1.0.10: the 20 fixed accent palettes — a grid of color dots;
 *  tapping one applies it (and turns dynamic color off, via the VM).
 *  The selected dot shows a check in the palette's own on-accent color. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AccentPaletteRow(
    selectedId: String,
    onSelect: (String) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        Text(
            text = stringResource(R.string.settings_color_palette),
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
            color = LiteColors.text,
            fontFamily = Vazirmatn
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = stringResource(R.string.settings_color_palette_desc),
            fontSize = 12.sp,
            color = LiteColors.textSecondary,
            fontFamily = Vazirmatn,
            maxLines = 2
        )
        Spacer(Modifier.height(10.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            for (palette in AccentPalettes.all) {
                // 1.0.16 (audit UI-29): on a fresh install the stored
                // id is "" while the app is visibly Damavand Red — no
                // dot showed selected. "" means the damavand palette.
                val selected = palette.id == selectedId || (selectedId.isEmpty() && palette.id == "damavand")
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .background(palette.accent, CircleShape)
                        .then(
                            // 1.0.20 (audit): a white ring is invisible
                            // on a light page — the theme text colour
                            // reads as a ring in both themes.
                            if (selected) Modifier.border(2.dp, LiteColors.text, CircleShape)
                            else Modifier.border(1.dp, LiteColors.hairlineStrong, CircleShape)
                        )
                        .clickable { onSelect(palette.id) },
                    contentAlignment = Alignment.Center
                ) {
                    if (selected) {
                        Text(
                            text = "✓",
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            color = palette.onAccent,
                            fontFamily = Vazirmatn
                        )
                    }
                }
            }
        }
    }
}

/**
 * 1.0.23 (hotspot sharing): the LAN proxy address, the laptop setup
 * steps, and the devices currently on the hotspot.
 */
@Composable
private fun HotspotShareCard(info: HotspotShare.Info?, onRefresh: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        when {
            info == null -> {
                Text(
                    text = stringResource(R.string.hotspot_checking),
                    fontSize = 14.sp,
                    color = LiteColors.textSecondary,
                    fontFamily = Vazirmatn,
                )
            }
            !info.shareLanOn -> {
                Text(
                    text = stringResource(R.string.hotspot_share_off_desc),
                    fontSize = 14.sp,
                    color = LiteColors.text,
                    fontFamily = Vazirmatn,
                )
            }
            // Audit-1027 (#270): the SOCKS/HTTP inbounds live only
            // inside the per-connect core config — with the tunnel
            // down the address would refuse connections, so say to
            // connect first instead of advertising it.
            !info.connected -> {
                Text(
                    text = stringResource(R.string.hotspot_connect_first),
                    fontSize = 14.sp,
                    color = LiteColors.text,
                    fontFamily = Vazirmatn,
                )
            }
            info.address == null -> {
                Text(
                    text = stringResource(R.string.hotspot_no_address),
                    fontSize = 14.sp,
                    color = LiteColors.text,
                    fontFamily = Vazirmatn,
                )
            }
            else -> {
                Text(
                    text = stringResource(R.string.hotspot_address_title),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = LiteColors.text,
                    fontFamily = Vazirmatn,
                )
                Spacer(Modifier.height(6.dp))
                SelectionContainer {
                    Column {
                        Text(
                            text = "SOCKS  " + info.address.ip + ":" + info.socksPort,
                            fontSize = 14.sp,
                            color = LiteColors.text,
                            fontFamily = Vazirmatn,
                        )
                        Text(
                            text = if (info.httpPort != null) "HTTP  " + info.address.ip + ":" + info.httpPort
                            else stringResource(R.string.hotspot_http_off),
                            fontSize = 14.sp,
                            color = LiteColors.text,
                            fontFamily = Vazirmatn,
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                Text(
                    text = stringResource(R.string.hotspot_steps_desc),
                    fontSize = 12.sp,
                    color = LiteColors.textSecondary,
                    fontFamily = Vazirmatn,
                )
                Spacer(Modifier.height(10.dp))
                Text(
                    text = stringResource(R.string.hotspot_devices_title),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = LiteColors.text,
                    fontFamily = Vazirmatn,
                )
                Spacer(Modifier.height(4.dp))
                if (info.devices.isEmpty()) {
                    Text(
                        text = stringResource(R.string.hotspot_no_devices),
                        fontSize = 12.sp,
                        color = LiteColors.textSecondary,
                        fontFamily = Vazirmatn,
                    )
                } else {
                    info.devices.forEach { d ->
                        Text(
                            text = d.ip + "  ·  " + d.mac,
                            fontSize = 13.sp,
                            color = LiteColors.text,
                            fontFamily = Vazirmatn,
                        )
                    }
                }
            }
        }
        // Audit-1027: the "no address" state tells the user to press
        // Refresh, but the button only lived in the address branch —
        // render it after every branch instead.
        Spacer(Modifier.height(8.dp))
        TextButton(onClick = onRefresh) {
            Text(
                text = stringResource(R.string.hotspot_refresh),
                fontFamily = Vazirmatn,
            )
        }
    }
}

@Composable
private fun InfoRow(titleRes: Int, desc: String?, trailing: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 56.dp)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(titleRes),
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                color = LiteColors.text,
                fontFamily = Vazirmatn
            )
            if (desc != null) {
                Spacer(Modifier.height(2.dp))
                Text(
                    text = desc,
                    fontSize = 12.sp,
                    color = LiteColors.textSecondary,
                    fontFamily = Vazirmatn,
                    maxLines = 2
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        Text(
            text = trailing,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
            color = LiteColors.textSecondary,
            fontFamily = Vazirmatn
        )
    }
}

@Composable
private fun InfoRow(titleRes: Int, descRes: Int, trailing: String) {
    InfoRow(
        titleRes = titleRes,
        desc = stringResource(descRes),
        trailing = trailing
    )
}

// ---- Geo download row (§7.4) — all five states ----

@Composable
private fun GeoRow(
    state: GeoDownloader.State,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
    onImportGeo: (String) -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 56.dp)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.geo_title),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = LiteColors.text,
                    fontFamily = Vazirmatn
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = stringResource(R.string.geo_desc),
                    fontSize = 12.sp,
                    color = LiteColors.textSecondary,
                    fontFamily = Vazirmatn,
                    maxLines = 2
                )
                when (state) {
                    is GeoDownloader.State.Ready -> {
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = stringResource(R.string.geo_version, LiteFormat.toPersian(state.version)),
                            fontSize = 12.sp,
                            color = LiteColors.textSecondary,
                            fontFamily = Vazirmatn
                        )
                    }
                    is GeoDownloader.State.Error -> {
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = state.reason,
                            fontSize = 12.sp,
                            color = LiteColors.error,
                            fontFamily = Vazirmatn
                        )
                    }
                    else -> Unit
                }
            }
            Spacer(Modifier.width(12.dp))
            when (state) {
                is GeoDownloader.State.Missing -> {
                    GeoPillButton(labelRes = R.string.geo_download, onClick = onDownload)
                }
                is GeoDownloader.State.Downloading -> {
                    Column(horizontalAlignment = Alignment.End) {
                        Text(
                            text = LiteFormat.formatPercent(state.percent),
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            color = LiteColors.text,
                            fontFamily = Vazirmatn,
                            style = TextStyle(fontFeatureSettings = "tnum")
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = stringResource(R.string.geo_cancel),
                            fontSize = 13.sp,
                            color = LiteColors.textSecondary,
                            fontFamily = Vazirmatn,
                            modifier = Modifier.clickable(onClick = onCancel)
                        )
                    }
                }
                // 1.0.1.2 (#115): the UpdateAvailable state was never
                // emitted (no remote version is ever compared), and it
                // was also the only re-download path. Ready now offers
                // the update pill itself, so geo can be refreshed.
                is GeoDownloader.State.Ready -> {
                    Column(horizontalAlignment = Alignment.End) {
                        Text(
                            text = stringResource(R.string.geo_ready),
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = LiteColors.green,
                            fontFamily = Vazirmatn
                        )
                        Spacer(Modifier.height(8.dp))
                        GeoPillButton(labelRes = R.string.geo_update, onClick = onDownload)
                    }
                }
                is GeoDownloader.State.Error -> {
                    Column(horizontalAlignment = Alignment.End) {
                        if (state.wasReady) {
                            Text(
                                text = stringResource(R.string.geo_ready),
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = LiteColors.green,
                                fontFamily = Vazirmatn
                            )
                            Spacer(Modifier.height(8.dp))
                        }
                        GeoPillButton(labelRes = R.string.geo_retry, onClick = onDownload)
                    }
                }
            }
        }
        // Thin red progress hairline (2dp) while downloading.
        if (state is GeoDownloader.State.Downloading) {
            val fraction = (state.percent / 100f).coerceIn(0f, 1f)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 12.dp)
                    .height(2.dp)
                    .background(LiteColors.hairline)
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(fraction)
                        .height(2.dp)
                        .background(LiteColors.accent)
                )
            }
        }
        // Custom geo import (3.2.0, PattNG): pick your own files.
        if (state !is GeoDownloader.State.Downloading) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                Text(
                    text = stringResource(R.string.geo_import_geoip),
                    fontSize = 12.sp,
                    color = LiteColors.textSecondary,
                    fontFamily = Vazirmatn,
                    modifier = Modifier.clickable { onImportGeo("geoip") }
                )
                Text(
                    text = stringResource(R.string.geo_import_geosite),
                    fontSize = 12.sp,
                    color = LiteColors.textSecondary,
                    fontFamily = Vazirmatn,
                    modifier = Modifier.clickable { onImportGeo("geosite") }
                )
            }
        }
    }
}

// ---- Asset-URL rows (3.2.11, PattNG UserAssetUrlActivity) ----

/** One asset file with the URL it downloads from; tap to change the URL or download it now. */
@Composable
private fun AssetUrlRow(title: String, url: String, downloading: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 56.dp)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                color = LiteColors.text,
                fontFamily = Vazirmatn
            )
            Text(
                text = url,
                fontSize = 12.sp,
                color = LiteColors.textSecondary,
                fontFamily = Vazirmatn,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        // 1.0.6 (PattNG P76, 0a55a90f): spinner while this asset
        // downloads from its URL.
        if (downloading) {
            Spacer(Modifier.width(12.dp))
            CircularProgressIndicator(
                modifier = Modifier.size(20.dp),
                color = LiteColors.accent,
                strokeWidth = 2.dp
            )
        }
    }
}

/** The URL an asset file downloads from: save it, or save it and download the file now. */
@Composable
private fun AssetUrlDialog(
    title: String,
    initial: String,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
    onDownload: (String) -> Unit
) {
    var url by rememberSaveable { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = title,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                color = LiteColors.text,
                fontFamily = Vazirmatn
            )
        },
        text = {
            Column {
                Text(
                    text = stringResource(R.string.asset_url_desc),
                    fontSize = 12.sp,
                    color = LiteColors.textSecondary,
                    fontFamily = Vazirmatn
                )
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    singleLine = true,
                    textStyle = TextStyle(
                        fontFamily = Vazirmatn,
                        fontSize = 14.sp,
                        color = LiteColors.text,
                        textDirection = androidx.compose.ui.text.style.TextDirection.Ltr
                    ),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = LiteColors.hairlineStrong,
                        unfocusedBorderColor = LiteColors.hairline,
                        cursorColor = LiteColors.accent,
                        focusedContainerColor = Color.Transparent,
                        unfocusedContainerColor = Color.Transparent
                    ),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onDownload(url.trim()) }) {
                Text(
                    text = stringResource(R.string.asset_url_download),
                    fontSize = 14.sp,
                    color = LiteColors.accent,
                    fontFamily = Vazirmatn
                )
            }
        },
        dismissButton = {
            Row {
                TextButton(onClick = {
                    onSave(url.trim())
                    onDismiss()
                }) {
                    Text(
                        text = stringResource(R.string.server_edit_save),
                        fontSize = 14.sp,
                        color = LiteColors.textSecondary,
                        fontFamily = Vazirmatn
                    )
                }
                TextButton(onClick = onDismiss) {
                    Text(
                        text = stringResource(R.string.sub_import_cancel),
                        fontSize = 14.sp,
                        color = LiteColors.textSecondary,
                        fontFamily = Vazirmatn
                    )
                }
            }
        },
        containerColor = LiteColors.surface,
        shape = RoundedCornerShape(20.dp)
    )
}

@Composable
private fun GeoPillButton(labelRes: Int, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .height(40.dp)
            .background(Color.Transparent, CircleShape)
            .border(1.5.dp, LiteColors.hairlineStrong, CircleShape)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = stringResource(labelRes),
            fontSize = 13.sp,
            fontWeight = FontWeight.Bold,
            color = LiteColors.text,
            fontFamily = Vazirmatn,
            maxLines = 1
        )
    }
}
