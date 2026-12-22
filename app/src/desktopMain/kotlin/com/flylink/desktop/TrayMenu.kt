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
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.awt.image.BufferedImage
import javax.swing.BorderFactory
import javax.swing.JFrame
import javax.swing.JMenuItem
import javax.swing.JPopupMenu
import javax.swing.JSeparator
import javax.swing.SwingUtilities
import javax.swing.UIManager
import javax.swing.event.PopupMenuEvent
import javax.swing.event.PopupMenuListener

/**
 * System-tray icon + right-click menu.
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

/** Everything the tray menu shows, refreshed on every recomposition. */
internal data class TrayMenuLabels(
    val status: String,
    val action: String,
    val actionEnabled: Boolean,
    val open: String,
    val hide: String,
    val exit: String,
)

/**
 * Build the Swing popup fresh for each right-click so labels,
 * language and enabled state are always current. Styled to match
 * the app: white surface, light border, system CJK font.
 */
internal fun buildTrayPopupMenu(
    labels: TrayMenuLabels,
    font: Font,
    onAction: () -> Unit,
    onOpen: () -> Unit,
    onHide: () -> Unit,
    onExit: () -> Unit,
): JPopupMenu {
    val popup = JPopupMenu().apply {
        background = Color.WHITE
        border = BorderFactory.createCompoundBorder(
            BorderFactory.createLineBorder(Color(0xD9, 0xE2, 0xF2)),
            BorderFactory.createEmptyBorder(4, 0, 4, 0),
        )
    }
    fun item(text: String, enabled: Boolean = true, listener: () -> Unit): JMenuItem =
        JMenuItem(text).apply {
            this.font = font
            isEnabled = enabled
            isOpaque = true
            background = Color.WHITE
            foreground = if (enabled) Color(0x1A, 0x23, 0x33) else Color(0x8A, 0x94, 0xA6)
            border = BorderFactory.createEmptyBorder(6, 18, 6, 18)
            addActionListener { listener() }
        }
    fun separator(): JSeparator = JSeparator().apply {
        foreground = Color(0xE3, 0xE9, 0xF5)
        background = Color.WHITE
        isOpaque = true
    }
    popup.add(item(labels.status, enabled = false) {})
    popup.add(item(labels.action, enabled = labels.actionEnabled, listener = onAction))
    popup.add(separator())
    popup.add(item(labels.open, listener = onOpen))
    popup.add(item(labels.hide, listener = onHide))
    popup.add(separator())
    popup.add(item(labels.exit, listener = onExit))
    val preferred = popup.preferredSize
    popup.preferredSize = Dimension(maxOf(preferred.width, 200), preferred.height)
    return popup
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

private class TrayHandle(
    val icon: TrayIcon,
) {
    // 1x1 always-on-top invoker for the Swing menu. Created fresh
    // for each right-click and disposed when the menu closes
    // (Yi 2026-12-22 screenshot-tool fix): no hidden always-on-top
    // window stays resident between menus.
    @Volatile
    var invoker: JFrame? = null

    @Volatile
    var labels: TrayMenuLabels = TrayMenuLabels("", "", false, "", "", "")

    @Volatile
    var popup: JPopupMenu? = null
}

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
    // Yi 2026-12-22: left click opens the main window directly
    // (no popup card); right click keeps the menu below.
    onLeftClick: () -> Unit = onOpen,
    onDoubleClick: () -> Unit = onOpen,
    onRightClick: () -> Unit = {},
) {
    val currentOnAction by rememberUpdatedState(onAction)
    val currentOnOpen by rememberUpdatedState(onOpen)
    val currentOnHide by rememberUpdatedState(onHide)
    val currentOnExit by rememberUpdatedState(onExit)
    val currentOnLeftClick by rememberUpdatedState(onLeftClick)
    val currentOnDoubleClick by rememberUpdatedState(onDoubleClick)
    val currentOnRightClick by rememberUpdatedState(onRightClick)

    val handle = remember {
        if (!systemTraySupported()) return@remember null
        // Native-looking Swing widgets; the explicit item font below
        // still wins over the look-and-feel default.
        try {
            UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName())
        } catch (e: Exception) {
            // Keep the default look-and-feel; font is set explicitly.
        }
        // Same brand mark as the in-app logo (blue rounded square,
        // white F) drawn at tray size, so tray/window/taskbar read
        // as one product instead of a separate shield photo.
        val image = brandTrayImage()
        val font = trayMenuFont()

        val tray = SystemTray.getSystemTray()
        val size = tray.trayIconSize
        val scaled = image.getScaledInstance(
            size.width.coerceAtLeast(16),
            size.height.coerceAtLeast(16),
            java.awt.Image.SCALE_SMOOTH,
        )
        // No AWT PopupMenu attached: right-click is handled below and
        // shows the Swing menu instead (see file header).
        val icon = TrayIcon(scaled, tooltip).apply {
            isImageAutoSize = true
            // No ActionListener: left click opens the main window
            // via the mouse listener below.
        }
        val trayHandle = TrayHandle(icon)

        fun showMenu(click: Point) {
            SwingUtilities.invokeLater {
                trayHandle.popup?.let { if (it.isVisible) it.isVisible = false }
                // Fresh invoker per menu; the previous one was
                // disposed when its menu closed (guard below also
                // covers a stale invisible event racing this open).
                trayHandle.invoker?.dispose()
                val invoker = JFrame().apply {
                    isUndecorated = true
                    type = java.awt.Window.Type.UTILITY
                    isAlwaysOnTop = true
                    setSize(1, 1)
                }
                trayHandle.invoker = invoker
                invoker.addWindowFocusListener(object : WindowAdapter() {
                    override fun windowLostFocus(e: WindowEvent) {
                        trayHandle.popup?.let { if (it.isVisible) it.isVisible = false }
                    }
                })
                val popup = buildTrayPopupMenu(
                    labels = trayHandle.labels,
                    font = font,
                    onAction = { currentOnAction() },
                    onOpen = { currentOnOpen() },
                    onHide = { currentOnHide() },
                    onExit = { currentOnExit() },
                )
                trayHandle.popup = popup
                // Tray clicks arrive in physical pixels on
                // Windows; bounds/placement are logical. Convert
                // first (200% scaling: physical 2160 -> logical
                // 1080), then pick the screen the click actually
                // happened on (multi-monitor taskbars).
                val ge = GraphicsEnvironment.getLocalGraphicsEnvironment()
                val configs = ge.screenDevices.map { it.defaultConfiguration }
                val logicalClick = logicalTrayClickFor(click)
                val gc = configs
                    .firstOrNull { it.bounds.contains(logicalClick) }
                    ?: ge.defaultScreenDevice.defaultConfiguration
                val screenInsets = Toolkit.getDefaultToolkit().getScreenInsets(gc)
                // Realise the popup first so its size is the size
                // it will actually paint at. preferredSize alone
                // under-measures under the Windows look-and-feel /
                // HiDPI scaling, which is how the menu ended up
                // flush past the right/bottom edge even though the
                // clamp math looked right.
                try {
                    popup.pack()
                } catch (e: Exception) {
                    // Fall back to preferredSize below.
                }
                val measured = if (popup.width > 0 && popup.height > 0) {
                    popup.size
                } else {
                    popup.preferredSize
                }
                val location = trayPopupLocation(
                    click = logicalClick,
                    popupSize = measured,
                    screenBounds = gc.bounds,
                    screenInsets = screenInsets,
                )
                popup.addPopupMenuListener(object : PopupMenuListener {
                    override fun popupMenuWillBecomeVisible(e: PopupMenuEvent) {}
                    override fun popupMenuWillBecomeInvisible(e: PopupMenuEvent) {
                        SwingUtilities.invokeLater {
                            // Dispose, do not hide-and-keep. Only
                            // clear the handle if it still points
                            // at this menu's invoker.
                            if (trayHandle.invoker === invoker) {
                                trayHandle.invoker = null
                            }
                            invoker.dispose()
                        }
                    }
                    override fun popupMenuCanceled(e: PopupMenuEvent) {}
                })
                invoker.location = location
                invoker.isVisible = true
                invoker.toFront()
                invoker.requestFocus()
                popup.show(invoker, 0, 0)
                // Final correction with the on-screen size Swing
                // really gave the popup: if it still crosses the
                // usable area, shift it back inside with margin.
                SwingUtilities.invokeLater {
                    if (popup.isVisible) {
                        val corrected = trayPopupLocation(
                            click = logicalClick,
                            popupSize = popup.size,
                            screenBounds = gc.bounds,
                            screenInsets = screenInsets,
                        )
                        if (popup.locationOnScreen != corrected) {
                            popup.setLocation(corrected.x, corrected.y)
                        }
                    }
                }
            }
        }

        icon.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.button != MouseEvent.BUTTON1) return
                trayHandle.popup?.let { if (it.isVisible) it.isVisible = false }
                if (e.clickCount >= 2) {
                    currentOnDoubleClick()
                } else {
                    currentOnLeftClick()
                }
            }

            override fun mouseReleased(e: MouseEvent) {
                if (e.isPopupTrigger || e.button == MouseEvent.BUTTON3) {
                    currentOnRightClick()
                    showMenu(Point(e.x, e.y))
                }
            }

            override fun mousePressed(e: MouseEvent) {
                // macOS/Linux report the popup trigger on press.
                if (e.isPopupTrigger) {
                    currentOnRightClick()
                    showMenu(Point(e.x, e.y))
                }
            }
        })

        try {
            tray.add(icon)
        } catch (e: Exception) {
            return@remember null
        }
        trayHandle
    }

    if (handle != null) {
        SideEffect {
            handle.icon.toolTip = tooltip
            // Read during composition so a language switch in
            // Settings relabels the tray menu too.
            handle.labels = TrayMenuLabels(
                status = statusLabel,
                action = actionLabel,
                actionEnabled = actionEnabled,
                open = tr("打开 FlinkVPN", "Open FlinkVPN"),
                hide = tr("隐藏到托盘", "Hide to tray"),
                exit = tr("退出", "Exit"),
            )
        }
        DisposableEffect(handle) {
            onDispose {
                try {
                    handle.popup?.isVisible = false
                    handle.invoker?.dispose()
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
