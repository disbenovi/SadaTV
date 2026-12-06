package app.navi.sadatv.designsystem

import android.os.Build
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.spring
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val TiviLightColorScheme = lightColorScheme(
    primary = Color(0xFF4248A8),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFDFE0FF),
    onPrimaryContainer = Color(0xFF060B64),
    secondary = Color(0xFF00677F),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFB6EAFF),
    onSecondaryContainer = Color(0xFF001F28),
    tertiary = Color(0xFF8B418F),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFFFD6FB),
    onTertiaryContainer = Color(0xFF38003D),
    background = Color(0xFFFBF8FF),
    onBackground = Color(0xFF1A1B23),
    surface = Color(0xFFFBF8FF),
    onSurface = Color(0xFF1A1B23),
    surfaceVariant = Color(0xFFE3E1EC),
    onSurfaceVariant = Color(0xFF464650),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF4F2FA),
    surfaceContainer = Color(0xFFEEECF5),
    surfaceContainerHigh = Color(0xFFE8E6EF),
    surfaceContainerHighest = Color(0xFFE2E0EA),
    outline = Color(0xFF767681),
    outlineVariant = Color(0xFFC7C5D0),
    error = Color(0xFFBA1A1A),
    onError = Color(0xFFFFFFFF),
)

private val TiviDarkColorScheme = darkColorScheme(
    primary = Color(0xFFBCC2FF),
    onPrimary = Color(0xFF131978),
    primaryContainer = Color(0xFF2B3190),
    onPrimaryContainer = Color(0xFFDFE0FF),
    secondary = Color(0xFF7AD2F2),
    onSecondary = Color(0xFF003544),
    secondaryContainer = Color(0xFF004D61),
    onSecondaryContainer = Color(0xFFB6EAFF),
    tertiary = Color(0xFFFAADFA),
    onTertiary = Color(0xFF540D5B),
    tertiaryContainer = Color(0xFF6F2875),
    onTertiaryContainer = Color(0xFFFFD6FB),
    background = Color(0xFF111218),
    onBackground = Color(0xFFE3E2EC),
    surface = Color(0xFF111218),
    onSurface = Color(0xFFE3E2EC),
    surfaceVariant = Color(0xFF464650),
    onSurfaceVariant = Color(0xFFC7C5D0),
    surfaceContainerLowest = Color(0xFF0C0D12),
    surfaceContainerLow = Color(0xFF191A22),
    surfaceContainer = Color(0xFF1D1E26),
    surfaceContainerHigh = Color(0xFF272932),
    surfaceContainerHighest = Color(0xFF32343E),
    outline = Color(0xFF90909A),
    outlineVariant = Color(0xFF464650),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
)

fun ColorScheme.toAmoledBlack(): ColorScheme = copy(
    background = Color.Black,
    surface = Color.Black,
    surfaceContainerLowest = Color.Black,
    surfaceContainerLow = Color(0xFF09090D),
    surfaceContainer = Color(0xFF111116),
    surfaceContainerHigh = Color(0xFF181820),
    surfaceContainerHighest = Color(0xFF22222B),
    scrim = Color.Black,
)

val TiviTypography = Typography(
    displaySmall = TextStyle(
        fontWeight = FontWeight.Bold,
        fontSize = 36.sp,
        lineHeight = 42.sp,
        letterSpacing = (-0.5).sp,
    ),
    headlineMedium = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 28.sp,
        lineHeight = 34.sp,
        letterSpacing = (-0.25).sp,
    ),
    headlineSmall = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 24.sp,
        lineHeight = 30.sp,
    ),
    titleLarge = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 21.sp,
        lineHeight = 27.sp,
    ),
    titleMedium = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 22.sp,
        letterSpacing = 0.1.sp,
    ),
    titleSmall = TextStyle(
        fontWeight = FontWeight.Medium,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        letterSpacing = 0.1.sp,
    ),
    bodyLarge = TextStyle(
        fontWeight = FontWeight.Normal,
        fontSize = 16.sp,
        lineHeight = 23.sp,
    ),
    bodyMedium = TextStyle(
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp,
    ),
    bodySmall = TextStyle(
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 16.sp,
    ),
    labelLarge = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        letterSpacing = 0.1.sp,
    ),
    labelMedium = TextStyle(
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.4.sp,
    ),
    labelSmall = TextStyle(
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        lineHeight = 14.sp,
        letterSpacing = 0.4.sp,
    ),
)

val TiviShapes = Shapes(
    extraSmall = RoundedCornerShape(10.dp),
    small = RoundedCornerShape(14.dp),
    medium = RoundedCornerShape(20.dp),
    large = RoundedCornerShape(28.dp),
    extraLarge = RoundedCornerShape(32.dp),
)

/**
 * Material 3 Expressive spring motion specifications tuned for 120Hz high-refresh-rate displays.
 */
@Immutable
data class TiviMotionSpecs(
    val spatialFast: SpringSpec<Float> = spring(
        dampingRatio = 0.8f,
        stiffness = 1400f,
    ),
    val spatialDefault: SpringSpec<Float> = spring(
        dampingRatio = 0.8f,
        stiffness = 700f,
    ),
    val spatialSlow: SpringSpec<Float> = spring(
        dampingRatio = 0.82f,
        stiffness = 380f,
    ),
    val spatialOffsetDefault: SpringSpec<IntOffset> = spring(
        dampingRatio = 0.8f,
        stiffness = 700f,
    ),
    val effectsFast: SpringSpec<Float> = spring(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = 3800f,
    ),
    val effectsDefault: SpringSpec<Float> = spring(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = 1600f,
    ),
)

val LocalTiviMotion = staticCompositionLocalOf { TiviMotionSpecs() }

@Composable
fun SadaTvTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    amoledBlack: Boolean = false,
    dynamicColor: Boolean = true,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val baseScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        darkTheme -> TiviDarkColorScheme
        else -> TiviLightColorScheme
    }
    val colorScheme = if (darkTheme && amoledBlack) {
        baseScheme.toAmoledBlack()
    } else {
        baseScheme
    }

    CompositionLocalProvider(LocalTiviMotion provides TiviMotionSpecs()) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = TiviTypography,
            shapes = TiviShapes,
            content = content,
        )
    }
}
