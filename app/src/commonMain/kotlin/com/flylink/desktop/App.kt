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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.flylink.shared.core.ConnectionState
import com.flylink.shared.core.label

/**
 * Windows desktop UI, concept V1.0 confirmed by Yi 2026-12-19
 * (FlinkVPN-Windows-Concept: 15 screens, brand blue #155CFF, white,
 * light-blue gradient, left nav 220dp, window 1120x744, auth form 400dp).
 *
 * Honest-state rules carry over from the shell this replaces:
 * - Connected is shown only when the helper receipt said CONNECTED.
 * - Account/subscription/node data is not wired yet, so those screens
 *   show honest empty/not-signed-in states instead of the concept
 *   images' sample data. No fake nodes, traffic, or plan figures.
 * - Login/register forms are local UI only until account wiring lands;
 *   submitting explains that instead of pretending to sign in.
 * - Kill switch toggle stays disabled until the WFP backend is proven.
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

enum class Screen { Login, Register, VerifyEmail, ResetPassword, Home, Nodes, Account, Settings, NoPlan }

@Composable
fun FlyLinkApp(
    state: ConnectionState = ConnectionState.Disconnected,
    note: String = "开发版：账号、订阅与节点接入完成后开放连接。",
    buttonLabel: String = "连接",
    buttonEnabled: Boolean = false,
    onButtonClick: () -> Unit = {},
    initialScreen: Screen = Screen.Home,
    atlasArt: ImageBitmap? = null,
    shieldArt: ImageBitmap? = null,
    mailArt: ImageBitmap? = null,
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
        var screen by remember { mutableStateOf(initialScreen) }
        Box(Modifier.fillMaxSize().background(Color.White)) {
            when (screen) {
                Screen.Login, Screen.Register, Screen.VerifyEmail, Screen.ResetPassword ->
                    AuthLayout(screen, shieldArt, mailArt) { screen = it }
                else -> Row(Modifier.fillMaxSize()) {
                    SideNav(screen) { screen = it }
                    Box(Modifier.weight(1f).fillMaxHeight()) {
                        when (screen) {
                            Screen.Home -> HomeScreen(state, note, buttonLabel, buttonEnabled, onButtonClick, atlasArt) { screen = it }
                            Screen.Nodes -> NodesScreen { screen = it }
                            Screen.Account -> AccountScreen { screen = it }
                            Screen.Settings -> SettingsScreen()
                            Screen.NoPlan -> NoPlanScreen(shieldArt) { screen = it }
                            else -> {}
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
private fun AuthLayout(screen: Screen, shieldArt: ImageBitmap?, mailArt: ImageBitmap?, onNavigate: (Screen) -> Unit) {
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
                    "登录后即可查看套餐、选择节点。",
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
                when (screen) {
                    Screen.Login -> LoginForm(onNavigate)
                    Screen.Register -> RegisterForm(onNavigate)
                    Screen.VerifyEmail -> VerifyForm(onNavigate)
                    else -> ResetForm(onNavigate)
                }
                Spacer(Modifier.height(26.dp))
                Text(
                    "帮助中心   |   服务条款   |   隐私政策",
                    color = FlinkColors.Muted, fontSize = 12.sp,
                    modifier = Modifier.align(Alignment.CenterHorizontally),
                )
            }
        }
    }
}

@Composable
private fun FieldLabel(text: String) {
    Text(text, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(bottom = 8.dp))
}

@Composable
private fun LoginForm(onNavigate: (Screen) -> Unit) {
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var rememberMe by remember { mutableStateOf(false) }
    var hint by remember { mutableStateOf("") }
    Text("欢迎回来", fontSize = 32.sp, fontWeight = FontWeight.Bold)
    Text("使用邮箱和密码登录 FlinkVPN", color = FlinkColors.Muted, modifier = Modifier.padding(top = 8.dp, bottom = 26.dp))
    FieldLabel("电子邮箱")
    OutlinedTextField(email, { email = it }, placeholder = { Text("请输入邮箱地址") }, singleLine = true, modifier = Modifier.fillMaxWidth())
    Spacer(Modifier.height(18.dp))
    FieldLabel("密码")
    OutlinedTextField(
        password, { password = it }, placeholder = { Text("请输入密码") }, singleLine = true,
        visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(),
    )
    Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Checkbox(rememberMe, { rememberMe = it }); Text("记住我", fontSize = 14.sp)
        Spacer(Modifier.weight(1f))
        TextButton(onClick = { onNavigate(Screen.ResetPassword) }) { Text("忘记密码？") }
    }
    PrimaryButton("登录  →") { hint = "账号接入中：请先在用户中心登录，客户端登录随账号接入开放。" }
    if (hint.isNotEmpty()) Text(hint, color = FlinkColors.Muted, fontSize = 13.sp, modifier = Modifier.padding(top = 10.dp))
    Row(Modifier.fillMaxWidth().padding(top = 18.dp), horizontalArrangement = Arrangement.Center) {
        Text("还没有账户？", color = FlinkColors.Muted)
        Text("  立即注册", color = FlinkColors.Brand, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.clickable { onNavigate(Screen.Register) })
    }
}

@Composable
private fun RegisterForm(onNavigate: (Screen) -> Unit) {
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var agree by remember { mutableStateOf(false) }
    var hint by remember { mutableStateOf("") }
    Text("创建账户", fontSize = 32.sp, fontWeight = FontWeight.Bold)
    Text("填写信息 → 验证邮箱 → 注册完成", color = FlinkColors.Muted, modifier = Modifier.padding(top = 8.dp, bottom = 26.dp))
    FieldLabel("电子邮箱")
    OutlinedTextField(email, { email = it }, placeholder = { Text("请输入邮箱地址") }, singleLine = true, modifier = Modifier.fillMaxWidth())
    Spacer(Modifier.height(18.dp))
    FieldLabel("设置密码")
    OutlinedTextField(
        password, { password = it }, placeholder = { Text("请设置密码") }, singleLine = true,
        visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(),
    )
    Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Checkbox(agree, { agree = it })
        Text("我已阅读并同意《服务条款》和《隐私政策》", fontSize = 13.sp)
    }
    PrimaryButton("注册  →", enabled = agree) { hint = "账号接入中：请先在用户中心注册，客户端注册随账号接入开放。" }
    if (hint.isNotEmpty()) Text(hint, color = FlinkColors.Muted, fontSize = 13.sp, modifier = Modifier.padding(top = 10.dp))
    Row(Modifier.fillMaxWidth().padding(top = 18.dp), horizontalArrangement = Arrangement.Center) {
        Text("已有账户？", color = FlinkColors.Muted)
        Text("  直接登录", color = FlinkColors.Brand, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.clickable { onNavigate(Screen.Login) })
    }
}

@Composable
private fun VerifyForm(onNavigate: (Screen) -> Unit) {
    var code by remember { mutableStateOf("") }
    Text("验证邮箱", fontSize = 32.sp, fontWeight = FontWeight.Bold)
    Text("验证码已发送到你的邮箱", color = FlinkColors.Muted, modifier = Modifier.padding(top = 8.dp, bottom = 26.dp))
    FieldLabel("验证码")
    OutlinedTextField(code, { if (it.length <= 6) code = it }, placeholder = { Text("6 位验证码") }, singleLine = true, modifier = Modifier.fillMaxWidth())
    Spacer(Modifier.height(20.dp))
    PrimaryButton("完成验证") { onNavigate(Screen.NoPlan) }
    TextButton(onClick = { onNavigate(Screen.Register) }) {
        Text("返回修改邮箱")
    }
}

@Composable
private fun ResetForm(onNavigate: (Screen) -> Unit) {
    var email by remember { mutableStateOf("") }
    Text("重置密码", fontSize = 32.sp, fontWeight = FontWeight.Bold)
    Text("输入注册邮箱，我们发送重置链接", color = FlinkColors.Muted, modifier = Modifier.padding(top = 8.dp, bottom = 26.dp))
    FieldLabel("电子邮箱")
    OutlinedTextField(email, { email = it }, placeholder = { Text("请输入邮箱地址") }, singleLine = true, modifier = Modifier.fillMaxWidth())
    Spacer(Modifier.height(20.dp))
    PrimaryButton("发送重置链接") { onNavigate(Screen.Login) }
    TextButton(onClick = { onNavigate(Screen.Login) }) {
        Text("返回登录")
    }
}

// ---------- main shell ----------

@Composable
private fun SideNav(current: Screen, onNavigate: (Screen) -> Unit) {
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
        Text("？  帮助中心  ↗", color = FlinkColors.Muted, fontSize = 14.sp)
        Spacer(Modifier.height(16.dp))
        Box(Modifier.fillMaxWidth().height(1.dp).background(FlinkColors.Border))
        Spacer(Modifier.height(16.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(38.dp).clip(CircleShape).background(FlinkColors.AuxBg),
                contentAlignment = Alignment.Center,
            ) { Text("F", color = FlinkColors.Brand, fontWeight = FontWeight.Bold) }
            Spacer(Modifier.width(10.dp))
            Column {
                Text("未登录", fontWeight = FontWeight.SemiBold, fontSize = 14.sp,
                    modifier = Modifier.clickable { onNavigate(Screen.Login) })
                Text("个人账户", color = FlinkColors.Muted, fontSize = 12.sp)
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
    atlasArt: ImageBitmap?, onNavigate: (Screen) -> Unit,
) {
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
                Text("⟳  同步订阅", color = FlinkColors.Muted,
                    modifier = Modifier.clickable { onNavigate(Screen.Nodes) })
            }
            Spacer(Modifier.height(26.dp))
            Text(state.label(), fontSize = 34.sp, fontWeight = FontWeight.Bold, color = stateColor(state))
            Text(
                when (state) {
                    ConnectionState.Connected -> "连接已由引擎确认"
                    ConnectionState.Connecting -> "正在连接，请稍候"
                    ConnectionState.Disconnecting -> "正在断开，恢复网络"
                    is ConnectionState.Failed -> "连接失败，可重试或切换节点"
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
                        Text("未选择节点", fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
                        Text("已选节点", color = FlinkColors.Muted, fontSize = 12.sp)
                    }
                    Text("切换节点  ›", color = FlinkColors.Brand,
                        modifier = Modifier.clickable { onNavigate(Screen.Nodes) })
                }
            }
            Spacer(Modifier.height(14.dp))
            Card(Modifier.fillMaxWidth()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("套餐", fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
                        Text("登录后显示剩余流量与到期时间", color = FlinkColors.Muted, fontSize = 12.sp)
                    }
                    OutlinedButton(onClick = { onNavigate(Screen.Account) }) { Text("管理套餐  ↗") }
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
private fun NodesScreen(onNavigate: (Screen) -> Unit) {
    var query by remember { mutableStateOf("") }
    var tab by remember { mutableStateOf(0) }
    Column(Modifier.fillMaxSize().padding(32.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            PageTitle("节点选择")
            Spacer(Modifier.weight(1f))
            Text("⟳  同步订阅", color = FlinkColors.Muted)
        }
        Spacer(Modifier.height(20.dp))
        OutlinedTextField(query, { query = it }, placeholder = { Text("搜索节点或地区") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        Spacer(Modifier.height(16.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("全部节点", "我的收藏", "最近使用").forEachIndexed { i, label ->
                Box(
                    Modifier.clip(RoundedCornerShape(9.dp))
                        .background(if (tab == i) FlinkColors.Brand else FlinkColors.AuxBg)
                        .clickable { tab = i }.padding(horizontal = 18.dp, vertical = 10.dp),
                ) { Text(label, color = if (tab == i) Color.White else FlinkColors.Ink, fontSize = 14.sp) }
            }
            Spacer(Modifier.weight(1f))
            Text("默认排序", color = FlinkColors.Muted, fontSize = 14.sp)
        }
        Spacer(Modifier.height(20.dp))
        Card(Modifier.fillMaxWidth()) {
            Text("暂无节点", fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
            Text(
                "登录并同步订阅后，这里显示你的节点、协议与可用状态。选择节点后用「使用此节点」确认。",
                color = FlinkColors.Muted, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp, bottom = 14.dp),
            )
            OutlinedButton(onClick = { onNavigate(Screen.Login) }) { Text("去登录") }
        }
    }
}

@Composable
private fun AccountScreen(onNavigate: (Screen) -> Unit) {
    Column(Modifier.fillMaxSize().padding(32.dp).verticalScroll(rememberScrollState())) {
        PageTitle("账户中心")
        Spacer(Modifier.height(20.dp))
        Card(Modifier.fillMaxWidth()) {
            Text("未登录", fontWeight = FontWeight.SemiBold, fontSize = 18.sp)
            Text(
                "登录后显示账户信息、当前套餐、剩余流量与到期日期。套餐购买、Coins 充值、订单与账户安全在用户中心完成。",
                color = FlinkColors.Muted, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp, bottom = 14.dp),
            )
            Box(Modifier.width(260.dp)) { PrimaryButton("登录") { onNavigate(Screen.Login) } }
        }
        Spacer(Modifier.height(14.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            listOf("Coins 钱包 ↗", "我的订单 ↗", "账户安全 ↗").forEach { label ->
                Card(Modifier.weight(1f)) {
                    Text(label, fontWeight = FontWeight.SemiBold)
                    Text("在用户中心打开", color = FlinkColors.Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
                }
            }
        }
    }
}

@Composable
private fun SettingsScreen() {
    var autostart by remember { mutableStateOf(false) }
    var autoConnect by remember { mutableStateOf(false) }
    var minimizeToTray by remember { mutableStateOf(true) }
    Column(Modifier.fillMaxSize().padding(32.dp).verticalScroll(rememberScrollState())) {
        PageTitle("系统设置")
        Spacer(Modifier.height(20.dp))
        Card(Modifier.fillMaxWidth()) {
            Text("启动与托盘", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
            SettingRow("开机启动", autostart) { autostart = it }
            SettingRow("启动后自动连接", autoConnect) { autoConnect = it }
            SettingRow("关闭窗口时最小化到托盘", minimizeToTray) { minimizeToTray = it }
        }
        Spacer(Modifier.height(14.dp))
        Card(Modifier.fillMaxWidth()) {
            Text("网络", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
            Row(Modifier.fillMaxWidth().padding(top = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("断网保护（Kill Switch）")
                    Text("底层验证完成后再开放", color = FlinkColors.Muted, fontSize = 12.sp)
                }
                Switch(checked = false, onCheckedChange = null, enabled = false)
            }
        }
        Spacer(Modifier.height(14.dp))
        Card(Modifier.fillMaxWidth()) {
            Text("语言与外观", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
            Text("简体中文 · 浅色（English 与深色随后续版本）", color = FlinkColors.Muted,
                fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp))
            Spacer(Modifier.height(14.dp))
            Text("关于应用", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
            Text("FlinkVPN Windows 开发版 · 检查更新", color = FlinkColors.Muted, fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp))
        }
    }
}

@Composable
private fun SettingRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(top = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun NoPlanScreen(shieldArt: ImageBitmap?, onNavigate: (Screen) -> Unit) {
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
        Box(Modifier.width(280.dp)) { PrimaryButton("去开通套餐") { onNavigate(Screen.Account) } }
        TextButton(onClick = { onNavigate(Screen.Home) }) { Text("先看看客户端") }
    }
}
