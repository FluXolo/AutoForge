package dev.caraalink.betterauto

import android.app.AlertDialog
import android.content.Intent
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import dev.caraalink.R
import dev.caraalink.aa.HeadUnitAutoStart
import dev.caraalink.settings.AppSettings
import dev.caraalink.ui.DashGroup
import dev.caraalink.ui.SettingsRow
import dev.caraalink.ui.SettingsSectionHeader
import dev.caraalink.ui.SettingsSwitchRow
import dev.caraalink.ui.SubScreen
import dev.caraalink.ui.theme.Dash
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Optional Car Interface / BetterAuto settings screen:
 * - Choose between Google Android Auto (default), Built-in BetterAuto Cockpit (zero-setup,
 *   no Google AA required), or External BetterAuto Companion App (`simoneluconi/BetterAuto`).
 * - Customize Cockpit widgets, speed units, privacy, quick replies, and favorite quick-dial contacts.
 * - Manage & switch standalone BetterAuto companion app via Shizuku.
 */
@Composable
fun BetterAutoSettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var mode by remember { mutableStateOf(AppSettings.projectionMode(context)) }
    var useMph by remember { mutableStateOf(AppSettings.betterAutoUseMph(context)) }
    var privacy by remember { mutableStateOf(AppSettings.betterAutoPrivacyMode(context)) }
    var tick by remember { mutableIntStateOf(0) }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, ev ->
            if (ev == Lifecycle.Event.ON_RESUME) tick++
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    val notifGranted = remember(tick) { BetterAutoState.isNotificationAccessGranted(context) }
    val companion = remember(tick) { BetterAutoCompanion.inspect(context) }
    val favCount = remember(tick) { BetterAutoState.loadFavorites(context).size }
    val replyCount = remember(tick) { BetterAutoState.loadQuickReplies(context).size }
    val shizukuReady = remember(tick) { HeadUnitAutoStart.isShizukuReady() }

    SubScreen(stringResource(R.string.ba_settings_title), onBack) {
        // 1. Projection Interface Selector
        SettingsSectionHeader(stringResource(R.string.ba_cat_mode))
        DashGroup {
            ProjectionModeCard(
                title = stringResource(R.string.ba_mode_aa_title),
                subtitle = stringResource(R.string.ba_mode_aa_summary),
                selected = mode == AppSettings.ProjectionMode.ANDROID_AUTO,
                onSelect = {
                    AppSettings.setProjectionMode(context, AppSettings.ProjectionMode.ANDROID_AUTO)
                    mode = AppSettings.ProjectionMode.ANDROID_AUTO
                },
            )
            ProjectionModeCard(
                title = stringResource(R.string.ba_mode_cockpit_title),
                subtitle = stringResource(R.string.ba_mode_cockpit_summary),
                selected = mode == AppSettings.ProjectionMode.BETTERAUTO_COCKPIT,
                onSelect = {
                    AppSettings.setProjectionMode(context, AppSettings.ProjectionMode.BETTERAUTO_COCKPIT)
                    mode = AppSettings.ProjectionMode.BETTERAUTO_COCKPIT
                },
            )
            ProjectionModeCard(
                title = stringResource(R.string.ba_mode_app_title),
                subtitle = stringResource(R.string.ba_mode_app_summary),
                selected = mode == AppSettings.ProjectionMode.BETTERAUTO_APP,
                onSelect = {
                    AppSettings.setProjectionMode(context, AppSettings.ProjectionMode.BETTERAUTO_APP)
                    mode = AppSettings.ProjectionMode.BETTERAUTO_APP
                },
            )
        }

        // 2. Built-in BetterAuto Cockpit Customization
        SettingsSectionHeader(stringResource(R.string.ba_cat_cockpit))
        DashGroup {
            SettingsRow(
                icon = rememberVectorPainter(Icons.Rounded.PlayArrow),
                label = stringResource(R.string.ba_preview_title),
                supporting = stringResource(R.string.ba_preview_summary),
            ) {
                context.startActivity(Intent(context, BetterAutoPreviewActivity::class.java))
            }
            SettingsRow(
                icon = painterResource(R.drawable.ic_devices),
                label = stringResource(R.string.ba_notif_access_title),
                supporting = if (notifGranted) {
                    stringResource(R.string.ba_notif_access_granted)
                } else {
                    stringResource(R.string.ba_notif_access_needed)
                },
            ) {
                BetterAutoState.openNotificationAccessSettings(context)
            }
            SettingsSwitchRow(
                icon = painterResource(R.drawable.ic_tune),
                label = stringResource(R.string.ba_units_mph_title),
                supporting = stringResource(R.string.ba_units_mph_summary),
                checked = useMph,
                onCheckedChange = { on ->
                    AppSettings.setBetterAutoUseMph(context, on)
                    useMph = on
                },
                onRowClick = {
                    val next = !useMph
                    AppSettings.setBetterAutoUseMph(context, next)
                    useMph = next
                },
            )
            SettingsSwitchRow(
                icon = painterResource(R.drawable.ic_car),
                label = stringResource(R.string.ba_privacy_setting_title),
                supporting = stringResource(R.string.ba_privacy_setting_summary),
                checked = privacy,
                onCheckedChange = { on ->
                    BetterAutoState.setPrivacyMode(context, on)
                    privacy = on
                },
                onRowClick = {
                    val next = !privacy
                    BetterAutoState.setPrivacyMode(context, next)
                    privacy = next
                },
            )
            SettingsRow(
                icon = rememberVectorPainter(Icons.Rounded.Edit),
                label = stringResource(R.string.ba_quick_replies_title),
                supporting = stringResource(R.string.ba_quick_replies_summary, replyCount),
            ) {
                val input = EditText(context).apply {
                    setText(BetterAutoState.loadQuickReplies(context).joinToString("\n"))
                    minLines = 4
                }
                AlertDialog.Builder(context)
                    .setTitle(R.string.ba_quick_replies_title)
                    .setMessage(R.string.ba_quick_replies_hint)
                    .setView(input)
                    .setPositiveButton(R.string.save) { _, _ ->
                        val lines = input.text.toString().lines().map { it.trim() }.filter { it.isNotEmpty() }
                        BetterAutoState.saveQuickReplies(context, lines)
                        tick++
                    }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
            }
            SettingsRow(
                icon = rememberVectorPainter(Icons.Rounded.Edit),
                label = stringResource(R.string.ba_favorites_title),
                supporting = stringResource(R.string.ba_favorites_summary, favCount),
            ) {
                val nameEt = EditText(context).apply { hint = context.getString(R.string.ba_fav_name_hint) }
                val numEt = EditText(context).apply { hint = context.getString(R.string.ba_fav_num_hint) }
                val box = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(48, 16, 48, 8)
                    addView(nameEt)
                    addView(numEt)
                }
                AlertDialog.Builder(context)
                    .setTitle(R.string.ba_favorites_add_title)
                    .setView(box)
                    .setPositiveButton(R.string.save) { _, _ ->
                        val name = nameEt.text.toString().trim()
                        val num = numEt.text.toString().trim()
                        if (name.isNotEmpty() && num.isNotEmpty()) {
                            val list = BetterAutoState.loadFavorites(context).toMutableList()
                            list.add(QuickDialContact(name, num))
                            BetterAutoState.saveFavorites(context, list)
                            tick++
                        }
                    }
                    .setNeutralButton(R.string.clear) { _, _ ->
                        BetterAutoState.saveFavorites(context, emptyList())
                        tick++
                    }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
            }
        }

        // 3. Standalone BetterAuto Companion App (`simoneluconi/BetterAuto`)
        SettingsSectionHeader(stringResource(R.string.ba_cat_companion))
        DashGroup {
            SettingsRow(
                icon = painterResource(R.drawable.ic_car),
                label = stringResource(R.string.ba_companion_status_title),
                supporting = if (companion.installed) {
                    stringResource(
                        R.string.ba_companion_installed,
                        companion.versionName ?: "?",
                        if (companion.enabled) stringResource(R.string.state_running) else stringResource(R.string.state_off),
                    )
                } else {
                    stringResource(R.string.ba_companion_not_installed)
                },
            ) {
                if (companion.installed) {
                    BetterAutoCompanion.launchApp(context)
                } else {
                    BetterAutoCompanion.openReleasesPage(context)
                }
            }
            if (companion.installed && shizukuReady) {
                SettingsRow(
                    icon = rememberVectorPainter(Icons.Rounded.Refresh),
                    label = stringResource(R.string.ba_companion_switch_title),
                    supporting = stringResource(
                        R.string.ba_companion_switch_summary,
                        if (companion.androidAutoEnabled) "Google Android Auto" else "BetterAuto",
                    ),
                ) {
                    val toBetterAuto = companion.androidAutoEnabled
                    scope.launch {
                        val ok = withContext(Dispatchers.IO) {
                            BetterAutoCompanion.switchActiveAppViaShizuku(context, preferBetterAuto = toBetterAuto)
                        }
                        tick++
                        val msg = if (ok) {
                            context.getString(
                                if (toBetterAuto) R.string.ba_switched_to_ba else R.string.ba_switched_to_aa,
                            )
                        } else {
                            context.getString(R.string.ba_switch_failed)
                        }
                        Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                    }
                }
            }
            SettingsRow(
                icon = rememberVectorPainter(Icons.Rounded.Info),
                label = stringResource(R.string.ba_credit_title),
                supporting = stringResource(R.string.ba_credit_summary),
            ) {
                BetterAutoCompanion.openReleasesPage(context)
            }
        }
        Spacer(Modifier.height(20.dp))
    }
}

@Composable
private fun ProjectionModeCard(
    title: String,
    subtitle: String,
    selected: Boolean,
    onSelect: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onSelect)
            .background(if (selected) Dash.Teal.copy(alpha = 0.08f) else Dash.Tile)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = onSelect)
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text(
                title,
                color = if (selected) Dash.Teal else Dash.Text,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(2.dp))
            Text(subtitle, color = Dash.Muted, fontSize = 12.sp)
        }
    }
}
