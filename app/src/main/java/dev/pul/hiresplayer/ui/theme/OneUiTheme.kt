package dev.pul.hiresplayer.ui.theme

import android.graphics.Bitmap
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs

// Authentic Samsung Music / One UI OLED Dark Palette
object OneUiColors {
    val OledBlack         = Color(0xFF000000)
    val CardSurface       = Color(0xFF17171A)
    val CardElevated      = Color(0xFF222227)
    val Divider           = Color(0xFF2B2B30)
    val OneUiBlue         = Color(0xFF3E8BFF)
    val SamsungMusicPink  = Color(0xFFE43F80)
    val SamsungMusicRose  = Color(0xFFBE2B6A)
    val HiResGold         = Color(0xFFFFC857)
    val UsbEmerald        = Color(0xFF34D399)
    val TextPrimary       = Color(0xFFF6F6F8)
    val TextSecondary     = Color(0xFF9A9AA6)
    val DangerRed         = Color(0xFFFF5A5F)
}

/**
 * Extracts a rich, legible accent tint from an embedded FLAC cover Bitmap for the
 * Samsung Music floating mini-player pill & Now Playing ambient gradient.
 * Falls back to Samsung Music's signature vibrant rose-magenta when no artwork is present.
 */
fun extractDynamicAccent(bitmap: Bitmap?, fallback: Color = OneUiColors.SamsungMusicPink): Color {
    if (bitmap == null || bitmap.width <= 0 || bitmap.height <= 0) return fallback
    var rSum = 0L
    var gSum = 0L
    var bSum = 0L
    var count = 0L
    val stepX = (bitmap.width / 8).coerceAtLeast(1)
    val stepY = (bitmap.height / 8).coerceAtLeast(1)
    for (y in 0 until bitmap.height step stepY) {
        for (x in 0 until bitmap.width step stepX) {
            val px = bitmap.getPixel(x, y)
            val r = (px shr 16) and 0xFF
            val g = (px shr 8) and 0xFF
            val b = px and 0xFF
            val maxC = maxOf(r, g, b)
            val minC = minOf(r, g, b)
            // Bias slightly toward colorful pixels rather than pure black/white margins
            val weight = if (maxC - minC > 28) 3L else 1L
            rSum += r * weight
            gSum += g * weight
            bSum += b * weight
            count += weight
        }
    }
    if (count == 0L) return fallback
    val r = (rSum / count).toFloat() / 255f
    val g = (gSum / count).toFloat() / 255f
    val b = (bSum / count).toFloat() / 255f
    // Ensure vivid, readable pill saturation/luminance against white text
    val lum = 0.299f * r + 0.587f * g + 0.114f * b
    if (lum < 0.12f || lum > 0.85f) return fallback
    val scale = (0.48f / lum.coerceAtLeast(0.20f)).coerceIn(0.65f, 1.35f)
    return Color(
        red = (r * scale).coerceIn(0.16f, 0.88f),
        green = (g * scale).coerceIn(0.12f, 0.72f),
        blue = (b * scale).coerceIn(0.18f, 0.88f),
        alpha = 1f
    )
}

/** Deterministic tasteful Samsung-style gradient pair for coverless albums/folders. */
fun coverGradientForKey(key: String): Pair<Color, Color> {
    val palettes = listOf(
        Color(0xFF1A6B6B) to Color(0xFF0E2B4B),
        Color(0xFFCE2C64) to Color(0xFF6B153E),
        Color(0xFF2B5CD9) to Color(0xFF14275E),
        Color(0xFF8C3DD6) to Color(0xFF391663),
        Color(0xFFD9722B) to Color(0xFF632812),
        Color(0xFF1F7A54) to Color(0xFF0E3828)
    )
    val idx = abs(key.hashCode()) % palettes.size
    return palettes[idx]
}

private val OneUiDarkScheme = darkColorScheme(
    primary = OneUiColors.OneUiBlue,
    onPrimary = Color.White,
    secondary = OneUiColors.HiResGold,
    onSecondary = Color.Black,
    tertiary = OneUiColors.UsbEmerald,
    background = OneUiColors.OledBlack,
    onBackground = OneUiColors.TextPrimary,
    surface = OneUiColors.CardSurface,
    onSurface = OneUiColors.TextPrimary,
    surfaceVariant = OneUiColors.CardElevated,
    onSurfaceVariant = OneUiColors.TextSecondary,
    outline = OneUiColors.Divider,
    error = OneUiColors.DangerRed
)

val OneUiCardShape = RoundedCornerShape(24.dp)
val OneUiSheetTopShape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
val OneUiPillShape = RoundedCornerShape(50)

private val OneUiShapes = Shapes(
    small = RoundedCornerShape(14.dp),
    medium = RoundedCornerShape(20.dp),
    large = OneUiCardShape,
    extraLarge = RoundedCornerShape(28.dp)
)

private val OneUiTypography = Typography(
    displaySmall = TextStyle(fontSize = 30.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.5).sp),
    headlineMedium = TextStyle(fontSize = 23.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.2).sp),
    titleLarge = TextStyle(fontSize = 20.sp, fontWeight = FontWeight.SemiBold),
    titleMedium = TextStyle(fontSize = 15.5.sp, fontWeight = FontWeight.Medium),
    bodyLarge = TextStyle(fontSize = 15.sp, fontWeight = FontWeight.Normal),
    bodyMedium = TextStyle(fontSize = 13.sp, fontWeight = FontWeight.Normal),
    labelLarge = TextStyle(fontSize = 13.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.2.sp),
    labelSmall = TextStyle(fontSize = 11.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.3.sp)
)

@Composable
fun OneUiHiResTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = OneUiDarkScheme,
        shapes = OneUiShapes,
        typography = OneUiTypography,
        content = content
    )
}
