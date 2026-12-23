package com.flylink.desktop

import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/**
 * One explicit system font family for the whole client (Yi
 * 2026-12-20: 全包统一系统字体, no bundled third-party font).
 *
 * The generic FontFamily.SansSerif is NOT used on desktop: on
 * Windows it resolves Latin glyphs to Segoe UI and falls back to
 * Microsoft YaHei for Chinese, so mixed text renders in two
 * families, and YaHei only ships Regular/Bold — Medium/SemiBold
 * Chinese was synthesised or mapped unevenly against the Latin.
 * Instead the desktop actual picks ONE installed system family
 * from [FlinkFontCandidates] (Windows Microsoft YaHei UI, macOS
 * PingFang SC, Linux Noto Sans CJK SC) and every token below uses
 * it for Latin and CJK alike. The Swing tray menu is the one
 * exception: AWT has no font fallback, so it picks a CJK family
 * first and never Segoe (TrayMenu.kt, tofu fix 2026-12-22).
 */
expect fun flinkSystemFontFamily(): FontFamily

/** System families to try, in order, per platform, for the
 * Compose UI (desktop actual). Segoe first on Windows is safe
 * here only because Skia falls back to YaHei for CJK. */
object FlinkFontCandidates {
    fun forOs(osName: String): List<String> = when {
        osName.contains("win", ignoreCase = true) -> listOf(
            // Concept稿 Chinese is Noto Sans SC (Yi 2026-12-22);
            // bundled on desktop, system copy first here so the
            // fallback table matches when the bundle is absent.
            "Noto Sans SC",
            "Microsoft YaHei UI",
            "Segoe UI Variable Text",
            "Segoe UI",
            "Microsoft YaHei",
            "SimSun",
            "NSimSun",
        )
        osName.contains("mac", ignoreCase = true) -> listOf(
            "PingFang SC",
            "Hiragino Sans GB",
            "STHeiti",
        )
        else -> listOf(
            "Noto Sans CJK SC",
            "Noto Sans SC",
            "WenQuanYi Micro Hei",
            "WenQuanYi Zen Hei",
        )
    }

    /** First candidate actually installed, or null when none is. */
    fun choose(osName: String, availableFamilies: Set<String>): String? {
        val byLowerCase = availableFamilies.associateBy { it.lowercase() }
        return forOs(osName).firstNotNullOfOrNull { byLowerCase[it.lowercase()] }
    }
}

/**
 * Concept type scale as named tokens — the ONLY place font size,
 * weight, style or letter spacing may be written (enforced by
 * FlinkTypeSourceTest). Every Text, input, placeholder, menu item
 * and Material typography slot resolves to one of these.
 *
 * Weights sit one step above the concept 400/500/600 (Yi
 * 2026-12-22: thin strokes read grey even in true black, so
 * body text is at least 500 and row/nav labels 600; 700 only
 * for display headings): the bundled Noto Sans SC variable
 * font ships the whole wght axis, so Chinese/Latin emphasis matches the稿
 * instead of YaHei Regular/Bold synthesis.
 *
 * Sizes sit on one scale (11/12/13/14/15/16/18/26/32/34) plus
 * named concept display sizes (AvatarInitial 28, AccountEmail
 * 24, LogoWordmark 22, PlanName 21, Metric 20, StatusTitle 30).
 * No call-site copy(fontSize=...) overrides.
 */
object FlinkType {
    /** The one system family every token uses. */
    val family: FontFamily by lazy { flinkSystemFontFamily() }

    private fun style(
        size: Int,
        weight: FontWeight,
        line: Int,
        fontStyle: FontStyle = FontStyle.Normal,
        letterSpacing: Float = 0f,
    ) = TextStyle(
        fontFamily = family,
        fontSize = size.sp,
        fontWeight = weight,
        fontStyle = fontStyle,
        lineHeight = line.sp,
        letterSpacing = letterSpacing.sp,
        color = FlinkColors.Ink,
    )

    // Display / page headings.
    val HeroTitle: TextStyle get() = style(34, FontWeight.Bold, 42)
    val AuthTitle: TextStyle get() = style(32, FontWeight.Bold, 40)
    /** Home connection status word (concept display size). */
    val StatusTitle: TextStyle get() = style(30, FontWeight.Bold, 38)
    /** Account avatar initial letter (concept display size). */
    val AvatarInitial: TextStyle get() = style(28, FontWeight.Bold, 34)
    /** Every main page title, nodes included — one size. */
    val PageTitle: TextStyle get() = style(26, FontWeight.Bold, 34)
    /** Signed-in account email heading (concept display size). */
    val AccountEmail: TextStyle get() = style(24, FontWeight.Bold, 30)
    /** Account page title (v0.1.15 concept: 24). */
    val AccountPageTitle: TextStyle get() = style(24, FontWeight.Bold, 30)
    /** Account remaining-data figure (v0.1.15 concept display). */
    val AccountPlanValue: TextStyle get() = style(30, FontWeight.Bold, 36)
    /** Account body text (v0.1.15 concept: 14). */
    val AccountBody: TextStyle get() = style(14, FontWeight(500), 20)
    val AccountBodyStrong: TextStyle get() = style(14, FontWeight(600), 20)
    /** Account auxiliary text (v0.1.15 concept: 12). */
    val AccountCaption: TextStyle get() = style(12, FontWeight(500), 17)
    /** "FlinkVPN" wordmark next to the F mark. */
    val LogoWordmark: TextStyle get() = style(21, FontWeight(900), 21, FontStyle.Italic, letterSpacing = -0.85f)
    /** Italic F inside the gradient logo mark. YaHei has no true
     * italic; the platform synthesises the slant, as before. */
    val LogoMark: TextStyle get() = style(22, FontWeight.Bold, 28, FontStyle.Italic)
    /** Plan name / unlimited label (concept display size). */
    val PlanName: TextStyle get() = style(21, FontWeight.Bold, 27)
    /** Usage-ring percentage (concept display size). */
    val Metric: TextStyle get() = style(20, FontWeight.Bold, 26)

    // Sections and rows.
    val Section: TextStyle get() = style(18, FontWeight.Bold, 24)
    val SectionSmall: TextStyle get() = style(16, FontWeight(600), 22)
    val CardTitle: TextStyle get() = style(16, FontWeight(600), 22)
    val Nav: TextStyle get() = style(16, FontWeight(600), 22)
    val NavSelected: TextStyle get() = style(16, FontWeight(650), 22)
    /** Rail-bottom person (交互稿 .fs-person): email / sub / avatar. */
    val PersonEmail: TextStyle get() = style(13, FontWeight(600), 18)
    val PersonSub: TextStyle get() = style(12, FontWeight(500), 17)
    val NavAvatar: TextStyle get() = style(17, FontWeight(650), 20)
    /** Node-list tab labels share the nav scale. */
    val Tab: TextStyle get() = Nav
    val TabSelected: TextStyle get() = NavSelected
    val NodeName: TextStyle get() = style(16, FontWeight(600), 22)
    val NodeNameSelected: TextStyle get() = style(16, FontWeight(650), 22)
    val Button: TextStyle get() = style(16, FontWeight(600), 22)
    /** "FlinkVPN" inside the 通过 FlinkVPN 登录 capsule:
     *  italic wordmark at button text size; the caller adds
     *  the brand gradient brush. SpanStyle because it sits
     *  inside the black 通过/登录 annotated text. */
    val LoginBrandSpan: SpanStyle
        get() = SpanStyle(
            fontFamily = family,
            fontSize = 15.sp,
            fontWeight = FontWeight(750),
            fontStyle = FontStyle.Italic,
        )
    val RowTitle: TextStyle get() = style(15, FontWeight(600), 21)
    val RowTitleStrong: TextStyle get() = style(15, FontWeight(600), 21)

    // Body and controls.
    val Body: TextStyle get() = style(15, FontWeight(500), 22)
    val BodyStrong: TextStyle get() = style(15, FontWeight(600), 22)
    val SmallButton: TextStyle get() = style(15, FontWeight(600), 21)
    val Link: TextStyle get() = style(15, FontWeight(500), 21)
    val LinkStrong: TextStyle get() = style(15, FontWeight(600), 21)
    val Label: TextStyle get() = style(14, FontWeight(600), 20)
    val Footer: TextStyle get() = style(14, FontWeight(600), 20)

    // Small text. The tray menu font size aligns to Small (13).
    val Small: TextStyle get() = style(13, FontWeight(500), 18)
    val SmallStrong: TextStyle get() = style(13, FontWeight.Bold, 18)
    val Caption: TextStyle get() = style(13, FontWeight(500), 18)
    val CaptionStrong: TextStyle get() = style(13, FontWeight.Bold, 18)
    val Micro: TextStyle get() = style(12, FontWeight(500), 16)
    /** Flag-fallback country code, normal and compact badge. */
    val CountryCode: TextStyle get() = style(13, FontWeight.Bold, 16)
    val CountryCodeCompact: TextStyle get() = style(11, FontWeight.Bold, 14)

    /** Every token, for tests and the typography mapping audit. */
    val all: List<TextStyle> get() = listOf(
        HeroTitle, AuthTitle, StatusTitle, AvatarInitial, PageTitle,
        AccountEmail, AccountPageTitle, AccountPlanValue,
        AccountBody, AccountBodyStrong, AccountCaption, LogoWordmark, LogoMark, PlanName, Metric,
        Section, SectionSmall, CardTitle, Nav, NavSelected,
        NodeName, NodeNameSelected, Button, RowTitle, RowTitleStrong,
        Body, BodyStrong, SmallButton, Link, LinkStrong, Label,
        Footer, Small, SmallStrong, Caption, CaptionStrong, Micro,
        CountryCode, CountryCodeCompact,
        PersonEmail, PersonSub, NavAvatar,
    )
}
