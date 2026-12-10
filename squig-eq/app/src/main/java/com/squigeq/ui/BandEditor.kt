package com.squigeq.ui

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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.squigeq.model.Band
import com.squigeq.model.FilterType
import com.squigeq.ui.components.MiniSlider
import com.squigeq.ui.components.ValueStepper
import com.squigeq.ui.theme.Palette
import com.squigeq.ui.theme.mono
import java.util.Locale
import kotlin.math.exp
import kotlin.math.ln

@Composable
fun BandCard(
    index: Int,
    band: Band,
    clamped: Boolean,
    selected: Boolean,
    onSelect: () -> Unit,
    onChange: ((Band) -> Band) -> Unit,
    onRemove: () -> Unit,
    onEdit: () -> Unit,
) {
    val accent = when {
        clamped -> Palette.TextFaint
        selected -> Palette.Cyan
        else -> Palette.Amber
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (clamped) 0.55f else 1f)
            .clip(RoundedCornerShape(14.dp))
            .background(if (selected) Palette.CardElevated else Palette.Card)
            .border(
                width = 1.dp,
                color = if (selected) Palette.Cyan.copy(alpha = 0.45f) else Palette.Border,
                shape = RoundedCornerShape(14.dp),
            )
            .clickable(onClick = onSelect)
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "BAND ${String.format(Locale.US, "%02d", index + 1)}",
                style = mono(9.sp, FontWeight.SemiBold, accent),
                letterSpacing = 1.1.sp,
            )
            Spacer(Modifier.width(8.dp))
            TypeSelector(band.type) { type -> onChange { it.copy(type = type) } }
            if (clamped) {
                Spacer(Modifier.width(5.dp))
                Text(
                    "CLAMPED",
                    style = mono(7.sp, FontWeight.SemiBold, Palette.Crimson),
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .background(Palette.Crimson.copy(alpha = 0.12f))
                        .padding(horizontal = 5.dp, vertical = 2.dp),
                )
            }
            Spacer(Modifier.weight(1f))
            Icon(
                imageVector = Icons.Rounded.DeleteOutline,
                contentDescription = "Remove band",
                tint = Palette.TextFaint,
                modifier = Modifier
                    .size(18.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .clickable(onClick = onRemove),
            )
        }

        Spacer(Modifier.height(7.dp))

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Column(Modifier.weight(1f)) {
                ValueStepper(
                    label = "FREQ",
                    value = formatFrequency(band.freq),
                    accent = accent,
                    onMinus = { onChange { it.copy(freq = (it.freq / 1.05).coerceAtLeast(20.0)) } },
                    onPlus = { onChange { it.copy(freq = (it.freq * 1.05).coerceAtMost(20000.0)) } },
                    onEdit = onEdit,
                )
                MiniSlider(
                    value = ln(band.freq).toFloat(),
                    range = ln(20.0).toFloat()..ln(20000.0).toFloat(),
                    onChange = { log -> onChange { it.copy(freq = exp(log.toDouble())) } },
                    accent = accent,
                )
            }
            Column(Modifier.weight(1f)) {
                ValueStepper(
                    label = "GAIN",
                    value = formatGain(band.gain),
                    accent = accent,
                    onMinus = { onChange { it.copy(gain = it.gain - 0.1) } },
                    onPlus = { onChange { it.copy(gain = it.gain + 0.1) } },
                    onEdit = onEdit,
                )
                MiniSlider(
                    value = band.gain.toFloat(),
                    range = -24f..24f,
                    onChange = { gain -> onChange { it.copy(gain = gain.toDouble()) } },
                    accent = accent,
                )
            }
            Column(Modifier.weight(1f)) {
                ValueStepper(
                    label = "Q",
                    value = formatQ(band.q),
                    accent = accent,
                    onMinus = { onChange { it.copy(q = it.q / 1.03) } },
                    onPlus = { onChange { it.copy(q = it.q * 1.03) } },
                    onEdit = onEdit,
                )
                MiniSlider(
                    value = ln(band.q).toFloat(),
                    range = ln(0.2).toFloat()..ln(20.0).toFloat(),
                    onChange = { logQ -> onChange { it.copy(q = exp(logQ.toDouble())) } },
                    accent = accent,
                )
            }
        }
    }
}

@Composable
private fun TypeSelector(type: FilterType, onSelect: (FilterType) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        Row(
            modifier = Modifier
                .height(22.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(Palette.Background)
                .border(1.dp, Palette.Border, RoundedCornerShape(6.dp))
                .clickable { expanded = true }
                .padding(horizontal = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(type.shortLabel, style = mono(9.sp, FontWeight.SemiBold, Palette.Cyan))
            Icon(
                imageVector = Icons.Rounded.KeyboardArrowDown,
                contentDescription = null,
                tint = Palette.TextFaint,
                modifier = Modifier.size(12.dp),
            )
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            FilterType.entries.forEach { option ->
                DropdownMenuItem(
                    text = {
                        Text(
                            text = "${option.shortLabel}   ${option.displayName}",
                            style = mono(10.sp, FontWeight.Medium, Palette.TextPrimary),
                        )
                    },
                    onClick = {
                        expanded = false
                        onSelect(option)
                    },
                )
            }
        }
    }
}

@Composable
fun BandEditDialog(
    index: Int,
    band: Band,
    onDismiss: () -> Unit,
    onApply: (Band) -> Unit,
) {
    var frequency by remember(band.id) { mutableStateOf(String.format(Locale.US, "%.0f", band.freq)) }
    var gain by remember(band.id) { mutableStateOf(String.format(Locale.US, "%.2f", band.gain)) }
    var q by remember(band.id) { mutableStateOf(String.format(Locale.US, "%.2f", band.q)) }
    var error by remember(band.id) { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Palette.Card,
        title = {
            Text(
                text = "Band ${String.format(Locale.US, "%02d", index + 1)}",
                style = mono(14.sp, FontWeight.SemiBold, Palette.TextPrimary),
            )
        },
        text = {
            Column {
                OutlinedTextField(
                    value = frequency,
                    onValueChange = { frequency = it; error = null },
                    label = { Text("Frequency (Hz, or 1k / 1.5k)") },
                    singleLine = true,
                    colors = fieldColors(),
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = gain,
                    onValueChange = { gain = it; error = null },
                    label = { Text("Gain (dB, −24 to +24)") },
                    singleLine = true,
                    colors = fieldColors(),
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = q,
                    onValueChange = { q = it; error = null },
                    label = { Text("Q (0.2 to 20)") },
                    singleLine = true,
                    colors = fieldColors(),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (error != null) {
                    Spacer(Modifier.height(8.dp))
                    Text(error!!, style = mono(10.sp, FontWeight.Medium, Palette.Red))
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val parsedFreq = parseFrequency(frequency)
                    val parsedGain = gain.trim().replace(',', '.').toDoubleOrNull()
                    val parsedQ = q.trim().replace(',', '.').toDoubleOrNull()
                    if (parsedFreq == null || parsedFreq !in 20.0..20000.0) {
                        error = "Frequency must be between 20 Hz and 20 kHz"
                        return@TextButton
                    }
                    if (parsedGain == null || parsedGain !in -24.0..24.0) {
                        error = "Gain must be between −24 dB and +24 dB"
                        return@TextButton
                    }
                    if (parsedQ == null || parsedQ !in 0.2..20.0) {
                        error = "Q must be between 0.2 and 20"
                        return@TextButton
                    }
                    onApply(band.copy(freq = parsedFreq, gain = parsedGain, q = parsedQ).clamped())
                },
            ) {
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
private fun fieldColors() = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = Palette.Cyan,
    unfocusedBorderColor = Palette.Border,
    focusedTextColor = Palette.TextPrimary,
    unfocusedTextColor = Palette.TextPrimary,
    cursorColor = Palette.Cyan,
    focusedLabelColor = Palette.Cyan,
    unfocusedLabelColor = Palette.TextSecondary,
    focusedContainerColor = Color.Transparent,
    unfocusedContainerColor = Color.Transparent,
)
