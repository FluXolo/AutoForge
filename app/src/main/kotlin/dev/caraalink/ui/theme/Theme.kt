package dev.caraalink.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight

/** Crimson Carbon Cockpit palette for AutoForge. */
object Dash {
    val Background = Color(0xFF0A090B)
    val Tile = Color(0xFF141115)
    val TileBorder = Color(0xFF2E1A20)
    val Track = Color(0xFF231419)
    val Teal = Color(0xFFE63946)      // Forged crimson primary
    val Cyan = Color(0xFFFF6B57)      // Ember highlight
    val Amber = Color(0xFFFBBF24)
    val Orange = Color(0xFFF59E0B)
    val Emerald = Color(0xFF22C55E)
    val Text = Color(0xFFF8F4F5)
    val Muted = Color(0xFFA69499)
    val GlowTeal = Color(0xFF3A0D14)
    val GlowAmber = Color(0xFF2B1C08)
    val GlowIdle = Color(0xFF1B0D11)
}

private val Scheme = darkColorScheme(
    primary = Dash.Teal,
    onPrimary = Color(0xFF240307),
    primaryContainer = Dash.GlowTeal,
    onPrimaryContainer = Color(0xFFFFDADF),
    secondary = Dash.Cyan,
    onSecondary = Color(0xFF290704),
    tertiary = Dash.Amber,
    onTertiary = Color(0xFF1A0F02),
    tertiaryContainer = Dash.GlowAmber,
    onTertiaryContainer = Color(0xFFFDE68A),
    error = Dash.Amber,
    onError = Color(0xFF1A0F02),
    background = Dash.Background,
    onBackground = Dash.Text,
    surface = Dash.Background,
    onSurface = Dash.Text,
    surfaceVariant = Dash.Track,
    onSurfaceVariant = Dash.Muted,
    surfaceContainerLowest = Color(0xFF0D0A0E),
    surfaceContainerLow = Color(0xFF120E13),
    surfaceContainer = Dash.Tile,
    surfaceContainerHigh = Color(0xFF1B141A),
    surfaceContainerHighest = Color(0xFF231820),
    outline = Dash.TileBorder,
    outlineVariant = Dash.Track,
)

private val Base = Typography()
private val Type = Base.copy(
    headlineMedium = Base.headlineMedium.copy(fontWeight = FontWeight.ExtraBold),
    headlineSmall = Base.headlineSmall.copy(fontWeight = FontWeight.ExtraBold),
    titleLarge = Base.titleLarge.copy(fontWeight = FontWeight.Bold),
    titleMedium = Base.titleMedium.copy(fontWeight = FontWeight.Bold),
    labelLarge = Base.labelLarge.copy(fontWeight = FontWeight.Bold),
)

@Composable
fun AaBridgeTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = Scheme, typography = Type, content = content)
}
