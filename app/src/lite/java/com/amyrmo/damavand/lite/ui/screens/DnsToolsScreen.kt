package com.amyrmo.damavand.lite.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.amyrmo.damavand.lite.AppNotificationManager
import com.amyrmo.damavand.lite.R
import com.amyrmo.damavand.lite.ui.ConnState
import com.amyrmo.damavand.lite.ui.LiteViewModel
import com.amyrmo.damavand.lite.ui.theme.LiteColors
import com.amyrmo.damavand.lite.ui.theme.Vazirmatn

/**
 * DNS tools (Wave B, item 7): the DNS scanner + the resolver scanner.
 *
 * Both tests run end-to-end THROUGH the live tunnel's local SOCKS
 * inbound, so a result means "this resolver answers from the exit",
 * not "it answers from the phone's network". Plain resolvers are
 * probed over DNS-over-TCP (port 53); DoH over wire-format HTTPS;
 * DoT over TLS on port 853. `+local` resolvers bypass the tunnel by
 * design and are probed directly instead. Without a live tunnel the
 * screen says so and the run buttons stay disabled — there is no
 * tunnel to test through.
 */

@Composable
fun DnsToolsScreen(vm: LiteViewModel, onBack: () -> Unit) {
    val scanState by vm.dnsScanState.collectAsState()
    val connection by vm.connection.collectAsState()
    val connected = connection.state == ConnState.CONNECTED
    val running = scanState is LiteViewModel.DnsScanState.Running
    val scrollState = rememberScrollState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(horizontal = 20.dp)
    ) {
        Spacer(Modifier.height(24.dp))
        SubScreenHeader(titleRes = R.string.dns_tools_title, onBack = onBack)
        Spacer(Modifier.height(12.dp))
        Text(
            text = stringResource(R.string.dns_tools_hint),
            fontSize = 13.sp,
            color = LiteColors.textSecondary,
            fontFamily = Vazirmatn
        )
        Spacer(Modifier.height(16.dp))
        if (!connected) {
            Text(
                text = stringResource(R.string.dns_scan_no_tunnel),
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = LiteColors.amber,
                fontFamily = Vazirmatn,
                modifier = Modifier
                    .fillMaxWidth()
                    .background(LiteColors.surface2, RoundedCornerShape(12.dp))
                    .padding(horizontal = 14.dp, vertical = 12.dp)
            )
            Spacer(Modifier.height(16.dp))
        }
        DnsScanSection(
            titleRes = R.string.dns_scan_configured_title,
            descRes = R.string.dns_scan_configured_desc,
            state = scanState,
            running = running,
            enabled = connected && !running,
            onRun = { vm.runConfiguredDnsScan() },
            onCancel = { vm.cancelDnsScan() },
            onUse = { server ->
                vm.setDnsServers(server)
                AppNotificationManager.show(vm.dnsScanAppliedText())
            },
        )
        Spacer(Modifier.height(24.dp))
        DnsScanSection(
            titleRes = R.string.dns_scan_builtin_title,
            descRes = R.string.dns_scan_builtin_desc,
            state = scanState,
            running = running,
            enabled = connected && !running,
            onRun = { vm.runResolverScan() },
            onCancel = { vm.cancelDnsScan() },
            onUse = { server ->
                vm.setDnsServers(server)
                AppNotificationManager.show(vm.dnsScanAppliedText())
            },
        )
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun DnsScanSection(
    titleRes: Int,
    descRes: Int,
    state: LiteViewModel.DnsScanState,
    running: Boolean,
    enabled: Boolean,
    onRun: () -> Unit,
    onCancel: () -> Unit,
    onUse: (String) -> Unit,
) {
    val results: List<LiteViewModel.DnsProbeUi> = when (val s = state) {
        is LiteViewModel.DnsScanState.Running -> if (s.titleRes == titleRes) s.results else emptyList()
        is LiteViewModel.DnsScanState.Done -> if (s.titleRes == titleRes) s.results else emptyList()
        else -> emptyList()
    }
    val progress: Pair<Int, Int>? = when (val s = state) {
        is LiteViewModel.DnsScanState.Running -> if (s.titleRes == titleRes) s.done to s.total else null
        else -> null
    }
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = stringResource(titleRes),
            fontSize = 15.sp,
            fontWeight = FontWeight.Bold,
            color = LiteColors.text,
            fontFamily = Vazirmatn
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = stringResource(descRes),
            fontSize = 12.sp,
            color = LiteColors.textSecondary,
            fontFamily = Vazirmatn
        )
        Spacer(Modifier.height(12.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Button(
                onClick = onRun,
                enabled = enabled,
                colors = ButtonDefaults.buttonColors(
                    containerColor = LiteColors.accent,
                    contentColor = LiteColors.onAccent,
                    disabledContainerColor = LiteColors.surface2,
                    disabledContentColor = LiteColors.textMuted
                )
            ) {
                Text(text = stringResource(R.string.dns_scan_run), fontFamily = Vazirmatn)
            }
            if (running && progress != null) {
                Spacer(Modifier.width(12.dp))
                CircularProgressIndicator(
                    modifier = Modifier.size(20.dp),
                    color = LiteColors.accent,
                    strokeWidth = 2.dp
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "${progress.first} / ${progress.second}",
                    fontSize = 13.sp,
                    color = LiteColors.textSecondary,
                    fontFamily = Vazirmatn,
                    style = TextStyle(textDirection = TextDirection.Ltr)
                )
                Spacer(Modifier.width(12.dp))
                TextButton(onClick = onCancel) {
                    Text(
                        text = stringResource(R.string.dns_scan_cancel),
                        color = LiteColors.accent,
                        fontFamily = Vazirmatn
                    )
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        if (results.isEmpty() && !running) {
            Text(
                text = stringResource(R.string.dns_scan_empty),
                fontSize = 12.sp,
                color = LiteColors.textMuted,
                fontFamily = Vazirmatn
            )
        }
        results.forEach { result ->
            DnsProbeRow(result = result, onUse = { onUse(result.server) })
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun DnsProbeRow(result: LiteViewModel.DnsProbeUi, onUse: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(LiteColors.surface, RoundedCornerShape(12.dp))
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = result.server,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = LiteColors.text,
                fontFamily = Vazirmatn,
                style = TextStyle(textDirection = TextDirection.Ltr)
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = result.transport + " · " + stringResource(
                    if (result.viaTunnel) R.string.dns_scan_via_tunnel else R.string.dns_scan_direct
                ),
                fontSize = 11.sp,
                color = LiteColors.textSecondary,
                fontFamily = Vazirmatn
            )
        }
        Spacer(Modifier.width(8.dp))
        Text(
            text = if (result.ok) "${result.latencyMs} ms"
            else result.detail,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            color = if (result.ok) LiteColors.green else LiteColors.error,
            fontFamily = Vazirmatn,
            style = TextStyle(textDirection = TextDirection.Ltr)
        )
        if (result.ok) {
            Spacer(Modifier.width(4.dp))
            TextButton(onClick = onUse) {
                Text(
                    text = stringResource(R.string.dns_scan_use),
                    color = LiteColors.accent,
                    fontFamily = Vazirmatn
                )
            }
        }
    }
}
