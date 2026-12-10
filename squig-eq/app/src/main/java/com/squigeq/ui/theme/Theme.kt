package com.squigeq.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import com.squigeq.R

object Palette {
    val Background = Color(0xFF0A0B0E)
    val Card = Color(0xFF13161C)
    val CardElevated = Color(0xFF171B22)
    val Border = Color(0xFF1E232D)

    val TextPrimary = Color(0xFFE6EAF2)
    val TextSecondary = Color(0xFF8A93A6)
    val TextFaint = Color(0xFF5B6474)

    val Silver = Color(0xFFE2E8F0)
    val Cyan = Color(0xFF38BDF8)
    val Crimson = Color(0xFFF43F5E)
    val Amber = Color(0xFFF59E0B)
    val Green = Color(0xFF34D399)
    val Red = Color(0xFFFB7185)
}

val MonoFamily = FontFamily(
    Font(R.font.jetbrains_mono_regular, FontWeight.Normal),
    Font(R.font.jetbrains_mono_medium, FontWeight.Medium),
    Font(R.font.jetbrains_mono_semibold, FontWeight.SemiBold),
)

fun mono(
    size: TextUnit,
    weight: FontWeight = FontWeight.Medium,
    color: Color = Palette.TextPrimary,
): TextStyle = TextStyle(
    fontFamily = MonoFamily,
    fontSize = size,
    fontWeight = weight,
    color = color,
    letterSpacing = 0.sp,
)

private val StudioTypography = Typography(
    titleLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 20.sp,
        letterSpacing = (-0.3).sp,
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 15.sp,
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 13.sp,
    ),
    bodySmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 11.sp,
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 10.sp,
        letterSpacing = 0.6.sp,
    ),
)

@Composable
fun SquigEqTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Palette.Cyan,
            onPrimary = Palette.Background,
            secondary = Palette.Crimson,
            onSecondary = Palette.Background,
            background = Palette.Background,
            onBackground = Palette.TextPrimary,
            surface = Palette.Card,
            onSurface = Palette.TextPrimary,
            surfaceVariant = Palette.CardElevated,
            onSurfaceVariant = Palette.TextSecondary,
            outline = Palette.Border,
            error = Palette.Red,
            onError = Palette.Background,
        ),
        typography = StudioTypography,
        content = content,
    )
}
