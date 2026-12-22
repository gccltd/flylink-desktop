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
        assertTrue("AuthCover(shieldArt," in app)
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
        // Yi 2026-12-22: 登录和注册删掉「返回上一页」. The one
        // remaining occurrence is the shared verify/reset header,
        // guarded off for register; login's own layout has none.
        assertTrue(app.split("‹ 返回上一页").size == 2)
        assertTrue("if (screen != Screen.Register)" in app)
        val loginLayout = app.substringAfter("private fun LoginLayout(")
            .substringBefore("/** 账号登录")
        assertFalse("返回上一页" in loginLayout)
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
}
