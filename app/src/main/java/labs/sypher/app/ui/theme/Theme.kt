package labs.sypher.app.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import labs.sypher.app.domain.model.ThemeMode

private val DarkMonoColorScheme = darkColorScheme(
    primary = MonoPalette.PureWhite,
    onPrimary = MonoPalette.Obsidian,
    primaryContainer = MonoPalette.CarbonHighest,
    onPrimaryContainer = MonoPalette.Chalk,
    secondary = MonoPalette.Silver,
    onSecondary = MonoPalette.Obsidian,
    secondaryContainer = MonoPalette.CarbonHigh,
    onSecondaryContainer = MonoPalette.Chalk,
    tertiary = MonoPalette.MutedSilver,
    onTertiary = MonoPalette.Obsidian,
    background = MonoPalette.Obsidian,
    onBackground = MonoPalette.Chalk,
    surface = MonoPalette.Obsidian,
    onSurface = MonoPalette.Chalk,
    surfaceVariant = MonoPalette.CarbonHigh,
    onSurfaceVariant = MonoPalette.MutedSilver,
    surfaceContainerLowest = MonoPalette.DeepestObsidian,
    surfaceContainerLow = MonoPalette.CarbonLow,
    surfaceContainer = MonoPalette.CarbonMid,
    surfaceContainerHigh = MonoPalette.CarbonHigh,
    surfaceContainerHighest = MonoPalette.CarbonHighest,
    outline = MonoPalette.DarkOutline,
    outlineVariant = MonoPalette.DarkHairline,
    error = MonoPalette.Chalk,
    onError = MonoPalette.Obsidian,
    errorContainer = MonoPalette.CarbonHighest,
    onErrorContainer = MonoPalette.PureWhite,
)

private val LightMonoColorScheme = lightColorScheme(
    primary = MonoPalette.Ink,
    onPrimary = MonoPalette.PureWhite,
    primaryContainer = MonoPalette.PaperHigh,
    onPrimaryContainer = MonoPalette.Ink,
    secondary = MonoPalette.Charcoal,
    onSecondary = MonoPalette.PureWhite,
    secondaryContainer = MonoPalette.PaperMid,
    onSecondaryContainer = MonoPalette.Ink,
    tertiary = MonoPalette.MediumGray,
    onTertiary = MonoPalette.PureWhite,
    background = MonoPalette.Paper,
    onBackground = MonoPalette.Ink,
    surface = MonoPalette.Paper,
    onSurface = MonoPalette.Ink,
    surfaceVariant = MonoPalette.PaperMid,
    onSurfaceVariant = MonoPalette.MediumGray,
    surfaceContainerLowest = MonoPalette.PureWhite,
    surfaceContainerLow = MonoPalette.PaperLow,
    surfaceContainer = MonoPalette.PaperMid,
    surfaceContainerHigh = MonoPalette.PaperHigh,
    surfaceContainerHighest = MonoPalette.PaperHighest,
    outline = MonoPalette.LightOutline,
    outlineVariant = MonoPalette.LightHairline,
    error = MonoPalette.Ink,
    onError = MonoPalette.PureWhite,
    errorContainer = MonoPalette.PaperHigh,
    onErrorContainer = MonoPalette.Ink,
)

@Immutable
data class SypherMonoTokens(
    val isDark: Boolean,
    val canvas: Color,
    val cardSurface: Color,
    val insetSurface: Color,
    val elevatedSurface: Color,
    val hairline: Color,
    val strongBorder: Color,
    val primaryText: Color,
    val secondaryText: Color,
    val subtleText: Color,
    val invertedBg: Color,
    val invertedFg: Color,
)

@Immutable
data class SypherSpacing(
    val screenHorizontal: Dp,
    val sectionGap: Dp,
    val itemGap: Dp,
    val cardPadding: Dp,
)

val LocalSypherTokens = staticCompositionLocalOf {
    SypherMonoTokens(
        isDark = false,
        canvas = MonoPalette.Paper,
        cardSurface = MonoPalette.PureWhite,
        insetSurface = MonoPalette.PaperLow,
        elevatedSurface = MonoPalette.PaperMid,
        hairline = MonoPalette.LightHairline,
        strongBorder = MonoPalette.Ink,
        primaryText = MonoPalette.Ink,
        secondaryText = MonoPalette.MediumGray,
        subtleText = MonoPalette.AshGray,
        invertedBg = MonoPalette.Ink,
        invertedFg = MonoPalette.PureWhite,
    )
}

val LocalSypherSpacing = staticCompositionLocalOf {
    SypherSpacing(
        screenHorizontal = 16.dp,
        sectionGap = 20.dp,
        itemGap = 12.dp,
        cardPadding = 16.dp,
    )
}

@Composable
fun SypherTheme(
    themeMode: ThemeMode = ThemeMode.SYSTEM,
    compactDensity: Boolean = false,
    content: @Composable () -> Unit,
) {
    val isDark = when (themeMode) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }

    val colorScheme = if (isDark) DarkMonoColorScheme else LightMonoColorScheme

    val monoTokens = if (isDark) {
        SypherMonoTokens(
            isDark = true,
            canvas = MonoPalette.Obsidian,
            cardSurface = MonoPalette.CarbonLow,
            insetSurface = MonoPalette.CarbonMid,
            elevatedSurface = MonoPalette.CarbonHigh,
            hairline = MonoPalette.DarkHairline,
            strongBorder = MonoPalette.Silver,
            primaryText = MonoPalette.Chalk,
            secondaryText = MonoPalette.MutedSilver,
            subtleText = MonoPalette.AshGray,
            invertedBg = MonoPalette.PureWhite,
            invertedFg = MonoPalette.Obsidian,
        )
    } else {
        SypherMonoTokens(
            isDark = false,
            canvas = MonoPalette.Paper,
            cardSurface = MonoPalette.PureWhite,
            insetSurface = MonoPalette.PaperLow,
            elevatedSurface = MonoPalette.PaperMid,
            hairline = MonoPalette.LightHairline,
            strongBorder = MonoPalette.Ink,
            primaryText = MonoPalette.Ink,
            secondaryText = MonoPalette.MediumGray,
            subtleText = MonoPalette.AshGray,
            invertedBg = MonoPalette.Ink,
            invertedFg = MonoPalette.PureWhite,
        )
    }

    val spacing = if (compactDensity) {
        SypherSpacing(
            screenHorizontal = 14.dp,
            sectionGap = 14.dp,
            itemGap = 8.dp,
            cardPadding = 12.dp,
        )
    } else {
        SypherSpacing(
            screenHorizontal = 16.dp,
            sectionGap = 20.dp,
            itemGap = 12.dp,
            cardPadding = 16.dp,
        )
    }

    CompositionLocalProvider(
        LocalSypherTokens provides monoTokens,
        LocalSypherSpacing provides spacing,
    ) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = SypherTypography,
            content = content,
        )
    }
}
