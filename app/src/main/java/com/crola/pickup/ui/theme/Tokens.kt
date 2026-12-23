package com.crola.pickup.ui.theme

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.spring
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 取件码助手 design tokens.
 *
 * One source of truth for colour, type, rhythm and motion: the product reads like a
 * printed parcel label — paper, graphite ink, one deep-pine signal colour, and the
 * pickup code itself as the only high-contrast object on screen.
 */
@Immutable
data class PickupColors(
    val paper: Color,
    val surface: Color,
    val surfaceAlt: Color,
    val hairline: Color,
    val ink: Color,
    val inkSoft: Color,
    val inkFaint: Color,
    val accent: Color,
    val accentSoft: Color,
    val onAccent: Color,
    /** Printed label: always a light plate, even in dark mode. */
    val labelBg: Color,
    val onLabel: Color,
    val labelIdleBg: Color,
    val labelIdle: Color,
    val danger: Color,
    val onDanger: Color,
    val dangerSoft: Color,
    /** 已取件 / 已签收 — collected. */
    val success: Color,
    val successSoft: Color,
    /** 运输中 — not yet at the station. */
    val info: Color,
    val infoSoft: Color,
    val warn: Color,
    val pdd: Color,
    val cainiao: Color,
    val jd: Color,
    val douyin: Color,
    val scrim: Color,
    val isDark: Boolean,
)

val LightColors = PickupColors(
    paper = Color(0xFFF1F2EE),
    surface = Color(0xFFFFFFFF),
    surfaceAlt = Color(0xFFE8EBE4),
    hairline = Color(0xFFDDE1D8),
    ink = Color(0xFF111514),
    inkSoft = Color(0xFF555F5A),
    inkFaint = Color(0xFF88918B),
    accent = Color(0xFF1D5D51),
    accentSoft = Color(0xFFD9E8E2),
    onAccent = Color(0xFFFFFFFF),
    labelBg = Color(0xFF121615),
    onLabel = Color(0xFFF3F5F0),
    labelIdleBg = Color(0xFFE5E8E1),
    labelIdle = Color(0xFF7C857F),
    danger = Color(0xFFB0472F),
    onDanger = Color(0xFFFFFFFF),
    dangerSoft = Color(0xFFF4E3DD),
    success = Color(0xFF1F6B45),
    successSoft = Color(0xFFDCEBDF),
    info = Color(0xFF2C5FBF),
    infoSoft = Color(0xFFDCE5F7),
    warn = Color(0xFF94661D),
    pdd = Color(0xFFC15A43),
    cainiao = Color(0xFF3A69C4),
    jd = Color(0xFFD63230),
    douyin = Color(0xFF0E8A9B),
    scrim = Color(0xFF08100D),
    isDark = false,
)

val DarkColors = PickupColors(
    paper = Color(0xFF0B0E0D),
    surface = Color(0xFF141A18),
    surfaceAlt = Color(0xFF1D2522),
    hairline = Color(0xFF27322E),
    ink = Color(0xFFEDF1EE),
    inkSoft = Color(0xFF9FACA5),
    inkFaint = Color(0xFF6D7973),
    accent = Color(0xFF7AD4BF),
    accentSoft = Color(0xFF123129),
    onAccent = Color(0xFF04211C),
    labelBg = Color(0xFFEDF1EA),
    onLabel = Color(0xFF0F1412),
    labelIdleBg = Color(0xFF1D2522),
    labelIdle = Color(0xFF6B7A73),
    danger = Color(0xFFE08C76),
    onDanger = Color(0xFF2E1109),
    dangerSoft = Color(0xFF3A211A),
    success = Color(0xFF79D3A4),
    successSoft = Color(0xFF102E20),
    info = Color(0xFF83AEF2),
    infoSoft = Color(0xFF15243B),
    warn = Color(0xFFD4A65F),
    pdd = Color(0xFFE07962),
    cainiao = Color(0xFF7E9EE8),
    jd = Color(0xFFF06A68),
    douyin = Color(0xFF56D4E3),
    scrim = Color(0xFF000000),
    isDark = true,
)

/** 4-point rhythm. Layout should only ever land on these. */
object Space {
    val xxs: Dp = 2.dp
    val xs: Dp = 4.dp
    val sm: Dp = 8.dp
    val md: Dp = 12.dp
    val lg: Dp = 16.dp
    val xl: Dp = 20.dp
    val xxl: Dp = 28.dp
    val xxxl: Dp = 40.dp
}

object Radius {
    val chip: Dp = 12.dp
    val plate: Dp = 14.dp
    val card: Dp = 20.dp
    val hero: Dp = 26.dp
    val sheet: Dp = 28.dp
    val dialog: Dp = 24.dp
    val full: Dp = 999.dp
}

/** Motion vocabulary. Durations in ms; curves shared by every transition. */
object Motion {
    const val micro = 90
    const val quick = 160
    const val normal = 240
    const val slow = 340

    /** Fast out, long settle — the "mechanical" curve for entrances and shared elements. */
    val Emphasized = CubicBezierEasing(0.2f, 0.9f, 0.25f, 1f)
    val Exit = CubicBezierEasing(0.4f, 0f, 0.9f, 0.4f)

    fun <T> settle(damping: Float = 0.82f, stiffness: Float = 380f): SpringSpec<T> =
        spring(dampingRatio = damping, stiffness = stiffness)

    fun <T> press(): SpringSpec<T> = spring(dampingRatio = 0.55f, stiffness = 900f)

    val bouncyDamping = Spring.DampingRatioMediumBouncy
}

object Type {
    val display = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 46.sp,
        lineHeight = 48.sp,
        letterSpacing = (-1.2).sp,
        fontFeatureSettings = "tnum",
    )
    val headline = TextStyle(fontWeight = FontWeight.SemiBold, fontSize = 22.sp, lineHeight = 28.sp, letterSpacing = (-0.2).sp)
    val title = TextStyle(fontWeight = FontWeight.SemiBold, fontSize = 17.sp, lineHeight = 22.sp)
    val body = TextStyle(fontSize = 15.sp, lineHeight = 22.sp)
    val bodyStrong = TextStyle(fontSize = 15.sp, lineHeight = 21.sp, fontWeight = FontWeight.Medium)
    val meta = TextStyle(fontSize = 12.5.sp, lineHeight = 17.sp)
    val caption = TextStyle(fontSize = 11.sp, lineHeight = 15.sp)
    val eyebrow = TextStyle(fontSize = 10.sp, lineHeight = 14.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.4.sp)
    val mono = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 16.sp)
    val monoSmall = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 10.5.sp, lineHeight = 14.sp, letterSpacing = 0.2.sp)
    val monoTabular = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 24.sp, lineHeight = 28.sp, fontWeight = FontWeight.Medium, fontFeatureSettings = "tnum")
    val monoNumber = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 21.sp, lineHeight = 25.sp, fontWeight = FontWeight.Medium, fontFeatureSettings = "tnum", letterSpacing = (-0.4).sp)
}
