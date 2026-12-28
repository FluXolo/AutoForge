package dev.caraalink.ui

import android.app.AlertDialog
import android.widget.EditText
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.caraalink.R
import dev.caraalink.aa.AaReconnectBus
import dev.caraalink.aa.AaSessionProbe
import dev.caraalink.aa.DayNightController
import dev.caraalink.connection.ConnectionStateHolder
import dev.caraalink.settings.AppSettings
import dev.caraalink.settings.CarProfiles
import dev.caraalink.ui.theme.Dash
import java.util.Locale

@Composable
fun CarProfilesScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    var autoApply by remember { mutableStateOf(AppSettings.autoApplyCarProfile(context)) }
    var nightModePref by remember { mutableStateOf(AppSettings.nightModePref(context)) }
    var autoBrightCurve by remember { mutableStateOf(AppSettings.autoBrightnessCurve(context)) }
    var luxThreshold by remember { mutableStateOf(AppSettings.ambientLuxThreshold(context)) }
    val dayNightState by DayNightController.state.collectAsState()

    val profiles = remember(tick) { CarProfiles.listProfiles(context) }
    val snap = ConnectionStateHolder.snapshot
    val activeCarId = snap.carId
    val activeCarName = snap.carName
    val btCarAddr = AppSettings.btAutoConnectAddress(context)
    val btCarName = AppSettings.btAutoConnectName(context)

    val nightModeLabel = when (nightModePref) {
        AppSettings.NightModePref.AUTO_SOLAR_AMBIENT -> stringResource(R.string.night_mode_solar_ambient)
        AppSettings.NightModePref.AUTO_SOLAR -> stringResource(R.string.night_mode_auto)
        AppSettings.NightModePref.FOLLOW_PHONE -> stringResource(R.string.night_mode_phone)
        AppSettings.NightModePref.ALWAYS_DARK -> stringResource(R.string.night_mode_dark)
        AppSettings.NightModePref.ALWAYS_LIGHT -> stringResource(R.string.night_mode_light)
    }

    val luxLabel = when {
        luxThreshold <= 16f -> stringResource(R.string.brightness_lux_low)
        luxThreshold >= 45f -> stringResource(R.string.brightness_lux_high)
        else -> stringResource(R.string.brightness_lux_balanced)
    }

    SubScreen(stringResource(R.string.profiles_screen_title), onBack) {
        // 1. Current car fingerprint + 1-tap Save
        SettingsSectionHeader(stringResource(R.string.profiles_cat_current))
        DashGroup {
            Column(Modifier.padding(16.dp)) {
                Text(
                    activeCarName ?: btCarName ?: stringResource(R.string.profiles_no_car_attached),
                    color = Dash.Text,
                    fontWeight = FontWeight.ExtraBold,
                    fontSize = 15.sp,
                )
                Spacer(Modifier.height(3.dp))
                val fpText = buildString {
                    if (!activeCarId.isNullOrBlank()) append("USB: $activeCarId")
                    if (!btCarAddr.isNullOrBlank()) {
                        if (isNotEmpty()) append(" · ")
                        append("BT: $btCarAddr")
                    }
                    if (isEmpty()) append(context.getString(R.string.profiles_fp_hint))
                }
                Text(fpText, color = Dash.Muted, fontSize = 12.sp)
                Spacer(Modifier.height(12.dp))
                GlowButton(stringResource(R.string.profiles_save_current_btn), {
                    val suggested = activeCarName ?: btCarName ?: "Geely Emgrand"
                    val input = EditText(context).apply {
                        setText(suggested)
                        hint = context.getString(R.string.profiles_name_hint)
                    }
                    AlertDialog.Builder(context)
                        .setTitle(R.string.profiles_save_dialog_title)
                        .setMessage(R.string.profiles_save_dialog_body)
                        .setView(input)
                        .setPositiveButton(R.string.save) { _, _ ->
                            val name = input.text.toString().trim()
                            if (name.isNotEmpty()) {
                                CarProfiles.saveProfile(context, name)
                                if (!activeCarId.isNullOrBlank()) {
                                    CarProfiles.bindProfileToCar(context, activeCarId, name)
                                }
                                if (!btCarAddr.isNullOrBlank()) {
                                    CarProfiles.bindProfileToCar(context, "bt:$btCarAddr", name)
                                }
                                tick++
                                Toast.makeText(
                                    context,
                                    context.getString(R.string.profiles_saved_toast, name),
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                        }
                        .setNegativeButton(R.string.cancel, null)
                        .show()
                })
            }
        }

        // 2. Saved profiles list
        SettingsSectionHeader(stringResource(R.string.profiles_cat_saved))
        DashGroup {
            SettingsSwitchRow(
                icon = painterResource(R.drawable.ic_car),
                label = stringResource(R.string.settings_auto_profile_title),
                supporting = stringResource(R.string.settings_auto_profile_summary),
                checked = autoApply,
                onCheckedChange = { on ->
                    AppSettings.setAutoApplyCarProfile(context, on)
                    autoApply = on
                },
                onRowClick = {
                    val next = !autoApply
                    AppSettings.setAutoApplyCarProfile(context, next)
                    autoApply = next
                },
            )
        }

        if (profiles.isEmpty()) {
            Text(
                stringResource(R.string.profiles_empty),
                color = Dash.Muted,
                fontSize = 13.sp,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp),
            )
        } else {
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (name in profiles) {
                    val summary = remember(name, tick) { CarProfiles.describeProfile(context, name) }
                    val boundUsb = activeCarId != null && CarProfiles.profileForCar(context, activeCarId) == name
                    val boundBt = btCarAddr != null && CarProfiles.profileForCar(context, "bt:$btCarAddr") == name
                    val shape = RoundedCornerShape(16.dp)
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(shape)
                            .background(Dash.Tile)
                            .border(1.dp, if (boundUsb || boundBt) Dash.Emerald.copy(alpha = 0.55f) else Dash.TileBorder, shape)
                            .padding(14.dp),
                    ) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(name, color = Dash.Text, fontWeight = FontWeight.ExtraBold, fontSize = 15.sp, modifier = Modifier.weight(1f))
                            if (boundUsb || boundBt) {
                                Text(
                                    stringResource(R.string.profiles_bound_badge),
                                    color = Dash.Emerald,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.ExtraBold,
                                )
                            }
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(summary, color = Dash.Muted, fontSize = 12.sp)
                        Spacer(Modifier.height(10.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            ProfileActionChip(stringResource(R.string.profiles_apply_btn), accent = true) {
                                if (CarProfiles.loadProfile(context, name)) {
                                    nightModePref = AppSettings.nightModePref(context)
                                    autoBrightCurve = AppSettings.autoBrightnessCurve(context)
                                    luxThreshold = AppSettings.ambientLuxThreshold(context)
                                    DayNightController.evaluateNow(context, fromLuxSensor = false)
                                    AaReconnectBus.onVideoSettingsChanged?.invoke()
                                    Toast.makeText(
                                        context,
                                        context.getString(R.string.profiles_applied_toast, name),
                                        Toast.LENGTH_SHORT,
                                    ).show()
                                }
                            }
                            if (!activeCarId.isNullOrBlank() || !btCarAddr.isNullOrBlank()) {
                                ProfileActionChip(stringResource(R.string.profiles_bind_btn)) {
                                    if (!activeCarId.isNullOrBlank()) {
                                        CarProfiles.bindProfileToCar(context, activeCarId, name)
                                    }
                                    if (!btCarAddr.isNullOrBlank()) {
                                        CarProfiles.bindProfileToCar(context, "bt:$btCarAddr", name)
                                    }
                                    tick++
                                    Toast.makeText(
                                        context,
                                        context.getString(R.string.profiles_bound_toast, name),
                                        Toast.LENGTH_SHORT,
                                    ).show()
                                }
                            }
                            ProfileActionChip(stringResource(R.string.profiles_delete_btn)) {
                                CarProfiles.deleteProfile(context, name)
                                tick++
                            }
                        }
                    }
                }
            }
        }

        // 3. Auto-Brightness & Headlight / Ambient Day-Night Curve
        SettingsSectionHeader(stringResource(R.string.profiles_cat_brightness))
        DashGroup {
            SettingsRow(
                icon = painterResource(R.drawable.ic_tune),
                label = stringResource(R.string.settings_night_mode_title),
                supporting = nightModeLabel,
            ) {
                val modes = AppSettings.NightModePref.entries
                val labels = arrayOf(
                    context.getString(R.string.night_mode_solar_ambient),
                    context.getString(R.string.night_mode_auto),
                    context.getString(R.string.night_mode_phone),
                    context.getString(R.string.night_mode_dark),
                    context.getString(R.string.night_mode_light),
                )
                AlertDialog.Builder(context)
                    .setTitle(R.string.settings_night_mode_title)
                    .setSingleChoiceItems(labels, modes.indexOf(nightModePref).coerceAtLeast(0)) { d, which ->
                        val picked = modes[which]
                        AppSettings.setNightModePref(context, picked)
                        nightModePref = picked
                        DayNightController.evaluateNow(context, fromLuxSensor = false)
                        AaSessionProbe.active?.pushNightMode(DayNightController.evaluateSnapshot(context).isNight)
                        d.dismiss()
                    }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
            }
            SettingsSwitchRow(
                icon = painterResource(R.drawable.ic_devices),
                label = stringResource(R.string.brightness_curve_title),
                supporting = stringResource(R.string.brightness_curve_summary),
                checked = autoBrightCurve,
                onCheckedChange = { on ->
                    AppSettings.setAutoBrightnessCurve(context, on)
                    autoBrightCurve = on
                    DayNightController.evaluateNow(context, fromLuxSensor = false)
                },
                onRowClick = {
                    val next = !autoBrightCurve
                    AppSettings.setAutoBrightnessCurve(context, next)
                    autoBrightCurve = next
                    DayNightController.evaluateNow(context, fromLuxSensor = false)
                },
            )
            SettingsRow(
                icon = painterResource(R.drawable.ic_tune),
                label = stringResource(R.string.brightness_lux_title),
                supporting = luxLabel,
            ) {
                val values = arrayOf(15f, 25f, 50f)
                val labels = arrayOf(
                    context.getString(R.string.brightness_lux_low),
                    context.getString(R.string.brightness_lux_balanced),
                    context.getString(R.string.brightness_lux_high),
                )
                val curIdx = when {
                    luxThreshold <= 16f -> 0
                    luxThreshold >= 45f -> 2
                    else -> 1
                }
                AlertDialog.Builder(context)
                    .setTitle(R.string.brightness_lux_title)
                    .setSingleChoiceItems(labels, curIdx) { d, which ->
                        val picked = values[which]
                        AppSettings.setAmbientLuxThreshold(context, picked)
                        luxThreshold = picked
                        DayNightController.evaluateNow(context, fromLuxSensor = false)
                        d.dismiss()
                    }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
            }
            val liveSnap = remember(dayNightState, nightModePref, autoBrightCurve, luxThreshold) {
                if (dayNightState.source != "idle") dayNightState else DayNightController.evaluateSnapshot(context)
            }
            val statusSummary = buildString {
                append(if (liveSnap.isNight) "Night" else "Day")
                append(" · Dim ${(liveSnap.dimAlpha * 100f).toInt()}%")
                if (liveSnap.solarAltitudeDeg != 0.0) {
                    append(" · Sun ${String.format(Locale.US, "%+.1f°", liveSnap.solarAltitudeDeg)}")
                }
                liveSnap.ambientLux?.let { append(" · ${it.toInt()} lux") }
            }
            Text(
                statusSummary,
                color = Dash.Teal,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
            )
        }
        Spacer(Modifier.height(20.dp))
    }
}

@Composable
private fun ProfileActionChip(label: String, accent: Boolean = false, onClick: () -> Unit) {
    val shape = RoundedCornerShape(10.dp)
    Box(
        Modifier
            .clip(shape)
            .background(if (accent) Dash.Teal.copy(alpha = 0.16f) else Dash.Track)
            .border(1.dp, if (accent) Dash.Teal.copy(alpha = 0.5f) else Dash.TileBorder, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp),
    ) {
        Text(
            label,
            color = if (accent) Dash.Teal else Dash.Text,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
        )
    }
}
