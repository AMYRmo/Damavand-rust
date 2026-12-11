package com.amyrmo.damavand.lite.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.amyrmo.damavand.lite.R
import com.amyrmo.damavand.lite.ui.ConnState
import com.amyrmo.damavand.lite.ui.ConnectionUiState
import com.amyrmo.damavand.lite.ui.DnsLeakState
import com.amyrmo.damavand.lite.ui.DnsLeakVerdict
import com.amyrmo.damavand.lite.ui.LiteViewModel
import com.amyrmo.damavand.lite.ui.SpeedTestPhase
import com.amyrmo.damavand.lite.ui.SpeedTestState
import com.amyrmo.damavand.lite.ui.theme.LiteColors
import com.amyrmo.damavand.lite.ui.theme.LiteFormat
import com.amyrmo.damavand.lite.ui.theme.Vazirmatn

/**
 * Connection details (Wave B, item 9): the exit IP / location / ISP
 * the home pill only summarises, plus the two diagnostics that did
 * not exist before — an in-tunnel speed test and a DNS leak check.
 * Reached from the Stats tab. Both diagnostics are user-initiated
 * and only run while the tunnel is up; when disconnected the screen
 * says so instead of measuring the phone's direct internet.
 */
@Composable
fun ConnectionDetailsScreen(vm: LiteViewModel, connection: ConnectionUiState, onBack: () -> Unit) {
    val speedTest by vm.speedTest.collectAsState()
    val dnsLeak by vm.dnsLeak.collectAsState()
    val connected = connection.state == ConnState.CONNECTED
    val scrollState = rememberScrollState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(horizontal = 20.dp)
    ) {
        Spacer(Modifier.height(24.dp))
        SubScreenHeader(titleRes = R.string.conn_details_title, onBack = onBack)
        Spacer(Modifier.height(16.dp))

        if (!connected) {
            Text(
                text = stringResource(R.string.conn_details_not_connected),
                fontSize = 13.sp,
                color = LiteColors.textSecondary,
                fontFamily = Vazirmatn
            )
            Spacer(Modifier.height(16.dp))
        }

        // ---- exit IP / location / ISP ----
        DetailCard {
            Text(
                text = stringResource(R.string.conn_details_ip_title),
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                color = LiteColors.text,
                fontFamily = Vazirmatn
            )
            Spacer(Modifier.height(12.dp))
            DetailRow(
                label = stringResource(R.string.conn_details_ip),
                value = connection.ip.ifBlank { stringResource(R.string.conn_details_unknown) }
            )
            DetailRow(
                label = stringResource(R.string.conn_details_location),
                value = connection.location.ifBlank { stringResource(R.string.conn_details_unknown) }
            )
            DetailRow(
                label = stringResource(R.string.conn_details_isp),
                value = connection.isp.ifBlank { stringResource(R.string.conn_details_unknown) }
            )
            DetailRow(
                label = stringResource(R.string.conn_details_server),
                value = connection.connectedProfileName
                    ?: stringResource(R.string.conn_details_unknown)
            )
            Spacer(Modifier.height(12.dp))
            // Re-fetch the exit data (the home pill's refresh).
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(40.dp)
                    .alpha(if (connected) 1f else 0.5f)
                    .background(Color.Transparent, CircleShape)
                    .border(1.dp, LiteColors.hairlineStrong, CircleShape)
                    .clickable(enabled = connected) { vm.refreshLocation() },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = stringResource(R.string.cd_refresh),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    color = LiteColors.text,
                    fontFamily = Vazirmatn
                )
            }
        }

        Spacer(Modifier.height(12.dp))

        // ---- speed test (in-tunnel only) ----
        DetailCard {
            Text(
                text = stringResource(R.string.speed_test_title),
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                color = LiteColors.text,
                fontFamily = Vazirmatn
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = stringResource(R.string.speed_test_desc),
                fontSize = 12.sp,
                color = LiteColors.textSecondary,
                fontFamily = Vazirmatn
            )
            Spacer(Modifier.height(12.dp))
            val running = speedTest is SpeedTestState.Running
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .alpha(if (connected) 1f else 0.5f)
                    .background(
                        if (running) Color.Transparent else LiteColors.accent,
                        CircleShape
                    )
                    .border(
                        1.5.dp,
                        if (running) LiteColors.hairlineStrong else Color.Transparent,
                        CircleShape
                    )
                    .clickable(enabled = connected) {
                        if (running) vm.cancelSpeedTest() else vm.runSpeedTest()
                    },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = stringResource(
                        if (running) R.string.cancel_test else R.string.speed_test_start
                    ),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (running) LiteColors.text else LiteColors.onAccent,
                    fontFamily = Vazirmatn
                )
            }
            Spacer(Modifier.height(12.dp))
            when (val st = speedTest) {
                is SpeedTestState.Running -> {
                    Text(
                        text = stringResource(
                            when (st.phase) {
                                SpeedTestPhase.LATENCY -> R.string.speed_test_phase_latency
                                SpeedTestPhase.DOWNLOAD -> R.string.speed_test_phase_down
                                SpeedTestPhase.UPLOAD -> R.string.speed_test_phase_up
                            }
                        ),
                        fontSize = 13.sp,
                        color = LiteColors.textSecondary,
                        fontFamily = Vazirmatn
                    )
                    Spacer(Modifier.height(8.dp))
                    DetailRow(
                        label = stringResource(R.string.speed_test_down),
                        value = LiteFormat.formatSpeed(st.downBytesPerSec)
                    )
                    DetailRow(
                        label = stringResource(R.string.speed_test_up),
                        value = LiteFormat.formatSpeed(st.upBytesPerSec)
                    )
                }
                is SpeedTestState.Done -> {
                    DetailRow(
                        label = stringResource(R.string.speed_test_down),
                        value = LiteFormat.formatSpeed(st.downBytesPerSec)
                    )
                    DetailRow(
                        label = stringResource(R.string.speed_test_up),
                        value = if (st.upBytesPerSec >= 0) LiteFormat.formatSpeed(st.upBytesPerSec) else "—"
                    )
                    DetailRow(
                        label = stringResource(R.string.speed_test_ping),
                        value = if (st.pingMs >= 0) LiteFormat.formatPing(st.pingMs) else "—"
                    )
                }
                is SpeedTestState.Failed -> {
                    Text(
                        text = stringResource(R.string.speed_test_failed),
                        fontSize = 13.sp,
                        color = LiteColors.error,
                        fontFamily = Vazirmatn
                    )
                }
                is SpeedTestState.Idle -> {
                    if (!connected) {
                        Text(
                            text = stringResource(R.string.speed_test_no_tunnel),
                            fontSize = 12.sp,
                            color = LiteColors.textMuted,
                            fontFamily = Vazirmatn
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(12.dp))

        // ---- DNS leak check ----
        DetailCard {
            Text(
                text = stringResource(R.string.dns_leak_title),
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                color = LiteColors.text,
                fontFamily = Vazirmatn
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = stringResource(R.string.dns_leak_desc),
                fontSize = 12.sp,
                color = LiteColors.textSecondary,
                fontFamily = Vazirmatn
            )
            Spacer(Modifier.height(12.dp))
            val leakRunning = dnsLeak is DnsLeakState.Running
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .alpha(if (connected) 1f else 0.5f)
                    .background(
                        if (leakRunning) Color.Transparent else LiteColors.accent,
                        CircleShape
                    )
                    .border(
                        1.5.dp,
                        if (leakRunning) LiteColors.hairlineStrong else Color.Transparent,
                        CircleShape
                    )
                    .clickable(enabled = connected && !leakRunning) { vm.runDnsLeakCheck() },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = stringResource(
                        if (leakRunning) R.string.dns_leak_running else R.string.dns_leak_run
                    ),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (leakRunning) LiteColors.text else LiteColors.onAccent,
                    fontFamily = Vazirmatn
                )
            }
            Spacer(Modifier.height(12.dp))
            when (val dl = dnsLeak) {
                is DnsLeakState.Done -> {
                    DetailRow(
                        label = stringResource(R.string.dns_leak_exit_ip),
                        value = dl.exitIp.ifBlank { stringResource(R.string.conn_details_unknown) }
                    )
                    DetailRow(
                        label = stringResource(R.string.dns_leak_tunnel_dns),
                        value = dl.tunnelResolverIp ?: stringResource(R.string.conn_details_unknown)
                    )
                    DetailRow(
                        label = stringResource(R.string.dns_leak_system_dns),
                        value = dl.systemResolverIp ?: stringResource(R.string.conn_details_unknown)
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = stringResource(
                            when (dl.verdict) {
                                DnsLeakVerdict.NO_LEAK -> R.string.dns_leak_ok
                                DnsLeakVerdict.LEAK -> R.string.dns_leak_found
                                DnsLeakVerdict.UNKNOWN -> R.string.dns_leak_unknown
                            }
                        ),
                        fontSize = 13.sp,
                        color = if (dl.verdict == DnsLeakVerdict.LEAK) LiteColors.error else LiteColors.text,
                        fontFamily = Vazirmatn
                    )
                }
                is DnsLeakState.Failed -> {
                    Text(
                        text = stringResource(R.string.dns_leak_failed),
                        fontSize = 13.sp,
                        color = LiteColors.error,
                        fontFamily = Vazirmatn
                    )
                }
                is DnsLeakState.Running -> {
                    Text(
                        text = stringResource(R.string.dns_leak_running),
                        fontSize = 13.sp,
                        color = LiteColors.textSecondary,
                        fontFamily = Vazirmatn
                    )
                }
                is DnsLeakState.Idle -> {
                    Text(
                        text = stringResource(R.string.dns_leak_unchecked),
                        fontSize = 12.sp,
                        color = LiteColors.textMuted,
                        fontFamily = Vazirmatn
                    )
                }
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}

/** A surface card, same shape as the Stats tab cards. */
@Composable
private fun DetailCard(content: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(LiteColors.surface, RoundedCornerShape(20.dp))
            .border(1.dp, LiteColors.hairline, RoundedCornerShape(20.dp))
            .padding(16.dp)
    ) {
        content()
    }
}

/** One label/value row. */
@Composable
private fun DetailRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            fontSize = 13.sp,
            color = LiteColors.textSecondary,
            fontFamily = Vazirmatn,
            modifier = Modifier.weight(1f)
        )
        Text(
            text = value,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            color = LiteColors.text,
            fontFamily = Vazirmatn,
            style = TextStyle(fontFeatureSettings = "tnum")
        )
    }
    Spacer(Modifier.height(8.dp))
}
