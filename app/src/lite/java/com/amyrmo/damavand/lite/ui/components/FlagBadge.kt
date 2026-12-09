package com.amyrmo.damavand.lite.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.svg.SvgDecoder
import com.amyrmo.damavand.lite.ui.theme.LiteColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Flag chip — the ZedSecure/Damavand structure, ported verbatim
 * (3.2.26, at Amir's order; Oblivion agrees on the shape): the
 * bundled SVG is read as bytes and handed to Coil — never a
 * file:///android_asset/ URL — 1.4:1 rectangle, 6dp radius. A
 * known country without its asset shows its 2-letter code; no
 * country at all shows "··". Never blank, never a globe.
 * (Lite has no global Coil ImageLoader like ZedSecureApp, so the
 * SvgDecoder stays on the request, as before.)
 */
@Composable
fun FlagBadge(
    countryCode: String?,
    modifier: Modifier = Modifier,
    size: Dp = 30.dp
) {
    // 1.0.1.2 (#72): only a 2-letter ISO code is a flag — "" (unknown)
    // is not null, so it used to render an empty grey chip, and
    // non-2-letter values (Cloudflare trace's "T1") made odd badges.
    // 1.0.20 (audit): "T1" IS 2 chars, so the length check alone let
    // it through — require two letters, trimmed, no digits.
    val code = countryCode?.trim()?.uppercase()
        ?.takeIf { it.length == 2 && it.all { c -> c in 'A'..'Z' } }
    val assetName = code?.lowercase()
    val context = LocalContext.current

    var bytes by remember(assetName) { mutableStateOf<ByteArray?>(null) }
    LaunchedEffect(assetName) {
        bytes = if (assetName == null) null
        else withContext(Dispatchers.IO) {
            runCatching { context.assets.open("flags/$assetName.svg").readBytes() }.getOrNull()
        }
    }

    val shape = RoundedCornerShape(6.dp)
    val flagBytes = bytes
    when {
        flagBytes != null -> AsyncImage(
            model = remember(flagBytes) {
                ImageRequest.Builder(context)
                    .data(flagBytes)
                    .decoderFactory(SvgDecoder.Factory())
                    .build()
            },
            contentDescription = code,
            contentScale = ContentScale.Crop,
            modifier = modifier
                .size(width = size * 1.4f, height = size)
                .clip(shape),
        )
        code != null -> CodeBadge(code, modifier, size, shape)
        // 1.0.27: no country (an Auto live member, usually a
        // Cloudflare-fronted config) used to render a ".." chip that
        // reads as broken — a globe instead, same size and shape.
        else -> GlobeBadge(modifier, size, shape)
    }
}

/** Globe mark for an unknown location, same chip as a flag. */
@Composable
private fun GlobeBadge(
    modifier: Modifier,
    size: Dp,
    shape: androidx.compose.ui.graphics.Shape,
) {
    Surface(
        color = LiteColors.surface2,
        shape = shape,
        modifier = modifier.size(width = size * 1.4f, height = size),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                imageVector = GlobeVector,
                contentDescription = null,
                tint = LiteColors.textSecondary,
                modifier = Modifier.size(size * 0.62f)
            )
        }
    }
}

@Composable
private fun CodeBadge(
    text: String,
    modifier: Modifier,
    size: Dp,
    shape: androidx.compose.ui.graphics.Shape,
) {
    Surface(
        color = LiteColors.surface2,
        shape = shape,
        modifier = modifier.size(width = size * 1.4f, height = size),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(
                text = text,
                fontSize = (size.value * 0.42f).sp,
                fontWeight = FontWeight.Bold,
                color = LiteColors.textSecondary,
            )
        }
    }
}
