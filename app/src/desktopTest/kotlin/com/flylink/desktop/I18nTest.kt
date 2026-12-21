package com.flylink.desktop

import com.flylink.shared.core.ConnectionState
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class I18nTest {

    @AfterTest
    fun resetLanguage() {
        LanguageState.current = UiLanguage.Zh
    }

    @Test
    fun trFollowsCurrentLanguage() {
        LanguageState.current = UiLanguage.Zh
        assertEquals("系统设置", tr("系统设置", "Settings"))
        LanguageState.current = UiLanguage.En
        assertEquals("Settings", tr("系统设置", "Settings"))
    }

    @Test
    fun stateAndButtonLabelsLocalize() {
        LanguageState.current = UiLanguage.En
        assertEquals("Not connected", ConnectionState.Disconnected.localizedLabel())
        assertEquals("Connected", ConnectionState.Connected.localizedLabel())
        assertEquals("Connect", localizedButtonLabel("连接"))
        assertEquals("Disconnect", localizedButtonLabel("断开"))
    }

    @Test
    fun failureHintIsUserWordingInBothLanguages() {
        LanguageState.current = UiLanguage.Zh
        val zh = localizedFailureHint("本机连接服务没有响应，请重启 FlinkVPN 后再试。")
        assertTrue(zh.contains("连接服务未启动"))
        assertFalse(zh.contains("切换节点"))
        assertFalse(zh.contains("引擎"))
        LanguageState.current = UiLanguage.En
        val en = localizedFailureHint("本机连接服务没有响应，请重启 FlinkVPN 后再试。")
        assertTrue(en.contains("connection service is not running"))
        assertTrue(
            localizedFailureHint("节点连接超时").contains("switch nodes"),
        )
    }
}
