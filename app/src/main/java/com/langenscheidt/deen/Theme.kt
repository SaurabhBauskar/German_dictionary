package com.langenscheidt.deen

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.sp

/**
 * The colours of the original Langenscheidt app, each with one meaning:
 * primary (navy) headwords, secondary (teal) idioms and patterns, tertiary
 * (maroon) sense numbers, secondaryContainer (grey-blue) dictionary banners.
 */
private val Light = lightColorScheme(
    primary = Color(0xFF00009C),
    secondary = Color(0xFF007A7A),
    tertiary = Color(0xFF800000),
    secondaryContainer = Color(0xFFC9D2E3),
    onSecondaryContainer = Color(0xFF10141C),
    background = Color.White,
    onBackground = Color.Black,
    surface = Color.White,
    onSurface = Color.Black,
)

private val Dark = darkColorScheme(
    primary = Color(0xFFAEBBFF),
    secondary = Color(0xFF6FD3CF),
    tertiary = Color(0xFFFF9E94),
    secondaryContainer = Color(0xFF2C3547),
    onSecondaryContainer = Color(0xFFE3E8F3),
    background = Color(0xFF121317),
    onBackground = Color(0xFFECECF0),
    surface = Color(0xFF121317),
    onSurface = Color(0xFFECECF0),
)

private val Type = Typography().run {
    copy(
        headlineLarge = headlineLarge.copy(fontSize = 34.sp, lineHeight = 42.sp),
        bodyLarge = bodyLarge.copy(fontSize = 19.sp, lineHeight = 27.sp, letterSpacing = 0.sp),
        titleSmall = titleSmall.copy(fontSize = 15.sp),
    )
}

@Composable
fun DictionaryTheme(dark: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) =
    MaterialTheme(colorScheme = if (dark) Dark else Light, typography = Type, content = content)
