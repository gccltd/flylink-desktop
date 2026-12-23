package com.flylink.desktop

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.layout.Arrangement as LayoutArrangement
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Shapes
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.flylink.shared.core.ConnectionState
import com.flylink.shared.core.account.NodeItem
import com.flylink.shared.core.account.PlanState
import com.flylink.shared.core.account.PortalDestination
import com.flylink.shared.core.account.filterNodes
import com.flylink.shared.core.account.nodeDisplayName
import com.flylink.shared.core.account.nodeRegion
import com.flylink.shared.core.account.formatBytes
import com.flylink.shared.core.account.formatDateUtc
import com.flylink.shared.core.account.maskEmail
import com.flylink.shared.core.routing.SplitSettings
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Windows desktop UI, concept V1.0 confirmed by Yi 2026-12-19
 * (FlinkVPN-Windows-Concept: 15 screens, brand blue #155CFF, white,
 * light-blue gradient, left nav 200dp (widened from 176dp, Yi 2026-12-21), window 1120x744, auth form 400dp).
 *
 * Integration of PR #6 (this concept UI) with PR #7 (real account):
 * the concept shell below is wired to the real account surface —
 * production Cognito login (SRP + optional TOTP, password never
 * stored), DPAPI-backed remembered session on Windows, real
 * subscription/nodes from the server, Portal deep links for
 * commercial flows.
 *
 * Honest-state rules carry over from both lines:
 * - Connected is shown only when the helper receipt said CONNECTED;
 *   selecting a node fakes nothing, and engine start stays refused
 *   until BE-GRANT-01 lands.
 * - Signed-out / no-plan / no-node screens show honest empty states
 *   instead of the concept images' sample data. No fake nodes,
 *   traffic, or plan figures; subscription/node data is always real
 *   server data or an honest empty state.
 * - Register/verify/reset complete in the user center (Portal);
 *   those screens say so and never claim a code/link was sent or a
 *   password was reset without a real result.
 * - Auth screens are never a dead end: 返回 goes back to the main
 *   screen the user came from, and form drafts survive navigation.
 * - Settings shown as switches are real: they persist on the host and
 *   drive window/tray/autostart/kill-switch behaviour.
 *
 * Concept illustrations (shield/mail) are loaded by the desktop
 * host from bundled resources and passed in as bitmaps; null falls back
 * to drawn placeholders (render tests, non-desktop hosts).
 */
object FlinkColors {
    // Theme tokens (formal batch 1B): light values are EXACTLY the
    // shipped true-black palette; dark only swaps token values.
    // Reads go through snapshot state so flipping the palette
    // recomposes every reader. Host resolves system/light/dark
    // (see UiTheme) and calls applyDark before composition.
    private var darkState by mutableStateOf(false)
    val isDark: Boolean get() = darkState
    fun applyDark(dark: Boolean) { darkState = dark }
    private fun pick(light: Color, dark: Color): Color =
        if (darkState) dark else light

    val Brand: Color get() = Color(0xFF155CFF)
    val BrandLight: Color get() = pick(Color(0xFF4D84FF), Color(0xFF6EA8FF))
    val BrandDeep: Color get() = Color(0xFF0B3DCC)
    /** Light blue-grey page background behind white cards (concept). */
    val PageBg: Color get() = pick(Color(0xFFF2F6FC), Color(0xFF0B1220))
    /** Card / panel surface: white in light, deep navy in dark. */
    val Surface: Color get() = pick(Color.White, Color(0xFF111C2E))
    val SurfaceStrong: Color get() = pick(Color.White, Color(0xFF16233A))
    /** Brand gradient for the F mark / wordmark / primary actions. */
    val BrandGradient: Brush
        get() = Brush.linearGradient(listOf(BrandLight, Brand, BrandDeep))
    // True-black text (Yi 2026-12-22): primary #111111,
    // secondary/placeholder #222222 in light. Dark mirrors to
    // near-white so hierarchy survives on navy surfaces.
    val Ink: Color get() = pick(Color(0xFF111111), Color(0xFFF2F6FC))
    val Muted: Color get() = pick(Color(0xFF222222), Color(0xFFD7E3F4))
    val AuxBg: Color get() = pick(Color(0xFFEDF4FF), Color(0xFF1B2A44))
    val Border: Color get() = pick(Color(0xFFD8E4F5), Color(0xFF2A3D5C))
    val Connected: Color get() = Color(0xFF0BB07B)
    val Danger: Color get() = Color(0xFFE5484D)
    val DangerBg: Color get() = pick(Color(0xFFFDECEC), Color(0xFF3A1D22))
    /** Secondary text (true black family in light). */
    val Secondary: Color get() = pick(Color(0xFF222222), Color(0xFFD7E3F4))
    /** Placeholder / tertiary text and field icons. */
    val Placeholder: Color get() = pick(Color(0xFF222222), Color(0xFFA9BCD4))
    /** Input / control border. */
    val ControlBorder: Color get() = pick(Color(0xFF8299B4), Color(0xFF5B7CA6))
    /** Light line wrapping rounded panels/cards (Yi 2026-12-21). */
    val LineWrap: Color get() = pick(Color(0xFFCFDEF2), Color(0xFF2A3D5C))
    /** Selected nav fill / light blue. */
    val SelectedBg: Color get() = pick(Color(0xFFEAF2FF), Color(0xFF1D3357))
    /** Dropdown selected-row fill: transparent light blue. */
    val SelectedMenuBg: Color get() = Color(0xFF7FB2FF).copy(alpha = 0.26f)
    /** Single hover wash for rows/segments (fill only, no shadow). */
    val RowHover: Color get() = pick(Color(0xFFF5F9FF), Color(0xFF16233A))
    /** Concept 01/02 hairline divider. */
    val ConceptDivider: Color get() = pick(Color(0xFFE6EDF6), Color(0xFF22344F))
    /** Sidebar + card divider. */
    val Divider: Color get() = pick(Color(0xFFD9E4F2), Color(0xFF22344F))
    /** In-card row divider / progress track. */
    val RowDivider: Color get() = pick(Color(0xFFDCE6F2), Color(0xFF22344F))
    /** Body text: primary black in light. */
    val BodyDark: Color get() = pick(Color(0xFF111111), Color(0xFFF2F6FC))
    /** Connected status text / badge. */
    val ConnectedText: Color get() = pick(Color(0xFF00875D), Color(0xFF2BD69B))
    val ConnectedBadgeBg: Color get() = pick(Color(0xFFE0F6EE), Color(0xFF123B2E))
    /** Failure status text. */
    val DangerText: Color get() = pick(Color(0xFFCA453F), Color(0xFFFF8A8A))
    /** Switch off track: solid blue-grey, >=3:1 on the surface. */
    val SwitchOff: Color get() = pick(Color(0xFF657A98), Color(0xFF5B7CA6))
    /** Locked / not-yet-available pill. */
    val LockedBg: Color get() = pick(Color(0xFFEEF2F7), Color(0xFF1B2A44))
    val LockedBorder: Color get() = pick(Color(0xFFC9D4E2), Color(0xFF2A3D5C))
    /** Nav capsule edge: complete light-blue outline, no fade. */
    val CapsuleBorder: Color get() = pick(Color(0xFFBFD6F5), Color(0xFF33507A))
    /** Sky wash over title strip + sidebar; deep navy in dark. */
    val NavSkyDeep: Color get() = pick(
        Color(0xFF8FC4FF).copy(alpha = 0.46f),
        Color(0xFF0B1B33).copy(alpha = 0.72f),
    )
    val NavSkyDeepFade: Color get() = pick(
        Color(0xFFBFE0FF).copy(alpha = 0.18f),
        Color(0xFF0B1B33).copy(alpha = 0.45f),
    )
    val TitleSkyDeep: Color get() = pick(
        Color(0xFF8FC4FF).copy(alpha = 0.52f),
        Color(0xFF0B1B33).copy(alpha = 0.78f),
    )
    val TitleSkyDeepFade: Color get() = pick(
        Color(0xFFCFE9FF).copy(alpha = 0.22f),
        Color(0xFF0B1B33).copy(alpha = 0.50f),
    )
    // Liquid glass: translucent fills over the sky / Atlas art.
    val GlassFill: Color get() = Surface.copy(alpha = 0.55f)
    val GlassFillStrong: Color get() = Surface.copy(alpha = 0.72f)
    val GlassStroke: Brush
        get() = if (darkState) {
            Brush.verticalGradient(
                listOf(
                    Color.White.copy(alpha = 0.28f),
                    Color.White.copy(alpha = 0.10f),
                    Brand.copy(alpha = 0.30f),
                ),
            )
        } else {
            Brush.verticalGradient(
                listOf(
                    Color.White.copy(alpha = 0.95f),
                    Color.White.copy(alpha = 0.35f),
                    Brand.copy(alpha = 0.18f),
                ),
            )
        }
    /** Content background gradient (top -> bottom). */
    val PageGradient: Brush
        get() = if (darkState) {
            Brush.verticalGradient(listOf(Color(0xFF0D1626), Color(0xFF0B1220)))
        } else {
            Brush.verticalGradient(listOf(Color(0xFFF9FBFE), Color(0xFFF4F7FC)))
        }
}

/** App version shown in Settings > About; keep in step with the
 * packageVersion default in app/build.gradle.kts (MSI 0.1.0). */
/**
 * The ONE soft shadow (Yi 2026-12-22): a single brand-tinted
 * colour at low alpha and a single elevation, used ONLY by
 * truly floating layers — window shell, rule drawer, confirm
 * dialog, tray popup, home/node bottom floats, dropdown menus.
 * Inner planes (main panel, nav capsule, cards, power ring,
 * buttons, switch thumb) cast no shadow at all; a light line
 * border or fill defines their edge. Hover/selected states
 * change fill/border only, never shadow or geometry. Stacked
 * per-component shadows (18/14/12/10/6/3/2dp at alpha 0.22)
 * read as several dark bands, worst down the window's left
 * edge; this token replaces all of them.
 */
internal object FlinkShadow {
    val Color = Color(0xFF1A4FA0).copy(alpha = 0.11f)
    val Elevation = 7.dp
}

/**
 * Dropdown menu container shape (交互稿, Yi 2026-12-22): ONE
 * rounded shape drives the menu surface, its border AND its
 * shadow. Before, the settings menu painted a square white
 * background under a rounded border while the Material surface
 * kept its own small-radius shape, so all four corners read
 * clipped and the shadow broke at the corners.
 */
internal val FlinkMenuShape = RoundedCornerShape(14.dp)

/** Nav selected capsule / rail-bottom person card shapes: ONE
 *  shape drives shadow, clip, background and border so the
 *  corners can never be eaten by a mismatched container clip
 *  (Yi 2026-12-22). Containers leave shadow room on all sides. */
internal val FlinkNavCapsuleShape = RoundedCornerShape(26.dp)
internal val FlinkPersonCardShape = RoundedCornerShape(16.dp)
internal val FlinkWebServiceRowShape = RoundedCornerShape(14.dp)

/** Apply the single soft shadow; floating layers only. */
internal fun Modifier.softShadow(shape: Shape): Modifier =
    this.shadow(
        FlinkShadow.Elevation, shape,
        ambientColor = FlinkShadow.Color, spotColor = FlinkShadow.Color,
    )

/** Buttons are inner planes: flat in every state, hover included. */
@Composable
internal fun flatButtonElevation() = ButtonDefaults.buttonElevation(
    defaultElevation = 0.dp, pressedElevation = 0.dp,
    focusedElevation = 0.dp, hoveredElevation = 0.dp,
    disabledElevation = 0.dp,
)

/**
 * Liquid-glass surface: translucent gradient fill (brighter at
 * the top edge, like light catching glass) and a highlight
 * stroke. The sky / Atlas art behind stays visible. Flat by
 * default; only a truly floating layer passes floating = true
 * to take the single soft shadow.
 */
fun Modifier.glassSurface(radius: Int, strong: Boolean = false, floating: Boolean = false): Modifier {
    val shape = RoundedCornerShape(radius.dp)
    val top = if (strong) 0.78f else 0.62f
    val bottom = if (strong) 0.62f else 0.42f
    return this
        .then(if (floating) Modifier.softShadow(shape) else Modifier)
        .clip(shape)
        .background(
            Brush.verticalGradient(
                listOf(FlinkColors.Surface.copy(alpha = top), FlinkColors.Surface.copy(alpha = bottom)),
            ),
        )
        .border(1.dp, FlinkColors.GlassStroke, shape)
}

/** 36dp linear icon action: dark grey default, blue on light
 * hover/pressed/busy wash feedback only, never rotates
 * (Yi 2026-12-23), tooltip label via semantics. */
@Composable
private fun IconActionButton(
    icon: FlinkIcon, busy: Boolean, tooltip: String,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val pressed by interaction.collectIsPressedAsState()
    Box(
        Modifier.size(36.dp).clip(RoundedCornerShape(10.dp))
            .background(
                if (pressed) Color(0xFFD6E6FD)
                else if (hovered || busy) Color(0xFFE8F1FE)
                else Color.Transparent,
            )
            .hoverable(interaction)
            .clickable(
                interactionSource = interaction, indication = null,
                enabled = !busy,
            ) { onClick() }
            .semantics { contentDescription = tooltip },
        contentAlignment = Alignment.Center,
    ) {
        FlinkIconGlyph(
            icon, 19,
            if (hovered || busy || pressed) FlinkColors.Brand
            else Color(0xFF374151),
            strokeWidth = 2.2f,
        )
    }
}

/** Short failure classification shown after 超时/失败 so a
 *  DNS-poisoned third-party node reads differently from a
 *  blackholed direct path (Yi 2026-12-23). */
internal fun latencyReasonSuffix(reason: LatencyFailReason): String =
    when (reason) {
        LatencyFailReason.DNS -> "·DNS"
        LatencyFailReason.NO_ANSWER -> "·无响应"
        LatencyFailReason.REFUSED -> "·被拒绝"
        LatencyFailReason.PROXY -> "·代理"
        LatencyFailReason.LOCAL_ANSWER -> "·本地应答"
        LatencyFailReason.UNREACHABLE -> "·不可达"
        LatencyFailReason.NO_DIRECT_PATH -> "·无法直连测速"
    }

const val FlinkAppVersion = "0.1.15"

/** Real external destinations. Account transactions live in the user
 * center (Portal) by concept design; the client never fakes them. */
object FlinkLinks {
    // No Portal link here: account/commercial destinations go
    // through PortalDestination + the backend config so isolated
    // mode can redirect or block them. Help/terms/privacy are
    // public information pages.
    const val Help = "https://flinkvpn.com"
    const val Terms = "https://flinkvpn.com/terms"
    const val Privacy = "https://flinkvpn.com/privacy"
    const val Telegram = "https://t.me/flyline_vpn_bot"
    const val Website = "https://flinkvpn.com"
    const val GitHub = "https://github.com/gccltd/flylink-desktop"
}

enum class Screen { Login, Register, VerifyEmail, ResetPassword, Home, Nodes, Account, Settings, NoPlan }

val Screen.isAuth: Boolean
    get() = this == Screen.Login || this == Screen.Register ||
        this == Screen.VerifyEmail || this == Screen.ResetPassword

/**
 * Navigation state with an explicit return target.
 *
 * Entering an auth screen from a main screen remembers that main
 * screen; moving between auth screens keeps the original target, so
 * 返回 always lands where the user started instead of trapping them
 * in the login/register/reset loop. Pure logic, unit-tested.
 */
data class NavState(val current: Screen, val returnTo: Screen = Screen.Home) {
    fun navigate(target: Screen): NavState = when {
        target == current -> this
        target.isAuth && !current.isAuth -> NavState(target, returnTo = current)
        target.isAuth -> copy(current = target)
        else -> NavState(target, returnTo = target)
    }

    fun back(): NavState =
        if (current.isAuth) NavState(returnTo, returnTo = returnTo) else this
}

/**
 * User settings that are actually implemented and persisted by the
 * host, split-routing choice included. Autostart and kill switch
 * are wired to real OS/engine state (Yi 2026-12-23), never
 * page-only state pretending to work.
 */
/**
 * Font size management (Yi 2026-12-22): 标准 is the current
 * true-black scale; 大字 multiplies every sp token by 1.12
 * via LocalDensity fontScale, applied immediately and
 * persisted. Layout dp geometry is unchanged, pages scroll.
 */
enum class UiFontSize(val scale: Float) {
    Standard(1f),
    Large(1.12f),
}

/** App theme choice (formal batch 1B): follow the OS, or pin
 * light / dark. Persisted by the host; System is the default so
 * a fresh install matches the machine it runs on. */
enum class UiTheme { System, Light, Dark }

/** Resolve the choice against the host-detected OS appearance. */
fun UiTheme.resolvesDark(systemDark: Boolean): Boolean = when (this) {
    UiTheme.System -> systemDark
    UiTheme.Light -> false
    UiTheme.Dark -> true
}

data class UiSettings(
    val launchAtStartup: Boolean = false,
    val killSwitch: Boolean = false,
    val autoConnect: Boolean = false,
    val minimizeToTray: Boolean = true,
    val language: UiLanguage = UiLanguage.Zh,
    val fontChoice: UiFontSize = UiFontSize.Standard,
    val theme: UiTheme = UiTheme.System,
    /** Daily automatic update check (secondary small switch in
     * Settings > About; the capsule download button stays the
     * main action, Yi 2026-12-23). On by default. */
    val autoUpdateCheck: Boolean = true,
    /** Split-routing mode + rules (node page); auto by default. */
    val split: SplitSettings = SplitSettings.default(),
)

/** Host accessibility preferences that change material/motion:
 * reduced motion cancels elastic/long slides, high contrast or
 * transparency-off forces solid surfaces. Detected by the desktop
 * host from the OS; defaults keep the glass look. */
data class UiAccessibility(
    val reduceMotion: Boolean = false,
    val highContrast: Boolean = false,
    val transparencyOff: Boolean = false,
) {
    val solidSurfaces: Boolean get() = highContrast || transparencyOff
}

val LocalUiAccessibility = compositionLocalOf { UiAccessibility() }

/** Real persistence feedback for settings: Saving only while the
 * host write is in flight, Saved only after it succeeded, Failed
 * after the value was rolled back to the last successful one. */
enum class SettingsSaveStatus { Idle, Saving, Saved, Failed }

enum class SettingsField { LaunchAtStartup, KillSwitch, AutoConnect, MinimizeToTray, Language, FontSize, Theme, AutoUpdateCheck, Split, Other }

data class SettingsSaveUi(
    val status: SettingsSaveStatus = SettingsSaveStatus.Idle,
    val failedField: SettingsField? = null,
)

/** Which setting a change touched, for row-level failure copy. */
fun settingsFieldChanged(old: UiSettings, new: UiSettings): SettingsField = when {
    old.launchAtStartup != new.launchAtStartup -> SettingsField.LaunchAtStartup
    old.killSwitch != new.killSwitch -> SettingsField.KillSwitch
    old.autoConnect != new.autoConnect -> SettingsField.AutoConnect
    old.minimizeToTray != new.minimizeToTray -> SettingsField.MinimizeToTray
    old.language != new.language -> SettingsField.Language
    old.fontChoice != new.fontChoice -> SettingsField.FontSize
    old.theme != new.theme -> SettingsField.Theme
    old.autoUpdateCheck != new.autoUpdateCheck -> SettingsField.AutoUpdateCheck
    old.split != new.split -> SettingsField.Split
    else -> SettingsField.Other
}

/** Latest-wins gate for async settings saves: a slow older write
 * completing after a newer change must not overwrite its status
 * or roll the UI back. Pure logic, unit-tested. */
class SettingsSaveGate {
    private var sequence = 0L
    fun begin(): Long = ++sequence
    fun isLatest(token: Long): Boolean = token == sequence
}

/** Auth form draft, hoisted so switching login/register/reset and
 * going back never wipes what the user typed. Passwords stay in
 * memory only; nothing here is persisted. */
class AuthDraft {
    var email by mutableStateOf("")
    var password by mutableStateOf("")
    var confirmPassword by mutableStateOf("")
    var verifyCode by mutableStateOf("")
    var rememberMe by mutableStateOf(true)
    var totpCode by mutableStateOf("")
    var agreeTerms by mutableStateOf(false)
    /** Login tab: 0 = 账号登录, 1 = 订阅链接 (concept dual entry). */
    var loginTab by mutableStateOf(0)
    /** Pasted subscription link draft; memory only, cleared on import. */
    var subLinkText by mutableStateOf("")
}

/**
 * Material typography mapped slot-for-slot onto FlinkType tokens
 * (display slots included) so no Material default size, weight or
 * letter spacing can leak into a widget that reads the theme.
 * Every token already carries the one explicit system family
 * (see FlinkType.kt); LocalTextStyle below is FlinkType.Body.
 */
private fun flinkTypography(): Typography = Typography(
    displayLarge = FlinkType.HeroTitle,
    displayMedium = FlinkType.AuthTitle,
    displaySmall = FlinkType.PageTitle,
    headlineLarge = FlinkType.HeroTitle,
    headlineMedium = FlinkType.AuthTitle,
    headlineSmall = FlinkType.PageTitle,
    titleLarge = FlinkType.Section,
    titleMedium = FlinkType.CardTitle,
    titleSmall = FlinkType.Label,
    bodyLarge = FlinkType.Body,
    bodyMedium = FlinkType.Body,
    bodySmall = FlinkType.Small,
    labelLarge = FlinkType.SmallButton,
    labelMedium = FlinkType.Label,
    labelSmall = FlinkType.Caption,
)

@Composable
fun FlyLinkApp(
    state: ConnectionState = ConnectionState.Disconnected,
    note: String = tr("登录后可查看订阅与节点，选择节点后点击连接。", "Sign in to view your subscription and nodes, pick a node, then connect."),
    buttonLabel: String = tr("连接", "Connect"),
    buttonEnabled: Boolean = false,
    onButtonClick: () -> Unit = {},
    initialScreen: Screen = Screen.Home,
    // Render-test / deep-link seam: 0 account tab, 1 subscription tab.
    initialLoginTab: Int = 0,
    settings: UiSettings = UiSettings(),
    onSettingsChange: (UiSettings) -> Unit = {},
    settingsSaveUi: SettingsSaveUi = SettingsSaveUi(),
    onRetrySettingsSave: () -> Unit = {},
    uiAccessibility: UiAccessibility = UiAccessibility(),
    // Host-detected OS dark appearance; only consulted when the
    // persisted theme choice is System.
    systemDark: Boolean = false,
    // Real update check (host performs the GitHub releases
    // request). Default is an honest failure, never a fake
    // "already latest", for hosts that do not wire it.
    onCheckForUpdates: suspend () -> UpdateCheckResult = {
        UpdateCheckResult.Failed("update check not wired on this host")
    },
    // Result of the host's automatic check at launch, if any;
    // Settings shows it and the button re-checks on demand.
    initialUpdateResult: UpdateCheckResult? = null,
    // Download the release MSI, verify digest + signature, and
    // launch the upgrade only when both pass (host-owned).
    onDownloadAndInstall: suspend (
        UpdateCheckResult.Available,
        (UpdateDownloadProgress) -> Unit,
    ) -> UpdateInstallResult = { _, _ ->
        UpdateInstallResult.Failed("installer not wired on this host")
    },
    onOpenExternal: (String) -> Unit = {},
    skyArt: ImageBitmap? = null,
    shieldArt: ImageBitmap? = null,
    mailArt: ImageBitmap? = null,
    account: AccountUiState = AccountUiState(),
    onLogin: (email: String, password: String, remember: Boolean) -> Unit =
        { _, _, _ -> },
    onImportSubLink: (String) -> Unit = {},
    onRestoreSavedSubLink: () -> Unit = {},
    onSubmitTotp: (String) -> Unit = {},
    onCancelTotp: () -> Unit = {},
    onLogout: () -> Unit = {},
    onRestore: () -> Unit = {},
    onSync: () -> Unit = {},
    onSelectNode: (String) -> Unit = {},
    onTestLatency: () -> Unit = {},
    onUseNode: () -> Unit = onButtonClick,
    onOpenPortal: (PortalDestination) -> Unit = {},
    // Web-login hand-off ("通过 FlinkVPN 登录"): opens the Portal
    // confirm page in the browser and signs in on callback.
    onWebLogin: () -> Unit = {},
    onCancelWebLogin: () -> Unit = {},
    // Tray popup deep link: host sets a screen, app navigates there
    // and reports consumption so the same request is not replayed.
    navRequest: Screen? = null,
    onNavRequestConsumed: () -> Unit = {},
    // Host-owned window chrome (drag area + min/max/close) rendered
    // in the sky title strip; null in render tests / non-desktop.
    titleBarContent: (@Composable RowScope.() -> Unit)? = null,
    // Host drag area, split from the window controls so the auth
    // logo entries can sit between drag area and controls.
    titleBarDragContent: (@Composable RowScope.() -> Unit)? = null,
    // Maximized: square and flush (DWM corner preference off);
    // floating: native DWM rounded corners around this shell.
    windowMaximized: Boolean = false,
    // Render-test / deep-link seam: open the rule drawer at start.
    initialRuleDrawerOpen: Boolean = false,
    // Render-test seam: open the settings language dropdown.
    initialDropdownOpen: Boolean = false,
    // Host window visibility (v0.1.13 memory): hidden to the tray
    // the composition stays alive (state/session/drafts survive),
    // but the Atlas frame clock, the per-second timers and the
    // sky bitmap draw all stop, so a tray-hidden app costs no
    // animation CPU/GPU. Default true for render tests.
    windowVisible: Boolean = true,
    // Host seam for page-scoped art release: the host loads the
    // auth shield/mail bitmaps only while an auth/NoPlan screen
    // is current and drops them on the main screens.
    onScreenChanged: (Screen) -> Unit = {},
) {
    // Language follows the persisted setting; switching in Settings
    // recomposes every tr() call site.
    LanguageState.current = settings.language
    val darkTheme = settings.theme.resolvesDark(systemDark)
    FlinkColors.applyDark(darkTheme)
    MaterialTheme(
        colorScheme = if (darkTheme) {
            darkColorScheme(
                primary = FlinkColors.BrandLight,
                onPrimary = Color.White,
                background = FlinkColors.PageBg,
                surface = FlinkColors.Surface,
                onBackground = FlinkColors.Ink,
                onSurface = FlinkColors.Ink,
                onSurfaceVariant = FlinkColors.Secondary,
                outline = FlinkColors.ControlBorder,
                outlineVariant = FlinkColors.LineWrap,
            )
        } else {
            lightColorScheme(
                primary = FlinkColors.Brand,
                onPrimary = Color.White,
                background = FlinkColors.PageBg,
                surface = Color.White,
                onBackground = FlinkColors.Ink,
                onSurface = FlinkColors.Ink,
                onSurfaceVariant = FlinkColors.Secondary,
                outline = FlinkColors.ControlBorder,
                outlineVariant = FlinkColors.LineWrap,
            )
        },
        typography = flinkTypography(),
        // Concept radii: small buttons/dropdowns 8, inputs/nav 10,
        // primary button 12, cards 20 light-line wrapped.
        shapes = Shapes(
            extraSmall = RoundedCornerShape(8.dp),
            small = RoundedCornerShape(10.dp),
            medium = RoundedCornerShape(12.dp),
            large = RoundedCornerShape(20.dp),
            extraLarge = RoundedCornerShape(20.dp),
        ),
    ) {
      val baseDensity = LocalDensity.current
      CompositionLocalProvider(
        LocalTextStyle provides FlinkType.Body,
        LocalUiAccessibility provides uiAccessibility,
        // Font management: 大字 scales all sp text by 1.12
        // immediately, whole interface; dp layout unchanged.
        LocalDensity provides Density(
            baseDensity.density,
            baseDensity.fontScale * settings.fontChoice.scale,
        ),
      ) {
        var nav by remember { mutableStateOf(NavState(initialScreen)) }
        LaunchedEffect(nav.current) { onScreenChanged(nav.current) }
        val draft = remember { AuthDraft().apply { loginTab = initialLoginTab } }
        // Session timer for the home screen: starts when the engine
        // receipt flips state to Connected, resets on any other state.
        // Hoisted here so leaving/returning to Home keeps counting.
        // Timestamp-based (v0.1.13): the per-second tick only runs
        // while the window is visible; hidden in the tray nothing
        // recomposes, and restoring shows the true elapsed time
        // derived from the monotonic mark, not a paused counter.
        var connectedSeconds by remember { mutableStateOf(0L) }
        var connectedMark by remember {
            mutableStateOf<kotlin.time.TimeMark?>(null)
        }
        LaunchedEffect(state) {
            connectedMark = if (state == ConnectionState.Connected) {
                kotlin.time.TimeSource.Monotonic.markNow()
            } else {
                null
            }
            connectedSeconds = 0L
        }
        LaunchedEffect(connectedMark, windowVisible) {
            val mark = connectedMark ?: return@LaunchedEffect
            if (!windowVisible) return@LaunchedEffect
            while (true) {
                connectedSeconds = mark.elapsedNow().inWholeSeconds
                delay(1000L)
            }
        }
        // Which node the engine receipt actually connected, captured
        // when Connected arrives. Selecting another node afterwards
        // must not relabel it as the connected node.
        var connectedNodeId by remember { mutableStateOf<String?>(null) }
        LaunchedEffect(state) {
            connectedNodeId = if (state == ConnectionState.Connected) {
                account.nodePrefs?.selectedNodeId
            } else null
        }
        // Node search/tab survive leaving and returning to the page.
        var nodeQuery by remember { mutableStateOf("") }
        var nodeTab by remember { mutableStateOf(0) }
        // Rule drawer overlays the whole window (below the title
        // strip) from the shell, so it never squeezes the page.
        var ruleDrawerOpen by remember {
            mutableStateOf(initialRuleDrawerOpen)
        }
        var ruleDrawerAnimateIn by remember {
            mutableStateOf(!initialRuleDrawerOpen)
        }
        val navigate: (Screen) -> Unit = { nav = nav.navigate(it) }
        LaunchedEffect(navRequest) {
            val target = navRequest ?: return@LaunchedEffect
            nav = nav.navigate(target)
            onNavRequestConsumed()
        }
        // Real login success leaves the auth screens for the page the
        // user came from; the draft (email) survives either way.
        var wasImportingSubLink by remember { mutableStateOf(false) }
        LaunchedEffect(account.subLinkImporting, account.subLinkMode) {
            if (wasImportingSubLink && account.subLinkMode &&
                !account.subLinkImporting
            ) {
                // Concept step 3: import lands on node selection.
                nav = NavState(Screen.Nodes)
            }
            wasImportingSubLink = account.subLinkImporting
        }
        var wasSignedIn by remember { mutableStateOf(false) }
        LaunchedEffect(account.signedIn) {
            if (account.signedIn) draft.subLinkText = ""
            if (account.signedIn && nav.current.isAuth &&
                !account.subLinkMode
            ) {
                nav = nav.back()
            }
            // Yi 2026-12-22: logout lands directly on the login
            // screen, never the signed-out account page. Only on
            // the signed-in -> signed-out transition, so a cold
            // start signed out keeps its initial screen. Receipt
            // sentences stay filtered on the login form.
            if (wasSignedIn && !account.signedIn) {
                draft.loginTab = if (account.subLinkMode) 1 else 0
                nav = NavState(Screen.Login, returnTo = Screen.Home)
            }
            wasSignedIn = account.signedIn
        }
        // Replacing a link lands on the subscription tab; a stored
        // link with no active identity defaults there too.
        LaunchedEffect(account.source, account.hasSubLink) {
            if (account.source == NodeSource.SUBSCRIPTION_LINK) {
                draft.loginTab = 1
            }
        }
        // Prefill the remembered account without wiping typed input.
        LaunchedEffect(account.rememberedEmail) {
            val remembered = account.rememberedEmail
            if (remembered != null && draft.email.isEmpty()) {
                draft.email = remembered
            }
        }
        // Yi 2026-12-21: sky.jpg is the whole-window background
        // (title strip + sidebar show it); the main UI sits on a
        // white panel with only a small top-left arc, so the
        // sky wraps the panel instead of a flat page gradient.
        // Opaque edge-to-edge shell (Yi 2026-12-22): the window
        // itself is no longer transparent, so there is no floating
        // 22dp shell / shadow margin inside it — DWM rounds the
        // native window corners on Windows 11 (square maximized /
        // on Win10). The liquid glass lives inside: glass nav,
        // glass cards and the Atlas/sky art are unchanged.
        Box(
            Modifier.fillMaxSize()
                .background(FlinkColors.PageGradient)
                .then(
                    if (windowMaximized) {
                        Modifier
                    } else {
                        // Line wrap defines the edge (Yi
                        // 2026-12-22); DWM supplies the small
                        // native corner + matching border colour.
                        Modifier.border(
                            1.dp,
                            FlinkColors.LineWrap,
                            RoundedCornerShape(0.dp),
                        )
                    },
                ),
        ) {
            // Hidden to tray: do not draw the sky bitmap (its GPU
            // texture can be evicted); the gradient shell remains.
            if (skyArt != null && windowVisible) {
                Image(
                    skyArt, contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                    // Bias right so the blue sphere/wave shows in
                    // the title strip and behind the sidebar instead
                    // of only the pale left edge of sky.jpg.
                    alignment = androidx.compose.ui.BiasAlignment(0.65f, 0f),
                )
                if (darkTheme) {
                    Box(
                        Modifier.fillMaxSize()
                            .background(Color(0xFF060D1A).copy(alpha = 0.62f)),
                    )
                }
            }
        Column(Modifier.fillMaxSize()) {
            // Title strip over the sky: logo top-left (Yi red box),
            // host drag area + window controls on the right.
            Row(
                Modifier.fillMaxWidth().height(55.dp)
                    .background(
                        Brush.verticalGradient(
                            listOf(
                                FlinkColors.TitleSkyDeep,
                                FlinkColors.TitleSkyDeepFade,
                            ),
                        ),
                    )
                    .padding(start = 20.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                LogoRow()
                if (titleBarDragContent != null) {
                    // Host renders drag area, then the three
                    // official logo icons (Main.kt) so they sit
                    // left of the window controls and stay
                    // clickable, on every screen.
                    titleBarDragContent()
                } else {
                    Spacer(Modifier.weight(1f))
                    TitleBarOfficialIcons(onOpenExternal)
                    Spacer(Modifier.width(12.dp))
                }
                if (titleBarContent != null) {
                    titleBarContent()
                }
            }
            // Isolation is never silent: a persistent banner names
            // the isolated backend (or the blocking config error).
            account.backendBanner?.let { banner ->
                Box(
                    Modifier.fillMaxWidth().background(Color(0xFFFFF3CD))
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                ) {
                    Text(
                        banner,
                        color = Color(0xFF664D03),
                        style = FlinkType.SmallStrong,
                    )
                }
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
            when {
                nav.current.isAuth -> AuthLayout(
                    screen = nav.current,
                    draft = draft,
                    account = account,
                    shieldArt = shieldArt,
                    mailArt = mailArt,
                    settings = settings,
                    onSettingsChange = onSettingsChange,
                    onNavigate = navigate,
                    onBack = { nav = nav.back() },
                    onOpenExternal = onOpenExternal,
                    onLogin = onLogin,
                    onImportSubLink = onImportSubLink,
                    onRestoreSavedSubLink = onRestoreSavedSubLink,
                    onSubmitTotp = onSubmitTotp,
                    onCancelTotp = onCancelTotp,
                    onRestore = onRestore,
                    onOpenPortal = onOpenPortal,
                    onWebLogin = onWebLogin,
                    onCancelWebLogin = onCancelWebLogin,
                )
                else -> BoxWithConstraints(Modifier.fillMaxSize()) {
                  // Rail column clamp(180, 20%, 216) (交互稿):
                  // the 1120 window takes the full 216.
                  val railWidth = (maxWidth.value * 0.20f)
                      .coerceIn(180f, 216f)
                  Row(Modifier.fillMaxSize()) {
                    SideNav(nav.current, account, navigate, onOpenExternal, railWidth)
                    // Main content is opaque white (settings
                    // liquid-glass fix 2026-12-22): sky waves must
                    // never run through switches, dropdowns or body
                    // text. Glass stays on the shell/nav/floating
                    // layers; home draws its own Atlas art inside.
                    Box(
                        Modifier.weight(1f).fillMaxHeight()
                            .padding(end = 12.dp, bottom = 12.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(FlinkColors.Surface)
                            .border(1.dp, FlinkColors.LineWrap, RoundedCornerShape(14.dp)),
                    ) {
                        when (nav.current) {
                            Screen.Home -> HomeScreen(
                                state,
                                if (account.subLinkMode &&
                                    state == ConnectionState.Disconnected
                                ) {
                                    tr(
                                        "订阅节点已同步，选择节点后点击连接。",
                                        "Subscription nodes synced. Pick a node, then connect.",
                                    )
                                } else {
                                    note
                                },
                                buttonLabel, buttonEnabled,
                                onButtonClick, account, onSync, navigate,
                                onOpenPortal = onOpenPortal,
                                connectedSeconds = connectedSeconds,
                                connectedNodeId = connectedNodeId,
                                animationsActive = windowVisible,
                            )
                            Screen.Nodes -> NodesScreen(
                                note = note,
                                split = settings.split,
                                onSplitChange = {
                                    onSettingsChange(settings.copy(split = it))
                                },
                                ruleDrawerOpen = ruleDrawerOpen,
                                onManageRules = {
                                    ruleDrawerAnimateIn = true
                                    ruleDrawerOpen = true
                                },
                                query = nodeQuery, onQueryChange = { nodeQuery = it },
                                tab = nodeTab, onTabChange = { nodeTab = it },
                                account = account, connectionState = state,
                                connectedNodeId = connectedNodeId,
                                onNavigate = navigate,
                                onSync = onSync, onSelectNode = onSelectNode,
                                onTestLatency = onTestLatency,
                                onUseNode = onUseNode,
                            )
                            Screen.Account -> AccountScreen(
                                account = account, onNavigate = navigate,
                                onSync = onSync,
                                onLogout = onLogout, onOpenPortal = onOpenPortal,
                                onReplaceSubLink = {
                                    draft.loginTab = 1
                                    navigate(Screen.Login)
                                },
                                onUseAccountLogin = {
                                    draft.loginTab = 0
                                    navigate(Screen.Login)
                                },
                            )
                            Screen.Settings -> SettingsScreen(settings, onSettingsChange, settingsSaveUi, onRetrySettingsSave, initialDropdownOpen, onCheckForUpdates, initialUpdateResult, onDownloadAndInstall, onOpenExternal)
                            Screen.NoPlan -> NoPlanScreen(shieldArt, navigate, onOpenPortal)
                            else -> {}
                        }
                    }
                  }
                }
            }
            // Rule drawer: right-hand overlay over nav + page,
            // under the title strip, with its own scrim (concept
            // 2026-12-22). Only 管理规则 opens it; mode switches
            // never do. Sibling of the page Row inside the
            // content Box, so it overlays instead of squeezing
            // the layout (as a glass-shell sibling the page layer
            // vanished under the scrim on the real Windows window,
            // lucky 2026-12-22, while CI renders looked fine).
            if (ruleDrawerOpen) {
                SplitRuleDrawer(
                    settings = settings.split,
                    onSave = {
                        onSettingsChange(settings.copy(split = it))
                    },
                    onDismiss = { ruleDrawerOpen = false },
                    animateIn = ruleDrawerAnimateIn,
                )
            }
            }
        }
        }
      }
    }
}

// ---------- shared pieces ----------

@Composable
private fun BrandMark(size: Int = 40) {
    // Original horizontal logo F (Yi 2026-12-21/22): the exact
    // hand-drawn vector paths from the approved flinkvpn badge
    // (flinkvpn-badge.svg, cyan -> brand blue -> violet), scaled
    // from its 1200 viewBox — not an AI redraw. The F occupies
    // x 340..892, y 268..796 in that viewBox.
    Canvas(Modifier.size(size.dp)) {
        val brush = Brush.linearGradient(
            listOf(Color(0xFF00D4FF), Color(0xFF006EFF), Color(0xFF6E00FF)),
        )
        val scaleF = this.size.minDimension / 560f
        withTransform({
            translate(
                left = (this@Canvas.size.width - 552f * scaleF) / 2f - 340f * scaleF,
                top = (this@Canvas.size.height - 528f * scaleF) / 2f - 268f * scaleF,
            )
            scale(scaleF, scaleF, pivot = Offset.Zero)
        }) {
            drawPath(
                PathParser().parsePathString(
                    "M368 318 Q560 282 812 268 Q878 284 892 330 Q884 392 812 430 " +
                        "Q640 444 520 446 Q462 478 420 486 Q356 448 340 388 Q342 344 368 318 Z",
                ).toPath(),
                brush,
            )
            drawPath(
                PathParser().parsePathString(
                    "M446 518 Q580 496 696 488 Q748 512 758 552 Q742 610 664 638 " +
                        "Q596 650 548 652 Q516 716 492 780 Q446 796 402 776 " +
                        "Q378 742 398 684 Q424 596 446 518 Z",
                ).toPath(),
                brush,
            )
        }
    }
}

@Composable
private fun LogoRow() {
    // Original horizontal logo above the nav (Yi 2026-12-22):
    // hand-drawn gradient F + FlinkVPN wordmark in the same
    // cyan -> brand blue -> violet gradient as the badge/website,
    // not the plain-blue simplified mark.
    Row(verticalAlignment = Alignment.CenterVertically) {
        BrandMark(25); Spacer(Modifier.width(9.dp))
        Text(
            "FlinkVPN",
            style = FlinkType.LogoWordmark.copy(
                brush = Brush.linearGradient(
                    listOf(Color(0xFF00A8FF), Color(0xFF006EFF), Color(0xFF6E00FF)),
                ),
            ),
        )
    }
}

@Composable
private fun Card(
    modifier: Modifier = Modifier,
    radius: Int = 20,
    contentPadding: PaddingValues = PaddingValues(horizontal = 28.dp, vertical = 22.dp),
    background: Brush? = null,
    content: @Composable () -> Unit,
) {
    // Yi 2026-12-21/22: rounded card wrapped in a light line,
    // radius 20, NO shadow — the line defines the edge.
    Column(
        if (background != null) {
            modifier.clip(RoundedCornerShape(radius.dp))
                .background(background)
                .border(1.dp, FlinkColors.GlassStroke, RoundedCornerShape(radius.dp))
        } else {
            // Liquid-glass card: Atlas / sky shows through.
            modifier.glassSurface(radius)
        }.padding(contentPadding),
    ) { content() }
}

@Composable
private fun PrimaryButton(
    text: String,
    enabled: Boolean = true,
    heightDp: Int = 52,
    onClick: () -> Unit,
) {
    Button(
        onClick = onClick, enabled = enabled,
        modifier = Modifier.fillMaxWidth().height(heightDp.dp),
        shape = RoundedCornerShape(12.dp),
        elevation = flatButtonElevation(),
        colors = ButtonDefaults.buttonColors(containerColor = FlinkColors.Brand),
    ) { Text(text, style = FlinkType.Button, color = Color.White) }
}

@Composable
private fun HintText(text: String, color: Color = FlinkColors.Secondary) {
    if (text.isNotEmpty()) {
        Text(text, color = color, style = FlinkType.Small, modifier = Modifier.padding(top = 10.dp))
    }
}

/**
 * One error style everywhere: small text on a light-red rounded
 * banner, full width, wraps inside its own box — never large red
 * text overlapping page titles (Yi 2026-12-20 screenshot).
 */
@Composable
private fun ErrorBanner(text: String, modifier: Modifier = Modifier) {
    Box(
        modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
            .background(FlinkColors.DangerBg)
            .border(1.dp, FlinkColors.Danger.copy(alpha = 0.35f), RoundedCornerShape(10.dp))
            .padding(horizontal = 12.dp, vertical = 9.dp),
    ) {
        Text(text, color = FlinkColors.DangerText, style = FlinkType.Small)
    }
}

@Composable
private fun PortalButton(
    text: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Spacer(Modifier.height(12.dp))
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth().height(48.dp),
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, FlinkColors.ControlBorder),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = FlinkColors.Brand),
    ) { Text(text, style = FlinkType.SmallButton, color = FlinkColors.Brand) }
}

/**
 * "通过 FlinkVPN 登录" web-login button (Yi-approved concept
 * 2026-12-22, from the original logo): hairline capsule, white
 * fill, 1dp cyan -> blue -> violet gradient outline (same stops
 * as the F mark), original gradient F on the left, black 500
 * text with "FlinkVPN" in the gradient italic wordmark style (LoginBrand token).
 * Same width and 46dp height as the lowered primary login
 * button above it. Hover deepens to a light-blue wash; pressed
 * goes one step deeper (concept states). While waiting for the
 * browser confirmation the capsule keeps its shape and shows
 * the waiting text, disabled.
 */
@Composable
private fun FlinkLoginButton(
    waiting: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val pressed by interaction.collectIsPressedAsState()
    val gradient = Brush.linearGradient(
        listOf(Color(0xFF00D4FF), Color(0xFF006EFF), Color(0xFF6E00FF)),
    )
    Spacer(Modifier.height(12.dp))
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        interactionSource = interaction,
        modifier = Modifier.fillMaxWidth().height(46.dp),
        shape = RoundedCornerShape(999.dp),
        border = BorderStroke(1.dp, gradient),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = when {
                pressed -> Color(0xFFDCEAFF)
                hovered -> Color(0xFFEFF5FF)
                else -> Color.White
            },
            contentColor = Color(0xFF111111),
            disabledContainerColor = Color.White,
            disabledContentColor = Color(0xFF222222),
        ),
    ) {
        BrandMark(22)
        Spacer(Modifier.width(10.dp))
        if (waiting) {
            Text(
                tr(
                    "等待浏览器确认…请在用户中心点确认",
                    "Waiting for browser confirmation…",
                ),
                style = FlinkType.RowTitle,
                color = Color(0xFF222222),
            )
        } else {
            Text(
                buildAnnotatedString {
                    withStyle(SpanStyle(color = Color(0xFF111111))) {
                        append(tr("通过 ", "Sign in with "))
                    }
                    withStyle(
                        FlinkType.LoginBrandSpan.copy(brush = gradient),
                    ) { append("FlinkVPN") }
                    withStyle(SpanStyle(color = Color(0xFF111111))) {
                        append(tr(" 登录", ""))
                    }
                },
                style = FlinkType.RowTitle,
            )
        }
    }
}

/** Input icons: Lucide glyphs (see FlinkIcons.kt). */
private enum class FieldIcon { Mail, Lock, Eye, EyeOff, Code, Search, User }

@Composable
private fun FieldIconGlyph(icon: FieldIcon, color: Color = FlinkColors.Placeholder) {
    FlinkIconGlyph(
        when (icon) {
            FieldIcon.Mail -> FlinkIcon.Mail
            FieldIcon.Lock -> FlinkIcon.Lock
            FieldIcon.Eye -> FlinkIcon.Eye
            FieldIcon.EyeOff -> FlinkIcon.EyeOff
            FieldIcon.Code -> FlinkIcon.Hash
            FieldIcon.Search -> FlinkIcon.Search
            FieldIcon.User -> FlinkIcon.UserRound
        },
        sizeDp = 20, color = color, strokeWidth = 1.9f,
    )
}

/**
 * One input style everywhere (concept): radius 10, white fill,
 * #CEDBEC border, leading icon, 56dp tall — the Material
 * outlined field's own minimum; forcing 48dp squeezed its
 * vertical content padding and clipped the input/placeholder
 * glyphs top and bottom (Yi 2026-12-22, 200% scaling).
 * toggle; the value itself is unchanged by showing/hiding.
 */
@Composable
private fun FlinkTextField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    icon: FieldIcon,
    modifier: Modifier = Modifier,
) {
    OutlinedTextField(
        value, onValueChange,
        placeholder = { Text(placeholder, style = FlinkType.Body, color = FlinkColors.Placeholder) }, singleLine = true,
        textStyle = FlinkType.Body,
        leadingIcon = { FieldIconGlyph(icon) },
        shape = RoundedCornerShape(10.dp),
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = FlinkColors.Brand,
            unfocusedBorderColor = FlinkColors.Border,
            focusedTextColor = FlinkColors.Ink,
            unfocusedTextColor = FlinkColors.Ink,
            focusedPlaceholderColor = FlinkColors.Placeholder,
            unfocusedPlaceholderColor = FlinkColors.Placeholder,
            focusedContainerColor = Color.White,
            unfocusedContainerColor = Color.White,
            cursorColor = FlinkColors.Brand,
        ),
        modifier = modifier.fillMaxWidth().height(56.dp),
    )
}

@Composable
private fun FlinkPasswordField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
) {
    var visible by remember { mutableStateOf(false) }
    OutlinedTextField(
        value, onValueChange,
        placeholder = { Text(placeholder, style = FlinkType.Body, color = FlinkColors.Placeholder) }, singleLine = true,
        textStyle = FlinkType.Body,
        leadingIcon = { FieldIconGlyph(FieldIcon.Lock) },
        trailingIcon = {
            Box(
                Modifier.clip(CircleShape)
                    .clickable { visible = !visible }.padding(8.dp),
            ) {
                FieldIconGlyph(
                    if (visible) FieldIcon.Eye else FieldIcon.EyeOff,
                    if (visible) FlinkColors.Brand else FlinkColors.Placeholder,
                )
            }
        },
        visualTransformation = if (visible) {
            VisualTransformation.None
        } else {
            PasswordVisualTransformation()
        },
        shape = RoundedCornerShape(10.dp),
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = FlinkColors.Brand,
            unfocusedBorderColor = FlinkColors.Border,
            focusedTextColor = FlinkColors.Ink,
            unfocusedTextColor = FlinkColors.Ink,
            focusedPlaceholderColor = FlinkColors.Placeholder,
            unfocusedPlaceholderColor = FlinkColors.Placeholder,
            focusedContainerColor = Color.White,
            unfocusedContainerColor = Color.White,
            cursorColor = FlinkColors.Brand,
        ),
        modifier = Modifier.fillMaxWidth().height(56.dp),
    )
}

private fun emailLooksValid(email: String): Boolean {
    val trimmed = email.trim()
    val at = trimmed.indexOf('@')
    return at > 0 && trimmed.indexOf('.', at) > at + 1 && !trimmed.contains(' ')
}

@Composable
private fun ShieldFallback(modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val w = size.width; val h = size.height
        val shield = Path().apply {
            moveTo(w * 0.5f, h * 0.05f)
            cubicTo(w * 0.68f, h * 0.14f, w * 0.82f, h * 0.16f, w * 0.88f, h * 0.16f)
            cubicTo(w * 0.88f, h * 0.55f, w * 0.72f, h * 0.85f, w * 0.5f, h * 0.97f)
            cubicTo(w * 0.28f, h * 0.85f, w * 0.12f, h * 0.55f, w * 0.12f, h * 0.16f)
            cubicTo(w * 0.18f, h * 0.16f, w * 0.32f, h * 0.14f, w * 0.5f, h * 0.05f)
            close()
        }
        drawPath(shield, Brush.verticalGradient(listOf(Color(0xFF6FA8FF), FlinkColors.Brand)))
        drawPath(shield, Color.White.copy(alpha = 0.35f), style = Stroke(width = 3f))
        val check = Path().apply {
            moveTo(w * 0.34f, h * 0.5f); lineTo(w * 0.46f, h * 0.63f); lineTo(w * 0.68f, h * 0.36f)
        }
        drawPath(check, Color.White, style = Stroke(width = w * 0.055f))
    }
}

@Composable
private fun ArtOrFallback(art: ImageBitmap?, modifier: Modifier) {
    if (art != null) {
        Image(art, contentDescription = null, modifier = modifier, contentScale = ContentScale.Crop)
    } else {
        ShieldFallback(modifier)
    }
}

// ---------- auth ----------

/**
 * Early auth cover (concept 01/02/03/05, restored 2026-12-22):
 * sky shows through, complete glass art bleeds to the panel
 * edges (no card, no rounded clip), title centred above it.
 * Title/subtitle/art follow the concept screen — login shield
 * 安全连接，隐私优先。/ register+verify envelope 一个账户，轻松管理。/
 * reset envelope 重设密码，找回账户。— sharing one component so
 * the cover can never drift between auth screens again.
 */
@Composable
private fun AuthCover(
    art: ImageBitmap?,
    titleLead: String,
    titleAccent: String,
    subtitle: String,
    modifier: Modifier = Modifier,
) {
    Box(modifier) {
        ArtOrFallback(
            art,
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(380.dp)
                // Fade the art's top edge into the sky so no
                // rectangular seam crosses the left panel.
                .graphicsLayer(alpha = 0.99f)
                .drawWithContent {
                    drawContent()
                    drawRect(
                        brush = Brush.verticalGradient(
                            0f to Color.Transparent,
                            0.22f to Color.Black,
                        ),
                        blendMode = BlendMode.DstIn,
                    )
                },
        )
        Column(Modifier.fillMaxSize().padding(horizontal = 36.dp, vertical = 24.dp)) {
            // Concept hero sits ~123dp from the window top
            // (55 title strip + 68 here).
            Spacer(Modifier.height(44.dp))
            Text(
                buildAnnotatedString {
                    append(titleLead)
                    withStyle(SpanStyle(color = FlinkColors.Brand)) {
                        append(titleAccent)
                    }
                },
                style = FlinkType.HeroTitle,
                textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth(),
            )
            Text(
                subtitle,
                style = FlinkType.Body, color = FlinkColors.Secondary, textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 10.dp).fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun AuthLayout(
    screen: Screen,
    draft: AuthDraft,
    account: AccountUiState,
    shieldArt: ImageBitmap?,
    mailArt: ImageBitmap?,
    settings: UiSettings,
    onSettingsChange: (UiSettings) -> Unit,
    onNavigate: (Screen) -> Unit,
    onBack: () -> Unit,
    onOpenExternal: (String) -> Unit,
    onLogin: (String, String, Boolean) -> Unit,
    onImportSubLink: (String) -> Unit = {},
    onRestoreSavedSubLink: () -> Unit = {},
    onSubmitTotp: (String) -> Unit,
    onCancelTotp: () -> Unit,
    onRestore: () -> Unit,
    onOpenPortal: (PortalDestination) -> Unit,
    onWebLogin: () -> Unit = {},
    onCancelWebLogin: () -> Unit = {},
) {
    if (screen == Screen.Login) {
        LoginLayout(
            draft = draft,
            account = account,
            shieldArt = shieldArt,
            settings = settings,
            onSettingsChange = onSettingsChange,
            onNavigate = onNavigate,
            onOpenExternal = onOpenExternal,
            onLogin = onLogin,
            onImportSubLink = onImportSubLink,
            onRestoreSavedSubLink = onRestoreSavedSubLink,
            onSubmitTotp = onSubmitTotp,
            onCancelTotp = onCancelTotp,
            onRestore = onRestore,
            onOpenPortal = onOpenPortal,
            onWebLogin = onWebLogin,
            onCancelWebLogin = onCancelWebLogin,
        )
        return
    }
    Row(Modifier.fillMaxSize()) {
        AuthCover(
            // Concept art: envelope for register/verify/reset,
            // shield only for login.
            mailArt ?: shieldArt,
            titleLead = if (screen == Screen.ResetPassword) {
                tr("重设密码，", "Reset password, ")
            } else {
                tr("一个账户，", "One account, ")
            },
            titleAccent = if (screen == Screen.ResetPassword) {
                tr("找回账户。", "recover it.")
            } else {
                tr("轻松管理。", "easy to manage.")
            },
            subtitle = if (screen == Screen.ResetPassword) {
                tr("在用户中心重设密码后，回到这里登录。", "Reset it in the user center, then sign in here.")
            } else {
                tr("验证邮箱后，即可选购套餐、管理订阅。", "Verify your email to pick a plan and manage your subscription.")
            },
            modifier = Modifier.width(548.dp).fillMaxHeight(),
        )
        Box(
            Modifier.weight(1f).fillMaxHeight()
                .clip(RoundedCornerShape(topStart = 14.dp))
                .background(FlinkColors.Surface)
                .border(1.dp, FlinkColors.LineWrap, RoundedCornerShape(topStart = 14.dp)),
            // Top-aligned like concept 02/03/05: short verify/reset
            // forms must not float to the vertical centre.
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                Modifier.width(420.dp).verticalScroll(rememberScrollState())
                    .padding(top = 28.dp, bottom = 20.dp),
            ) {
                // No top back link on any auth screen (concept
                // 01/02/03/05; Yi 2026-12-22 for login/register):
                // verify/reset keep their bottom return links, so
                // no screen is a dead end.
                Row(
                    Modifier.fillMaxWidth().padding(bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Spacer(Modifier.weight(1f))
                    AuthLanguageSwitch(settings, onSettingsChange)
                }
                when (screen) {
                    Screen.Login -> LoginForm(
                        draft, account, onNavigate, onLogin, onSubmitTotp,
                        onCancelTotp, onRestore, onOpenPortal,
                        onWebLogin = onWebLogin,
                        onCancelWebLogin = onCancelWebLogin,
                    )
                    Screen.Register -> RegisterForm(draft, onNavigate, onOpenExternal, onOpenPortal)
                    Screen.VerifyEmail -> VerifyForm(draft, onNavigate, onOpenPortal)
                    else -> ResetForm(draft, onNavigate, onOpenPortal)
                }
                Spacer(Modifier.height(22.dp))
                AuthFooter(onOpenExternal, Modifier.align(Alignment.CenterHorizontally))
            }
        }
    }
}


/**
 * Login page: early complete shield cover on the left (concept
 * 01, restored 2026-12-22 — the dual-entry rework had replaced
 * it with a three-step list), white panel on the right carrying
 * the 账号登录 / 订阅链接 tabs and the form. The cover is the
 * same for both tabs; only the right column switches.
 */
@Composable
private fun LoginLayout(
    draft: AuthDraft,
    account: AccountUiState,
    shieldArt: ImageBitmap?,
    settings: UiSettings,
    onSettingsChange: (UiSettings) -> Unit,
    onNavigate: (Screen) -> Unit,
    onOpenExternal: (String) -> Unit,
    onLogin: (String, String, Boolean) -> Unit,
    onImportSubLink: (String) -> Unit,
    onRestoreSavedSubLink: () -> Unit,
    onSubmitTotp: (String) -> Unit,
    onCancelTotp: () -> Unit,
    onRestore: () -> Unit,
    onOpenPortal: (PortalDestination) -> Unit,
    onWebLogin: () -> Unit = {},
    onCancelWebLogin: () -> Unit = {},
) {
    val subTab = draft.loginTab == 1 &&
        account.phase != AccountPhase.TOTP_REQUIRED
    Row(Modifier.fillMaxSize()) {
        // Left: early complete shield cover (concept 01). Weight
        // (not fixed 548dp) so the 420dp form still fits at the
        // 960dp minimum window; at 1120dp this is ~548dp.
        // Form column 420dp matches the concept column width.
        AuthCover(
            shieldArt,
            titleLead = tr("安全连接，", "Secure connection, "),
            titleAccent = tr("隐私优先。", "privacy first."),
            subtitle = tr("登录后即可查看套餐、选择节点。", "Sign in to see your plan and pick a node."),
            modifier = Modifier.weight(0.98f).fillMaxHeight(),
        )
        // Right: language, tabs, form, footer links. No back link
        // on login (Yi 2026-12-22, same as register).
        Box(
            Modifier.weight(1.02f).fillMaxHeight()
                .clip(RoundedCornerShape(topStart = 14.dp))
                .background(FlinkColors.Surface)
                .border(1.dp, FlinkColors.LineWrap, RoundedCornerShape(topStart = 14.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                Modifier.width(420.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(vertical = 20.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Spacer(Modifier.weight(1f))
                    AuthLanguageSwitch(settings, onSettingsChange)
                }
                if (account.phase != AccountPhase.TOTP_REQUIRED) {
                    AuthTabs(
                        subTab = subTab,
                        onSelect = { draft.loginTab = it },
                    )
                    Spacer(Modifier.height(16.dp))
                }
                if (subTab) {
                    SubLinkForm(
                        draft = draft,
                        account = account,
                        onImportSubLink = onImportSubLink,
                        onRestoreSavedSubLink = onRestoreSavedSubLink,
                        onUseAccountLogin = { draft.loginTab = 0 },
                    )
                } else {
                    LoginForm(
                        draft, account, onNavigate, onLogin,
                        onSubmitTotp, onCancelTotp, onRestore, onOpenPortal,
                        onWebLogin = onWebLogin,
                        onCancelWebLogin = onCancelWebLogin,
                    )
                }
                Spacer(Modifier.height(22.dp))
                AuthFooter(onOpenExternal, Modifier.align(Alignment.CenterHorizontally))
            }
        }
    }
}

/** 账号登录 / 订阅链接 segmented tabs (concept). */
@Composable
private fun AuthTabs(subTab: Boolean, onSelect: (Int) -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
            .background(FlinkColors.AuxBg)
            .border(1.dp, FlinkColors.LineWrap, RoundedCornerShape(12.dp))
            .padding(4.dp),
    ) {
        listOf(
            tr("账号登录", "Account"),
            tr("订阅链接", "Subscription link"),
        ).forEachIndexed { i, label ->
            val selected = (i == 1) == subTab
            Box(
                Modifier.weight(1f).height(44.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(if (selected) Color.White else Color.Transparent)
                    .border(
                        1.dp,
                        if (selected) FlinkColors.LineWrap else Color.Transparent,
                        RoundedCornerShape(10.dp),
                    )
                    .clickable { onSelect(i) },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    label,
                    style = if (selected) FlinkType.TabSelected else FlinkType.Tab,
                    color = if (selected) FlinkColors.Brand else FlinkColors.Secondary,
                )
            }
        }
    }
}

/** Subscription-link form (concept right column). */
@Composable
private fun SubLinkForm(
    draft: AuthDraft,
    account: AccountUiState,
    onImportSubLink: (String) -> Unit,
    onRestoreSavedSubLink: () -> Unit,
    onUseAccountLogin: () -> Unit,
) {
    var hint by remember { mutableStateOf("") }
    val clipboard = LocalClipboardManager.current
    val importing = account.subLinkImporting
    if (account.source == NodeSource.SUBSCRIPTION_LINK) {
        account.error?.let { ErrorBanner(it, Modifier.padding(bottom = 12.dp)) }
        account.notice?.let {
            Text(
                it, color = FlinkColors.Secondary, style = FlinkType.Small,
                modifier = Modifier.padding(bottom = 12.dp),
            )
        }
    }
    FieldLabel(tr("订阅链接", "Subscription link"))
    OutlinedTextField(
        draft.subLinkText,
        { draft.subLinkText = it },
        placeholder = {
            Text(
                "https://example.com/subscribe?token=••••••\n" +
                    tr("在此粘贴您的订阅链接", "Paste your subscription link here"),
                style = FlinkType.Body, color = FlinkColors.Placeholder,
            )
        },
        singleLine = false,
        minLines = 3,
        maxLines = 3,
        textStyle = FlinkType.Small,
        shape = RoundedCornerShape(12.dp),
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = FlinkColors.Brand,
            unfocusedBorderColor = FlinkColors.Border,
            focusedTextColor = FlinkColors.Ink,
            unfocusedTextColor = FlinkColors.Ink,
            focusedPlaceholderColor = FlinkColors.Placeholder,
            unfocusedPlaceholderColor = FlinkColors.Placeholder,
            focusedContainerColor = Color.White,
            unfocusedContainerColor = Color.White,
            cursorColor = FlinkColors.Brand,
        ),
        modifier = Modifier.fillMaxWidth(),
    )
    Row(
        Modifier.fillMaxWidth().padding(top = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            tr("链接仅保存在本机，用于同步节点", "Link stays on this device, for node sync"),
            style = FlinkType.Small, color = FlinkColors.Secondary,
            modifier = Modifier.weight(1f),
        )
        OutlinedButton(
            onClick = {
                val text = clipboard.getText()?.text?.trim().orEmpty()
                if (text.isEmpty()) {
                    hint = tr(
                        "剪贴板里没有链接，请先复制订阅链接再点粘贴。",
                        "Clipboard is empty. Copy the subscription link first.",
                    )
                } else {
                    draft.subLinkText = text
                    hint = ""
                }
            },
            modifier = Modifier.width(104.dp).height(42.dp),
            shape = RoundedCornerShape(10.dp),
            border = BorderStroke(1.dp, FlinkColors.ControlBorder),
            colors = ButtonDefaults.outlinedButtonColors(
                containerColor = FlinkColors.AuxBg,
                contentColor = FlinkColors.Brand,
            ),
        ) {
            Text(tr("粘贴", "Paste"), style = FlinkType.SmallButton, color = FlinkColors.Brand)
        }
    }
    Spacer(Modifier.height(18.dp))
    PrimaryButton(
        if (importing) tr("导入中…", "Importing…")
        else tr("导入并使用  →", "Import and use  →"),
        enabled = !importing,
    ) {
        if (draft.subLinkText.isBlank()) {
            hint = tr("请先粘贴订阅链接。", "Paste the subscription link first.")
        } else {
            hint = ""
            onImportSubLink(draft.subLinkText)
        }
    }
    HintText(hint)
    if (account.hasSubLink && !account.subLinkMode) {
        PortalButton(tr("恢复已保存的订阅", "Restore saved subscription")) {
            onRestoreSavedSubLink()
        }
    }
    Spacer(Modifier.height(18.dp))
    Card(
        Modifier.fillMaxWidth(), radius = 14,
        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(36.dp).clip(CircleShape)
                    .background(FlinkColors.Connected),
                contentAlignment = Alignment.Center,
            ) {
                FlinkIconGlyph(FlinkIcon.Check, 18, Color.White, strokeWidth = 3f)
            }
            Spacer(Modifier.width(14.dp))
            Column {
                Text(
                    tr("导入成功后自动同步节点", "Nodes sync automatically after import"),
                    style = FlinkType.BodyStrong,
                )
                Text(
                    tr(
                        "节点名称、协议与地区按订阅内容显示",
                        "Node names, protocols and regions come from the subscription",
                    ),
                    style = FlinkType.Small, color = FlinkColors.Secondary,
                    modifier = Modifier.padding(top = 3.dp),
                )
            }
        }
    }
    Row(
        Modifier.fillMaxWidth().padding(top = 18.dp),
        horizontalArrangement = Arrangement.Center,
    ) {
        Text(
            tr("已有账号？", "Already have an account?"),
            style = FlinkType.Body, color = FlinkColors.Secondary,
        )
        Text(
            tr("  使用账号登录", "  Sign in with account"),
            color = FlinkColors.Brand, style = FlinkType.LinkStrong,
            modifier = Modifier.clickable { onUseAccountLogin() },
        )
    }
}

/** Concept EN switch: globe + EN, same on every auth screen. */
@Composable
private fun AuthLanguageSwitch(
    settings: UiSettings,
    onSettingsChange: (UiSettings) -> Unit,
) {
    Row(
        Modifier.clickable {
            onSettingsChange(
                settings.copy(
                    language = if (settings.language == UiLanguage.En) {
                        UiLanguage.Zh
                    } else {
                        UiLanguage.En
                    },
                ),
            )
        }.padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FlinkIconGlyph(FlinkIcon.Globe, 16, FlinkColors.Secondary)
        Spacer(Modifier.width(6.dp))
        Text(
            if (settings.language == UiLanguage.En) "中文" else "EN",
            style = FlinkType.Small,
            color = FlinkColors.Ink,
        )
    }
}

/** Concept footer: ? 帮助中心 | 服务条款 | 隐私政策, wide gaps, 13px. */
@Composable
private fun AuthFooter(onOpenExternal: (String) -> Unit, modifier: Modifier = Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier.clickable { onOpenExternal(FlinkLinks.Help) }
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FlinkIconGlyph(FlinkIcon.CircleHelp, 15, FlinkColors.Secondary)
            Spacer(Modifier.width(5.dp))
            Text(tr("帮助中心", "Help center"), color = FlinkColors.Secondary, style = FlinkType.Small)
        }
        Text("    |    ", color = FlinkColors.Secondary, style = FlinkType.Small)
        FooterLink(tr("服务条款", "Terms of Service")) { onOpenExternal(FlinkLinks.Terms) }
        Text("    |    ", color = FlinkColors.Secondary, style = FlinkType.Small)
        FooterLink(tr("隐私政策", "Privacy Policy")) { onOpenExternal(FlinkLinks.Privacy) }
    }
}

/** Concept checkbox: ~16dp visual, light border (Material default
 *  is a 20dp box with a dark outline). */
@Composable
private fun AuthCheckbox(checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Checkbox(
        checked, onCheckedChange,
        modifier = Modifier.size(34.dp)
            .graphicsLayer(scaleX = 0.8f, scaleY = 0.8f),
        colors = CheckboxDefaults.colors(
            checkedColor = FlinkColors.Brand,
            uncheckedColor = Color(0xFFB9C9DE),
            checkmarkColor = Color.White,
        ),
    )
}

/** Concept 02/03 steps: numbered circles joined by lines,
 *  current step brand-blue, done steps check, todo grey. */
@Composable
private fun AuthSteps(current: Int) {
    val labels = listOf(
        tr("填写信息", "Details"),
        tr("验证邮箱", "Verify email"),
        tr("完成", "Done"),
    )
    Row(
        Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 22.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        labels.forEachIndexed { i, label ->
            if (i > 0) {
                Box(
                    Modifier.weight(1f).height(1.dp)
                        .background(FlinkColors.Divider),
                )
                Spacer(Modifier.width(10.dp))
            }
            Box(
                Modifier.size(20.dp).clip(CircleShape)
                    .background(
                        when {
                            i < current -> FlinkColors.SelectedBg
                            i == current -> FlinkColors.Brand
                            else -> FlinkColors.LockedBg
                        },
                    ),
                contentAlignment = Alignment.Center,
            ) {
                if (i < current) {
                    FlinkIconGlyph(FlinkIcon.Check, 12, FlinkColors.Brand, strokeWidth = 3f)
                } else {
                    Text(
                        "${i + 1}",
                        style = FlinkType.Micro,
                        color = if (i == current) Color.White else FlinkColors.Secondary,
                    )
                }
            }
            Spacer(Modifier.width(6.dp))
            Text(
                label,
                style = if (i == current) FlinkType.SmallStrong else FlinkType.Small,
                color = if (i == current) FlinkColors.Brand else FlinkColors.Secondary,
            )
            if (i < labels.lastIndex) Spacer(Modifier.width(10.dp))
        }
    }
}

@Composable
private fun FooterLink(text: String, onClick: () -> Unit) {
    Text(
        text, color = FlinkColors.Secondary, style = FlinkType.Small,
        modifier = Modifier.clickable { onClick() }.padding(vertical = 4.dp),
    )
}

@Composable
private fun FieldLabel(text: String) {
    Text(text, style = FlinkType.Label, modifier = Modifier.padding(bottom = 8.dp))
}

/** Logout / clear bookkeeping receipts must never render on
 *  the login form (Yi 2026-12-22). Failure copy (未能清除)
 *  stays visible via error, not notice. */
internal fun isLoginReceiptNotice(notice: String): Boolean =
    notice.startsWith("已退出") ||
        notice.contains("已清除") ||
        notice.contains("已删除") ||
        notice.contains("signed out", ignoreCase = true) ||
        notice.contains("cleared", ignoreCase = true)

@Composable
private fun LoginForm(
    draft: AuthDraft,
    account: AccountUiState,
    onNavigate: (Screen) -> Unit,
    onLogin: (String, String, Boolean) -> Unit,
    onSubmitTotp: (String) -> Unit,
    onCancelTotp: () -> Unit,
    onRestore: () -> Unit,
    onOpenPortal: (PortalDestination) -> Unit,
    onWebLogin: () -> Unit = {},
    onCancelWebLogin: () -> Unit = {},
) {
    var hint by remember { mutableStateOf("") }
    // Isolated mode signs in with the backend's iso-login test
    // username (not an email, never a production account).
    val isolated = account.isolatedMode
    // Concept 01 right-column title; the subscription tab added
    // later sits above it and must not replace it.
    Text(tr("欢迎回来", "Welcome back"), style = FlinkType.AuthTitle)
    Text(
        if (isolated) {
            tr("使用隔离测试账号登录（用户名 + 密码，非生产账号）", "Sign in with the isolated test account (username + password, not production)")
        } else {
            tr("使用邮箱和密码登录 FlinkVPN", "Sign in to FlinkVPN with email and password")
        },
        style = FlinkType.Body, color = FlinkColors.Secondary,
        modifier = Modifier.padding(top = 6.dp, bottom = 18.dp),
    )
    // Account-login feedback only. Subscription-link state (import
    // receipts, save warnings) belongs to the 订阅链接 tab; showing
    // it here leaked internal bookkeeping onto the login form
    // (Yi 2026-12-22). SubLinkForm gates the mirror image.
    account.error?.let { ErrorBanner(it, Modifier.padding(bottom = 12.dp)) }
    if (account.source != NodeSource.SUBSCRIPTION_LINK) {
        // Never expose logout/clear receipts on the login form
        // (Yi 2026-12-22): 已退出…已清除 is internal bookkeeping.
        account.notice?.takeUnless { isLoginReceiptNotice(it) }?.let {
            Text(it, color = FlinkColors.Secondary, style = FlinkType.Small, modifier = Modifier.padding(bottom = 12.dp))
        }
    }
    if (account.phase == AccountPhase.TOTP_REQUIRED) {
        // Real second factor: the code goes to Cognito, never stored.
        Text(
            tr("该账号已开启动态验证码，请输入验证器中的 6 位验证码。", "This account has two-factor authentication. Enter the 6-digit code from your authenticator."),
            style = FlinkType.Body, color = FlinkColors.Secondary, modifier = Modifier.padding(bottom = 18.dp),
        )
        FieldLabel(tr("动态验证码", "Two-factor code"))
        FlinkTextField(
            draft.totpCode,
            { if (it.length <= 6 && it.all(Char::isDigit)) draft.totpCode = it },
            tr("6 位验证码", "6-digit code"), FieldIcon.Code,
        )
        Spacer(Modifier.height(20.dp))
        PrimaryButton(tr("验证并登录", "Verify and sign in"), enabled = draft.totpCode.length == 6, heightDp = 46) {
            val submitted = draft.totpCode
            draft.totpCode = ""
            onSubmitTotp(submitted)
        }
        TextButton(onClick = onCancelTotp) { Text(tr("取消，返回登录", "Cancel, back to sign in"), style = FlinkType.Link, color = FlinkColors.Brand) }
        return
    }
    if (account.phase == AccountPhase.RESTORING) {
        Text(
            tr("正在恢复登录状态…", "Restoring sign-in…"),
            style = FlinkType.Body, color = FlinkColors.Secondary, modifier = Modifier.padding(bottom = 14.dp),
        )
    }
    FieldLabel(if (isolated) tr("隔离用户名", "Isolated username") else tr("电子邮箱", "Email"))
    FlinkTextField(
        draft.email, { draft.email = it },
        if (isolated) tr("请输入隔离用户名", "Enter isolated username") else tr("请输入邮箱地址", "Enter email address"),
        if (isolated) FieldIcon.User else FieldIcon.Mail,
    )
    Spacer(Modifier.height(14.dp))
    FieldLabel(tr("密码", "Password"))
    FlinkPasswordField(draft.password, { draft.password = it }, tr("请输入密码", "Enter password"))
    if (isolated) {
        // Iso token lives ~1h with no refresh token: nothing is
        // remembered, and there is no password reset to offer.
        Text(
            tr("隔离登录有效期约 1 小时，不保存登录状态；", "Isolated sign-in lasts about 1 hour and is not remembered; ") +
                tr("重启客户端或到期后需重新登录。不保存密码。", "sign in again after restart or expiry. Password is never saved."),
            color = FlinkColors.Secondary, style = FlinkType.Small,
            modifier = Modifier.padding(top = 12.dp, bottom = 14.dp),
        )
    } else {
        Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            AuthCheckbox(draft.rememberMe) { draft.rememberMe = it }; Text(tr("记住我", "Remember me"), style = FlinkType.Body, color = FlinkColors.BodyDark)
            Spacer(Modifier.weight(1f))
            TextButton(onClick = { onNavigate(Screen.ResetPassword) }) { Text(tr("忘记密码？", "Forgot password?"), style = FlinkType.Link, color = FlinkColors.Brand) }
        }
        // Yi 2026-12-22: no internal storage receipt on the
        // login form; only warn when sign-in won't persist.
        if (!account.persistentSessionAvailable) {
            Text(
                tr("重启后需重新登录；不保存密码。", "Sign in again after restart. Password is never saved."),
                color = FlinkColors.Secondary, style = FlinkType.Small,
                modifier = Modifier.padding(bottom = 10.dp),
            )
        }
    }
    val signingIn = account.phase == AccountPhase.SIGNING_IN
    // Login buttons lowered to 46dp (Yi 2026-12-22, concept
    // button was 52): primary and the FlinkVPN capsule match.
    PrimaryButton(
        if (signingIn) tr("登录中…", "Signing in…") else tr("登录  →", "Sign in  →"),
        enabled = !signingIn && account.phase != AccountPhase.RESTORING,
        heightDp = 46,
    ) {
        hint = when {
            isolated && draft.email.isBlank() -> tr("请先填写隔离用户名。", "Enter the isolated username first.")
            !isolated && !emailLooksValid(draft.email) ->
                tr("请先填写正确的邮箱地址。", "Enter a valid email address first.")
            draft.password.isEmpty() -> tr("请先填写密码。", "Enter your password first.")
            else -> ""
        }
        if (hint.isEmpty()) {
            // Password leaves the draft at submit; only the login
            // exchange (SRP in production, iso-login in isolated
            // mode) sees it, and it is never persisted.
            val submitted = draft.password
            draft.password = ""
            onLogin(
                draft.email.trim(), submitted,
                if (isolated) false else draft.rememberMe,
            )
        }
    }
    HintText(hint)
    if (!isolated) {
        if (account.rememberedEmail != null &&
            account.phase == AccountPhase.SIGNED_OUT
        ) {
            Text(tr("恢复登录", "Restore sign-in"), style = FlinkType.Link, color = FlinkColors.Brand, modifier = Modifier.clickable { onRestore() }.padding(vertical = 4.dp))
        }
        // Web-login hand-off: browser confirm at the Portal, then
        // the loopback callback signs this client in. While
        // waiting, the button shows the waiting state and a
        // cancel entry appears; isolated mode never reaches here
        // (the whole block is production-only).
        FlinkLoginButton(
            waiting = account.webLoginWaiting,
            enabled = !account.webLoginWaiting &&
                account.phase != AccountPhase.RESTORING,
        ) { onWebLogin() }
        if (account.webLoginWaiting) {
            TextButton(onClick = onCancelWebLogin) {
                Text(
                    tr("取消网页登录", "Cancel web sign-in"),
                    style = FlinkType.Link, color = FlinkColors.Brand,
                )
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 14.dp), horizontalArrangement = Arrangement.Center) {
            Text(tr("还没有账户？", "No account yet?"), style = FlinkType.Body, color = FlinkColors.Secondary)
            Text(tr("  立即注册", "  Register now"), color = FlinkColors.Brand, style = FlinkType.LinkStrong,
                modifier = Modifier.clickable { onNavigate(Screen.Register) })
        }
    }
}

/**
 * Official channels as logo-only buttons in the window title
 * strip (Yi 2026-12-22): Telegram / official website / GitHub
 * moved out of the login form's bottom capsule row to the top
 * of the window, left of min/max/close, icons only (the label
 * stays as the accessibility description). Real brand marks:
 * Telegram blue circle + paper plane, the original cyan ->
 * blue -> violet gradient F (BrandMark, same paths as the
 * website/badge — not the old blue tile with a white F), and
 * the GitHub octocat path. Present on every screen because the
 * title strip is; the account page's duplicate capsule row is
 * gone with the login one.
 */
@Composable
internal fun TitleBarOfficialIcons(onOpenExternal: (String) -> Unit) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TitleBarLogoButton(tr("Telegram 联系我们", "Telegram")) {
            onOpenExternal(FlinkLinks.Telegram)
        }
        TitleBarLogoButton(tr("官方网站", "Website")) {
            onOpenExternal(FlinkLinks.Website)
        }
        TitleBarLogoButton(tr("GitHub 源码", "GitHub")) {
            onOpenExternal(FlinkLinks.GitHub)
        }
    }
}

@Composable
private fun TitleBarLogoButton(label: String, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    Box(
        Modifier.size(38.dp)
            .clip(CircleShape)
            // No translucent white circle behind the logo
            // (Yi 2026-12-22); hover is a faint wash only,
            // alpha-only so it never flashes grey.
            .background(Color.White.copy(alpha = if (hovered) 0.35f else 0f))
            .hoverable(interaction)
            .clickable(
                interactionSource = interaction, indication = null,
                role = Role.Button,
            ) { onClick() }
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        when {
            label.startsWith("Telegram") -> TelegramIcon(22)
            label.startsWith("GitHub") -> GitHubIcon(22)
            else -> BrandMark(22)
        }
    }
}

@Composable
private fun TelegramIcon(iconSize: Int = 20) {
    Canvas(Modifier.size(iconSize.dp)) {
        drawCircle(
            brush = Brush.linearGradient(listOf(Color(0xFF37AEE2), Color(0xFF1E96C8))),
            radius = size.minDimension / 2f,
        )
        val w = size.width; val h = size.height
        val plane = Path().apply {
            moveTo(w * 0.78f, h * 0.24f)
            lineTo(w * 0.22f, h * 0.47f)
            lineTo(w * 0.40f, h * 0.56f)
            lineTo(w * 0.47f, h * 0.78f)
            lineTo(w * 0.57f, h * 0.62f)
            lineTo(w * 0.70f, h * 0.72f)
            close()
        }
        drawPath(plane, Color.White)
    }
}

@Composable
private fun GitHubIcon(iconSize: Int = 20) {
    val path = remember {
        PathParser().parsePathString(
            "M12 .297c-6.63 0-12 5.373-12 12c0 5.303 3.438 9.8 8.205 11.385c.6.113.82-.258.82-.577c0-.285-.01-1.04-.015-2.04c-3.338.724-4.042-1.61-4.042-1.61C4.422 18.07 3.633 17.7 3.633 17.7c-1.087-.744.084-.729.084-.729c1.205.084 1.838 1.236 1.838 1.236c1.07 1.835 2.809 1.305 3.495.998c.108-.776.417-1.305.76-1.605c-2.665-.3-5.466-1.332-5.466-5.93c0-1.31.465-2.38 1.235-3.22c-.135-.303-.54-1.523.105-3.176c0 0 1.005-.322 3.3 1.23c.96-.267 1.98-.399 3-.405c1.02.006 2.04.138 3 .405c2.28-1.552 3.285-1.23 3.285-1.23c.645 1.653.24 2.873.12 3.176c.765.84 1.23 1.91 1.23 3.22c0 4.61-2.805 5.625-5.475 5.92c.42.36.81 1.096.81 2.22c0 1.606-.015 2.896-.015 3.286c0 .315.21.69.825.57C20.565 22.092 24 17.592 24 12.297c0-6.627-5.373-12-12-12"
        ).toPath()
    }
    Canvas(Modifier.size(iconSize.dp)) {
        scale(this.size.width / 24f, this.size.height / 24f, pivot = Offset.Zero) {
            drawPath(path, Color(0xFF181717))
        }
    }
}

@Composable
private fun RegisterForm(
    draft: AuthDraft, onNavigate: (Screen) -> Unit,
    onOpenExternal: (String) -> Unit, onOpenPortal: (PortalDestination) -> Unit,
) {
    var hint by remember { mutableStateOf("") }
    Text(tr("创建账户", "Create account"), style = FlinkType.AuthTitle)
    // Concept 02 steps (numbered circles + lines).
    AuthSteps(current = 0)
    FieldLabel(tr("电子邮箱", "Email"))
    FlinkTextField(draft.email, { draft.email = it }, tr("请输入邮箱地址", "Enter email address"), FieldIcon.Mail)
    Spacer(Modifier.height(16.dp))
    FieldLabel(tr("设置密码", "Set password"))
    FlinkPasswordField(draft.password, { draft.password = it }, tr("请输入密码", "Enter password"))
    // Concept hint; same policy the user center enforces.
    Text(
        tr("至少 8 位，包含大写字母、数字和符号", "At least 8 characters with an uppercase letter, a number, and a symbol"),
        style = FlinkType.Small, color = FlinkColors.Secondary,
        modifier = Modifier.padding(top = 8.dp),
    )
    Spacer(Modifier.height(16.dp))
    FieldLabel(tr("确认密码", "Confirm password"))
    FlinkPasswordField(draft.confirmPassword, { draft.confirmPassword = it }, tr("请再次输入密码", "Enter password again"))
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        AuthCheckbox(draft.agreeTerms) { draft.agreeTerms = it }
        Text(tr("我已阅读并同意", "I have read and agree to "), style = FlinkType.Small)
        Text(tr("《服务条款》", "Terms of Service"), color = FlinkColors.Brand, style = FlinkType.Small,
            modifier = Modifier.clickable { onOpenExternal(FlinkLinks.Terms) })
        Text(tr("和", " and "), style = FlinkType.Small)
        Text(tr("《隐私政策》", "Privacy Policy"), color = FlinkColors.Brand, style = FlinkType.Small,
            modifier = Modifier.clickable { onOpenExternal(FlinkLinks.Privacy) })
    }
    // Registration really happens in the user center (this client
    // sends no code), so the primary button is that real action —
    // not a grey 注册 that only shows a hint, with the real entry
    // duplicated below it.
    PrimaryButton(tr("在用户中心注册  →", "Register in the user center  →")) {
        hint = when {
            !draft.agreeTerms -> tr("请先阅读并同意服务条款和隐私政策。", "Please read and agree to the Terms and Privacy Policy first.")
            !emailLooksValid(draft.email) -> tr("请先填写正确的邮箱地址。", "Enter a valid email address first.")
            draft.password.length < 8 ||
                draft.password.none { it.isUpperCase() } ||
                draft.password.none { it.isDigit() } ||
                draft.password.all { it.isLetterOrDigit() } ->
                tr("密码至少 8 位，包含大写字母、数字和符号。", "Password: at least 8 characters with an uppercase letter, a number, and a symbol.")
            draft.password != draft.confirmPassword -> tr("两次输入的密码不一致，请检查。", "Passwords do not match. Please check.")
            else -> ""
        }
        if (hint.isEmpty()) onOpenPortal(PortalDestination.REGISTER)
    }
    HintText(hint)
    Row(Modifier.fillMaxWidth().padding(top = 16.dp), horizontalArrangement = Arrangement.Center) {
        Text(tr("已有账户？", "Already have an account?"), style = FlinkType.Body, color = FlinkColors.Secondary)
        Text(tr("  立即登录", "  Sign in now"), color = FlinkColors.Brand, style = FlinkType.LinkStrong,
            modifier = Modifier.clickable { onNavigate(Screen.Login) })
    }
}

@Composable
private fun VerifyForm(
    draft: AuthDraft, onNavigate: (Screen) -> Unit,
    onOpenPortal: (PortalDestination) -> Unit,
) {
    Text(tr("验证邮箱", "Verify email"), style = FlinkType.AuthTitle)
    // Concept 03 steps; the 6-box code entry itself is NOT faked:
    // this client neither sends nor checks codes, verification
    // happens during user-center registration.
    AuthSteps(current = 1)
    Text(
        tr("邮箱验证在用户中心注册时完成，客户端不发送也不校验验证码。", "Email verification happens during user-center registration; this client neither sends nor checks codes."),
        color = FlinkColors.Secondary, style = FlinkType.Body, modifier = Modifier.padding(bottom = 22.dp),
    )
    PrimaryButton(tr("在用户中心注册  →", "Register in the user center  →")) {
        onOpenPortal(PortalDestination.REGISTER)
    }
    Row(Modifier.fillMaxWidth().padding(top = 16.dp), horizontalArrangement = Arrangement.Center) {
        Text(
            tr("← 返回修改邮箱", "← Back to edit email"),
            style = FlinkType.Link, color = FlinkColors.Brand,
            modifier = Modifier.clickable { onNavigate(Screen.Register) }
                .padding(vertical = 4.dp),
        )
    }
}

@Composable
private fun ResetForm(
    draft: AuthDraft, onNavigate: (Screen) -> Unit,
    onOpenPortal: (PortalDestination) -> Unit,
) {
    var hint by remember { mutableStateOf("") }
    Text(tr("重置密码", "Reset password"), style = FlinkType.AuthTitle)
    // Concept 05 fields (code + new password) are NOT faked: reset
    // really happens in the user center, so one honest primary
    // action takes the user there (previously two duplicate
    // buttons, the first of which only showed a hint).
    Text(
        tr("重置密码在用户中心完成，这里带你过去。", "Password reset happens in the user center; we will take you there."),
        style = FlinkType.Body, color = FlinkColors.Secondary,
        modifier = Modifier.padding(top = 8.dp, bottom = 24.dp),
    )
    FieldLabel(tr("电子邮箱", "Email"))
    FlinkTextField(draft.email, { draft.email = it }, tr("请输入注册邮箱", "Enter registered email"), FieldIcon.Mail)
    Spacer(Modifier.height(20.dp))
    PrimaryButton(tr("去用户中心重置密码  →", "Reset password in the user center  →")) {
        if (!emailLooksValid(draft.email)) {
            hint = tr("请先填写正确的邮箱地址。", "Enter a valid email address first.")
        } else {
            hint = ""
            onOpenPortal(PortalDestination.LOGIN_HELP)
        }
    }
    HintText(hint)
    Row(Modifier.fillMaxWidth().padding(top = 16.dp), horizontalArrangement = Arrangement.Center) {
        Text(
            tr("← 返回登录", "← Back to sign in"),
            style = FlinkType.Link, color = FlinkColors.Brand,
            modifier = Modifier.clickable { onNavigate(Screen.Login) }
                .padding(vertical = 4.dp),
        )
    }
}

// ---------- main shell ----------

@Composable
private fun SideNav(
    current: Screen, account: AccountUiState,
    onNavigate: (Screen) -> Unit, onOpenExternal: (String) -> Unit,
    railWidthDp: Float = 216f,
) {
    // 交互稿 rail (Yi 2026-12-22 evening): column
    // clamp(180,20%,216), padding 8/13/0, nav gap 9, rows
    // 47 high / radius 26 / left padding 19 / gap 12 / 14px,
    // bare Lucide 18px stroke 1.75. No nav container wrap: rows sit
    // directly on the sky; ONE liquid-glass capsule slides
    // between rows (~230ms spring easing, squeeze scale
    // .975/1.075 mid-slide, top highlight follows the mouse on
    // the selected row and recentres on leave). No shadow on
    // the capsule — a shadow flickered/stacked (Yi 2026-12-22).
    val a11y = LocalUiAccessibility.current
    val items = listOf(
        Triple(NavIcon.Home, tr("连接首页", "Home"), Screen.Home),
        Triple(NavIcon.Nodes, tr("节点选择", "Nodes"), Screen.Nodes),
        Triple(NavIcon.Account, tr("账户中心", "Account"), Screen.Account),
        Triple(NavIcon.Settings, tr("系统设置", "Settings"), Screen.Settings),
    )
    val selectedIndex = items.indexOfFirst { it.third == current }
    val step = 56f // 47 row + 9 gap
    val capsuleY = remember {
        Animatable((selectedIndex.coerceAtLeast(0) * step))
    }
    var slideFrom by remember { mutableStateOf(capsuleY.value) }
    LaunchedEffect(selectedIndex, a11y.reduceMotion) {
        if (selectedIndex >= 0) {
            slideFrom = capsuleY.value
            capsuleY.animateTo(
                selectedIndex * step,
                animationSpec = tween(
                    if (a11y.reduceMotion) 0 else 230,
                    easing = CubicBezierEasing(0.18f, 0.88f, 0.34f, 1.1f),
                ),
            )
        }
    }
    // Highlight spot (fraction of capsule width), 交互稿 --spot.
    var spot by remember { mutableStateOf(0.5f) }
    Column(
        Modifier.width(railWidthDp.dp).fillMaxHeight()
            .background(
                // Deepened light-blue rail over the sky, fading
                // toward the white panel so no hard seam shows.
                Brush.horizontalGradient(
                    listOf(FlinkColors.NavSkyDeep, FlinkColors.NavSkyDeepFade),
                ),
            )
            .padding(start = 9.dp, end = 9.dp, top = 2.dp),
    ) {
        Box(
            // Shadow room on every side: the selected capsule's
            // single soft shadow + rounded corners must never be
            // clipped by the rail container (Yi 2026-12-22).
            Modifier.fillMaxWidth()
                .padding(horizontal = 4.dp, vertical = 6.dp)
                .pointerInput(selectedIndex, a11y.reduceMotion) {
                    if (a11y.reduceMotion) return@pointerInput
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull()
                            if (event.type == PointerEventType.Exit ||
                                change == null || selectedIndex < 0
                            ) {
                                spot = 0.5f
                            } else {
                                val rowTop = selectedIndex * step * density
                                val rowBottom = rowTop + 47f * density
                                spot = if (change.position.y in rowTop..rowBottom) {
                                    (change.position.x / size.width)
                                        .coerceIn(0.05f, 0.95f)
                                } else {
                                    0.5f
                                }
                            }
                        }
                    }
                },
        ) {
            if (selectedIndex >= 0) {
                // Squeeze peaks mid-slide (交互稿 skin keyframes).
                val target = selectedIndex * step
                val span = kotlin.math.abs(target - slideFrom)
                val progress = if (span < 0.5f) 1f else {
                    ((capsuleY.value - slideFrom) / (target - slideFrom))
                        .coerceIn(0f, 1f)
                }
                val squeeze = if (a11y.reduceMotion) 0f else {
                    1f - kotlin.math.abs(2f * progress - 1f)
                }
                Box(
                    Modifier.fillMaxWidth().height(47.dp)
                        .offset(y = capsuleY.value.dp)
                        .graphicsLayer {
                            scaleX = 1f - 0.025f * squeeze
                            scaleY = 1f + 0.075f * squeeze
                        }
                        .softShadow(FlinkNavCapsuleShape)
                        .clip(FlinkNavCapsuleShape)
                        .background(
                            if (a11y.solidSurfaces) {
                                Brush.horizontalGradient(
                                    listOf(FlinkColors.SelectedBg, FlinkColors.SelectedBg),
                                )
                            } else {
                                Brush.linearGradient(
                                    listOf(
                                        Color(0xFFB9D9FF).copy(alpha = 0.42f),
                                        Color(0xFFFFFFFF).copy(alpha = 0.34f),
                                        Color(0xFFCFE6FF).copy(alpha = 0.48f),
                                    ),
                                )
                            },
                        )
                        .border(
                            1.dp,
                            if (a11y.highContrast) {
                                Brush.linearGradient(
                                    listOf(FlinkColors.Brand, FlinkColors.Brand),
                                )
                            } else {
                                // Rim/specular: bright top-left,
                                // fading to faint blue bottom-right.
                                Brush.linearGradient(
                                    listOf(
                                        Color.White.copy(alpha = 0.95f),
                                        Color(0xFFA3C6F6).copy(alpha = 0.55f),
                                        Color(0xFF7FB2FF).copy(alpha = 0.28f),
                                    ),
                                )
                            },
                            FlinkNavCapsuleShape,
                        ),
                ) {
                    // Mouse-following top highlight over the single
                    // soft shadow (shadow room padded above).
                    Canvas(Modifier.fillMaxSize()) {
                        drawRect(
                            brush = Brush.radialGradient(
                                colors = listOf(
                                    Color.White.copy(alpha = 0.84f),
                                    Color.White.copy(alpha = 0f),
                                ),
                                center = Offset(size.width * spot, size.height * 0.12f),
                                radius = size.width * 0.57f,
                            ),
                        )
                        drawLine(
                            Color.White.copy(alpha = 0.9f),
                            Offset(size.width * 0.08f, 0.5f),
                            Offset(size.width * 0.92f, 0.5f),
                            strokeWidth = 1f,
                        )
                        // Bottom refraction edge: faint blue
                        // return light, no shadow band.
                        drawLine(
                            Color(0xFF7FB2FF).copy(alpha = 0.35f),
                            Offset(size.width * 0.12f, size.height - 0.5f),
                            Offset(size.width * 0.88f, size.height - 0.5f),
                            strokeWidth = 1f,
                        )
                    }
                }
            }
            Column(verticalArrangement = LayoutArrangement.spacedBy(9.dp)) {
                items.forEach { (icon, label, screen) ->
                    NavItem(icon, label, current == screen) { onNavigate(screen) }
                }
            }
        }
        Spacer(Modifier.weight(1f))
        // Rail-bottom person card: COMPLETE rounded corners on
        // all four sides with the single soft shadow when
        // selected/hovered — the old top-square clip ate the
        // top corners and the shadow (Yi 2026-12-22). Shadow
        // room is padded around the card; one shape drives
        // shadow/clip/background/border.
        val personInteraction = remember { MutableInteractionSource() }
        val personHovered by personInteraction.collectIsHoveredAsState()
        val personSelected = current == Screen.Account
        Row(
            Modifier.fillMaxWidth()
                .padding(horizontal = 4.dp, vertical = 6.dp)
                .then(
                    if (personSelected || personHovered) {
                        Modifier.softShadow(FlinkPersonCardShape)
                    } else {
                        Modifier
                    },
                )
                .clip(FlinkPersonCardShape)
                .background(
                    when {
                        personSelected -> Brush.linearGradient(
                            listOf(
                                Color(0xFFB9D9FF).copy(alpha = 0.55f),
                                Color.White.copy(alpha = 0.45f),
                                Color(0xFFCFE6FF).copy(alpha = 0.60f),
                            ),
                        )
                        personHovered -> Brush.linearGradient(
                            listOf(
                                Color.White.copy(alpha = 0.68f),
                                Color.White.copy(alpha = 0.68f),
                            ),
                        )
                        else -> Brush.linearGradient(
                            listOf(Color.Transparent, Color.Transparent),
                        )
                    },
                )
                .border(
                    1.dp,
                    if (personSelected || personHovered) {
                        FlinkColors.CapsuleBorder
                    } else {
                        Color(0xFFD4DFEC).copy(alpha = 0.65f)
                    },
                    FlinkPersonCardShape,
                )
                .hoverable(personInteraction)
                .clickable(interactionSource = personInteraction, indication = null) {
                    onNavigate(if (account.signedIn) Screen.Account else Screen.Login)
                }
                .padding(start = 10.dp, end = 8.dp, top = 12.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier.size(34.dp).clip(CircleShape)
                    .background(Color.White)
                    .border(1.dp, Color(0xFFD4DFEC), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    when {
                        account.subLinkMode -> tr("订", "S")
                        account.signedIn ->
                            account.email?.firstOrNull()?.uppercase() ?: "F"
                        else -> "F"
                    },
                    color = Color(0xFF074AC1), style = FlinkType.NavAvatar,
                )
            }
            Spacer(Modifier.width(10.dp))
            Column {
                Text(
                    when {
                        account.subLinkMode -> tr("订阅链接", "Subscription link")
                        account.signedIn -> account.email ?: tr("已登录", "Signed in")
                        account.phase == AccountPhase.RESTORING -> tr("正在恢复登录…", "Restoring sign-in…")
                        else -> tr("未登录", "Not signed in")
                    },
                    style = FlinkType.PersonEmail,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Text(
                    when {
                        account.subLinkMode -> tr("订阅链接导入", "Imported subscription")
                        account.signedIn -> tr("个人账户", "Personal account")
                        else -> tr("点击登录 · 个人账户", "Sign in · Personal account")
                    },
                    color = FlinkColors.Ink, style = FlinkType.PersonSub,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.weight(1f))
            // Help ? at the account card's right edge (Yi
            // 2026-12-23 annotation), icon only.
            Box(
                Modifier.clip(RoundedCornerShape(10.dp))
                    .clickable { onOpenExternal(FlinkLinks.Help) }
                    .padding(6.dp),
            ) {
                FlinkIconGlyph(FlinkIcon.CircleHelp, 20, FlinkColors.Ink)
            }
        }
    }
}

/** Navigation icons: bare Lucide glyphs, 18px stroke 1.75
 * (交互稿); the glass capsule carries the surface, not a tile. */
private enum class NavIcon { Home, Nodes, Account, Settings }

@Composable
private fun NavIconGlyph(icon: NavIcon, color: Color, selected: Boolean) {
    FlinkIconGlyph(
        when (icon) {
            NavIcon.Home -> FlinkIcon.House
            NavIcon.Nodes -> FlinkIcon.Globe
            NavIcon.Account -> FlinkIcon.UserRound
            NavIcon.Settings -> FlinkIcon.Settings
        },
        sizeDp = 18, color = color, strokeWidth = 1.75f,
    )
}

@Composable
private fun NavItem(icon: NavIcon, label: String, selected: Boolean, onClick: () -> Unit) {
    // Transparent row over the single sliding capsule (SideNav).
    // Hover = faint white wash, press = light blue (交互稿);
    // geometry never shifts.
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val pressed by interaction.collectIsPressedAsState()
    // Alpha-only wash (Yi 2026-12-22 grey flash): animating
    // colour to Color.Transparent interpolates RGB toward
    // black, so the row flashed grey then white. Keep the
    // last wash hue and fade only its alpha — one surface,
    // exactly like the 交互稿 lens + hover wash.
    var washHue by remember { mutableStateOf(Color.White) }
    LaunchedEffect(pressed, hovered, selected) {
        when {
            pressed -> washHue = Color(0xFFA4D0FF)
            hovered && !selected -> washHue = Color.White
        }
    }
    val washAlpha by animateFloatAsState(
        targetValue = when {
            pressed -> 0.25f
            hovered && !selected -> 0.68f
            else -> 0f
        },
        animationSpec = tween(100),
        label = "navHover",
    )
    val wash = washHue.copy(alpha = washAlpha)
    Row(
        Modifier.fillMaxWidth().height(47.dp)
            .clip(FlinkNavCapsuleShape)
            .background(wash)
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null) { onClick() }
            .padding(start = 19.dp, end = 10.dp, top = 9.dp, bottom = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        NavIconGlyph(
            icon,
            if (selected) Color(0xFF074AC1) else FlinkColors.Ink,
            selected,
        )
        Spacer(Modifier.width(12.dp))
        Text(
            label,
            color = if (selected) Color(0xFF074AC1) else FlinkColors.Ink,
            style = if (selected) FlinkType.NavSelected else FlinkType.Nav,
        )
    }
}

@Composable
private fun RefreshIcon(color: Color, sizeDp: Int = 18) {
    FlinkIconGlyph(FlinkIcon.RefreshCw, sizeDp, color, strokeWidth = 2f)
}

@Composable
private fun HomeScreen(
    state: ConnectionState, note: String, buttonLabel: String,
    buttonEnabled: Boolean, onButtonClick: () -> Unit,
    account: AccountUiState,
    onSync: () -> Unit, onNavigate: (Screen) -> Unit,
    onOpenPortal: (PortalDestination) -> Unit,
    connectedSeconds: Long = 0L,
    connectedNodeId: String? = null,
    // False while hidden to the tray: Atlas renders one still
    // frame and its frame clock stops (v0.1.13 memory).
    animationsActive: Boolean = true,
) {
    var syncHint by remember { mutableStateOf("") }
    val selectedNode = account.nodes.firstOrNull {
        it.id == account.nodePrefs?.selectedNodeId
    }
    val connectedNode = account.nodes.firstOrNull { it.id == connectedNodeId }
    // Connected shows the node actually carrying the tunnel; a
    // later selection only takes over after a successful switch.
    val displayNode = if (state == ConnectionState.Connected) {
        connectedNode ?: selectedNode
    } else {
        selectedNode
    }
    // The engine/host note is only surfaced when it says something
    // specific (failure cause, desktop not yet enabled, config
    // error). Generic standing copy ("登录并选择节点后点连接" etc.)
    // is replaced by the one state-driven hint below (concept 01:
    // no permanent hint under the power button).
    val genericNotes = listOf(
        "登录并选择节点后点连接", "登录后可查看订阅", "订阅节点已同步",
        "当前未连接", "已断开。选择节点后可再次连接", "已连接。",
        "Sign in, pick a node", "Sign in to view",
        "Subscription nodes synced", "Not connected.",
        "Disconnected. Pick a node", "Connected.",
    )
    val specificNote = note.takeIf { n ->
        n.isNotBlank() && genericNotes.none { it in n }
    }
    val subscription = account.subscription
    val planBlock: String? = if (account.signedIn && !account.subLinkMode) {
        when (subscription?.state) {
            PlanState.NONE -> tr("暂无套餐", "No plan yet")
            PlanState.EXPIRED -> tr("套餐已到期", "Plan expired")
            PlanState.EXHAUSTED -> tr("流量已用完", "Data used up")
            PlanState.DISABLED -> tr("套餐已停用", "Plan disabled")
            PlanState.NOT_YET_ACTIVE -> tr("套餐尚未生效", "Plan not active yet")
            else -> null
        }
    } else {
        null
    }
    // One useful hint per real state (concept 01 state table).
    var hintActionLabel: String? = null
    var hintAction: (() -> Unit)? = null
    val hint: String = when (state) {
        ConnectionState.Connected ->
            tr("本次连接 ", "Connected for ") + formatElapsed(connectedSeconds)
        ConnectionState.Connecting -> tr("正在连接，请稍候", "Connecting, please wait")
        ConnectionState.Disconnecting ->
            tr("正在断开，恢复网络", "Disconnecting, restoring network")
        is ConnectionState.Failed ->
            specificNote ?: localizedFailureHint(state.reason)
        ConnectionState.Disconnected -> when {
            specificNote != null -> specificNote
            !account.signedIn -> {
                hintActionLabel = tr("去登录", "Sign in")
                hintAction = { onNavigate(Screen.Login) }
                tr("请先登录", "Please sign in first")
            }
            selectedNode == null -> {
                hintActionLabel = tr("选择节点", "Pick a node")
                hintAction = { onNavigate(Screen.Nodes) }
                tr("请选择节点", "Please pick a node")
            }
            planBlock != null -> {
                hintActionLabel = tr("查看套餐 ↗", "View plans ↗")
                hintAction = { onOpenPortal(PortalDestination.PURCHASE_OR_RENEW) }
                planBlock
            }
            account.signedIn && !account.subLinkMode && subscription == null ->
                tr("正在同步订阅信息…", "Syncing subscription…")
            else -> tr("点击电源按钮开始连接", "Tap the power button to connect")
        }
    }
    Box(Modifier.fillMaxSize()) {
        // Code-drawn animated background (dot map / orbits /
        // meteors / waves); the glass float lets it show through.
        HomeAtlasBackground(Modifier.fillMaxSize(), animate = animationsActive)
        Column(
            Modifier.fillMaxSize()
                .padding(start = 36.dp, end = 36.dp, top = 24.dp, bottom = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(tr("连接首页", "Home"), style = FlinkType.PageTitle)
                Spacer(Modifier.weight(1f))
                // Real sync when signed in; honest explanation otherwise.
                // Disabled while syncing, so repeat taps merge into the
                // one in-flight request; failure keeps last good data
                // and this entry stays tappable to retry.
                Row(
                    Modifier.clip(RoundedCornerShape(10.dp))
                        .clickable(enabled = !account.syncing) {
                            if (account.signedIn) {
                                syncHint = ""
                                onSync()
                            } else {
                                syncHint = tr(
                                    "请先登录或导入订阅链接，再同步节点。",
                                    "Sign in or import a subscription link first.",
                                )
                            }
                        }
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RefreshIcon(FlinkColors.Secondary)
                    Spacer(Modifier.width(7.dp))
                    Text(
                        if (account.syncing) tr("同步中…", "Syncing…")
                        else tr("同步订阅", "Sync subscription"),
                        style = FlinkType.Body, color = FlinkColors.Secondary,
                    )
                }
            }
            if (syncHint.isNotEmpty()) {
                Text(
                    syncHint, color = FlinkColors.Secondary, style = FlinkType.Small,
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                    textAlign = TextAlign.End,
                )
            }
            account.error?.let { ErrorBanner(it, Modifier.padding(top = 6.dp)) }
            account.notice?.let {
                Text(
                    it, color = FlinkColors.Secondary, style = FlinkType.Small,
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                )
            }
            Spacer(Modifier.height(18.dp))
            Text(state.localizedLabel(), style = FlinkType.StatusTitle, color = stateColor(state), maxLines = 1)
            Row(
                Modifier.padding(top = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    hint,
                    style = FlinkType.Body,
                    color = if (state is ConnectionState.Failed) {
                        FlinkColors.DangerText
                    } else {
                        FlinkColors.Secondary
                    },
                    textAlign = TextAlign.Center,
                    modifier = Modifier.widthIn(max = 560.dp),
                )
                if (hintActionLabel != null && hintAction != null) {
                    Spacer(Modifier.width(12.dp))
                    Text(
                        hintActionLabel!!,
                        style = FlinkType.LinkStrong, color = FlinkColors.Brand,
                        modifier = Modifier.clickable { hintAction!!() }
                            .padding(vertical = 4.dp),
                    )
                }
            }
            // Central power button: concept disc ~220dp with ~320dp
            // halo at 1536x1024, centred in the main panel. It
            // shrinks with the available height so status, button
            // and float never overlap at small windows / high DPI.
            BoxWithConstraints(
                Modifier.weight(1f).fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                val discDp = minOf(
                    220f, maxHeight.value * 0.60f, maxWidth.value * 0.42f,
                ).coerceAtLeast(118f)
                val halo = when (state) {
                    ConnectionState.Connected -> Color(0xFFC9F2E2)
                    else -> Color(0xFFDCEBFF)
                }
                // Liquid-glass rings: translucent white gradients with
                // highlight strokes; Atlas motion stays visible
                // through them around the solid power disc.
                Box(
                    Modifier.size((discDp * 1.45f).dp).clip(CircleShape)
                        .background(
                            Brush.verticalGradient(
                                listOf(Color.White.copy(alpha = 0.50f), halo.copy(alpha = 0.22f)),
                            ),
                        )
                        .border(1.dp, FlinkColors.GlassStroke, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        Modifier.size((discDp * 1.24f).dp).clip(CircleShape)
                            .background(
                                Brush.verticalGradient(
                                    listOf(Color.White.copy(alpha = 0.65f), halo.copy(alpha = 0.45f)),
                                ),
                            )
                            .border(1.dp, FlinkColors.GlassStroke, CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            Modifier.size((discDp * 1.07f).dp).clip(CircleShape)
                                .background(
                                    Brush.verticalGradient(
                                        listOf(Color.White.copy(alpha = 0.92f), Color.White.copy(alpha = 0.70f)),
                                    ),
                                )
                                .border(1.dp, FlinkColors.GlassStroke, CircleShape),
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(
                                Modifier.size(discDp.dp).clip(CircleShape)
                                    .background(
                                        Brush.verticalGradient(
                                            when (state) {
                                                ConnectionState.Connected -> listOf(
                                                    Color(0xFF38DEB9), Color(0xFF10B89C), Color(0xFF02A288),
                                                )
                                                ConnectionState.Connecting,
                                                ConnectionState.Disconnecting -> listOf(
                                                    Color(0xFFDBE9FB), Color(0xFFA1BFEA), Color(0xFF84A9DE),
                                                )
                                                else -> listOf(
                                                    Color(0xFF68BAFE), Color(0xFF1A6CFE), Color(0xFF1050EC),
                                                )
                                            },
                                        ),
                                    )
                                    .semantics { contentDescription = buttonLabel }
                                    .clickable(enabled = buttonEnabled) { onButtonClick() },
                                contentAlignment = Alignment.Center,
                            ) {
                                FlinkIconGlyph(FlinkIcon.Power, (discDp * 0.36f).toInt(), Color.White, strokeWidth = 2.6f)
                            }
                        }
                    }
                }
            }
            // Bottom single float (concept 01): node + plan share one
            // translucent light-blue surface, ~93% of the main panel,
            // radius 40, short divider only — no separate cards.
            HomeBottomFloat(
                state = state,
                account = account,
                displayNodeName = displayNode?.name,
                displayNodeProtocol = displayNode?.protocol,
                connectedNodeId = connectedNodeId,
                selectedNodeId = selectedNode?.id,
                onNavigate = onNavigate,
                onOpenPortal = onOpenPortal,
            )
        }
    }
}

@Composable
private fun HomeBottomFloat(
    state: ConnectionState,
    account: AccountUiState,
    displayNodeName: String?,
    displayNodeProtocol: String?,
    connectedNodeId: String?,
    selectedNodeId: String?,
    onNavigate: (Screen) -> Unit,
    onOpenPortal: (PortalDestination) -> Unit,
) {
    val shape = RoundedCornerShape(32.dp)
    BoxWithConstraints(
        Modifier.fillMaxWidth()
            .softShadow(shape)
            .clip(shape)
            .background(
                Brush.verticalGradient(
                    listOf(
                        Color(0xFFDCEBFF).copy(alpha = 0.62f),
                        Color(0xFFC4DCFF).copy(alpha = 0.48f),
                    ),
                ),
            )
            .border(1.dp, FlinkColors.GlassStroke, shape)
            .padding(horizontal = 24.dp, vertical = 12.dp),
    ) {
        val nodeSide: @Composable () -> Unit = {
            Row(
                Modifier.clip(RoundedCornerShape(20.dp))
                    .clickable { onNavigate(Screen.Nodes) }
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                NodeFlagChip(displayNodeName, large = true)
                Spacer(Modifier.width(16.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        displayNodeName?.let { nodeLabel(it) }
                            ?: tr("选择节点", "Pick a node"),
                        style = FlinkType.Section, maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        when {
                            displayNodeName != null &&
                                state == ConnectionState.Connected ->
                                (displayNodeProtocol ?: "") +
                                    tr(" · 已连接", " · Connected") +
                                    if (selectedNodeId != null &&
                                        selectedNodeId != connectedNodeId
                                    ) {
                                        tr(" · 切换后生效", " · switch applies on reconnect")
                                    } else {
                                        ""
                                    }
                            displayNodeName != null ->
                                (displayNodeProtocol ?: "") +
                                    tr(" · 已选择", " · Selected")
                            account.signedIn ->
                                tr("在节点页选择节点", "Pick a node on the Nodes page")
                            else -> tr(
                                "登录或导入订阅链接后选择节点",
                                "Sign in or import a link to pick a node",
                            )
                        },
                        color = FlinkColors.Secondary, style = FlinkType.Small,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
                Spacer(Modifier.width(10.dp))
                Text(
                    tr("切换节点  ›", "Switch node  ›"),
                    style = FlinkType.Link, color = FlinkColors.Brand,
                    maxLines = 1,
                )
            }
        }
        val planSide: @Composable () -> Unit = {
            HomeFloatPlan(account, onNavigate, onOpenPortal)
        }
        if (maxWidth >= 660.dp) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(51f)) { nodeSide() }
                Spacer(Modifier.width(24.dp))
                Box(
                    Modifier.width(1.dp).height(64.dp)
                        .background(FlinkColors.Brand.copy(alpha = 0.18f)),
                )
                Spacer(Modifier.width(24.dp))
                Box(Modifier.weight(49f)) { planSide() }
            }
        } else {
            // Narrow window: same single float, stacked rows with a
            // hairline — never split back into two white cards.
            Column {
                nodeSide()
                Spacer(Modifier.height(14.dp))
                Box(
                    Modifier.fillMaxWidth().height(1.dp)
                        .background(FlinkColors.Brand.copy(alpha = 0.18f)),
                )
                Spacer(Modifier.height(14.dp))
                planSide()
            }
        }
    }
}

@Composable
private fun HomeFloatPlan(
    account: AccountUiState,
    onNavigate: (Screen) -> Unit,
    onOpenPortal: (PortalDestination) -> Unit,
) {
    val subscription = account.subscription
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            when {
                account.subLinkMode -> {
                    Text(
                        tr("订阅链接", "Subscription link"),
                        style = FlinkType.CardTitle,
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        tr("共 ", "") + account.nodes.size +
                            tr(" 个节点", " nodes"),
                        style = FlinkType.Body, color = FlinkColors.Secondary,
                    )
                }
                account.signedIn && subscription != null &&
                    subscription.state != PlanState.NONE &&
                    subscription.state != PlanState.UNKNOWN -> {
                    if (subscription.unlimited) {
                        Text(
                            tr("剩余 ", "Remaining "),
                            style = FlinkType.Body,
                        )
                        Text(
                            tr("不限量", "Unlimited"),
                            style = FlinkType.PlanName, color = FlinkColors.Brand,
                        )
                    } else {
                        Text(tr("剩余 ", "Remaining "), style = FlinkType.Body)
                        Text(
                            formatBytes(subscription.remainingBytes),
                            style = FlinkType.PlanName, color = FlinkColors.Brand,
                        )
                        if (subscription.totalBytes != null) {
                            Text(
                                " / " + formatBytes(subscription.totalBytes),
                                style = FlinkType.Body,
                                color = FlinkColors.Secondary,
                            )
                        }
                    }
                }
                else -> Text(
                    when {
                        !account.signedIn -> tr("套餐", "Plan")
                        subscription == null -> tr("正在同步…", "Syncing…")
                        subscription.state == PlanState.NONE ->
                            tr("暂无套餐", "No plan yet")
                        else -> tr("套餐状态未知", "Plan status unknown")
                    },
                    style = FlinkType.CardTitle,
                )
            }
            Spacer(Modifier.weight(1f))
            Text(
                when {
                    account.subLinkMode -> tr("更换链接  ›", "Replace link  ›")
                    else -> tr("管理套餐  ↗", "Manage plan  ↗")
                },
                style = FlinkType.Link, color = FlinkColors.Brand, maxLines = 1,
                modifier = Modifier.clip(RoundedCornerShape(8.dp))
                    .clickable {
                        when {
                            account.subLinkMode -> onNavigate(Screen.Login)
                            account.signedIn ->
                                onOpenPortal(PortalDestination.MANAGE_PLAN)
                            else -> onNavigate(Screen.Login)
                        }
                    }
                    .padding(horizontal = 4.dp, vertical = 6.dp),
            )
        }
        val fraction = if (account.signedIn && !account.subLinkMode &&
            subscription != null
        ) {
            remainingFraction(
                subscription.remainingBytes,
                subscription.totalBytes,
                subscription.unlimited,
            )
        } else {
            null
        }
        if (fraction != null) {
            Spacer(Modifier.height(8.dp))
            RemainingBar(fraction, heightDp = 8)
        }
        Text(
            when {
                account.subLinkMode ->
                    (account.lastSyncLabel?.let {
                        tr("上次同步 ", "Synced ") + it + " · "
                    } ?: "") + tr(
                        "链接仅保存在本机，流量以服务商订阅为准",
                        "Link stays on this device; data follows your provider",
                    )
                !account.signedIn ->
                    tr("登录后显示剩余流量与到期日期", "Sign in to see remaining data and expiry")
                subscription == null ->
                    tr("正在同步订阅信息…", "Syncing subscription…")
                subscription.state == PlanState.NONE ->
                    tr("在网页版用户中心开通后同步", "Get a plan in the web user center, then sync")
                subscription.state == PlanState.UNKNOWN ->
                    tr("请稍后同步确认，确认前请勿重复购买", "Sync later to confirm; do not buy again yet")
                else -> listOfNotNull(
                    subscription.planLabel ?: tr("订阅套餐", "Subscription plan"),
                    subscription.validUntilEpochMs?.let {
                        formatDateUtc(it) + tr(" 到期", " expiry")
                    },
                    if (subscription.unlimited) {
                        tr("已用 ", "Used ") + formatBytes(subscription.usedBytes)
                    } else {
                        null
                    },
                ).joinToString(" · ")
            },
            color = FlinkColors.Secondary, style = FlinkType.Small,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 6.dp),
        )
    }
}

private fun stateColor(state: ConnectionState): Color = when (state) {
    ConnectionState.Connected -> FlinkColors.ConnectedText
    is ConnectionState.Failed -> FlinkColors.DangerText
    ConnectionState.Connecting, ConnectionState.Disconnecting -> FlinkColors.Brand
    else -> FlinkColors.Ink
}

/** HH:MM:SS for the home session timer. */
private fun formatElapsed(totalSeconds: Long): String {
    val s = totalSeconds.coerceAtLeast(0)
    fun pad(v: Long) = v.toString().padStart(2, '0')
    return pad(s / 3600) + ":" + pad((s % 3600) / 60) + ":" + pad(s % 60)
}

/**
 * Flag chip (concept: rounded flag left of the node name). The flag
 * derives from explicit region metadata in the real node name — flag
 * emoji, code token, or region word (see nodeRegion). A region with
 * no drawn flag shows its code letters; no region shows a neutral
 * dash, never a guessed flag or a globe.
 */
@Composable
private fun NodeFlagChip(nodeName: String?, compact: Boolean = false, large: Boolean = false) {
    // Flags are code-drawn vectors (zero bitmap, zero cache to
    // cap); remember the region parse so list recompositions do
    // not re-scan the node name for every chip (v0.1.13).
    val code = remember(nodeName) { nodeName?.let { nodeRegion(it)?.code } }
    Box(
        Modifier.size(width = if (compact) 34.dp else if (large) 58.dp else 44.dp, height = if (compact) 24.dp else if (large) 42.dp else 32.dp)
            .clip(RoundedCornerShape(8.dp)).background(Color.White)
            .border(1.dp, FlinkColors.ControlBorder, RoundedCornerShape(8.dp)),
        contentAlignment = Alignment.Center,
    ) {
        if (code == null) {
            // No region metadata in the real name: neutral globe,
            // never a guessed flag.
            FlinkIconGlyph(FlinkIcon.Globe, if (compact) 17 else 20, FlinkColors.Muted)
            return@Box
        }
        if (code !in DRAWN_FLAG_CODES) {
            Text(
                code,
                style = if (compact) FlinkType.CountryCodeCompact else FlinkType.CountryCode,
                color = FlinkColors.Brand,
            )
            return@Box
        }
        Canvas(Modifier.size(width = if (compact) 32.dp else if (large) 52.dp else 34.dp, height = if (compact) 22.dp else if (large) 36.dp else 24.dp).clip(RoundedCornerShape(4.dp))) {
            val w = size.width; val h = size.height
            fun stripes(colors: List<Color>) {
                colors.forEachIndexed { i, c ->
                    drawRect(c, topLeft = Offset(0f, h * i / colors.size),
                        size = Size(w, h / colors.size + 1f))
                }
            }
            fun vstrips(colors: List<Color>) {
                colors.forEachIndexed { i, c ->
                    drawRect(c, topLeft = Offset(w * i / colors.size, 0f),
                        size = Size(w / colors.size + 1f, h))
                }
            }
            // Five-point star centred at (cx, cy) with outer radius r.
            fun star(cx: Float, cy: Float, r: Float, color: Color) {
                val p = Path()
                for (i in 0 until 10) {
                    val rad = if (i % 2 == 0) r else r * 0.45f
                    val a = -Math.PI / 2 + i * Math.PI / 5
                    val x = cx + (rad * kotlin.math.cos(a)).toFloat()
                    val y = cy + (rad * kotlin.math.sin(a)).toFloat()
                    if (i == 0) p.moveTo(x, y) else p.lineTo(x, y)
                }
                p.close(); drawPath(p, color)
            }
            // Teardrop petal from (cx, cy) pointing along angle (radians).
            fun petal(cx: Float, cy: Float, len: Float, wid: Float, angle: Double, color: Color) {
                val dx = kotlin.math.cos(angle).toFloat(); val dy = kotlin.math.sin(angle).toFloat()
                val px = -dy; val py = dx
                val tipX = cx + dx * len; val tipY = cy + dy * len
                val p = Path().apply {
                    moveTo(cx, cy)
                    quadraticTo(
                        cx + dx * len * 0.45f + px * wid, cy + dy * len * 0.45f + py * wid,
                        tipX, tipY,
                    )
                    quadraticTo(
                        cx + dx * len * 0.45f - px * wid, cy + dy * len * 0.45f - py * wid,
                        cx, cy,
                    )
                    close()
                }
                drawPath(p, color)
            }
            fun cross(bg: Color, fg: Color, accent: Color? = null) {
                drawRect(bg)
                drawRect(fg, topLeft = Offset(0f, h * 0.38f), size = Size(w, h * 0.24f))
                drawRect(fg, topLeft = Offset(w * 0.38f, 0f), size = Size(w * 0.24f, h))
                if (accent != null) {
                    drawRect(accent, topLeft = Offset(0f, h * 0.44f), size = Size(w, h * 0.12f))
                    drawRect(accent, topLeft = Offset(w * 0.44f, 0f), size = Size(w * 0.12f, h))
                }
            }
            when (code) {
                "JP" -> { drawRect(Color.White); drawCircle(Color(0xFFBC002D), h * 0.30f, center) }
                "SG" -> { stripes(listOf(Color(0xFFEF3340), Color.White))
                    // White crescent (cut by the red field) + five stars.
                    drawCircle(Color.White, h * 0.17f, Offset(w * 0.17f, h * 0.25f))
                    drawCircle(Color(0xFFEF3340), h * 0.145f, Offset(w * 0.17f + h * 0.09f, h * 0.25f))
                    for (i in 0 until 5) {
                        val a = -Math.PI / 2 + i * 2 * Math.PI / 5
                        star(
                            w * 0.37f + (h * 0.115f * kotlin.math.cos(a)).toFloat(),
                            h * 0.25f + (h * 0.115f * kotlin.math.sin(a)).toFloat(),
                            h * 0.062f, Color.White,
                        )
                    } }
                "HK" -> { drawRect(Color(0xFFDE2910))
                    // White five-petal bauhinia, one petal pointing up.
                    for (i in 0 until 5) {
                        val a = -Math.PI / 2 + i * 2 * Math.PI / 5
                        petal(center.x, center.y, h * 0.42f, h * 0.21f, a, Color.White)
                        drawCircle(
                            Color(0xFFDE2910), h * 0.035f,
                            Offset(
                                center.x + (h * 0.30f * kotlin.math.cos(a)).toFloat(),
                                center.y + (h * 0.30f * kotlin.math.sin(a)).toFloat(),
                            ),
                        )
                    } }
                "TW" -> { drawRect(Color(0xFFFE0000))
                    drawRect(Color(0xFF000095), size = Size(w * 0.5f, h * 0.5f))
                    // White sun: twelve triangular rays around the disc.
                    val sx = w * 0.25f; val sy = h * 0.25f
                    for (i in 0 until 12) {
                        val a = i * Math.PI / 6
                        val dx = kotlin.math.cos(a).toFloat(); val dy = kotlin.math.sin(a).toFloat()
                        val ray = Path().apply {
                            moveTo(sx + dx * h * 0.215f, sy + dy * h * 0.215f)
                            lineTo(sx + dx * h * 0.10f - dy * h * 0.045f, sy + dy * h * 0.10f + dx * h * 0.045f)
                            lineTo(sx + dx * h * 0.10f + dy * h * 0.045f, sy + dy * h * 0.10f - dx * h * 0.045f)
                            close()
                        }
                        drawPath(ray, Color.White)
                    }
                    drawCircle(Color(0xFF000095), h * 0.115f, Offset(sx, sy))
                    drawCircle(Color.White, h * 0.095f, Offset(sx, sy)) }
                "US" -> { // Thirteen stripes, blue canton with star dots.
                    for (i in 0 until 13) {
                        drawRect(
                            if (i % 2 == 0) Color(0xFFB22234) else Color.White,
                            topLeft = Offset(0f, h * i / 13f),
                            size = Size(w, h / 13f + 1f),
                        )
                    }
                    drawRect(Color(0xFF3C3B6E), size = Size(w * 0.42f, h * 7f / 13f))
                    for (row in 0 until 5) {
                        val cols = if (row % 2 == 0) 6 else 5
                        for (col in 0 until cols) {
                            val fx = if (cols == 6) (col + 0.5f) / 6f else (col + 1f) / 6f
                            drawCircle(
                                Color.White, h * 0.030f,
                                Offset(w * 0.42f * fx, h * 7f / 13f * (row + 0.5f) / 5f),
                            )
                        }
                    } }
                "KR" -> { drawRect(Color.White)
                    // Taegeuk: red over blue with the S-curve bulges.
                    val tr = h * 0.27f
                    drawCircle(Color(0xFFCD2E3A), tr, center)
                    drawArc(
                        Color(0xFF0047A0), 0f, 180f, true,
                        topLeft = Offset(center.x - tr, center.y - tr),
                        size = Size(tr * 2, tr * 2),
                    )
                    drawCircle(Color(0xFF0047A0), tr / 2, Offset(center.x - tr / 2, center.y))
                    drawCircle(Color(0xFFCD2E3A), tr / 2, Offset(center.x + tr / 2, center.y))
                    // Four trigrams: TL all solid, TR broken-solid-broken,
                    // BL solid-broken-solid, BR all broken.
                    fun trigram(cx: Float, top: Float, broken: List<Boolean>) {
                        broken.forEachIndexed { i, isBroken ->
                            val y = top + i * h * 0.085f
                            if (isBroken) {
                                drawRect(Color.Black, Offset(cx - w * 0.085f, y), Size(w * 0.07f, h * 0.045f))
                                drawRect(Color.Black, Offset(cx + w * 0.015f, y), Size(w * 0.07f, h * 0.045f))
                            } else {
                                drawRect(Color.Black, Offset(cx - w * 0.085f, y), Size(w * 0.17f, h * 0.045f))
                            }
                        }
                    }
                    trigram(w * 0.15f, h * 0.10f, listOf(false, false, false))
                    trigram(w * 0.85f, h * 0.10f, listOf(true, false, true))
                    trigram(w * 0.15f, h * 0.68f, listOf(false, true, false))
                    trigram(w * 0.85f, h * 0.68f, listOf(true, true, true)) }
                "GB" -> cross(Color(0xFF012169), Color.White, Color(0xFFC8102E))
                "DE" -> stripes(listOf(Color.Black, Color(0xFFDD0000), Color(0xFFFFCC00)))
                "FR" -> vstrips(listOf(Color(0xFF0055A4), Color.White, Color(0xFFEF4135)))
                "NL" -> stripes(listOf(Color(0xFFAE1C28), Color.White, Color(0xFF21468B)))
                "CA" -> { drawRect(Color.White)
                    drawRect(Color(0xFFFF0000), size = Size(w * 0.25f, h))
                    drawRect(Color(0xFFFF0000), topLeft = Offset(w * 0.75f, 0f), size = Size(w * 0.25f, h))
                    drawCircle(Color(0xFFFF0000), h * 0.18f, center) }
                "AU", "NZ" -> { drawRect(Color(0xFF00247D))
                    drawCircle(Color.White, h * 0.14f, Offset(w * 0.30f, h * 0.70f))
                    drawCircle(Color.White, h * 0.10f, Offset(w * 0.72f, h * 0.35f)) }
                "CN" -> { drawRect(Color(0xFFDE2910))
                    drawCircle(Color(0xFFFFDE00), h * 0.16f, Offset(w * 0.26f, h * 0.30f)) }
                "IN" -> { stripes(listOf(Color(0xFFFF9933), Color.White, Color(0xFF138808)))
                    drawCircle(Color(0xFF000080), h * 0.11f, center) }
                "TH" -> stripes(listOf(Color(0xFFA51931), Color.White, Color(0xFF2D2A4A),
                    Color.White, Color(0xFFA51931)))
                "VN" -> { drawRect(Color(0xFFDA251D)); drawCircle(Color(0xFFFFFF00), h * 0.18f, center) }
                "MY" -> { stripes(listOf(Color(0xFFCC0001), Color.White, Color(0xFFCC0001),
                        Color.White, Color(0xFFCC0001)))
                    drawRect(Color(0xFF010066), size = Size(w * 0.5f, h * 0.55f)) }
                "PH" -> { stripes(listOf(Color(0xFF0038A8), Color(0xFFCE1126)))
                    drawCircle(Color.White, h * 0.16f, Offset(w * 0.22f, h * 0.5f)) }
                "ID" -> stripes(listOf(Color(0xFFFF0000), Color.White))
                "RU" -> stripes(listOf(Color.White, Color(0xFF0039A6), Color(0xFFD52B1E)))
                "TR" -> { drawRect(Color(0xFFE30A17)); drawCircle(Color.White, h * 0.24f, Offset(w * 0.42f, h * 0.5f))
                    drawCircle(Color(0xFFE30A17), h * 0.19f, Offset(w * 0.48f, h * 0.5f)) }
                "AE" -> { stripes(listOf(Color(0xFF00732F), Color.White, Color.Black))
                    drawRect(Color(0xFFFF0000), size = Size(w * 0.30f, h)) }
                "IT" -> vstrips(listOf(Color(0xFF009246), Color.White, Color(0xFFCE2B37)))
                "ES" -> stripes(listOf(Color(0xFFAA151B), Color(0xFFF1BF00), Color(0xFFF1BF00), Color(0xFFAA151B)))
                "CH" -> cross(Color(0xFFDA291C), Color.White)
                "SE" -> cross(Color(0xFF006AA7), Color(0xFFFECC00))
                "PL" -> stripes(listOf(Color.White, Color(0xFFDC143C)))
                "BR" -> { drawRect(Color(0xFF009C3B)); drawCircle(Color(0xFF002776), h * 0.22f, center) }
                "MX" -> vstrips(listOf(Color(0xFF006847), Color.White, Color(0xFFCE1126)))
                "IE" -> vstrips(listOf(Color(0xFF169B62), Color.White, Color(0xFFFF883E)))
                "FI" -> cross(Color.White, Color(0xFF002F6C))
                "NO" -> cross(Color(0xFFBA0C2F), Color.White, Color(0xFF00205B))
                "DK" -> cross(Color(0xFFC8102E), Color.White)
                "AT" -> stripes(listOf(Color(0xFFED2939), Color.White, Color(0xFFED2939)))
                "PT" -> { drawRect(Color(0xFFDA291C))
                    drawRect(Color(0xFF046A38), size = Size(w * 0.4f, h)) }
                "GR" -> { stripes(listOf(Color(0xFF0D5EAF), Color.White, Color(0xFF0D5EAF),
                        Color.White, Color(0xFF0D5EAF)))
                    drawRect(Color(0xFF0D5EAF), size = Size(w * 0.42f, h * 0.55f)) }
                "IL" -> { drawRect(Color.White)
                    drawRect(Color(0xFF0038B8), topLeft = Offset(0f, h * 0.14f), size = Size(w, h * 0.14f))
                    drawRect(Color(0xFF0038B8), topLeft = Offset(0f, h * 0.72f), size = Size(w, h * 0.14f)) }
                "AR" -> stripes(listOf(Color(0xFF74ACDF), Color.White, Color(0xFF74ACDF)))
                "ZA" -> { stripes(listOf(Color(0xFFE03C31), Color.White, Color(0xFF001489)))
                    drawRect(Color(0xFF007749), size = Size(w * 0.32f, h)) }
                "MO" -> { drawRect(Color(0xFF00785E))
                    // White lotus: three petals over a bridge arc, five
                    // small stars arcing above.
                    val bx = w * 0.5f; val by = h * 0.76f
                    petal(bx, by, h * 0.40f, h * 0.13f, -Math.PI / 2 - 1.0, Color.White)
                    petal(bx, by, h * 0.40f, h * 0.13f, -Math.PI / 2 + 1.0, Color.White)
                    petal(bx, by, h * 0.48f, h * 0.15f, -Math.PI / 2, Color.White)
                    drawArc(
                        Color.White, 15f, 150f, false,
                        topLeft = Offset(w * 0.30f, h * 0.52f),
                        size = Size(w * 0.40f, h * 0.44f),
                        style = Stroke(width = h * 0.05f),
                    )
                    for (i in 0 until 5) {
                        val a = Math.PI * (0.78 - i * 0.14)
                        star(
                            bx + (w * 0.30f * kotlin.math.cos(a)).toFloat(),
                            h * 0.34f - (h * 0.20f * kotlin.math.sin(a)).toFloat(),
                            if (i == 2) h * 0.060f else h * 0.045f, Color.White,
                        )
                    } }
                else -> drawRect(FlinkColors.AuxBg)
            }
        }
    }
}

private val DRAWN_FLAG_CODES = setOf(
    "JP", "SG", "HK", "TW", "US", "KR", "GB", "DE", "FR", "NL", "CA", "AU",
    "NZ", "CN", "IN", "TH", "VN", "MY", "PH", "ID", "RU", "TR", "AE", "IT",
    "ES", "CH", "SE", "PL", "BR", "MX", "IE", "FI", "NO", "DK", "AT", "PT",
    "GR", "IL", "AR", "ZA", "MO",
)

/** Node name as shown: flag letters stripped, region name prefixed. */
private fun nodeLabel(name: String): String =
    nodeDisplayName(name, chinese = LanguageState.current == UiLanguage.Zh)

@Composable
private fun PageTitle(title: String) {
    Text(title, style = FlinkType.PageTitle)
}

@Composable
private fun NodesScreen(
    note: String,
    split: SplitSettings,
    onSplitChange: (SplitSettings) -> Unit,
    ruleDrawerOpen: Boolean,
    onManageRules: () -> Unit,
    query: String, onQueryChange: (String) -> Unit,
    tab: Int, onTabChange: (Int) -> Unit,
    account: AccountUiState,
    connectionState: ConnectionState,
    connectedNodeId: String?,
    onNavigate: (Screen) -> Unit,
    onSync: () -> Unit,
    onSelectNode: (String) -> Unit,
    onTestLatency: () -> Unit,
    onUseNode: () -> Unit,
) {
    var syncHint by remember { mutableStateOf("") }
    // Pending (draft) selection: tapping a row only stages the node;
    // nothing is persisted and no connection starts until the footer
    // confirm. It re-syncs when the persisted selection changes
    // underneath (sync reconcile, account switch).
    var pendingId by remember { mutableStateOf(account.nodePrefs?.selectedNodeId) }
    LaunchedEffect(account.nodePrefs?.selectedNodeId) {
        pendingId = account.nodePrefs?.selectedNodeId
    }
    var sortMode by remember { mutableStateOf(0) }
    var sortOpen by remember { mutableStateOf(false) }
    var sortTriggerWidth by remember { mutableStateOf(152.dp) }
    val sortDensity = LocalDensity.current
    val manageFocus = remember { FocusRequester() }
    // Closing the rule drawer returns focus to 管理规则 and leaves
    // sort and scroll exactly as they were.
    var drawerWasOpen by remember { mutableStateOf(false) }
    LaunchedEffect(ruleDrawerOpen) {
        if (drawerWasOpen && !ruleDrawerOpen) {
            runCatching { manageFocus.requestFocus() }
        }
        drawerWasOpen = ruleDrawerOpen
    }
    // One list state for the page's lifetime: switching split mode
    // or opening the drawer never resets the scroll position.
    val listState = rememberLazyListState()
    Column(
        Modifier.fillMaxSize().padding(horizontal = 32.dp, vertical = 18.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                tr("节点选择", "Nodes"), style = FlinkType.PageTitle,
                color = FlinkColors.Ink,
            )
            if (account.signedIn) {
                Spacer(Modifier.width(12.dp))
                Text(
                    tr("共 ", "") + account.nodes.size + tr(" 个", " nodes"),
                    color = FlinkColors.Muted, style = FlinkType.Small,
                )
            }
            Spacer(Modifier.weight(1f))
            // Latency test (Yi 2026-12-22): real probe of every
            // selectable node; results fill the 延迟 column.
            IconActionButton(
                FlinkIcon.Gauge, account.latencyTesting,
                tr("延迟测试", "Test latency"),
            ) {
                if (account.signedIn && account.nodes.isNotEmpty()) {
                    syncHint = ""; onTestLatency()
                } else {
                    syncHint = tr(
                        "请先登录或导入订阅链接，再测延迟。",
                        "Sign in or import a subscription link first.",
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
            IconActionButton(
                FlinkIcon.RefreshCw, account.syncing,
                tr("同步节点", "Sync nodes"),
            ) {
                if (account.signedIn) {
                    syncHint = ""; onSync()
                } else {
                    syncHint = tr(
                        "请先登录或导入订阅链接，再同步节点。",
                        "Sign in or import a subscription link first.",
                    )
                }
            }
        }
        HintText(syncHint)
        account.error?.let { ErrorBanner(it, Modifier.padding(top = 8.dp)) }
        account.notice?.let {
            Text(it, color = FlinkColors.Muted, style = FlinkType.Small, modifier = Modifier.padding(top = 8.dp))
        }
        if (account.subLinkMode) {
            Spacer(Modifier.height(10.dp))
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                    .background(FlinkColors.SelectedBg)
                    .border(1.dp, FlinkColors.LineWrap, RoundedCornerShape(12.dp))
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    tr("订阅链接导入", "Imported from subscription link") +
                        (account.lastSyncLabel?.let {
                            tr(" · 上次同步 ", " · Last sync ") + it
                        } ?: "") +
                        tr(" · 共 ", " · ") + account.nodes.size +
                        tr(" 个节点", " nodes"),
                    style = FlinkType.SmallStrong, color = FlinkColors.BodyDark,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    if (account.syncing) tr("同步中…", "Syncing…")
                    else tr("同步", "Sync"),
                    style = FlinkType.LinkStrong, color = FlinkColors.Brand,
                    modifier = Modifier.clickable(enabled = !account.syncing) {
                        onSync()
                    }.padding(horizontal = 8.dp, vertical = 4.dp),
                )
                Text(
                    tr("更换链接", "Replace link"),
                    style = FlinkType.LinkStrong, color = FlinkColors.Brand,
                    modifier = Modifier.clickable { onNavigate(Screen.Login) }
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                )
            }
        }
        Spacer(Modifier.height(12.dp))
        // One compact row (Yi 2026-12-22): 全部节点 moved up,
        // segmented switch, sort moved up into the old description
        // spot, 管理规则. No 分流模式 label, no description, no
        // search, no favorites/recent tabs; the list shows all
        // nodes. The last column is measured 延迟 (Yi 2026-12-22,
        // replacing 收藏 stars); 延迟优先 sorts by it.
        SplitModeBar(
            settings = split,
            manageFocus = manageFocus,
            onManageRules = onManageRules,
            onChange = onSplitChange,
            leading = {
                Column(Modifier.width(IntrinsicSize.Max)) {
                    Text(
                        tr("全部节点", "All nodes"), maxLines = 1,
                        softWrap = false, color = FlinkColors.Brand,
                        style = FlinkType.TabSelected,
                        modifier = Modifier.padding(bottom = 7.dp),
                    )
                    Box(
                        Modifier.fillMaxWidth().height(3.dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(FlinkColors.Brand),
                    )
                }
            },
            trailing = {
            Box {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.clip(RoundedCornerShape(8.dp))
                        .onSizeChanged {
                            sortTriggerWidth = with(sortDensity) {
                                it.width.toDp()
                            }.coerceAtLeast(152.dp)
                        }
                        .clickable { sortOpen = true }
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                ) {
                    FlinkIconGlyph(FlinkIcon.ArrowUpDown, 15, FlinkColors.Muted)
                    Spacer(Modifier.width(6.dp))
                    Text(
                        listOf(
                            tr("默认排序", "Default order"),
                            tr("名称排序", "By name"),
                            tr("协议排序", "By protocol"),
                            tr("延迟优先", "Lowest latency"),
                        )[sortMode],
                        color = FlinkColors.Muted, style = FlinkType.Body,
                        maxLines = 1,
                    )
                    Spacer(Modifier.width(4.dp))
                    FlinkIconGlyph(FlinkIcon.ChevronDown, 12, FlinkColors.Muted, strokeWidth = 2.4f)
                }
                DropdownMenu(
                    expanded = sortOpen, onDismissRequest = { sortOpen = false },
                    modifier = Modifier.width(sortTriggerWidth),
                    shape = FlinkMenuShape, containerColor = FlinkColors.Surface,
                    border = BorderStroke(1.dp, FlinkColors.LineWrap),
                    tonalElevation = 0.dp, shadowElevation = FlinkShadow.Elevation,
                ) {
                    listOf(
                        tr("默认排序", "Default order"),
                        tr("名称排序", "By name"),
                        tr("协议排序", "By protocol"),
                        tr("延迟优先", "Lowest latency"),
                    ).forEachIndexed { i, label ->
                        FlinkMenuItem(
                            label = label,
                            selected = i == sortMode,
                            onClick = { sortMode = i; sortOpen = false },
                        )
                    }
                }
            }
            },
        )
        Spacer(Modifier.height(10.dp))
        if (!account.signedIn) {
            Card(Modifier.fillMaxWidth(), radius = 20, contentPadding = PaddingValues(22.dp)) {
                Text(
                    if (account.phase == AccountPhase.RESTORING) {
                        tr("正在恢复登录状态…", "Restoring sign-in…")
                    } else tr("暂无节点", "No nodes"),
                    style = FlinkType.Section,
                )
                Text(
                    tr(
                        "登录并同步订阅，或导入订阅链接后，这里显示节点、协议与状态。",
                        "After signing in or importing a subscription link, nodes appear here.",
                    ),
                    color = FlinkColors.Muted, style = FlinkType.Small,
                    modifier = Modifier.padding(top = 6.dp, bottom = 14.dp),
                )
                OutlinedButton(onClick = { onNavigate(Screen.Login) }) {
                    Text(tr("去登录 / 导入链接", "Sign in / import link"), style = FlinkType.SmallButton)
                }
            }
            return@Column
        }
        if (account.nodes.isEmpty()) {
            Card(Modifier.fillMaxWidth(), radius = 20, contentPadding = PaddingValues(22.dp)) {
                Text(tr("暂无节点", "No nodes"), style = FlinkType.Section)
                Text(
                    when {
                        account.syncing -> tr("正在同步节点…", "Syncing nodes…")
                        account.subLinkMode -> tr(
                            "订阅里暂时没有节点，点「同步节点」重试，或更换订阅链接。",
                            "No nodes in this subscription yet. Sync again or replace the link.",
                        )
                        else -> tr(
                            "确认已有生效套餐后点「同步订阅」；仍为空请到用户中心查看订阅状态。",
                            "If you have an active plan, tap Sync subscription; if still empty, check your subscription in the user center.",
                        )
                    },
                    color = FlinkColors.Muted, style = FlinkType.Small,
                    modifier = Modifier.padding(top = 6.dp, bottom = 14.dp),
                )
                OutlinedButton(onClick = onSync, enabled = !account.syncing) {
                    Text(
                        if (account.syncing) tr("同步中…", "Syncing…")
                        else tr("同步节点", "Sync nodes"),
                        style = FlinkType.SmallButton,
                    )
                }
            }
            return@Column
        }
        val prefs = account.nodePrefs
        // Tabs/search removed (Yi 2026-12-22): always all nodes,
        // ignoring any stale tab/query state from before.
        val filtered = account.nodes
        val visible = when (sortMode) {
            1 -> filtered.sortedBy { it.name.lowercase() }
            2 -> filtered.sortedWith(compareBy({ it.protocol }, { it.name.lowercase() }))
            3 -> filtered.sortedWith(
                compareBy<NodeItem> {
                    (account.nodeLatency[it.id] as? NodeLatency.Ok)?.ms
                        ?: Long.MAX_VALUE
                }.thenBy { it.name.lowercase() },
            )
            else -> filtered
        }
        // A node without a grant-addressable id cannot be staged or
        // used. When none can (a subscription with nothing
        // connectable), the footer says so once; rows do not repeat
        // the same disabled note. Whether connection is open is the
        // server's call at grant time, never a client-side gate.
        val anyUsable = account.nodes.any { it.usable }
        val stagedNode = account.nodes.firstOrNull {
            it.id == pendingId && it.usable
        }
        val savedNode = account.nodes.firstOrNull { it.id == prefs?.selectedNodeId }
        val displayNode = stagedNode ?: savedNode
        // Integrated table (concept 2026-12-22): no outer card, a
        // fixed header strip and only the rows scroll, in whatever
        // height the mode row + toolbar + footer leave behind.
        Row(
            Modifier.fillMaxWidth().height(38.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(Color(0xFFEEF3FB))
                .padding(start = 18.dp, end = 18.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                tr("地区", "Region"), color = FlinkColors.Muted,
                style = FlinkType.Footer, modifier = Modifier.weight(1.15f),
            )
            Text(
                tr("节点名称", "Node"), color = FlinkColors.Muted,
                style = FlinkType.Footer, modifier = Modifier.weight(2.3f),
            )
            Text(
                tr("协议", "Protocol"), color = FlinkColors.Muted,
                style = FlinkType.Footer, modifier = Modifier.weight(0.95f),
            )
            Text(
                tr("延迟", "Latency"), color = FlinkColors.Muted,
                style = FlinkType.Footer, textAlign = TextAlign.Center,
                modifier = Modifier.width(96.dp),
            )
        }
        if (visible.isEmpty()) {
            Box(
                Modifier.fillMaxWidth().weight(1f).padding(27.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    tr("暂无节点。", "No nodes."),
                    color = FlinkColors.Muted, style = FlinkType.Footer,
                )
            }
        } else {
            LazyColumn(
                Modifier.weight(1f).fillMaxWidth(),
                state = listState,
            ) {
                items(visible, key = { it.id }) { node ->
                    val highlighted = displayNode?.id == node.id
                    val usable = node.usable
                    val region = nodeRegion(node.name)
                    val rowInteraction = remember { MutableInteractionSource() }
                    val rowHovered by rowInteraction.collectIsHoveredAsState()
                    Column {
                        Row(
                            Modifier.fillMaxWidth().height(52.dp)
                                .padding(horizontal = 4.dp, vertical = 2.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(
                                    when {
                                        highlighted -> FlinkColors.SelectedBg
                                        rowHovered && usable -> FlinkColors.RowHover
                                        else -> Color.Transparent
                                    },
                                )
                                .hoverable(rowInteraction, enabled = usable)
                                .clickable(
                                    interactionSource = rowInteraction,
                                    indication = null, enabled = usable,
                                ) {
                                    pendingId = node.id
                                },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            // Selected row: thin brand bar on the left.
                            Box(
                                Modifier.width(3.dp).fillMaxHeight()
                                    .background(
                                        if (highlighted) FlinkColors.Brand
                                        else Color.Transparent,
                                    ),
                            )
                            Row(
                                Modifier.weight(1.15f)
                                    .padding(start = 15.dp, end = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                NodeFlagChip(node.name, compact = true)
                                Spacer(Modifier.width(12.dp))
                                Text(
                                    when {
                                        region == null ->
                                            tr("未知地区", "Unknown")
                                        region.code == "HK" &&
                                            LanguageState.current == UiLanguage.Zh ->
                                            "中国香港"
                                        LanguageState.current == UiLanguage.Zh ->
                                            region.zhName
                                        else -> region.enName
                                    },
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    style = FlinkType.NodeName,
                                    color = if (node.selectable) {
                                        FlinkColors.Ink
                                    } else {
                                        FlinkColors.Secondary
                                    },
                                )
                            }
                            Row(
                                Modifier.weight(2.3f).padding(end = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    nodeNameColumn(node.name), maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    color = when {
                                        highlighted -> FlinkColors.Brand
                                        !node.selectable -> FlinkColors.Secondary
                                        else -> FlinkColors.Ink
                                    },
                                    style = if (highlighted) {
                                        FlinkType.NodeNameSelected
                                    } else {
                                        FlinkType.NodeName
                                    },
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                // One honest chip per row, by real state:
                                // connected / staged / saved, or the
                                // individual reason this node cannot
                                // connect. The global not-open state is
                                // stated once in the footer, not per row.
                                val chip: Triple<String, Color, Color>? = when {
                                    connectedNodeId == node.id &&
                                        connectionState ==
                                        ConnectionState.Connected -> Triple(
                                        tr("已连接", "Connected"),
                                        FlinkColors.ConnectedText,
                                        FlinkColors.ConnectedBadgeBg,
                                    )
                                    stagedNode?.id == node.id &&
                                        node.id != prefs?.selectedNodeId -> Triple(
                                        tr("已选择", "Selected"),
                                        FlinkColors.Brand,
                                        FlinkColors.SelectedBg,
                                    )
                                    node.id == prefs?.selectedNodeId -> Triple(
                                        tr("已保存", "Saved"),
                                        FlinkColors.Brand,
                                        Color.Transparent,
                                    )
                                    node.info -> Triple(
                                        tr("服务通知", "Notice"),
                                        FlinkColors.Secondary,
                                        Color(0xFFEEF3FB),
                                    )
                                    !node.supported -> Triple(
                                        tr("不支持的协议", "Unsupported protocol"),
                                        FlinkColors.Secondary,
                                        Color(0xFFEEF3FB),
                                    )
                                    !node.usable && anyUsable -> Triple(
                                        tr("暂不可连接", "Not yet connectable"),
                                        FlinkColors.Secondary,
                                        Color(0xFFEEF3FB),
                                    )
                                    else -> null
                                }
                                if (chip != null) {
                                    Spacer(Modifier.width(10.dp))
                                    NodeRowChip(chip.first, chip.second, chip.third)
                                }
                            }
                            Text(
                                node.protocol.uppercase(), style = FlinkType.Footer,
                                color = if (node.selectable) {
                                    FlinkColors.Muted
                                } else {
                                    FlinkColors.Secondary
                                },
                                maxLines = 1,
                                modifier = Modifier.weight(0.95f),
                            )
                            // Measured latency only: ms from a real
                            // probe, 测试中 while probing, 超时/失败
                            // as measured, — when never tested.
                            val latency = account.nodeLatency[node.id]
                            Text(
                                when (latency) {
                                    is NodeLatency.Ok -> "${latency.ms} ms"
                                    NodeLatency.Testing ->
                                        tr("测试中", "Testing")
                                    is NodeLatency.Timeout ->
                                        tr("超时", "Timeout") +
                                            latencyReasonSuffix(latency.reason)
                                    is NodeLatency.Failed ->
                                        tr("失败", "Failed") +
                                            latencyReasonSuffix(latency.reason)
                                    null -> "—"
                                },
                                style = FlinkType.Footer,
                                color = when (latency) {
                                    is NodeLatency.Ok -> when {
                                        latency.ms < 200 ->
                                            FlinkColors.ConnectedText
                                        latency.ms < 400 ->
                                            Color(0xFFB26A00)
                                        else -> FlinkColors.DangerText
                                    }
                                    is NodeLatency.Timeout,
                                    is NodeLatency.Failed ->
                                        FlinkColors.DangerText
                                    else -> FlinkColors.Muted
                                },
                                textAlign = TextAlign.Center,
                                maxLines = 1,
                                modifier = Modifier.width(96.dp)
                                    .semantics {
                                        contentDescription = tr(
                                            "延迟", "Latency",
                                        ) + " " + when (latency) {
                                            is NodeLatency.Ok ->
                                                "${latency.ms} ms"
                                            NodeLatency.Testing ->
                                                tr("测试中", "testing")
                                            is NodeLatency.Timeout ->
                                                tr("超时", "timeout") +
                                                    latencyReasonSuffix(latency.reason)
                                            is NodeLatency.Failed ->
                                                tr("失败", "failed") +
                                                    latencyReasonSuffix(latency.reason)
                                            null -> tr("未测", "not tested")
                                        }
                                    },
                            )
                            Spacer(Modifier.width(18.dp))
                        }
                        Box(
                            Modifier.fillMaxWidth()
                                .padding(start = 18.dp, end = 18.dp).height(1.dp)
                                .background(Color(0xFFE6EDF6)),
                        )
                    }
                }
            }
        }
        // Floating footer bar, same translucent light-blue surface
        // as the home connection card: saved/staged node on the
        // left, the real connection capability on the right.
        // Confirm persists the selection first (recent + memory),
        // then runs the existing connect/switch chain; row taps
        // alone do neither.
        Spacer(Modifier.height(12.dp))
        Row(
            Modifier.fillMaxWidth()
                .softShadow(RoundedCornerShape(16.dp))
                .clip(RoundedCornerShape(16.dp))
                .background(
                    Brush.horizontalGradient(
                        listOf(
                            Color(0xFFEAF2FF).copy(alpha = 0.88f),
                            Color(0xFFDCEBFF).copy(alpha = 0.72f),
                        ),
                    ),
                )
                .border(1.dp, FlinkColors.LineWrap, RoundedCornerShape(16.dp))
                .padding(horizontal = 20.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val pendingNode = stagedNode
            val busy = connectionState == ConnectionState.Connecting ||
                connectionState == ConnectionState.Disconnecting
            val alreadyUsing = connectionState == ConnectionState.Connected &&
                pendingNode != null && pendingNode.id == connectedNodeId
            NodeFlagChip(displayNode?.name)
            Spacer(Modifier.width(14.dp))
            Text(
                when {
                    alreadyUsing -> tr("当前使用中", "In use")
                    pendingNode != null &&
                        pendingNode.id != prefs?.selectedNodeId ->
                        tr("已选择", "Selected")
                    savedNode != null -> tr("已保存", "Saved")
                    else -> tr("已选择", "Selected")
                },
                color = FlinkColors.Muted, style = FlinkType.Body,
                maxLines = 1,
            )
            Spacer(Modifier.width(14.dp))
            Box(
                Modifier.width(1.dp).height(26.dp)
                    .background(FlinkColors.LineWrap),
            )
            Spacer(Modifier.width(14.dp))
            Text(
                displayNode?.let { nodeNameColumn(it.name) }
                    ?: tr("未选择节点", "No node selected"),
                style = FlinkType.SectionSmall,
                color = FlinkColors.Ink, maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(16.dp))
            if (!anyUsable) {
                // Nothing in the subscription can connect: say so
                // once here and hide the unusable connect button.
                FlinkIconGlyph(FlinkIcon.Info, 19, Color(0xFFE8930C), strokeWidth = 2.2f)
                Spacer(Modifier.width(8.dp))
                Text(
                    if (account.subLinkMode) {
                        tr(
                            "订阅节点暂时不能连接，可同步或更换链接",
                            "No node in this subscription can connect yet. Sync or replace the link.",
                        )
                    } else {
                        tr(
                            "当前订阅暂无可连接节点，可同步订阅后重试",
                            "No connectable node in this subscription. Sync and try again.",
                        )
                    },
                    style = FlinkType.Body, color = FlinkColors.BodyDark,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            } else {
                val canUse = pendingNode != null && pendingNode.usable &&
                    !busy && !alreadyUsing
                Button(
                    onClick = {
                        if (pendingNode != null) {
                            if (pendingNode.id != prefs?.selectedNodeId) {
                                onSelectNode(pendingNode.id)
                            }
                            onUseNode()
                        }
                    },
                    enabled = canUse,
                    modifier = Modifier.width(160.dp).height(44.dp),
                    shape = RoundedCornerShape(12.dp),
                    elevation = flatButtonElevation(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = FlinkColors.Brand,
                        disabledContainerColor = Color(0xFFC7D3E3),
                    ),
                ) {
                    Text(
                        when {
                            busy -> tr("处理中…", "Working…")
                            alreadyUsing -> tr("当前使用中", "In use")
                            connectionState == ConnectionState.Connected &&
                                pendingNode != null ->
                                tr("切换节点", "Switch node")
                            else -> tr("使用此节点", "Use this node")
                        },
                        style = FlinkType.Button,
                    )
                }
            }
        }
        if (connectionState is ConnectionState.Failed) {
            // Same specific failure note as Home (plain cause +
            // error code, e.g. CONFIG_PROJECTION_INVALID); only
            // blank / generic standing copy falls back to the hint.
            // Standing-copy markers exclude "当前未连接" /
            // "Not connected" — real failure notes contain those.
            val standingNotes = listOf(
                "登录并选择节点后点连接", "登录后可查看订阅", "订阅节点已同步",
                "已断开。选择节点后可再次连接", "已连接。",
                "Sign in, pick a node", "Sign in to view",
                "Subscription nodes synced", "Disconnected. Pick a node",
                "Connected.",
            )
            val failureNote = note.takeIf { n ->
                n.isNotBlank() && standingNotes.none { it in n }
            }
            ErrorBanner(
                failureNote ?: localizedFailureHint(connectionState.reason),
                Modifier.padding(top = 12.dp),
            )
        }
    }
}

/** Small state chip next to a node name （已保存 / 已连接 / reason). */
@Composable
private fun NodeRowChip(text: String, foreground: Color, background: Color) {
    Box(
        Modifier.clip(RoundedCornerShape(6.dp))
            .background(background)
            .border(1.dp, foreground.copy(alpha = 0.45f), RoundedCornerShape(6.dp))
            .padding(horizontal = 7.dp, vertical = 2.dp),
    ) {
        Text(
            text, style = FlinkType.CaptionStrong, color = foreground,
            maxLines = 1,
        )
    }
}

/**
 * Node name for the name column / footer: the original name with
 * flag emoji stripped and a leading region word dropped (the
 * region has its own column now), e.g. "[3P] HK 1 | Hong Kong 03"
 * stays whole, "日本 · 东京 01" becomes "东京 01".
 */
private fun nodeNameColumn(name: String): String {
    val stripped = StringBuilder()
    var i = 0
    while (i < name.length) {
        if (i + 1 < name.length && name[i] == '\uD83C' &&
            name[i + 1] in '\uDDE6'..'\uDDFF'
        ) {
            i += 2
        } else if (name[i] == '\uFE0F') {
            i++
        } else {
            stripped.append(name[i]); i++
        }
    }
    var cleaned = stripped.toString().trim().trim('-', '·', '|', ' ', '_')
    val region = nodeRegion(name)
    if (region != null) {
        for (word in listOf(region.zhName, region.enName)) {
            if (cleaned.startsWith(word, ignoreCase = true)) {
                val rest = cleaned.substring(word.length)
                    .trim('-', '·', '|', ' ', '_')
                if (rest.isNotEmpty()) cleaned = rest
                break
            }
        }
    }
    return cleaned.ifBlank { nodeLabel(name) }
}

/** Tappable settings/account row: title, plain subtitle, chevron. */
@Composable
private fun SettingActionRow(
    title: String,
    subtitle: String,
    onClick: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().clickable { onClick() }
            .padding(vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = FlinkType.RowTitleStrong)
            Text(
                subtitle,
                style = FlinkType.Small, color = FlinkColors.Secondary,
                modifier = Modifier.padding(top = 3.dp),
            )
        }
        FlinkIconGlyph(FlinkIcon.ChevronRight, 20, FlinkColors.Secondary)
    }
}

@Composable
private fun AccountScreen(
    account: AccountUiState,
    onNavigate: (Screen) -> Unit,
    onSync: () -> Unit,
    onLogout: () -> Unit,
    onOpenPortal: (PortalDestination) -> Unit,
    onReplaceSubLink: () -> Unit = { onNavigate(Screen.Login) },
    onUseAccountLogin: () -> Unit = { onNavigate(Screen.Login) },
) {
    // Concept 02: white integrated single page, no cards. The
    // white surface fills the main panel; identity, plan and web
    // services are separated by hairlines only.
    BoxWithConstraints(
        Modifier.fillMaxSize().clip(RoundedCornerShape(20.dp))
            .background(FlinkColors.Surface),
    ) {
        val twoColumns = maxWidth >= 720.dp
        Column(
            Modifier.fillMaxSize()
                .padding(horizontal = 44.dp, vertical = 32.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                PageTitle(tr("账户中心", "Account"))
                Spacer(Modifier.weight(1f))
                if (account.signedIn && !account.subLinkMode) {
                    Text(
                        tr("退出登录", "Sign out"), style = FlinkType.Body,
                        color = FlinkColors.Secondary,
                        modifier = Modifier.clickable { onLogout() }
                            .padding(vertical = 6.dp),
                    )
                }
            }
            account.error?.let { ErrorBanner(it, Modifier.padding(top = 10.dp)) }
            account.notice?.let {
                Text(
                    it, style = FlinkType.Small, color = FlinkColors.Secondary,
                    modifier = Modifier.padding(top = 10.dp),
                )
            }
            Spacer(Modifier.height(16.dp))
            if (account.subLinkMode) {
                var confirmingClear by remember { mutableStateOf(false) }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier.size(70.dp).clip(CircleShape)
                            .background(FlinkColors.SelectedBg),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            tr("订", "S"),
                            color = FlinkColors.Brand,
                            style = FlinkType.AvatarInitial,
                        )
                    }
                    Spacer(Modifier.width(24.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            tr("订阅链接", "Subscription link"),
                            style = FlinkType.AccountEmail,
                        )
                        Text(
                            tr("共 ", "") + account.nodes.size +
                                tr(" 个节点", " nodes") +
                                (account.lastSyncLabel?.let {
                                    tr(" · 上次同步 ", " · Last sync ") + it
                                } ?: "") +
                                tr(
                                    " · 链接仅保存在本机",
                                    " · Link stays on this device",
                                ),
                            style = FlinkType.Footer,
                            color = FlinkColors.Secondary,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                    OutlinedButton(
                        onClick = onSync, enabled = !account.syncing,
                        modifier = Modifier.height(44.dp),
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, FlinkColors.ControlBorder),
                        colors = ButtonDefaults.outlinedButtonColors(
                            containerColor = FlinkColors.Surface,
                            contentColor = FlinkColors.Brand,
                        ),
                    ) {
                        Text(
                            if (account.syncing) tr("同步中…", "Syncing…")
                            else tr("同步节点", "Sync nodes"),
                            style = FlinkType.SmallButton,
                            color = FlinkColors.Brand,
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    OutlinedButton(
                        onClick = onReplaceSubLink,
                        modifier = Modifier.height(44.dp),
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, FlinkColors.ControlBorder),
                        colors = ButtonDefaults.outlinedButtonColors(
                            containerColor = FlinkColors.Surface,
                            contentColor = FlinkColors.Brand,
                        ),
                    ) {
                        Text(
                            tr("更换链接", "Replace link"),
                            style = FlinkType.SmallButton,
                            color = FlinkColors.Brand,
                        )
                    }
                }
                Spacer(Modifier.height(26.dp))
                Box(Modifier.fillMaxWidth().height(1.dp).background(FlinkColors.ConceptDivider))
                SettingActionRow(
                    tr("使用账号登录", "Sign in with account"),
                    tr(
                        "改用账号查看套餐与节点；已保存的订阅链接不会删除。",
                        "Use an account instead; the saved link is kept.",
                    ),
                    onUseAccountLogin,
                )
                Box(Modifier.fillMaxWidth().height(1.dp).background(FlinkColors.ConceptDivider))
                SettingActionRow(
                    tr("清除订阅", "Remove subscription"),
                    tr(
                        "删除本机保存的订阅链接与节点记录，不影响账号登录。",
                        "Deletes the saved link and nodes on this device.",
                    ),
                ) { confirmingClear = true }
                Box(Modifier.fillMaxWidth().height(1.dp).background(FlinkColors.ConceptDivider))
                if (confirmingClear) {
                    Spacer(Modifier.height(20.dp))
                    Text(
                        tr("确定清除订阅？", "Remove this subscription?"),
                        style = FlinkType.Section,
                    )
                    Text(
                        tr(
                            "本机保存的订阅链接和节点记录会被删除，之后需要重新粘贴链接才能使用。",
                            "The saved link and node records on this device will be deleted.",
                        ),
                        style = FlinkType.Body,
                        color = FlinkColors.Secondary,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                    Spacer(Modifier.height(16.dp))
                    Row {
                        OutlinedButton(
                            onClick = { confirmingClear = false },
                            modifier = Modifier.height(44.dp),
                            shape = RoundedCornerShape(10.dp),
                            border = BorderStroke(1.dp, FlinkColors.ControlBorder),
                        ) {
                            Text(
                                tr("取消", "Cancel"),
                                style = FlinkType.SmallButton,
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Button(
                            onClick = {
                                confirmingClear = false
                                onLogout()
                            },
                            modifier = Modifier.height(44.dp),
                            shape = RoundedCornerShape(10.dp),
                            elevation = flatButtonElevation(),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = FlinkColors.Danger,
                                contentColor = Color.White,
                            ),
                        ) {
                            Text(
                                tr("确定清除", "Remove"),
                                style = FlinkType.SmallButton,
                                color = Color.White,
                            )
                        }
                    }
                }
            } else if (account.signedIn) {
                // Identity: light-blue avatar, masked email, personal
                // account + light sync. The solid blue web-center
                // button was removed (Yi 2026-12-22); the web
                // service entries below remain the portal path.
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier.size(70.dp).clip(CircleShape)
                            .background(FlinkColors.SelectedBg),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            account.email?.firstOrNull()?.uppercase() ?: "F",
                            color = FlinkColors.Brand,
                            style = FlinkType.AvatarInitial,
                        )
                    }
                    Spacer(Modifier.width(24.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            account.email?.let { maskEmail(it) }
                                ?: tr("已登录", "Signed in"),
                            style = FlinkType.AccountEmail,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                        Row(
                            Modifier.padding(top = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                tr("个人账户", "Personal account"),
                                style = FlinkType.Footer,
                                color = FlinkColors.Secondary,
                            )
                            Spacer(Modifier.width(18.dp))
                            Row(
                                Modifier.clip(RoundedCornerShape(8.dp))
                                    .clickable(enabled = !account.syncing) { onSync() }
                                    .padding(horizontal = 4.dp, vertical = 3.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RefreshIcon(FlinkColors.Secondary, sizeDp = 16)
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    if (account.syncing) tr("同步中…", "Syncing…")
                                    else tr("同步", "Sync"),
                                    style = FlinkType.Footer,
                                    color = FlinkColors.Secondary,
                                )
                            }
                            account.lastSyncEpochMs?.let {
                                Spacer(Modifier.width(14.dp))
                                Text(
                                    tr("上次同步 ", "Last sync ") + formatDateUtc(it),
                                    style = FlinkType.Caption,
                                    color = FlinkColors.Placeholder,
                                )
                            }
                        }
                    }
                }
                Spacer(Modifier.height(18.dp))
                Box(Modifier.fillMaxWidth().height(1.dp).background(FlinkColors.ConceptDivider))
                Spacer(Modifier.height(16.dp))
                PlanSummarySection(account.subscription)
                Spacer(Modifier.height(18.dp))
                Box(Modifier.fillMaxWidth().height(1.dp).background(FlinkColors.ConceptDivider))
                Spacer(Modifier.height(16.dp))
                WebServicesSection(twoColumns, onOpenPortal)
            } else {
                Text(
                    if (account.phase == AccountPhase.RESTORING) {
                        tr("正在恢复登录状态…", "Restoring sign-in…")
                    } else {
                        tr("未登录", "Not signed in")
                    },
                    style = FlinkType.Section,
                )
                Text(
                    tr(
                        "登录后显示账户信息、当前套餐、剩余流量与到期日期。套餐购买、Coins 充值、订单与账户安全在网页版用户中心完成。",
                        "Sign in to see account info, current plan, remaining data and expiry. Purchases, Coins top-up, orders and account security are in the web user center.",
                    ),
                    style = FlinkType.Small, color = FlinkColors.Secondary,
                    modifier = Modifier.padding(top = 6.dp, bottom = 14.dp),
                )
                Box(Modifier.width(260.dp)) {
                    PrimaryButton(tr("登录", "Sign in")) { onNavigate(Screen.Login) }
                }
                if (account.logoutCleanupPending) {
                    Spacer(Modifier.height(10.dp))
                    OutlinedButton(
                        onClick = onLogout,
                        modifier = Modifier.height(43.dp),
                        shape = RoundedCornerShape(8.dp),
                        border = BorderStroke(1.dp, FlinkColors.ControlBorder),
                    ) {
                        Text(
                            tr("重试退出（清除本机登录状态）", "Retry sign-out (clear local sign-in)"),
                            style = FlinkType.SmallButton,
                        )
                    }
                }
            }
        }
    }
}

/**
 * "下载更新 vX.Y.Z" capsule (Yi 2026-12-23): same hairline
 * capsule as the login 通过 FlinkVPN 登录 button — 999dp
 * radius, surface fill, 1dp cyan -> brand blue -> violet
 * gradient outline, brand-blue download glyph + label (the
 * confirmed actual-settings concept, Yi 2026-12-23); hover/
 * pressed deepen to
 * the login capsule's light-blue washes (dark tokens in dark).
 */
@Composable
private fun UpdateDownloadCapsule(
    label: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val pressed by interaction.collectIsPressedAsState()
    val gradient = Brush.linearGradient(
        listOf(Color(0xFF00D4FF), Color(0xFF006EFF), Color(0xFF6E00FF)),
    )
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        interactionSource = interaction,
        modifier = Modifier.height(40.dp),
        shape = RoundedCornerShape(999.dp),
        border = BorderStroke(1.dp, gradient),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = when {
                pressed && FlinkColors.isDark -> FlinkColors.SelectedBg
                pressed -> Color(0xFFDCEAFF)
                hovered && FlinkColors.isDark -> FlinkColors.RowHover
                hovered -> Color(0xFFEFF5FF)
                else -> FlinkColors.Surface
            },
            contentColor = FlinkColors.Brand,
            disabledContainerColor = FlinkColors.Surface,
            disabledContentColor = FlinkColors.Secondary,
        ),
        contentPadding = PaddingValues(horizontal = 18.dp),
    ) {
        FlinkIconGlyph(FlinkIcon.Download, 16, FlinkColors.Brand)
        Spacer(Modifier.width(7.dp))
        Text(label, style = FlinkType.RowTitle, color = FlinkColors.Brand)
    }
}

@Composable
private fun SettingsScreen(
    settings: UiSettings,
    onSettingsChange: (UiSettings) -> Unit,
    saveUi: SettingsSaveUi = SettingsSaveUi(),
    onRetrySave: () -> Unit = {},
    initialDropdownOpen: Boolean = false,
    onCheckForUpdates: suspend () -> UpdateCheckResult = {
        UpdateCheckResult.Failed("update check not wired on this host")
    },
    initialUpdateResult: UpdateCheckResult? = null,
    onDownloadAndInstall: suspend (
        UpdateCheckResult.Available,
        (UpdateDownloadProgress) -> Unit,
    ) -> UpdateInstallResult = { _, _ ->
        UpdateInstallResult.Failed("installer not wired on this host")
    },
    onOpenExternal: (String) -> Unit = {},
) {
    var updateResult by remember(initialUpdateResult) {
        mutableStateOf(initialUpdateResult)
    }
    var updateChecking by remember { mutableStateOf(false) }
    var updateInstalling by remember { mutableStateOf(false) }
    var updateProgress by remember {
        mutableStateOf<UpdateDownloadProgress?>(null)
    }
    var installResult by remember {
        mutableStateOf<UpdateInstallResult?>(null)
    }
    val updateScope = rememberCoroutineScope()
    // Single-page partitioned list (Yi 2026-12-21) on opaque
    // white. State language (2026-12-22): available-off is a
    // solid blue-grey switch, on is brand blue, unavailable is a
    // switches — never a pale fake switch. Save
    // feedback sits in a stable slot at the title's right and
    // only claims 已保存 after the host write really succeeded.
    // All settings text/icons are black (Ink, Yi 2026-12-22);
    // only state colours stay: selected/link blue, saved green,
    // failed red.
    Column(
        Modifier.fillMaxSize()
            .padding(horizontal = 44.dp, vertical = 36.dp)
            .verticalScroll(rememberScrollState()),
    ) {
      Column(Modifier.widthIn(max = 880.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { PageTitle(tr("系统设置", "Settings")) }
            SettingsSaveStatusPill(saveUi.status)
        }
        Spacer(Modifier.height(24.dp))
        Text(tr("通用", "General"), style = FlinkType.SectionSmall)
        Spacer(Modifier.height(4.dp))
        SettingRow(
            SettingIcon.Power,
            tr("开机时启动 FlinkVPN", "Launch FlinkVPN at startup"),
            description = tr("登录 Windows 后自动启动。", "Start automatically after signing in to Windows."),
            checked = settings.launchAtStartup,
            error = saveUi.failedField == SettingsField.LaunchAtStartup,
            onRetry = onRetrySave,
        ) { onSettingsChange(settings.copy(launchAtStartup = it)) }
        RowDivider()
        SettingRow(
            SettingIcon.Rocket,
            tr("启动后自动连接", "Auto-connect at launch"),
            description = null,
            checked = settings.autoConnect,
            error = saveUi.failedField == SettingsField.AutoConnect,
            onRetry = onRetrySave,
        ) { onSettingsChange(settings.copy(autoConnect = it)) }
        RowDivider()
        SettingDropdownRow(
            SettingIcon.Tray,
            tr("关闭窗口时", "When closing the window"),
            value = if (settings.minimizeToTray) {
                tr("最小化到托盘", "Minimize to tray")
            } else {
                tr("直接退出", "Exit the app")
            },
            options = listOf(
                tr("最小化到托盘", "Minimize to tray"),
                tr("直接退出", "Exit the app"),
            ),
            error = saveUi.failedField == SettingsField.MinimizeToTray,
            onRetry = onRetrySave,
        ) { index ->
            onSettingsChange(settings.copy(minimizeToTray = index == 0))
        }
        Spacer(Modifier.height(24.dp))
        Text(tr("连接", "Connection"), style = FlinkType.SectionSmall)
        Spacer(Modifier.height(4.dp))
        SettingRow(
            SettingIcon.Shield,
            tr("断网保护（Kill Switch）", "Kill Switch"),
            description = tr(
                "开启后下次连接生效：连接意外中断时阻断网络，防止流量裸奔。",
                "Takes effect on next connect: blocks traffic if the connection drops unexpectedly.",
            ),
            checked = settings.killSwitch,
            error = saveUi.failedField == SettingsField.KillSwitch,
            onRetry = onRetrySave,
        ) { onSettingsChange(settings.copy(killSwitch = it)) }
        Spacer(Modifier.height(24.dp))
        Text(tr("外观与语言", "Appearance & language"), style = FlinkType.SectionSmall)
        Spacer(Modifier.height(4.dp))
        SettingDropdownRow(
            SettingIcon.Palette,
            tr("应用主题", "App theme"),
            value = when (settings.theme) {
                UiTheme.System -> tr("跟随系统", "Follow system")
                UiTheme.Light -> tr("浅色", "Light")
                UiTheme.Dark -> tr("深色", "Dark")
            },
            options = listOf(
                tr("跟随系统", "Follow system"),
                tr("浅色", "Light"),
                tr("深色", "Dark"),
            ),
            error = saveUi.failedField == SettingsField.Theme,
            onRetry = onRetrySave,
        ) { index ->
            onSettingsChange(
                settings.copy(
                    theme = when (index) {
                        1 -> UiTheme.Light
                        2 -> UiTheme.Dark
                        else -> UiTheme.System
                    },
                ),
            )
        }
        RowDivider()
        SettingDropdownRow(
            SettingIcon.Font,
            tr("字体管理", "Font size"),
            value = if (settings.fontChoice == UiFontSize.Large) {
                tr("大字", "Large")
            } else {
                tr("标准", "Standard")
            },
            options = listOf(tr("标准", "Standard"), tr("大字", "Large")),
            error = saveUi.failedField == SettingsField.FontSize,
            onRetry = onRetrySave,
        ) { index ->
            onSettingsChange(
                settings.copy(
                    fontChoice = if (index == 1) {
                        UiFontSize.Large
                    } else {
                        UiFontSize.Standard
                    },
                ),
            )
        }
        RowDivider()
        SettingDropdownRow(
            SettingIcon.Globe,
            tr("界面语言", "Interface language"),
            // Language names stay in their own language so the
            // choice is findable from either UI language.
            value = if (settings.language == UiLanguage.Zh) "简体中文" else "English",
            options = listOf("简体中文", "English"),
            initialExpanded = initialDropdownOpen,
            error = saveUi.failedField == SettingsField.Language,
            onRetry = onRetrySave,
        ) { index ->
            onSettingsChange(
                settings.copy(
                    language = if (index == 0) UiLanguage.Zh else UiLanguage.En,
                ),
            )
        }
        Spacer(Modifier.height(24.dp))
        // Bottom update area per the confirmed actual-settings
        // concept (Yi 2026-12-23): 关于/检查更新, one row —
        // refresh tile, 检查更新 + version state, capsule
        // download button as the main action, daily auto-check
        // small switch secondary on the same row. Nothing else
        // on the page moves.
        Text(
            tr("关于/检查更新", "About / Updates"),
            style = FlinkType.SectionSmall,
        )
        Spacer(Modifier.height(4.dp))
        RowDivider()
        // Install failure must be visible where the user is
        // looking (Yi 2026-12-23: capsule silently reverted to
        // 下载更新, reason below the fold was never seen).
        (installResult as? UpdateInstallResult.Failed)?.let { failed ->
            Text(
                tr(
                    "更新未安装：${failed.reason}。请重试，或前往下载页手动升级。",
                    "Update not installed: ${failed.reason}. Retry, or upgrade manually from the download page.",
                ),
                style = FlinkType.Caption, color = FlinkColors.DangerText,
                modifier = Modifier.fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp),
            )
        }
        Row(
            Modifier.fillMaxWidth().heightIn(min = 64.dp)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SettingIconGlyph(SettingIcon.Update)
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    tr("检查更新", "Check for updates"),
                    style = FlinkType.RowTitle, color = FlinkColors.Ink,
                )
                Text(
                    when (val result = updateResult) {
                        is UpdateCheckResult.Available -> tr(
                            "当前版本 v$FlinkAppVersion · 发现新版本 v${result.version} 可用。",
                            "Current v$FlinkAppVersion · v${result.version} is available.",
                        )
                        UpdateCheckResult.UpToDate -> tr(
                            "当前版本 v$FlinkAppVersion · 已是最新。",
                            "Current v$FlinkAppVersion · already the latest.",
                        )
                        UpdateCheckResult.NoRelease -> tr(
                            "当前版本 v$FlinkAppVersion · 暂无正式发布。",
                            "Current v$FlinkAppVersion · no release published yet.",
                        )
                        is UpdateCheckResult.Failed -> tr(
                            "当前版本 v$FlinkAppVersion · 检查失败，请重试。",
                            "Current v$FlinkAppVersion · check failed, try again.",
                        )
                        null -> tr(
                            "当前版本 v$FlinkAppVersion",
                            "Current version v$FlinkAppVersion",
                        )
                    },
                    style = FlinkType.Caption, color = FlinkColors.Ink,
                )
            }
            Spacer(Modifier.width(16.dp))
            when (val result = updateResult) {
                is UpdateCheckResult.Available -> UpdateDownloadCapsule(
                    label = if (updateInstalling) {
                        val prog = updateProgress
                        if (prog?.stage == UpdateStage.Verifying) {
                            tr("校验签名中…", "Verifying signature…")
                        } else if (prog?.stage == UpdateStage.Launching) {
                            tr("启动安装中…", "Starting installer…")
                        } else if (prog != null && prog.totalBytes > 0) {
                            tr(
                                "下载中 ${prog.percent}% · " +
                                    "${prog.bytesDownloaded / 1048576}/" +
                                    "${prog.totalBytes / 1048576} MB · " +
                                    "${prog.bytesPerSecond / 1024} KB/s",
                                "Downloading ${prog.percent}% · " +
                                    "${prog.bytesDownloaded / 1048576}/" +
                                    "${prog.totalBytes / 1048576} MB · " +
                                    "${prog.bytesPerSecond / 1024} KB/s",
                            )
                        } else {
                            tr("下载并校验中…", "Downloading and verifying…")
                        }
                    } else {
                        tr(
                            "下载更新 v${result.version}",
                            "Download update v${result.version}",
                        )
                    },
                    enabled = !updateInstalling,
                ) {
                    if (result.asset != null) {
                        updateInstalling = true
                        updateProgress = null
                        installResult = null
                        updateScope.launch {
                            installResult = onDownloadAndInstall(result) {
                                updateProgress = it
                            }
                            updateInstalling = false
                            updateProgress = null
                        }
                    } else {
                        onOpenExternal(result.releaseUrl)
                    }
                }
                else -> Text(
                    if (updateChecking) {
                        tr("检查中…", "Checking…")
                    } else {
                        tr("检查更新", "Check for updates")
                    },
                    style = FlinkType.Link, color = FlinkColors.Brand,
                    modifier = Modifier.clip(RoundedCornerShape(8.dp))
                        .clickable(enabled = !updateChecking) {
                            updateChecking = true
                            updateScope.launch {
                                updateResult = onCheckForUpdates()
                                updateChecking = false
                            }
                        }.padding(horizontal = 10.dp, vertical = 8.dp),
                )
            }
            Spacer(Modifier.width(18.dp))
            Text(
                tr("每日自动检查", "Daily auto-check"),
                style = FlinkType.Caption, color = FlinkColors.Ink,
            )
            Spacer(Modifier.width(8.dp))
            Box(Modifier.graphicsLayer(scaleX = 0.85f, scaleY = 0.85f)) {
                FlinkSwitch(
                    checked = settings.autoUpdateCheck,
                    enabled = true,
                    label = tr("每日自动检查", "Daily auto-check"),
                ) { onSettingsChange(settings.copy(autoUpdateCheck = it)) }
            }
        }
        when (val install = installResult) {
            null -> {}
            UpdateInstallResult.Launched -> HintText(
                tr(
                    "校验通过，正在启动升级安装。",
                    "Verified; starting the upgrade installer.",
                ),
                FlinkColors.Ink,
            )
            is UpdateInstallResult.Failed -> {} // shown above the row
        }
        if (saveUi.failedField == SettingsField.AutoUpdateCheck) {
            SaveErrorRow(onRetrySave)
        }
      }
    }
}

/** Stable-width save status at the title's right: the layout
 * never jumps as it cycles 自动保存到本机 -> 保存中… -> 已保存. */
@Composable
private fun SettingsSaveStatusPill(status: SettingsSaveStatus) {
    val (dot, label) = when (status) {
        SettingsSaveStatus.Idle -> FlinkColors.Ink to
            tr("自动保存到本机", "Saves to this device")
        SettingsSaveStatus.Saving -> FlinkColors.Brand to
            tr("保存中…", "Saving…")
        SettingsSaveStatus.Saved -> FlinkColors.ConnectedText to
            tr("已保存", "Saved")
        SettingsSaveStatus.Failed -> FlinkColors.DangerText to
            tr("保存失败", "Save failed")
    }
    Row(
        Modifier.width(176.dp).height(32.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(FlinkColors.RowHover)
            .border(1.dp, FlinkColors.CapsuleBorder, RoundedCornerShape(16.dp))
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Box(Modifier.size(7.dp).clip(CircleShape).background(dot))
        Spacer(Modifier.width(7.dp))
        Text(label, style = FlinkType.Caption, color = FlinkColors.Ink, maxLines = 1)
    }
}

@Composable
private fun RowDivider() {
    Box(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp).height(1.dp)
            .background(FlinkColors.RowDivider),
    )
}

private enum class SettingIcon { Power, Rocket, Tray, Shield, Globe, Palette, Info, Font, Update }

@Composable
private fun SettingIconGlyph(icon: SettingIcon) {
    LiquidGlassIcon(
        when (icon) {
            SettingIcon.Power -> FlinkIcon.Power
            SettingIcon.Rocket -> FlinkIcon.Rocket
            SettingIcon.Tray -> FlinkIcon.PanelBottom
            SettingIcon.Shield -> FlinkIcon.Shield
            SettingIcon.Globe -> FlinkIcon.Languages
            SettingIcon.Palette -> FlinkIcon.Palette
            SettingIcon.Info -> FlinkIcon.Info
            SettingIcon.Font -> FlinkIcon.Type
            SettingIcon.Update -> FlinkIcon.RefreshCw
        },
        tileDp = 34, glyphDp = 20, tint = FlinkColors.Ink,
    )
}

@Composable
private fun SaveErrorRow(onRetry: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(start = 50.dp, end = 12.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            tr("保存失败，已恢复原设置", "Save failed; previous setting restored"),
            style = FlinkType.Caption, color = FlinkColors.DangerText,
            modifier = Modifier.weight(1f),
        )
        Text(
            tr("重试", "Retry"),
            style = FlinkType.Link, color = FlinkColors.Brand,
            modifier = Modifier.clip(RoundedCornerShape(8.dp))
                .clickable { onRetry() }
                .padding(horizontal = 10.dp, vertical = 6.dp),
        )
    }
}

@Composable
private fun SettingRow(
    icon: SettingIcon, label: String, description: String?,
    checked: Boolean, error: Boolean = false,
    onRetry: () -> Unit = {}, onChange: (Boolean) -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val wash by animateColorAsState(
        if (hovered) FlinkColors.RowHover else FlinkColors.RowHover.copy(alpha = 0f),
        animationSpec = tween(100), label = "settingRowHover",
    )
    Column {
        Row(
            Modifier.fillMaxWidth()
                .heightIn(min = if (description == null) 56.dp else 68.dp)
                .clip(RoundedCornerShape(12.dp)).background(wash)
                .hoverable(interaction)
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SettingIconGlyph(icon)
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(label, style = FlinkType.RowTitle, color = FlinkColors.Ink)
                if (description != null) {
                    Text(description, style = FlinkType.Caption, color = FlinkColors.Ink)
                }
            }
            Spacer(Modifier.width(16.dp))
            Text(
                if (checked) tr("已开启", "On") else tr("已关闭", "Off"),
                style = FlinkType.Caption,
                color = if (checked) FlinkColors.Brand else FlinkColors.Ink,
                modifier = Modifier.width(44.dp),
                textAlign = TextAlign.End,
            )
            Spacer(Modifier.width(10.dp))
            FlinkSwitch(checked = checked, enabled = true, label = label, onChange = onChange)
        }
        if (error) SaveErrorRow(onRetry)
    }
}

@Composable
private fun SettingDropdownRow(
    icon: SettingIcon, label: String, value: String,
    options: List<String>, error: Boolean = false,
    onRetry: () -> Unit = {},
    initialExpanded: Boolean = false,
    onSelect: (Int) -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val wash by animateColorAsState(
        if (hovered) FlinkColors.RowHover else FlinkColors.RowHover.copy(alpha = 0f),
        animationSpec = tween(100), label = "settingDropdownHover",
    )
    Column {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 56.dp)
                .clip(RoundedCornerShape(12.dp)).background(wash)
                .hoverable(interaction)
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SettingIconGlyph(icon)
            Spacer(Modifier.width(16.dp))
            Text(
                label, style = FlinkType.RowTitle, color = FlinkColors.Ink,
                modifier = Modifier.weight(1f),
            )
            // All three selectors share one width, right-aligned.
            FlinkDropdown(value = value, options = options, label = label, initialExpanded = initialExpanded, onSelect = onSelect)
        }
        if (error) SaveErrorRow(onRetry)
    }
}

/**
 * Switch with an unambiguous state language: on = brand blue,
 * thumb right; available-off = solid blue-grey #657A98, thumb
 * left (position AND colour); disabled (split rules only) is
 * pale and inert. Press stretches the thumb 3dp, release slides
 * it in 180ms with one settle; Space/Enter toggle when focused
 * and the focus ring is a solid brand outline.
 */
@Composable
internal fun FlinkSwitch(
    checked: Boolean, enabled: Boolean,
    label: String = "", onChange: (Boolean) -> Unit,
) {
    val a11y = LocalUiAccessibility.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val hovered by interaction.collectIsHoveredAsState()
    var focused by remember { mutableStateOf(false) }
    val slideMs = if (a11y.reduceMotion) 0 else 180
    val thumbOffset by animateDpAsState(
        targetValue = if (checked) 20.dp else 0.dp,
        animationSpec = tween(slideMs), label = "switchThumb",
    )
    val thumbWidth by animateDpAsState(
        targetValue = if (pressed && enabled && !a11y.reduceMotion) 25.dp else 22.dp,
        animationSpec = tween(75), label = "switchStretch",
    )
    val track by animateColorAsState(
        targetValue = when {
            checked && enabled -> FlinkColors.Brand
            enabled -> if (a11y.highContrast) Color(0xFF3D4E68) else FlinkColors.SwitchOff
            else -> Color(0xFFD7DEE9)
        },
        animationSpec = tween(slideMs), label = "switchTrack",
    )
    Box(
        Modifier.size(width = 46.dp, height = 26.dp)
            .clip(RoundedCornerShape(13.dp))
            .background(track)
            .then(
                if (hovered && enabled) {
                    Modifier.background(Color.White.copy(alpha = 0.12f))
                } else {
                    Modifier
                },
            )
            .border(
                width = if (focused && enabled) 2.dp else 1.dp,
                color = when {
                    focused && enabled -> FlinkColors.Brand
                    enabled -> track
                    else -> FlinkColors.LockedBorder
                },
                shape = RoundedCornerShape(13.dp),
            )
            .hoverable(interaction, enabled = enabled)
            .onFocusChanged { focused = it.isFocused }
            .toggleable(
                value = checked, enabled = enabled,
                interactionSource = interaction, indication = null,
                role = Role.Switch,
            ) { onChange(it) }
            .onPreviewKeyEvent { event ->
                if (enabled && event.type == KeyEventType.KeyDown &&
                    (event.key == Key.Spacebar || event.key == Key.Enter)
                ) {
                    onChange(!checked); true
                } else {
                    false
                }
            }
            .semantics {
                if (label.isNotEmpty()) contentDescription = label
                stateDescription = if (checked) {
                    tr("已开启", "on")
                } else {
                    tr("已关闭", "off")
                }
            }
            .padding(2.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(
            Modifier.offset(
                x = thumbOffset - if (checked) (thumbWidth - 22.dp) else 0.dp,
            )
                .size(width = thumbWidth, height = 22.dp)
                .clip(RoundedCornerShape(11.dp))
                .background(Color.White)
                .border(1.dp, FlinkColors.LineWrap, RoundedCornerShape(11.dp)),
        )
    }
}

/**
 * One dropdown menu row (Yi 2026-12-22): inset rounded
 * light-blue wash on hover/press — never the Material grey
 * square indication — selected keeps the transparent
 * light-blue rounded row, blue label and right check.
 * Unselected text is true-black RowTitle 600.
 */
@Composable
internal fun FlinkMenuItem(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    // Custom row, NOT Material DropdownMenuItem (Yi 2026-12-22
    // screenshot): MenuItem paints its own square grey hover
    // state-layer behind our inset rounded wash = two layers.
    // Here the only hover/selected paint is the inset rounded
    // light-blue fill; clickable indication is null.
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val pressed by interaction.collectIsPressedAsState()
    Row(
        Modifier.fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 2.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(
                when {
                    selected -> FlinkColors.SelectedMenuBg
                    hovered || pressed -> FlinkColors.SelectedBg
                    else -> Color.Transparent
                },
            )
            .hoverable(interaction)
            .clickable(
                interactionSource = interaction, indication = null,
                role = Role.Button,
            ) { onClick() }
            .semantics {
                contentDescription = label
                stateDescription = if (selected) "selected" else ""
            }
            .padding(horizontal = 12.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            style = FlinkType.RowTitle,
            color = if (selected) FlinkColors.Brand
            else FlinkColors.Ink,
            modifier = Modifier.weight(1f),
        )
        Text(
            if (selected) "✓" else "",
            style = FlinkType.RowTitleStrong,
            color = FlinkColors.Brand,
            modifier = Modifier.width(20.dp),
        )
    }
}

/**
 * Selector: one shared 168x38 geometry, clear border, rotating
 * chevron (160ms), current value checked in the menu. Esc /
 * outside click dismiss without committing and focus returns to
 * the trigger; Space/Enter/Down open it from the keyboard.
 */
@Composable
private fun FlinkDropdown(
    value: String, options: List<String>,
    label: String = "",
    initialExpanded: Boolean = false,
    onSelect: (Int) -> Unit,
) {
    val a11y = LocalUiAccessibility.current
    var expanded by remember { mutableStateOf(initialExpanded) }
    var focused by remember { mutableStateOf(false) }
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val focusRequester = remember { FocusRequester() }
    val chevron by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = tween(if (a11y.reduceMotion) 0 else 160),
        label = "dropdownChevron",
    )
    Box {
        Row(
            Modifier.width(168.dp).height(38.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(if (hovered || expanded) FlinkColors.RowHover else Color.White)
                .border(
                    width = if (focused || expanded) 2.dp else 1.dp,
                    color = if (focused || expanded) {
                        FlinkColors.Brand
                    } else {
                        FlinkColors.ControlBorder
                    },
                    shape = RoundedCornerShape(8.dp),
                )
                .focusRequester(focusRequester)
                .onFocusChanged { focused = it.isFocused }
                .focusable(interactionSource = interaction)
                .hoverable(interaction)
                .clickable(interactionSource = interaction, indication = null) {
                    expanded = true
                }
                .onPreviewKeyEvent { event ->
                    if (event.type == KeyEventType.KeyDown &&
                        (event.key == Key.Spacebar || event.key == Key.Enter ||
                            event.key == Key.DirectionDown)
                    ) {
                        expanded = true; true
                    } else {
                        false
                    }
                }
                .semantics {
                    if (label.isNotEmpty()) contentDescription = label
                    stateDescription = value
                }
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                value, style = FlinkType.Footer, color = FlinkColors.Ink,
                modifier = Modifier.weight(1f), maxLines = 1,
            )
            Box(Modifier.graphicsLayer { rotationZ = chevron }) {
                FlinkIconGlyph(FlinkIcon.ChevronDown, 16, FlinkColors.Ink, strokeWidth = 2.4f)
            }
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = {
                expanded = false
                focusRequester.requestFocus()
            },
            modifier = Modifier.width(168.dp),
            shape = FlinkMenuShape, containerColor = FlinkColors.Surface,
            border = BorderStroke(1.dp, FlinkColors.LineWrap),
            tonalElevation = 0.dp, shadowElevation = FlinkShadow.Elevation,
        ) {
            options.forEachIndexed { index, option ->
                FlinkMenuItem(
                    label = option,
                    selected = option == value,
                    onClick = {
                        expanded = false
                        focusRequester.requestFocus()
                        onSelect(index)
                    },
                )
            }
        }
    }
}

@Composable
private fun NoPlanScreen(
    shieldArt: ImageBitmap?,
    onNavigate: (Screen) -> Unit,
    onOpenPortal: (PortalDestination) -> Unit,
) {
    Column(
        Modifier.fillMaxSize().padding(horizontal = 44.dp, vertical = 36.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        ArtOrFallback(shieldArt, Modifier.size(220.dp).clip(RoundedCornerShape(16.dp)))
        Spacer(Modifier.height(22.dp))
        Text(tr("尚未开通套餐", "No plan yet"), style = FlinkType.PageTitle)
        Text(
            tr(
                "开通套餐后即可同步节点并连接。购买在用户中心完成。",
                "Get a plan to sync nodes and connect. Purchase in the user center.",
            ),
            style = FlinkType.Body, color = FlinkColors.Secondary,
            modifier = Modifier.padding(top = 8.dp, bottom = 22.dp),
        )
        Box(Modifier.width(280.dp)) {
            PrimaryButton(tr("去用户中心开通套餐", "Get a plan in the user center")) {
                onOpenPortal(PortalDestination.PURCHASE_OR_RENEW)
            }
        }
        TextButton(onClick = { onNavigate(Screen.Home) }) {
            Text(tr("先看看客户端", "Look around first"), style = FlinkType.Link)
        }
    }
}

/** Remaining-data fraction for the tray popup progress bar; null
 * when there is no honest figure (unlimited / unknown / no total). */
internal fun trayPopupUsageFraction(
    remainingBytes: Long?,
    totalBytes: Long?,
    unlimited: Boolean,
): Float? = when {
    unlimited -> null
    remainingBytes == null || totalBytes == null || totalBytes <= 0L -> null
    else -> (remainingBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
}

/**
 * Tray right-click quick popup (Yi 2026-12-22; concept
 * reference 2026-12-21): a compact
 * card over the taskbar — logo, power button coloured by the real
 * engine receipt, status + real session timer, selected node with
 * its real flag, real remaining data, open-main / exit. Every value
 * is live state or an honest empty state; the concept image's sample
 * figures (Japan node, 67.4 GB, 00:18:36) are never shown as data.
 * All text uses FlinkType tokens, same as every other screen.
 */
@Composable
fun TrayPopupContent(
    state: ConnectionState,
    buttonLabel: String,
    buttonEnabled: Boolean,
    onPowerClick: () -> Unit,
    connectedSeconds: Long,
    connectedNodeId: String?,
    account: AccountUiState,
    onOpenMain: () -> Unit,
    onOpenNodes: () -> Unit,
    onOpenSettings: () -> Unit,
    onExit: () -> Unit,
    skyArt: ImageBitmap? = null,
    fontScale: Float = 1f,
) {
    MaterialTheme(
        colorScheme = (if (FlinkColors.isDark) darkColorScheme(
            primary = FlinkColors.BrandLight,
            onPrimary = Color.White,
            background = FlinkColors.Surface,
            surface = FlinkColors.Surface,
            onBackground = FlinkColors.Ink,
            onSurface = FlinkColors.Ink,
            onSurfaceVariant = FlinkColors.Secondary,
            outline = FlinkColors.ControlBorder,
            outlineVariant = FlinkColors.LineWrap,
        ) else lightColorScheme(
            primary = FlinkColors.Brand,
            onPrimary = Color.White,
            background = Color.White,
            surface = Color.White,
            onBackground = FlinkColors.Ink,
            onSurface = FlinkColors.Ink,
            onSurfaceVariant = FlinkColors.Secondary,
            outline = FlinkColors.ControlBorder,
            outlineVariant = FlinkColors.LineWrap,
        )),
        typography = flinkTypography(),
    ) {
        val baseDensity = LocalDensity.current
        CompositionLocalProvider(
            LocalTextStyle provides FlinkType.Body,
            LocalDensity provides Density(
                baseDensity.density,
                baseDensity.fontScale * fontScale,
            ),
        ) {
            // Opaque surface card edge-to-edge (Yi 2026-12-22):
            // no translucent glass, no transparent margin — the
            // window behind must never show through the popup.
            Box(Modifier.fillMaxSize().background(FlinkColors.Surface)) {
                Column(
                    Modifier.fillMaxSize()
                        .background(FlinkColors.Surface)
                        .border(1.dp, FlinkColors.ControlBorder),
                ) {
                    // Sky header band behind the logo row; body white.
                    Box(Modifier.fillMaxWidth().height(74.dp)) {
                        if (skyArt != null) {
                            Image(
                                skyArt, contentDescription = null,
                                modifier = Modifier.fillMaxSize(),
                                contentScale = ContentScale.Crop,
                            )
                        }
                    // Header: brand mark + wordmark, settings, more.
                    Row(Modifier.fillMaxSize().padding(horizontal = 22.dp), verticalAlignment = Alignment.CenterVertically) {
                        LogoRow()
                        Spacer(Modifier.weight(1f))
                        Box(
                            Modifier.size(34.dp).clip(CircleShape)
                                .semantics {
                                    contentDescription = tr("系统设置", "Settings")
                                }
                                .clickable { onOpenSettings() },
                            contentAlignment = Alignment.Center,
                        ) {
                            FlinkIconGlyph(FlinkIcon.Settings, 20, FlinkColors.Ink)
                        }
                        Box(
                            Modifier.size(34.dp).clip(CircleShape)
                                .semantics {
                                    contentDescription = tr("打开主窗口", "Open main window")
                                }
                                .clickable { onOpenMain() },
                            contentAlignment = Alignment.Center,
                        ) {
                            FlinkIconGlyph(FlinkIcon.Ellipsis, 20, FlinkColors.Ink)
                        }
                    }
                    }
                    Column(
                        Modifier.fillMaxSize()
                            .padding(horizontal = 22.dp, vertical = 18.dp),
                    ) {
                    Spacer(Modifier.height(12.dp))
                    Box(Modifier.fillMaxWidth().height(1.dp).background(FlinkColors.Divider))
                    // Power button: double halo + white ring, colour by
                    // engine receipt only (same language as Home).
                    Spacer(Modifier.height(16.dp))
                    val halo = when (state) {
                        ConnectionState.Connected -> Color(0xFFC9F2E2)
                        is ConnectionState.Failed -> Color(0xFFFBD9D9)
                        else -> Color(0xFFDCEBFF)
                    }
                    Box(
                        Modifier.size(150.dp).align(Alignment.CenterHorizontally)
                            .clip(CircleShape).background(halo.copy(alpha = 0.35f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            Modifier.size(128.dp).clip(CircleShape).background(halo),
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(
                                Modifier.size(110.dp).clip(CircleShape).background(Color.White),
                                contentAlignment = Alignment.Center,
                            ) {
                                Box(
                                    Modifier.size(100.dp).clip(CircleShape)
                                        .background(
                                            Brush.verticalGradient(
                                                when (state) {
                                                    ConnectionState.Connected -> listOf(
                                                        Color(0xFF38DEB9), Color(0xFF10B89C),
                                                        Color(0xFF02A288),
                                                    )
                                                    is ConnectionState.Failed -> listOf(
                                                        Color(0xFFF08A8A), Color(0xFFE5484D),
                                                        Color(0xFFCA453F),
                                                    )
                                                    ConnectionState.Connecting,
                                                    ConnectionState.Disconnecting -> listOf(
                                                        Color(0xFFDBE9FB), Color(0xFFA1BFEA),
                                                        Color(0xFF84A9DE),
                                                    )
                                                    else -> listOf(
                                                        Color(0xFF68BAFE), Color(0xFF1A6CFE),
                                                        Color(0xFF1050EC),
                                                    )
                                                },
                                            ),
                                        )
                                        .semantics { contentDescription = buttonLabel }
                                        .clickable(enabled = buttonEnabled) { onPowerClick() },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    FlinkIconGlyph(FlinkIcon.Power, 38, Color.White, strokeWidth = 2.6f)
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    Row(
                        Modifier.align(Alignment.CenterHorizontally),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (state == ConnectionState.Connected) {
                            FlinkIconGlyph(FlinkIcon.ShieldCheck, 22, FlinkColors.ConnectedText, strokeWidth = 2.2f)
                            Spacer(Modifier.width(7.dp))
                        }
                        Text(
                            state.localizedLabel(), style = FlinkType.PageTitle,
                            color = FlinkColors.Ink, maxLines = 1,
                        )
                    }
                    Text(
                        when (state) {
                            ConnectionState.Connected -> formatElapsed(connectedSeconds)
                            ConnectionState.Connecting ->
                                tr("正在连接，请稍候", "Connecting, please wait")
                            ConnectionState.Disconnecting ->
                                tr("正在断开，恢复网络", "Disconnecting, restoring network")
                            is ConnectionState.Failed -> localizedFailureHint(state.reason)
                            ConnectionState.Disconnected ->
                                tr("点击电源按钮开始连接", "Tap the power button to connect")
                        },
                        style = FlinkType.Body,
                        color = if (state is ConnectionState.Failed) {
                            FlinkColors.DangerText
                        } else {
                            FlinkColors.Secondary
                        },
                        textAlign = TextAlign.Center,
                        modifier = Modifier.align(Alignment.CenterHorizontally)
                            .padding(top = 4.dp),
                    )
                    // Selected node card -> main window Nodes page.
                    Spacer(Modifier.height(16.dp))
                    val selectedNode = account.nodes.firstOrNull {
                        it.id == account.nodePrefs?.selectedNodeId
                    }
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                            .background(Color(0xFFF7FAFF))
                            .border(1.dp, FlinkColors.ControlBorder, RoundedCornerShape(14.dp))
                            .clickable { onOpenNodes() }
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        NodeFlagChip(selectedNode?.name)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                selectedNode?.let { nodeLabel(it.name) }
                                    ?: tr("未选择节点", "No node selected"),
                                style = FlinkType.CardTitle, maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                when {
                                    selectedNode != null &&
                                        state == ConnectionState.Connected &&
                                        selectedNode.id == connectedNodeId ->
                                        tr("已连接节点", "Connected node")
                                    selectedNode != null &&
                                        state == ConnectionState.Connected ->
                                        tr("已选择 · 切换后生效", "Selected · applies on switch")
                                    selectedNode != null ->
                                        selectedNode.protocol + tr(" · 已选择", " · Selected")
                                    account.signedIn ->
                                        tr("在节点页选择节点", "Pick a node on the Nodes page")
                                    else ->
                                        tr("登录并同步订阅后选择节点", "Sign in and sync to pick a node")
                                },
                                color = FlinkColors.Secondary, style = FlinkType.Small,
                                maxLines = 1,
                            )
                        }
                        FlinkIconGlyph(FlinkIcon.ChevronRight, 20, FlinkColors.Secondary)
                    }
                    // Remaining data: real figures or honest empty state.
                    Spacer(Modifier.height(16.dp))
                    val subscription = account.subscription
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            tr("剩余流量", "Remaining data"),
                            style = FlinkType.Body, color = FlinkColors.Ink,
                        )
                        Spacer(Modifier.weight(1f))
                        Text(
                            when {
                                !account.signedIn ->
                                    tr("登录后显示", "Sign in to see")
                                subscription == null ->
                                    tr("同步中…", "Syncing…")
                                subscription.state == PlanState.NONE ->
                                    tr("暂无套餐", "No plan")
                                subscription.unlimited ->
                                    tr("不限量", "Unlimited")
                                subscription.remainingBytes != null &&
                                    subscription.totalBytes != null ->
                                    formatBytes(subscription.remainingBytes) + " / " +
                                        formatBytes(subscription.totalBytes)
                                subscription.remainingBytes != null ->
                                    formatBytes(subscription.remainingBytes)
                                else -> tr("暂无数据", "No data")
                            },
                            style = FlinkType.BodyStrong,
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    val fraction = if (account.signedIn && subscription != null &&
                        subscription.state != PlanState.NONE
                    ) {
                        trayPopupUsageFraction(
                            subscription.remainingBytes,
                            subscription.totalBytes,
                            subscription.unlimited,
                        )
                    } else {
                        null
                    }
                    Box(
                        Modifier.fillMaxWidth().height(7.dp).clip(CircleShape)
                            .background(FlinkColors.RowDivider),
                    ) {
                        val fill = when {
                            subscription?.unlimited == true && account.signedIn -> 1f
                            else -> fraction ?: 0f
                        }
                        if (fill > 0f) {
                            Box(
                                Modifier.fillMaxWidth(fill).height(7.dp)
                                    .clip(CircleShape).background(FlinkColors.Brand),
                            )
                        }
                    }
                    Spacer(Modifier.weight(1f))
                    Box(Modifier.fillMaxWidth().height(1.dp).background(FlinkColors.Divider))
                    Row(
                        Modifier.fillMaxWidth().padding(top = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            Modifier.clip(RoundedCornerShape(8.dp))
                                .clickable { onOpenMain() }
                                .padding(horizontal = 6.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            FlinkIconGlyph(FlinkIcon.Monitor, 18, FlinkColors.BodyDark)
                            Spacer(Modifier.width(7.dp))
                            Text(tr("打开主窗口", "Open main window"), style = FlinkType.BodyStrong)
                        }
                        Spacer(Modifier.weight(1f))
                        Row(
                            Modifier.clip(RoundedCornerShape(8.dp))
                                .clickable { onExit() }
                                .padding(horizontal = 6.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            FlinkIconGlyph(FlinkIcon.LogOut, 18, FlinkColors.BodyDark)
                            Spacer(Modifier.width(7.dp))
                            Text(tr("退出", "Exit"), style = FlinkType.BodyStrong)
                        }
                    }
                    }
                }
            }
        }
    }
}
