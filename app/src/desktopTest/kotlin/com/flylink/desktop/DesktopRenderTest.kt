package com.flylink.desktop

import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import com.flylink.shared.core.ConnectionState
import com.flylink.shared.core.account.NodeItem
import com.flylink.shared.core.account.NodePrefs
import com.flylink.shared.core.account.PlanState
import com.flylink.shared.core.account.SubscriptionSnapshot
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue
import org.jetbrains.skia.EncodedImageFormat
import androidx.compose.ui.graphics.toComposeImageBitmap

class DesktopRenderTest {
    /**
     * Headless offscreen render of every concept V1.0 screen at the
     * concept window size (1120x744) via Skiko software rendering:
     * proves the desktop runtime actually draws each screen, not just
     * compiles. Asserts non-blank frames. When FLYLINK_UI_SHOTS points
     * at a directory, PNG evidence is written there (never into the
     * repository by default).
     */
    @Test
    fun headlessRenderProducesNonBlankFramesForAllScreens() {
        val shotsDir = System.getenv("FLYLINK_UI_SHOTS")?.let { File(it).apply { mkdirs() } }
        fun art(path: String) = javaClass.getResourceAsStream(path)?.use {
            org.jetbrains.skia.Image.makeFromEncoded(it.readBytes()).toComposeImageBitmap()
        }
        val shield = art("/art/shield.jpg"); val mail = art("/art/mail.jpg"); val sky = art("/art/sky.jpg")
        // Integration fixtures (test-only, labelled as fixtures in the
        // rendered text itself): prove the concept shell draws the
        // real account states — signed out, TOTP, signed in with
        // subscription/nodes — not just the empty shell. Production
        // data is always server data or an honest empty state.
        val signedOut = AccountUiState(
            phase = AccountPhase.SIGNED_OUT,
            rememberedEmail = "fixture@example.com",
            secureStoreLabel = "本机安全存储（仅当前用户）",
            persistentSessionAvailable = true,
        )
        val totp = signedOut.copy(phase = AccountPhase.TOTP_REQUIRED)
        val signedIn = AccountUiState(
            phase = AccountPhase.SIGNED_IN,
            email = "fixture@example.com",
            subscription = SubscriptionSnapshot(
                planId = "fixture", planLabel = "渲染夹具套餐",
                state = PlanState.ACTIVE,
                totalBytes = 100_000_000_000, unlimited = false,
                usedBytes = 25_000_000_000, remainingBytes = 75_000_000_000,
                validFromEpochMs = 1_767_225_600_000,
                validUntilEpochMs = 1_769_817_600_000,
                usageUpdatedAtEpochMs = 1_767_225_600_000,
                maxDevices = 5,
            ),
            nodes = listOf(
                NodeItem("fixture-1", "日本 · 东京 01", "vless", supported = true, info = false, grantNodeId = "fixture-1"),
                NodeItem("fixture-2", "新加坡 01", "trojan", supported = true, info = false, grantNodeId = "fixture-2"),
                // Detailed-flag fixtures: HK bauhinia, KR taegeuk +
                // trigrams, TW sun rays, US star dots, MO lotus.
                NodeItem("fixture-hk", "香港 01", "vless", supported = true, info = false, grantNodeId = "fixture-hk"),
                NodeItem("fixture-kr", "韩国 · 首尔 01", "vless", supported = true, info = false, grantNodeId = "fixture-kr"),
                NodeItem("fixture-tw", "台湾 · 台北 01", "vless", supported = true, info = false, grantNodeId = "fixture-tw"),
                NodeItem("fixture-us", "美国 · 洛杉矶 01", "vless", supported = true, info = false, grantNodeId = "fixture-us"),
                NodeItem("fixture-mo", "澳门 01", "vless", supported = true, info = false, grantNodeId = "fixture-mo"),
                NodeItem("fixture-3", "渲染夹具通知", "info", supported = false, info = true),
            ),
            nodePrefs = NodePrefs(
                accountId = "fixture", selectedNodeId = "fixture-1",
                selectedNodeName = "日本 · 东京 01",
                favoriteIds = listOf("fixture-2"),
                recentIds = listOf("fixture-1"),
            ),
            secureStoreLabel = "本机安全存储（仅当前用户）",
            persistentSessionAvailable = true,
            lastSyncEpochMs = 1_798_036_200_000L,
        )
        // Subscription-link mode fixture (no link, no credentials).
        val subLink = AccountUiState(
            phase = AccountPhase.SIGNED_IN,
            source = NodeSource.SUBSCRIPTION_LINK,
            hasSubLink = true,
            lastSyncLabel = "09:41",
            nodes = listOf(
                NodeItem("sub-1", "香港 01", "trojan", supported = true, info = false, localConnectable = true),
                NodeItem("sub-2", "日本 01", "ss", supported = true, info = false, localConnectable = true),
                NodeItem("sub-3", "剩余流量：80GB", "info", supported = false, info = true),
            ),
            nodePrefs = NodePrefs(
                accountId = "sublink-fixture", selectedNodeId = "sub-1",
                selectedNodeName = "香港 01",
                favoriteIds = listOf("sub-2"),
                recentIds = listOf("sub-1"),
            ),
            secureStoreLabel = "本机安全存储（仅当前用户）",
            persistentSessionAvailable = true,
        )
        // Node-page upgrade fixtures (test-only): a full 16-node
        // list like the concept, once connectable and once in the
        // honest not-open state (no grant ids, saved HK node).
        fun conceptNodes(connectable: Boolean) = listOf(
            Triple("美国 · 专线优化 01", "vless", "us-1"),
            Triple("美国 · 专线优化 02", "hysteria2", "us-2"),
            Triple("美国 · 专线优化 03", "tuic", "us-3"),
            Triple("[3P] HK 1 | Hong Kong 03", "vless", "hk-3"),
            Triple("日本 · 东京 01", "vless", "jp-1"),
            Triple("新加坡 · 新加坡 01", "hysteria2", "sg-1"),
            Triple("英国 · 伦敦 01", "tuic", "gb-1"),
            Triple("德国 · 法兰克福 01", "vless", "de-1"),
            Triple("韩国 · 首尔 01", "vless", "kr-1"),
            Triple("台湾 · 台北 01", "trojan", "tw-1"),
            Triple("加拿大 · 多伦多 01", "vless", "ca-1"),
            Triple("澳大利亚 · 悉尼 01", "ss", "au-1"),
            Triple("法国 · 巴黎 01", "vless", "fr-1"),
            Triple("荷兰 · 阿姆斯特丹 01", "hysteria2", "nl-1"),
            Triple("印度 · 孟买 01", "vless", "in-1"),
            Triple("泰国 · 曼谷 01", "tuic", "th-1"),
        ).map { (name, protocol, id) ->
            NodeItem(
                id, name, protocol, supported = true, info = false,
                grantNodeId = if (connectable) id else null,
            )
        }
        val conceptPrefs = NodePrefs(
            accountId = "fixture", selectedNodeId = "hk-3",
            selectedNodeName = "[3P] HK 1 | Hong Kong 03",
            favoriteIds = listOf("hk-3", "sg-1"),
            recentIds = listOf("hk-3"),
        )
        val nodesConnectable = signedIn.copy(
            nodes = conceptNodes(true), nodePrefs = conceptPrefs,
        )
        val nodesNotOpen = signedIn.copy(
            nodes = conceptNodes(false), nodePrefs = conceptPrefs,
        )
        val cases: List<Pair<String, @androidx.compose.runtime.Composable () -> Unit>> = listOf(
            "login" to { FlyLinkApp(skyArt = sky, initialScreen = Screen.Login, shieldArt = shield, mailArt = mail, account = signedOut) },
            "login-totp" to { FlyLinkApp(skyArt = sky, initialScreen = Screen.Login, shieldArt = shield, mailArt = mail, account = totp) },
            // Web-login hand-off waiting state: browser confirm
            // pending, button shows waiting + cancel entry.
            "login-web-waiting" to {
                FlyLinkApp(
                    skyArt = sky, initialScreen = Screen.Login,
                    shieldArt = shield, mailArt = mail,
                    account = signedOut.copy(
                        phase = AccountPhase.SIGNING_IN,
                        webLoginWaiting = true,
                        notice = "请在浏览器打开的用户中心确认登录，确认后自动回到这里（5 分钟内有效）。",
                    ),
                )
            },
            "login-sub-link" to { FlyLinkApp(skyArt = sky, initialScreen = Screen.Login, initialLoginTab = 1, shieldArt = shield, mailArt = mail, account = signedOut.copy(hasSubLink = true)) },
            "home-sub-link" to { FlyLinkApp(skyArt = sky, initialScreen = Screen.Home, account = subLink) },
            "nodes-sub-link" to { FlyLinkApp(skyArt = sky, initialScreen = Screen.Nodes, account = subLink) },
            "account-sub-link" to { FlyLinkApp(skyArt = sky, initialScreen = Screen.Account, account = subLink) },
            "register" to { FlyLinkApp(skyArt = sky, initialScreen = Screen.Register, shieldArt = shield, mailArt = mail) },
            "verify" to { FlyLinkApp(skyArt = sky, initialScreen = Screen.VerifyEmail, shieldArt = shield, mailArt = mail) },
            "reset" to { FlyLinkApp(skyArt = sky, initialScreen = Screen.ResetPassword, shieldArt = shield, mailArt = mail) },
            "home" to { FlyLinkApp(skyArt = sky, initialScreen = Screen.Home, account = signedOut) },
            "home-signed-in" to { FlyLinkApp(skyArt = sky, initialScreen = Screen.Home, account = signedIn) },
            "home-connected" to {
                FlyLinkApp(skyArt = sky, state = ConnectionState.Connected, buttonLabel = "断开", initialScreen = Screen.Home)
            },
            "home-failed" to {
                FlyLinkApp(skyArt = sky, state = ConnectionState.Failed("engine"), initialScreen = Screen.Home)
            },
            "nodes" to { FlyLinkApp(skyArt = sky, initialScreen = Screen.Nodes, account = signedOut) },
            "nodes-signed-in" to { FlyLinkApp(skyArt = sky, initialScreen = Screen.Nodes, account = signedIn) },
            "nodes-auto-full" to {
                FlyLinkApp(skyArt = sky, initialScreen = Screen.Nodes, account = nodesConnectable)
            },
            "nodes-not-open" to {
                FlyLinkApp(skyArt = sky, initialScreen = Screen.Nodes, account = nodesNotOpen)
            },
            // Latency column states (Yi 2026-12-22): measured ms,
            // testing, timeout, failed, and untested —.
            "nodes-latency" to {
                FlyLinkApp(
                    skyArt = sky, initialScreen = Screen.Nodes,
                    account = nodesConnectable.copy(
                        nodeLatency = mapOf(
                            "us-1" to NodeLatency.Ok(128),
                            "us-2" to NodeLatency.Ok(286),
                            "us-3" to NodeLatency.Testing,
                            "hk-3" to NodeLatency.Ok(46),
                            "jp-1" to NodeLatency.Timeout(),
                            "sg-1" to NodeLatency.Failed(),
                            "gb-1" to NodeLatency.Ok(512),
                        ),
                        latencyTesting = true,
                    ),
                )
            },
            "nodes-rule-drawer" to {
                FlyLinkApp(
                    skyArt = sky, initialScreen = Screen.Nodes,
                    account = nodesNotOpen, initialRuleDrawerOpen = true,
                    settings = UiSettings(
                        split = com.flylink.shared.core.routing.SplitSettings
                            .default().copy(
                                mode = com.flylink.shared.core.routing.SplitMode.RULE,
                            ),
                    ),
                )
            },
            "nodes-rule-mode" to {
                FlyLinkApp(
                    skyArt = sky, initialScreen = Screen.Nodes, account = signedIn,
                    settings = UiSettings(
                        split = com.flylink.shared.core.routing.SplitSettings
                            .default().copy(
                                mode = com.flylink.shared.core.routing.SplitMode.RULE,
                            ),
                    ),
                )
            },
            "nodes-global-en" to {
                FlyLinkApp(
                    skyArt = sky, initialScreen = Screen.Nodes, account = signedIn,
                    settings = UiSettings(
                        language = UiLanguage.En,
                        split = com.flylink.shared.core.routing.SplitSettings
                            .default().copy(
                                mode = com.flylink.shared.core.routing.SplitMode.GLOBAL,
                            ),
                    ),
                )
            },
            "account" to { FlyLinkApp(skyArt = sky, initialScreen = Screen.Account, account = signedOut) },
            "account-signed-in" to { FlyLinkApp(skyArt = sky, initialScreen = Screen.Account, account = signedIn) },
            // v0.1.16 sync four states + long email (masked, ellipsized).
            "account-syncing" to {
                FlyLinkApp(
                    skyArt = sky, initialScreen = Screen.Account,
                    account = signedIn.copy(syncing = true),
                )
            },
            "account-sync-failed" to {
                FlyLinkApp(
                    skyArt = sky, initialScreen = Screen.Account,
                    account = signedIn.copy(error = "同步失败：网络不可用（渲染夹具）"),
                )
            },
            "account-never-synced" to {
                FlyLinkApp(
                    skyArt = sky, initialScreen = Screen.Account,
                    account = signedIn.copy(
                        subscription = null, lastSyncEpochMs = null,
                    ),
                )
            },
            "account-long-email" to {
                FlyLinkApp(
                    skyArt = sky, initialScreen = Screen.Account,
                    account = signedIn.copy(
                        email = "averylongaccountname.for.rendering.fixture@averylongdomain.example.com",
                    ),
                )
            },
            "settings" to { FlyLinkApp(skyArt = sky, initialScreen = Screen.Settings) },
            "settings-on" to {
                FlyLinkApp(
                    skyArt = sky, initialScreen = Screen.Settings,
                    settings = UiSettings(autoConnect = true),
                )
            },
            "settings-saving" to {
                FlyLinkApp(
                    skyArt = sky, initialScreen = Screen.Settings,
                    settingsSaveUi = SettingsSaveUi(SettingsSaveStatus.Saving),
                )
            },
            "settings-saved" to {
                FlyLinkApp(
                    skyArt = sky, initialScreen = Screen.Settings,
                    settingsSaveUi = SettingsSaveUi(SettingsSaveStatus.Saved),
                )
            },
            "settings-save-failed" to {
                FlyLinkApp(
                    skyArt = sky, initialScreen = Screen.Settings,
                    settingsSaveUi = SettingsSaveUi(
                        SettingsSaveStatus.Failed, SettingsField.AutoConnect,
                    ),
                )
            },
            "settings-large-font" to {
                FlyLinkApp(
                    skyArt = sky, initialScreen = Screen.Settings,
                    settings = UiSettings(fontChoice = UiFontSize.Large),
                )
            },
            "account-large-font" to {
                FlyLinkApp(
                    skyArt = sky, initialScreen = Screen.Account,
                    account = signedIn,
                    settings = UiSettings(fontChoice = UiFontSize.Large),
                )
            },
            "login-large-font" to {
                FlyLinkApp(
                    skyArt = sky, initialScreen = Screen.Login,
                    shieldArt = shield, mailArt = mail, account = signedOut,
                    settings = UiSettings(fontChoice = UiFontSize.Large),
                )
            },
            "settings-dropdown-open" to {
                FlyLinkApp(
                    skyArt = sky, initialScreen = Screen.Settings,
                    initialDropdownOpen = true,
                )
            },
            "settings-en" to {
                FlyLinkApp(
                    skyArt = sky, initialScreen = Screen.Settings,
                    settings = UiSettings(language = UiLanguage.En),
                )
            },
            "settings-high-contrast" to {
                FlyLinkApp(
                    skyArt = sky, initialScreen = Screen.Settings,
                    uiAccessibility = UiAccessibility(
                        reduceMotion = true, highContrast = true,
                        transparencyOff = true,
                    ),
                )
            },
            "no-plan" to { FlyLinkApp(skyArt = sky, initialScreen = Screen.NoPlan, shieldArt = shield) },
        )
        for ((name, content) in cases) {
            renderAndAssertNonBlank(name, 1120, 744, shotsDir, content)
        }

        // Concept 01/02 acceptance sizes (Yi 2026-12-22): the two
        // concept pages at 1536x1024 and the 1280x800 check size,
        // signed in with real-shaped fixture data.
        val conceptCases: List<Triple<String, Int, Int>> = listOf(
            Triple("concept-home-1536", 1536, 1024),
            Triple("concept-account-1536", 1536, 1024),
            Triple("concept-home-1280", 1280, 800),
            Triple("concept-account-1280", 1280, 800),
        )
        for ((name, w, h) in conceptCases) {
            val screen = if ("account" in name) Screen.Account else Screen.Home
            renderAndAssertNonBlank(name, w, h, shotsDir, content = {
                FlyLinkApp(skyArt = sky, initialScreen = screen, account = signedIn)
            })
        }
        // Account page at 125% / 150% display scaling (v0.1.16).
        renderAndAssertNonBlank(
            "account-1120-dpi125", 1400, 930, shotsDir,
            { FlyLinkApp(skyArt = sky, initialScreen = Screen.Account, account = signedIn) },
            density = 1.25f,
        )
        renderAndAssertNonBlank(
            "account-1120-dpi150", 1680, 1116, shotsDir,
            { FlyLinkApp(skyArt = sky, initialScreen = Screen.Account, account = signedIn) },
            density = 1.5f,
        )
        // Settings at the 1280x800 acceptance size.
        renderAndAssertNonBlank("settings-1280", 1280, 800, shotsDir, content = {
            FlyLinkApp(skyArt = sky, initialScreen = Screen.Settings)
        })

        // Smaller window (user resized / small display): key screens
        // must still draw instead of collapsing or crashing.
        val smallCases: List<Pair<String, @androidx.compose.runtime.Composable () -> Unit>> = listOf(
            "small-home" to { FlyLinkApp(skyArt = sky, initialScreen = Screen.Home) },
            "small-login" to { FlyLinkApp(skyArt = sky, initialScreen = Screen.Login, shieldArt = shield, mailArt = mail, account = signedOut) },
            "small-register" to { FlyLinkApp(skyArt = sky, initialScreen = Screen.Register, shieldArt = shield, mailArt = mail) },
            "small-settings" to { FlyLinkApp(skyArt = sky, initialScreen = Screen.Settings) },
            "small-nodes" to { FlyLinkApp(skyArt = sky, initialScreen = Screen.Nodes, account = signedIn) },
            "small-account" to { FlyLinkApp(skyArt = sky, initialScreen = Screen.Account, account = signedIn) },
        )
        for ((name, content) in smallCases) {
            renderAndAssertNonBlank(name, 960, 640, shotsDir, content)
        }

        // Node-page concept sizes: 1536x1024 baseline (auto, rule,
        // drawer open), 1280x800, and the default window at 125% /
        // 150% display scaling (pixel size grows, logical dp stays).
        val ruleSettings = UiSettings(
            split = com.flylink.shared.core.routing.SplitSettings
                .default().copy(
                    mode = com.flylink.shared.core.routing.SplitMode.RULE,
                ),
        )
        renderAndAssertNonBlank(
            "nodes-1536-auto", 1536, 1024, shotsDir,
            { FlyLinkApp(skyArt = sky, initialScreen = Screen.Nodes, account = nodesNotOpen) },
        )
        renderAndAssertNonBlank(
            "nodes-1536-rule", 1536, 1024, shotsDir,
            {
                FlyLinkApp(
                    skyArt = sky, initialScreen = Screen.Nodes,
                    account = nodesNotOpen, settings = ruleSettings,
                )
            },
        )
        renderAndAssertNonBlank(
            "nodes-1536-drawer", 1536, 1024, shotsDir,
            {
                FlyLinkApp(
                    skyArt = sky, initialScreen = Screen.Nodes,
                    account = nodesNotOpen, settings = ruleSettings,
                    initialRuleDrawerOpen = true,
                )
            },
        )
        renderAndAssertNonBlank(
            "nodes-1280-drawer", 1280, 800, shotsDir,
            {
                FlyLinkApp(
                    skyArt = sky, initialScreen = Screen.Nodes,
                    account = nodesNotOpen, settings = ruleSettings,
                    initialRuleDrawerOpen = true,
                )
            },
        )
        renderAndAssertNonBlank(
            "nodes-1120-dpi125", 1400, 930, shotsDir,
            { FlyLinkApp(skyArt = sky, initialScreen = Screen.Nodes, account = nodesNotOpen) },
            density = 1.25f,
        )
        renderAndAssertNonBlank(
            "nodes-1120-dpi150", 1680, 1116, shotsDir,
            {
                FlyLinkApp(
                    skyArt = sky, initialScreen = Screen.Nodes,
                    account = nodesNotOpen, settings = ruleSettings,
                    initialRuleDrawerOpen = true,
                )
            },
            density = 1.5f,
        )

        // Tray left-click popup card at its real window size:
        // connected (green power, timer, flag node, remaining data)
        // and signed-out disconnected (honest empty states).
        val popupCases: List<Pair<String, @androidx.compose.runtime.Composable () -> Unit>> = listOf(
            "tray-popup-connected" to {
                TrayPopupContent(
                    state = ConnectionState.Connected, buttonLabel = "断开",
                    buttonEnabled = true, onPowerClick = {},
                    connectedSeconds = 1116L, connectedNodeId = "fixture-1",
                    account = signedIn,
                    onOpenMain = {}, onOpenNodes = {},
                    onOpenSettings = {}, onExit = {}, skyArt = sky,
                )
            },
            "tray-popup-disconnected" to {
                TrayPopupContent(
                    state = ConnectionState.Disconnected, buttonLabel = "连接",
                    buttonEnabled = true, onPowerClick = {},
                    connectedSeconds = 0L, connectedNodeId = null,
                    account = signedOut,
                    onOpenMain = {}, onOpenNodes = {},
                    onOpenSettings = {}, onExit = {}, skyArt = sky,
                )
            },
            "tray-popup-failed" to {
                TrayPopupContent(
                    state = ConnectionState.Failed("engine"), buttonLabel = "连接",
                    buttonEnabled = true, onPowerClick = {},
                    connectedSeconds = 0L, connectedNodeId = null,
                    account = signedIn,
                    onOpenMain = {}, onOpenNodes = {},
                    onOpenSettings = {}, onExit = {}, skyArt = sky,
                )
            },
        )
        for ((name, content) in popupCases) {
            renderAndAssertNonBlank(name, 380, 580, shotsDir, content)
        }
        // Dropdown menu rows at trigger width: selected
        // transparent light-blue + check, unselected true black.
        renderAndAssertNonBlank(
            "dropdown-menu-rows", 220, 160, shotsDir,
            content = {
                Column(
                    Modifier.padding(16.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color.White)
                        .width(168.dp)
                        .padding(vertical = 6.dp),
                ) {
                    FlinkMenuItem("简体中文", selected = true) {}
                    FlinkMenuItem("English", selected = false) {}
                }
            },
        )
    }

    @Test
    fun trayPopupUsageFractionIsHonest() {
        kotlin.test.assertEquals(0.75f, trayPopupUsageFraction(75, 100, unlimited = false))
        kotlin.test.assertEquals(1f, trayPopupUsageFraction(150, 100, unlimited = false))
        kotlin.test.assertEquals(0f, trayPopupUsageFraction(0, 100, unlimited = false))
        // No honest figure: unlimited, unknown remaining/total, zero total.
        kotlin.test.assertEquals(null, trayPopupUsageFraction(75, 100, unlimited = true))
        kotlin.test.assertEquals(null, trayPopupUsageFraction(null, 100, unlimited = false))
        kotlin.test.assertEquals(null, trayPopupUsageFraction(75, null, unlimited = false))
        kotlin.test.assertEquals(null, trayPopupUsageFraction(75, 0, unlimited = false))
    }

    private fun renderAndAssertNonBlank(
        name: String,
        width: Int,
        height: Int,
        shotsDir: File?,
        content: @androidx.compose.runtime.Composable () -> Unit,
        density: Float = 1f,
    ) {
        val scene = ImageComposeScene(
            width = width, height = height, density = Density(density),
        ) { content() }
        try {
            val image = scene.render()
            val data = image.encodeToData(EncodedImageFormat.PNG)
            assertTrue(data != null && data.size > 1000, "$name PNG encode failed or too small")
            shotsDir?.let { File(it, "$name.png").writeBytes(data.bytes) }

            val bitmap = org.jetbrains.skia.Bitmap()
            bitmap.allocPixels(image.imageInfo)
            assertTrue(image.readPixels(bitmap, 0, 0), "$name readPixels failed")
            val colors = HashSet<Int>()
            var y = 0
            while (y < height) {
                var x = 0
                while (x < width) {
                    colors.add(bitmap.getColor(x, y))
                    x += 8
                }
                y += 8
            }
            assertTrue(colors.size > 8, "$name render looks blank: only ${colors.size} sampled colours")
        } finally {
            scene.close()
        }
    }
}
