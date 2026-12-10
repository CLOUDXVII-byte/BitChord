package com.squigeq.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.squigeq.model.BandLimits
import com.squigeq.ui.theme.Palette
import com.squigeq.ui.theme.mono
import kotlin.math.abs

@Composable
fun CorrectionLimitDialog(
    current: Double,
    onDismiss: () -> Unit,
    onApply: (Double) -> Unit,
) {
    var value by remember(current) {
        mutableFloatStateOf(current.toFloat().coerceIn(1000f, 20000f))
    }
    val active = value < BandLimits.MAX_FREQ

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Palette.Card,
        title = {
            Text("Correction limit", style = mono(14.sp, FontWeight.SemiBold, Palette.TextPrimary))
        },
        text = {
            Column {
                Text(
                    "AutoEQ ignores the error above this frequency. Bands above it are clamped and excluded from exports.",
                    style = mono(9.sp, FontWeight.Normal, Palette.TextSecondary),
                )
                Spacer(Modifier.height(12.dp))
                Text(
                    text = if (active) formatFrequency(value.toDouble()) else "Off · 20 kHz",
                    style = mono(22.sp, FontWeight.SemiBold, if (active) Palette.Cyan else Palette.TextPrimary),
                )
                Slider(
                    value = value,
                    onValueChange = { value = it },
                    valueRange = 1000f..20000f,
                    colors = SliderDefaults.colors(
                        thumbColor = Palette.Cyan,
                        activeTrackColor = Palette.Cyan,
                        inactiveTrackColor = Palette.Border,
                    ),
                )
                Spacer(Modifier.height(4.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(8000.0, 10000.0, 12000.0).forEach { hz ->
                        LimitChip(
                            label = formatFrequencyShort(hz),
                            active = abs(value - hz) < 1f,
                            onClick = { value = hz.toFloat() },
                        )
                    }
                }
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(15000.0, 18000.0).forEach { hz ->
                        LimitChip(
                            label = formatFrequencyShort(hz),
                            active = abs(value - hz) < 1f,
                            onClick = { value = hz.toFloat() },
                        )
                    }
                    LimitChip(
                        label = "OFF",
                        active = !active,
                        onClick = { value = 20000f },
                    )
                }
                Spacer(Modifier.height(10.dp))
                Text(
                    "The graph shades the region above the line. The EQ curve there follows the raw measurement.",
                    style = mono(8.sp, FontWeight.Normal, Palette.TextFaint),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onApply(value.toDouble()) }) {
                Text("Apply", style = mono(11.sp, FontWeight.SemiBold, Palette.Cyan))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel", style = mono(11.sp, FontWeight.Medium, Palette.TextSecondary))
            }
        },
    )
}

@Composable
private fun LimitChip(label: String, active: Boolean, onClick: () -> Unit) {
    Text(
        text = label,
        style = mono(8.sp, FontWeight.SemiBold, if (active) Palette.Background else Palette.TextSecondary),
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(if (active) Palette.Cyan else Palette.CardElevated)
            .border(1.dp, if (active) Palette.Cyan else Palette.Border, RoundedCornerShape(6.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 5.dp),
    )
}
