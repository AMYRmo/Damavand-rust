package com.amyrmo.damavand.lite.ui.screens

import android.graphics.PathMeasure
import android.provider.Settings
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.asAndroidPath
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.amyrmo.damavand.lite.AutoSelectIds
import com.amyrmo.damavand.lite.Chain
import com.amyrmo.damavand.lite.Profile
import com.amyrmo.damavand.lite.R
import com.amyrmo.damavand.lite.ui.ConnState
import com.amyrmo.damavand.lite.ui.ConnectionUiState
import com.amyrmo.damavand.lite.ui.LiteViewModel
import com.amyrmo.damavand.lite.ui.components.FlagBadge
import com.amyrmo.damavand.lite.ui.theme.LiteColors
import com.amyrmo.damavand.lite.ui.theme.LiteFormat
import com.amyrmo.damavand.lite.ui.theme.Vazirmatn

/**
 * 1.0.24 (Peak home): faithful port of design 3 «قلهٔ لمسی — The Peak»
 * from the connect-button mockups Amir picked on 2026-12-09: the mountain
 * itself IS the connect button. Tap it and a contour line draws up the
 * slope while the altitude counter inside the mountain climbs 0 → 5,610 m
 * (Damavand's summit); a red summit dot lights only when connected.
 * Tap again — while connecting or connected — and it disconnects at once.
 *
 * Deliberately NOT here, exactly like the mock: no separate disconnect
 * button, no fastest-server button, no state line — altitude lives only
 * inside the mountain. Below it sit the stats card (ping / download /
 * upload + session time / volume) and ONE server card; tapping the card
 * cycles to the next server in list order (Auto — «خودکار · همه» — is
 * the last stop) and, while connected, reconnects to it live.
 * The numbers are the real VPN stats, not the mock's demo values.
 * The Auto card (pin sheet) and the subscription strip are Summit's;
 * Peak keeps the mock's minimal surface, so they are not duplicated here.
 *
 * Geometry is the mock's two-peak outline (viewBox 320×235),
 * rebuilt clean in 1.0.27: an inset silhouette, a lighter
 * right-face facet, a snowcap that hugs the summit, the red ridge
 * as two thin strokes (the Damavand wordmark's red V), the contour
 * line across the mid-slope and the summit dot.
 */
@Composable
fun PeakHomeScreen(
    vm: LiteViewModel,
    connection: ConnectionUiState,
    profiles: List<Profile>,
    selectedId: String?,
    onConnectRequest: () -> Unit,
    onGoToServers: () -> Unit,
    scrollState: ScrollState
) {
    // Same active-profile resolution as SummitHomeScreen: a selected
    // chain shows its EXIT member, an Auto shows its live member.
    val chains by vm.chains.collectAsState()
    val selectedChain = selectedId?.takeIf { it.startsWith("chain:") }
        ?.removePrefix("chain:")
        ?.let { id -> chains.firstOrNull { it.id == id } }
    val chainMembers = selectedChain?.memberIds?.mapNotNull { id ->
        profiles.firstOrNull { it.id == id }
    } ?: emptyList()
    val selectedAutoId = selectedId?.takeIf { AutoSelectIds.isAuto(it) }
    val autoSession by vm.autoSession.collectAsState(initial = null)
    val autoGroupKey = selectedAutoId?.let { AutoSelectIds.groupKeyOf(it) }
    val autoMembers = autoGroupKey?.let { vm.profilesForGroup(it) } ?: emptyList()
    val autoLive = autoSession?.takeIf { it.profileId == selectedAutoId }
    val profile = if (selectedChain != null) {
        chainMembers.lastOrNull()
    } else if (selectedAutoId != null) {
        // 1.0.20: no first-member fallback — until the core reports
        // a live pick, there is no exit to show.
        autoLive?.selectedProfileId?.let { id -> profiles.firstOrNull { it.id == id } }
    } else {
        // 1.0.4 (C-3): no fallback to the first profile — a stale
        // selection must show the empty card, not a server the user
        // never picked.
        profiles.firstOrNull { it.id == selectedId }
    }
    var showAutoSheet by rememberSaveable { mutableStateOf(false) }
    // 1.0.20: switching profiles hides the sheet but left the flag
    // true, so picking any Auto again reopened it without a tap.
    LaunchedEffect(selectedAutoId) { showAutoSheet = false }

    // One entrance on load: short fade + rise (≤ 8px), no stagger.
    var entered by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { entered = true }
    val enterAlpha by animateFloatAsState(
        targetValue = if (entered) 1f else 0f,
        animationSpec = tween(300), label = "peak-enter-alpha"
    )
    val enterOffset by animateFloatAsState(
        targetValue = if (entered) 0f else 8f,
        animationSpec = tween(300), label = "peak-enter-offset"
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(horizontal = 20.dp)
            .graphicsLayer {
                alpha = enterAlpha
                translationY = enterOffset
            },
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Spacer(Modifier.height(24.dp))
        PeakMountain(
            vm = vm,
            connection = connection,
            profile = profile,
            onConnectRequest = onConnectRequest
        )
        Spacer(Modifier.height(16.dp))
        PeakStatsCard(connection = connection)
        Spacer(Modifier.height(12.dp))
        PeakServerCard(
            profile = profile,
            connected = connection.state == ConnState.CONNECTED,
            selectedAutoId = selectedAutoId,
            autoLiveProfile = autoLive?.selectedProfileId?.let { id ->
                profiles.firstOrNull { it.id == id }
            },
            groupLabel = autoGroupKey?.let { vm.groupLabel(it) },
            profiles = profiles,
            // 1.0.28 (audit-1027 #265): the live connection's country
            // is the one populated flag source — Profile.countryCode
            // is never set at import, so the card falls back to it.
            connectionCountryCode = connection.countryCode,
            // 1.0.28 (audit-1027 #267): the selected chain, so the
            // card shows its name/members like Summit does.
            chain = selectedChain,
            chainMembers = chainMembers,
            onCycle = {
                if (profiles.isEmpty()) return@PeakServerCard
                // 1.0.28 (audit-1027 #267): a selected chain has no
                // stop in the cycle — cycling would silently drop
                // the chain:… selection and reconnect to one member.
                // Route the tap to Servers instead; the chain stays.
                if (selectedChain != null) {
                    onGoToServers()
                    return@PeakServerCard
                }
                // Cycle order: every profile in list order, then Auto
                // («خودکار · همه») as the last stop, then back to the
                // first profile. The current stop is the resolved
                // profile (a chain's exit member, or an Auto's live
                // member when one is picked).
                val currentId = when {
                    selectedAutoId != null -> AutoSelectIds.ALL
                    else -> profile?.id
                }
                val currentIndex = profiles.indexOfFirst { it.id == currentId }
                val nextIndex = if (currentIndex < 0) 0
                else (currentIndex + 1) % (profiles.size + 1)
                val connected = connection.state == ConnState.CONNECTED
                if (nextIndex == profiles.size) {
                    if (connected) vm.connectToAuto(AutoSelectIds.ALL)
                    else vm.selectAuto(AutoSelectIds.ALL)
                } else {
                    val next = profiles[nextIndex]
                    // connectTo restarts the live tunnel on the new
                    // server (the service's stop-and-start); connect()
                    // would refuse while CONNECTED, so it is not used.
                    if (connected) vm.connectTo(next) else vm.selectProfile(next.id)
                }
            },
            onGoToServers = onGoToServers
        )
        // 3.2.8 (Auto): the Auto card is a control surface with the
        // pin sheet, not just a display — it stays under the server
        // card whenever an Auto is selected, like on Summit.
        if (selectedAutoId != null && autoGroupKey != null) {
            Spacer(Modifier.height(12.dp))
            AutoSelectCard(
                groupLabel = vm.groupLabel(autoGroupKey),
                memberCount = autoMembers.count { !it.isAether && it.proto != "custom" },
                active = true,
                live = autoLive,
                memberName = { id -> profiles.firstOrNull { it.id == id }?.name },
                onSelect = onGoToServers,
                onConnect = {
                    vm.selectAuto(selectedAutoId)
                    onConnectRequest()
                },
                onDetails = { showAutoSheet = true },
                connected = connection.state == ConnState.CONNECTED,
                connecting = connection.state == ConnState.CONNECTING
            )
        }
        if (showAutoSheet && selectedAutoId != null && autoGroupKey != null) {
            AutoSelectSheet(
                groupLabel = vm.groupLabel(autoGroupKey),
                members = autoMembers,
                live = autoLive,
                onDismiss = { showAutoSheet = false },
                onPin = { tag -> vm.pinAutoMember(tag) },
                onUnpin = { vm.unpinAutoMember() }
            )
        }
        if (connection.state == ConnState.ERROR) {
            Spacer(Modifier.height(12.dp))
            Text(
                text = connection.detail.ifBlank { stringResource(R.string.err_generic) },
                fontSize = 12.sp,
                color = LiteColors.error,
                fontFamily = Vazirmatn,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )
        }
        Spacer(Modifier.height(24.dp))
    }
}

// ---- The mountain button ----

/** Damavand's summit altitude, metres — the climb's 100%. */
private const val PEAK_ALTITUDE_M = 5610

/** Mountain geometry, rebuilt clean in 1.0.27: the mock's SVG (the
 *  same two-peak outline) rendered crude at full phone size — the
 *  red ridge was a fat flame, the snowcap a bowtie, the slope shade
 *  a lightning bolt. Same concept, clean shapes: an inset silhouette
 *  that never touches the card edges, a lighter right-face facet, a
 *  cap that hugs the summit, the red ridge as two thin strokes (the
 *  Damavand V, never a filled triangle), and the contour across the
 *  mid-slope, clear of the altitude text. */
private val peakSilhouette = Path().apply {
    moveTo(14f, 222f)
    lineTo(104f, 78f)
    lineTo(140f, 118f)
    lineTo(182f, 42f)
    lineTo(306f, 222f)
    close()
}
/** Lit face: the main peak's right slope, one clean triangle. */
private val peakLitFacet = Path().apply {
    moveTo(182f, 42f)
    lineTo(306f, 222f)
    lineTo(214f, 222f)
    close()
}
/** Snowcap: hugs the summit with a zigzag lower edge. Its outer
 *  points sit on the slopes — (196, 62) on the right, (173, 61)
 *  on the left — so the cap never spills off the mountain. */
private val peakSnowcap = Path().apply {
    moveTo(182f, 42f)
    lineTo(196f, 62f)
    lineTo(190f, 67f)
    lineTo(185f, 60f)
    lineTo(178f, 67f)
    lineTo(173f, 61f)
    close()
}
/** The red ridge (Damavand V): two thin strokes from the summit
 *  down to y=180 — a clean open V on the upper mountain, clear of
 *  the altitude text. Drawn STROKED, never filled — a filled
 *  triangle here is what made the 1.0.26 ridge a fat flame. */
private val peakRedRidge = Path().apply {
    moveTo(140f, 180f)
    lineTo(182f, 42f)
    lineTo(224f, 180f)
}
/** The climb contour: one gentle curve across the mid-slope
 *  (y 134–156), well above the altitude text at the bottom. */
private val peakContour = Path().apply {
    moveTo(70f, 150f)
    cubicTo(120f, 134f, 180f, 156f, 244f, 142f)
}
private val peakContourLength: Float by lazy {
    PathMeasure(peakContour.asAndroidPath(), false).length
}

@Composable
private fun PeakMountain(
    vm: LiteViewModel,
    connection: ConnectionUiState,
    profile: Profile?,
    onConnectRequest: () -> Unit
) {
    val state = connection.state
    val haptics = LocalHapticFeedback.current
    val context = LocalContext.current
    val reduceMotion = remember {
        Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f
        ) == 0f
    }

    // The climb: 0 → 90% over ~1.7 s while connecting (only CONNECTED
    // is 100% — same rule as Summit's ring, so a slow connect never
    // parks at "summit" before the tunnel is up).
    val climbAnim = remember { Animatable(0f) }
    LaunchedEffect(state) {
        when (state) {
            ConnState.CONNECTING -> {
                climbAnim.snapTo(0f)
                if (reduceMotion) climbAnim.snapTo(0.9f)
                else climbAnim.animateTo(
                    0.9f,
                    animationSpec = tween(1700, easing = FastOutSlowInEasing)
                )
            }
            ConnState.CONNECTED -> {
                if (reduceMotion) climbAnim.snapTo(1f)
                else climbAnim.animateTo(1f, animationSpec = tween(300))
            }
            else -> climbAnim.snapTo(0f)
        }
    }
    val climb = climbAnim.value
    val altitudeM = (PEAK_ALTITUDE_M * climb).toInt().coerceIn(0, PEAK_ALTITUDE_M)

    // The summit dot lights only when connected (300 ms fade).
    val dotAlpha by animateFloatAsState(
        targetValue = if (state == ConnState.CONNECTED) 1f else 0f,
        animationSpec = tween(300), label = "peak-dot"
    )

    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val pressScale by animateFloatAsState(
        targetValue = if (pressed) 0.97f else 1f,
        animationSpec = tween(120), label = "peak-press"
    )

    val buttonLabel = stringResource(
        when (state) {
            ConnState.CONNECTING -> R.string.action_cancel
            ConnState.CONNECTED -> R.string.action_disconnect
            else -> R.string.action_connect
        }
    )
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(320f / 235f)
            .graphicsLayer {
                scaleX = pressScale
                scaleY = pressScale
            }
            .clip(RoundedCornerShape(28.dp))
            .background(LiteColors.surface)
            .border(1.dp, LiteColors.hairline, RoundedCornerShape(28.dp))
            .semantics { contentDescription = buttonLabel }
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                role = Role.Button,
                onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    if (state == ConnState.CONNECTED || state == ConnState.CONNECTING) vm.disconnect()
                    else onConnectRequest()
                }
            )
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            // The mock's viewBox is 320×235 and the button keeps that
            // aspect ratio, so one uniform scale maps SVG → canvas.
            // 1.0.26: the pivot MUST be the origin — the default
            // (canvas centre) pushed the whole mountain off-screen,
            // so the card rendered as an empty slab (1.0.24/1.0.25).
            val s = size.width / 320f
            scale(s, s, pivot = Offset.Zero) {
                // 1.0.26: the mock's near-black fills are invisible
                // on the dark card (surface ≈ the silhouette), so
                // the mountain reads through the theme greys: a
                // mid-grey body, a lighter lit slope, white snowcap.
                drawPath(peakSilhouette, LiteColors.textMuted)
                drawPath(peakLitFacet, LiteColors.textSecondary)
                drawPath(peakSnowcap, Color(0xFFE8EDF2))
                // 1.0.27: the ridge is a STROKE (two thin lines),
                // not a fill — width 3.5 in viewBox units.
                drawPath(
                    path = peakRedRidge,
                    color = LiteColors.accent.copy(alpha = 0.92f),
                    style = Stroke(width = 3.5f, cap = StrokeCap.Round, join = StrokeJoin.Round)
                )
                // Contour: dash trick — phase = len × (1 − progress)
                // reveals the first progress fraction of the line.
                if (climb > 0f) {
                    val len = peakContourLength
                    drawPath(
                        path = peakContour,
                        color = LiteColors.textSecondary,
                        style = Stroke(
                            width = 1.6f,
                            pathEffect = PathEffect.dashPathEffect(
                                floatArrayOf(len, len),
                                len * (1f - climb)
                            )
                        )
                    )
                }
                if (dotAlpha > 0.01f) {
                    drawCircle(
                        color = LiteColors.accent.copy(alpha = dotAlpha),
                        radius = 6f,
                        center = Offset(182f, 42f)
                    )
                    drawCircle(
                        color = Color.White.copy(alpha = dotAlpha),
                        radius = 6f,
                        center = Offset(182f, 42f),
                        style = Stroke(width = 2f)
                    )
                }
            }
        }
        // Altitude overlay, bottom-centre inside the mountain.
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 14.dp)
        ) {
            Row(verticalAlignment = Alignment.Bottom) {
                Text(
                    text = formatAltitude(altitudeM),
                    fontSize = 30.sp,
                    fontWeight = FontWeight.ExtraBold,
                    color = LiteColors.text,
                    fontFamily = Vazirmatn,
                    style = TextStyle(fontFeatureSettings = "tnum"),
                    maxLines = 1
                )
                Text(
                    text = stringResource(R.string.peak_meter),
                    fontSize = 12.sp,
                    color = LiteColors.textSecondary,
                    fontFamily = Vazirmatn,
                    modifier = Modifier.padding(bottom = 5.dp, start = 4.dp)
                )
            }
            Spacer(Modifier.height(2.dp))
            val caption: String
            val captionBold: Boolean
            when (state) {
                ConnState.DISCONNECTED, ConnState.ERROR -> {
                    caption = stringResource(R.string.peak_tap_to_climb)
                    captionBold = false
                }
                ConnState.CONNECTING -> {
                    caption = stringResource(R.string.peak_climbing)
                    captionBold = false
                }
                ConnState.CONNECTED -> {
                    val serverName = profile?.name.orEmpty()
                    caption = if (serverName.isBlank()) {
                        stringResource(R.string.peak_summited)
                    } else {
                        stringResource(R.string.peak_summited_from, serverName)
                    }
                    captionBold = true
                }
            }
            Text(
                text = caption,
                fontSize = 12.sp,
                fontWeight = if (captionBold) FontWeight.Bold else FontWeight.SemiBold,
                color = if (captionBold) LiteColors.text else LiteColors.textMuted,
                fontFamily = Vazirmatn,
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 16.dp)
            )
        }
    }
}

/** Altitude with a thousands separator: «۵٬۶۱۰» / "5,610". */
private fun formatAltitude(meters: Int): String {
    return if (LiteFormat.persianDigits) {
        val s = meters.toString()
        val grouped = buildString {
            for (i in s.indices) {
                if (i > 0 && (s.length - i) % 3 == 0) append('٬')
                append(s[i])
            }
        }
        LiteFormat.toPersian(grouped)
    } else {
        String.format(java.util.Locale.US, "%,d", meters)
    }
}

// ---- Stats card (mock §stats) ----

@Composable
private fun PeakStatsCard(connection: ConnectionUiState) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(LiteColors.surface)
            .border(1.dp, LiteColors.hairline, RoundedCornerShape(20.dp))
            .padding(horizontal = 15.dp, vertical = 13.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val live = connection.state == ConnState.CONNECTED
            PeakStatCell(
                labelRes = R.string.stat_ping,
                value = if (connection.pingMs > 0) LiteFormat.toPersian(connection.pingMs.toString()) else "—",
                unit = if (connection.pingMs > 0) "ms" else null,
                valueMuted = connection.pingMs <= 0,
                modifier = Modifier.weight(1f)
            )
            PeakStatDivider()
            val (downValue, downUnit) = LiteFormat.formatRate(if (live) connection.downSpeed else 0L)
            PeakStatCell(
                labelRes = R.string.stat_download,
                value = LiteFormat.toPersian(downValue),
                unit = downUnit,
                modifier = Modifier.weight(1f)
            )
            PeakStatDivider()
            val (upValue, upUnit) = LiteFormat.formatRate(if (live) connection.upSpeed else 0L)
            PeakStatCell(
                labelRes = R.string.stat_upload,
                value = LiteFormat.toPersian(upValue),
                unit = upUnit,
                modifier = Modifier.weight(1f)
            )
        }
        Spacer(Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(
                    R.string.peak_session_line,
                    LiteFormat.toPersian(LiteFormat.formatElapsed(connection.elapsedSeconds))
                ),
                fontSize = 12.sp,
                color = LiteColors.textSecondary,
                fontFamily = Vazirmatn,
                maxLines = 1
            )
            Text(
                text = stringResource(
                    R.string.peak_session_volume,
                    LiteFormat.formatVolume(connection.totalDown + connection.totalUp)
                ),
                fontSize = 12.sp,
                color = LiteColors.textSecondary,
                fontFamily = Vazirmatn,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun PeakStatCell(
    labelRes: Int,
    value: String,
    unit: String?,
    modifier: Modifier = Modifier,
    valueMuted: Boolean = false
) {
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = stringResource(labelRes),
            fontSize = 11.sp,
            color = LiteColors.textMuted,
            fontFamily = Vazirmatn
        )
        Spacer(Modifier.height(4.dp))
        Row(verticalAlignment = Alignment.Bottom) {
            Text(
                text = value,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                color = if (valueMuted) LiteColors.textMuted else LiteColors.text,
                fontFamily = Vazirmatn,
                style = TextStyle(fontFeatureSettings = "tnum"),
                maxLines = 1
            )
            if (!unit.isNullOrBlank()) {
                Spacer(Modifier.width(2.dp))
                Text(
                    text = unit,
                    fontSize = 11.sp,
                    color = LiteColors.textSecondary,
                    fontFamily = Vazirmatn,
                    modifier = Modifier.padding(bottom = 2.dp),
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
private fun PeakStatDivider() {
    Box(
        modifier = Modifier
            .width(1.dp)
            .height(32.dp)
            .background(LiteColors.hairline)
    )
}

// ---- Server card: one card, tap cycles to the next server ----

@Composable
private fun PeakServerCard(
    profile: Profile?,
    connected: Boolean,
    selectedAutoId: String?,
    autoLiveProfile: Profile?,
    groupLabel: String?,
    profiles: List<Profile>,
    connectionCountryCode: String = "",
    chain: Chain? = null,
    chainMembers: List<Profile> = emptyList(),
    onCycle: () -> Unit,
    onGoToServers: () -> Unit
) {
    val haptics = LocalHapticFeedback.current
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val pressScale by animateFloatAsState(
        targetValue = if (pressed) 0.97f else 1f,
        animationSpec = tween(120), label = "peak-card-press"
    )
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 52.dp)
            .graphicsLayer {
                scaleX = pressScale
                scaleY = pressScale
            }
            .clip(RoundedCornerShape(20.dp))
            .background(LiteColors.surface)
            .border(1.dp, LiteColors.hairline, RoundedCornerShape(20.dp))
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                role = Role.Button,
                onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    if (profiles.isEmpty()) onGoToServers() else onCycle()
                }
            )
            .padding(horizontal = 15.dp, vertical = 10.dp),
        contentAlignment = Alignment.CenterStart
    ) {
        if (profile == null && selectedAutoId == null) {
            // 1.0.4 (C-3): the empty card — no server picked yet.
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = stringResource(R.string.home_empty_title),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = LiteColors.text,
                    fontFamily = Vazirmatn
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.home_empty_body),
                    fontSize = 12.sp,
                    color = LiteColors.textSecondary,
                    fontFamily = Vazirmatn
                )
            }
        } else if (selectedAutoId != null) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // 1.0.28 (audit-1027 #265): the live member's own
                // countryCode is blank (never set at import) — fall
                // back to the live connection's country.
                FlagBadge(
                    countryCode = autoLiveProfile?.countryCode?.takeIf { it.isNotBlank() }
                        ?: connectionCountryCode,
                    size = 28.dp
                )
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.auto_card_title, groupLabel ?: ""),
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = LiteColors.text,
                        fontFamily = Vazirmatn,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = autoLiveProfile?.name
                            ?: stringResource(R.string.peak_auto_detail),
                        fontSize = 11.5.sp,
                        color = LiteColors.textSecondary,
                        fontFamily = Vazirmatn,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(Modifier.width(12.dp))
                // 1.0.26: while the tunnel is up the card shows the
                // connection state, not the member's last ping result
                // — a failed probe (DPI resets probes while traffic
                // flows) must never read as a failed server next to
                // the Auto card's "Connected".
                if (connected) PeakConnectedText()
                else PeakPingText(profile = autoLiveProfile)
            }
        } else if (chain != null && profile != null) {
            // 1.0.28 (audit-1027 #267): a selected chain — name +
            // members (entry → exit, right to left), as Summit shows
            // it; the flag/ping are the exit member's. Tapping the
            // card routes to Servers (see onCycle), never cycles.
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                FlagBadge(
                    countryCode = profile.countryCode.takeIf { it.isNotBlank() }
                        ?: connectionCountryCode,
                    size = 28.dp
                )
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = chain.name,
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = LiteColors.text,
                        fontFamily = Vazirmatn,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.height(2.dp))
                    val members = buildString {
                        append(stringResource(R.string.chain_members, LiteFormat.toPersian(chainMembers.size.toString())))
                        append(" — ")
                        append(chainMembers.joinToString(" ← ") { it.name })
                    }
                    Text(
                        text = members,
                        fontSize = 11.5.sp,
                        color = LiteColors.textSecondary,
                        fontFamily = Vazirmatn,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(Modifier.width(12.dp))
                if (connected) PeakConnectedText()
                else PeakPingText(profile = profile)
            }
        } else if (profile != null) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // 1.0.28 (audit-1027 #265): same fallback as the Auto
                // branch above.
                FlagBadge(
                    countryCode = profile.countryCode.takeIf { it.isNotBlank() }
                        ?: connectionCountryCode,
                    size = 28.dp
                )
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = profile.name,
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = LiteColors.text,
                        fontFamily = Vazirmatn,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.height(2.dp))
                    // 1.0.28 (audit-1027 one-liner): Aether/custom
                    // profiles have no address/port — "AETHER · :0"
                    // reads as a broken server, so omit that part.
                    val addressPart = if (profile.address.isBlank() || profile.port == 0) ""
                    else " · ${profile.address}:${profile.port}"
                    Text(
                        text = "${profile.proto.uppercase()}$addressPart",
                        fontSize = 11.5.sp,
                        color = LiteColors.textSecondary,
                        fontFamily = Vazirmatn,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(Modifier.width(12.dp))
                // 1.0.26: same rule as the Auto branch above — while
                // connected, the live state wins over a stale ping.
                if (connected) PeakConnectedText()
                else PeakPingText(profile = profile)
            }
        }
    }
}

/** "Connected" in green — the server card's right side while the
 *  tunnel is up (1.0.26). */
@Composable
private fun PeakConnectedText() {
    Text(
        text = stringResource(R.string.status_connected),
        fontSize = 12.5.sp,
        fontWeight = FontWeight.Bold,
        color = LiteColors.green,
        fontFamily = Vazirmatn,
        maxLines = 1
    )
}

/** Ping text, same colour rule as Summit's PingChip (1.0.7 U-14). */
@Composable
private fun PeakPingText(profile: Profile?) {
    val (text, color) = when {
        profile == null || profile.lastTestedAt == 0L -> "—" to LiteColors.textMuted
        profile.lastPingMs < 0 -> stringResource(R.string.ping_failed) to LiteColors.error
        else -> LiteFormat.formatPing(profile.lastPingMs) to when (LiteFormat.pingLevel(profile.lastPingMs)) {
            0 -> LiteColors.green
            1 -> LiteColors.textSecondary
            else -> LiteColors.error
        }
    }
    Text(
        text = text,
        fontSize = 12.5.sp,
        fontWeight = FontWeight.Bold,
        color = color,
        fontFamily = Vazirmatn,
        style = TextStyle(fontFeatureSettings = "tnum"),
        maxLines = 1
    )
}
