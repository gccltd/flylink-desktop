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
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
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
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Shapes
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.platform.LocalClipboardManager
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
import com.flylink.shared.core.account.PlanState
import com.flylink.shared.core.account.PortalDestination
import com.flylink.shared.core.account.filterNodes
import com.flylink.shared.core.account.nodeDisplayName
import com.flylink.shared.core.account.nodeRegion
import com.flylink.shared.core.account.formatBytes
import com.flylink.shared.core.account.formatDateUtc
import com.flylink.shared.core.account.maskEmail
import com.flylink.shared.core.connectionFailureHint
import com.flylink.shared.core.routing.SplitSettings
import kotlinx.coroutines.delay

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
 *   drive window/tray behaviour. Anything not implemented yet
 *   (autostart, kill switch) is a disabled switch with the reason.
 *
 * Concept illustrations (shield/mail) are loaded by the desktop
 * host from bundled resources and passed in as bitmaps; null falls back
 * to drawn placeholders (render tests, non-desktop hosts).
 */
object FlinkColors {
    val Brand = Color(0xFF155CFF)
    val BrandLight = Color(0xFF4D84FF)
    val BrandDeep = Color(0xFF0B3DCC)
    /** Light blue-grey page background behind white cards (concept). */
    val PageBg = Color(0xFFF2F6FC)
    /** Brand gradient for the F mark / wordmark / primary actions. */
    val BrandGradient: Brush
        get() = Brush.linearGradient(listOf(BrandLight, Brand, BrandDeep))
    val Ink = Color(0xFF14233C)
    val Muted = Color(0xFF5B6B82)
    val AuxBg = Color(0xFFEDF4FF)
    val Border = Color(0xFFD8E4F5)
    val Connected = Color(0xFF0BB07B)
    val Danger = Color(0xFFE5484D)
    val DangerBg = Color(0xFFFDECEC)
    // Concept-spec tokens (measured 2026-12-21) for every screen
    // except Nodes, whose shipped spec stays untouched: legacy
    // Muted/Border/AuxBg above remain the node page's values.
    /** Secondary text. */ val Secondary = Color(0xFF51647F)
    /** Placeholder / tertiary text and field icons. */
    val Placeholder = Color(0xFF66788F)
    /** Input / control border. */ val ControlBorder = Color(0xFF8299B4)
    /** Light line wrapping rounded panels/cards (Yi 2026-12-21:
     *  rounded interfaces are outlined with a light line, shadow
     *  stays weak — the line defines the edge, not the shadow). */
    val LineWrap = Color(0xFFCFDEF2)
    /** Selected nav fill / light blue. */ val SelectedBg = Color(0xFFEAF2FF)
    /** Single hover wash for rows/segments (fill only, no shadow). */
    val RowHover = Color(0xFFF5F9FF)
    /** Concept 01/02 hairline divider. */ val ConceptDivider = Color(0xFFE6EDF6)
    /** Sidebar + card divider. */ val Divider = Color(0xFFD9E4F2)
    /** In-card row divider / progress track. */ val RowDivider = Color(0xFFDCE6F2)
    /** Body dark blue-grey (remember-me, dropdown text). */
    val BodyDark = Color(0xFF263D5E)
    /** Connected status text / badge. */ val ConnectedText = Color(0xFF00875D)
    val ConnectedBadgeBg = Color(0xFFE0F6EE)
    /** Failure status text. */ val DangerText = Color(0xFFCA453F)
    /** Switch off track: solid blue-grey, >=3:1 on white so an
     * available-but-off switch can never read as disabled pale
     * grey (settings liquid-glass fix 2026-12-22). */
    val SwitchOff = Color(0xFF657A98)
    /** Locked / not-yet-available pill. */
    val LockedBg = Color(0xFFEEF2F7)
    val LockedBorder = Color(0xFFC9D4E2)
    /** Nav capsule edge: complete light-blue outline, no fade. */
    val CapsuleBorder = Color(0xFFBFD6F5)
    // Liquid glass (Yi 2026-12-22): translucent white fills over the
    // sky / Atlas art, a bright top highlight edge and a soft
    // brand-tinted shadow. Text stays on >=0.55 white so contrast
    // holds over the animated background.
    val GlassFill = Color.White.copy(alpha = 0.55f)
    val GlassFillStrong = Color.White.copy(alpha = 0.72f)
    val GlassStroke: Brush
        get() = Brush.verticalGradient(
            listOf(Color.White.copy(alpha = 0.95f), Color.White.copy(alpha = 0.35f), Brand.copy(alpha = 0.18f)),
        )
    /** Content background gradient (top -> bottom). */
    val PageGradient: Brush
        get() = Brush.verticalGradient(listOf(Color(0xFFF9FBFE), Color(0xFFF4F7FC)))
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
                listOf(Color.White.copy(alpha = top), Color.White.copy(alpha = bottom)),
            ),
        )
        .border(1.dp, FlinkColors.GlassStroke, shape)
}

const val FlinkAppVersion = "0.1.0"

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
 * are deliberately absent: they are not implemented yet and render as disabled switches with reasons,
 * never as page-only state pretending to work.
 */
data class UiSettings(
    val autoConnect: Boolean = false,
    val minimizeToTray: Boolean = true,
    val language: UiLanguage = UiLanguage.Zh,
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

enum class SettingsField { AutoConnect, MinimizeToTray, Language, Split, Other }

data class SettingsSaveUi(
    val status: SettingsSaveStatus = SettingsSaveStatus.Idle,
    val failedField: SettingsField? = null,
)

/** Which setting a change touched, for row-level failure copy. */
fun settingsFieldChanged(old: UiSettings, new: UiSettings): SettingsField = when {
    old.autoConnect != new.autoConnect -> SettingsField.AutoConnect
    old.minimizeToTray != new.minimizeToTray -> SettingsField.MinimizeToTray
    old.language != new.language -> SettingsField.Language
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
    onToggleFavorite: (String) -> Unit = {},
    onUseNode: () -> Unit = onButtonClick,
    onOpenPortal: (PortalDestination) -> Unit = {},
    // Tray popup deep link: host sets a screen, app navigates there
    // and reports consumption so the same request is not replayed.
    navRequest: Screen? = null,
    onNavRequestConsumed: () -> Unit = {},
    // Host-owned window chrome (drag area + min/max/close) rendered
    // in the sky title strip; null in render tests / non-desktop.
    titleBarContent: (@Composable RowScope.() -> Unit)? = null,
    // Maximized: square and flush (DWM corner preference off);
    // floating: native DWM rounded corners around this shell.
    windowMaximized: Boolean = false,
    // Render-test / deep-link seam: open the rule drawer at start.
    initialRuleDrawerOpen: Boolean = false,
) {
    // Language follows the persisted setting; switching in Settings
    // recomposes every tr() call site.
    LanguageState.current = settings.language
    MaterialTheme(
        colorScheme = lightColorScheme(
            primary = FlinkColors.Brand,
            onPrimary = Color.White,
            background = FlinkColors.PageBg,
            surface = Color.White,
            onBackground = FlinkColors.Ink,
            onSurface = FlinkColors.Ink,
        ),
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
      CompositionLocalProvider(
        LocalTextStyle provides FlinkType.Body,
        LocalUiAccessibility provides uiAccessibility,
      ) {
        var nav by remember { mutableStateOf(NavState(initialScreen)) }
        val draft = remember { AuthDraft().apply { loginTab = initialLoginTab } }
        // Session timer for the home screen: starts when the engine
        // receipt flips state to Connected, resets on any other state.
        // Hoisted here so leaving/returning to Home keeps counting.
        var connectedSeconds by remember { mutableStateOf(0L) }
        LaunchedEffect(state) {
            connectedSeconds = 0L
            if (state == ConnectionState.Connected) {
                while (true) {
                    delay(1000L)
                    connectedSeconds += 1
                }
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
        LaunchedEffect(account.signedIn) {
            if (account.signedIn) draft.subLinkText = ""
            if (account.signedIn && nav.current.isAuth &&
                !account.subLinkMode
            ) {
                nav = nav.back()
            }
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
        // Yi 2026-12-21: sky.png is the whole-window background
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
            if (skyArt != null) {
                Image(
                    skyArt, contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                    // Bias right so the blue sphere/wave shows in
                    // the title strip and behind the sidebar instead
                    // of only the pale left edge of sky.png.
                    alignment = androidx.compose.ui.BiasAlignment(0.65f, 0f),
                )
            }
        Column(Modifier.fillMaxSize()) {
            // Title strip over the sky: logo top-left (Yi red box),
            // host drag area + window controls on the right.
            Row(
                Modifier.fillMaxWidth().height(40.dp)
                    .padding(start = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                LogoRow()
                if (titleBarContent != null) {
                    titleBarContent()
                } else {
                    Spacer(Modifier.weight(1f))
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
                )
                else -> Row(Modifier.fillMaxSize()) {
                    SideNav(nav.current, account, navigate, onOpenExternal)
                    // Main content is opaque white (settings
                    // liquid-glass fix 2026-12-22): sky waves must
                    // never run through switches, dropdowns or body
                    // text. Glass stays on the shell/nav/floating
                    // layers; home draws its own Atlas art inside.
                    Box(
                        Modifier.weight(1f).fillMaxHeight()
                            .padding(end = 12.dp, bottom = 12.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(Color.White)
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
                            )
                            Screen.Nodes -> NodesScreen(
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
                                onToggleFavorite = onToggleFavorite,
                                onUseNode = onUseNode,
                            )
                            Screen.Account -> AccountScreen(
                                account = account, onNavigate = navigate,
                                onOpenExternal = onOpenExternal, onSync = onSync,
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
                            Screen.Settings -> SettingsScreen(settings, onSettingsChange, settingsSaveUi, onRetrySettingsSave)
                            Screen.NoPlan -> NoPlanScreen(shieldArt, navigate, onOpenPortal)
                            else -> {}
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
        BrandMark(32); Spacer(Modifier.width(8.dp))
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
private fun PrimaryButton(text: String, enabled: Boolean = true, onClick: () -> Unit) {
    Button(
        onClick = onClick, enabled = enabled,
        modifier = Modifier.fillMaxWidth().height(52.dp),
        shape = RoundedCornerShape(12.dp),
        elevation = flatButtonElevation(),
        colors = ButtonDefaults.buttonColors(containerColor = FlinkColors.Brand),
    ) { Text(text, style = FlinkType.Button, color = Color.White) }
}

@Composable
private fun HintText(text: String) {
    if (text.isNotEmpty()) {
        Text(text, color = FlinkColors.Secondary, style = FlinkType.Small, modifier = Modifier.padding(top = 10.dp))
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
private fun PortalButton(text: String, onClick: () -> Unit) {
    Spacer(Modifier.height(12.dp))
    OutlinedButton(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().height(48.dp),
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, FlinkColors.ControlBorder),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = FlinkColors.Brand),
    ) { Text(text, style = FlinkType.SmallButton, color = FlinkColors.Brand) }
}

/** Input icons drawn in the same stroke style as the nav glyphs. */
private enum class FieldIcon { Mail, Lock, Eye, EyeOff, Code, Search, User }

@Composable
private fun FieldIconGlyph(icon: FieldIcon, color: Color = FlinkColors.Placeholder) {
    Canvas(Modifier.size(20.dp)) {
        val w = size.width; val h = size.height
        val stroke = Stroke(width = 1.8f)
        fun off(x: Float, y: Float) = androidx.compose.ui.geometry.Offset(w * x, h * y)
        when (icon) {
            FieldIcon.Mail -> {
                drawRect(color, topLeft = off(0.08f, 0.24f),
                    size = androidx.compose.ui.geometry.Size(w * 0.84f, h * 0.52f), style = stroke)
                drawLine(color, off(0.08f, 0.26f), off(0.5f, 0.54f), strokeWidth = 1.8f)
                drawLine(color, off(0.92f, 0.26f), off(0.5f, 0.54f), strokeWidth = 1.8f)
            }
            FieldIcon.Lock -> {
                drawArc(color, startAngle = 180f, sweepAngle = 180f, useCenter = false,
                    topLeft = off(0.3f, 0.12f),
                    size = androidx.compose.ui.geometry.Size(w * 0.4f, h * 0.42f), style = stroke)
                drawRect(color, topLeft = off(0.2f, 0.44f),
                    size = androidx.compose.ui.geometry.Size(w * 0.6f, h * 0.44f), style = stroke)
                drawCircle(color, radius = w * 0.06f, center = off(0.5f, 0.66f))
            }
            FieldIcon.Eye, FieldIcon.EyeOff -> {
                val almond = Path().apply {
                    moveTo(w * 0.06f, h * 0.5f)
                    quadraticTo(w * 0.5f, h * 0.06f, w * 0.94f, h * 0.5f)
                    quadraticTo(w * 0.5f, h * 0.94f, w * 0.06f, h * 0.5f)
                    close()
                }
                drawPath(almond, color, style = stroke)
                drawCircle(color, radius = w * 0.11f, center = off(0.5f, 0.5f), style = stroke)
                if (icon == FieldIcon.EyeOff) {
                    drawLine(color, off(0.14f, 0.88f), off(0.86f, 0.12f), strokeWidth = 1.8f)
                }
            }
            FieldIcon.Code -> {
                listOf(0.24f, 0.5f, 0.76f).forEach { x ->
                    drawCircle(color, radius = w * 0.07f, center = off(x, 0.5f))
                }
            }
            FieldIcon.Search -> {
                drawCircle(color, radius = w * 0.27f, center = off(0.42f, 0.42f), style = stroke)
                drawLine(color, off(0.63f, 0.63f), off(0.88f, 0.88f), strokeWidth = 2f)
            }
            FieldIcon.User -> {
                drawCircle(color, radius = w * 0.17f, center = off(0.5f, 0.34f), style = stroke)
                drawArc(color, startAngle = 200f, sweepAngle = 140f, useCenter = false,
                    topLeft = off(0.16f, 0.52f),
                    size = androidx.compose.ui.geometry.Size(w * 0.68f, h * 0.62f), style = stroke)
            }
        }
    }
}

/**
 * One input style everywhere (concept): radius 10, white fill,
 * #CEDBEC border, leading icon, 48dp tall. Passwords add the eye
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
            unfocusedBorderColor = FlinkColors.ControlBorder,
            focusedTextColor = FlinkColors.Ink,
            unfocusedTextColor = FlinkColors.Ink,
            focusedPlaceholderColor = FlinkColors.Placeholder,
            unfocusedPlaceholderColor = FlinkColors.Placeholder,
            focusedContainerColor = Color.White,
            unfocusedContainerColor = Color.White,
            cursorColor = FlinkColors.Brand,
        ),
        modifier = modifier.fillMaxWidth().height(48.dp),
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
            unfocusedBorderColor = FlinkColors.ControlBorder,
            focusedTextColor = FlinkColors.Ink,
            unfocusedTextColor = FlinkColors.Ink,
            focusedPlaceholderColor = FlinkColors.Placeholder,
            unfocusedPlaceholderColor = FlinkColors.Placeholder,
            focusedContainerColor = Color.White,
            unfocusedContainerColor = Color.White,
            cursorColor = FlinkColors.Brand,
        ),
        modifier = Modifier.fillMaxWidth().height(48.dp),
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
) {
    if (screen == Screen.Login) {
        LoginLayout(
            draft = draft,
            account = account,
            settings = settings,
            onSettingsChange = onSettingsChange,
            onNavigate = onNavigate,
            onBack = onBack,
            onOpenExternal = onOpenExternal,
            onLogin = onLogin,
            onImportSubLink = onImportSubLink,
            onRestoreSavedSubLink = onRestoreSavedSubLink,
            onSubmitTotp = onSubmitTotp,
            onCancelTotp = onCancelTotp,
            onRestore = onRestore,
            onOpenPortal = onOpenPortal,
        )
        return
    }
    Row(Modifier.fillMaxSize()) {
        Box(
            // Sky shows through the auth left panel.
            Modifier.width(548.dp).fillMaxHeight(),
        ) {
            // Concept: shield art bleeds to the panel edges (no card,
            // no rounded clip), title centred above it.
            ArtOrFallback(
                if (screen == Screen.Register || screen == Screen.VerifyEmail) mailArt ?: shieldArt else shieldArt,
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
                Spacer(Modifier.height(20.dp))
                Text(
                    buildAnnotatedString {
                        append(tr("安全连接，", "Secure connection, "))
                        withStyle(SpanStyle(color = FlinkColors.Brand)) {
                            append(tr("隐私优先。", "privacy first."))
                        }
                    },
                    style = FlinkType.HeroTitle,
                    textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    tr("登录后即可查看真实套餐、同步并选择节点。", "Sign in to see your real plan, sync and pick a node."),
                    style = FlinkType.Body, color = FlinkColors.Secondary, textAlign = TextAlign.Center,
                    modifier = Modifier.padding(top = 10.dp).fillMaxWidth(),
                )
            }
        }
        Box(
            Modifier.weight(1f).fillMaxHeight()
                .clip(RoundedCornerShape(topStart = 14.dp))
                .background(Color.White)
                .border(1.dp, FlinkColors.LineWrap, RoundedCornerShape(topStart = 14.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Column(Modifier.width(400.dp).verticalScroll(rememberScrollState())) {
                // Never a dead end: back to the page the user came from,
                // with its state (and this form's draft) preserved.
                Row(
                    Modifier.fillMaxWidth().padding(bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = onBack) {
                        Text(tr("‹ 返回上一页", "‹ Back"), style = FlinkType.Link, color = FlinkColors.Brand)
                    }
                    Spacer(Modifier.weight(1f))
                    // Concept EN switch (globe + EN), wired to the same
                    // persisted language setting as Settings.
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
                        Canvas(Modifier.size(18.dp)) {
                            val r = size.minDimension / 2f
                            drawCircle(FlinkColors.Secondary, radius = r - 1f, style = Stroke(width = 2f))
                            drawLine(
                                FlinkColors.Secondary,
                                Offset(center.x - r + 1f, center.y),
                                Offset(center.x + r - 1f, center.y),
                                strokeWidth = 2f,
                            )
                            drawArc(
                                FlinkColors.Secondary, -90f, 180f, false,
                                topLeft = Offset(center.x - r / 2f, center.y - r + 1f),
                                size = Size(r, (r - 1f) * 2f), style = Stroke(width = 2f),
                            )
                            drawArc(
                                FlinkColors.Secondary, 90f, 180f, false,
                                topLeft = Offset(center.x - r / 2f, center.y - r + 1f),
                                size = Size(r, (r - 1f) * 2f), style = Stroke(width = 2f),
                            )
                        }
                        Spacer(Modifier.width(6.dp))
                        Text(
                            if (settings.language == UiLanguage.En) "中文" else "EN",
                            style = FlinkType.BodyStrong,
                            color = FlinkColors.Ink,
                        )
                    }
                }
                when (screen) {
                    Screen.Login -> LoginForm(
                        draft, account, onNavigate, onLogin, onSubmitTotp,
                        onCancelTotp, onRestore, onOpenPortal, onOpenExternal,
                    )
                    Screen.Register -> RegisterForm(draft, onNavigate, onOpenExternal, onOpenPortal)
                    Screen.VerifyEmail -> VerifyForm(draft, onNavigate, onOpenPortal)
                    else -> ResetForm(draft, onNavigate, onOpenPortal)
                }
                Spacer(Modifier.height(26.dp))
                Row(
                    Modifier.align(Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    FooterLink(tr("帮助中心", "Help center")) { onOpenExternal(FlinkLinks.Help) }
                    Text("  |  ", color = FlinkColors.Secondary, style = FlinkType.Footer)
                    FooterLink(tr("服务条款", "Terms of Service")) { onOpenExternal(FlinkLinks.Terms) }
                    Text("  |  ", color = FlinkColors.Secondary, style = FlinkType.Footer)
                    FooterLink(tr("隐私政策", "Privacy Policy")) { onOpenExternal(FlinkLinks.Privacy) }
                }
            }
        }
    }
}


/**
 * Login page, concept 2026-12-22 dual entry: white panel (small
 * top-left arc, light line wrap, weak shadow) over the shared sky
 * background; left column explains the active entry in three
 * steps, right column carries the 账号登录 / 订阅链接 tabs and the
 * form. Register/verify/reset keep the previous auth layout.
 */
@Composable
private fun LoginLayout(
    draft: AuthDraft,
    account: AccountUiState,
    settings: UiSettings,
    onSettingsChange: (UiSettings) -> Unit,
    onNavigate: (Screen) -> Unit,
    onBack: () -> Unit,
    onOpenExternal: (String) -> Unit,
    onLogin: (String, String, Boolean) -> Unit,
    onImportSubLink: (String) -> Unit,
    onRestoreSavedSubLink: () -> Unit,
    onSubmitTotp: (String) -> Unit,
    onCancelTotp: () -> Unit,
    onRestore: () -> Unit,
    onOpenPortal: (PortalDestination) -> Unit,
) {
    val subTab = draft.loginTab == 1 &&
        account.phase != AccountPhase.TOTP_REQUIRED
    Box(
        Modifier.fillMaxSize()
            .clip(RoundedCornerShape(topStart = 14.dp))
            .background(Color.White)
            .border(1.dp, FlinkColors.LineWrap, RoundedCornerShape(topStart = 14.dp)),
    ) {
        Row(Modifier.fillMaxSize()) {
            // Left: entry explanation + three steps (concept).
            Column(
                Modifier.width(452.dp).fillMaxHeight()
                    .padding(start = 56.dp, end = 40.dp, top = 56.dp, bottom = 40.dp),
            ) {
                if (subTab) {
                    Text(tr("订阅链接", "Subscription link"), style = FlinkType.HeroTitle)
                    Text(
                        tr("粘贴即可使用", "Paste and connect"),
                        style = FlinkType.HeroTitle, color = FlinkColors.Brand,
                    )
                    Text(
                        tr(
                            "无需注册账号，导入订阅后\n自动同步全部节点，直接连接。",
                            "No account needed. Import a subscription and all nodes sync automatically.",
                        ),
                        style = FlinkType.Body, color = FlinkColors.Secondary,
                        modifier = Modifier.padding(top = 18.dp),
                    )
                } else {
                    Text(
                        buildAnnotatedString {
                            append(tr("安全连接，", "Secure connection, "))
                            withStyle(SpanStyle(color = FlinkColors.Brand)) {
                                append(tr("隐私优先。", "privacy first."))
                            }
                        },
                        style = FlinkType.HeroTitle,
                    )
                    Text(
                        tr(
                            "登录后即可查看真实套餐、\n同步并选择节点。",
                            "Sign in to see your real plan, sync and pick a node.",
                        ),
                        style = FlinkType.Body, color = FlinkColors.Secondary,
                        modifier = Modifier.padding(top = 18.dp),
                    )
                }
                Spacer(Modifier.height(44.dp))
                val steps = if (subTab) {
                    listOf(
                        tr("粘贴订阅链接", "Paste the subscription link"),
                        tr("自动导入节点", "Nodes import automatically"),
                        tr("选择节点连接", "Pick a node and connect"),
                    )
                } else {
                    listOf(
                        tr("登录账号", "Sign in"),
                        tr("同步订阅节点", "Sync subscription nodes"),
                        tr("选择节点连接", "Pick a node and connect"),
                    )
                }
                steps.forEachIndexed { i, label ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier.size(34.dp).clip(CircleShape)
                                .background(FlinkColors.SelectedBg)
                                .border(1.dp, FlinkColors.LineWrap, CircleShape),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                (i + 1).toString(),
                                style = FlinkType.BodyStrong,
                                color = FlinkColors.Brand,
                            )
                        }
                        Spacer(Modifier.width(16.dp))
                        Text(label, style = FlinkType.RowTitleStrong)
                    }
                    if (i < steps.lastIndex) {
                        Box(
                            Modifier.padding(start = 16.dp)
                                .width(1.dp).height(26.dp)
                                .background(FlinkColors.Divider),
                        )
                    }
                }
                Spacer(Modifier.weight(1f))
                Text(
                    if (subTab) {
                        tr("支持 Clash / 通用订阅链接", "Clash and generic subscription links supported")
                    } else {
                        tr("也可以使用订阅链接，无需注册账号", "Or use a subscription link — no account needed")
                    },
                    style = FlinkType.Small, color = FlinkColors.Secondary,
                )
            }
            Box(
                Modifier.padding(vertical = 44.dp).width(1.dp).fillMaxHeight()
                    .background(FlinkColors.Divider),
            )
            // Right: back/language, tabs, form, footer links.
            Box(
                Modifier.weight(1f).fillMaxHeight(),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    Modifier.width(452.dp)
                        .verticalScroll(rememberScrollState())
                        .padding(vertical = 20.dp),
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(bottom = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TextButton(onClick = onBack) {
                            Text(
                                tr("‹ 返回上一页", "‹ Back"),
                                style = FlinkType.Link, color = FlinkColors.Brand,
                            )
                        }
                        Spacer(Modifier.weight(1f))
                        Text(
                            if (settings.language == UiLanguage.En) "中文" else "EN",
                            style = FlinkType.BodyStrong, color = FlinkColors.Ink,
                            modifier = Modifier.clickable {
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
                        )
                    }
                    if (account.phase != AccountPhase.TOTP_REQUIRED) {
                        AuthTabs(
                            subTab = subTab,
                            onSelect = { draft.loginTab = it },
                        )
                        Spacer(Modifier.height(28.dp))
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
                            onOpenExternal,
                            compact = true,
                        )
                    }
                    Spacer(Modifier.height(26.dp))
                    Row(
                        Modifier.align(Alignment.CenterHorizontally),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        FooterLink(tr("帮助中心", "Help center")) { onOpenExternal(FlinkLinks.Help) }
                        Text("  |  ", color = FlinkColors.Secondary, style = FlinkType.Footer)
                        FooterLink(tr("服务条款", "Terms of Service")) { onOpenExternal(FlinkLinks.Terms) }
                        Text("  |  ", color = FlinkColors.Secondary, style = FlinkType.Footer)
                        FooterLink(tr("隐私政策", "Privacy Policy")) { onOpenExternal(FlinkLinks.Privacy) }
                    }
                }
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
            unfocusedBorderColor = FlinkColors.ControlBorder,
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
                Canvas(Modifier.size(18.dp)) {
                    drawLine(
                        Color.White,
                        Offset(size.width * 0.18f, size.height * 0.52f),
                        Offset(size.width * 0.42f, size.height * 0.76f),
                        strokeWidth = 2.6f,
                    )
                    drawLine(
                        Color.White,
                        Offset(size.width * 0.42f, size.height * 0.76f),
                        Offset(size.width * 0.84f, size.height * 0.26f),
                        strokeWidth = 2.6f,
                    )
                }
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

@Composable
private fun FooterLink(text: String, onClick: () -> Unit) {
    Text(
        text, color = FlinkColors.Secondary, style = FlinkType.Footer,
        modifier = Modifier.clickable { onClick() }.padding(vertical = 4.dp),
    )
}

@Composable
private fun FieldLabel(text: String) {
    Text(text, style = FlinkType.Label, modifier = Modifier.padding(bottom = 8.dp))
}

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
    onOpenExternal: (String) -> Unit = {},
    compact: Boolean = false,
) {
    var hint by remember { mutableStateOf("") }
    // Isolated mode signs in with the backend's iso-login test
    // username (not an email, never a production account).
    val isolated = account.isolatedMode
    if (!compact) {
        Text(tr("欢迎回来", "Welcome back"), style = FlinkType.AuthTitle)
    }
    Text(
        if (isolated) {
            tr("使用隔离测试账号登录（用户名 + 密码，非生产账号）", "Sign in with the isolated test account (username + password, not production)")
        } else {
            tr("使用邮箱和密码登录 FlinkVPN", "Sign in to FlinkVPN with email and password")
        },
        style = FlinkType.Body, color = FlinkColors.Secondary,
        modifier = Modifier.padding(top = 8.dp, bottom = 26.dp),
    )
    account.error?.let { ErrorBanner(it, Modifier.padding(bottom = 12.dp)) }
    account.notice?.let {
        Text(it, color = FlinkColors.Secondary, style = FlinkType.Small, modifier = Modifier.padding(bottom = 12.dp))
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
        PrimaryButton(tr("验证并登录", "Verify and sign in"), enabled = draft.totpCode.length == 6) {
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
    Spacer(Modifier.height(18.dp))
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
        Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Checkbox(draft.rememberMe, { draft.rememberMe = it }); Text(tr("记住登录", "Remember me"), style = FlinkType.Body, color = FlinkColors.BodyDark)
            Spacer(Modifier.weight(1f))
            TextButton(onClick = { onNavigate(Screen.ResetPassword) }) { Text(tr("忘记密码？", "Forgot password?"), style = FlinkType.Link, color = FlinkColors.Brand) }
        }
        Text(
            if (account.persistentSessionAvailable) {
                tr("登录状态已安全保存在本机，仅当前 Windows 用户可读，不保存密码。", "Sign-in is stored securely on this device for the current Windows user only. Password is never saved.")
            } else {
                tr("重启后需重新登录；不保存密码。", "Sign in again after restart. Password is never saved.")
            },
            color = FlinkColors.Secondary, style = FlinkType.Small,
            modifier = Modifier.padding(bottom = 14.dp),
        )
    }
    val signingIn = account.phase == AccountPhase.SIGNING_IN
    PrimaryButton(
        if (signingIn) tr("登录中…", "Signing in…") else tr("登录  →", "Sign in  →"),
        enabled = !signingIn && account.phase != AccountPhase.RESTORING,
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
            TextButton(onClick = onRestore) { Text(tr("恢复登录", "Restore sign-in"), style = FlinkType.Link, color = FlinkColors.Brand) }
        }
        PortalButton(tr("在用户中心登录", "Sign in in the user center")) {
            onOpenPortal(PortalDestination.LOGIN_HELP)
        }
        Row(Modifier.fillMaxWidth().padding(top = 18.dp), horizontalArrangement = Arrangement.Center) {
            Text(tr("还没有账户？", "No account yet?"), style = FlinkType.Body, color = FlinkColors.Secondary)
            Text(tr("  立即注册", "  Register now"), color = FlinkColors.Brand, style = FlinkType.LinkStrong,
                modifier = Modifier.clickable { onNavigate(Screen.Register) })
        }
        OfficialCapsules(onOpenExternal)
    }
}

@Composable
private fun OfficialCapsules(onOpenExternal: (String) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f).height(1.dp).background(FlinkColors.Divider))
        Text(
            tr("官方入口", "Official channels"), style = FlinkType.Small,
            color = FlinkColors.Secondary, modifier = Modifier.padding(horizontal = 12.dp),
        )
        Box(Modifier.weight(1f).height(1.dp).background(FlinkColors.Divider))
    }
    Row(
        Modifier.fillMaxWidth().padding(top = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        CapsuleButton(Modifier.weight(1f), tr("Telegram 联系我们", "Telegram")) { onOpenExternal(FlinkLinks.Telegram) }
        CapsuleButton(Modifier.weight(1f), tr("官方网站", "Website")) { onOpenExternal(FlinkLinks.Website) }
        CapsuleButton(Modifier.weight(1f), tr("GitHub 源码", "GitHub")) { onOpenExternal(FlinkLinks.GitHub) }
    }
}

@Composable
private fun CapsuleButton(modifier: Modifier, label: String, onClick: () -> Unit) {
    Row(
        modifier.height(38.dp)
            .clip(RoundedCornerShape(50))
            .background(Color.White)
            .border(1.dp, FlinkColors.LineWrap, RoundedCornerShape(50))
            .clickable { onClick() }
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        when {
            label.startsWith("Telegram") -> TelegramIcon()
            label.startsWith("GitHub") -> GitHubIcon()
            else -> FlinkFIcon()
        }
        Spacer(Modifier.width(6.dp))
        Text(label, style = FlinkType.Small, color = FlinkColors.BodyDark, maxLines = 1)
    }
}

@Composable
private fun TelegramIcon() {
    Canvas(Modifier.size(20.dp)) {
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
private fun GitHubIcon() {
    val path = remember {
        PathParser().parsePathString(
            "M12 .297c-6.63 0-12 5.373-12 12c0 5.303 3.438 9.8 8.205 11.385c.6.113.82-.258.82-.577c0-.285-.01-1.04-.015-2.04c-3.338.724-4.042-1.61-4.042-1.61C4.422 18.07 3.633 17.7 3.633 17.7c-1.087-.744.084-.729.084-.729c1.205.084 1.838 1.236 1.838 1.236c1.07 1.835 2.809 1.305 3.495.998c.108-.776.417-1.305.76-1.605c-2.665-.3-5.466-1.332-5.466-5.93c0-1.31.465-2.38 1.235-3.22c-.135-.303-.54-1.523.105-3.176c0 0 1.005-.322 3.3 1.23c.96-.267 1.98-.399 3-.405c1.02.006 2.04.138 3 .405c2.28-1.552 3.285-1.23 3.285-1.23c.645 1.653.24 2.873.12 3.176c.765.84 1.23 1.91 1.23 3.22c0 4.61-2.805 5.625-5.475 5.92c.42.36.81 1.096.81 2.22c0 1.606-.015 2.896-.015 3.286c0 .315.21.69.825.57C20.565 22.092 24 17.592 24 12.297c0-6.627-5.373-12-12-12"
        ).toPath()
    }
    Canvas(Modifier.size(20.dp)) {
        scale(size.width / 24f, size.height / 24f, pivot = Offset.Zero) {
            drawPath(path, Color(0xFF181717))
        }
    }
}

@Composable
private fun FlinkFIcon() {
    Canvas(Modifier.size(20.dp)) {
        val w = size.width; val h = size.height
        drawRoundRect(
            brush = Brush.linearGradient(listOf(FlinkColors.BrandLight, FlinkColors.BrandDeep)),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(w * 0.28f, w * 0.28f),
        )
        val f = Path().apply {
            moveTo(w * 0.34f, h * 0.78f)
            lineTo(w * 0.44f, h * 0.22f)
            lineTo(w * 0.76f, h * 0.22f)
            lineTo(w * 0.72f, h * 0.36f)
            lineTo(w * 0.54f, h * 0.36f)
            lineTo(w * 0.50f, h * 0.48f)
            lineTo(w * 0.68f, h * 0.48f)
            lineTo(w * 0.65f, h * 0.61f)
            lineTo(w * 0.47f, h * 0.61f)
            lineTo(w * 0.43f, h * 0.78f)
            close()
        }
        drawPath(f, Color.White)
    }
}

@Composable
private fun RegisterForm(
    draft: AuthDraft, onNavigate: (Screen) -> Unit,
    onOpenExternal: (String) -> Unit, onOpenPortal: (PortalDestination) -> Unit,
) {
    var hint by remember { mutableStateOf("") }
    Text(tr("创建账户", "Create account"), style = FlinkType.AuthTitle)
    Text(tr("填写信息 → 验证邮箱 → 注册完成", "Details → Verify email → Done"), style = FlinkType.Body, color = FlinkColors.Secondary, modifier = Modifier.padding(top = 8.dp, bottom = 26.dp))
    FieldLabel(tr("电子邮箱", "Email"))
    FlinkTextField(draft.email, { draft.email = it }, tr("请输入邮箱地址", "Enter email address"), FieldIcon.Mail)
    Spacer(Modifier.height(18.dp))
    FieldLabel(tr("设置密码", "Set password"))
    FlinkPasswordField(draft.password, { draft.password = it }, tr("请设置密码", "Set a password"))
    Spacer(Modifier.height(18.dp))
    FieldLabel(tr("确认密码", "Confirm password"))
    FlinkPasswordField(draft.confirmPassword, { draft.confirmPassword = it }, tr("请再次输入密码", "Enter password again"))
    Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Checkbox(draft.agreeTerms, { draft.agreeTerms = it })
        Text(tr("我已阅读并同意", "I have read and agree to "), style = FlinkType.Small)
        Text(tr("《服务条款》", "Terms of Service"), color = FlinkColors.Brand, style = FlinkType.Small,
            modifier = Modifier.clickable { onOpenExternal(FlinkLinks.Terms) })
        Text(tr("和", " and "), style = FlinkType.Small)
        Text(tr("《隐私政策》", "Privacy Policy"), color = FlinkColors.Brand, style = FlinkType.Small,
            modifier = Modifier.clickable { onOpenExternal(FlinkLinks.Privacy) })
    }
    PrimaryButton(tr("注册  →", "Register  →"), enabled = draft.agreeTerms) {
        hint = when {
            !emailLooksValid(draft.email) -> tr("请先填写正确的邮箱地址。", "Enter a valid email address first.")
            draft.password.isEmpty() -> tr("请先设置密码。", "Set a password first.")
            draft.password != draft.confirmPassword -> tr("两次输入的密码不一致，请检查。", "Passwords do not match. Please check.")
            else -> tr("注册在用户中心完成，客户端不会发送验证码。注册后回到这里用同一邮箱登录。", "Registration happens in the user center; this client sends no code. Register there, then sign in here with the same email.")
        }
    }
    HintText(hint)
    PortalButton(tr("在用户中心注册", "Register in the user center")) { onOpenPortal(PortalDestination.REGISTER) }
    Row(Modifier.fillMaxWidth().padding(top = 18.dp), horizontalArrangement = Arrangement.Center) {
        Text(tr("已有账户？", "Already have an account?"), style = FlinkType.Body, color = FlinkColors.Secondary)
        Text(tr("  直接登录", "  Sign in"), color = FlinkColors.Brand, style = FlinkType.LinkStrong,
            modifier = Modifier.clickable { onNavigate(Screen.Login) })
    }
}

@Composable
private fun VerifyForm(
    draft: AuthDraft, onNavigate: (Screen) -> Unit,
    onOpenPortal: (PortalDestination) -> Unit,
) {
    var hint by remember { mutableStateOf("") }
    Text(tr("验证邮箱", "Verify email"), style = FlinkType.AuthTitle)
    // Honest: no code has been sent by this build, so do not claim one was.
    Text(
        tr("邮箱验证在用户中心注册时完成，客户端不发送也不校验验证码。", "Email verification happens during user-center registration; this client neither sends nor checks codes."),
        color = FlinkColors.Secondary, style = FlinkType.Body, modifier = Modifier.padding(top = 8.dp, bottom = 26.dp),
    )
    FieldLabel(tr("验证码", "Verification code"))
    FlinkTextField(
        draft.verifyCode,
        { if (it.length <= 6 && it.all(Char::isDigit)) draft.verifyCode = it },
        tr("6 位验证码", "6-digit code"), FieldIcon.Code,
    )
    Spacer(Modifier.height(20.dp))
    PrimaryButton(tr("完成验证", "Complete verification")) {
        hint = if (draft.verifyCode.length != 6) {
            tr("请输入 6 位验证码。", "Enter the 6-digit code.")
        } else {
            tr("验证码不能在这里校验，也没有完成验证。请在用户中心注册和验证邮箱后登录。", "Codes cannot be verified here and nothing was verified. Register and verify in the user center, then sign in.")
        }
    }
    HintText(hint)
    PortalButton(tr("在用户中心注册", "Register in the user center")) { onOpenPortal(PortalDestination.REGISTER) }
    Row(Modifier.fillMaxWidth().padding(top = 10.dp)) {
        TextButton(onClick = {
            hint = tr("客户端不会发送验证码。请在用户中心注册。", "This client sends no code. Please register in the user center.")
        }) { Text(tr("重新发送验证码", "Resend code"), style = FlinkType.Link, color = FlinkColors.Brand) }
        Spacer(Modifier.weight(1f))
        TextButton(onClick = { onNavigate(Screen.Register) }) { Text(tr("返回修改邮箱", "Back to edit email"), style = FlinkType.Link, color = FlinkColors.Brand) }
    }
}

@Composable
private fun ResetForm(
    draft: AuthDraft, onNavigate: (Screen) -> Unit,
    onOpenPortal: (PortalDestination) -> Unit,
) {
    var hint by remember { mutableStateOf("") }
    Text(tr("重置密码", "Reset password"), style = FlinkType.AuthTitle)
    Text(tr("重置密码在用户中心完成，这里带你过去。", "Password reset happens in the user center; we will take you there."), style = FlinkType.Body, color = FlinkColors.Secondary, modifier = Modifier.padding(top = 8.dp, bottom = 26.dp))
    FieldLabel(tr("电子邮箱", "Email"))
    FlinkTextField(draft.email, { draft.email = it }, tr("请输入邮箱地址", "Enter email address"), FieldIcon.Mail)
    Spacer(Modifier.height(20.dp))
    PrimaryButton(tr("去用户中心重置密码", "Reset password in the user center")) {
        // Only a real backend result may claim success; reset runs
        // in the user center, so say so and stay on this page.
        hint = if (!emailLooksValid(draft.email)) {
            tr("请先填写正确的邮箱地址。", "Enter a valid email address first.")
        } else {
            tr("密码还没有被重置。请点下方按钮，在用户中心重置密码后登录。", "Your password has not been reset yet. Use the button below to reset it in the user center, then sign in.")
        }
    }
    HintText(hint)
    PortalButton(tr("在用户中心重置密码", "Reset password in the user center")) { onOpenPortal(PortalDestination.LOGIN_HELP) }
    TextButton(onClick = { onNavigate(Screen.Login) }) {
        Text(tr("返回登录", "Back to sign in"), style = FlinkType.Link, color = FlinkColors.Brand)
    }
}

// ---------- main shell ----------

@Composable
private fun SideNav(
    current: Screen, account: AccountUiState,
    onNavigate: (Screen) -> Unit, onOpenExternal: (String) -> Unit,
) {
    // Material scope (2026-12-22): no thick white inner frame.
    // A soft wash sits behind the four nav rows only, the sky
    // shows in the blank middle, and help/account rest on their
    // own solid pill so waves never cross their text. One capsule
    // slides between rows; content switches immediately.
    val a11y = LocalUiAccessibility.current
    val items = listOf(
        Triple(NavIcon.Home, tr("连接首页", "Home"), Screen.Home),
        Triple(NavIcon.Nodes, tr("节点选择", "Nodes"), Screen.Nodes),
        Triple(NavIcon.Account, tr("账户中心", "Account"), Screen.Account),
        Triple(NavIcon.Settings, tr("系统设置", "Settings"), Screen.Settings),
    )
    val selectedIndex = items.indexOfFirst { it.third == current }
    val capsuleY = remember { Animatable((selectedIndex.coerceAtLeast(0) * 58).toFloat()) }
    LaunchedEffect(selectedIndex, a11y.reduceMotion) {
        if (selectedIndex >= 0) {
            capsuleY.animateTo(
                (selectedIndex * 58).toFloat(),
                animationSpec = tween(if (a11y.reduceMotion) 0 else 220),
            )
        }
    }
    Column(
        Modifier.width(200.dp).fillMaxHeight()
            .padding(start = 12.dp, end = 10.dp, bottom = 12.dp),
    ) {
        // No nav container wrap (Yi 2026-12-22 screenshot):
        // rows sit directly on the sky; only the selected
        // liquid-glass capsule carries a surface.
        Box(
            Modifier.fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 14.dp),
        ) {
            if (selectedIndex >= 0) {
                val stretch = if (a11y.reduceMotion) 1f else {
                    1f + (kotlin.math.abs(selectedIndex * 58f - capsuleY.value) / 58f)
                        .coerceIn(0f, 1f) * 0.07f
                }
                Box(
                    Modifier.fillMaxWidth().height(48.dp)
                        .offset(y = capsuleY.value.dp)
                        .graphicsLayer { scaleY = stretch }
                        // Liquid-glass selection, NO shadow:
                        // translucent brand->white gradient +
                        // complete light edge + top highlight.
                        // A shadow here flickered/stacked over
                        // the sky while sliding (Yi 2026-12-22).
                        .clip(RoundedCornerShape(24.dp))
                        .background(
                            if (a11y.solidSurfaces) {
                                Brush.horizontalGradient(
                                    listOf(FlinkColors.SelectedBg, FlinkColors.SelectedBg),
                                )
                            } else {
                                Brush.horizontalGradient(
                                    listOf(
                                        FlinkColors.Brand.copy(alpha = 0.20f),
                                        Color.White.copy(alpha = 0.62f),
                                    ),
                                )
                            },
                        )
                        .border(
                            1.dp,
                            if (a11y.highContrast) FlinkColors.Brand else FlinkColors.CapsuleBorder,
                            RoundedCornerShape(24.dp),
                        ),
                ) {
                    // 1dp top inner highlight, complete edge: the
                    // capsule never fades out at the right.
                    Box(
                        Modifier.fillMaxWidth().height(1.dp)
                            .padding(horizontal = 18.dp)
                            .background(Color.White.copy(alpha = 0.95f)),
                    )
                }
            }
            Column {
                items.forEach { (icon, label, screen) ->
                    NavItem(icon, label, current == screen) { onNavigate(screen) }
                }
            }
        }
        Spacer(Modifier.weight(1f))
        Column(
            Modifier.fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(
                    if (a11y.solidSurfaces) Color.White
                    else Color.White.copy(alpha = 0.88f),
                )
                .padding(horizontal = 14.dp, vertical = 12.dp),
        ) {
            Text(
                tr("帮助中心", "Help center"), color = FlinkColors.Secondary, style = FlinkType.Footer,
                modifier = Modifier.clickable { onOpenExternal(FlinkLinks.Help) }
                    .padding(vertical = 6.dp),
            )
            Spacer(Modifier.height(6.dp))
            Box(Modifier.fillMaxWidth().height(1.dp).background(FlinkColors.Divider))
            Spacer(Modifier.height(12.dp))
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                    .clickable {
                        onNavigate(if (account.signedIn) Screen.Account else Screen.Login)
                    }.padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier.size(39.dp).clip(CircleShape).background(FlinkColors.SelectedBg),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        when {
                            account.subLinkMode -> tr("订", "S")
                            account.signedIn ->
                                account.email?.firstOrNull()?.uppercase() ?: "F"
                            else -> "F"
                        },
                        color = FlinkColors.Brand, style = FlinkType.CardTitle,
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
                        style = FlinkType.SmallStrong,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        when {
                            account.subLinkMode -> tr("订阅链接导入", "Imported subscription")
                            account.signedIn -> tr("个人账户", "Personal account")
                            else -> tr("点击登录 · 个人账户", "Sign in · Personal account")
                        },
                        color = FlinkColors.Secondary, style = FlinkType.Small,
                    )
                }
            }
        }
    }
}

/** Navigation icons drawn in one stroke style (20dp, 2dp stroke,
 * brand/muted) instead of mixed unicode glyphs from different
 * fonts — same visual language as the power-button glyph. */
private enum class NavIcon { Home, Nodes, Account, Settings }

@Composable
private fun NavIconGlyph(icon: NavIcon, color: Color) {
    Canvas(Modifier.size(20.dp)) {
        val w = size.width; val h = size.height
        val stroke = Stroke(width = 2f)
        when (icon) {
            NavIcon.Home -> {
                val roof = Path().apply {
                    moveTo(w * 0.12f, h * 0.48f); lineTo(w * 0.5f, h * 0.14f)
                    lineTo(w * 0.88f, h * 0.48f)
                }
                drawPath(roof, color, style = stroke)
                drawRect(color, topLeft = androidx.compose.ui.geometry.Offset(w * 0.24f, h * 0.46f),
                    size = androidx.compose.ui.geometry.Size(w * 0.52f, h * 0.4f), style = stroke)
            }
            NavIcon.Nodes -> {
                drawCircle(color, radius = w * 0.36f, style = stroke)
                drawCircle(color, radius = w * 0.07f)
                drawLine(color, androidx.compose.ui.geometry.Offset(w * 0.5f, h * 0.14f),
                    androidx.compose.ui.geometry.Offset(w * 0.5f, h * 0.86f), strokeWidth = 2f)
                drawLine(color, androidx.compose.ui.geometry.Offset(w * 0.14f, h * 0.5f),
                    androidx.compose.ui.geometry.Offset(w * 0.86f, h * 0.5f), strokeWidth = 2f)
            }
            NavIcon.Account -> {
                drawCircle(color, radius = w * 0.17f,
                    center = androidx.compose.ui.geometry.Offset(w * 0.5f, h * 0.34f), style = stroke)
                drawArc(color, startAngle = 200f, sweepAngle = 140f, useCenter = false,
                    topLeft = androidx.compose.ui.geometry.Offset(w * 0.16f, h * 0.52f),
                    size = androidx.compose.ui.geometry.Size(w * 0.68f, h * 0.62f), style = stroke)
            }
            NavIcon.Settings -> {
                drawCircle(color, radius = w * 0.16f, style = stroke)
                for (i in 0 until 6) {
                    val a = i * Math.PI / 3
                    drawLine(color,
                        androidx.compose.ui.geometry.Offset(
                            w * 0.5f + (w * 0.26f * kotlin.math.cos(a)).toFloat(),
                            h * 0.5f + (h * 0.26f * kotlin.math.sin(a)).toFloat()),
                        androidx.compose.ui.geometry.Offset(
                            w * 0.5f + (w * 0.4f * kotlin.math.cos(a)).toFloat(),
                            h * 0.5f + (h * 0.4f * kotlin.math.sin(a)).toFloat()),
                        strokeWidth = 2f)
                }
            }
        }
    }
}

@Composable
private fun NavItem(icon: NavIcon, label: String, selected: Boolean, onClick: () -> Unit) {
    // Transparent row over the single sliding capsule (SideNav).
    // Hover is a local 100ms wash; geometry never shifts and the
    // blue label/icon do not deform with the capsule.
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val wash by animateColorAsState(
        targetValue = if (hovered && !selected) {
            Color.White.copy(alpha = 0.55f)
        } else {
            Color.Transparent
        },
        animationSpec = tween(100),
        label = "navHover",
    )
    Row(
        Modifier.fillMaxWidth().padding(bottom = 10.dp).height(48.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(wash)
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null) { onClick() }
            .padding(start = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        NavIconGlyph(icon, if (selected) FlinkColors.Brand else FlinkColors.BodyDark)
        Spacer(Modifier.width(12.dp))
        Text(label, color = if (selected) FlinkColors.Brand else FlinkColors.BodyDark,
            style = if (selected) FlinkType.NavSelected else FlinkType.Nav)
    }
}

@Composable
private fun RefreshIcon(color: Color, sizeDp: Int = 18) {
    Canvas(Modifier.size(sizeDp.dp)) {
        val w = size.width; val h = size.height
        drawArc(
            color, startAngle = -40f, sweepAngle = 290f, useCenter = false,
            topLeft = Offset(w * 0.14f, h * 0.14f),
            size = Size(w * 0.72f, h * 0.72f),
            style = Stroke(width = 2f),
        )
        val tip = Offset(w * 0.82f, h * 0.30f)
        drawLine(color, tip, Offset(w * 0.62f, h * 0.26f), strokeWidth = 2f)
        drawLine(color, tip, Offset(w * 0.84f, h * 0.52f), strokeWidth = 2f)
    }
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
        HomeAtlasBackground(Modifier.fillMaxSize())
        Column(
            Modifier.fillMaxSize()
                .padding(start = 36.dp, end = 36.dp, top = 32.dp, bottom = 40.dp),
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
                                Canvas(Modifier.size((discDp * 0.36f).dp)) {
                                    drawArc(
                                        Color.White, startAngle = -55f, sweepAngle = 290f,
                                        useCenter = false, style = Stroke(width = 6f),
                                    )
                                    drawLine(
                                        Color.White,
                                        start = Offset(size.width / 2, 2f),
                                        end = Offset(size.width / 2, size.height * 0.45f),
                                        strokeWidth = 6f,
                                    )
                                }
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
    val shape = RoundedCornerShape(40.dp)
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
            .padding(horizontal = 30.dp, vertical = 22.dp),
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
                    Modifier.width(1.dp).height(84.dp)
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
            Spacer(Modifier.height(12.dp))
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
            modifier = Modifier.padding(top = 10.dp),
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
    val code = nodeName?.let { nodeRegion(it)?.code }
    Box(
        Modifier.size(width = if (compact) 34.dp else if (large) 58.dp else 44.dp, height = if (compact) 24.dp else if (large) 42.dp else 32.dp)
            .clip(RoundedCornerShape(8.dp)).background(Color.White)
            .border(1.dp, FlinkColors.ControlBorder, RoundedCornerShape(8.dp)),
        contentAlignment = Alignment.Center,
    ) {
        if (code == null) {
            // No region metadata in the real name: neutral globe,
            // never a guessed flag.
            Canvas(Modifier.size(if (compact) 17.dp else 20.dp)) {
                val c = FlinkColors.Placeholder
                val r = size.width * 0.44f
                drawCircle(c, radius = r, center = center, style = Stroke(1.6f))
                drawArc(
                    c, -90f, 360f, false,
                    topLeft = Offset(center.x - r * 0.45f, center.y - r),
                    size = Size(r * 0.9f, r * 2),
                    style = Stroke(1.3f),
                )
                drawLine(
                    c, Offset(center.x - r, center.y),
                    Offset(center.x + r, center.y), strokeWidth = 1.3f,
                )
            }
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
    onToggleFavorite: (String) -> Unit,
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
    val searchFocus = remember { FocusRequester() }
    val manageFocus = remember { FocusRequester() }
    // Closing the rule drawer returns focus to 管理规则 and leaves
    // search, tab, sort and scroll exactly as they were.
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
        Modifier.fillMaxSize().padding(horizontal = 32.dp, vertical = 18.dp)
            .onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown && event.isCtrlPressed &&
                    event.key == Key.F
                ) {
                    searchFocus.requestFocus(); true
                } else false
            },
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
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.clip(RoundedCornerShape(8.dp))
                    .clickable(enabled = !account.syncing) {
                        if (account.signedIn) {
                            syncHint = ""; onSync()
                        } else {
                            syncHint = tr(
                                "请先登录或导入订阅链接，再同步节点。",
                                "Sign in or import a subscription link first.",
                            )
                        }
                    }.padding(horizontal = 8.dp, vertical = 6.dp),
            ) {
                Canvas(Modifier.size(17.dp)) {
                    val c = if (account.syncing) FlinkColors.Border else FlinkColors.Muted
                    drawArc(
                        c, -40f, 280f, false,
                        topLeft = Offset(size.width * 0.12f, size.height * 0.12f),
                        size = Size(size.width * 0.76f, size.height * 0.76f),
                        style = Stroke(width = 1.8f),
                    )
                    val p = Path().apply {
                        moveTo(size.width * 0.88f, size.height * 0.08f)
                        lineTo(size.width * 0.92f, size.height * 0.34f)
                        lineTo(size.width * 0.66f, size.height * 0.30f)
                        close()
                    }
                    drawPath(p, c)
                }
                Spacer(Modifier.width(7.dp))
                Text(
                    if (account.syncing) tr("同步中…", "Syncing…")
                    else tr("同步订阅", "Sync subscription"),
                    color = if (account.syncing) FlinkColors.Border else FlinkColors.Muted,
                    style = FlinkType.Body,
                )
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
        // Compact segmented mode switch + description + 管理规则 on
        // one fixed-height row (concept 2026-12-22): switching mode
        // only restyles this row, the list below never moves.
        SplitModeBar(
            settings = split,
            connected = connectionState == ConnectionState.Connected ||
                connectionState == ConnectionState.Connecting,
            manageFocus = manageFocus,
            onManageRules = onManageRules,
            onChange = onSplitChange,
        )
        Spacer(Modifier.height(10.dp))
        // Toolbar: category tabs left, search + sort right, one row.
        Row(
            Modifier.fillMaxWidth().height(44.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            listOf(
                tr("全部节点", "All nodes"),
                tr("我的收藏", "Favorites"),
                tr("最近使用", "Recent"),
            ).forEachIndexed { i, label ->
                Column(
                    Modifier.width(IntrinsicSize.Max)
                        .clip(RoundedCornerShape(6.dp))
                        .clickable { onTabChange(i) }
                        .padding(horizontal = 2.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(bottom = 7.dp),
                    ) {
                        if (i == 1) {
                            StarGlyph(false, 16)
                            Spacer(Modifier.width(6.dp))
                        }
                        if (i == 2) {
                            Canvas(Modifier.size(16.dp)) {
                                val c = if (tab == i) FlinkColors.Brand else FlinkColors.Muted
                                drawCircle(c, radius = size.width * 0.42f, style = Stroke(1.6f))
                                drawLine(
                                    c, center,
                                    Offset(center.x, center.y - size.height * 0.26f),
                                    strokeWidth = 1.6f,
                                )
                                drawLine(
                                    c, center,
                                    Offset(center.x + size.width * 0.2f, center.y),
                                    strokeWidth = 1.6f,
                                )
                            }
                            Spacer(Modifier.width(6.dp))
                        }
                        Text(
                            label, maxLines = 1, softWrap = false,
                            color = if (tab == i) FlinkColors.Brand else FlinkColors.Muted,
                            style = if (tab == i) FlinkType.TabSelected else FlinkType.Tab,
                        )
                    }
                    Box(
                        Modifier.fillMaxWidth().height(3.dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(if (tab == i) FlinkColors.Brand else Color.Transparent),
                    )
                }
                Spacer(Modifier.width(30.dp))
            }
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                OutlinedTextField(
                    query, onQueryChange,
                    placeholder = {
                        Text(
                            tr("搜索节点或地区", "Search node or region"),
                            color = Color(0xFF7B8A9F), style = FlinkType.Body,
                            maxLines = 1,
                        )
                    },
                    singleLine = true,
                    textStyle = FlinkType.Body,
                    leadingIcon = { FieldIconGlyph(FieldIcon.Search) },
                    trailingIcon = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (query.isNotEmpty()) {
                                Box(
                                    Modifier.clip(CircleShape)
                                        .clickable { onQueryChange("") }
                                        .semantics {
                                            contentDescription =
                                                tr("清空搜索", "Clear search")
                                        }
                                        .padding(6.dp),
                                ) {
                                    Canvas(Modifier.size(14.dp)) {
                                        drawLine(
                                            FlinkColors.Muted,
                                            Offset(size.width * 0.2f, size.height * 0.2f),
                                            Offset(size.width * 0.8f, size.height * 0.8f),
                                            strokeWidth = 1.8f,
                                        )
                                        drawLine(
                                            FlinkColors.Muted,
                                            Offset(size.width * 0.8f, size.height * 0.2f),
                                            Offset(size.width * 0.2f, size.height * 0.8f),
                                            strokeWidth = 1.8f,
                                        )
                                    }
                                }
                                Spacer(Modifier.width(4.dp))
                            }
                            Box(
                                Modifier.clip(RoundedCornerShape(8.dp))
                                    .background(Color(0xFFF5F8FD))
                                    .border(1.dp, FlinkColors.Border, RoundedCornerShape(8.dp))
                                    .padding(horizontal = 9.dp, vertical = 4.dp),
                            ) {
                                Text("Ctrl F", color = FlinkColors.Muted, style = FlinkType.Micro)
                            }
                            Spacer(Modifier.width(10.dp))
                        }
                    },
                    shape = RoundedCornerShape(11.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = FlinkColors.Brand,
                        unfocusedBorderColor = Color(0xFFDCE6F2),
                        focusedContainerColor = Color.White,
                        unfocusedContainerColor = Color.White,
                        cursorColor = FlinkColors.Brand,
                    ),
                    modifier = Modifier.widthIn(min = 180.dp, max = 330.dp)
                        .fillMaxWidth()
                        .height(44.dp).focusRequester(searchFocus),
                )
            }
            Spacer(Modifier.width(14.dp))
            Box {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.clip(RoundedCornerShape(8.dp))
                        .clickable { sortOpen = true }
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                ) {
                    Canvas(Modifier.size(15.dp)) {
                        val c = FlinkColors.Muted
                        drawLine(c, Offset(size.width * 0.35f, size.height * 0.15f),
                            Offset(size.width * 0.35f, size.height * 0.85f), strokeWidth = 1.6f)
                        drawLine(c, Offset(size.width * 0.18f, size.height * 0.32f),
                            Offset(size.width * 0.35f, size.height * 0.13f), strokeWidth = 1.6f)
                        drawLine(c, Offset(size.width * 0.52f, size.height * 0.32f),
                            Offset(size.width * 0.35f, size.height * 0.13f), strokeWidth = 1.6f)
                        drawLine(c, Offset(size.width * 0.68f, size.height * 0.15f),
                            Offset(size.width * 0.68f, size.height * 0.85f), strokeWidth = 1.6f)
                        drawLine(c, Offset(size.width * 0.51f, size.height * 0.68f),
                            Offset(size.width * 0.68f, size.height * 0.87f), strokeWidth = 1.6f)
                        drawLine(c, Offset(size.width * 0.85f, size.height * 0.68f),
                            Offset(size.width * 0.68f, size.height * 0.87f), strokeWidth = 1.6f)
                    }
                    Spacer(Modifier.width(6.dp))
                    Text(
                        listOf(
                            tr("默认排序", "Default order"),
                            tr("名称排序", "By name"),
                            tr("协议排序", "By protocol"),
                            tr("收藏优先", "Favorites first"),
                        )[sortMode],
                        color = FlinkColors.Muted, style = FlinkType.Body,
                        maxLines = 1,
                    )
                    Spacer(Modifier.width(4.dp))
                    Canvas(Modifier.size(12.dp)) {
                        drawLine(FlinkColors.Muted, Offset(size.width * 0.2f, size.height * 0.35f),
                            Offset(size.width * 0.5f, size.height * 0.65f), strokeWidth = 1.6f)
                        drawLine(FlinkColors.Muted, Offset(size.width * 0.8f, size.height * 0.35f),
                            Offset(size.width * 0.5f, size.height * 0.65f), strokeWidth = 1.6f)
                    }
                }
                DropdownMenu(
                    expanded = sortOpen, onDismissRequest = { sortOpen = false },
                    tonalElevation = 0.dp, shadowElevation = FlinkShadow.Elevation,
                ) {
                    listOf(
                        tr("默认排序", "Default order"),
                        tr("名称排序", "By name"),
                        tr("协议排序", "By protocol"),
                        tr("收藏优先", "Favorites first"),
                    ).forEachIndexed { i, label ->
                        val selected = i == sortMode
                        DropdownMenuItem(
                            text = {
                                Row(
                                    Modifier.fillMaxWidth()
                                        .clip(RoundedCornerShape(999.dp))
                                        .background(
                                            if (selected) FlinkColors.SelectedBg
                                            else Color.Transparent,
                                        )
                                        .padding(horizontal = 12.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        label, style = FlinkType.Body,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Text(
                                        if (selected) "✓" else "",
                                        style = FlinkType.Body,
                                        color = FlinkColors.Brand,
                                        modifier = Modifier.width(20.dp),
                                    )
                                }
                            },
                            onClick = { sortMode = i; sortOpen = false },
                            modifier = Modifier.padding(horizontal = 6.dp),
                        )
                    }
                }
            }
        }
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
        val tabNodes = when (tab) {
            1 -> account.nodes.filter { prefs != null && it.id in prefs.favoriteIds }
            2 -> prefs?.recentIds
                ?.mapNotNull { id -> account.nodes.firstOrNull { it.id == id } }
                ?: emptyList()
            else -> account.nodes
        }
        val filtered = filterNodes(tabNodes, query)
        val visible = when (sortMode) {
            1 -> filtered.sortedBy { it.name.lowercase() }
            2 -> filtered.sortedWith(compareBy({ it.protocol }, { it.name.lowercase() }))
            3 -> filtered.sortedByDescending {
                prefs != null && it.id in prefs.favoriteIds
            }
            else -> filtered
        }
        // A node without a grant-addressable id cannot be staged or
        // used. When none can (desktop connection not open yet, or
        // a subscription with nothing connectable), the footer says
        // so once; rows do not repeat the same disabled note.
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
                tr("收藏", "Favorite"), color = FlinkColors.Muted,
                style = FlinkType.Footer, textAlign = TextAlign.Center,
                modifier = Modifier.width(56.dp),
            )
        }
        if (visible.isEmpty()) {
            Box(
                Modifier.fillMaxWidth().weight(1f).padding(27.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    when {
                        query.isNotBlank() ->
                            tr("没有匹配「", "No nodes match \"") + query +
                                tr("」的节点。", "\".")
                        tab == 1 -> tr(
                            "暂无收藏节点。点节点旁的星标收藏。",
                            "No favorite nodes yet. Tap the star next to a node.",
                        )
                        tab == 2 -> tr(
                            "暂无最近使用节点。使用节点后会记在这里。",
                            "No recently used nodes yet.",
                        )
                        else -> tr("暂无节点。", "No nodes.")
                    },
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
                    val favorite = prefs != null && node.id in prefs.favoriteIds
                    val usable = node.usable
                    val region = nodeRegion(node.name)
                    val rowInteraction = remember { MutableInteractionSource() }
                    val rowHovered by rowInteraction.collectIsHoveredAsState()
                    Column {
                        Row(
                            Modifier.fillMaxWidth().height(52.dp)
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
                                        Color(0xFF8A9BB0)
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
                                        !node.selectable -> Color(0xFF8A9BB0)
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
                                    Color(0xFF8A9BB0)
                                },
                                maxLines = 1,
                                modifier = Modifier.weight(0.95f),
                            )
                            Box(
                                Modifier.width(56.dp)
                                    .clip(CircleShape)
                                    .clickable(enabled = node.selectable) {
                                        onToggleFavorite(node.id)
                                    }
                                    .semantics {
                                        contentDescription = if (favorite) {
                                            tr("取消收藏", "Remove favorite")
                                        } else {
                                            tr("收藏", "Favorite")
                                        }
                                    }
                                    .padding(vertical = 12.dp),
                                contentAlignment = Alignment.Center,
                            ) { StarGlyph(favorite, 20) }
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
                // Desktop connection not open (or nothing in the
                // subscription can connect): say so once here and
                // hide the unusable connect button entirely.
                Canvas(Modifier.size(19.dp)) {
                    val amber = Color(0xFFE8930C)
                    drawCircle(
                        amber, radius = size.width * 0.44f, center = center,
                        style = Stroke(width = 1.8f),
                    )
                    drawCircle(
                        amber, radius = size.width * 0.06f,
                        center = Offset(center.x, center.y - size.height * 0.20f),
                    )
                    drawLine(
                        amber,
                        Offset(center.x, center.y - size.height * 0.04f),
                        Offset(center.x, center.y + size.height * 0.24f),
                        strokeWidth = 2f,
                    )
                }
                Spacer(Modifier.width(8.dp))
                Text(
                    if (account.subLinkMode) {
                        tr(
                            "订阅节点暂时不能连接，可同步或更换链接",
                            "No node in this subscription can connect yet. Sync or replace the link.",
                        )
                    } else {
                        tr(
                            "桌面连接尚未开通，可先收藏节点",
                            "Desktop connection is not open yet. You can favorite nodes first.",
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
            ErrorBanner(
                connectionFailureHint(connectionState.reason),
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

@Composable
private fun StarGlyph(filled: Boolean, sizeDp: Int) {
    Canvas(Modifier.size(sizeDp.dp)) {
        val cx = size.width / 2; val cy = size.height / 2
        val outer = size.width * 0.48f; val inner = size.width * 0.20f
        val star = Path()
        for (i in 0 until 10) {
            val r = if (i % 2 == 0) outer else inner
            val a = -Math.PI / 2 + i * Math.PI / 5
            val x = cx + (r * kotlin.math.cos(a)).toFloat()
            val y = cy + (r * kotlin.math.sin(a)).toFloat()
            if (i == 0) star.moveTo(x, y) else star.lineTo(x, y)
        }
        star.close()
        if (filled) drawPath(star, FlinkColors.Brand)
        else drawPath(star, Color(0xFF8A9BB0), style = Stroke(width = 1.6f))
    }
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
        Text("›", style = FlinkType.Section, color = FlinkColors.Secondary)
    }
}

@Composable
private fun AccountScreen(
    account: AccountUiState,
    onNavigate: (Screen) -> Unit,
    onOpenExternal: (String) -> Unit,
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
            .background(Color.White),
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
                            containerColor = Color.White,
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
                            containerColor = Color.White,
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
                // account + light sync; the one solid primary button
                // opens the web user center (concept 02).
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
                    Button(
                        onClick = { onOpenPortal(PortalDestination.USER_CENTER) },
                        modifier = Modifier.height(52.dp),
                        shape = RoundedCornerShape(12.dp),
                        elevation = flatButtonElevation(),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = FlinkColors.Brand,
                            contentColor = Color.White,
                        ),
                        contentPadding = PaddingValues(horizontal = 22.dp),
                    ) {
                        Text(
                            tr("打开网页版用户中心  ↗", "Open web user center  ↗"),
                            style = FlinkType.Button, color = Color.White,
                        )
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
            // Yi 2026-12-21/22: account center also carries the
            // Telegram / website / GitHub capsules with real icons,
            // below the concept layout without breaking it.
            Spacer(Modifier.height(12.dp))
            OfficialCapsules(onOpenExternal)
        }
    }
}

@Composable
private fun SettingsScreen(
    settings: UiSettings,
    onSettingsChange: (UiSettings) -> Unit,
    saveUi: SettingsSaveUi = SettingsSaveUi(),
    onRetrySave: () -> Unit = {},
) {
    var updateHint by remember { mutableStateOf("") }
    var themeHint by remember { mutableStateOf("") }
    // Single-page partitioned list (Yi 2026-12-21) on opaque
    // white. State language (2026-12-22): available-off is a
    // solid blue-grey switch, on is brand blue, unavailable is a
    // lock + 暂未开放 pill — never a pale fake switch. Save
    // feedback sits in a stable slot at the title's right and
    // only claims 已保存 after the host write really succeeded.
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
        LockedSettingRow(
            SettingIcon.Power,
            tr("开机时启动 FlinkVPN", "Launch FlinkVPN at startup"),
            tr("当前版本暂未开放。", "Not available in this version yet."),
        )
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
        LockedSettingRow(
            SettingIcon.Shield,
            tr("断网保护（Kill Switch）", "Kill Switch"),
            tr(
                "保护未生效。连接意外中断时，应用不会阻断网络。",
                "Protection is not active. If the connection drops unexpectedly, the app will not block network traffic.",
            ),
        )
        Spacer(Modifier.height(24.dp))
        Text(tr("外观与语言", "Appearance & language"), style = FlinkType.SectionSmall)
        Spacer(Modifier.height(4.dp))
        SettingDropdownRow(
            SettingIcon.Palette,
            tr("应用主题", "App theme"),
            value = tr("浅色", "Light"),
            options = listOf(tr("浅色", "Light")),
        ) {
            themeHint = tr(
                "当前版本只有浅色主题。",
                "Only the light theme is available in this version.",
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
            error = saveUi.failedField == SettingsField.Language,
            onRetry = onRetrySave,
        ) { index ->
            onSettingsChange(
                settings.copy(
                    language = if (index == 0) UiLanguage.Zh else UiLanguage.En,
                ),
            )
        }
        HintText(themeHint)
        Spacer(Modifier.height(24.dp))
        Text(tr("关于", "About"), style = FlinkType.SectionSmall)
        Spacer(Modifier.height(4.dp))
        Row(
            Modifier.fillMaxWidth().heightIn(min = 56.dp)
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SettingIconGlyph(SettingIcon.Info)
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(tr("FlinkVPN Windows", "FlinkVPN Windows"), style = FlinkType.RowTitle, color = FlinkColors.Ink)
                Text(
                    tr("版本 $FlinkAppVersion", "Version $FlinkAppVersion"),
                    style = FlinkType.Caption, color = FlinkColors.Secondary,
                )
            }
            Text(
                tr("检查更新", "Check for updates"),
                style = FlinkType.Link, color = FlinkColors.Brand,
                modifier = Modifier.clip(RoundedCornerShape(8.dp))
                    .clickable {
                        updateHint = tr(
                            "更新通过安装包发布，请从官网下载最新版。",
                            "Updates ship as installers; download the latest from our website.",
                        )
                    }.padding(horizontal = 10.dp, vertical = 8.dp),
            )
        }
        HintText(updateHint)
      }
    }
}

/** Stable-width save status at the title's right: the layout
 * never jumps as it cycles 自动保存到本机 -> 保存中… -> 已保存. */
@Composable
private fun SettingsSaveStatusPill(status: SettingsSaveStatus) {
    val (dot, label) = when (status) {
        SettingsSaveStatus.Idle -> FlinkColors.Placeholder to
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
        Text(label, style = FlinkType.Caption, color = FlinkColors.Secondary, maxLines = 1)
    }
}

@Composable
private fun RowDivider() {
    Box(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp).height(1.dp)
            .background(FlinkColors.RowDivider),
    )
}

private enum class SettingIcon { Power, Rocket, Tray, Shield, Globe, Palette, Info }

@Composable
private fun SettingIconGlyph(icon: SettingIcon) {
    Canvas(Modifier.size(22.dp)) {
        val w = size.width; val h = size.height
        val color = FlinkColors.Secondary
        val stroke = Stroke(width = 2f)
        when (icon) {
            SettingIcon.Power -> {
                drawArc(color, -55f, 290f, false, style = stroke)
                drawLine(color, Offset(w / 2, h * 0.04f), Offset(w / 2, h * 0.46f), strokeWidth = 2f)
            }
            SettingIcon.Rocket -> {
                drawLine(color, Offset(w * 0.18f, h * 0.82f), Offset(w * 0.82f, h * 0.18f), strokeWidth = 2f)
                drawLine(color, Offset(w * 0.82f, h * 0.18f), Offset(w * 0.52f, h * 0.2f), strokeWidth = 2f)
                drawLine(color, Offset(w * 0.82f, h * 0.18f), Offset(w * 0.8f, h * 0.48f), strokeWidth = 2f)
                drawCircle(color, w * 0.08f, Offset(w * 0.3f, h * 0.7f), style = stroke)
            }
            SettingIcon.Tray -> {
                drawRect(
                    color, topLeft = Offset(w * 0.1f, h * 0.14f),
                    size = Size(w * 0.8f, h * 0.56f), style = stroke,
                )
                drawLine(color, Offset(w * 0.1f, h * 0.86f), Offset(w * 0.9f, h * 0.86f), strokeWidth = 2f)
            }
            SettingIcon.Shield -> {
                val shield = Path().apply {
                    moveTo(w * 0.5f, h * 0.06f)
                    lineTo(w * 0.86f, h * 0.2f)
                    cubicTo(w * 0.86f, h * 0.58f, w * 0.7f, h * 0.84f, w * 0.5f, h * 0.95f)
                    cubicTo(w * 0.3f, h * 0.84f, w * 0.14f, h * 0.58f, w * 0.14f, h * 0.2f)
                    close()
                }
                drawPath(shield, color, style = stroke)
            }
            SettingIcon.Globe -> {
                drawCircle(color, w * 0.42f, style = stroke)
                drawLine(color, Offset(w * 0.08f, h / 2), Offset(w * 0.92f, h / 2), strokeWidth = 2f)
                drawArc(
                    color, -90f, 180f, false,
                    topLeft = Offset(w * 0.29f, h * 0.08f),
                    size = Size(w * 0.42f, h * 0.84f), style = stroke,
                )
                drawArc(
                    color, 90f, 180f, false,
                    topLeft = Offset(w * 0.29f, h * 0.08f),
                    size = Size(w * 0.42f, h * 0.84f), style = stroke,
                )
            }
            SettingIcon.Palette -> {
                drawCircle(color, w * 0.42f, style = stroke)
                listOf(0.36f to 0.34f, 0.62f to 0.3f, 0.68f to 0.56f).forEach { (x, y) ->
                    drawCircle(color, w * 0.07f, Offset(w * x, h * y))
                }
            }
            SettingIcon.Info -> {
                drawCircle(color, w * 0.42f, style = stroke)
                drawCircle(color, w * 0.06f, Offset(w / 2, h * 0.32f))
                drawLine(color, Offset(w / 2, h * 0.46f), Offset(w / 2, h * 0.72f), strokeWidth = 2f)
            }
        }
    }
}

/** Lock glyph for unavailable settings: drawn, not an emoji. */
@Composable
private fun LockGlyph(color: Color) {
    Canvas(Modifier.size(14.dp)) {
        val w = size.width; val h = size.height
        drawArc(
            color, startAngle = 180f, sweepAngle = 180f, useCenter = false,
            topLeft = Offset(w * 0.24f, h * 0.06f),
            size = Size(w * 0.52f, h * 0.52f), style = Stroke(width = 2f),
        )
        drawRoundRect(
            color,
            topLeft = Offset(w * 0.14f, h * 0.42f),
            size = Size(w * 0.72f, h * 0.5f),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(w * 0.12f, w * 0.12f),
        )
        drawCircle(Color.White, w * 0.09f, Offset(w / 2, h * 0.67f))
    }
}

/** Unavailable setting: lock + 暂未开放, no click/hover feedback
 * and no fake switch. The reason stays in the description. */
@Composable
private fun LockedSettingRow(icon: SettingIcon, label: String, description: String) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 68.dp)
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .semantics {
                contentDescription = label + "，" +
                    tr("暂未开放", "not yet available")
            },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SettingIconGlyph(icon)
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(label, style = FlinkType.RowTitle, color = FlinkColors.Ink)
            Text(description, style = FlinkType.Caption, color = FlinkColors.Secondary)
        }
        Spacer(Modifier.width(16.dp))
        Row(
            Modifier.clip(RoundedCornerShape(999.dp))
                .background(FlinkColors.LockedBg)
                .border(1.dp, FlinkColors.LockedBorder, RoundedCornerShape(999.dp))
                .padding(horizontal = 12.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LockGlyph(FlinkColors.Secondary)
            Spacer(Modifier.width(6.dp))
            Text(
                tr("暂未开放", "Not yet available"),
                style = FlinkType.Caption, color = FlinkColors.Secondary, maxLines = 1,
            )
        }
    }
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
        if (hovered) FlinkColors.RowHover else Color.Transparent,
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
                    Text(description, style = FlinkType.Caption, color = FlinkColors.Secondary)
                }
            }
            Spacer(Modifier.width(16.dp))
            Text(
                if (checked) tr("已开启", "On") else tr("已关闭", "Off"),
                style = FlinkType.Caption,
                color = if (checked) FlinkColors.Brand else FlinkColors.Secondary,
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
    onRetry: () -> Unit = {}, onSelect: (Int) -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val wash by animateColorAsState(
        if (hovered) FlinkColors.RowHover else Color.Transparent,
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
            FlinkDropdown(value = value, options = options, label = label, onSelect = onSelect)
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
 * Selector: one shared 168x38 geometry, clear border, rotating
 * chevron (160ms), current value checked in the menu. Esc /
 * outside click dismiss without committing and focus returns to
 * the trigger; Space/Enter/Down open it from the keyboard.
 */
@Composable
private fun FlinkDropdown(
    value: String, options: List<String>,
    label: String = "", onSelect: (Int) -> Unit,
) {
    val a11y = LocalUiAccessibility.current
    var expanded by remember { mutableStateOf(false) }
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
            Canvas(
                Modifier.size(16.dp).graphicsLayer { rotationZ = chevron },
            ) {
                val w = size.width; val h = size.height
                drawLine(
                    FlinkColors.Secondary,
                    Offset(w * 0.22f, h * 0.38f), Offset(w * 0.5f, h * 0.64f),
                    strokeWidth = 2f,
                )
                drawLine(
                    FlinkColors.Secondary,
                    Offset(w * 0.5f, h * 0.64f), Offset(w * 0.78f, h * 0.38f),
                    strokeWidth = 2f,
                )
            }
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = {
                expanded = false
                focusRequester.requestFocus()
            },
            modifier = Modifier.width(188.dp)
                .background(Color.White)
                .border(1.dp, FlinkColors.LineWrap, RoundedCornerShape(12.dp)),
            tonalElevation = 0.dp, shadowElevation = FlinkShadow.Elevation,
        ) {
            options.forEachIndexed { index, option ->
                val selected = option == value
                DropdownMenuItem(
                    text = {
                        // Selected = light-blue capsule inset
                        // from the menu edge, check on the
                        // RIGHT (Yi 2026-12-22) — never a
                        // full-row wash with the check on left.
                        Row(
                            Modifier.fillMaxWidth()
                                .clip(RoundedCornerShape(999.dp))
                                .background(
                                    if (selected) FlinkColors.SelectedBg
                                    else Color.Transparent,
                                )
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                option, style = FlinkType.Footer,
                                color = FlinkColors.Ink,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                if (selected) "✓" else "",
                                style = FlinkType.Footer, color = FlinkColors.Brand,
                                modifier = Modifier.width(20.dp),
                            )
                        }
                    },
                    onClick = {
                        expanded = false
                        focusRequester.requestFocus()
                        onSelect(index)
                    },
                    modifier = Modifier.padding(horizontal = 6.dp),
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
 * Tray left-click popup (Yi concept reference 2026-12-21): a compact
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
) {
    MaterialTheme(
        colorScheme = lightColorScheme(
            primary = FlinkColors.Brand,
            onPrimary = Color.White,
            background = Color.White,
            surface = Color.White,
            onBackground = FlinkColors.Ink,
            onSurface = FlinkColors.Ink,
        ),
        typography = flinkTypography(),
    ) {
        CompositionLocalProvider(LocalTextStyle provides FlinkType.Body) {
            Box(Modifier.fillMaxSize().padding(10.dp)) {
                Column(
                    Modifier.fillMaxSize().glassSurface(22, strong = true, floating = true),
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
                        BrandMark(30)
                        Spacer(Modifier.width(8.dp))
                        Text("FlinkVPN", style = FlinkType.Section, color = FlinkColors.Brand)
                        Spacer(Modifier.weight(1f))
                        Box(
                            Modifier.size(34.dp).clip(CircleShape)
                                .semantics {
                                    contentDescription = tr("系统设置", "Settings")
                                }
                                .clickable { onOpenSettings() },
                            contentAlignment = Alignment.Center,
                        ) {
                            Canvas(Modifier.size(20.dp)) {
                                val c = center
                                for (i in 0 until 8) {
                                    val a = i * Math.PI / 4
                                    drawLine(
                                        FlinkColors.Secondary,
                                        Offset(
                                            c.x + (size.minDimension * 0.30f * kotlin.math.cos(a)).toFloat(),
                                            c.y + (size.minDimension * 0.30f * kotlin.math.sin(a)).toFloat(),
                                        ),
                                        Offset(
                                            c.x + (size.minDimension * 0.46f * kotlin.math.cos(a)).toFloat(),
                                            c.y + (size.minDimension * 0.46f * kotlin.math.sin(a)).toFloat(),
                                        ),
                                        strokeWidth = 2.4f,
                                    )
                                }
                                drawCircle(
                                    FlinkColors.Secondary,
                                    size.minDimension * 0.30f, c,
                                    style = Stroke(width = 2.4f),
                                )
                                drawCircle(FlinkColors.Secondary, size.minDimension * 0.10f, c)
                            }
                        }
                        Box(
                            Modifier.size(34.dp).clip(CircleShape)
                                .semantics {
                                    contentDescription = tr("打开主窗口", "Open main window")
                                }
                                .clickable { onOpenMain() },
                            contentAlignment = Alignment.Center,
                        ) {
                            Canvas(Modifier.size(20.dp)) {
                                for (i in -1..1) {
                                    drawCircle(
                                        FlinkColors.Secondary, 2.2f,
                                        Offset(center.x + i * size.width * 0.30f, center.y),
                                    )
                                }
                            }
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
                                    Canvas(Modifier.size(38.dp)) {
                                        drawArc(
                                            Color.White, startAngle = -55f, sweepAngle = 290f,
                                            useCenter = false, style = Stroke(width = 5f),
                                        )
                                        drawLine(
                                            Color.White,
                                            start = Offset(size.width / 2, 2f),
                                            end = Offset(size.width / 2, size.height * 0.45f),
                                            strokeWidth = 5f,
                                        )
                                    }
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
                            Canvas(Modifier.size(22.dp)) {
                                val w = size.width; val h = size.height
                                val shield = Path().apply {
                                    moveTo(w * 0.5f, h * 0.06f)
                                    lineTo(w * 0.86f, h * 0.20f)
                                    lineTo(w * 0.86f, h * 0.52f)
                                    quadraticTo(w * 0.86f, h * 0.82f, w * 0.5f, h * 0.96f)
                                    quadraticTo(w * 0.14f, h * 0.82f, w * 0.14f, h * 0.52f)
                                    lineTo(w * 0.14f, h * 0.20f)
                                    close()
                                }
                                drawPath(
                                    shield, FlinkColors.ConnectedText,
                                    style = Stroke(width = 2.4f),
                                )
                                drawLine(
                                    FlinkColors.ConnectedText,
                                    Offset(w * 0.34f, h * 0.52f),
                                    Offset(w * 0.46f, h * 0.64f),
                                    strokeWidth = 2.6f,
                                )
                                drawLine(
                                    FlinkColors.ConnectedText,
                                    Offset(w * 0.46f, h * 0.64f),
                                    Offset(w * 0.68f, h * 0.38f),
                                    strokeWidth = 2.6f,
                                )
                            }
                            Spacer(Modifier.width(7.dp))
                        }
                        Text(
                            state.localizedLabel(), style = FlinkType.PageTitle,
                            color = stateColor(state), maxLines = 1,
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
                        Text("›", style = FlinkType.Section, color = FlinkColors.Secondary)
                    }
                    // Remaining data: real figures or honest empty state.
                    Spacer(Modifier.height(16.dp))
                    val subscription = account.subscription
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            tr("剩余流量", "Remaining data"),
                            style = FlinkType.Body, color = FlinkColors.Secondary,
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
                            Canvas(Modifier.size(18.dp)) {
                                val w = size.width; val h = size.height
                                drawRect(
                                    FlinkColors.BodyDark,
                                    topLeft = Offset(w * 0.08f, h * 0.14f),
                                    size = Size(w * 0.84f, h * 0.72f),
                                    style = Stroke(width = 2.2f),
                                )
                                drawLine(
                                    FlinkColors.BodyDark,
                                    Offset(w * 0.08f, h * 0.36f),
                                    Offset(w * 0.92f, h * 0.36f),
                                    strokeWidth = 2.2f,
                                )
                            }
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
                            Canvas(Modifier.size(18.dp)) {
                                val w = size.width; val h = size.height
                                drawLine(
                                    FlinkColors.BodyDark,
                                    Offset(w * 0.42f, h * 0.12f),
                                    Offset(w * 0.14f, h * 0.12f),
                                    strokeWidth = 2.2f,
                                )
                                drawLine(
                                    FlinkColors.BodyDark,
                                    Offset(w * 0.14f, h * 0.12f),
                                    Offset(w * 0.14f, h * 0.88f),
                                    strokeWidth = 2.2f,
                                )
                                drawLine(
                                    FlinkColors.BodyDark,
                                    Offset(w * 0.14f, h * 0.88f),
                                    Offset(w * 0.42f, h * 0.88f),
                                    strokeWidth = 2.2f,
                                )
                                drawLine(
                                    FlinkColors.BodyDark,
                                    Offset(w * 0.34f, h * 0.5f),
                                    Offset(w * 0.88f, h * 0.5f),
                                    strokeWidth = 2.2f,
                                )
                                drawLine(
                                    FlinkColors.BodyDark,
                                    Offset(w * 0.68f, h * 0.30f),
                                    Offset(w * 0.88f, h * 0.5f),
                                    strokeWidth = 2.2f,
                                )
                                drawLine(
                                    FlinkColors.BodyDark,
                                    Offset(w * 0.88f, h * 0.5f),
                                    Offset(w * 0.68f, h * 0.70f),
                                    strokeWidth = 2.2f,
                                )
                            }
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
