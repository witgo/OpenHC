package io.github.gcbond.openhc.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import io.github.gcbond.openhc.R
import io.github.gcbond.openhc.settings.SpeedVolumePreferences
import io.github.gcbond.openhc.settings.SpeedVolumeSettings
import io.github.gcbond.openhc.settings.SpeedVolumeSource
import io.github.gcbond.openhc.vehicle.BydSpeedAdb
import io.github.gcbond.openhc.vehicle.BydSpeedReading
import io.github.gcbond.openhc.vehicle.BydSpeedStatus
import io.github.gcbond.openhc.vehicle.SpeedActiveSource
import io.github.gcbond.openhc.vehicle.SpeedVolumeProbe
import io.github.gcbond.openhc.vehicle.SpeedVolumeRuntime
import io.github.gcbond.openhc.vehicle.SpeedVolumeStatus
import kotlin.math.roundToInt

/**
 * 设置页「随速音量」：总开关、来源、曲线、导航/通话开关、当前状态、试读一次、ADB 授权和定位权限。
 * 所有设置改动下次连接生效；总开关关着时不读 ADB、不订阅定位。
 */
@Composable
internal fun SpeedVolumeSettingsSection() {
    val context = LocalContext.current
    val app = context.applicationContext
    val prefs = remember(context) { SpeedVolumePreferences(context) }
    val main = remember { Handler(Looper.getMainLooper()) }
    var enabled by remember { mutableStateOf(prefs.enabled) }
    var source by remember { mutableStateOf(prefs.source) }
    var start by remember { mutableIntStateOf(prefs.startKmh) }
    var full by remember { mutableIntStateOf(prefs.fullKmh) }
    var maxGain by remember { mutableIntStateOf(prefs.maxGainDb) }
    var navigationGain by remember { mutableStateOf(prefs.navigationGain) }
    var callGain by remember { mutableStateOf(prefs.callGain) }
    var locationGranted by remember { mutableStateOf(hasLocationPermission(context)) }
    val locationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        locationGranted = hasLocationPermission(context)
    }
    var probeBusy by remember { mutableStateOf(false) }
    var probeNote by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var adbBusy by remember { mutableStateOf(false) }
    var adbNote by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    val status by SpeedVolumeRuntime.status.collectAsState()

    SettingsGroup(stringResource(R.string.settings_speed_volume)) {
        SwitchRow(
            title = stringResource(R.string.settings_speed_enabled),
            summary = stringResource(R.string.settings_speed_enabled_summary),
            description = stringResource(R.string.settings_speed_enabled_hint),
            checked = enabled,
        ) {
            enabled = it
            prefs.enabled = it
        }
        ChoiceRow(
            title = stringResource(R.string.settings_speed_source),
            description = stringResource(R.string.settings_speed_source_hint),
            options = listOf(
                stringResource(R.string.settings_speed_source_auto),
                stringResource(R.string.settings_speed_source_vehicle),
                stringResource(R.string.settings_speed_source_location),
            ),
            selected = source.ordinal,
        ) { index ->
            source = SpeedVolumeSource.entries[index]
            prefs.source = source
        }
        SpeedSliderRow(
            title = stringResource(R.string.settings_speed_start),
            hint = stringResource(R.string.settings_speed_start_hint),
            value = start,
            min = SpeedVolumeSettings.START_MIN,
            max = SpeedVolumeSettings.START_MAX,
            label = stringResource(R.string.settings_speed_kmh, start),
            onFinished = {
                prefs.startKmh = start
                prefs.fullKmh = full
            },
        ) { next ->
            start = next
            if (full <= next) full = (next + 1).coerceAtMost(SpeedVolumeSettings.FULL_MAX)
        }
        SpeedSliderRow(
            title = stringResource(R.string.settings_speed_full),
            hint = stringResource(R.string.settings_speed_full_hint),
            value = full.coerceIn(maxOf(SpeedVolumeSettings.FULL_MIN, start + 1), SpeedVolumeSettings.FULL_MAX),
            min = maxOf(SpeedVolumeSettings.FULL_MIN, start + 1),
            max = SpeedVolumeSettings.FULL_MAX,
            label = stringResource(R.string.settings_speed_kmh, full.coerceIn(maxOf(SpeedVolumeSettings.FULL_MIN, start + 1), SpeedVolumeSettings.FULL_MAX)),
            onFinished = { prefs.fullKmh = full },
        ) { next ->
            full = next.coerceAtLeast(start + 1)
        }
        SpeedSliderRow(
            title = stringResource(R.string.settings_speed_gain),
            hint = stringResource(R.string.settings_speed_gain_hint),
            value = maxGain,
            min = 0,
            max = SpeedVolumeSettings.MAX_GAIN_MAX,
            label = if (maxGain == 0) {
                stringResource(R.string.settings_speed_gain_none)
            } else {
                stringResource(R.string.settings_speed_gain_db, maxGain)
            },
            onFinished = { prefs.maxGainDb = maxGain },
        ) { next ->
            maxGain = next
        }
        SwitchRow(
            title = stringResource(R.string.settings_speed_navigation),
            summary = stringResource(R.string.settings_speed_navigation_summary),
            description = stringResource(R.string.settings_speed_navigation_hint),
            checked = navigationGain,
        ) {
            navigationGain = it
            prefs.navigationGain = it
        }
        SwitchRow(
            title = stringResource(R.string.settings_speed_call),
            summary = stringResource(R.string.settings_speed_call_summary),
            description = stringResource(R.string.settings_speed_call_hint),
            checked = callGain,
        ) {
            callGain = it
            prefs.callGain = it
        }
        GroupRow(Modifier.groupDivider(), spacing = 8.dp) {
            RowHeader(stringResource(R.string.settings_speed_status), stringResource(R.string.settings_speed_status_hint))
            RowDescription(speedStatusText(context, status))
        }
        GroupRow(Modifier.groupDivider(), spacing = 8.dp) {
            RowHeader(
                stringResource(R.string.settings_speed_probe),
                stringResource(R.string.settings_speed_probe_hint, (SpeedVolumeProbe.WINDOW_MILLIS / 1000).toInt()),
            )
            ActionButton(
                stringResource(if (probeBusy) R.string.settings_speed_probe_running else R.string.settings_speed_probe_button),
                // 试读和授权共用本机 ADB；同时跑会一边请求授权、一边拿着旧的未授权结果等定位，界面前后矛盾。
                enabled = !probeBusy && !adbBusy,
                onClick = {
                    if (probeBusy || adbBusy) return@ActionButton
                    probeBusy = true
                    probeNote = null
                    Thread({
                        val result = SpeedVolumeProbe.run(app)
                        main.post {
                            probeBusy = false
                            probeNote = speedProbeNote(context, result)
                        }
                    }, "OpenHC-SpeedProbe").start()
                },
            )
            probeNote?.let { (text, warn) -> RowNote(text, warn) }
        }
        GroupRow(Modifier.groupDivider(), spacing = 8.dp) {
            RowHeader(stringResource(R.string.settings_speed_adb), stringResource(R.string.settings_speed_adb_hint))
            ActionButton(
                stringResource(if (adbBusy) R.string.settings_speed_adb_busy else R.string.settings_speed_adb_button),
                enabled = !adbBusy && !probeBusy,
                onClick = {
                    if (adbBusy || probeBusy) return@ActionButton
                    adbBusy = true
                    adbNote = null
                    Thread({
                        val reading = BydSpeedAdb.read(app, mayAsk = true)
                        main.post {
                            adbBusy = false
                            adbNote = adbReadingNote(context, reading)
                        }
                    }, "OpenHC-SpeedAdbAuth").start()
                },
            )
            adbNote?.let { (text, warn) -> RowNote(text, warn) }
        }
        if (enabled && source != SpeedVolumeSource.VEHICLE && !locationGranted) {
            GroupRow(Modifier.groupDivider(), spacing = 8.dp) {
                RowHeader(stringResource(R.string.settings_speed_location), stringResource(R.string.settings_speed_location_hint))
                ActionButton(
                    stringResource(R.string.settings_speed_location_allow),
                    onClick = {
                        locationPermission.launch(
                            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
                        )
                    },
                )
                RowNote(stringResource(R.string.settings_speed_location_missing), warn = false)
            }
        }
    }
}

@Composable
private fun SpeedSliderRow(
    title: String,
    hint: String,
    value: Int,
    min: Int,
    max: Int,
    label: String,
    onFinished: (() -> Unit)? = null,
    onChange: (Int) -> Unit,
) {
    val compact = LocalCompact.current
    GroupRow {
        RowHeader(title, hint)
        Row(
            Modifier
                .fillMaxWidth()
                .padding(top = if (compact) 4.dp else 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Slider(
                value = value.coerceIn(min, max).toFloat(),
                onValueChange = { onChange(it.roundToInt().coerceIn(min, max)) },
                valueRange = min.toFloat()..max.toFloat(),
                steps = (max - min - 1).coerceAtLeast(0),
                onValueChangeFinished = onFinished,
                modifier = Modifier.weight(1f),
                colors = SliderDefaults.colors(
                    thumbColor = Palette.On,
                    activeTrackColor = Palette.On,
                    inactiveTrackColor = Palette.SegmentBackground,
                ),
            )
            Spacer(Modifier.width(12.dp))
            Text(
                text = label,
                style = UiType.option(compact),
                color = Palette.Text,
                modifier = Modifier.width(104.dp),
            )
        }
    }
}

private fun speedStatusText(context: Context, status: SpeedVolumeStatus): String {
    if (!status.running) return context.getString(R.string.settings_speed_status_idle)
    return when (status.source) {
        SpeedActiveSource.VEHICLE -> context.getString(
            R.string.settings_speed_status_vehicle,
            status.speedKmh,
            status.gainDb,
        )
        SpeedActiveSource.LOCATION -> context.getString(
            R.string.settings_speed_status_location,
            status.speedKmh,
            status.gainDb,
        )
        SpeedActiveSource.HELD -> context.getString(
            R.string.settings_speed_status_held,
            status.speedKmh,
            status.gainDb,
        )
        SpeedActiveSource.NONE, SpeedActiveSource.OFF -> {
            val lines = ArrayList<String>()
            lines += context.getString(R.string.settings_speed_status_none)
            val vehicle = status.vehicle
            if (vehicle != null) {
                lines += context.getString(
                    R.string.settings_speed_status_vehicle_detail,
                    adbReadingText(context, vehicle),
                )
            }
            status.locationError?.let {
                lines += context.getString(R.string.settings_speed_status_location_detail, it)
            }
            lines.joinToString("\n")
        }
    }
}

private fun speedProbeNote(context: Context, result: SpeedVolumeProbe.Result): Pair<String, Boolean> {
    val lines = ArrayList<String>()
    lines += context.getString(R.string.settings_speed_probe_vehicle, adbReadingText(context, result.vehicle))
    lines += context.getString(
        R.string.settings_speed_probe_location,
        when {
            !result.locationStarted -> context.getString(
                R.string.settings_speed_probe_location_failure,
                result.locationFailure ?: context.getString(R.string.settings_speed_probe_location_unknown),
            )
            result.locationKmh != null -> context.getString(
                R.string.settings_speed_probe_location_started,
                result.locationKmh,
            )
            else -> context.getString(
                R.string.settings_speed_probe_location_no_fix,
                (result.millis / 1000).toInt(),
            )
        },
    )
    // 没有 ADB 授权不算错；只有两路都拿不到速度时，才用提醒色说明这次试读没成功。
    val warn = result.vehicle.kmh == null && result.locationKmh == null
    return lines.joinToString("\n") to warn
}

/** ADB 状态文案；调用方自己负责只在用户主动点击时才传 mayAsk。 */
private fun adbReadingText(context: Context, reading: BydSpeedReading): String = when (reading.status) {
    BydSpeedStatus.READY -> if (reading.kmh != null) {
        context.getString(R.string.settings_speed_adb_ready_speed, reading.kmh)
    } else {
        context.getString(R.string.settings_speed_adb_no_speed)
    }
    BydSpeedStatus.ADB_OFF -> context.getString(R.string.settings_speed_adb_adb_off)
    BydSpeedStatus.NOT_APPROVED -> context.getString(R.string.settings_speed_adb_not_approved)
    BydSpeedStatus.TLS_ONLY -> context.getString(R.string.settings_speed_adb_tls_only)
    BydSpeedStatus.FAILED -> context.getString(R.string.settings_speed_adb_failed)
}

private fun adbReadingNote(context: Context, reading: BydSpeedReading): Pair<String, Boolean> =
    adbReadingText(context, reading) to false

private fun hasLocationPermission(context: Context): Boolean {
    val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
        PackageManager.PERMISSION_GRANTED
    val coarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
        PackageManager.PERMISSION_GRANTED
    return fine || coarse
}
