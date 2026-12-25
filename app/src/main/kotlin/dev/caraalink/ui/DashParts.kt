package dev.caraalink.ui

import android.widget.Toast
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.caraalink.R
import dev.caraalink.ui.theme.Dash
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

enum class RingMode { IDLE, SPIN, FULL, ALERT }

/** Ambient cockpit radial glow behind the instrument cluster. */
fun Modifier.dashGlow(glow: Color): Modifier = background(Dash.Background).drawBehind {
    drawRect(
        Brush.radialGradient(
            listOf(glow, Dash.Background),
            center = Offset(size.width / 2f, size.height * 0.28f),
            radius = size.width * 1.15f,
        ),
    )
}

/** Crimson Carbon tachometer ring with 36 tick marks, pulsing radar wave, and forged sweep arc. */
@Composable
fun StatusRing(mode: RingMode, icon: Painter, label: String, modifier: Modifier = Modifier) {
    val motion = rememberInfiniteTransition(label = "ring")
    val angle by motion.animateFloat(
        0f, 360f,
        infiniteRepeatable(tween(1300, easing = LinearEasing)),
        label = "spin",
    )
    val breath by motion.animateFloat(
        0.55f, 1f,
        infiniteRepeatable(tween(1700), RepeatMode.Reverse),
        label = "breath",
    )
    val radar by motion.animateFloat(
        0f, 1f,
        infiniteRepeatable(tween(1800, easing = LinearEasing)),
        label = "radar",
    )
    val targetSweep = when (mode) {
        RingMode.IDLE -> 0f
        RingMode.SPIN -> 105f
        RingMode.FULL, RingMode.ALERT -> 360f
    }
    val sweep by animateFloatAsState(targetSweep, spring(stiffness = Spring.StiffnessMediumLow), label = "sweep")
    val ringScale by animateFloatAsState(
        if (mode == RingMode.FULL) 1.035f else 1f,
        spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessLow),
        label = "ringScale",
    )
    val accentColor by animateColorAsState(
        when (mode) {
            RingMode.ALERT -> Dash.Amber
            RingMode.FULL -> Dash.Emerald
            else -> Dash.Teal
        },
        tween(300),
        label = "ringAccent",
    )
    val accentSecondary by animateColorAsState(
        when (mode) {
            RingMode.ALERT -> Dash.Orange
            RingMode.FULL -> Dash.Cyan
            else -> Dash.Cyan
        },
        tween(300),
        label = "ringAccent2",
    )
    val colors = listOf(accentColor, accentSecondary, accentColor)
    val labelColor by animateColorAsState(
        when (mode) {
            RingMode.IDLE -> Dash.Muted
            RingMode.ALERT -> Dash.Amber
            RingMode.FULL -> Dash.Emerald
            RingMode.SPIN -> Dash.Teal
        },
        tween(280),
        label = "ringLabel",
    )

    Box(
        modifier
            .size(188.dp)
            .graphicsLayer(scaleX = ringScale, scaleY = ringScale),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val cx = size.width / 2f
            val cy = size.height / 2f
            val outerR = size.minDimension / 2f - 4.dp.toPx()

            // Outer pulsing radar wave while searching/connecting.
            if (mode == RingMode.SPIN) {
                val waveR = outerR * (0.76f + 0.24f * radar)
                drawCircle(
                    color = accentColor.copy(alpha = (1f - radar) * 0.35f),
                    radius = waveR,
                    center = Offset(cx, cy),
                    style = Stroke(2.dp.toPx()),
                )
            }

            // 36-tick tachometer dial around the ring.
            val tickOuter = outerR - 2.dp.toPx()
            for (i in 0 until 36) {
                val rad = (i * 10.0 - 90.0) * PI / 180.0
                val major = i % 3 == 0
                val tickInner = tickOuter - (if (major) 7.dp.toPx() else 4.dp.toPx())
                val start = Offset(cx + (tickInner * cos(rad)).toFloat(), cy + (tickInner * sin(rad)).toFloat())
                val end = Offset(cx + (tickOuter * cos(rad)).toFloat(), cy + (tickOuter * sin(rad)).toFloat())
                drawLine(
                    color = if (mode == RingMode.IDLE) {
                        Dash.TileBorder.copy(alpha = if (major) 0.9f else 0.45f)
                    } else {
                        accentColor.copy(alpha = if (major) 0.45f else 0.2f)
                    },
                    start = start,
                    end = end,
                    strokeWidth = if (major) 2.dp.toPx() else 1.2.dp.toPx(),
                    cap = StrokeCap.Round,
                )
            }

            val width = 10.dp.toPx()
            val inset = 20.dp.toPx()
            val arcSize = Size(size.width - inset * 2, size.height - inset * 2)
            val topLeft = Offset(inset, inset)
            drawArc(Dash.Track, 0f, 360f, false, topLeft, arcSize, style = Stroke(width))
            if (sweep <= 0.5f) return@Canvas
            val brush = Brush.sweepGradient(colors)
            val glowAlpha = if (mode == RingMode.SPIN) 0.36f else 0.3f * breath
            rotate(if (mode == RingMode.SPIN) angle else -90f) {
                drawArc(brush, 0f, sweep, false, topLeft, arcSize, alpha = glowAlpha * 0.45f, style = Stroke(width * 3.1f, cap = StrokeCap.Round))
                drawArc(brush, 0f, sweep, false, topLeft, arcSize, alpha = glowAlpha, style = Stroke(width * 1.85f, cap = StrokeCap.Round))
                drawArc(brush, 0f, sweep, false, topLeft, arcSize, style = Stroke(width, cap = StrokeCap.Round))
            }
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(
                icon,
                contentDescription = null,
                tint = if (mode == RingMode.IDLE) Dash.Muted else Dash.Text,
                modifier = Modifier.size(44.dp),
            )
            Spacer(Modifier.height(6.dp))
            Text(
                label.uppercase(),
                color = labelColor,
                fontSize = 11.sp,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = 2.sp,
            )
        }
    }
}

enum class Lamp { ON, OFF, ALERT }

/** Instrument-cluster telltale lamp. */
@Composable
fun Telltale(icon: Painter, label: String, lamp: Lamp) {
    val color by animateColorAsState(
        when (lamp) {
            Lamp.ON -> Dash.Teal
            Lamp.ALERT -> Dash.Amber
            Lamp.OFF -> Color(0xFF3E3034)
        },
        tween(260),
        label = "lampColor",
    )
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier.size(46.dp).drawBehind {
                if (lamp != Lamp.OFF) drawCircle(Brush.radialGradient(listOf(color.copy(alpha = 0.32f), Color.Transparent)))
            },
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, contentDescription = null, tint = color, modifier = Modifier.size(23.dp))
        }
        Text(
            label.uppercase(),
            color = if (lamp == Lamp.OFF) Color(0xFF635257) else Dash.Muted,
            fontSize = 10.sp,
            letterSpacing = 1.sp,
            fontWeight = FontWeight.Bold,
        )
    }
}

/** Primary crimson cockpit button with subtle metallic gradient sheen & spring press. */
@Composable
fun GlowButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.97f else 1f, spring(stiffness = Spring.StiffnessMedium), label = "btnScale")
    val shape = RoundedCornerShape(16.dp)
    Box(
        modifier
            .graphicsLayer(scaleX = scale, scaleY = scale)
            .fillMaxWidth()
            .height(54.dp)
            .clip(shape)
            .background(
                Brush.horizontalGradient(
                    listOf(Dash.Teal.copy(alpha = 0.2f), Dash.Cyan.copy(alpha = 0.12f)),
                ),
            )
            .border(BorderStroke(1.5.dp, Brush.horizontalGradient(listOf(Dash.Teal, Dash.Cyan.copy(alpha = 0.75f)))), shape)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = Dash.Text, fontSize = 15.sp, fontWeight = FontWeight.ExtraBold, textAlign = TextAlign.Center)
    }
}

/** Alert / attention action button. */
@Composable
fun AmberButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.97f else 1f, spring(stiffness = Spring.StiffnessMedium), label = "amberScale")
    val shape = RoundedCornerShape(16.dp)
    Box(
        modifier
            .graphicsLayer(scaleX = scale, scaleY = scale)
            .fillMaxWidth()
            .height(54.dp)
            .clip(shape)
            .background(Brush.horizontalGradient(listOf(Dash.Amber, Dash.Orange)))
            .clickable(interactionSource = interaction, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = Color(0xFF1A0F02), fontSize = 15.sp, fontWeight = FontWeight.ExtraBold, textAlign = TextAlign.Center)
    }
}

/** Subtle glass-bordered carbon bottom pill bar. */
@Composable
fun DashBottomBar(
    onOpenWireless: () -> Unit,
    onOpenSettings: () -> Unit,
    onShareLogs: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(24.dp)
    Row(
        modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp)
            .clip(shape)
            .background(Dash.Tile.copy(alpha = 0.96f))
            .border(1.dp, Dash.TileBorder, shape)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BottomBarItem(
            icon = painterResource(R.drawable.ic_wifi),
            label = stringResource(R.string.nav_wireless),
            tint = Dash.Muted,
            onClick = onOpenWireless,
            modifier = Modifier.weight(1f),
        )
        BottomBarItem(
            icon = rememberVectorPainter(Icons.Rounded.Settings),
            label = stringResource(R.string.nav_settings),
            tint = Dash.Teal,
            highlighted = true,
            onClick = onOpenSettings,
            modifier = Modifier.weight(1f),
        )
        BottomBarItem(
            icon = painterResource(R.drawable.ic_tune),
            label = stringResource(R.string.nav_logs),
            tint = Dash.Muted,
            onClick = onShareLogs,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun BottomBarItem(
    icon: Painter,
    label: String,
    tint: Color,
    highlighted: Boolean = false,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.93f else 1f, spring(stiffness = Spring.StiffnessMedium), label = "barScale")
    val itemShape = RoundedCornerShape(16.dp)
    Column(
        modifier
            .graphicsLayer(scaleX = scale, scaleY = scale)
            .clip(itemShape)
            .background(if (highlighted) Dash.Teal.copy(alpha = 0.14f) else Color.Transparent)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(icon, contentDescription = label, tint = tint, modifier = Modifier.size(22.dp))
        Spacer(Modifier.height(3.dp))
        Text(
            label,
            color = if (highlighted) Dash.Text else Dash.Muted,
            fontSize = 11.sp,
            fontWeight = if (highlighted) FontWeight.Bold else FontWeight.Medium,
        )
    }
}

/** Category header used in Settings & Advanced screens. */
@Composable
fun SettingsSectionHeader(title: String, modifier: Modifier = Modifier) {
    Text(
        title.uppercase(),
        color = Dash.Teal,
        fontSize = 11.sp,
        fontWeight = FontWeight.ExtraBold,
        letterSpacing = 1.4.sp,
        modifier = modifier.padding(start = 24.dp, end = 24.dp, top = 14.dp, bottom = 4.dp),
    )
}

/** Quiet secondary link button. */
@Composable
fun DashLink(text: String, onClick: () -> Unit) {
    Text(
        text,
        color = Dash.Teal,
        fontSize = 14.sp,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 10.dp),
    )
}

/** Author byline + build SHA. */
@Composable
fun Byline(modifier: Modifier = Modifier) {
    Text(
        "${stringResource(R.string.made_by)} · v${dev.caraalink.BuildConfig.VERSION_NAME} (${dev.caraalink.BuildConfig.GIT_SHA})",
        modifier,
        color = Dash.Muted,
        fontSize = 11.sp,
    )
}

/** Top wordmark bar with long-press easter egg on AUTOFORGE. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun DashTopBar(onOpenSettings: () -> Unit) {
    val context = LocalContext.current
    Row(
        Modifier.fillMaxWidth().padding(start = 24.dp, end = 12.dp, top = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(
            Modifier
                .clip(RoundedCornerShape(10.dp))
                .combinedClickable(
                    onClick = {},
                    onLongClick = {
                        Toast.makeText(
                            context,
                            context.getString(R.string.easter_wordmark_toast),
                            Toast.LENGTH_LONG,
                        ).show()
                    },
                )
                .padding(end = 8.dp, top = 2.dp, bottom = 2.dp),
        ) {
            Text(
                stringResource(R.string.app_name).uppercase(),
                color = Dash.Teal,
                fontSize = 15.sp,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = 2.2.sp,
            )
            Byline()
        }
        IconButton(onClick = onOpenSettings) {
            Icon(Icons.Rounded.Settings, contentDescription = stringResource(R.string.settings), tint = Dash.Teal)
        }
    }
}
