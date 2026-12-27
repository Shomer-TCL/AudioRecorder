/*
 * Shomer Recorder colours. The colour list is Dimowner Audio Recorder's own themes
 * (ColorMap), used here as plain colours.
 */
package com.dimowner.audiorecorder.shomer

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance

data class ThemeColour(val name: String, val color: Color)

val THEME_COLOURS = listOf(
    ThemeColour("Blue grey", Color(0xFF1C2733)),
    ThemeColour("Black", Color(0xFF000000)),
    ThemeColour("Teal", Color(0xFF00796B)),
    ThemeColour("Blue", Color(0xFF455EDE)),
    ThemeColour("Deep purple", Color(0xFF512DA8)),
    ThemeColour("Pink", Color(0xFFAD1457)),
    ThemeColour("Deep orange", Color(0xFFD84315)),
    ThemeColour("Red", Color(0xFFD01716)),
    ThemeColour("Brown", Color(0xFF5D4037)),
    // Shomer modern look (modern-1): the store palette.
    ThemeColour("Shomer", Color(0xFF0B0E13)),
)

/** Index of the "Shomer" entry in [THEME_COLOURS]. */
const val SHOMER_THEME_INDEX = 9

@Immutable
data class ShomerColors(
    val background: Color,
    val text: Color,
    val subText: Color,
    val bar: Color,
    val barText: Color,
    val highlight: Color,
    val highlightText: Color,
    val accent: Color,
    val track: Color,
    /** "Recording" and the top of the level bar. */
    val bad: Color,
    /** Outline drawn round the selected row; Unspecified = none. */
    val stroke: Color = Color.Unspecified,
)

fun shomerColors(index: Int, dark: Boolean): ShomerColors {
    val c = THEME_COLOURS.getOrElse(index) { THEME_COLOURS[0] }.color
    if (dark && index == SHOMER_THEME_INDEX) {
        return ShomerColors(
            background = Color(0xFF0B0E13),
            text = Color(0xFFF2F4F7),
            subText = Color(0xFF9AA4B2),
            bar = Color(0xFF161B22),
            barText = Color(0xFFF2F4F7),
            highlight = Color(0xFF1E2A3C),
            highlightText = Color.White,
            accent = Color(0xFF3D8BFF),
            track = Color(0xFF2A313C),
            bad = Color(0xFFFF5252),
            stroke = Color(0xFF3D8BFF),
        )
    }
    if (!dark && index == SHOMER_THEME_INDEX) {
        return ShomerColors(
            background = Color(0xFFF3ECDD),
            text = Color(0xFF1C222B),
            subText = Color(0xFF565E6B),
            bar = Color(0xFFE8DFCC),
            barText = Color(0xFF1C222B),
            highlight = Color(0xFFBDD3EE),
            highlightText = Color(0xFF0A2540),
            accent = Color(0xFF1F5FBF),
            track = Color(0xFFCFC3A8),
            bad = Color(0xFFB3261E),
            stroke = Color(0xFF1F5FBF),
        )
    }
    return if (dark) {
        val isBlack = c == Color(0xFF000000)
        ShomerColors(
            background = c,
            text = Color.White,
            subText = Color(0xFFC8C8C8),
            bar = Color(0xFF000000).copy(alpha = if (isBlack) 1f else 0.35f).compositeOver(c),
            barText = Color.White,
            highlight = if (isBlack) Color(0xFF424242) else Color.White.copy(alpha = 0.25f).compositeOver(c),
            highlightText = Color.White,
            accent = Color(0xFFFFD54F),
            track = Color.White.copy(alpha = 0.25f).compositeOver(c),
            // Red can't be read on the red, orange and pink backgrounds.
            bad = if (c.luminance() < 0.05f) Color(0xFFFF5252) else Color.White,
        )
    } else {
        ShomerColors(
            background = Color(0xFFFAFAFA),
            text = Color(0xFF111111),
            subText = Color(0xFF555555),
            bar = c,
            barText = Color.White,
            highlight = c,
            highlightText = Color.White,
            accent = c,
            track = Color(0xFFDDDDDD),
            bad = Color(0xFFB3261E),
        )
    }
}

private fun Color.compositeOver(bg: Color): Color {
    val a = alpha
    return Color(
        red = red * a + bg.red * (1 - a),
        green = green * a + bg.green * (1 - a),
        blue = blue * a + bg.blue * (1 - a),
        alpha = 1f,
    )
}

/** Shomer-only settings kept apart from the engine's preferences. */
class ShomerPrefs(context: Context) {
    private val sp = context.getSharedPreferences("shomer_prefs", Context.MODE_PRIVATE)
    var themeIndex: Int
        get() = sp.getInt("theme_index", 0)
        set(v) = sp.edit().putInt("theme_index", v).apply()
    /** Follow the phone's dark or light setting with the Shomer colours. */
    var followSystem: Boolean
        get() = sp.getBoolean("follow_system", true)
        set(v) = sp.edit().putBoolean("follow_system", v).apply()
    /** The first start with "Follow system" has looked at what was chosen before. */
    var followApplied: Boolean
        get() = sp.getBoolean("follow_system_applied", false)
        set(v) = sp.edit().putBoolean("follow_system_applied", v).apply()
    var modernApplied: Boolean
        get() = sp.getBoolean("shomer_modern_applied", false)
        set(v) = sp.edit().putBoolean("shomer_modern_applied", v).apply()
    var initialised: Boolean
        get() = sp.getBoolean("initialised", false)
        set(v) = sp.edit().putBoolean("initialised", v).apply()
    var playbackSpeedIndex: Int
        get() = sp.getInt("speed_index", 2)
        set(v) = sp.edit().putInt("speed_index", v).apply()
}
