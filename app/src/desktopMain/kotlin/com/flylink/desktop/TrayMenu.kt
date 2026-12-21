package com.flylink.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import java.awt.Font
import java.awt.GraphicsEnvironment
import java.awt.MenuItem
import java.awt.PopupMenu
import java.awt.SystemTray
import java.awt.TrayIcon
import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage

/**
 * System-tray icon + right-click menu, built directly on AWT
 * instead of Compose's Tray.
 *
 * Why not Compose Tray: it creates an AWT PopupMenu but exposes no
 * way to set the menu font. AWT's default logical font follows the
 * OS locale — on an en-US Windows install it resolves to a Latin
 * font with no CJK glyphs and no fallback for native popup menus,
 * so every Chinese menu label rendered as tofu boxes (Yi's
 * 2026-12-20 screenshot) while the Compose/Skia main window, which
 * does font fallback, showed Chinese fine. Setting an explicit
 * CJK-capable font on the popup and each item fixes the menu
 * regardless of system locale.
 */

/** CJK-capable families to try, in order, per platform. */
internal fun trayFontCandidates(osName: String): List<String> = when {
    osName.contains("win", ignoreCase = true) -> listOf(
        "Microsoft YaHei UI",
        "Microsoft YaHei",
        "SimSun",
        "NSimSun",
    )
    osName.contains("mac", ignoreCase = true) -> listOf(
        "PingFang SC",
        "Hiragino Sans GB",
        "STHeiti",
    )
    else -> listOf(
        "Noto Sans CJK SC",
        "Noto Sans SC",
        "WenQuanYi Micro Hei",
        "WenQuanYi Zen Hei",
    )
}

/**
 * First candidate actually installed, or null to keep the AWT
 * logical default (Font.SANS_SERIF) when none is present.
 */
internal fun chooseTrayFontFamily(
    osName: String,
    availableFamilies: Set<String>,
): String? {
    val byLowerCase = availableFamilies.associateBy { it.lowercase() }
    return trayFontCandidates(osName)
        .firstNotNullOfOrNull { byLowerCase[it.lowercase()] }
}

internal fun trayMenuFont(): Font {
    val available = try {
        GraphicsEnvironment.getLocalGraphicsEnvironment()
            .availableFontFamilyNames.toSet()
    } catch (e: Exception) {
        emptySet()
    }
    val family = chooseTrayFontFamily(
        System.getProperty("os.name") ?: "",
        available,
    )
    return Font(family ?: Font.SANS_SERIF, Font.PLAIN, 12)
}

internal fun systemTraySupported(): Boolean = try {
    SystemTray.isSupported()
} catch (e: Exception) {
    false
}

private class TrayHandle(
    val icon: TrayIcon,
    val statusItem: MenuItem,
    val actionItem: MenuItem,
    val openItem: MenuItem,
    val hideItem: MenuItem,
    val exitItem: MenuItem,
)

@Composable
internal fun FlyLinkTray(
    tooltip: String,
    statusLabel: String,
    actionLabel: String,
    actionEnabled: Boolean,
    onAction: () -> Unit,
    onOpen: () -> Unit,
    onHide: () -> Unit,
    onExit: () -> Unit,
) {
    val currentOnAction by rememberUpdatedState(onAction)
    val currentOnOpen by rememberUpdatedState(onOpen)
    val currentOnHide by rememberUpdatedState(onHide)
    val currentOnExit by rememberUpdatedState(onExit)

    val handle = remember {
        if (!systemTraySupported()) return@remember null
        // Same brand mark as the in-app logo (blue rounded square,
        // white F) drawn at tray size, so tray/window/taskbar read
        // as one product instead of a separate shield photo.
        val image = brandTrayImage()

        val font = trayMenuFont()
        fun item(label: String, listener: () -> Unit): MenuItem =
            MenuItem(label).apply {
                setFont(font)
                addActionListener { listener() }
            }

        val statusItem = item("", {})
        statusItem.isEnabled = false
        val actionItem = item("") { currentOnAction() }
        val openItem = item("") { currentOnOpen() }
        val hideItem = item("") { currentOnHide() }
        val exitItem = item("") { currentOnExit() }
        val popup = PopupMenu().apply {
            setFont(font)
            add(statusItem)
            add(actionItem)
            addSeparator()
            add(openItem)
            add(hideItem)
            addSeparator()
            add(exitItem)
        }

        val tray = SystemTray.getSystemTray()
        val size = tray.trayIconSize
        val scaled = image.getScaledInstance(
            size.width.coerceAtLeast(16),
            size.height.coerceAtLeast(16),
            java.awt.Image.SCALE_SMOOTH,
        )
        val icon = TrayIcon(scaled, tooltip, popup).apply {
            isImageAutoSize = true
            addActionListener { currentOnOpen() }
        }
        try {
            tray.add(icon)
        } catch (e: Exception) {
            return@remember null
        }
        TrayHandle(icon, statusItem, actionItem, openItem, hideItem, exitItem)
    }

    if (handle != null) {
        SideEffect {
            handle.icon.toolTip = tooltip
            handle.statusItem.label = statusLabel
            handle.actionItem.label = actionLabel
            handle.actionItem.isEnabled = actionEnabled
            // Read during composition so a language switch in
            // Settings relabels the native menu too.
            handle.openItem.label = tr("打开 FlinkVPN", "Open FlinkVPN")
            handle.hideItem.label = tr("隐藏到托盘", "Hide to tray")
            handle.exitItem.label = tr("退出", "Exit")
        }
        DisposableEffect(handle) {
            onDispose {
                try {
                    SystemTray.getSystemTray().remove(handle.icon)
                } catch (e: Exception) {
                    // Tray already gone (shutdown): nothing to clean.
                }
            }
        }
    }
}

private fun brandTrayImage(): BufferedImage {
    val size = 64
    val image = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB)
    val g = image.createGraphics()
    g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
    g.color = Color(0x15, 0x5C, 0xFF)
    g.fillRoundRect(0, 0, size, size, 16, 16)
    g.color = Color.WHITE
    g.font = Font(Font.SANS_SERIF, Font.BOLD, 40)
    val metrics = g.fontMetrics
    g.drawString(
        "F",
        (size - metrics.stringWidth("F")) / 2,
        (size - metrics.height) / 2 + metrics.ascent,
    )
    g.dispose()
    return image
}
