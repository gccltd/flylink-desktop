package com.flylink.desktop

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * "通过 FlinkVPN 登录" capsule guard (Yi-approved concept
 * 2026-12-22, designed from the original logo): hairline
 * capsule, white fill, 1dp cyan -> blue -> violet gradient
 * outline, original gradient F mark, black 500 text with
 * "FlinkVPN" in gradient italic. The login buttons are
 * lowered to 46dp (concept was 52) and match each other.
 * The old square "在用户中心登录" outlined button is gone,
 * including the retry prompts that named it.
 */
class FlinkLoginButtonSourceTest {

    private fun source(rel: String): String {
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
    fun capsuleButtonMatchesConcept() {
        val app = source("src/commonMain/kotlin/com/flylink/desktop/App.kt")
        val webLogin = source(
            "src/desktopMain/kotlin/com/flylink/desktop/account/DesktopWebLogin.kt",
        )
        // Capsule: full radius, 46dp, gradient hairline, F mark.
        assertTrue("private fun FlinkLoginButton(" in app)
        assertTrue("RoundedCornerShape(999.dp)" in app)
        assertTrue("BorderStroke(1.dp, gradient)" in app)
        assertTrue(
            "listOf(Color(0xFF00D4FF), Color(0xFF006EFF), Color(0xFF6E00FF))" in app,
        )
        // Label parts: black 通过/登录 + gradient italic FlinkVPN.
        assertTrue("tr(\"通过 \", \"Sign in with \")" in app)
        assertTrue("append(\"FlinkVPN\")" in app)
        assertTrue("tr(\" 登录\", \"\")" in app)
        assertTrue("FontWeight(800)" in app)
        assertTrue("FontStyle.Italic" in app)
        // Waiting state keeps the capsule, disabled.
        assertTrue("waiting = account.webLoginWaiting" in app)
        assertTrue("等待浏览器确认…请在用户中心点确认" in app)
        // Login primary lowered to the same 46dp.
        assertTrue("heightDp = 46" in app)
        // Old square button name is gone everywhere user-facing.
        assertFalse("在用户中心登录" in app)
        assertFalse("在用户中心登录" in webLogin)
        assertTrue("请重新点“通过 FlinkVPN 登录”" in webLogin)
    }
}
