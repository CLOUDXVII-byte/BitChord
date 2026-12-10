package com.squigeq.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.squigeq.dsp.FreqGrid
import com.squigeq.model.Band
import com.squigeq.model.BandLimits
import com.squigeq.ui.theme.MonoFamily
import com.squigeq.ui.theme.Palette
import java.util.Locale
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow

private const val LOG_MIN = 1.30103f      // log10(20)
private const val LOG_MAX = 4.30103f      // log10(20000)
private const val MIN_SPAN = 0.42f
private const val MAX_SPAN = LOG_MAX - LOG_MIN

private val ISO_FREQS = doubleArrayOf(
    20.0, 31.5, 50.0, 63.0, 80.0, 100.0, 125.0, 160.0, 200.0, 250.0,
    315.0, 400.0, 500.0, 630.0, 800.0, 1000.0, 1250.0, 1600.0, 2000.0, 2500.0,
    3150.0, 4000.0, 5000.0, 6300.0, 8000.0, 10000.0, 12500.0, 16000.0, 20000.0,
)

private val MAJOR_FREQS = setOf(
    20.0, 50.0, 100.0, 200.0, 500.0, 1000.0, 2000.0, 5000.0, 10000.0, 20000.0,
)

/**
 * The frequency-response canvas: raw measurement, target, the resulting EQ'd
 * curve, and one draggable node per band.
 *
 * A pointer that lands on a node drags that band (X = log frequency, Y = gain).
 * Anywhere else, one finger pans the frequency window and two fingers
 * pinch-zoom it around their centroid. Double-tap resets the view.
 */
@Composable
fun FrGraph(
    raw: DoubleArray?,
    target: DoubleArray?,
    eq: DoubleArray,
    bands: List<Band>,
    referenceSpl: Double,
    splView: Boolean,
    selectedBandId: Long?,
    onSelectBand: (Long?) -> Unit,
    onBandChange: (Long, Double, Double) -> Unit,
    limitHz: Double = BandLimits.MAX_FREQ,
    modifier: Modifier = Modifier,
) {
    val textMeasurer = rememberTextMeasurer()
    val density = LocalDensity.current

    var viewStart by remember { mutableFloatStateOf(LOG_MIN) }
    var viewEnd by remember { mutableFloatStateOf(LOG_MAX) }

    val currentBands by rememberUpdatedState(bands)
    val currentRaw by rememberUpdatedState(raw)
    val currentEq by rememberUpdatedState(eq)
    val currentSpl by rememberUpdatedState(splView)
    val currentRef by rememberUpdatedState(referenceSpl)
    val currentOnSelect by rememberUpdatedState(onSelectBand)
    val currentOnChange by rememberUpdatedState(onBandChange)

    val padLeft = with(density) { 38.dp.toPx() }
    val padRight = with(density) { 10.dp.toPx() }
    val padTop = with(density) { 30.dp.toPx() }
    val padBottom = with(density) { 22.dp.toPx() }

    val axisStyle = TextStyle(fontFamily = MonoFamily, fontSize = 8.sp, color = Palette.TextFaint)
    val tooltipStyle = TextStyle(
        fontFamily = MonoFamily,
        fontSize = 9.sp,
        fontWeight = FontWeight.Medium,
        color = Palette.TextPrimary,
        lineHeight = 12.sp,
    )

    fun xFor(logF: Double, width: Float): Float =
        padLeft + ((logF - viewStart) / (viewEnd - viewStart)).toFloat() * (width - padLeft - padRight)

    fun logFor(x: Float, width: Float): Double =
        (viewStart + ((x - padLeft) / (width - padLeft - padRight)) * (viewEnd - viewStart)).toDouble()

    fun yFor(db: Double, height: Float): Float {
        val top = padTop
        val bottom = height - padBottom
        val t = if (currentSpl) (100.0 - db) / 60.0 else (15.0 - db) / 30.0
        return top + t.toFloat() * (bottom - top)
    }

    fun sample(values: DoubleArray?, freq: Double): Double {
        if (values == null || values.size < 2) return 0.0
        val t = (ln(freq) - ln(20.0)) / (ln(20000.0) - ln(20.0)) * (values.size - 1)
        val index = floor(t).toInt().coerceIn(0, values.size - 2)
        val fraction = t - index
        return values[index] * (1.0 - fraction) + values[index + 1] * fraction
    }

    fun nodeY(band: Band, height: Float): Float {
        val base = sample(currentRaw, band.freq) + if (currentSpl) currentRef else 0.0
        return yFor(base + sample(currentEq, band.freq), height)
    }

    fun hitTest(position: Offset, width: Float, height: Float): Band? {
        var best: Band? = null
        var bestDistance = with(density) { 26.dp.toPx() }
        for (band in currentBands) {
            val x = xFor(log10(band.freq), width)
            val y = nodeY(band, height)
            val distance = hypot(position.x - x, position.y - y)
            if (distance < bestDistance) {
                bestDistance = distance
                best = band
            }
        }
        return best
    }

    fun clampView(start: Float, span: Float): Pair<Float, Float> {
        val newSpan = span.coerceIn(MIN_SPAN, MAX_SPAN)
        val newStart = start.coerceIn(LOG_MIN, LOG_MAX - newSpan)
        return newStart to (newStart + newSpan)
    }

    val gestureModifier = Modifier
        .pointerInput(Unit) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                val width = size.width.toFloat()
                val height = size.height.toFloat()
                val band = hitTest(down.position, width, height)

                if (band != null) {
                    currentOnSelect(band.id)
                    down.consume()
                    val startGain = band.gain
                    val startLog = log10(band.freq)
                    val startX = down.position.x
                    val startY = down.position.y
                    val plotHeight = (height - padTop - padBottom).coerceAtLeast(1f)
                    val dbPerPixel = if (currentSpl) 60.0 / plotHeight else 30.0 / plotHeight
                    val logPerPixel = (viewEnd - viewStart) /
                        (width - padLeft - padRight).coerceAtLeast(1f)

                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) break
                        val newLog = startLog + (change.position.x - startX) * logPerPixel
                        val newFreq = 10.0.pow(newLog).coerceIn(20.0, 20000.0)
                        val newGain = (startGain - (change.position.y - startY) * dbPerPixel)
                            .coerceIn(-24.0, 24.0)
                        currentOnChange(band.id, newFreq, newGain)
                        change.consume()
                    }
                } else {
                    var previousCentroid: Offset? = null
                    var previousDistance = 0f

                    fun panBy(dx: Float) {
                        val span = viewEnd - viewStart
                        val shift = -dx / (width - padLeft - padRight).coerceAtLeast(1f) * span
                        val (newStart, newEnd) = clampView(viewStart + shift, span)
                        viewStart = newStart
                        viewEnd = newEnd
                    }

                    while (true) {
                        val event = awaitPointerEvent()
                        val pressed = event.changes.filter { it.pressed }
                        if (pressed.isEmpty()) break
                        val centroid = pressed.fold(Offset.Zero) { acc, change ->
                            acc + change.position
                        } / pressed.size.toFloat()

                        if (pressed.size >= 2) {
                            val distance = (pressed[0].position - pressed[1].position).getDistance()
                            if (previousCentroid != null && previousDistance > 0f && distance > 0f) {
                                val zoom = distance / previousDistance
                                val anchor = logFor(centroid.x, width)
                                val span = viewEnd - viewStart
                                val newSpan = (span / zoom).coerceIn(MIN_SPAN, MAX_SPAN)
                                val newStart = anchor - (anchor - viewStart) * (newSpan / span)
                                val (clampedStart, clampedEnd) = clampView(newStart.toFloat(), newSpan)
                                viewStart = clampedStart
                                viewEnd = clampedEnd
                                panBy(centroid.x - previousCentroid!!.x)
                            }
                            previousDistance = distance
                        } else if (previousCentroid != null) {
                            panBy(centroid.x - previousCentroid!!.x)
                        }
                        previousCentroid = centroid
                        pressed.forEach { it.consume() }
                    }
                }
            }
        }
        .pointerInput(Unit) {
            detectTapGestures(
                onDoubleTap = {
                    viewStart = LOG_MIN
                    viewEnd = LOG_MAX
                },
                onTap = { position ->
                    val width = size.width.toFloat()
                    val height = size.height.toFloat()
                    if (hitTest(position, width, height) == null) currentOnSelect(null)
                },
            )
        }

    Canvas(modifier = modifier.then(gestureModifier)) {
        val width = size.width
        val height = size.height
        val plotLeft = padLeft
        val plotRight = width - padRight
        val plotTop = padTop
        val plotBottom = height - padBottom
        val plotWidth = plotRight - plotLeft
        val plotHeight = plotBottom - plotTop
        if (plotWidth <= 1f || plotHeight <= 1f) return@Canvas

        // ---- grid ----
        for (freq in ISO_FREQS) {
            val logF = log10(freq)
            if (logF < viewStart || logF > viewEnd) continue
            val x = xFor(logF, width)
            val major = freq in MAJOR_FREQS
            drawLine(
                color = if (major) Palette.Border else Palette.Border.copy(alpha = 0.45f),
                start = Offset(x, plotTop),
                end = Offset(x, plotBottom),
                strokeWidth = if (major) 1.1f else 0.7f,
            )
            if (major) {
                val layout = textMeasurer.measure(AnnotatedString(formatFrequencyShort(freq)), axisStyle)
                drawText(
                    textLayoutResult = layout,
                    topLeft = Offset(x - layout.size.width / 2f, plotBottom + 6.dp.toPx()),
                )
            }
        }

        val horizontalValues = if (splView) {
            (40..100 step 10).map { it.toDouble() }
        } else {
            listOf(-15.0, -10.0, -5.0, 0.0, 5.0, 10.0, 15.0)
        }
        for (db in horizontalValues) {
            val y = yFor(db, height)
            val isZero = if (splView) db == 60.0 else db == 0.0
            drawLine(
                color = if (isZero) {
                    Palette.TextFaint.copy(alpha = 0.55f)
                } else {
                    Palette.Border.copy(alpha = 0.45f)
                },
                start = Offset(plotLeft, y),
                end = Offset(plotRight, y),
                strokeWidth = if (isZero) 1.2f else 0.7f,
            )
            val label = if (splView) {
                db.toInt().toString()
            } else {
                if (db == 0.0) "0" else String.format(Locale.US, "%+.0f", db)
            }
            val layout = textMeasurer.measure(AnnotatedString(label), axisStyle)
            drawText(
                textLayoutResult = layout,
                topLeft = Offset(
                    plotLeft - 6.dp.toPx() - layout.size.width,
                    y - layout.size.height / 2f,
                ),
            )
        }

        // ---- correction limit ----
        if (limitHz < BandLimits.MAX_FREQ) {
            val limitLog = log10(limitHz)
            if (limitLog >= viewStart && limitLog <= viewEnd) {
                val limitX = xFor(limitLog, width)
                val regionWidth = (plotRight - limitX).coerceAtLeast(0f)
                if (regionWidth > 0f) {
                    drawRect(
                        color = Palette.Crimson.copy(alpha = 0.045f),
                        topLeft = Offset(limitX, plotTop),
                        size = Size(regionWidth, plotHeight),
                    )
                }
                drawLine(
                    color = Palette.Crimson.copy(alpha = 0.55f),
                    start = Offset(limitX, plotTop),
                    end = Offset(limitX, plotBottom),
                    strokeWidth = 1.2f,
                    pathEffect = PathEffect.dashPathEffect(
                        floatArrayOf(4.dp.toPx(), 4.dp.toPx()),
                        0f,
                    ),
                )
                if (regionWidth > 52.dp.toPx()) {
                    val layout = textMeasurer.measure(
                        AnnotatedString("NO CORRECTION"),
                        TextStyle(fontFamily = MonoFamily, fontSize = 7.sp, color = Palette.Crimson),
                    )
                    drawText(
                        textLayoutResult = layout,
                        topLeft = Offset(limitX + 5.dp.toPx(), plotTop + 3.dp.toPx()),
                    )
                }
            }
        }

        // ---- curves ----
        val offset = if (splView) referenceSpl else 0.0
        val eqCurve = if (raw != null && eq.size == raw.size) {
            DoubleArray(raw.size) { raw[it] + eq[it] }
        } else {
            null
        }

        fun pathFor(values: DoubleArray?): Path? {
            if (values == null) return null
            val path = Path()
            var started = false
            for (i in values.indices) {
                val freq = FreqGrid.DISPLAY.freqs[i]
                val logF = log10(freq)
                if (logF < viewStart || logF > viewEnd) continue
                val x = xFor(logF, width)
                val y = yFor(values[i] + offset, height)
                if (!started) {
                    path.moveTo(x, y)
                    started = true
                } else {
                    path.lineTo(x, y)
                }
            }
            return if (started) path else null
        }

        clipRect(plotLeft, plotTop, plotRight, plotBottom) {
            val rawPath = pathFor(raw)
            if (rawPath != null) {
                drawPath(
                    path = rawPath,
                    color = Palette.Silver.copy(alpha = 0.85f),
                    style = Stroke(
                        width = 1.5.dp.toPx(),
                        cap = StrokeCap.Round,
                        join = StrokeJoin.Round,
                    ),
                )
            }

            val targetPath = pathFor(target)
            if (targetPath != null) {
                drawPath(
                    path = targetPath,
                    color = Palette.Cyan.copy(alpha = 0.9f),
                    style = Stroke(
                        width = 1.4.dp.toPx(),
                        cap = StrokeCap.Round,
                        join = StrokeJoin.Round,
                        pathEffect = PathEffect.dashPathEffect(
                            floatArrayOf(6.dp.toPx(), 5.dp.toPx()),
                            0f,
                        ),
                    ),
                )
            }

            val eqPath = pathFor(eqCurve)
            if (eqPath != null) {
                val fill = Path().apply {
                    addPath(eqPath)
                    lineTo(plotRight, plotBottom)
                    lineTo(plotLeft, plotBottom)
                    close()
                }
                drawPath(
                    path = fill,
                    brush = Brush.verticalGradient(
                        colors = listOf(Palette.Crimson.copy(alpha = 0.16f), Color.Transparent),
                        startY = plotTop,
                        endY = plotBottom,
                    ),
                )
                drawPath(
                    path = eqPath,
                    color = Palette.Crimson.copy(alpha = 0.16f),
                    style = Stroke(
                        width = 8.dp.toPx(),
                        cap = StrokeCap.Round,
                        join = StrokeJoin.Round,
                    ),
                )
                drawPath(
                    path = eqPath,
                    color = Palette.Crimson,
                    style = Stroke(
                        width = 2.5.dp.toPx(),
                        cap = StrokeCap.Round,
                        join = StrokeJoin.Round,
                    ),
                )
            }
        }

        // ---- band nodes ----
        val nodeRadius = 4.5.dp.toPx()
        for (band in bands) {
            val logF = log10(band.freq)
            if (logF < viewStart || logF > viewEnd) continue
            val x = xFor(logF, width)
            val y = nodeY(band, height)
            val selected = band.id == selectedBandId
            val clamped = band.freq > limitHz
            val nodeColor = when {
                clamped -> Palette.TextFaint
                selected -> Palette.Cyan
                else -> Palette.Amber
            }
            drawLine(
                color = nodeColor.copy(alpha = if (clamped) 0.12f else 0.22f),
                start = Offset(x, y),
                end = Offset(x, plotBottom),
                strokeWidth = 1f,
            )
            if (selected) {
                drawCircle(
                    color = nodeColor.copy(alpha = if (clamped) 0.15f else 0.30f),
                    radius = 12.dp.toPx(),
                    center = Offset(x, y),
                )
                drawCircle(
                    color = nodeColor,
                    radius = 9.5.dp.toPx(),
                    center = Offset(x, y),
                    style = Stroke(width = 1.2.dp.toPx()),
                )
            }
            drawCircle(
                color = Palette.Background,
                radius = nodeRadius + 1.6.dp.toPx(),
                center = Offset(x, y),
            )
            drawCircle(
                color = nodeColor.copy(alpha = if (clamped) 0.45f else 1f),
                radius = nodeRadius,
                center = Offset(x, y),
            )
        }

        // ---- selected-band tooltip ----
        val selectedBand = bands.firstOrNull { it.id == selectedBandId }
        if (selectedBand != null) {
            val logF = log10(selectedBand.freq)
            if (logF >= viewStart && logF <= viewEnd) {
                val x = xFor(logF, width)
                val y = nodeY(selectedBand, height)
                val text = buildString {
                    append("BAND ")
                    append(bands.indexOf(selectedBand) + 1)
                    append(" · ")
                    append(selectedBand.type.shortLabel)
                    if (selectedBand.freq > limitHz) append(" · CLAMPED")
                    append('\n')
                    append(formatFrequency(selectedBand.freq))
                    append("   ")
                    append(formatGain(selectedBand.gain))
                    append("   Q ")
                    append(formatQ(selectedBand.q))
                }
                val layout = textMeasurer.measure(AnnotatedString(text), tooltipStyle)
                val horizontalPadding = 8.dp.toPx()
                val verticalPadding = 6.dp.toPx()
                val boxWidth = layout.size.width + horizontalPadding * 2
                val boxHeight = layout.size.height + verticalPadding * 2
                val left = (x - boxWidth / 2f).coerceIn(
                    plotLeft,
                    (plotRight - boxWidth).coerceAtLeast(plotLeft),
                )
                var top = y - boxHeight - 14.dp.toPx()
                if (top < plotTop) {
                    top = (y + 14.dp.toPx()).coerceAtMost(plotBottom - boxHeight)
                }
                drawRoundRect(
                    color = Palette.CardElevated.copy(alpha = 0.97f),
                    topLeft = Offset(left, top),
                    size = Size(boxWidth, boxHeight),
                    cornerRadius = CornerRadius(8.dp.toPx()),
                )
                drawRoundRect(
                    color = Palette.Border,
                    topLeft = Offset(left, top),
                    size = Size(boxWidth, boxHeight),
                    cornerRadius = CornerRadius(8.dp.toPx()),
                    style = Stroke(width = 1.dp.toPx()),
                )
                drawText(
                    textLayoutResult = layout,
                    topLeft = Offset(left + horizontalPadding, top + verticalPadding),
                )
            }
        }

        // ---- empty state ----
        if (raw == null) {
            val layout = textMeasurer.measure(
                AnnotatedString("Select a headphone to begin"),
                TextStyle(fontFamily = MonoFamily, fontSize = 10.sp, color = Palette.TextSecondary),
            )
            drawText(
                textLayoutResult = layout,
                topLeft = Offset(
                    plotLeft + (plotWidth - layout.size.width) / 2f,
                    plotTop + (plotHeight - layout.size.height) / 2f,
                ),
            )
        }
    }
}
