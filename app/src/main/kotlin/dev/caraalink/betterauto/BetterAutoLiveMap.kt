package dev.caraalink.betterauto

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.caraalink.R
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Pure Compose Canvas live moving GPS road map for AutoForge's Built-in BetterAuto Cockpit.
 *
 * Works reliably inside Android `Presentation` on secondary `VirtualDisplay`s (where `WebView`
 * and `SurfaceView` map SDKs commonly render black), matches Day/Night themes automatically,
 * renders a live GPS route breadcrumb trail and rotating vehicle chevron, and degrades cleanly
 * to a vector automotive grid + compass when offline or acquiring GPS.
 */
@Composable
fun BetterAutoLiveRoadMap(
    trip: TripGpsState,
    isDark: Boolean,
    accentColor: Color,
    surfaceColor: Color,
    lineColor: Color,
    textColor: Color,
    mutedTextColor: Color,
    modifier: Modifier = Modifier,
    interactive: Boolean = true,
    initialZoom: Int = SlippyTileMath.DEFAULT_ZOOM,
    activeRoute: ActiveNavRoute? = null,
    onTapNonInteractive: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val tileRevision by BetterAutoTileCache.revision.collectAsState()
    val offlineDetected by BetterAutoTileCache.offlineDetected.collectAsState()

    var manualZoom by remember { mutableStateOf<Int?>(null) }
    val autoZoom = when {
        !trip.hasFix -> initialZoom
        trip.speedKmh >= 85f -> 14
        trip.speedKmh >= 48f -> 15
        else -> initialZoom
    }.coerceIn(SlippyTileMath.MIN_ZOOM, SlippyTileMath.MAX_ZOOM)
    val zoom = (manualZoom ?: autoZoom).coerceIn(SlippyTileMath.MIN_ZOOM, SlippyTileMath.MAX_ZOOM)
    var headingUp by remember { mutableStateOf(true) }
    var panOffsetX by remember { mutableFloatStateOf(0f) }
    var panOffsetY by remember { mutableFloatStateOf(0f) }
    val isPanned = hypot(panOffsetX.toDouble(), panOffsetY.toDouble()) > 12.0

    val style = if (isDark) SlippyTileMath.MapStyle.DARK else SlippyTileMath.MapStyle.LIGHT
    val mapBg = if (isDark) Color(0xFF0E131B) else Color(0xFFE7ECF2)
    val gridColor = if (isDark) Color(0xFF1D2634) else Color(0xFFD0D9E5)
    val trailColor = accentColor
    val pillBg = surfaceColor.copy(alpha = 0.88f)

    // Default to Cairo, Egypt (or any valid GPS fix as soon as available) so preview mode shows crisp roads.
    val centerLat = if (trip.hasFix) trip.latitude else 30.0444
    val centerLon = if (trip.hasFix) trip.longitude else 31.2357
    val mapRotationDeg = if (headingUp && trip.hasFix) -trip.bearingDeg else 0f

    val interactionMod = if (interactive) {
        Modifier.pointerInput(zoom, mapRotationDeg) {
            detectDragGestures { change, dragAmount ->
                change.consume()
                val rad = (-mapRotationDeg * PI / 180.0)
                val cosR = cos(rad).toFloat()
                val sinR = sin(rad).toFloat()
                panOffsetX += dragAmount.x * cosR - dragAmount.y * sinR
                panOffsetY += dragAmount.x * sinR + dragAmount.y * cosR
            }
        }
    } else if (onTapNonInteractive != null) {
        Modifier.clickable(onClick = onTapNonInteractive)
    } else {
        Modifier
    }

    Box(
        modifier
            .clip(RoundedCornerShape(22.dp))
            .background(mapBg)
            .border(1.dp, lineColor, RoundedCornerShape(22.dp))
            .then(interactionMod),
    ) {
        Canvas(Modifier.fillMaxSize()) {
            // Read tileRevision so Compose invalidates the Canvas whenever a background tile arrives.
            val rev = tileRevision
            if (rev < 0L) return@Canvas

            val w = size.width
            val h = size.height
            if (w <= 0f || h <= 0f) return@Canvas

            val tilePx = 256f * (density / 1.5f).coerceIn(1.0f, 2.0f)
            val (carTileX, carTileY) = SlippyTileMath.latLonToTileFractional(centerLat, centerLon, zoom)
            val viewCenterTileX = carTileX - (panOffsetX / tilePx).toDouble()
            val viewCenterTileY = carTileY - (panOffsetY / tilePx).toDouble()

            val cx = w / 2f
            val cy = h / 2f
            val halfDiag = hypot(cx.toDouble(), cy.toDouble()).toFloat()
            val tilesRadius = ceil((halfDiag / tilePx).toDouble()).toInt().coerceIn(1, 4)

            val baseTx = floor(viewCenterTileX).toInt()
            val baseTy = floor(viewCenterTileY).toInt()

            rotate(degrees = mapRotationDeg, pivot = Offset(cx, cy)) {
                for (dy in -tilesRadius..tilesRadius) {
                    val ty = baseTy + dy
                    if (!SlippyTileMath.isValidTileY(ty, zoom)) continue
                    for (dx in -tilesRadius..tilesRadius) {
                        val tx = baseTx + dx
                        val left = cx + ((tx - viewCenterTileX) * tilePx).toFloat()
                        val top = cy + ((ty - viewCenterTileY) * tilePx).toFloat()
                        val bmp = BetterAutoTileCache.getOrFetch(context, style, zoom, tx, ty)
                        if (bmp != null) {
                            drawImage(
                                image = bmp.asImageBitmap(),
                                dstOffset = IntOffset(left.roundToInt(), top.roundToInt()),
                                dstSize = IntSize(ceil(tilePx).toInt() + 1, ceil(tilePx).toInt() + 1),
                            )
                        } else {
                            // Subtle vector fallback grid cell while tile loads or when offline.
                            drawRect(
                                color = gridColor.copy(alpha = 0.35f),
                                topLeft = Offset(left, top),
                                size = androidx.compose.ui.geometry.Size(tilePx, tilePx),
                                style = Stroke(width = 1f),
                            )
                        }
                    }
                }

                // Draw active turn-by-turn navigation route polyline (casing + vibrant route line + destination pin).
                if (activeRoute != null && activeRoute.points.size >= 2) {
                    val routePath = Path()
                    var destX = 0f
                    var destY = 0f
                    activeRoute.points.forEachIndexed { idx, (lat, lon) ->
                        val (ptX, ptY) = SlippyTileMath.latLonToTileFractional(lat, lon, zoom)
                        val sx = cx + ((ptX - viewCenterTileX) * tilePx).toFloat()
                        val sy = cy + ((ptY - viewCenterTileY) * tilePx).toFloat()
                        if (idx == 0) routePath.moveTo(sx, sy) else routePath.lineTo(sx, sy)
                        if (idx == activeRoute.points.lastIndex) {
                            destX = sx
                            destY = sy
                        }
                    }
                    val routeColor = Color(0xFF38BDF8)
                    drawPath(
                        path = routePath,
                        color = Color(0xFF0C4A6E),
                        style = Stroke(width = 18f, cap = StrokeCap.Round, join = StrokeJoin.Round),
                    )
                    drawPath(
                        path = routePath,
                        color = routeColor,
                        style = Stroke(width = 10f, cap = StrokeCap.Round, join = StrokeJoin.Round),
                    )
                    drawCircle(color = Color.White, radius = 14f, center = Offset(destX, destY))
                    drawCircle(color = accentColor, radius = 9f, center = Offset(destX, destY))
                }

                // Draw live GPS route breadcrumb trail.
                if (trip.trail.size >= 2) {
                    val path = Path()
                    trip.trail.forEachIndexed { idx, (lat, lon) ->
                        val (ptX, ptY) = SlippyTileMath.latLonToTileFractional(lat, lon, zoom)
                        val sx = cx + ((ptX - viewCenterTileX) * tilePx).toFloat()
                        val sy = cy + ((ptY - viewCenterTileY) * tilePx).toFloat()
                        if (idx == 0) path.moveTo(sx, sy) else path.lineTo(sx, sy)
                    }
                    drawPath(
                        path = path,
                        color = trailColor.copy(alpha = 0.28f),
                        style = Stroke(width = 14f, cap = StrokeCap.Round, join = StrokeJoin.Round),
                    )
                    drawPath(
                        path = path,
                        color = trailColor,
                        style = Stroke(width = 6f, cap = StrokeCap.Round, join = StrokeJoin.Round),
                    )
                }

                // Draw car location beacon + heading chevron.
                val carScreenX = cx + ((carTileX - viewCenterTileX) * tilePx).toFloat()
                val carScreenY = cy + ((carTileY - viewCenterTileY) * tilePx).toFloat()
                drawCircle(
                    color = accentColor.copy(alpha = 0.22f),
                    radius = 28f,
                    center = Offset(carScreenX, carScreenY),
                )
                drawCircle(
                    color = Color.White,
                    radius = 15f,
                    center = Offset(carScreenX, carScreenY),
                )
                val chevronAngle = if (trip.hasFix) trip.bearingDeg else 0f
                rotate(degrees = chevronAngle, pivot = Offset(carScreenX, carScreenY)) {
                    val nav = Path().apply {
                        moveTo(carScreenX, carScreenY - 12f)
                        lineTo(carScreenX + 9f, carScreenY + 9f)
                        lineTo(carScreenX, carScreenY + 4f)
                        lineTo(carScreenX - 9f, carScreenY + 9f)
                        close()
                    }
                    drawPath(path = nav, color = accentColor)
                }
            }
        }

        // Top-left live GPS / offline status pill (interactive map tab only, avoids overlapping Home clock chip).
        if (interactive && (!trip.hasFix || offlineDetected)) {
            Box(
                Modifier
                    .align(Alignment.TopStart)
                    .padding(12.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(pillBg)
                    .border(1.dp, lineColor, RoundedCornerShape(14.dp))
                    .padding(horizontal = 12.dp, vertical = 6.dp),
            ) {
                Text(
                    text = if (!trip.hasFix) stringResource(R.string.ba_map_waiting_gps) else stringResource(R.string.ba_map_offline_hint),
                    color = mutedTextColor,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }

        // Right-edge floating road-safe Zoom + Orientation + Recenter controls (interactive map tab).
        if (interactive) {
            Column(
                Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                MapControlCircle("+", pillBg, lineColor, textColor) {
                    if (zoom < SlippyTileMath.MAX_ZOOM) {
                        manualZoom = zoom + 1
                        panOffsetX *= 2f
                        panOffsetY *= 2f
                    }
                }
                MapControlCircle("−", pillBg, lineColor, textColor) {
                    if (zoom > SlippyTileMath.MIN_ZOOM) {
                        manualZoom = zoom - 1
                        panOffsetX *= 0.5f
                        panOffsetY *= 0.5f
                    }
                }
                MapControlCircle(
                    label = if (headingUp) "▲" else "N",
                    bg = if (headingUp) accentColor.copy(alpha = 0.25f) else pillBg,
                    border = if (headingUp) accentColor else lineColor,
                    fg = if (headingUp) accentColor else textColor,
                ) {
                    headingUp = !headingUp
                    manualZoom = null
                    panOffsetX = 0f
                    panOffsetY = 0f
                }
            }

            if (isPanned) {
                Box(
                    Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 12.dp)
                        .clip(RoundedCornerShape(20.dp))
                        .background(accentColor)
                        .clickable {
                            panOffsetX = 0f
                            panOffsetY = 0f
                        }
                        .padding(horizontal = 18.dp, vertical = 9.dp),
                ) {
                    Text(
                        stringResource(R.string.ba_map_recenter),
                        color = Color.White,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.ExtraBold,
                    )
                }
            }
        }

        // Subtle attribution chip (bottom-right)
        Text(
            text = stringResource(R.string.ba_map_attribution),
            style = TextStyle(
                color = mutedTextColor.copy(alpha = 0.72f),
                fontSize = 10.sp,
                fontWeight = FontWeight.SemiBold,
            ),
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(horizontal = 10.dp, vertical = 6.dp),
        )
    }
}

@Composable
private fun MapControlCircle(
    label: String,
    bg: Color,
    border: Color,
    fg: Color,
    onClick: () -> Unit,
) {
    Box(
        Modifier
            .size(46.dp)
            .clip(CircleShape)
            .background(bg)
            .border(1.5.dp, border, CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = fg,
            fontSize = 20.sp,
            fontWeight = FontWeight.ExtraBold,
        )
    }
}
