package com.flylink.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import java.awt.Color
import java.awt.Dimension
import java.awt.Font
import java.awt.GraphicsEnvironment
import java.awt.Insets
import java.awt.Point
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.SystemTray
import java.awt.Toolkit
import java.awt.TrayIcon
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.image.BufferedImage

/**
 * System-tray icon: left click opens, right click quick popup.
 *
 * The menu is a Swing [JPopupMenu], NOT an AWT [java.awt.PopupMenu].
 * Why: on Windows the AWT tray popup is a native menu whose peer
 * ignores MenuComponent.setFont — PR #19 set an explicit Microsoft
 * YaHei font on the popup and every item, YaHei is installed on the
 * test machine (en-US Windows), and Yi's retest still showed every
 * Chinese label as tofu boxes while English rendered fine. The
 * native menu simply never honours the requested font, and its
 * locale-default font on en-US has no CJK glyphs or fallback.
 * Swing paints the menu itself, so the explicit system CJK font
 * below is actually used, whatever the OS locale. The Compose/Skia
 * main window always showed Chinese fine for the same reason: it
 * does its own text rendering with font fallback.
 */

/**
 * CJK-capable families to try, in order, per platform.
 *
 * Deliberately NOT the shared Compose table (FlinkType.kt): that
 * table puts Segoe UI Variable Text first on Windows (interactive
 *稿 stack) and Compose/Skia falls back to YaHei for Chinese, but
 * a Swing/AWT Font is a single family with NO fallback — Segoe
 * has no CJK glyphs, so every Chinese tray-menu label painted as
 * tofu boxes while "FlinkVPN" rendered fine (Yi 2026-12-22
 * screenshot). The tray menu must pick a CJK family first.
 */
internal fun trayFontCandidates(osName: String): List<String> = when {
    osName.contains("win", ignoreCase = true) -> listOf(
        "Noto Sans SC",
        "Microsoft YaHei UI",
        "Microsoft YaHei",
        "SimSun",
        "NSimSun",
    )
    else -> FlinkFontCandidates.forOs(osName)
}

/**
 * First candidate actually installed, or null to keep the logical
 * default (Font.SANS_SERIF) when none is present.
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
    // Register the bundled Noto Sans SC so the tray menu uses
    // the same family as the app (Yi 2026-12-22), not YaHei.
    try {
        bundledNotoSansScFile()?.let { file ->
            GraphicsEnvironment.getLocalGraphicsEnvironment()
                .registerFont(Font.createFont(Font.TRUETYPE_FONT, file))
        }
    } catch (e: Exception) {
        // Fall through to installed CJK families below.
    }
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
    // Size aligned to the FlinkType.Small token (13) so tray text
    // matches the app's small text. AWT Font construction is the
    // one place outside FlinkType.kt allowed to name a size —
    // Swing cannot consume a Compose TextStyle.
    return Font(family ?: Font.SANS_SERIF, Font.PLAIN, FlinkType.Small.fontSize.value.toInt())
}

internal fun systemTraySupported(): Boolean = try {
    SystemTray.isSupported()
} catch (e: Exception) {
    false
}

/**
 * Convert a tray click to logical (Java) coordinates.
 *
 * On Windows the tray MouseEvent reports PHYSICAL pixels, while
 * GraphicsConfiguration.bounds and popup placement use LOGICAL
 * coordinates scaled by the display factor. lucky runs 200%
 * scaling (2880x1920 physical, 1440x960 logical): a click at
 * physical x=2160 fed straight into the placement math is far
 * past the logical screen width, so clamping jammed the menu
 * into the bottom-right corner, far from the icon — PR #21's
 * margin only moved it 8px off the edge (Yi: 没修好).
 *
 * If the click already falls inside some screen's logical
 * bounds it is used as-is (100% scaling, macOS/Linux). Otherwise
 * it is matched against each screen's physical bounds
 * (logical bounds x scale) and divided back to logical.
 */
internal fun logicalTrayClick(
    click: Point,
    screens: List<Pair<Rectangle, Double>>,
): Point {
    if (screens.any { (bounds, _) -> bounds.contains(click) }) return click
    for ((bounds, scale) in screens) {
        if (scale <= 0.0 || scale == 1.0) continue
        val physical = Rectangle(
            Math.round(bounds.x * scale).toInt(),
            Math.round(bounds.y * scale).toInt(),
            Math.round(bounds.width * scale).toInt(),
            Math.round(bounds.height * scale).toInt(),
        )
        if (physical.contains(click)) {
            return Point(
                bounds.x + Math.round((click.x - physical.x) / scale).toInt(),
                bounds.y + Math.round((click.y - physical.y) / scale).toInt(),
            )
        }
    }
    // No screen matched either space (odd multi-monitor layout):
    // fall back to the first screen's scale so placement at
    // least lands in logical space and clamps on-screen.
    val scale = screens.firstOrNull()?.second ?: 1.0
    return if (scale > 0.0 && scale != 1.0) {
        Point(
            Math.round(click.x / scale).toInt(),
            Math.round(click.y / scale).toInt(),
        )
    } else {
        click
    }
}

/** Gap kept between the popup and the screen edge / tray icon. */
internal const val TRAY_POPUP_MARGIN = 8

/**
 * Where to show the popup for a tray click.
 *
 * Anchored to the tray icon, not the raw click corner: the menu's
 * right edge aligns just past the click point (tray icons sit at
 * the right end of the taskbar, so the menu grows leftwards from
 * the icon like native tray menus) and it opens above the icon
 * with a small gap when there is not room below (the usual
 * taskbar case). The result is clamped inside the usable screen
 * area with [TRAY_POPUP_MARGIN] to spare on every side, so the
 * menu never sits flush against — or past — the right/bottom
 * screen edge. (Yi's screenshot: the old left-edge-at-click
 * placement plus right-edge clamping left the menu jammed into
 * the bottom-right corner,贴边溢出.)
 */
internal fun trayPopupLocation(
    click: Point,
    popupSize: Dimension,
    screenBounds: Rectangle,
    screenInsets: Insets,
): Point {
    val usable = Rectangle(
        screenBounds.x + screenInsets.left,
        screenBounds.y + screenInsets.top,
        screenBounds.width - screenInsets.left - screenInsets.right,
        screenBounds.height - screenInsets.top - screenInsets.bottom,
    )
    // Right edge just past the click (half a tray icon), so the
    // menu body sits above/left of the icon instead of extending
    // rightwards off the taskbar corner.
    var x = click.x + 16 - popupSize.width
    var y = if (click.y + TRAY_POPUP_MARGIN + popupSize.height >
        usable.y + usable.height - TRAY_POPUP_MARGIN
    ) {
        // No room below: open above the icon. Bottom edge a gap
        // above the click, and never below the usable area's
        // bottom (the taskbar top) — the click itself is inside
        // the taskbar, so click-relative alone still overlaps it.
        minOf(
            click.y - TRAY_POPUP_MARGIN,
            usable.y + usable.height - TRAY_POPUP_MARGIN,
        ) - popupSize.height
    } else {
        click.y + TRAY_POPUP_MARGIN
    }
    x = x.coerceIn(
        usable.x + TRAY_POPUP_MARGIN,
        maxOf(
            usable.x + TRAY_POPUP_MARGIN,
            usable.x + usable.width - TRAY_POPUP_MARGIN - popupSize.width,
        ),
    )
    y = y.coerceIn(
        usable.y + TRAY_POPUP_MARGIN,
        maxOf(
            usable.y + TRAY_POPUP_MARGIN,
            usable.y + usable.height - TRAY_POPUP_MARGIN - popupSize.height,
        ),
    )
    return Point(x, y)
}

/** Logical click point for a raw tray mouse event (see [logicalTrayClick]). */
internal fun logicalTrayClickFor(click: Point): Point {
    val ge = GraphicsEnvironment.getLocalGraphicsEnvironment()
    val configs = ge.screenDevices.map { it.defaultConfiguration }
    return logicalTrayClick(
        click,
        configs.map { it.bounds to it.defaultTransform.scaleX },
    )
}

/**
 * Where to place the left-click popup card for a logical tray
 * click: same anchoring/clamping as the right-click menu, on the
 * screen the click happened on.
 */
internal fun trayPopupWindowLocation(click: Point, popupSize: Dimension): Point {
    val ge = GraphicsEnvironment.getLocalGraphicsEnvironment()
    val configs = ge.screenDevices.map { it.defaultConfiguration }
    val gc = configs.firstOrNull { it.bounds.contains(click) }
        ?: ge.defaultScreenDevice.defaultConfiguration
    return trayPopupLocation(
        click = click,
        popupSize = popupSize,
        screenBounds = gc.bounds,
        screenInsets = Toolkit.getDefaultToolkit().getScreenInsets(gc),
    )
}

private class TrayHandle(val icon: TrayIcon)

/**
 * Tray behaviour (Yi 2026-12-22): left click opens/wakes the
 * main window; right click toggles the Compose quick popup
 * card (TrayPopupContent) anchored above the icon — no menu
 * list any more. The popup window itself lives in Main so it
 * reads live connection/account state.
 */
@Composable
internal fun FlyLinkTray(
    tooltip: String,
    onLeftClick: () -> Unit,
    onDoubleClick: () -> Unit = onLeftClick,
    onRightClickPopup: (Point) -> Unit,
) {
    val currentOnLeftClick by rememberUpdatedState(onLeftClick)
    val currentOnDoubleClick by rememberUpdatedState(onDoubleClick)
    val currentOnRightClickPopup by rememberUpdatedState(onRightClickPopup)
    val handle = remember {
        if (!systemTraySupported()) return@remember null
        val image = brandTrayImage()
        val tray = SystemTray.getSystemTray()
        val size = tray.trayIconSize
        val scaled = image.getScaledInstance(
            size.width.coerceAtLeast(16),
            size.height.coerceAtLeast(16),
            java.awt.Image.SCALE_SMOOTH,
        )
        val icon = TrayIcon(scaled, tooltip).apply {
            isImageAutoSize = true
        }
        icon.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.button != MouseEvent.BUTTON1) return
                if (e.clickCount >= 2) {
                    currentOnDoubleClick()
                } else {
                    currentOnLeftClick()
                }
            }

            override fun mouseReleased(e: MouseEvent) {
                if (e.isPopupTrigger || e.button == MouseEvent.BUTTON3) {
                    // Physical -> logical for DPI-correct anchoring.
                    currentOnRightClickPopup(
                        logicalTrayClickFor(Point(e.x, e.y)),
                    )
                }
            }

            override fun mousePressed(e: MouseEvent) {
                if (e.isPopupTrigger) {
                    currentOnRightClickPopup(
                        logicalTrayClickFor(Point(e.x, e.y)),
                    )
                }
            }
        })
        try {
            tray.add(icon)
        } catch (e: Exception) {
            return@remember null
        }
        TrayHandle(icon)
    }
    if (handle != null) {
        SideEffect { handle.icon.toolTip = tooltip }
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
    // Official FlinkVPN gradient F (site favicon.svg / mark.svg,
    // Yi 2026-12-22) — never the old pure-blue tile + white "F".
    // Bundled as a classpath resource generated from that source.
    try {
        val stream = object {}.javaClass
            .getResourceAsStream("/icon/flinkvpn-64.png")
        if (stream != null) {
            stream.use {
                val img = javax.imageio.ImageIO.read(it)
                if (img != null) return img
            }
        }
    } catch (e: Exception) {
        // Fall through to the transparent placeholder below.
    }
    return BufferedImage(64, 64, BufferedImage.TYPE_INT_ARGB)
}
