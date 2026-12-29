package com.lokesh.tally.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.lokesh.tally.R
import com.lokesh.tally.data.AppSettings
import com.lokesh.tally.util.CurrencySpec

@OptIn(ExperimentalTextApi::class)
private fun jakarta(w: Int) = Font(
    R.font.jakarta,
    FontWeight(w),
    variationSettings = FontVariation.Settings(FontVariation.weight(w))
)

val Jakarta = FontFamily(jakarta(400), jakarta(500), jakarta(600), jakarta(700), jakarta(800))

private val base = Typography()
val TallyTypography = Typography(
    displayLarge = base.displayLarge.copy(fontFamily = Jakarta, fontWeight = FontWeight.ExtraBold, fontFeatureSettings = "tnum"),
    displayMedium = base.displayMedium.copy(fontFamily = Jakarta, fontWeight = FontWeight.ExtraBold, fontFeatureSettings = "tnum"),
    displaySmall = base.displaySmall.copy(fontFamily = Jakarta, fontWeight = FontWeight.Bold, fontFeatureSettings = "tnum"),
    headlineLarge = TextStyle(fontFamily = Jakarta, fontWeight = FontWeight.ExtraBold, fontSize = 31.sp, lineHeight = 37.sp, letterSpacing = (-0.8).sp, fontFeatureSettings = "tnum"),
    headlineMedium = TextStyle(fontFamily = Jakarta, fontWeight = FontWeight.Bold, fontSize = 25.sp, lineHeight = 31.sp, letterSpacing = (-0.5).sp, fontFeatureSettings = "tnum"),
    headlineSmall = TextStyle(fontFamily = Jakarta, fontWeight = FontWeight.Bold, fontSize = 21.sp, lineHeight = 27.sp, letterSpacing = (-0.3).sp, fontFeatureSettings = "tnum"),
    titleLarge = TextStyle(fontFamily = Jakarta, fontWeight = FontWeight.Bold, fontSize = 19.sp, lineHeight = 25.sp, fontFeatureSettings = "tnum"),
    titleMedium = TextStyle(fontFamily = Jakarta, fontWeight = FontWeight.SemiBold, fontSize = 16.sp, lineHeight = 22.sp, fontFeatureSettings = "tnum"),
    titleSmall = TextStyle(fontFamily = Jakarta, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, lineHeight = 20.sp, fontFeatureSettings = "tnum"),
    bodyLarge = TextStyle(fontFamily = Jakarta, fontWeight = FontWeight.Medium, fontSize = 15.sp, lineHeight = 22.sp),
    bodyMedium = TextStyle(fontFamily = Jakarta, fontWeight = FontWeight.Normal, fontSize = 14.sp, lineHeight = 20.sp),
    bodySmall = TextStyle(fontFamily = Jakarta, fontWeight = FontWeight.Normal, fontSize = 12.sp, lineHeight = 16.sp),
    labelLarge = TextStyle(fontFamily = Jakarta, fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp, lineHeight = 18.sp, fontFeatureSettings = "tnum"),
    labelMedium = TextStyle(fontFamily = Jakarta, fontWeight = FontWeight.SemiBold, fontSize = 12.sp, lineHeight = 16.sp, fontFeatureSettings = "tnum"),
    labelSmall = TextStyle(fontFamily = Jakarta, fontWeight = FontWeight.SemiBold, fontSize = 11.sp, lineHeight = 14.sp, letterSpacing = 0.5.sp, fontFeatureSettings = "tnum"),
)

@Immutable
data class TallyColors(
    val dark: Boolean,
    val amoled: Boolean = false,
    val bg: Color,
    val card: Color,
    val cardAlt: Color,
    val text: Color,
    val textMuted: Color,
    val textFaint: Color,
    val divider: Color,
    val glass: Color,
    val glassBorder: Color,
    val accent: Accent,
    val accentStrong: Color,
    val accentSoft: Color,
    val blobA: Color,
    val blobB: Color,
)

val LocalTally = staticCompositionLocalOf { lightTally(Palette.accents[0]) }
val LocalCurrencySpec = staticCompositionLocalOf { CurrencySpec.INR }
val LocalPrivacyBlur = staticCompositionLocalOf { false }
val LocalHapticsEnabled = staticCompositionLocalOf { true }

fun lightTally(a: Accent) = TallyColors(
    dark = false,
    amoled = false,
    bg = Color(0xFFF7F5F2),
    card = Color.White,
    cardAlt = Color(0xFFF0EDE8),
    text = Color(0xFF17171C),
    textMuted = Color(0xFF6E6E7A),
    textFaint = Color(0xFFA5A5B2),
    divider = Color(0xFFEAE7E2),
    glass = Color.White.copy(alpha = 0.80f),
    glassBorder = Color.White,
    accent = a,
    accentStrong = a.strong,
    accentSoft = a.soft,
    blobA = a.pastel.copy(alpha = 0.52f),
    blobB = a.partner.copy(alpha = 0.38f),
)

fun darkTally(a: Accent, amoled: Boolean) = TallyColors(
    dark = true,
    amoled = amoled,
    bg = if (amoled) Color.Black else Color(0xFF121214),
    card = if (amoled) Color(0xFF111114) else Color(0xFF1C1C21),
    cardAlt = if (amoled) Color(0xFF1A1A1F) else Color(0xFF26262D),
    text = Color(0xFFF3F2F7),
    textMuted = Color(0xFF9D9DAA),
    textFaint = Color(0xFF5E5E6A),
    divider = Color(0xFF2A2A32),
    glass = Color(0xFF26262E).copy(alpha = 0.84f),
    glassBorder = Color.White.copy(alpha = 0.11f),
    accent = a,
    accentStrong = lerp(a.strong, a.pastel, 0.36f),
    accentSoft = lerp(Color(0xFF1C1C21), a.strong, 0.22f),
    blobA = a.strong.copy(alpha = if (amoled) 0.16f else 0.22f),
    blobB = a.partner.copy(alpha = if (amoled) 0.08f else 0.13f),
)

@Composable
fun TallyTheme(settings: AppSettings, content: @Composable () -> Unit) {
    val dark = when (settings.themeMode) {
        1 -> false
        2 -> true
        else -> isSystemInDarkTheme()
    }
    val accent = Palette.accents.getOrElse(settings.accentIndex) { Palette.accents[0] }
    val t = if (dark) darkTally(accent, settings.amoled) else lightTally(accent)
    val scheme = if (dark) darkColorScheme(
        primary = t.accentStrong,
        onPrimary = Color(0xFF121214),
        primaryContainer = t.accentSoft,
        secondary = accent.partner,
        background = t.bg,
        surface = t.card,
        onSurface = t.text,
        onBackground = t.text,
        surfaceVariant = t.cardAlt,
        onSurfaceVariant = t.textMuted,
        outline = t.divider,
        outlineVariant = t.divider,
        surfaceContainerHigh = t.card,
        surfaceContainer = t.card,
        surfaceContainerLow = t.card,
        surfaceContainerHighest = t.cardAlt,
    ) else lightColorScheme(
        primary = t.accentStrong,
        onPrimary = Color.White,
        primaryContainer = t.accentSoft,
        secondary = accent.partner,
        background = t.bg,
        surface = t.card,
        onSurface = t.text,
        onBackground = t.text,
        surfaceVariant = t.cardAlt,
        onSurfaceVariant = t.textMuted,
        outline = t.divider,
        outlineVariant = t.divider,
        surfaceContainerHigh = t.card,
        surfaceContainer = t.card,
        surfaceContainerLow = t.card,
        surfaceContainerHighest = t.cardAlt,
    )
    CompositionLocalProvider(
        LocalTally provides t,
        LocalCurrencySpec provides settings.currencySpec,
        LocalPrivacyBlur provides settings.privacyBlur,
        LocalHapticsEnabled provides settings.haptics,
    ) {
        MaterialTheme(colorScheme = scheme, typography = TallyTypography, content = content)
    }
}

val tally: TallyColors @Composable get() = LocalTally.current
