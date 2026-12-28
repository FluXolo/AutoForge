package dev.caraalink.ui

import android.app.AlertDialog
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import dev.caraalink.BuildConfig
import dev.caraalink.R
import dev.caraalink.ui.theme.Dash

private const val AUTHOR_URL = "https://github.com/FluXolo"
private const val CREDIT_URL = "https://github.com/JObersi10/CarAALink"
private const val BETTERAUTO_URL = "https://github.com/simoneluconi/BetterAuto"
private const val LICENSE_URL = "https://github.com/FluXolo/AutoForge/blob/main/LICENSE"
private const val SOURCE_URL = "https://github.com/FluXolo/AutoForge"

@Composable
fun AboutScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    var tapCount by remember { mutableIntStateOf(0) }

    val onEasterTap: () -> Unit = {
        tapCount++
        when (tapCount) {
            4, 5, 6 -> {
                val left = 7 - tapCount
                Toast.makeText(
                    context,
                    context.getString(R.string.easter_countdown, left),
                    Toast.LENGTH_SHORT,
                ).show()
            }
            7 -> {
                tapCount = 0
                AlertDialog.Builder(context)
                    .setTitle(R.string.easter_origins_title)
                    .setMessage(R.string.easter_origins_body)
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            }
        }
    }

    SubScreen(stringResource(R.string.settings_about), onBack) {
        Column(Modifier.padding(horizontal = 24.dp)) {
            Spacer(Modifier.height(24.dp))
            Box(
                Modifier
                    .size(76.dp)
                    .clip(RoundedCornerShape(22.dp))
                    .background(Dash.GlowTeal)
                    .border(1.dp, Dash.Teal.copy(alpha = 0.45f), RoundedCornerShape(22.dp))
                    .clickable(onClick = onEasterTap),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painterResource(R.drawable.ic_stat_bridge),
                    contentDescription = null,
                    tint = Dash.Teal,
                    modifier = Modifier.size(44.dp),
                )
            }
            Spacer(Modifier.height(16.dp))
            Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineMedium, color = Dash.Text)
            Text(
                "v${BuildConfig.VERSION_NAME} (${BuildConfig.GIT_SHA})",
                style = MaterialTheme.typography.bodyLarge,
                color = Dash.Muted,
                modifier = Modifier.clickable(onClick = onEasterTap),
            )
            Spacer(Modifier.height(20.dp))
            Link(stringResource(R.string.made_by), AUTHOR_URL)
            Link(stringResource(R.string.about_credit), CREDIT_URL)
            Link(stringResource(R.string.about_betterauto_credit), BETTERAUTO_URL)
            Link(stringResource(R.string.about_license), LICENSE_URL)
            Link(stringResource(R.string.about_source), SOURCE_URL)
        }
    }
}

@Composable
private fun Link(label: String, url: String) {
    val uriHandler = LocalUriHandler.current
    Text(
        label,
        style = MaterialTheme.typography.bodyLarge,
        color = MaterialTheme.colorScheme.primary,
        textDecoration = TextDecoration.Underline,
        modifier = Modifier.clickable { runCatching { uriHandler.openUri(url) } }.padding(vertical = 10.dp),
    )
}
