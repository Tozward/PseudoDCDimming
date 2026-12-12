package xyz.cirno.pseudodcdimming

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MediumTopAppBar
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import top.yukonga.miuix.kmp.basic.ButtonDefaults as MiuixButtonDefaults
import top.yukonga.miuix.kmp.basic.Card as MiuixCard
import top.yukonga.miuix.kmp.basic.Icon as MiuixIcon
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold as MiuixScaffold
import top.yukonga.miuix.kmp.basic.Switch as MiuixSwitch
import top.yukonga.miuix.kmp.basic.Text as MiuixText
import top.yukonga.miuix.kmp.basic.TextButton as MiuixButton
import top.yukonga.miuix.kmp.basic.TextField as MiuixField
import top.yukonga.miuix.kmp.basic.TextFieldDefaults as MiuixFieldDefaults
import top.yukonga.miuix.kmp.basic.TopAppBar as MiuixTopAppBar
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.basic.ArrowRight
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.darkColorScheme as miuixDark
import top.yukonga.miuix.kmp.theme.lightColorScheme as miuixLight
import top.yukonga.miuix.kmp.window.WindowDialog
import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.coroutines.resume

class SettingsUi(private val activity: SettingsActivity) {
    private var state by mutableStateOf<SettingsActivity.ScreenState?>(null)
    private val displayStatus = mutableStateOf<SettingsActivity.Status?>(null)

    fun attach() {
        activity.enableEdgeToEdge()
        activity.setContent {
            val screen = state ?: return@setContent
            val dark = isSystemInDarkTheme()
            if (screen.miuix()) {
                val colors = remember(dark) { if (dark) miuixDark() else miuixLight() }
                MiuixTheme(colors = colors) {
                    SettingsPage(activity, screen, displayStatus, true)
                }
            } else {
                val colors = remember(activity, dark) {
                    if (dark) dynamicDarkColorScheme(activity) else dynamicLightColorScheme(activity)
                }
                MaterialTheme(colorScheme = colors) {
                    SettingsPage(activity, screen, displayStatus, false)
                }
            }
        }
    }

    fun show(value: SettingsActivity.ScreenState) {
        state = value
    }

    fun showStatus(value: SettingsActivity.Status?) {
        displayStatus.value = value
    }
}

private enum class Editor { Percentage, Test, HardwareDimProbe }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsPage(activity: SettingsActivity, state: SettingsActivity.ScreenState,
                         status: State<SettingsActivity.Status?>, miuix: Boolean) {
    var editor by rememberSaveable { mutableStateOf<Editor?>(null) }
    val title = stringResource(R.string.app_name)
    val page: @Composable (PaddingValues) -> Unit = { insets ->
        val pref = state.preference()
        Box(Modifier.fillMaxSize().padding(insets), contentAlignment = Alignment.TopCenter) {
            Column(
                Modifier.widthIn(max = 640.dp).fillMaxWidth().verticalScroll(rememberScrollState())
                    .padding(horizontal = if (miuix) 18.dp else 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (state.errorTitle() != 0) {
                    Group(miuix, error = true) {
                        SettingRow(miuix, stringResource(state.errorTitle()), stringResource(state.errorMessage()))
                    }
                }
                SectionLabel(miuix, stringResource(R.string.settings_header))
                Group(miuix) {
                    ToggleRow(miuix, stringResource(R.string.enable_title), null,
                        pref?.enabled == true, state.editable(), activity::setEnabled)
                    SettingRow(miuix, stringResource(R.string.minimum_brightness_title),
                        pref?.let { percentage(it.minimumOverrideBacklightLevel) + "%" },
                        enabled = state.editable(), action = { editor = Editor.Percentage })
                    ToggleRow(miuix, stringResource(R.string.gain_applied_twice_title),
                        stringResource(R.string.gain_applied_twice_summary), pref?.duplicateApplicationWorkaround == true,
                        state.editable(), activity::setDuplicateGain)
                }
                SectionLabel(miuix, stringResource(R.string.display_measurement))
                Group(miuix) {
                    SettingRow(miuix, stringResource(R.string.white_screen_test),
                        stringResource(if (state.supportsCalibration()) R.string.white_screen_test_summary
                            else R.string.white_screen_test_unavailable),
                        enabled = state.supportsCalibration(), action = { editor = Editor.Test })
                    SettingRow(miuix, stringResource(R.string.hardware_dim_probe_title),
                        stringResource(R.string.hardware_dim_probe_summary),
                        enabled = state.supportsCalibration(), action = { editor = Editor.HardwareDimProbe })
                    state.lastTest()?.let {
                        SettingRow(miuix, stringResource(R.string.last_measurement), describeTest(it))
                    }
                }
                DisplayStatus(miuix, status,
                    state.appliedPreference()?.takeIf { it.enabled }?.minimumOverrideBacklightLevel)
                Group(miuix) {
                    SettingRow(miuix, stringResource(R.string.appearance_title)) {
                        SkinSelector(miuix, activity::useMiuix)
                    }
                }
                SectionLabel(miuix, stringResource(R.string.about_title))
                Group(miuix) {
                    SettingRow(miuix, stringResource(R.string.version_title), BuildConfig.VERSION_NAME)
                    val url = stringResource(R.string.project_url)
                    SettingRow(miuix, stringResource(R.string.project_home_title), action = {
                        try {
                            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                        } catch (_: ActivityNotFoundException) {
                            Toast.makeText(activity, R.string.project_home_unavailable, Toast.LENGTH_SHORT).show()
                        }
                    })
                }
            }
        }
        editor?.let { active ->
            key(active) {
                BrightnessDialog(activity, state, miuix, active) { editor = null }
            }
        }
    }
    if (miuix) {
        val miuixScroll = MiuixScrollBehavior()
        MiuixScaffold(
            modifier = Modifier.nestedScroll(miuixScroll.nestedScrollConnection),
            topBar = { MiuixTopAppBar(title, scrollBehavior = miuixScroll) },
            content = page,
        )
    } else {
        val materialScroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
        Scaffold(
            modifier = Modifier.nestedScroll(materialScroll.nestedScrollConnection),
            topBar = { MediumTopAppBar(title = { Text(title) }, scrollBehavior = materialScroll) },
            content = page,
        )
    }
}

@Composable
private fun DisplayStatus(miuix: Boolean, status: State<SettingsActivity.Status?>,
                          enabledFloor: Float?) {
    val measured = status.value ?: return
    val requested = measured.requested()
    val submitted = measured.submitted()
    val gain = decimal(measured.gain(), 5)
    val usesSystemBrightness = enabledFloor != null && requested != null
            && requested.backlightLevel >= enabledFloor && submitted != null && measured.submissionComplete()
            && submitted.backlightLevel == requested.backlightLevel && measured.gain() == 1.0f
    val gainSummary = if (usesSystemBrightness) stringResource(R.string.gain_at_or_above_floor, gain) else gain
    SectionLabel(miuix, stringResource(R.string.status_header))
    Group(miuix) {
        SettingRow(miuix, stringResource(R.string.target_brightness_title), describeRequest(requested))
        SettingRow(miuix, stringResource(R.string.hal_brightness_title), describeRequest(submitted))
        SettingRow(miuix, stringResource(R.string.sdr_white_point),
            describeChannel(submitted?.sdrBacklightLevel ?: Float.NaN, submitted?.sdrBacklightNits ?: Float.NaN))
        SettingRow(miuix, stringResource(R.string.gain_title), gainSummary)
        SettingRow(miuix, stringResource(R.string.matrix_gain_title),
            stringResource(R.string.matrix_submission, decimal(measured.matrixGain(), 5),
                submissionStatus(measured.submissionComplete(), measured.confirmedByProxy())))
    }
}

@Composable
private fun SectionLabel(miuix: Boolean, label: String) {
    if (miuix) {
        MiuixText(label, Modifier.padding(start = 12.dp, top = 4.dp), fontSize = 14.sp,
            fontWeight = FontWeight.Medium, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
    } else {
        Text(label, Modifier.padding(start = 12.dp, top = 4.dp),
            style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
    }
}

@Composable
private fun Group(miuix: Boolean, error: Boolean = false, content: @Composable ColumnScope.() -> Unit) {
    if (miuix) {
        MiuixCard(modifier = Modifier.fillMaxWidth(), insideMargin = PaddingValues(0.dp), content = content)
    } else {
        val color = if (error) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceContainerLow
        Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = color), content = content)
    }
}

@Composable
private fun SettingRow(
    miuix: Boolean,
    title: String,
    detail: String? = null,
    enabled: Boolean = true,
    action: (() -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    val click = if (action == null) Modifier else Modifier.clickable(enabled = enabled, onClick = action)
    val accessory = trailing ?: if (action != null) {
        @Composable { NavigationChevron(miuix, enabled) }
    } else null
    if (miuix) {
        Row(click.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                MiuixText(title, color = MiuixTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else .45f))
                detail?.let { MiuixText(it, fontSize = 13.sp, color = MiuixTheme.colorScheme.onSurfaceVariantSummary) }
            }
            accessory?.invoke()
        }
    } else {
        ListItem(
            modifier = click,
            headlineContent = { Text(title, color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else .45f)) },
            supportingContent = detail?.let { @Composable { Text(it) } },
            trailingContent = accessory,
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        )
    }
}

@Composable
private fun NavigationChevron(miuix: Boolean, enabled: Boolean) {
    if (miuix) {
        val direction = LocalLayoutDirection.current
        val color = MiuixTheme.colorScheme
        MiuixIcon(
            imageVector = MiuixIcons.Basic.ArrowRight,
            contentDescription = null,
            modifier = Modifier.size(width = 10.dp, height = 16.dp)
                .graphicsLayer { scaleX = if (direction == LayoutDirection.Rtl) -1f else 1f },
            tint = if (enabled) color.onSurfaceVariantActions else color.disabledOnSecondaryVariant,
        )
    } else {
        val color = MaterialTheme.colorScheme
        Icon(
            painter = painterResource(R.drawable.ic_material_chevron_right),
            contentDescription = null,
            modifier = Modifier.size(24.dp),
            tint = if (enabled) color.onSurfaceVariant else color.onSurface.copy(alpha = .38f),
        )
    }
}

@Composable
private fun ToggleRow(miuix: Boolean, title: String, summary: String?, checked: Boolean, enabled: Boolean,
                      onChange: (Boolean) -> Unit) {
    val toggle = Modifier.toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = onChange)
    if (miuix) {
        Box(toggle) {
            SettingRow(true, title, summary, enabled = enabled) {
                MiuixSwitch(checked, onCheckedChange = null, enabled = enabled)
            }
        }
    } else {
        ListItem(
            modifier = toggle,
            enabled = enabled,
            supportingContent = summary?.let { @Composable { Text(it) } },
            trailingContent = { Switch(checked, onCheckedChange = null, enabled = enabled) },
            verticalAlignment = Alignment.CenterVertically,
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        ) { Text(title) }
    }
}

@Composable
private fun SkinSelector(miuix: Boolean, select: (Boolean) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Choice(miuix, "Material 3", selected = !miuix) { select(false) }
        Choice(miuix, "miuix", selected = miuix) { select(true) }
    }
}

@Composable
private fun Choice(miuix: Boolean, title: String, selected: Boolean, click: () -> Unit) {
    if (miuix) {
        MiuixButton(text = title, onClick = click,
            colors = if (selected) MiuixButtonDefaults.textButtonColorsPrimary()
                     else MiuixButtonDefaults.textButtonColors(), minHeight = 42.dp,
            insideMargin = PaddingValues(horizontal = 10.dp, vertical = 6.dp))
    } else {
        FilterChip(selected, click, label = { Text(title) })
    }
}

@Composable
private fun BrightnessDialog(activity: SettingsActivity, state: SettingsActivity.ScreenState,
                             miuix: Boolean, editor: Editor, close: () -> Unit) {
    val defaultLevel = state.preference()?.minimumOverrideBacklightLevel ?: .07f
    var percentInput by rememberSaveable { mutableStateOf(percentage(defaultLevel)) }
    var currentReading by remember(state.resumeCount(), state.supportsCalibration()) {
        mutableStateOf<CalibrationReading?>(null)
    }
    var checkedReading by remember(state.resumeCount(), state.supportsCalibration()) {
        mutableStateOf(!state.supportsCalibration())
    }
    var saveFailed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val saving = editor == Editor.Percentage
    val title = stringResource(when (editor) {
        Editor.Percentage -> R.string.minimum_brightness_title
        Editor.Test -> R.string.white_screen_test
        Editor.HardwareDimProbe -> R.string.hardware_dim_probe_title
    })
    val target = percentInput.replace(',', '.').toFloatOrNull()?.takeIf { it in 0f..100f }?.div(100f)
    val canConfirm = target != null && if (saving) state.editable() else state.supportsCalibration() && target > 0f

    if (!saving) {
        LaunchedEffect(state.resumeCount(), state.supportsCalibration()) {
            if (!state.supportsCalibration()) return@LaunchedEffect
            // Wait for the display to publish the restored system brightness.
            repeat(15) { attempt ->
                if (attempt > 0) delay(120)
                val reading = suspendCancellableCoroutine<CalibrationReading?> { continuation ->
                    activity.readCalibration { continuation.resume(it) }
                }
                if (reading?.available == true) {
                    currentReading = reading
                    checkedReading = true
                    return@LaunchedEffect
                }
            }
            checkedReading = true
        }
    }
    val confirm: () -> Unit = {
        focus.clearFocus()
        if (target != null) {
            if (saving) {
                saveFailed = false
                scope.launch {
                    when (suspendCancellableCoroutine<SettingsActivity.SaveResult> { continuation ->
                        activity.setMinimum(target) { continuation.resume(it) }
                    }) {
                        SettingsActivity.SaveResult.APPLIED -> close()
                        SettingsActivity.SaveResult.FAILED -> saveFailed = true
                        SettingsActivity.SaveResult.INACTIVE -> Unit
                    }
                }
            } else {
                activity.testPercentage(target, editor == Editor.HardwareDimProbe)
            }
        }
    }
    val form: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            val inputLabel = stringResource(R.string.brightness_percent_label)
            val onInput: (String) -> Unit = { value ->
                if (percentagePattern.matches(value)) percentInput = value
            }
            val keyboard = KeyboardOptions(keyboardType = KeyboardType.Decimal)
            val precisionHint = stringResource(R.string.brightness_precision_hint)
            if (miuix) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    MiuixField(percentInput, onInput, modifier = Modifier.fillMaxWidth(), label = inputLabel,
                        keyboardOptions = keyboard, singleLine = true)
                    MiuixText(precisionHint,
                        modifier = Modifier.padding(horizontal = MiuixFieldDefaults.InsideMargin.width),
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        style = MiuixTheme.textStyles.body2)
                }
            } else {
                OutlinedTextField(percentInput, onInput, modifier = Modifier.fillMaxWidth(),
                    label = { Text(inputLabel) }, supportingText = { Text(precisionHint) },
                    keyboardOptions = keyboard, singleLine = true)
            }
            if (saving && saveFailed && state.errorMessage() != 0) {
                DialogBodyText(miuix, stringResource(state.errorMessage()))
            }
            if (!saving) {
                val reading = currentReading
                val live = if (reading?.available == true) describeReading(reading)
                    else stringResource(if (checkedReading) R.string.reading_unavailable else R.string.loading_summary)
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    DialogBodyText(miuix, stringResource(R.string.current_measurement, live))
                    state.lastTest()?.let {
                        DialogBodyText(miuix, stringResource(R.string.previous_measurement, describeTest(it)))
                    }
                }
                DialogBodyText(miuix, stringResource(R.string.white_screen_exit_summary))
            }
        }
    }
    val cancelLabel = stringResource(android.R.string.cancel)
    val confirmLabel = stringResource(if (saving) R.string.save_brightness else R.string.start_white_test)
    if (miuix) {
        WindowDialog(show = true, title = title, onDismissRequest = close) {
            form()
            Row(Modifier.fillMaxWidth().padding(top = 16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                MiuixButton(cancelLabel, onClick = close, modifier = Modifier.weight(1f))
                MiuixButton(confirmLabel, onClick = confirm, modifier = Modifier.weight(1f),
                    enabled = canConfirm, colors = MiuixButtonDefaults.textButtonColorsPrimary())
            }
        }
    } else {
        AlertDialog(
            onDismissRequest = close, title = { Text(title) },
            text = { Box(Modifier.verticalScroll(rememberScrollState())) { form() } },
            dismissButton = { TextButton(onClick = close) { Text(cancelLabel) } },
            confirmButton = { Button(onClick = confirm, enabled = canConfirm) { Text(confirmLabel) } },
        )
    }
}

@Composable
private fun DialogBodyText(miuix: Boolean, text: String) {
    if (miuix) MiuixText(text, color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        style = MiuixTheme.textStyles.body1)
    else Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodyMedium)
}

private val percentagePattern = Regex("""\d{0,3}([.,]\d{0,4})?""")

private fun percentage(value: Float): String =
    if (value.isFinite()) BigDecimal.valueOf(value.toDouble() * 100).setScale(4, RoundingMode.HALF_UP)
        .toPlainString()
    else "—"
private fun decimal(value: Float, digits: Int) = decimal(value.toDouble(), digits)

private fun decimal(value: Double, digits: Int): String =
    if (value.isFinite()) BigDecimal.valueOf(value).setScale(digits, RoundingMode.HALF_UP)
        .stripTrailingZeros().toPlainString()
    else "—"

@Composable
private fun describeRequest(request: BacklightRequest?): String =
    if (request != null) describeChannel(request.backlightLevel, request.backlightNits) else "—"

@Composable
private fun describeChannel(level: Float, nits: Float): String =
    if (level >= 0f && nits >= 0f) {
        stringResource(R.string.brightness_channel_format, percentage(level), decimal(nits, 2))
    } else "—"

@Composable
private fun submissionStatus(complete: Boolean, proxyAccepted: Boolean): String =
    stringResource(when {
        proxyAccepted -> R.string.submission_proxy_accepted
        complete -> R.string.submission_returned
        else -> R.string.submission_pending
    })

@Composable
private fun describeTest(result: SettingsActivity.TestResult): String {
    val reading = describeReading(result.reading())
    return if (result.approximate() && result.requested() in 0f..1f) {
        stringResource(R.string.approximate_test_result, percentage(result.requested()), reading)
    } else reading
}

@Composable
private fun describeReading(reading: CalibrationReading): String {
    val driver = if (reading.driverLevel < 0 ||
        (reading.driverMaximum > 0 && reading.driverLevel > reading.driverMaximum)) {
        stringResource(R.string.reading_unavailable)
    } else if (reading.driverMaximum > 0) "${reading.driverLevel}/${reading.driverMaximum}"
        else reading.driverLevel.toString()
    return stringResource(R.string.calibration_readout,
        describeChannel(reading.totalHalBrightness, reading.totalNits),
        describeChannel(reading.halBrightness, reading.nits), driver,
        decimal(reading.matrixGain, 5), submissionStatus(reading.submissionComplete, reading.confirmedByProxy))
}
