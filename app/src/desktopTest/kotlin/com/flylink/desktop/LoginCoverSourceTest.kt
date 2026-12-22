package com.flylink.desktop

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Login cover guard (Yi 2026-12-22): the dual-entry rework only
 * added the 订阅链接 tab — it must not replace the early complete
 * shield cover (concept 01) with the three-step list. Login and
 * register/verify/reset share one AuthCover; both login tabs keep
 * it, only the right column switches. Visual proof is the CI
 * render set (login / login-sub-link / small-login); this pins
 * the source contract.
 */
class LoginCoverSourceTest {

    private fun appSource(): String {
        val rel = "src/commonMain/kotlin/com/flylink/desktop/App.kt"
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            val f = File(dir, rel)
            if (f.isFile) return f.readText().replace("\r\n", "\n")
            val appF = File(dir, "app/$rel")
            if (appF.isFile) return appF.readText().replace("\r\n", "\n")
            dir = dir.parentFile
        }
        error("could not locate $rel")
    }

    @Test
    fun loginKeepsShieldCoverAndSubLinkTab() {
        val app = appSource()
        // One shared cover, used by login and the other auth screens.
        assertTrue("private fun AuthCover(" in app)
        assertTrue("shieldArt," in app)
        assertTrue("mailArt ?: shieldArt" in app)
        // Subscription-link entry stays.
        assertTrue("AuthTabs(" in app)
        assertTrue("SubLinkForm(" in app)
        // The three-step list that replaced the cover is gone.
        assertFalse("同步订阅节点" in app)
        assertFalse("tr(\"粘贴订阅链接\"" in app)
    }

    @Test
    fun loginAndRegisterHaveNoBackLink() {
        val app = appSource()
        // Yi 2026-12-22: 登录和注册删掉「返回上一页」; concept
        // audit same day: verify/reset also have no top back link
        // (01/02/03/05), only their bottom return links.
        assertFalse("返回上一页" in app)
        assertTrue("← 返回修改邮箱" in app)
        assertTrue("← 返回登录" in app)
        val loginLayout = app.substringAfter("private fun LoginLayout(")
            .substringBefore("/** 账号登录")
        assertFalse("onBack" in loginLayout)
    }

    @Test
    fun loginFormShowsNoSubLinkReceipt() {
        val app = appSource()
        // Yi 2026-12-22: the stale "已导入 N 个节点" import receipt
        // must not surface on the account login form. The notice is
        // gated to account-source state (SubLinkForm mirrors it);
        // the controller no longer mints the receipt at all.
        val loginForm = app.substringAfter("private fun LoginForm(")
            .substringBefore("private fun TitleBarLogoButton(")
        assertTrue(
            "if (account.source != NodeSource.SUBSCRIPTION_LINK)" in loginForm,
        )
        assertFalse("已导入" in app)
    }

    @Test
    fun authScreensMatchOriginalConcept() {
        val app = appSource()
        // Per-screen cover titles (concept 01/02/03/05).
        assertTrue("安全连接，" in app)
        assertTrue("一个账户，" in app)
        assertTrue("重设密码，" in app)
        // Login right-column title restored; register steps and
        // password hint; official entries logo-only in title strip.
        assertTrue("欢迎回来" in app)
        assertTrue("AuthSteps(current = 0)" in app)
        assertTrue("AuthSteps(current = 1)" in app)
        assertTrue("至少 8 位，包含大写字母、数字和符号" in app)
        assertTrue("TitleBarOfficialIcons" in app)
        // No fake verification: the client sends/checks no codes.
        assertFalse("完成验证" in app)
        assertFalse("发送邮箱验证码" in app)
    }
}
