package com.flylink.desktop

import com.flylink.shared.core.ConnectionState
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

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
}
