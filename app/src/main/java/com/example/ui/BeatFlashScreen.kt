package com.example.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Equalizer
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.FlashlightOff
import androidx.compose.material.icons.rounded.FlashlightOn
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.audio.FlashConfig
import com.example.audio.FlashSyncMode
import com.example.audio.FrequencyBandTarget
import com.example.ui.theme.JetBrainsMonoFamily
import kotlin.math.roundToInt

@Composable
fun BeatFlashScreen(
    uiState: BeatFlashUiState,
    onStartStopClick: () -> Unit,
    onSensitivityChange: (Float) -> Unit,
    onSyncModeChange: (FlashSyncMode) -> Unit,
    onFrequencyTargetChange: (FrequencyBandTarget) -> Unit,
    onMinPowerChange: (Float) -> Unit,
    onMaxPowerChange: (Float) -> Unit,
    onResponseSpeedChange: (Float) -> Unit,
    onTestFlashClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val animatedEnergy by animateFloatAsState(
        targetValue = uiState.bassEnergy,
        animationSpec = spring(stiffness = Spring.StiffnessMedium),
        label = "bass_energy_anim",
    )
    val animatedIntensity by animateFloatAsState(
        targetValue = uiState.torchIntensity,
        animationSpec = spring(stiffness = Spring.StiffnessHigh),
        label = "torch_intensity_anim",
    )

    val strobeGlowColor by animateColorAsState(
        targetValue = when {
            uiState.isTorchOn -> lerp(
                MaterialTheme.colorScheme.secondary,
                MaterialTheme.colorScheme.primary,
                animatedIntensity.coerceIn(0.2f, 1f),
            )
            uiState.isListening -> MaterialTheme.colorScheme.secondary
            else -> MaterialTheme.colorScheme.outline
        },
        animationSpec = spring(stiffness = Spring.StiffnessHigh),
        label = "strobe_glow_color",
    )

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets.safeDrawing,
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState()),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 600.dp)
                    .padding(horizontal = 20.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                HeaderRow(uiState = uiState, accentColor = strobeGlowColor)

                VisualizerDeck(
                    uiState = uiState,
                    animatedEnergy = animatedEnergy,
                    animatedIntensity = animatedIntensity,
                    accentColor = strobeGlowColor,
                )

                StatusCard(
                    statusText = stringResource(id = uiState.statusResId),
                    isListening = uiState.isListening,
                    isTorchOn = uiState.isTorchOn,
                )

                TelemetryRow(uiState = uiState)

                SyncModeCard(
                    selectedMode = uiState.flashConfig.syncMode,
                    onModeSelected = onSyncModeChange,
                )

                SensitivityControlCard(
                    sensitivity = uiState.sensitivity,
                    onSensitivityChange = onSensitivityChange,
                )

                CustomizeFlashCard(
                    config = uiState.flashConfig,
                    supportsVariableBrightness = uiState.supportsVariableBrightness,
                    maxStrengthLevel = uiState.maxStrengthLevel,
                    onFrequencyTargetChange = onFrequencyTargetChange,
                    onMinPowerChange = onMinPowerChange,
                    onMaxPowerChange = onMaxPowerChange,
                    onResponseSpeedChange = onResponseSpeedChange,
                )

                ActionDeck(
                    isListening = uiState.isListening,
                    hasFlashHardware = uiState.hasFlashHardware,
                    onStartStopClick = onStartStopClick,
                    onTestFlashClick = onTestFlashClick,
                )
            }
        }
    }
}

@Composable
private fun HeaderRow(
    uiState: BeatFlashUiState,
    accentColor: Color,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = stringResource(R.string.app_name),
                style = MaterialTheme.typography.headlineMedium,
                color = MaterialTheme.colorScheme.onBackground,
            )
            Text(
                text = stringResource(R.string.tagline),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Surface(
            shape = CircleShape,
            color = accentColor.copy(alpha = 0.14f),
            border = BorderStroke(1.dp, accentColor.copy(alpha = 0.45f)),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(accentColor),
                )
                Text(
                    text = if (uiState.estimatedBpm != null && uiState.isListening) {
                        "${uiState.estimatedBpm} BPM"
                    } else if (uiState.isListening) {
                        "LIVE FFT"
                    } else {
                        "IDLE"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = accentColor,
                )
            }
        }
    }
}

@Composable
private fun VisualizerDeck(
    uiState: BeatFlashUiState,
    animatedEnergy: Float,
    animatedIntensity: Float,
    accentColor: Color,
) {
    val visualizerCd = stringResource(R.string.cd_beat_visualizer)
    val primaryColor = MaterialTheme.colorScheme.primary
    val secondaryColor = MaterialTheme.colorScheme.secondary
    val surfaceVariant = MaterialTheme.colorScheme.surfaceVariant
    val outlineColor = MaterialTheme.colorScheme.outline

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .height(212.dp)
            .semantics { contentDescription = visualizerCd },
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(
            width = 1.dp,
            color = if (uiState.isTorchOn) {
                primaryColor.copy(alpha = (0.35f + 0.55f * animatedIntensity).coerceIn(0.25f, 0.9f))
            } else {
                outlineColor
            },
        ),
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val center = Offset(size.width / 2f, size.height * 0.42f)
                val maxHaloRadius = size.minDimension * 0.48f

                val haloAlpha = if (uiState.isTorchOn) {
                    (0.10f + 0.42f * animatedIntensity).coerceIn(0.08f, 0.52f)
                } else {
                    0.05f + 0.14f * animatedEnergy
                }

                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            accentColor.copy(alpha = haloAlpha),
                            Color.Transparent,
                        ),
                        center = center,
                        radius = maxHaloRadius,
                    ),
                    radius = maxHaloRadius,
                    center = center,
                )

                val baseRingRadius = size.minDimension * 0.21f
                val pulseRadius = baseRingRadius +
                    (maxOf(animatedEnergy, animatedIntensity) * size.minDimension * 0.11f)
                val strokeDp = if (uiState.isTorchOn) (2.5f + 3.5f * animatedIntensity).dp else 2.dp
                drawCircle(
                    color = accentColor.copy(
                        alpha = if (uiState.isTorchOn) {
                            (0.45f + 0.55f * animatedIntensity).coerceIn(0.4f, 1f)
                        } else {
                            0.4f
                        },
                    ),
                    radius = pulseRadius,
                    center = center,
                    style = Stroke(width = strokeDp.toPx()),
                )

                drawCircle(
                    color = if (uiState.isTorchOn) {
                        primaryColor.copy(alpha = (0.08f + 0.28f * animatedIntensity).coerceIn(0.08f, 0.36f))
                    } else {
                        surfaceVariant.copy(alpha = 0.85f)
                    },
                    radius = baseRingRadius * 0.82f,
                    center = center,
                )

                val bands = uiState.spectrumBands
                if (bands.isNotEmpty()) {
                    val horizontalPad = 18.dp.toPx()
                    val bottomPad = 16.dp.toPx()
                    val maxBarHeight = size.height * 0.26f
                    val availableWidth = size.width - (horizontalPad * 2f)
                    val gap = 4.dp.toPx()
                    val barWidth = ((availableWidth - gap * (bands.size - 1)) / bands.size)
                        .coerceAtLeast(2.dp.toPx())

                    bands.forEachIndexed { index, rawLevel ->
                        val level = if (uiState.isListening) rawLevel.coerceIn(0.06f, 1f) else 0.06f
                        val barHeight = level * maxBarHeight
                        val x = horizontalPad + index * (barWidth + gap)
                        val y = size.height - bottomPad - barHeight
                        val isBassBand = index < 6
                        val barColor = when {
                            uiState.isTorchOn && isBassBand -> lerp(
                                secondaryColor,
                                primaryColor,
                                animatedIntensity.coerceIn(0.15f, 1f),
                            )
                            isBassBand -> secondaryColor
                            else -> secondaryColor.copy(alpha = 0.45f)
                        }
                        drawRoundRect(
                            color = barColor,
                            topLeft = Offset(x, y),
                            size = Size(barWidth, barHeight),
                            cornerRadius = CornerRadius(barWidth / 2f, barWidth / 2f),
                        )
                    }
                }
            }

            Box(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 46.dp)
                    .size(56.dp),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = if (uiState.isTorchOn) {
                        Icons.Rounded.FlashlightOn
                    } else if (uiState.isListening) {
                        Icons.Rounded.GraphicEq
                    } else {
                        Icons.Rounded.FlashlightOff
                    },
                    contentDescription = null,
                    tint = if (uiState.isTorchOn) {
                        lerp(MaterialTheme.colorScheme.onSurface, primaryColor, animatedIntensity.coerceIn(0.25f, 1f))
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                    modifier = Modifier.size(30.dp),
                )
            }
        }
    }
}

@Composable
private fun StatusCard(
    statusText: String,
    isListening: Boolean,
    isTorchOn: Boolean,
) {
    val accent = when {
        isTorchOn -> MaterialTheme.colorScheme.primary
        isListening -> MaterialTheme.colorScheme.secondary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.Bolt,
                contentDescription = null,
                tint = accent,
                modifier = Modifier.size(20.dp),
            )
            Text(
                text = statusText,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.testTag("status_text"),
            )
        }
    }
}

@Composable
private fun TelemetryRow(uiState: BeatFlashUiState) {
    val energyPercent = (uiState.bassEnergy * 100f).roundToInt().coerceIn(0, 100)
    val powerPercent = (uiState.torchIntensity * 100f).roundToInt().coerceIn(0, 100)
    val torchLabel = when {
        !uiState.hasFlashHardware -> stringResource(R.string.torch_unavailable)
        uiState.isTorchOn -> stringResource(R.string.torch_on)
        else -> stringResource(R.string.torch_off)
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        TelemetryTile(
            label = stringResource(R.string.label_bass_energy),
            value = "$energyPercent%",
            accentColor = MaterialTheme.colorScheme.secondary,
            modifier = Modifier.weight(1f),
        )
        TelemetryTile(
            label = stringResource(R.string.label_flash_power),
            value = "$powerPercent%",
            accentColor = MaterialTheme.colorScheme.primary,
            modifier = Modifier.weight(1f),
        )
        TelemetryTile(
            label = stringResource(R.string.label_beats_count),
            value = uiState.beatsDetected.toString(),
            accentColor = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
        TelemetryTile(
            label = stringResource(R.string.label_torch_state),
            value = torchLabel,
            accentColor = if (uiState.isTorchOn) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun TelemetryTile(
    label: String,
    value: String,
    accentColor: Color,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = value,
                style = MaterialTheme.typography.titleMedium.copy(
                    fontFamily = JetBrainsMonoFamily,
                    fontWeight = FontWeight.Bold,
                ),
                color = accentColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun SyncModeCard(
    selectedMode: FlashSyncMode,
    onModeSelected: (FlashSyncMode) -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(R.string.label_sync_mode),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ModeChip(
                    label = stringResource(R.string.mode_song_flow),
                    selected = selectedMode == FlashSyncMode.SONG_FOLLOW,
                    onClick = { onModeSelected(FlashSyncMode.SONG_FOLLOW) },
                    modifier = Modifier
                        .weight(1f)
                        .testTag("mode_song_flow"),
                )
                ModeChip(
                    label = stringResource(R.string.mode_beat_strobe),
                    selected = selectedMode == FlashSyncMode.BEAT_STROBE,
                    onClick = { onModeSelected(FlashSyncMode.BEAT_STROBE) },
                    modifier = Modifier
                        .weight(1f)
                        .testTag("mode_beat_strobe"),
                )
                ModeChip(
                    label = stringResource(R.string.mode_bass_pulse),
                    selected = selectedMode == FlashSyncMode.BASS_PULSE,
                    onClick = { onModeSelected(FlashSyncMode.BASS_PULSE) },
                    modifier = Modifier
                        .weight(1f)
                        .testTag("mode_bass_pulse"),
                )
            }
        }
    }
}

@Composable
private fun SensitivityControlCard(
    sensitivity: Float,
    onSensitivityChange: (Float) -> Unit,
) {
    val percent = (sensitivity * 100f).roundToInt().coerceIn(0, 100)

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Tune,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = stringResource(R.string.label_sensitivity),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }

                Text(
                    text = "$percent%",
                    style = MaterialTheme.typography.labelLarge.copy(fontFamily = JetBrainsMonoFamily),
                    color = MaterialTheme.colorScheme.primary,
                )
            }

            Slider(
                value = sensitivity,
                onValueChange = onSensitivityChange,
                valueRange = 0f..1f,
                colors = SliderDefaults.colors(
                    thumbColor = MaterialTheme.colorScheme.primary,
                    activeTrackColor = MaterialTheme.colorScheme.primary,
                    inactiveTrackColor = MaterialTheme.colorScheme.surfaceVariant,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .minimumInteractiveComponentSize()
                    .testTag("sensitivity_slider"),
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ModeChip(
                    label = stringResource(R.string.preset_chill),
                    selected = percent in 25..45,
                    onClick = { onSensitivityChange(0.35f) },
                    modifier = Modifier.weight(1f),
                )
                ModeChip(
                    label = stringResource(R.string.preset_club),
                    selected = percent in 55..75,
                    onClick = { onSensitivityChange(0.65f) },
                    modifier = Modifier.weight(1f),
                )
                ModeChip(
                    label = stringResource(R.string.preset_strobe),
                    selected = percent >= 82,
                    onClick = { onSensitivityChange(0.90f) },
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun CustomizeFlashCard(
    config: FlashConfig,
    supportsVariableBrightness: Boolean,
    maxStrengthLevel: Int,
    onFrequencyTargetChange: (FrequencyBandTarget) -> Unit,
    onMinPowerChange: (Float) -> Unit,
    onMaxPowerChange: (Float) -> Unit,
    onResponseSpeedChange: (Float) -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(true) }
    val toggleCd = stringResource(R.string.cd_toggle_customize)

    val minPercent = (config.minPower * 100f).roundToInt().coerceIn(0, 50)
    val maxPercent = (config.maxPower * 100f).roundToInt().coerceIn(25, 100)
    val speedLabel = when {
        config.responseSpeed < 0.35f -> stringResource(R.string.speed_smooth)
        config.responseSpeed > 0.72f -> stringResource(R.string.speed_snappy)
        else -> stringResource(R.string.speed_balanced)
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .minimumInteractiveComponentSize()
                    .clickable { expanded = !expanded }
                    .semantics { contentDescription = toggleCd }
                    .padding(horizontal = 16.dp, vertical = 14.dp)
                    .testTag("customize_flash_toggle"),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Equalizer,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.secondary,
                        modifier = Modifier.size(18.dp),
                    )
                    Column {
                        Text(
                            text = stringResource(R.string.label_customize_flash),
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = if (supportsVariableBrightness) {
                                stringResource(R.string.hardware_dimming_format, maxStrengthLevel)
                            } else {
                                stringResource(R.string.hardware_adaptive_pwm)
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                Icon(
                    imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outline)

                    Text(
                        text = stringResource(R.string.label_frequency_target),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        ModeChip(
                            label = stringResource(R.string.freq_bass_sub),
                            selected = config.frequencyTarget == FrequencyBandTarget.BASS_SUB,
                            onClick = { onFrequencyTargetChange(FrequencyBandTarget.BASS_SUB) },
                            modifier = Modifier.weight(1f),
                        )
                        ModeChip(
                            label = stringResource(R.string.freq_full_song),
                            selected = config.frequencyTarget == FrequencyBandTarget.FULL_SONG,
                            onClick = { onFrequencyTargetChange(FrequencyBandTarget.FULL_SONG) },
                            modifier = Modifier.weight(1f),
                        )
                        ModeChip(
                            label = stringResource(R.string.freq_highs_beat),
                            selected = config.frequencyTarget == FrequencyBandTarget.HIGHS_BEAT,
                            onClick = { onFrequencyTargetChange(FrequencyBandTarget.HIGHS_BEAT) },
                            modifier = Modifier.weight(1f),
                        )
                    }

                    LabeledSliderRow(
                        label = stringResource(R.string.label_min_power),
                        valueText = "$minPercent%",
                        value = config.minPower,
                        valueRange = 0f..0.50f,
                        accentColor = MaterialTheme.colorScheme.secondary,
                        onValueChange = onMinPowerChange,
                        testTag = "min_power_slider",
                    )

                    LabeledSliderRow(
                        label = stringResource(R.string.label_max_power),
                        valueText = "$maxPercent%",
                        value = config.maxPower,
                        valueRange = 0.25f..1.0f,
                        accentColor = MaterialTheme.colorScheme.primary,
                        onValueChange = onMaxPowerChange,
                        testTag = "max_power_slider",
                    )

                    LabeledSliderRow(
                        label = stringResource(R.string.label_response_speed),
                        valueText = speedLabel,
                        value = config.responseSpeed,
                        valueRange = 0f..1f,
                        accentColor = MaterialTheme.colorScheme.secondary,
                        onValueChange = onResponseSpeedChange,
                        testTag = "response_speed_slider",
                    )
                }
            }
        }
    }
}

@Composable
private fun LabeledSliderRow(
    label: String,
    valueText: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    accentColor: Color,
    onValueChange: (Float) -> Unit,
    testTag: String,
) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = valueText,
                style = MaterialTheme.typography.labelLarge.copy(fontFamily = JetBrainsMonoFamily),
                color = accentColor,
            )
        }
        Slider(
            value = value,
            onValueChange = onValueChange,
            valueRange = valueRange,
            colors = SliderDefaults.colors(
                thumbColor = accentColor,
                activeTrackColor = accentColor,
                inactiveTrackColor = MaterialTheme.colorScheme.surfaceVariant,
            ),
            modifier = Modifier
                .fillMaxWidth()
                .minimumInteractiveComponentSize()
                .testTag(testTag),
        )
    }
}

@Composable
private fun ModeChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = {
            Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
        colors = FilterChipDefaults.filterChipColors(
            selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
            selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
        ),
        modifier = modifier.minimumInteractiveComponentSize(),
    )
}

@Composable
private fun ActionDeck(
    isListening: Boolean,
    hasFlashHardware: Boolean,
    onStartStopClick: () -> Unit,
    onTestFlashClick: () -> Unit,
) {
    val startStopCd = stringResource(R.string.cd_start_stop)
    val testFlashCd = stringResource(R.string.cd_test_flash)

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Button(
            onClick = onStartStopClick,
            shape = RoundedCornerShape(16.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = if (isListening) {
                    MaterialTheme.colorScheme.tertiary
                } else {
                    MaterialTheme.colorScheme.primary
                },
                contentColor = MaterialTheme.colorScheme.onPrimary,
            ),
            modifier = Modifier
                .weight(1f)
                .height(56.dp)
                .minimumInteractiveComponentSize()
                .semantics { contentDescription = startStopCd }
                .testTag("start_stop_button"),
        ) {
            Icon(
                imageVector = if (isListening) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
                contentDescription = null,
                modifier = Modifier.size(22.dp),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = stringResource(if (isListening) R.string.action_stop else R.string.action_start),
                style = MaterialTheme.typography.titleMedium,
            )
        }

        if (hasFlashHardware) {
            OutlinedButton(
                onClick = onTestFlashClick,
                shape = RoundedCornerShape(16.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                modifier = Modifier
                    .height(56.dp)
                    .minimumInteractiveComponentSize()
                    .semantics { contentDescription = testFlashCd }
                    .testTag("test_flash_button"),
            ) {
                Icon(
                    imageVector = Icons.Rounded.FlashlightOn,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = stringResource(R.string.action_test_flash),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
}
