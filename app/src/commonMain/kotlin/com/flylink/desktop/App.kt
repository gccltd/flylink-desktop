package com.flylink.desktop

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.flylink.shared.core.ConnectionState
import com.flylink.shared.core.account.PlanState
import com.flylink.shared.core.account.PortalDestination
import com.flylink.shared.core.account.filterNodes
import com.flylink.shared.core.account.formatBytes
import com.flylink.shared.core.account.formatDateUtc
import com.flylink.shared.core.connectionFailureHint

/**
 * Windows desktop UI, concept V1.0 confirmed by Yi 2026-12-19
 * (FlinkVPN-Windows-Concept: 15 screens, brand blue #155CFF, white,
 * light-blue gradient, left nav 220dp, window 1120x744, auth form 400dp).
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
 * Concept illustrations (atlas/shield/mail) are loaded by the desktop
 * host from bundled resources and passed in as bitmaps; null falls back
 * to drawn placeholders (render tests, non-desktop hosts).
 */
object FlinkColors {
    val Brand = Color(0xFF155CFF)
    val Ink = Color(0xFF07152D)
    val Muted = Color(0xFF5B6B82)
    val AuxBg = Color(0xFFEDF4FF)
    val Border = Color(0xFFD8E4F5)
    val Connected = Color(0xFF0BB07B)
    val Danger = Color(0xFFE5484D)
    val DangerBg = Color(0xFFFDECEC)
}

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
 * host. Autostart and kill switch are deliberately absent: they are
 * not implemented yet and render as disabled switches with reasons,
 * never as page-only state pretending to work.
 */
data class UiSettings(
    val autoConnect: Boolean = false,
    val minimizeToTray: Boolean = true,
    val language: UiLanguage = UiLanguage.Zh,
)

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
}

/**
 * One system font for the whole client (Yi 2026-12-20: the package
 * showed many different fonts). Every Material text style and the
 * default local text style use the platform sans-serif — Segoe UI /
 * Microsoft YaHei UI on Windows, PingFang on macOS — with the
 * platform's own CJK fallback, instead of per-widget defaults
 * drifting between families. The Swing tray menu sets the same
 * system CJK family explicitly (see TrayMenu.kt).
 */
private fun systemTypography(): Typography {
    val base = Typography()
    fun TextStyle.system() = copy(fontFamily = FontFamily.SansSerif)
    return Typography(
        displayLarge = base.displayLarge.system(),
        displayMedium = base.displayMedium.system(),
        displaySmall = base.displaySmall.system(),
        headlineLarge = base.headlineLarge.system(),
        headlineMedium = base.headlineMedium.system(),
        headlineSmall = base.headlineSmall.system(),
        titleLarge = base.titleLarge.system(),
        titleMedium = base.titleMedium.system(),
        titleSmall = base.titleSmall.system(),
        bodyLarge = base.bodyLarge.system(),
        bodyMedium = base.bodyMedium.system(),
        bodySmall = base.bodySmall.system(),
        labelLarge = base.labelLarge.system(),
        labelMedium = base.labelMedium.system(),
        labelSmall = base.labelSmall.system(),
    )
}

@Composable
fun FlyLinkApp(
    state: ConnectionState = ConnectionState.Disconnected,
    note: String = tr("开发版：登录后可查看订阅与节点；引擎授权接入完成后开放连接。", "Dev build: sign in to view subscription and nodes; connection opens when engine authorization is ready."),
    buttonLabel: String = tr("连接", "Connect"),
    buttonEnabled: Boolean = false,
    onButtonClick: () -> Unit = {},
    initialScreen: Screen = Screen.Home,
    settings: UiSettings = UiSettings(),
    onSettingsChange: (UiSettings) -> Unit = {},
    onOpenExternal: (String) -> Unit = {},
    atlasArt: ImageBitmap? = null,
    shieldArt: ImageBitmap? = null,
    mailArt: ImageBitmap? = null,
    account: AccountUiState = AccountUiState(),
    onLogin: (email: String, password: String, remember: Boolean) -> Unit =
        { _, _, _ -> },
    onSubmitTotp: (String) -> Unit = {},
    onCancelTotp: () -> Unit = {},
    onLogout: () -> Unit = {},
    onRestore: () -> Unit = {},
    onSync: () -> Unit = {},
    onSelectNode: (String) -> Unit = {},
    onToggleFavorite: (String) -> Unit = {},
    onOpenPortal: (PortalDestination) -> Unit = {},
) {
    // Language follows the persisted setting; switching in Settings
    // recomposes every tr() call site.
    LanguageState.current = settings.language
    MaterialTheme(
        colorScheme = lightColorScheme(
            primary = FlinkColors.Brand,
            onPrimary = Color.White,
            background = Color.White,
            surface = Color.White,
            onBackground = FlinkColors.Ink,
            onSurface = FlinkColors.Ink,
        ),
        typography = systemTypography(),
    ) {
      CompositionLocalProvider(
        LocalTextStyle provides TextStyle(fontFamily = FontFamily.SansSerif),
      ) {
        var nav by remember { mutableStateOf(NavState(initialScreen)) }
        val draft = remember { AuthDraft() }
        // Node search/tab survive leaving and returning to the page.
        var nodeQuery by remember { mutableStateOf("") }
        var nodeTab by remember { mutableStateOf(0) }
        val navigate: (Screen) -> Unit = { nav = nav.navigate(it) }
        // Real login success leaves the auth screens for the page the
        // user came from; the draft (email) survives either way.
        LaunchedEffect(account.signedIn) {
            if (account.signedIn && nav.current.isAuth) nav = nav.back()
        }
        // Prefill the remembered account without wiping typed input.
        LaunchedEffect(account.rememberedEmail) {
            val remembered = account.rememberedEmail
            if (remembered != null && draft.email.isEmpty()) {
                draft.email = remembered
            }
        }
        Column(Modifier.fillMaxSize().background(Color.White)) {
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
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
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
                    onNavigate = navigate,
                    onBack = { nav = nav.back() },
                    onOpenExternal = onOpenExternal,
                    onLogin = onLogin,
                    onSubmitTotp = onSubmitTotp,
                    onCancelTotp = onCancelTotp,
                    onRestore = onRestore,
                    onOpenPortal = onOpenPortal,
                )
                else -> Row(Modifier.fillMaxSize()) {
                    SideNav(nav.current, account, navigate, onOpenExternal)
                    Box(Modifier.weight(1f).fillMaxHeight()) {
                        when (nav.current) {
                            Screen.Home -> HomeScreen(
                                state, note, buttonLabel, buttonEnabled,
                                onButtonClick, atlasArt, account, onSync, navigate,
                            )
                            Screen.Nodes -> NodesScreen(
                                query = nodeQuery, onQueryChange = { nodeQuery = it },
                                tab = nodeTab, onTabChange = { nodeTab = it },
                                account = account, onNavigate = navigate,
                                onSync = onSync, onSelectNode = onSelectNode,
                                onToggleFavorite = onToggleFavorite,
                            )
                            Screen.Account -> AccountScreen(
                                account = account, onNavigate = navigate,
                                onOpenExternal = onOpenExternal, onSync = onSync,
                                onLogout = onLogout, onOpenPortal = onOpenPortal,
                            )
                            Screen.Settings -> SettingsScreen(settings, onSettingsChange)
                            Screen.NoPlan -> NoPlanScreen(shieldArt, navigate, onOpenPortal)
                            else -> {}
                        }
                    }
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
    Box(
        Modifier.size(size.dp).clip(RoundedCornerShape(10.dp)).background(FlinkColors.Brand),
        contentAlignment = Alignment.Center,
    ) { Text("F", color = Color.White, fontSize = (size * 0.55).sp, fontWeight = FontWeight.Bold) }
}

@Composable
private fun LogoRow() {
    Row(verticalAlignment = Alignment.CenterVertically) {
        BrandMark(38); Spacer(Modifier.width(10.dp))
        Text("FlinkVPN", fontWeight = FontWeight.Bold, fontSize = 22.sp, color = FlinkColors.Brand)
    }
}

@Composable
private fun Card(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Column(
        modifier.clip(RoundedCornerShape(16.dp)).background(Color.White)
            .border(1.dp, FlinkColors.Border, RoundedCornerShape(16.dp)).padding(20.dp),
    ) { content() }
}

@Composable
private fun PrimaryButton(text: String, enabled: Boolean = true, onClick: () -> Unit) {
    Button(
        onClick = onClick, enabled = enabled,
        modifier = Modifier.fillMaxWidth().height(52.dp),
        shape = RoundedCornerShape(11.dp),
        colors = ButtonDefaults.buttonColors(containerColor = FlinkColors.Brand),
    ) { Text(text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold) }
}

@Composable
private fun HintText(text: String) {
    if (text.isNotEmpty()) {
        Text(text, color = FlinkColors.Muted, fontSize = 13.sp, modifier = Modifier.padding(top = 10.dp))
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
        Text(text, color = FlinkColors.Danger, fontSize = 13.sp, lineHeight = 18.sp)
    }
}

@Composable
private fun PortalButton(text: String, onClick: () -> Unit) {
    Spacer(Modifier.height(12.dp))
    OutlinedButton(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().height(48.dp),
        shape = RoundedCornerShape(11.dp),
    ) { Text(text, fontSize = 15.sp) }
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
    onNavigate: (Screen) -> Unit,
    onBack: () -> Unit,
    onOpenExternal: (String) -> Unit,
    onLogin: (String, String, Boolean) -> Unit,
    onSubmitTotp: (String) -> Unit,
    onCancelTotp: () -> Unit,
    onRestore: () -> Unit,
    onOpenPortal: (PortalDestination) -> Unit,
) {
    Row(Modifier.fillMaxSize()) {
        Box(
            Modifier.weight(1.02f).fillMaxHeight()
                .background(Brush.verticalGradient(listOf(Color(0xFFF7FAFF), Color(0xFFE7F0FF)))),
        ) {
            Column(Modifier.fillMaxSize().padding(36.dp)) {
                LogoRow()
                Spacer(Modifier.height(44.dp))
                Text(tr("安全连接，隐私优先。", "Secure connection, privacy first."), fontSize = 34.sp, fontWeight = FontWeight.Bold)
                Text(
                    tr("登录后即可查看真实套餐、同步并选择节点。", "Sign in to see your real plan, sync and pick a node."),
                    color = FlinkColors.Muted, modifier = Modifier.padding(top = 10.dp),
                )
                Spacer(Modifier.weight(1f))
                ArtOrFallback(
                    if (screen == Screen.Register || screen == Screen.VerifyEmail) mailArt ?: shieldArt else shieldArt,
                    Modifier.fillMaxWidth().height(330.dp).clip(RoundedCornerShape(18.dp)),
                )
                Spacer(Modifier.weight(1f))
            }
        }
        Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.Center) {
            Column(Modifier.width(400.dp).padding(horizontal = 12.dp).verticalScroll(rememberScrollState())) {
                // Never a dead end: back to the page the user came from,
                // with its state (and this form's draft) preserved.
                TextButton(onClick = onBack, modifier = Modifier.padding(bottom = 6.dp)) {
                    Text(tr("‹ 返回上一页", "‹ Back"), fontSize = 15.sp)
                }
                when (screen) {
                    Screen.Login -> LoginForm(
                        draft, account, onNavigate, onLogin, onSubmitTotp,
                        onCancelTotp, onRestore, onOpenPortal,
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
                    Text("  |  ", color = FlinkColors.Muted, fontSize = 12.sp)
                    FooterLink(tr("服务条款", "Terms of Service")) { onOpenExternal(FlinkLinks.Terms) }
                    Text("  |  ", color = FlinkColors.Muted, fontSize = 12.sp)
                    FooterLink(tr("隐私政策", "Privacy Policy")) { onOpenExternal(FlinkLinks.Privacy) }
                }
            }
        }
    }
}

@Composable
private fun FooterLink(text: String, onClick: () -> Unit) {
    Text(
        text, color = FlinkColors.Muted, fontSize = 12.sp,
        modifier = Modifier.clickable { onClick() }.padding(vertical = 4.dp),
    )
}

@Composable
private fun FieldLabel(text: String) {
    Text(text, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(bottom = 8.dp))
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
) {
    var hint by remember { mutableStateOf("") }
    // Isolated mode signs in with the backend's iso-login test
    // username (not an email, never a production account).
    val isolated = account.isolatedMode
    Text(tr("欢迎回来", "Welcome back"), fontSize = 32.sp, fontWeight = FontWeight.Bold)
    Text(
        if (isolated) {
            tr("使用隔离测试账号登录（用户名 + 密码，非生产账号）", "Sign in with the isolated test account (username + password, not production)")
        } else {
            tr("使用邮箱和密码登录 FlinkVPN", "Sign in to FlinkVPN with email and password")
        },
        color = FlinkColors.Muted,
        modifier = Modifier.padding(top = 8.dp, bottom = 26.dp),
    )
    account.error?.let { ErrorBanner(it, Modifier.padding(bottom = 12.dp)) }
    account.notice?.let {
        Text(it, color = FlinkColors.Muted, fontSize = 13.sp, modifier = Modifier.padding(bottom = 12.dp))
    }
    if (account.phase == AccountPhase.TOTP_REQUIRED) {
        // Real second factor: the code goes to Cognito, never stored.
        Text(
            tr("该账号已开启动态验证码，请输入验证器中的 6 位验证码。", "This account has two-factor authentication. Enter the 6-digit code from your authenticator."),
            color = FlinkColors.Muted, modifier = Modifier.padding(bottom = 18.dp),
        )
        FieldLabel(tr("动态验证码", "Two-factor code"))
        OutlinedTextField(
            draft.totpCode,
            { if (it.length <= 6 && it.all(Char::isDigit)) draft.totpCode = it },
            placeholder = { Text(tr("6 位验证码", "6-digit code")) }, singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(20.dp))
        PrimaryButton(tr("验证并登录", "Verify and sign in"), enabled = draft.totpCode.length == 6) {
            val submitted = draft.totpCode
            draft.totpCode = ""
            onSubmitTotp(submitted)
        }
        TextButton(onClick = onCancelTotp) { Text(tr("取消，返回登录", "Cancel, back to sign in")) }
        return
    }
    if (account.phase == AccountPhase.RESTORING) {
        Text(
            tr("正在恢复登录状态…", "Restoring sign-in…"),
            color = FlinkColors.Muted, modifier = Modifier.padding(bottom = 14.dp),
        )
    }
    FieldLabel(if (isolated) tr("隔离用户名", "Isolated username") else tr("电子邮箱", "Email"))
    OutlinedTextField(
        draft.email, { draft.email = it },
        placeholder = {
            Text(if (isolated) tr("请输入隔离用户名", "Enter isolated username") else tr("请输入邮箱地址", "Enter email address"))
        },
        singleLine = true, modifier = Modifier.fillMaxWidth(),
    )
    Spacer(Modifier.height(18.dp))
    FieldLabel(tr("密码", "Password"))
    OutlinedTextField(
        draft.password, { draft.password = it }, placeholder = { Text(tr("请输入密码", "Enter password")) }, singleLine = true,
        visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(),
    )
    if (isolated) {
        // Iso token lives ~1h with no refresh token: nothing is
        // remembered, and there is no password reset to offer.
        Text(
            tr("隔离登录有效期约 1 小时，不保存登录状态；", "Isolated sign-in lasts about 1 hour and is not remembered; ") +
                tr("重启客户端或到期后需重新登录。不保存密码。", "sign in again after restart or expiry. Password is never saved."),
            color = FlinkColors.Muted, fontSize = 12.sp,
            modifier = Modifier.padding(top = 12.dp, bottom = 14.dp),
        )
    } else {
        Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Checkbox(draft.rememberMe, { draft.rememberMe = it }); Text(tr("记住登录", "Remember me"), fontSize = 14.sp)
            Spacer(Modifier.weight(1f))
            TextButton(onClick = { onNavigate(Screen.ResetPassword) }) { Text(tr("忘记密码？", "Forgot password?")) }
        }
        Text(
            if (account.persistentSessionAvailable) {
                tr("登录状态由", "Sign-in protected by ") + account.secureStoreLabel + tr("保护，不保存密码。", ". Password is never saved.")
            } else {
                tr("当前系统安全存储接入中，重启后需重新登录；不保存密码。", "Secure storage is not available on this system yet; sign in again after restart. Password is never saved.")
            },
            color = FlinkColors.Muted, fontSize = 12.sp,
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
            TextButton(onClick = onRestore) { Text(tr("恢复登录", "Restore sign-in")) }
        }
        PortalButton(tr("在用户中心登录", "Sign in in the user center")) {
            onOpenPortal(PortalDestination.LOGIN_HELP)
        }
        Row(Modifier.fillMaxWidth().padding(top = 18.dp), horizontalArrangement = Arrangement.Center) {
            Text(tr("还没有账户？", "No account yet?"), color = FlinkColors.Muted)
            Text(tr("  立即注册", "  Register now"), color = FlinkColors.Brand, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.clickable { onNavigate(Screen.Register) })
        }
    }
}

@Composable
private fun RegisterForm(
    draft: AuthDraft, onNavigate: (Screen) -> Unit,
    onOpenExternal: (String) -> Unit, onOpenPortal: (PortalDestination) -> Unit,
) {
    var hint by remember { mutableStateOf("") }
    Text(tr("创建账户", "Create account"), fontSize = 32.sp, fontWeight = FontWeight.Bold)
    Text(tr("填写信息 → 验证邮箱 → 注册完成", "Details → Verify email → Done"), color = FlinkColors.Muted, modifier = Modifier.padding(top = 8.dp, bottom = 26.dp))
    FieldLabel(tr("电子邮箱", "Email"))
    OutlinedTextField(draft.email, { draft.email = it }, placeholder = { Text(tr("请输入邮箱地址", "Enter email address")) }, singleLine = true, modifier = Modifier.fillMaxWidth())
    Spacer(Modifier.height(18.dp))
    FieldLabel(tr("设置密码", "Set password"))
    OutlinedTextField(
        draft.password, { draft.password = it }, placeholder = { Text(tr("请设置密码", "Set a password")) }, singleLine = true,
        visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(),
    )
    Spacer(Modifier.height(18.dp))
    FieldLabel(tr("确认密码", "Confirm password"))
    OutlinedTextField(
        draft.confirmPassword, { draft.confirmPassword = it }, placeholder = { Text(tr("请再次输入密码", "Enter password again")) }, singleLine = true,
        visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(),
    )
    Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Checkbox(draft.agreeTerms, { draft.agreeTerms = it })
        Text(tr("我已阅读并同意", "I have read and agree to "), fontSize = 13.sp)
        Text(tr("《服务条款》", "Terms of Service"), color = FlinkColors.Brand, fontSize = 13.sp,
            modifier = Modifier.clickable { onOpenExternal(FlinkLinks.Terms) })
        Text(tr("和", " and "), fontSize = 13.sp)
        Text(tr("《隐私政策》", "Privacy Policy"), color = FlinkColors.Brand, fontSize = 13.sp,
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
        Text(tr("已有账户？", "Already have an account?"), color = FlinkColors.Muted)
        Text(tr("  直接登录", "  Sign in"), color = FlinkColors.Brand, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.clickable { onNavigate(Screen.Login) })
    }
}

@Composable
private fun VerifyForm(
    draft: AuthDraft, onNavigate: (Screen) -> Unit,
    onOpenPortal: (PortalDestination) -> Unit,
) {
    var hint by remember { mutableStateOf("") }
    Text(tr("验证邮箱", "Verify email"), fontSize = 32.sp, fontWeight = FontWeight.Bold)
    // Honest: no code has been sent by this build, so do not claim one was.
    Text(
        tr("邮箱验证在用户中心注册时完成，客户端不发送也不校验验证码。", "Email verification happens during user-center registration; this client neither sends nor checks codes."),
        color = FlinkColors.Muted, modifier = Modifier.padding(top = 8.dp, bottom = 26.dp),
    )
    FieldLabel(tr("验证码", "Verification code"))
    OutlinedTextField(
        draft.verifyCode, { if (it.length <= 6 && it.all(Char::isDigit)) draft.verifyCode = it },
        placeholder = { Text(tr("6 位验证码", "6-digit code")) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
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
        }) { Text(tr("重新发送验证码", "Resend code")) }
        Spacer(Modifier.weight(1f))
        TextButton(onClick = { onNavigate(Screen.Register) }) { Text(tr("返回修改邮箱", "Back to edit email")) }
    }
}

@Composable
private fun ResetForm(
    draft: AuthDraft, onNavigate: (Screen) -> Unit,
    onOpenPortal: (PortalDestination) -> Unit,
) {
    var hint by remember { mutableStateOf("") }
    Text(tr("重置密码", "Reset password"), fontSize = 32.sp, fontWeight = FontWeight.Bold)
    Text(tr("输入注册邮箱，我们发送重置链接", "Enter your registered email for a reset link"), color = FlinkColors.Muted, modifier = Modifier.padding(top = 8.dp, bottom = 26.dp))
    FieldLabel(tr("电子邮箱", "Email"))
    OutlinedTextField(draft.email, { draft.email = it }, placeholder = { Text(tr("请输入邮箱地址", "Enter email address")) }, singleLine = true, modifier = Modifier.fillMaxWidth())
    Spacer(Modifier.height(20.dp))
    PrimaryButton(tr("发送重置链接", "Send reset link")) {
        // Only a real backend result may claim success; reset runs
        // in the user center, so say so and stay on this page.
        hint = if (!emailLooksValid(draft.email)) {
            tr("请先填写正确的邮箱地址。", "Enter a valid email address first.")
        } else {
            tr("客户端不会发送重置链接，密码也没有被重置。请在用户中心重置密码后登录。", "This client sends no reset link and your password was not reset. Reset it in the user center, then sign in.")
        }
    }
    HintText(hint)
    PortalButton(tr("在用户中心重置密码", "Reset password in the user center")) { onOpenPortal(PortalDestination.LOGIN_HELP) }
    TextButton(onClick = { onNavigate(Screen.Login) }) {
        Text(tr("返回登录", "Back to sign in"))
    }
}

// ---------- main shell ----------

@Composable
private fun SideNav(
    current: Screen, account: AccountUiState,
    onNavigate: (Screen) -> Unit, onOpenExternal: (String) -> Unit,
) {
    Column(
        Modifier.width(220.dp).fillMaxHeight().background(Color.White)
            .border(1.dp, FlinkColors.Border).padding(20.dp),
    ) {
        LogoRow()
        Spacer(Modifier.height(36.dp))
        NavItem(NavIcon.Home, tr("连接首页", "Home"), current == Screen.Home) { onNavigate(Screen.Home) }
        NavItem(NavIcon.Nodes, tr("节点选择", "Nodes"), current == Screen.Nodes) { onNavigate(Screen.Nodes) }
        NavItem(NavIcon.Account, tr("账户中心", "Account"), current == Screen.Account) { onNavigate(Screen.Account) }
        NavItem(NavIcon.Settings, tr("系统设置", "Settings"), current == Screen.Settings) { onNavigate(Screen.Settings) }
        Spacer(Modifier.weight(1f))
        Text(
            tr("帮助中心", "Help center"), color = FlinkColors.Muted, fontSize = 14.sp,
            modifier = Modifier.clickable { onOpenExternal(FlinkLinks.Help) }
                .padding(vertical = 6.dp),
        )
        Spacer(Modifier.height(10.dp))
        Box(Modifier.fillMaxWidth().height(1.dp).background(FlinkColors.Border))
        Spacer(Modifier.height(16.dp))
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                .clickable {
                    onNavigate(if (account.signedIn) Screen.Account else Screen.Login)
                }.padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier.size(38.dp).clip(CircleShape).background(FlinkColors.AuxBg),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    if (account.signedIn) {
                        (account.email?.firstOrNull()?.uppercase() ?: "F")
                    } else {
                        "F"
                    },
                    color = FlinkColors.Brand, fontWeight = FontWeight.Bold,
                )
            }
            Spacer(Modifier.width(10.dp))
            Column {
                Text(
                    when {
                        account.signedIn -> account.email ?: tr("已登录", "Signed in")
                        account.phase == AccountPhase.RESTORING -> tr("正在恢复登录…", "Restoring sign-in…")
                        else -> tr("未登录", "Not signed in")
                    },
                    fontWeight = FontWeight.SemiBold, fontSize = 14.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Text(
                    if (account.signedIn) tr("个人账户", "Personal account") else tr("点击登录 · 个人账户", "Sign in · Personal account"),
                    color = FlinkColors.Muted, fontSize = 12.sp,
                )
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
    Row(
        Modifier.fillMaxWidth().padding(bottom = 8.dp).clip(RoundedCornerShape(10.dp))
            .background(if (selected) FlinkColors.AuxBg else Color.Transparent)
            .clickable { onClick() }.padding(horizontal = 14.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        NavIconGlyph(icon, if (selected) FlinkColors.Brand else FlinkColors.Muted)
        Spacer(Modifier.width(12.dp))
        Text(label, color = if (selected) FlinkColors.Brand else FlinkColors.Ink,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal, fontSize = 16.sp)
    }
}

@Composable
private fun HomeScreen(
    state: ConnectionState, note: String, buttonLabel: String,
    buttonEnabled: Boolean, onButtonClick: () -> Unit,
    atlasArt: ImageBitmap?, account: AccountUiState,
    onSync: () -> Unit, onNavigate: (Screen) -> Unit,
) {
    var syncHint by remember { mutableStateOf("") }
    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color.White, Color(0xFFEFF5FF))))) {
        if (atlasArt != null) {
            Image(
                atlasArt, contentDescription = null,
                modifier = Modifier.fillMaxWidth().height(430.dp).align(Alignment.Center),
                contentScale = ContentScale.Crop,
            )
        }
        Column(Modifier.fillMaxSize().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(tr("连接首页", "Home"), fontSize = 28.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.weight(1f))
                // Real sync when signed in; honest explanation otherwise.
                Text(
                    if (account.syncing) tr("同步中…", "Syncing…") else tr("同步订阅", "Sync subscription"),
                    color = FlinkColors.Muted,
                    modifier = Modifier.clickable(enabled = !account.syncing) {
                        if (account.signedIn) {
                            syncHint = ""
                            onSync()
                        } else {
                            syncHint = tr("请先登录，登录后可同步真实订阅与节点。", "Sign in first to sync your real subscription and nodes.")
                        }
                    }.padding(vertical = 6.dp),
                )
            }
            if (syncHint.isNotEmpty()) {
                Text(
                    syncHint, color = FlinkColors.Muted, fontSize = 13.sp,
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                    textAlign = TextAlign.End,
                )
            }
            account.error?.let { ErrorBanner(it, Modifier.padding(top = 6.dp)) }
            account.notice?.let {
                Text(
                    it, color = FlinkColors.Muted, fontSize = 13.sp,
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                )
            }
            Spacer(Modifier.height(26.dp))
            Text(state.localizedLabel(), fontSize = 32.sp, fontWeight = FontWeight.Bold, color = stateColor(state), maxLines = 1)
            Text(
                when (state) {
                    ConnectionState.Connected -> tr("连接已由引擎确认", "Connection confirmed by the engine")
                    ConnectionState.Connecting -> tr("正在连接，请稍候", "Connecting, please wait")
                    ConnectionState.Disconnecting -> tr("正在断开，恢复网络", "Disconnecting, restoring network")
                    is ConnectionState.Failed -> connectionFailureHint(state.reason)
                    ConnectionState.Disconnected -> tr("点击电源按钮开始连接", "Tap the power button to connect")
                },
                color = FlinkColors.Muted, fontSize = 13.sp, lineHeight = 18.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 6.dp).width(560.dp),
            )
            Spacer(Modifier.weight(1f))
            // Central power button: colour follows the engine receipt only.
            Box(
                Modifier.size(196.dp).clip(CircleShape).background(Color(0xFFDCEBFF)),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier.size(168.dp).clip(CircleShape)
                        .background(
                            Brush.verticalGradient(
                                when (state) {
                                    ConnectionState.Connected -> listOf(Color(0xFF18C98B), FlinkColors.Connected)
                                    is ConnectionState.Failed -> listOf(Color(0xFFF26D6D), FlinkColors.Danger)
                                    else -> listOf(Color(0xFF4D84FF), FlinkColors.Brand)
                                },
                            ),
                        )
                        .clickable(enabled = buttonEnabled) { onButtonClick() },
                    contentAlignment = Alignment.Center,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Canvas(Modifier.size(54.dp)) {
                            drawArc(
                                Color.White, startAngle = -55f, sweepAngle = 290f,
                                useCenter = false, style = Stroke(width = 7f),
                            )
                            drawLine(
                                Color.White,
                                start = androidx.compose.ui.geometry.Offset(size.width / 2, 2f),
                                end = androidx.compose.ui.geometry.Offset(size.width / 2, size.height * 0.45f),
                                strokeWidth = 7f,
                            )
                        }
                        Spacer(Modifier.height(6.dp))
                        Text(buttonLabel, color = Color.White, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
            Text(note, color = FlinkColors.Muted, fontSize = 13.sp, lineHeight = 18.sp, textAlign = TextAlign.Center, modifier = Modifier.width(560.dp))
            Spacer(Modifier.weight(1f))
            Card(Modifier.width(520.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        val selectedNode = account.nodes.firstOrNull {
                            it.id == account.nodePrefs?.selectedNodeId
                        }
                        Text(
                            selectedNode?.name ?: tr("未选择节点", "No node selected"),
                            fontWeight = FontWeight.SemiBold, fontSize = 17.sp,
                        )
                        Text(
                            when {
                                selectedNode != null ->
                                    selectedNode.protocol + tr(" · 已选择（连接仍由引擎确认）", " · Selected (engine confirms connection)")
                                account.signedIn -> tr("在节点页选择节点", "Pick a node on the Nodes page")
                                else -> tr("登录并同步订阅后选择节点", "Sign in and sync to pick a node")
                            },
                            color = FlinkColors.Muted, fontSize = 12.sp,
                        )
                    }
                    Text(tr("切换节点  ›", "Switch node  ›"), color = FlinkColors.Brand,
                        modifier = Modifier.clickable { onNavigate(Screen.Nodes) }.padding(vertical = 6.dp))
                }
            }
            Spacer(Modifier.height(14.dp))
            Card(Modifier.fillMaxWidth()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        val subscription = account.subscription
                        Text(tr("套餐", "Plan"), fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
                        Text(
                            when {
                                !account.signedIn ->
                                    tr("登录后显示剩余流量与到期时间", "Sign in to see remaining data and expiry")
                                subscription == null -> tr("正在同步订阅信息…", "Syncing subscription…")
                                subscription.state == PlanState.NONE ->
                                    tr("暂无套餐，在用户中心开通后同步", "No plan yet. Get one in the user center, then sync")
                                subscription.unlimited ->
                                    "${subscription.planLabel ?: tr("套餐", "Plan")} · " +
                                        subscription.state.localizedLabel() + tr(" · 不限量", " · Unlimited")
                                else ->
                                    "${subscription.planLabel ?: tr("套餐", "Plan")} · " +
                                        subscription.state.localizedLabel() + tr(" · 剩余 ", " · Remaining ") +
                                        formatBytes(subscription.remainingBytes)
                            },
                            color = FlinkColors.Muted, fontSize = 12.sp,
                        )
                    }
                    OutlinedButton(onClick = { onNavigate(Screen.Account) }) { Text(tr("管理套餐  ›", "Manage plan  ›")) }
                }
            }
        }
    }
}

private fun stateColor(state: ConnectionState): Color = when (state) {
    ConnectionState.Connected -> FlinkColors.Connected
    is ConnectionState.Failed -> FlinkColors.Danger
    else -> FlinkColors.Ink
}

@Composable
private fun PageTitle(title: String) {
    Text(title, fontSize = 28.sp, fontWeight = FontWeight.Bold)
}

@Composable
private fun NodesScreen(
    query: String, onQueryChange: (String) -> Unit,
    tab: Int, onTabChange: (Int) -> Unit,
    account: AccountUiState,
    onNavigate: (Screen) -> Unit,
    onSync: () -> Unit,
    onSelectNode: (String) -> Unit,
    onToggleFavorite: (String) -> Unit,
) {
    var syncHint by remember { mutableStateOf("") }
    Column(Modifier.fillMaxSize().padding(32.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            PageTitle(tr("节点选择", "Nodes"))
            if (account.signedIn) {
                Spacer(Modifier.width(12.dp))
                Text(tr("共 ", "") + account.nodes.size + tr(" 个", " nodes"), color = FlinkColors.Muted, fontSize = 13.sp)
            }
            Spacer(Modifier.weight(1f))
            Text(
                if (account.syncing) tr("同步中…", "Syncing…") else tr("同步订阅", "Sync subscription"),
                color = FlinkColors.Muted,
                modifier = Modifier.clickable(enabled = !account.syncing) {
                    if (account.signedIn) {
                        syncHint = ""
                        onSync()
                    } else {
                        syncHint = tr("请先登录，登录后可同步真实订阅与节点。", "Sign in first to sync your real subscription and nodes.")
                    }
                }.padding(vertical = 6.dp),
            )
        }
        HintText(syncHint)
        account.error?.let { ErrorBanner(it, Modifier.padding(top = 8.dp)) }
        account.notice?.let {
            Text(it, color = FlinkColors.Muted, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp))
        }
        Spacer(Modifier.height(20.dp))
        OutlinedTextField(query, onQueryChange, placeholder = { Text(tr("搜索节点或地区", "Search nodes or regions")) }, singleLine = true, modifier = Modifier.fillMaxWidth())
        Spacer(Modifier.height(16.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(tr("全部节点", "All nodes"), tr("我的收藏", "Favorites"), tr("最近使用", "Recent")).forEachIndexed { i, label ->
                Box(
                    Modifier.clip(RoundedCornerShape(9.dp))
                        .background(if (tab == i) FlinkColors.Brand else FlinkColors.AuxBg)
                        .clickable { onTabChange(i) }.padding(horizontal = 18.dp, vertical = 10.dp),
                ) { Text(label, color = if (tab == i) Color.White else FlinkColors.Ink, fontSize = 14.sp) }
            }
            Spacer(Modifier.weight(1f))
            Text(tr("默认排序", "Default order"), color = FlinkColors.Muted, fontSize = 14.sp)
        }
        Spacer(Modifier.height(20.dp))
        if (!account.signedIn) {
            Card(Modifier.fillMaxWidth()) {
                Text(
                    if (account.phase == AccountPhase.RESTORING) {
                        tr("正在恢复登录状态…", "Restoring sign-in…")
                    } else {
                        tr("暂无节点", "No nodes")
                    },
                    fontWeight = FontWeight.SemiBold, fontSize = 17.sp,
                )
                Text(
                    tr("登录并同步订阅后，这里显示你的真实节点、协议与可用状态。选择节点后用「选择」确认。", "After signing in and syncing, your real nodes, protocols and availability appear here. Confirm with Select."),
                    color = FlinkColors.Muted, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp, bottom = 14.dp),
                )
                OutlinedButton(onClick = { onNavigate(Screen.Login) }) { Text(tr("去登录", "Sign in")) }
            }
            return@Column
        }
        if (account.nodes.isEmpty()) {
            Card(Modifier.fillMaxWidth()) {
                Text(tr("暂无节点", "No nodes"), fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
                Text(
                    if (account.syncing) {
                        tr("正在同步节点…", "Syncing nodes…")
                    } else {
                        tr("确认已有生效套餐后点「同步订阅」；仍为空请到用户中心查看订阅状态。", "If you have an active plan, tap Sync subscription; if still empty, check your subscription in the user center.")
                    },
                    color = FlinkColors.Muted, fontSize = 13.sp,
                    modifier = Modifier.padding(top = 6.dp, bottom = 14.dp),
                )
                OutlinedButton(onClick = onSync, enabled = !account.syncing) {
                    Text(if (account.syncing) tr("同步中…", "Syncing…") else tr("同步节点", "Sync nodes"))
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
        val visible = filterNodes(tabNodes, query)
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (visible.isEmpty()) {
                Card(Modifier.fillMaxWidth()) {
                    Text(
                        when {
                            query.isNotBlank() -> tr("没有匹配「", "No nodes match \"") + query + tr("」的节点。", "\".")
                            tab == 1 -> tr("暂无收藏节点。点节点旁的 ☆ 收藏。", "No favorite nodes yet. Tap ☆ next to a node.")
                            tab == 2 -> tr("暂无最近使用节点。选择节点后会记在这里。", "No recently used nodes yet.")
                            else -> tr("暂无节点。", "No nodes.")
                        },
                        color = FlinkColors.Muted, fontSize = 13.sp,
                    )
                }
            }
            visible.forEach { node ->
                val selected = prefs?.selectedNodeId == node.id
                val favorite = prefs != null && node.id in prefs.favoriteIds
                Card(Modifier.fillMaxWidth()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                (if (selected) "● " else "") + node.name,
                                fontWeight = FontWeight.SemiBold, fontSize = 15.sp,
                            )
                            Text(
                                when {
                                    node.info -> tr("服务通知，不可选择", "Service notice, not selectable")
                                    !node.supported -> node.protocol + tr(" · 当前版本不支持", " · Not supported in this version")
                                    selected -> node.protocol + tr(" · 已选择", " · Selected")
                                    else -> node.protocol
                                },
                                color = FlinkColors.Muted, fontSize = 12.sp,
                                modifier = Modifier.padding(top = 3.dp),
                            )
                        }
                        TextButton(
                            onClick = { onToggleFavorite(node.id) },
                            enabled = node.selectable,
                        ) { Text(if (favorite) "★" else "☆", fontSize = 17.sp) }
                        OutlinedButton(
                            onClick = { onSelectNode(node.id) },
                            enabled = node.selectable && !selected,
                        ) { Text(if (selected) tr("已选择", "Selected") else tr("选择", "Select")) }
                    }
                }
            }
        }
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
) {
    Column(Modifier.fillMaxSize().padding(32.dp).verticalScroll(rememberScrollState())) {
        PageTitle(tr("账户中心", "Account"))
        account.error?.let { ErrorBanner(it, Modifier.padding(top = 10.dp)) }
        account.notice?.let {
            Text(it, color = FlinkColors.Muted, fontSize = 13.sp, modifier = Modifier.padding(top = 10.dp))
        }
        Spacer(Modifier.height(20.dp))
        if (account.signedIn) {
            Card(Modifier.fillMaxWidth()) {
                Text(account.email ?: tr("已登录", "Signed in"), fontWeight = FontWeight.SemiBold, fontSize = 18.sp)
                Text(
                    if (account.persistentSessionAvailable) {
                        tr("登录状态由", "Sign-in protected by ") + account.secureStoreLabel + tr("保护，不保存密码。", ". Password is never saved.")
                    } else {
                        tr("当前为仅本次运行登录，重启后需重新登录。", "Signed in for this run only; sign in again after restart.")
                    },
                    color = FlinkColors.Muted, fontSize = 13.sp,
                    modifier = Modifier.padding(top = 6.dp),
                )
                account.lastSyncEpochMs?.let {
                    Text(
                        tr("上次同步：", "Last sync: ") + formatDateUtc(it),
                        color = FlinkColors.Muted, fontSize = 12.sp,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
                Spacer(Modifier.height(14.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(onClick = onSync, enabled = !account.syncing) {
                        Text(if (account.syncing) tr("同步中…", "Syncing…") else tr("手动同步", "Sync now"))
                    }
                    OutlinedButton(onClick = onLogout) { Text(tr("退出登录", "Sign out")) }
                }
            }
            Spacer(Modifier.height(14.dp))
            Card(Modifier.fillMaxWidth()) {
                SubscriptionSection(account.subscription)
            }
            Spacer(Modifier.height(14.dp))
            Card(Modifier.fillMaxWidth()) {
                PortalSection(onOpenPortal)
            }
        } else {
            Card(Modifier.fillMaxWidth()) {
                Text(
                    if (account.phase == AccountPhase.RESTORING) {
                        tr("正在恢复登录状态…", "Restoring sign-in…")
                    } else {
                        tr("未登录", "Not signed in")
                    },
                    fontWeight = FontWeight.SemiBold, fontSize = 18.sp,
                )
                Text(
                    tr("登录后显示账户信息、当前套餐、剩余流量与到期日期。套餐购买、Coins 充值、订单与账户安全在用户中心完成。", "Sign in to see account info, current plan, remaining data and expiry. Purchases, Coins top-up, orders and account security are in the user center."),
                    color = FlinkColors.Muted, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp, bottom = 14.dp),
                )
                Box(Modifier.width(260.dp)) { PrimaryButton(tr("登录", "Sign in")) { onNavigate(Screen.Login) } }
                if (account.logoutCleanupPending) {
                    Spacer(Modifier.height(10.dp))
                    OutlinedButton(onClick = onLogout) {
                        Text(tr("重试退出（清除本机登录状态）", "Retry sign-out (clear local sign-in)"))
                    }
                }
            }
        }
        Spacer(Modifier.height(14.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            // Bound entries: these open the real user center, where
            // wallet/orders/security actually live today.
            Card(Modifier.weight(1f).clickable { onOpenPortal(PortalDestination.RECHARGE) }) {
                Text(tr("Coins 钱包", "Coins wallet"), fontWeight = FontWeight.SemiBold)
                Text(tr("在用户中心打开", "Open in user center"), color = FlinkColors.Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
            }
            Card(Modifier.weight(1f).clickable { onOpenPortal(PortalDestination.ORDERS) }) {
                Text(tr("我的订单", "My orders"), fontWeight = FontWeight.SemiBold)
                Text(tr("在用户中心打开", "Open in user center"), color = FlinkColors.Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
            }
            Card(Modifier.weight(1f).clickable { onOpenPortal(PortalDestination.LOGIN_HELP) }) {
                Text(tr("账户安全", "Account security"), fontWeight = FontWeight.SemiBold)
                Text(tr("在用户中心打开", "Open in user center"), color = FlinkColors.Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
            }
        }
    }
}

@Composable
private fun SettingsScreen(settings: UiSettings, onSettingsChange: (UiSettings) -> Unit) {
    var updateHint by remember { mutableStateOf("") }
    Column(Modifier.fillMaxSize().padding(32.dp).verticalScroll(rememberScrollState())) {
        PageTitle(tr("系统设置", "Settings"))
        Text(
            tr("开关修改后自动保存到本机，重启客户端仍然生效。", "Changes save automatically on this device and survive restarts."),
            color = FlinkColors.Muted, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp),
        )
        Spacer(Modifier.height(20.dp))
        Card(Modifier.fillMaxWidth()) {
            Text(tr("启动与托盘", "Startup & tray"), fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
            DisabledSettingRow(tr("开机启动", "Launch at startup"), tr("正式安装包开放，当前开发版不可用", "Available in the release package; not in this dev build"))
            SettingRow(
                tr("启动后自动连接", "Auto-connect at launch"), tr("启动时自动联系引擎确认连接状态，不模拟已连接", "Contacts the engine at launch to confirm state; never fakes connected"),
                settings.autoConnect,
            ) { onSettingsChange(settings.copy(autoConnect = it)) }
            SettingRow(
                tr("关闭窗口时最小化到托盘", "Minimize to tray on close"), tr("关闭后保留在托盘，连接状态不丢失；关掉则关闭窗口直接退出", "Keeps running in the tray with connection intact; off means close exits"),
                settings.minimizeToTray,
            ) { onSettingsChange(settings.copy(minimizeToTray = it)) }
        }
        Spacer(Modifier.height(14.dp))
        Card(Modifier.fillMaxWidth()) {
            Text(tr("网络", "Network"), fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
            DisabledSettingRow(tr("断网保护（Kill Switch）", "Kill Switch"), tr("底层 WFP 验证完成后再开放，当前保持关闭", "Opens after WFP verification; currently off"))
        }
        Spacer(Modifier.height(14.dp))
        Card(Modifier.fillMaxWidth()) {
            Text(tr("语言与外观", "Language & appearance"), fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
            Row(
                Modifier.fillMaxWidth().padding(top = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(tr("语言", "Language"), modifier = Modifier.weight(1f))
                // Language names stay in their own language so the
                // choice is findable from either UI language.
                if (settings.language == UiLanguage.Zh) {
                    Button(onClick = {}) { Text("中文") }
                    OutlinedButton(
                        onClick = { onSettingsChange(settings.copy(language = UiLanguage.En)) },
                    ) { Text("English") }
                } else {
                    OutlinedButton(
                        onClick = { onSettingsChange(settings.copy(language = UiLanguage.Zh)) },
                    ) { Text("中文") }
                    Button(onClick = {}) { Text("English") }
                }
            }
            Text(tr("简体中文 · 浅色（English 与深色随后续版本）", "Simplified Chinese / English · Light theme"), color = FlinkColors.Muted,
                fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp))
            Spacer(Modifier.height(14.dp))
            Text(tr("关于应用", "About"), fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
            Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(tr("FlinkVPN Windows 开发版", "FlinkVPN Windows dev build"), color = FlinkColors.Muted, fontSize = 13.sp,
                    modifier = Modifier.weight(1f))
                Text(tr("检查更新", "Check for updates"), color = FlinkColors.Brand, fontSize = 13.sp,
                    modifier = Modifier.clickable {
                        updateHint = tr("开发版暂不支持在线更新，正式版随安装包发布。", "Dev builds do not update online; releases ship as installers.")
                    }.padding(vertical = 6.dp))
            }
            HintText(updateHint)
        }
    }
}

@Composable
private fun SettingRow(label: String, description: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(top = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(label)
            Text(description, color = FlinkColors.Muted, fontSize = 12.sp)
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun DisabledSettingRow(label: String, description: String) {
    Row(Modifier.fillMaxWidth().padding(top = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(label, color = FlinkColors.Muted)
            Text(description, color = FlinkColors.Muted, fontSize = 12.sp)
        }
        Switch(checked = false, onCheckedChange = null, enabled = false)
    }
}

@Composable
private fun NoPlanScreen(
    shieldArt: ImageBitmap?,
    onNavigate: (Screen) -> Unit,
    onOpenPortal: (PortalDestination) -> Unit,
) {
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        ArtOrFallback(shieldArt, Modifier.size(220.dp).clip(RoundedCornerShape(18.dp)))
        Spacer(Modifier.height(22.dp))
        Text(tr("尚未开通套餐", "No plan yet"), fontSize = 26.sp, fontWeight = FontWeight.Bold)
        Text(tr("开通套餐后即可同步节点并连接。购买在用户中心完成。", "Get a plan to sync nodes and connect. Purchase in the user center."),
            color = FlinkColors.Muted, modifier = Modifier.padding(top = 8.dp, bottom = 22.dp))
        Box(Modifier.width(280.dp)) {
            PrimaryButton(tr("去用户中心开通套餐", "Get a plan in the user center")) {
                onOpenPortal(PortalDestination.PURCHASE_OR_RENEW)
            }
        }
        TextButton(onClick = { onNavigate(Screen.Home) }) { Text(tr("先看看客户端", "Look around first")) }
    }
}
