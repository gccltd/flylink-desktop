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
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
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
import com.flylink.shared.core.label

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

@Composable
fun FlyLinkApp(
    state: ConnectionState = ConnectionState.Disconnected,
    note: String = "开发版：登录后可查看订阅与节点；引擎授权接入完成后开放连接。",
    buttonLabel: String = "连接",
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
    MaterialTheme(
        colorScheme = lightColorScheme(
            primary = FlinkColors.Brand,
            onPrimary = Color.White,
            background = Color.White,
            surface = Color.White,
            onBackground = FlinkColors.Ink,
            onSurface = FlinkColors.Ink,
        ),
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
                Text("安全连接，隐私优先。", fontSize = 34.sp, fontWeight = FontWeight.Bold)
                Text(
                    "登录后即可查看真实套餐、同步并选择节点。",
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
                    Text("‹ 返回上一页", fontSize = 15.sp)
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
                    FooterLink("帮助中心") { onOpenExternal(FlinkLinks.Help) }
                    Text("  |  ", color = FlinkColors.Muted, fontSize = 12.sp)
                    FooterLink("服务条款") { onOpenExternal(FlinkLinks.Terms) }
                    Text("  |  ", color = FlinkColors.Muted, fontSize = 12.sp)
                    FooterLink("隐私政策") { onOpenExternal(FlinkLinks.Privacy) }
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
    Text("欢迎回来", fontSize = 32.sp, fontWeight = FontWeight.Bold)
    Text(
        if (isolated) {
            "使用隔离测试账号登录（用户名 + 密码，非生产账号）"
        } else {
            "使用邮箱和密码登录 FlinkVPN"
        },
        color = FlinkColors.Muted,
        modifier = Modifier.padding(top = 8.dp, bottom = 26.dp),
    )
    account.error?.let {
        Text(it, color = FlinkColors.Danger, fontSize = 13.sp, modifier = Modifier.padding(bottom = 12.dp))
    }
    account.notice?.let {
        Text(it, color = FlinkColors.Muted, fontSize = 13.sp, modifier = Modifier.padding(bottom = 12.dp))
    }
    if (account.phase == AccountPhase.TOTP_REQUIRED) {
        // Real second factor: the code goes to Cognito, never stored.
        Text(
            "该账号已开启动态验证码，请输入验证器中的 6 位验证码。",
            color = FlinkColors.Muted, modifier = Modifier.padding(bottom = 18.dp),
        )
        FieldLabel("动态验证码")
        OutlinedTextField(
            draft.totpCode,
            { if (it.length <= 6 && it.all(Char::isDigit)) draft.totpCode = it },
            placeholder = { Text("6 位验证码") }, singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(20.dp))
        PrimaryButton("验证并登录", enabled = draft.totpCode.length == 6) {
            val submitted = draft.totpCode
            draft.totpCode = ""
            onSubmitTotp(submitted)
        }
        TextButton(onClick = onCancelTotp) { Text("取消，返回登录") }
        return
    }
    if (account.phase == AccountPhase.RESTORING) {
        Text(
            "正在恢复登录状态…",
            color = FlinkColors.Muted, modifier = Modifier.padding(bottom = 14.dp),
        )
    }
    FieldLabel(if (isolated) "隔离用户名" else "电子邮箱")
    OutlinedTextField(
        draft.email, { draft.email = it },
        placeholder = {
            Text(if (isolated) "请输入隔离用户名" else "请输入邮箱地址")
        },
        singleLine = true, modifier = Modifier.fillMaxWidth(),
    )
    Spacer(Modifier.height(18.dp))
    FieldLabel("密码")
    OutlinedTextField(
        draft.password, { draft.password = it }, placeholder = { Text("请输入密码") }, singleLine = true,
        visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(),
    )
    if (isolated) {
        // Iso token lives ~1h with no refresh token: nothing is
        // remembered, and there is no password reset to offer.
        Text(
            "隔离登录有效期约 1 小时，不保存登录状态；" +
                "重启客户端或到期后需重新登录。不保存密码。",
            color = FlinkColors.Muted, fontSize = 12.sp,
            modifier = Modifier.padding(top = 12.dp, bottom = 14.dp),
        )
    } else {
        Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Checkbox(draft.rememberMe, { draft.rememberMe = it }); Text("记住登录", fontSize = 14.sp)
            Spacer(Modifier.weight(1f))
            TextButton(onClick = { onNavigate(Screen.ResetPassword) }) { Text("忘记密码？") }
        }
        Text(
            if (account.persistentSessionAvailable) {
                "登录状态由${account.secureStoreLabel}保护，不保存密码。"
            } else {
                "当前系统安全存储接入中，重启后需重新登录；不保存密码。"
            },
            color = FlinkColors.Muted, fontSize = 12.sp,
            modifier = Modifier.padding(bottom = 14.dp),
        )
    }
    val signingIn = account.phase == AccountPhase.SIGNING_IN
    PrimaryButton(
        if (signingIn) "登录中…" else "登录  →",
        enabled = !signingIn && account.phase != AccountPhase.RESTORING,
    ) {
        hint = when {
            isolated && draft.email.isBlank() -> "请先填写隔离用户名。"
            !isolated && !emailLooksValid(draft.email) ->
                "请先填写正确的邮箱地址。"
            draft.password.isEmpty() -> "请先填写密码。"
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
            TextButton(onClick = onRestore) { Text("恢复登录") }
        }
        PortalButton("在用户中心登录  ↗") {
            onOpenPortal(PortalDestination.LOGIN_HELP)
        }
        Row(Modifier.fillMaxWidth().padding(top = 18.dp), horizontalArrangement = Arrangement.Center) {
            Text("还没有账户？", color = FlinkColors.Muted)
            Text("  立即注册", color = FlinkColors.Brand, fontWeight = FontWeight.SemiBold,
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
    Text("创建账户", fontSize = 32.sp, fontWeight = FontWeight.Bold)
    Text("填写信息 → 验证邮箱 → 注册完成", color = FlinkColors.Muted, modifier = Modifier.padding(top = 8.dp, bottom = 26.dp))
    FieldLabel("电子邮箱")
    OutlinedTextField(draft.email, { draft.email = it }, placeholder = { Text("请输入邮箱地址") }, singleLine = true, modifier = Modifier.fillMaxWidth())
    Spacer(Modifier.height(18.dp))
    FieldLabel("设置密码")
    OutlinedTextField(
        draft.password, { draft.password = it }, placeholder = { Text("请设置密码") }, singleLine = true,
        visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(),
    )
    Spacer(Modifier.height(18.dp))
    FieldLabel("确认密码")
    OutlinedTextField(
        draft.confirmPassword, { draft.confirmPassword = it }, placeholder = { Text("请再次输入密码") }, singleLine = true,
        visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(),
    )
    Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Checkbox(draft.agreeTerms, { draft.agreeTerms = it })
        Text("我已阅读并同意", fontSize = 13.sp)
        Text("《服务条款》", color = FlinkColors.Brand, fontSize = 13.sp,
            modifier = Modifier.clickable { onOpenExternal(FlinkLinks.Terms) })
        Text("和", fontSize = 13.sp)
        Text("《隐私政策》", color = FlinkColors.Brand, fontSize = 13.sp,
            modifier = Modifier.clickable { onOpenExternal(FlinkLinks.Privacy) })
    }
    PrimaryButton("注册  →", enabled = draft.agreeTerms) {
        hint = when {
            !emailLooksValid(draft.email) -> "请先填写正确的邮箱地址。"
            draft.password.isEmpty() -> "请先设置密码。"
            draft.password != draft.confirmPassword -> "两次输入的密码不一致，请检查。"
            else -> "注册在用户中心完成，客户端不会发送验证码。注册后回到这里用同一邮箱登录。"
        }
    }
    HintText(hint)
    PortalButton("在用户中心注册  ↗") { onOpenPortal(PortalDestination.REGISTER) }
    Row(Modifier.fillMaxWidth().padding(top = 18.dp), horizontalArrangement = Arrangement.Center) {
        Text("已有账户？", color = FlinkColors.Muted)
        Text("  直接登录", color = FlinkColors.Brand, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.clickable { onNavigate(Screen.Login) })
    }
}

@Composable
private fun VerifyForm(
    draft: AuthDraft, onNavigate: (Screen) -> Unit,
    onOpenPortal: (PortalDestination) -> Unit,
) {
    var hint by remember { mutableStateOf("") }
    Text("验证邮箱", fontSize = 32.sp, fontWeight = FontWeight.Bold)
    // Honest: no code has been sent by this build, so do not claim one was.
    Text(
        "邮箱验证在用户中心注册时完成，客户端不发送也不校验验证码。",
        color = FlinkColors.Muted, modifier = Modifier.padding(top = 8.dp, bottom = 26.dp),
    )
    FieldLabel("验证码")
    OutlinedTextField(
        draft.verifyCode, { if (it.length <= 6 && it.all(Char::isDigit)) draft.verifyCode = it },
        placeholder = { Text("6 位验证码") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
    )
    Spacer(Modifier.height(20.dp))
    PrimaryButton("完成验证") {
        hint = if (draft.verifyCode.length != 6) {
            "请输入 6 位验证码。"
        } else {
            "验证码不能在这里校验，也没有完成验证。请在用户中心注册和验证邮箱后登录。"
        }
    }
    HintText(hint)
    PortalButton("在用户中心注册  ↗") { onOpenPortal(PortalDestination.REGISTER) }
    Row(Modifier.fillMaxWidth().padding(top = 10.dp)) {
        TextButton(onClick = {
            hint = "客户端不会发送验证码。请在用户中心注册。"
        }) { Text("重新发送验证码") }
        Spacer(Modifier.weight(1f))
        TextButton(onClick = { onNavigate(Screen.Register) }) { Text("返回修改邮箱") }
    }
}

@Composable
private fun ResetForm(
    draft: AuthDraft, onNavigate: (Screen) -> Unit,
    onOpenPortal: (PortalDestination) -> Unit,
) {
    var hint by remember { mutableStateOf("") }
    Text("重置密码", fontSize = 32.sp, fontWeight = FontWeight.Bold)
    Text("输入注册邮箱，我们发送重置链接", color = FlinkColors.Muted, modifier = Modifier.padding(top = 8.dp, bottom = 26.dp))
    FieldLabel("电子邮箱")
    OutlinedTextField(draft.email, { draft.email = it }, placeholder = { Text("请输入邮箱地址") }, singleLine = true, modifier = Modifier.fillMaxWidth())
    Spacer(Modifier.height(20.dp))
    PrimaryButton("发送重置链接") {
        // Only a real backend result may claim success; reset runs
        // in the user center, so say so and stay on this page.
        hint = if (!emailLooksValid(draft.email)) {
            "请先填写正确的邮箱地址。"
        } else {
            "客户端不会发送重置链接，密码也没有被重置。请在用户中心重置密码后登录。"
        }
    }
    HintText(hint)
    PortalButton("在用户中心重置密码  ↗") { onOpenPortal(PortalDestination.LOGIN_HELP) }
    TextButton(onClick = { onNavigate(Screen.Login) }) {
        Text("返回登录")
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
        NavItem("⌂", "连接首页", current == Screen.Home) { onNavigate(Screen.Home) }
        NavItem("◎", "节点选择", current == Screen.Nodes) { onNavigate(Screen.Nodes) }
        NavItem("○", "账户中心", current == Screen.Account) { onNavigate(Screen.Account) }
        NavItem("⚙", "系统设置", current == Screen.Settings) { onNavigate(Screen.Settings) }
        Spacer(Modifier.weight(1f))
        Text(
            "？  帮助中心  ↗", color = FlinkColors.Muted, fontSize = 14.sp,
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
                        account.signedIn -> account.email ?: "已登录"
                        account.phase == AccountPhase.RESTORING -> "正在恢复登录…"
                        else -> "未登录"
                    },
                    fontWeight = FontWeight.SemiBold, fontSize = 14.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Text(
                    if (account.signedIn) "个人账户" else "点击登录 · 个人账户",
                    color = FlinkColors.Muted, fontSize = 12.sp,
                )
            }
        }
    }
}

@Composable
private fun NavItem(icon: String, label: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(bottom = 8.dp).clip(RoundedCornerShape(10.dp))
            .background(if (selected) FlinkColors.AuxBg else Color.Transparent)
            .clickable { onClick() }.padding(horizontal = 14.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(icon, color = if (selected) FlinkColors.Brand else FlinkColors.Muted, fontSize = 17.sp)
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
                Text("连接首页", fontSize = 28.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.weight(1f))
                // Real sync when signed in; honest explanation otherwise.
                Text(
                    if (account.syncing) "⟳  同步中…" else "⟳  同步订阅",
                    color = FlinkColors.Muted,
                    modifier = Modifier.clickable(enabled = !account.syncing) {
                        if (account.signedIn) {
                            syncHint = ""
                            onSync()
                        } else {
                            syncHint = "请先登录，登录后可同步真实订阅与节点。"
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
            account.error?.let {
                Text(
                    it, color = FlinkColors.Danger, fontSize = 13.sp,
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                )
            }
            account.notice?.let {
                Text(
                    it, color = FlinkColors.Muted, fontSize = 13.sp,
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                )
            }
            Spacer(Modifier.height(26.dp))
            Text(state.label(), fontSize = 34.sp, fontWeight = FontWeight.Bold, color = stateColor(state))
            Text(
                when (state) {
                    ConnectionState.Connected -> "连接已由引擎确认"
                    ConnectionState.Connecting -> "正在连接，请稍候"
                    ConnectionState.Disconnecting -> "正在断开，恢复网络"
                    is ConnectionState.Failed -> connectionFailureHint(state.reason)
                    ConnectionState.Disconnected -> "点击电源按钮开始连接"
                },
                color = FlinkColors.Muted, modifier = Modifier.padding(top = 6.dp),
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
            Text(note, color = FlinkColors.Muted, fontSize = 13.sp, textAlign = TextAlign.Center)
            Spacer(Modifier.weight(1f))
            Card(Modifier.width(520.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        val selectedNode = account.nodes.firstOrNull {
                            it.id == account.nodePrefs?.selectedNodeId
                        }
                        Text(
                            selectedNode?.name ?: "未选择节点",
                            fontWeight = FontWeight.SemiBold, fontSize = 17.sp,
                        )
                        Text(
                            when {
                                selectedNode != null ->
                                    "${selectedNode.protocol} · 已选择（连接仍由引擎确认）"
                                account.signedIn -> "在节点页选择节点"
                                else -> "登录并同步订阅后选择节点"
                            },
                            color = FlinkColors.Muted, fontSize = 12.sp,
                        )
                    }
                    Text("切换节点  ›", color = FlinkColors.Brand,
                        modifier = Modifier.clickable { onNavigate(Screen.Nodes) }.padding(vertical = 6.dp))
                }
            }
            Spacer(Modifier.height(14.dp))
            Card(Modifier.fillMaxWidth()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        val subscription = account.subscription
                        Text("套餐", fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
                        Text(
                            when {
                                !account.signedIn ->
                                    "登录后显示剩余流量与到期时间"
                                subscription == null -> "正在同步订阅信息…"
                                subscription.state == PlanState.NONE ->
                                    "暂无套餐，在用户中心开通后同步"
                                subscription.unlimited ->
                                    "${subscription.planLabel ?: "套餐"} · " +
                                        "${subscription.stateLabel()} · 不限量"
                                else ->
                                    "${subscription.planLabel ?: "套餐"} · " +
                                        "${subscription.stateLabel()} · 剩余 " +
                                        formatBytes(subscription.remainingBytes)
                            },
                            color = FlinkColors.Muted, fontSize = 12.sp,
                        )
                    }
                    OutlinedButton(onClick = { onNavigate(Screen.Account) }) { Text("管理套餐  ›") }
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
            PageTitle("节点选择")
            if (account.signedIn) {
                Spacer(Modifier.width(12.dp))
                Text("共 ${account.nodes.size} 个", color = FlinkColors.Muted, fontSize = 13.sp)
            }
            Spacer(Modifier.weight(1f))
            Text(
                if (account.syncing) "⟳  同步中…" else "⟳  同步订阅",
                color = FlinkColors.Muted,
                modifier = Modifier.clickable(enabled = !account.syncing) {
                    if (account.signedIn) {
                        syncHint = ""
                        onSync()
                    } else {
                        syncHint = "请先登录，登录后可同步真实订阅与节点。"
                    }
                }.padding(vertical = 6.dp),
            )
        }
        HintText(syncHint)
        account.error?.let {
            Text(it, color = FlinkColors.Danger, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp))
        }
        account.notice?.let {
            Text(it, color = FlinkColors.Muted, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp))
        }
        Spacer(Modifier.height(20.dp))
        OutlinedTextField(query, onQueryChange, placeholder = { Text("搜索节点或地区") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        Spacer(Modifier.height(16.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("全部节点", "我的收藏", "最近使用").forEachIndexed { i, label ->
                Box(
                    Modifier.clip(RoundedCornerShape(9.dp))
                        .background(if (tab == i) FlinkColors.Brand else FlinkColors.AuxBg)
                        .clickable { onTabChange(i) }.padding(horizontal = 18.dp, vertical = 10.dp),
                ) { Text(label, color = if (tab == i) Color.White else FlinkColors.Ink, fontSize = 14.sp) }
            }
            Spacer(Modifier.weight(1f))
            Text("默认排序", color = FlinkColors.Muted, fontSize = 14.sp)
        }
        Spacer(Modifier.height(20.dp))
        if (!account.signedIn) {
            Card(Modifier.fillMaxWidth()) {
                Text(
                    if (account.phase == AccountPhase.RESTORING) {
                        "正在恢复登录状态…"
                    } else {
                        "暂无节点"
                    },
                    fontWeight = FontWeight.SemiBold, fontSize = 17.sp,
                )
                Text(
                    "登录并同步订阅后，这里显示你的真实节点、协议与可用状态。选择节点后用「选择」确认。",
                    color = FlinkColors.Muted, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp, bottom = 14.dp),
                )
                OutlinedButton(onClick = { onNavigate(Screen.Login) }) { Text("去登录") }
            }
            return@Column
        }
        if (account.nodes.isEmpty()) {
            Card(Modifier.fillMaxWidth()) {
                Text("暂无节点", fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
                Text(
                    if (account.syncing) {
                        "正在同步节点…"
                    } else {
                        "确认已有生效套餐后点「同步订阅」；仍为空请到用户中心查看订阅状态。"
                    },
                    color = FlinkColors.Muted, fontSize = 13.sp,
                    modifier = Modifier.padding(top = 6.dp, bottom = 14.dp),
                )
                OutlinedButton(onClick = onSync, enabled = !account.syncing) {
                    Text(if (account.syncing) "同步中…" else "同步节点")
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
                            query.isNotBlank() -> "没有匹配「$query」的节点。"
                            tab == 1 -> "暂无收藏节点。点节点旁的 ☆ 收藏。"
                            tab == 2 -> "暂无最近使用节点。选择节点后会记在这里。"
                            else -> "暂无节点。"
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
                                    node.info -> "服务通知，不可选择"
                                    !node.supported -> "${node.protocol} · 当前版本不支持"
                                    selected -> "${node.protocol} · 已选择"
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
                        ) { Text(if (selected) "已选择" else "选择") }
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
        PageTitle("账户中心")
        account.error?.let {
            Text(it, color = FlinkColors.Danger, fontSize = 13.sp, modifier = Modifier.padding(top = 10.dp))
        }
        account.notice?.let {
            Text(it, color = FlinkColors.Muted, fontSize = 13.sp, modifier = Modifier.padding(top = 10.dp))
        }
        Spacer(Modifier.height(20.dp))
        if (account.signedIn) {
            Card(Modifier.fillMaxWidth()) {
                Text(account.email ?: "已登录", fontWeight = FontWeight.SemiBold, fontSize = 18.sp)
                Text(
                    if (account.persistentSessionAvailable) {
                        "登录状态由${account.secureStoreLabel}保护，不保存密码。"
                    } else {
                        "当前为仅本次运行登录，重启后需重新登录。"
                    },
                    color = FlinkColors.Muted, fontSize = 13.sp,
                    modifier = Modifier.padding(top = 6.dp),
                )
                account.lastSyncEpochMs?.let {
                    Text(
                        "上次同步：${formatDateUtc(it)}",
                        color = FlinkColors.Muted, fontSize = 12.sp,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
                Spacer(Modifier.height(14.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(onClick = onSync, enabled = !account.syncing) {
                        Text(if (account.syncing) "同步中…" else "手动同步")
                    }
                    OutlinedButton(onClick = onLogout) { Text("退出登录") }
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
                        "正在恢复登录状态…"
                    } else {
                        "未登录"
                    },
                    fontWeight = FontWeight.SemiBold, fontSize = 18.sp,
                )
                Text(
                    "登录后显示账户信息、当前套餐、剩余流量与到期日期。套餐购买、Coins 充值、订单与账户安全在用户中心完成。",
                    color = FlinkColors.Muted, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp, bottom = 14.dp),
                )
                Box(Modifier.width(260.dp)) { PrimaryButton("登录") { onNavigate(Screen.Login) } }
                if (account.logoutCleanupPending) {
                    Spacer(Modifier.height(10.dp))
                    OutlinedButton(onClick = onLogout) {
                        Text("重试退出（清除本机登录状态）")
                    }
                }
            }
        }
        Spacer(Modifier.height(14.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            // Bound entries: these open the real user center, where
            // wallet/orders/security actually live today.
            Card(Modifier.weight(1f).clickable { onOpenPortal(PortalDestination.RECHARGE) }) {
                Text("Coins 钱包 ↗", fontWeight = FontWeight.SemiBold)
                Text("在用户中心打开", color = FlinkColors.Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
            }
            Card(Modifier.weight(1f).clickable { onOpenPortal(PortalDestination.ORDERS) }) {
                Text("我的订单 ↗", fontWeight = FontWeight.SemiBold)
                Text("在用户中心打开", color = FlinkColors.Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
            }
            Card(Modifier.weight(1f).clickable { onOpenPortal(PortalDestination.LOGIN_HELP) }) {
                Text("账户安全 ↗", fontWeight = FontWeight.SemiBold)
                Text("在用户中心打开", color = FlinkColors.Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
            }
        }
    }
}

@Composable
private fun SettingsScreen(settings: UiSettings, onSettingsChange: (UiSettings) -> Unit) {
    var updateHint by remember { mutableStateOf("") }
    Column(Modifier.fillMaxSize().padding(32.dp).verticalScroll(rememberScrollState())) {
        PageTitle("系统设置")
        Text(
            "开关修改后自动保存到本机，重启客户端仍然生效。",
            color = FlinkColors.Muted, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp),
        )
        Spacer(Modifier.height(20.dp))
        Card(Modifier.fillMaxWidth()) {
            Text("启动与托盘", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
            DisabledSettingRow("开机启动", "正式安装包开放，当前开发版不可用")
            SettingRow(
                "启动后自动连接", "启动时自动联系引擎确认连接状态，不模拟已连接",
                settings.autoConnect,
            ) { onSettingsChange(settings.copy(autoConnect = it)) }
            SettingRow(
                "关闭窗口时最小化到托盘", "关闭后保留在托盘，连接状态不丢失；关掉则关闭窗口直接退出",
                settings.minimizeToTray,
            ) { onSettingsChange(settings.copy(minimizeToTray = it)) }
        }
        Spacer(Modifier.height(14.dp))
        Card(Modifier.fillMaxWidth()) {
            Text("网络", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
            DisabledSettingRow("断网保护（Kill Switch）", "底层 WFP 验证完成后再开放，当前保持关闭")
        }
        Spacer(Modifier.height(14.dp))
        Card(Modifier.fillMaxWidth()) {
            Text("语言与外观", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
            Text("简体中文 · 浅色（English 与深色随后续版本）", color = FlinkColors.Muted,
                fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp))
            Spacer(Modifier.height(14.dp))
            Text("关于应用", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
            Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("FlinkVPN Windows 开发版", color = FlinkColors.Muted, fontSize = 13.sp,
                    modifier = Modifier.weight(1f))
                Text("检查更新", color = FlinkColors.Brand, fontSize = 13.sp,
                    modifier = Modifier.clickable {
                        updateHint = "开发版暂不支持在线更新，正式版随安装包发布。"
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
        Text("尚未开通套餐", fontSize = 26.sp, fontWeight = FontWeight.Bold)
        Text("开通套餐后即可同步节点并连接。购买在用户中心完成。",
            color = FlinkColors.Muted, modifier = Modifier.padding(top = 8.dp, bottom = 22.dp))
        Box(Modifier.width(280.dp)) {
            PrimaryButton("去用户中心开通套餐  ↗") {
                onOpenPortal(PortalDestination.PURCHASE_OR_RENEW)
            }
        }
        TextButton(onClick = { onNavigate(Screen.Home) }) { Text("先看看客户端") }
    }
}
