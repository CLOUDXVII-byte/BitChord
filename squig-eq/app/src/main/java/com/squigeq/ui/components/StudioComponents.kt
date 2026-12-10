package com.squigeq.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.squigeq.ui.theme.Palette
import com.squigeq.ui.theme.mono
import kotlin.math.exp
import kotlin.math.ln

@Composable
fun StudioCard(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(18.dp))
            .background(Palette.Card)
            .border(1.dp, Palette.Border, RoundedCornerShape(18.dp)),
        content = content,
    )
}

@Composable
fun SelectorPill(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    accent: Color = Palette.TextSecondary,
) {
    Row(
        modifier = modifier
            .height(32.dp)
            .widthIn(max = 168.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(Palette.CardElevated)
            .border(1.dp, Palette.Border, RoundedCornerShape(16.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = text,
            style = mono(11.sp, FontWeight.Medium, accent),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        Spacer(Modifier.width(4.dp))
        Icon(
            imageVector = Icons.Rounded.KeyboardArrowDown,
            contentDescription = null,
            tint = Palette.TextFaint,
            modifier = Modifier.size(14.dp),
        )
    }
}

@Composable
fun MiniSlider(
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onChange: (Float) -> Unit,
    accent: Color,
    modifier: Modifier = Modifier,
    logarithmic: Boolean = false,
) {
    val fraction = if (logarithmic) {
        val low = ln(range.start.toDouble())
        val high = ln(range.endInclusive.toDouble())
        ((ln(value.coerceIn(range.start, range.endInclusive).toDouble()) - low) / (high - low))
            .coerceIn(0.0, 1.0).toFloat()
    } else {
        ((value.coerceIn(range.start, range.endInclusive) - range.start) /
            (range.endInclusive - range.start)).coerceIn(0f, 1f)
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(18.dp)
            .pointerInput(range, logarithmic) {
                fun update(x: Float) {
                    val t = (x / size.width.toFloat()).coerceIn(0f, 1f).toDouble()
                    val newValue = if (logarithmic) {
                        val low = ln(range.start.toDouble())
                        val high = ln(range.endInclusive.toDouble())
                        exp(low + t * (high - low)).toFloat()
                    } else {
                        (range.start + t * (range.endInclusive - range.start)).toFloat()
                    }
                    onChange(newValue)
                }
                awaitEachGesture {
                    val down = awaitFirstDown()
                    update(down.position.x)
                    down.consume()
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) break
                        update(change.position.x)
                        change.consume()
                    }
                }
            },
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val centerY = size.height / 2f
            val trackHeight = 3.dp.toPx()
            val radius = CornerRadius(trackHeight / 2f)
            drawRoundRect(
                color = Palette.Border,
                topLeft = Offset(0f, centerY - trackHeight / 2f),
                size = Size(size.width, trackHeight),
                cornerRadius = radius,
            )
            drawRoundRect(
                color = accent.copy(alpha = 0.85f),
                topLeft = Offset(0f, centerY - trackHeight / 2f),
                size = Size(size.width * fraction, trackHeight),
                cornerRadius = radius,
            )
            val thumbX = size.width * fraction
            drawCircle(color = Palette.Background, radius = 7.dp.toPx(), center = Offset(thumbX, centerY))
            drawCircle(color = accent, radius = 4.5.dp.toPx(), center = Offset(thumbX, centerY))
            drawCircle(color = Palette.TextPrimary, radius = 1.8.dp.toPx(), center = Offset(thumbX, centerY))
        }
    }
}

@Composable
fun ValueStepper(
    label: String,
    value: String,
    accent: Color,
    onMinus: () -> Unit,
    onPlus: () -> Unit,
    onEdit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier) {
        Text(label, style = mono(8.sp, FontWeight.Medium, Palette.TextFaint), letterSpacing = 1.2.sp)
        Spacer(Modifier.height(3.dp))
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            StepButton(Icons.Rounded.Remove, onMinus)
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(6.dp))
                    .clickable(onClick = onEdit)
                    .padding(vertical = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(value, style = mono(11.sp, FontWeight.SemiBold, accent), maxLines = 1)
            }
            StepButton(Icons.Rounded.Add, onPlus)
        }
    }
}

@Composable
private fun StepButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(20.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(Palette.CardElevated)
            .border(1.dp, Palette.Border, RoundedCornerShape(6.dp))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = null, tint = Palette.TextSecondary, modifier = Modifier.size(13.dp))
    }
}

@Composable
fun LogoMark(modifier: Modifier = Modifier) {
    Canvas(modifier) {
        drawRoundRect(
            color = Palette.CardElevated,
            cornerRadius = CornerRadius(size.width * 0.30f),
        )
        drawRoundRect(
            color = Palette.Border,
            cornerRadius = CornerRadius(size.width * 0.30f),
            style = Stroke(width = 1.dp.toPx()),
        )
        val curve = Path().apply {
            moveTo(size.width * 0.15f, size.height * 0.64f)
            cubicTo(
                size.width * 0.30f, size.height * 0.64f,
                size.width * 0.30f, size.height * 0.33f,
                size.width * 0.48f, size.height * 0.33f,
            )
            cubicTo(
                size.width * 0.64f, size.height * 0.33f,
                size.width * 0.62f, size.height * 0.60f,
                size.width * 0.85f, size.height * 0.60f,
            )
        }
        drawPath(
            path = curve,
            color = Palette.Cyan,
            style = Stroke(width = size.width * 0.085f, cap = StrokeCap.Round),
        )
        drawCircle(
            color = Palette.Crimson,
            radius = size.width * 0.07f,
            center = Offset(size.width * 0.85f, size.height * 0.60f),
        )
    }
}

@Composable
fun LegendItem(
    color: Color,
    label: String,
    modifier: Modifier = Modifier,
    dashed: Boolean = false,
) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Canvas(Modifier.size(width = 14.dp, height = 8.dp)) {
            val y = size.height / 2f
            drawLine(
                color = color,
                start = Offset(0f, y),
                end = Offset(size.width, y),
                strokeWidth = 1.6.dp.toPx(),
                cap = StrokeCap.Round,
                pathEffect = if (dashed) {
                    PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 2.dp.toPx()))
                } else null,
            )
        }
        Spacer(Modifier.width(4.dp))
        Text(label, style = mono(7.5.sp, FontWeight.Medium, Palette.TextSecondary), letterSpacing = 0.7.sp)
    }
}

@Composable
fun MetricPill(
    text: String,
    color: Color,
    modifier: Modifier = Modifier,
    background: Color = Palette.CardElevated,
) {
    Text(
        text = text,
        style = mono(8.sp, FontWeight.SemiBold, color),
        maxLines = 1,
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))
            .background(background)
            .border(1.dp, color.copy(alpha = 0.30f), RoundedCornerShape(6.dp))
            .padding(horizontal = 7.dp, vertical = 3.dp),
    )
}
