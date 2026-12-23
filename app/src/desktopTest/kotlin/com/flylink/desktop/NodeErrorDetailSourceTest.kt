package com.flylink.desktop

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Node-page failure detail (v0.1.12): after the v0.1.11 capsule
 * update a third-party node still could not connect and the node
 * page only showed the generic "连接失败，可重试或切换节点" with
 * no error code, while Home showed the specific note. Pin the
 * source contract: NodesScreen receives the same note as Home and
 * its failure banner shows it (plain cause + error code), falling
 * back to the localized hint only for blank/standing copy.
 */
class NodeErrorDetailSourceTest {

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
    fun nodesScreenShowsSpecificFailureNoteWithCode() {
        val app = source("src/commonMain/kotlin/com/flylink/desktop/App.kt")
        // Call site passes the same note Home receives.
        assertTrue("Screen.Nodes -> NodesScreen(\n                                note = note," in app)
        assertTrue("private fun NodesScreen(\n    note: String," in app)
        // Banner prefers the specific note, hint only as fallback.
        assertTrue(
            "failureNote ?: localizedFailureHint(connectionState.reason)" in app,
        )
        // The generic shared-core hint no longer drives this banner.
        assertTrue("connectionFailureHint(connectionState.reason)" !in app)
    }

    @Test
    fun helperCategoriesHavePlainWording() {
        val ec = source(
            "src/desktopMain/kotlin/com/flylink/desktop/EngineController.kt",
        )
        for (code in listOf(
            "ENGINE_HEALTH_FAILED", "ENGINE_START_FAILED",
            "ENGINE_BINARY_MISSING", "ENGINE_BINARY_HASH_MISMATCH",
            "TUN_FAILED", "TUN_MODE_UNSUPPORTED",
            "NETTX_FAILED", "GATEWAY_DISCOVERY_FAILED",
            "RECOVERY_REQUIRED", "KILL_SWITCH_NOT_ENABLED",
            "ENGINE_ALREADY_CONNECTED", "CONFIG_PROJECTION_INVALID",
        )) {
            assertTrue("\"$code\"" in ec, "$code not classified")
        }
        assertTrue("服务器返回的连接信息不完整（节点地址未解析）" in ec)
    }
}
