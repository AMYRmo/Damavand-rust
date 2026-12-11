package com.amyrmo.damavand.lite.ui.screens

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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.amyrmo.damavand.lite.AutoSelectIds
import com.amyrmo.damavand.lite.Chain
import com.amyrmo.damavand.lite.Profile
import com.amyrmo.damavand.lite.R
import com.amyrmo.damavand.lite.Subscription
import com.amyrmo.damavand.lite.ui.ConnState
import com.amyrmo.damavand.lite.ui.ConnectionUiState
import com.amyrmo.damavand.lite.ui.LiteViewModel
import com.amyrmo.damavand.lite.ui.subscriptionUsageMath
import com.amyrmo.damavand.lite.ui.subscriptionUsageTexts
import com.amyrmo.damavand.lite.ui.components.BoltIcon
import com.amyrmo.damavand.lite.ui.components.ChainLineIcon
import com.amyrmo.damavand.lite.ui.components.ChevronForwardIcon
import com.amyrmo.damavand.lite.ui.components.PowerLineIcon
import com.amyrmo.damavand.lite.ui.components.contourPoints
import com.amyrmo.damavand.lite.ui.theme.LiteColors
import com.amyrmo.damavand.lite.ui.theme.LiteFormat
import com.amyrmo.damavand.lite.ui.theme.Vazirmatn
import androidx.compose.ui.text.TextStyle

/**
 * Home tab (spec §4), fixed order: ring → caption → stats row →
 * server card → fastest button. The whole column scrolls on small phones.
 */
@Composable
fun SummitHomeScreen(
    vm: LiteViewModel,
    connection: ConnectionUiState,
    profiles: List<Profile>,
    selectedId: String?,
    onConnectRequest: () -> Unit,
    onFastestRequest: () -> Unit,
    onGoToServers: () -> Unit,
    onGoToSettingsGeo: () -> Unit,
    scrollState: ScrollState
) {
    // 3.0.0: a selected chain shows its EXIT member (last hop) in the
    // ring and the card — the server the traffic leaves from.
    val chains by vm.chains.collectAsState()
    val selectedChain = selectedId?.takeIf { it.startsWith("chain:") }
        ?.removePrefix("chain:")
        ?.let { id -> chains.firstOrNull { it.id == id } }
    val chainMembers = selectedChain?.memberIds?.mapNotNull { id ->
        profiles.firstOrNull { it.id == id }
    } ?: emptyList()
    // 3.2.8 (Auto): when an Auto is selected, the ring and the card
    // show the LIVE member the core picked — the real exit.
    // selectedAutoId is a plain VM getter (not a flow) — derive it
    // from the already-reactive selectedId param MainActivity passes.
    val selectedAutoId = selectedId?.takeIf { AutoSelectIds.isAuto(it) }
    // The no-arg StateFlow collectAsState() overload failed to resolve
    // for this flow in CI — collect it as a plain Flow with an
    // explicit initial instead (same values, same recomposition).
    val autoSession by vm.autoSession.collectAsState(initial = null)
    val autoGroupKey = selectedAutoId?.let { AutoSelectIds.groupKeyOf(it) }
    val autoMembers = autoGroupKey?.let { vm.profilesForGroup(it) } ?: emptyList()
    val autoLive = autoSession?.takeIf { it.profileId == selectedAutoId }
    val profile = if (selectedChain != null) {
        chainMembers.lastOrNull()
    } else if (selectedAutoId != null) {
        // 1.0.20: no first-member fallback — until the core reports
        // a live pick, there is no exit to show; the old fallback
        // rendered "Connected — <first member>" for a member that
        // was never the exit.
        autoLive?.selectedProfileId?.let { id -> profiles.firstOrNull { it.id == id } }
    } else {
        // 1.0.4 (C-3): no fallback to the first profile — a stale
        // selection must show the empty card, not a server the user
        // never picked. ServerCard handles null.
        profiles.firstOrNull { it.id == selectedId }
    }
    val fastest = vm.fastestProfile
    var showAddSub by rememberSaveable { mutableStateOf(false) }
    var showAutoSheet by rememberSaveable { mutableStateOf(false) }
    // 1.0.20: switching profiles hides the sheet but left the flag
    // true, so picking any Auto again reopened it without a tap.
    LaunchedEffect(selectedAutoId) { showAutoSheet = false }

    // One entrance on load: short fade + rise (≤ 8px), no stagger.
    var entered by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { entered = true }
    val enterAlpha by animateFloatAsState(
        targetValue = if (entered) 1f else 0f,
        animationSpec = tween(300), label = "home-enter-alpha"
    )
    val enterOffset by animateFloatAsState(
        targetValue = if (entered) 0f else 8f,
        animationSpec = tween(300), label = "home-enter-offset"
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
        SummitRing(
            vm = vm,
            connection = connection,
            profile = profile,
            onConnectRequest = onConnectRequest
        )
        Spacer(Modifier.height(16.dp))
        UnderRingCaption(connection = connection, profile = profile)
        // 3.2.21 (Damavand ConnectionInfoPill): while connected, the
        // flag of the exit place + the exit IP under the ring.
        // 3.2.27 (Amir: "یه کارتش کن"): the pill is the ONE home
        // card while connected — it carries the profile identity,
        // so the ServerCard below is hidden while connected
        // (Auto keeps its own card: it is a control surface with
        // the pin sheet, not just a display).
        val hideServerCard = connection.state == ConnState.CONNECTED && selectedAutoId == null
        if (connection.state == ConnState.CONNECTED) {
            Spacer(Modifier.height(16.dp))
            ConnectionInfoPill(
                connection = connection,
                onRefresh = { vm.refreshLocation() },
                profile = if (hideServerCard) profile else null,
                chain = if (hideServerCard) selectedChain else null,
                chainMembers = if (hideServerCard) chainMembers else emptyList(),
            )
        }
        Spacer(Modifier.height(24.dp))
        StatsRow(connection = connection)
        Spacer(Modifier.height(24.dp))
        // 3.2.8 (Auto): the Auto card replaces the server card when
        // an Auto is selected — live exit + pinning in the sheet.
        if (selectedAutoId != null && autoGroupKey != null) {
            AutoSelectCard(
                groupLabel = vm.groupLabel(autoGroupKey),
                // 1.0.20 (audit UI): Auto cannot use Aether or
                // custom profiles — the count is the usable members,
                // not every profile in the group.
                memberCount = autoMembers.count { !it.isAether && it.proto != "custom" },
                active = true,
                live = autoLive,
                memberName = { id -> profiles.firstOrNull { it.id == id }?.name },
                onSelect = onGoToServers,
                // Select, then go through the activity's VPN-permission /
                // root-mode gate (vm.connect() connects the selected Auto).
                onConnect = {
                    vm.selectAuto(selectedAutoId)
                    onConnectRequest()
                },
                onDetails = { showAutoSheet = true },
                connected = connection.state == ConnState.CONNECTED,
                connecting = connection.state == ConnState.CONNECTING
            )
        } else if (!hideServerCard) {
            ServerCard(
                profile = profile,
                chain = selectedChain,
                chainMembers = chainMembers,
                isFastest = selectedChain == null && profile != null && fastest?.id == profile.id,
                onClick = onGoToServers,
                onAddSubscription = { showAddSub = true }
            )
        }
        // 1.0.9 (ZedSecure `BentoSubscriptionStrip`): the active
        // server's subscription — title, usage bar, usage + expiry —
        // directly under the server card. It follows the active
        // profile's subscription, including an Auto-Select group
        // scoped to one. Hidden when the sub reports no usage or
        // expiry at all (the strip itself decides that).
        val subscriptions by vm.subscriptions.collectAsState()
        val stripSub = when {
            selectedAutoId != null && autoGroupKey != null ->
                subscriptions.firstOrNull { it.id == autoGroupKey }
            profile != null ->
                subscriptions.firstOrNull { it.id == profile.subscriptionId }
            else -> null
        }?.takeIf { !it.isGroup }
        if (stripSub != null) {
            Spacer(Modifier.height(12.dp))
            SubscriptionStrip(sub = stripSub, onClick = onGoToServers)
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
        Spacer(Modifier.height(16.dp))
        FastestButton(
            connection = connection,
            onFastestRequest = onFastestRequest,
            onDisconnect = { vm.disconnect() }
        )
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

    if (showAddSub) {
        AddSubscriptionDialog(
            vm = vm,
            onDismiss = { showAddSub = false }
        )
    }
}

// ---- Ring (§4.1) ----

@Composable
private fun SummitRing(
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

    // Connecting progress: timed 0 → 90% over ~1.7 s, ease-out.
    // 1.0.20: it used to run to 100% ("Finishing connection") on
    // every slow connect and freeze there; only CONNECTED is 100%.
    val progressAnim = remember { Animatable(0f) }
    LaunchedEffect(state) {
        if (state == ConnState.CONNECTING) {
            progressAnim.snapTo(0f)
            if (reduceMotion) progressAnim.snapTo(0.9f)
            else progressAnim.animateTo(
                0.9f,
                animationSpec = tween(1700, easing = FastOutSlowInEasing)
            )
        } else {
            progressAnim.snapTo(0f)
        }
    }
    val connectProgress = progressAnim.value

    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val pressScale by animateFloatAsState(
        targetValue = if (pressed) 0.97f else 1f,
        animationSpec = tween(120), label = "ring-press"
    )

    Box(
        modifier = Modifier.size(288.dp),
        contentAlignment = Alignment.Center
    ) {
        // Track, progress arc and the five contour lines behind the button.
        Canvas(modifier = Modifier.fillMaxSize()) {
            val cx = size.width / 2f
            val cy = size.height / 2f
            val trackRadius = 124.dp.toPx()
            // Five contour ridgelines, same asset scaled, 30–40% opacity.
            val scales = listOf(0.52f to 0.30f, 0.64f to 0.32f, 0.76f to 0.35f, 0.88f to 0.38f, 1.0f to 0.40f)
            for ((s, a) in scales) {
                val path = Path().apply {
                    contourPoints.forEachIndexed { i, (fx, fy) ->
                        val x = cx + (fx * size.width - cx) * s
                        val y = cy + (fy * size.height - cy) * s
                        if (i == 0) moveTo(x, y) else lineTo(x, y)
                    }
                }
                drawPath(
                    path = path,
                    color = LiteColors.textMuted.copy(alpha = a),
                    style = Stroke(width = 1.dp.toPx(), cap = StrokeCap.Round)
                )
            }
            // Track: full circle, 7% of the text colour (1.0.20:
            // white 7% was invisible on the light background).
            drawCircle(
                color = LiteColors.text.copy(alpha = 0.07f),
                radius = trackRadius,
                center = Offset(cx, cy),
                style = Stroke(width = 3.dp.toPx())
            )
            // Progress arc: the palette accent in every state
            // (1.0.20: connecting used to hardcode amber, so a picked
            // palette / dynamic colour never showed until connected).
            val sweep = when (state) {
                ConnState.CONNECTING -> connectProgress * 360f
                ConnState.CONNECTED -> 360f
                else -> 0f
            }
            if (sweep > 0f) {
                drawArc(
                    color = LiteColors.accent,
                    startAngle = -90f,
                    sweepAngle = sweep,
                    useCenter = false,
                    topLeft = Offset(cx - trackRadius, cy - trackRadius),
                    size = androidx.compose.ui.geometry.Size(trackRadius * 2f, trackRadius * 2f),
                    style = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round)
                )
            }
        }

        // 1.0.20 (audit UI): the ring was pointerInput +
        // detectTapGestures with no semantics — invisible to
        // TalkBack. A clickable with Role.Button and a
        // state-dependent content description (Portal's door
        // pattern) keeps the tap, the haptic and the press
        // animation (same interactionSource) and makes the ring
        // findable and activatable by a screen reader.
        val ringLabel = stringResource(
            when (state) {
                ConnState.CONNECTING -> R.string.action_cancel
                ConnState.CONNECTED -> R.string.action_disconnect
                else -> R.string.action_connect
            }
        )
        Box(
            modifier = Modifier
                .size(260.dp)
                .graphicsLayer {
                    scaleX = pressScale
                    scaleY = pressScale
                }
                .background(LiteColors.glass, CircleShape)
                .border(1.dp, LiteColors.hairline, CircleShape)
                .semantics { contentDescription = ringLabel }
                .clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    role = Role.Button,
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        if (state == ConnState.CONNECTED || state == ConnState.CONNECTING) vm.disconnect()
                        else onConnectRequest()
                    }
                ),
            contentAlignment = Alignment.Center
        ) {
            when (state) {
                ConnState.DISCONNECTED, ConnState.ERROR -> {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.padding(horizontal = 24.dp)
                    ) {
                        PowerLineIcon(size = 40.dp, color = LiteColors.textSecondary)
                        Spacer(Modifier.height(12.dp))
                        Text(
                            text = stringResource(R.string.ring_tap_to_connect),
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = LiteColors.text,
                            fontFamily = Vazirmatn,
                            textAlign = TextAlign.Center
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = stringResource(R.string.ring_auto_fastest),
                            fontSize = 11.sp,
                            color = LiteColors.textMuted,
                            fontFamily = Vazirmatn,
                            textAlign = TextAlign.Center,
                            maxLines = 2
                        )
                    }
                }
                ConnState.CONNECTING -> {
                    val percent = (connectProgress * 100).toInt().coerceIn(0, 100)
                    val stepRes = when {
                        percent <= 33 -> R.string.ring_step_keys
                        percent <= 66 -> R.string.ring_step_route
                        else -> R.string.ring_step_finish
                    }
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Row(verticalAlignment = Alignment.Bottom) {
                            Text(
                                text = LiteFormat.toPersian(percent.toString()),
                                fontSize = 44.sp,
                                fontWeight = FontWeight.ExtraBold,
                                color = LiteColors.text,
                                fontFamily = Vazirmatn,
                                style = TextStyle(fontFeatureSettings = "tnum")
                            )
                            Text(
                                text = if (LiteFormat.persianDigits) "٪" else "%",
                                fontSize = 16.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = LiteColors.text,
                                fontFamily = Vazirmatn,
                                modifier = Modifier.padding(bottom = 8.dp, start = 2.dp)
                            )
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = stringResource(stepRes),
                            fontSize = 12.sp,
                            color = LiteColors.textSecondary,
                            fontFamily = Vazirmatn
                        )
                    }
                }
                ConnState.CONNECTED -> {
                    val ping = connection.pingMs
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.padding(horizontal = 24.dp)
                    ) {
                        Row(verticalAlignment = Alignment.Bottom) {
                            Text(
                                text = if (ping > 0) LiteFormat.toPersian(ping.toString()) else "—",
                                fontSize = 44.sp,
                                fontWeight = FontWeight.ExtraBold,
                                color = LiteColors.text,
                                fontFamily = Vazirmatn,
                                style = TextStyle(fontFeatureSettings = "tnum")
                            )
                            if (ping > 0) {
                                Text(
                                    text = "ms",
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = LiteColors.textSecondary,
                                    fontFamily = Vazirmatn,
                                    modifier = Modifier.padding(bottom = 8.dp, start = 4.dp)
                                )
                            }
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = stringResource(R.string.status_connected) +
                                (profile?.let { " — ${it.name}" } ?: ""),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = LiteColors.text,
                            fontFamily = Vazirmatn,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

// ---- Under-ring caption (§4.2) ----

@Composable
private fun UnderRingCaption(connection: ConnectionUiState, profile: Profile?) {
    val title: String
    val titleColor: Color
    val body: String
    when (connection.state) {
        ConnState.DISCONNECTED -> {
            title = stringResource(R.string.caption_idle_title)
            titleColor = LiteColors.text
            body = stringResource(R.string.caption_idle_body)
        }
        ConnState.CONNECTING -> {
            title = stringResource(R.string.caption_connecting_title)
            titleColor = LiteColors.accent
            body = stringResource(R.string.caption_connecting_body)
        }
        ConnState.CONNECTED -> {
            title = stringResource(R.string.caption_connected_title)
            titleColor = LiteColors.text
            body = stringResource(R.string.caption_connected_body)
        }
        ConnState.ERROR -> {
            title = stringResource(R.string.caption_error_title)
            titleColor = LiteColors.error
            body = connection.detail.ifBlank { stringResource(R.string.err_generic) }
        }
    }
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.fillMaxWidth()
    ) {
        Text(
            text = title,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
            color = titleColor,
            fontFamily = Vazirmatn,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = body,
            fontSize = 12.sp,
            color = LiteColors.textSecondary,
            fontFamily = Vazirmatn,
            textAlign = TextAlign.Center,
            maxLines = 2
        )
    }
}

// ---- Stats row (§4.3) — always visible ----

@Composable
private fun StatsRow(connection: ConnectionUiState) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        StatColumn(
            labelRes = R.string.stat_ping,
            value = if (connection.pingMs > 0) LiteFormat.toPersian(connection.pingMs.toString()) else "—",
            unit = if (connection.pingMs > 0) "ms" else null,
            valueMuted = connection.pingMs <= 0,
            modifier = Modifier.weight(1f)
        )
        StatDivider()
        // 1.0.28 (audit-1027 #266): formatRate, not formatSpeed —
        // anything under ~0.05 Mbps used to round to "0 مگابیت" on a
        // slow tunnel; formatRate shows the KB/s tier instead.
        // formatRate returns raw Latin digits — convert like Peak does.
        val (downValue, downUnit) = LiteFormat.formatRate(connection.downSpeed)
        StatColumn(
            labelRes = R.string.stat_download,
            value = LiteFormat.toPersian(downValue),
            unit = downUnit,
            modifier = Modifier.weight(1f)
        )
        StatDivider()
        val (upValue, upUnit) = LiteFormat.formatRate(connection.upSpeed)
        StatColumn(
            labelRes = R.string.stat_upload,
            value = LiteFormat.toPersian(upValue),
            unit = upUnit,
            modifier = Modifier.weight(1f)
        )
        StatDivider()
        val vol = splitValueUnit(LiteFormat.formatVolume(connection.totalDown + connection.totalUp))
        StatColumn(
            labelRes = R.string.stat_session,
            value = vol.first,
            unit = vol.second,
            modifier = Modifier.weight(1f)
        )
    }
}

/** Splits a formatted "۱۲٫۴ مگابیت" string into value + unit. */
private fun splitValueUnit(formatted: String): Pair<String, String> {
    val idx = formatted.lastIndexOf(' ')
    return if (idx > 0) formatted.substring(0, idx) to formatted.substring(idx + 1)
    else formatted to ""
}

@Composable
private fun StatColumn(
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
private fun StatDivider() {
    Box(
        modifier = Modifier
            .width(1.dp)
            .height(32.dp)
            .background(LiteColors.hairline)
    )
}

// ---- Server card (§4.4) ----

/**
 * The subscription strip under the server card (1.0.9, ZedSecure
 * `BentoSubscriptionStrip` in Damavand styling): the panel title (or
 * the subscription name), the expiry text right-aligned, a 6 dp usage
 * bar, and the usage text below. The whole strip taps through to the
 * servers screen. Renders nothing when the subscription reports no
 * usage and no expiry.
 */
@Composable
private fun SubscriptionStrip(sub: Subscription, onClick: () -> Unit) {
    val math = subscriptionUsageMath(sub)
    val (usageText, expiryText) = subscriptionUsageTexts(sub, math)
    if (usageText == null && expiryText == null) return
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(28.dp))
            .background(LiteColors.surface)
            .border(1.dp, LiteColors.hairline, RoundedCornerShape(28.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 14.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = sub.title.ifBlank { sub.displayName },
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
                color = LiteColors.text,
                fontFamily = Vazirmatn,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            if (expiryText != null) {
                Text(
                    text = expiryText,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = if (math.expired || math.exhausted) LiteColors.error
                    else if (math.alert) LiteColors.amber else LiteColors.textSecondary,
                    fontFamily = Vazirmatn,
                    maxLines = 1
                )
            }
        }
        if (math.fraction != null) {
            Spacer(Modifier.height(10.dp))
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .clip(RoundedCornerShape(3.dp))
                    .background(LiteColors.surface2)
            ) {
                Box(
                    Modifier
                        .fillMaxWidth(math.fraction.coerceIn(0f, 1f).coerceAtLeast(0.02f))
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp))
                        .background(
                            if (math.exhausted || (math.fraction ?: 0f) >= 0.9f) LiteColors.error
                            else LiteColors.accent
                        )
                )
            }
        }
        if (usageText != null) {
            Spacer(Modifier.height(8.dp))
            Text(
                text = usageText,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Medium,
                color = LiteColors.text,
                fontFamily = Vazirmatn,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun ServerCard(
    profile: Profile?,
    chain: Chain? = null,
    chainMembers: List<Profile> = emptyList(),
    isFastest: Boolean,
    onClick: () -> Unit,
    onAddSubscription: () -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 76.dp)
                .background(LiteColors.surface, RoundedCornerShape(20.dp))
                .border(1.dp, LiteColors.hairline, RoundedCornerShape(20.dp))
                .clickable(onClick = onClick)
                .padding(16.dp),
            contentAlignment = Alignment.CenterStart
        ) {
            if (profile == null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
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
                    ChevronForwardIcon(size = 16.dp, color = LiteColors.textMuted)
                }
            } else if (chain != null) {
                // 3.0.0: a selected chain — name + members (entry → exit,
                // right to left), the exit member's ping on the chip.
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    ChainLineIcon(size = 22.dp, color = LiteColors.text)
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = chain.name,
                            fontSize = 14.5.sp,
                            fontWeight = FontWeight.Bold,
                            color = LiteColors.text,
                            fontFamily = Vazirmatn,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Spacer(Modifier.height(4.dp))
                        val members = buildString {
                            append(stringResource(R.string.chain_members, LiteFormat.toPersian(chainMembers.size.toString())))
                            append(" — ")
                            append(chainMembers.joinToString(" ← ") { it.name })
                        }
                        Text(
                            text = members,
                            fontSize = 12.sp,
                            color = LiteColors.textSecondary,
                            fontFamily = Vazirmatn,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    PingChip(profile = profile)
                    Spacer(Modifier.width(8.dp))
                    ChevronForwardIcon(size = 16.dp, color = LiteColors.textMuted)
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = profile.name,
                                fontSize = 14.5.sp,
                                fontWeight = FontWeight.Bold,
                                color = LiteColors.text,
                                fontFamily = Vazirmatn,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false)
                            )
                            if (isFastest) {
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    text = stringResource(R.string.badge_fastest),
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = LiteColors.accent,
                                    fontFamily = Vazirmatn
                                )
                            }
                        }
                        Spacer(Modifier.height(4.dp))
                        CoreTag(core = profile.core)
                    }
                    Spacer(Modifier.width(12.dp))
                    PingChip(profile = profile)
                    Spacer(Modifier.width(8.dp))
                    ChevronForwardIcon(size = 16.dp, color = LiteColors.textMuted)
                }
            }
        }
        if (profile == null) {
            Spacer(Modifier.height(12.dp))
            Text(
                text = stringResource(R.string.servers_add_subscription),
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = LiteColors.textSecondary,
                fontFamily = Vazirmatn,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 48.dp)
                    .clickable(onClick = onAddSubscription)
                    .padding(vertical = 12.dp)
            )
        }
    }
}

/** Core tag pill: surface-2 background, radius 10, 11sp/600 secondary. */
@Composable
fun CoreTag(core: String) {
    Box(
        modifier = Modifier
            .background(LiteColors.surface2, RoundedCornerShape(10.dp))
            .padding(horizontal = 8.dp, vertical = 3.dp)
    ) {
        Text(
            text = when (core) {
                // Stored profiles from before 1.0.35 carry "Xray".
                "Xray" -> "DMcore"
                else -> core
            },
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            color = LiteColors.textSecondary,
            fontFamily = Vazirmatn,
            maxLines = 1
        )
    }
}

/** Ping chip: green < 150, secondary 150–300, error > 300 or failed. */
@Composable
fun PingChip(profile: Profile) {
    val (text, color) = when {
        profile.lastTestedAt == 0L -> "—" to LiteColors.textMuted
        profile.lastPingMs < 0 -> stringResource(R.string.ping_failed) to LiteColors.error
        // 1.0.7 (U-14): one ping rule everywhere (LiteFormat.pingLevel).
        else -> LiteFormat.formatPing(profile.lastPingMs) to when (LiteFormat.pingLevel(profile.lastPingMs)) {
            0 -> LiteColors.green
            1 -> LiteColors.textSecondary
            else -> LiteColors.error
        }
    }
    Text(
        text = text,
        fontSize = 12.sp,
        fontWeight = FontWeight.Bold,
        color = color,
        fontFamily = Vazirmatn,
        style = TextStyle(fontFeatureSettings = "tnum"),
        maxLines = 1
    )
}

// ---- Fastest button (§4.5) ----

@Composable
private fun FastestButton(
    connection: ConnectionUiState,
    onFastestRequest: () -> Unit,
    onDisconnect: () -> Unit
) {
    val state = connection.state
    // 1.0.4 (U-3): the button stays enabled while CONNECTING — it
    // cancels the stuck connect instead of showing a dead "connecting"
    // label that cannot be tapped.
    val enabled = true
    val labelRes = when (state) {
        ConnState.CONNECTED -> R.string.btn_disconnect
        // 1.0.20 (audit UI): the tap cancels, so the label says so
        // (Portal's door labels the same action "cancel").
        ConnState.CONNECTING -> R.string.action_cancel
        else -> R.string.btn_fastest
    }
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val pressScale by animateFloatAsState(
        targetValue = if (pressed && enabled) 0.97f else 1f,
        animationSpec = tween(120), label = "fastest-press"
    )
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp)
            .graphicsLayer {
                scaleX = pressScale
                scaleY = pressScale
            }
            .alpha(if (enabled) 1f else 0.5f)
            .background(Color.Transparent, CircleShape)
            .border(
                1.5.dp,
                // 1.0.20: the live states read the accent, like the
                // ring; idle keeps the hairline.
                if (state == ConnState.CONNECTED || state == ConnState.CONNECTING) LiteColors.accent else LiteColors.hairlineStrong,
                CircleShape
            )
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                onClick = {
                    if (state == ConnState.CONNECTED || state == ConnState.CONNECTING) onDisconnect()
                    // 3.2.0: the fastest button does a REAL fresh
                    // fastest-connect — never the selected profile.
                    else onFastestRequest()
                }
            ),
        contentAlignment = Alignment.Center
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            BoltIcon(
                size = 20.dp,
                color = if (state == ConnState.CONNECTED || state == ConnState.CONNECTING) LiteColors.accent else LiteColors.text
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = stringResource(labelRes),
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                color = if (state == ConnState.CONNECTED || state == ConnState.CONNECTING) LiteColors.accent else LiteColors.text,
                fontFamily = Vazirmatn,
                maxLines = 1
            )
        }
    }
}
