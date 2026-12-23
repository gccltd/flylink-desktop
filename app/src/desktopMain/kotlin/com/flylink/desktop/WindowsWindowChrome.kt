package com.flylink.desktop

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.IntByReference
import java.awt.Window

/**
 * Native Windows window chrome for the main window.
 *
 * The main window used to be a transparent Compose window so the
 * 22dp rounded liquid-glass shell could float over the desktop.
 * With FlyLink open, the Windows snipping tool (Win+Shift+S) and
 * PrintScreen stopped working while they worked with no FlyLink
 * window present (Yi, 2026-12-22) — a permanently resident
 * transparent (layered) top-level window is the prime suspect,
 * so the main window is opaque now and the rounded corners come
 * from DWM instead:
 *
 *  - DWMWA_WINDOW_CORNER_PREFERENCE = DWMWCP_ROUND while
 *    floating (arc increased, Yi 2026-12-22 evening; the line
 *    wrap still defines the edge), DWMWCP_DONOTROUND while
 *    maximized (square, flush to edges).
 *  - DWMWA_BORDER_COLOR = the app's light line colour so the
 *    native edge matches the glass stroke instead of the system
 *    accent.
 *
 * Both attributes exist on Windows 11 only. On Windows 10 (or any
 * non-Windows host) DwmSetWindowAttribute simply fails / is never
 * called and the window keeps square corners — degraded, never a
 * crash. Every failure here is swallowed for the same reason:
 * corner rounding must never take the app down.
 */
internal interface DwmApi : Library {
    fun DwmSetWindowAttribute(
        hwnd: Pointer,
        attribute: Int,
        value: IntByReference,
        valueSize: Int,
    ): Int
}

// DWMWINDOWATTRIBUTE values (dwmapi.h).
internal const val DWMWA_WINDOW_CORNER_PREFERENCE = 33
internal const val DWMWA_BORDER_COLOR = 34
internal const val DWMWA_SYSTEMBACKDROP_TYPE = 38
// DWMSBT_TRANSIENTWINDOW: real DWM acrylic blur behind window.
internal const val DWMSBT_TRANSIENTWINDOW = 3

// DWM_WINDOW_CORNER_PREFERENCE values.
internal const val DWMWCP_DONOTROUND = 1
internal const val DWMWCP_ROUND = 2
internal const val DWMWCP_ROUNDSMALL = 3

/** COLORREF (0x00BBGGRR) for the light line #D9E4F2. */
internal const val DWM_BORDER_COLORREF = 0x00F2E4D9

internal fun dwmCornerPreference(maximized: Boolean): Int =
    if (maximized) DWMWCP_DONOTROUND else DWMWCP_ROUND

private val dwmApi: DwmApi? by lazy {
    try {
        Native.load("dwmapi", DwmApi::class.java)
    } catch (e: Throwable) {
        null
    }
}

internal fun isWindowsHost(
    osName: String = System.getProperty("os.name") ?: "",
): Boolean = osName.contains("windows", ignoreCase = true)

/**
 * Ask DWM for native rounded corners (floating) / square corners
 * (maximized) plus the light border colour. Safe to call on every
 * placement change and on every host; no-op off Windows.
 */
internal fun applyWindowsWindowChrome(window: Window, maximized: Boolean) {
    if (!isWindowsHost()) return
    try {
        val api = dwmApi ?: return
        // JNA maps an AWT component to its HWND on Windows.
        val hwndId = Native.getComponentID(window)
        if (hwndId == 0L) return
        val hwnd = Pointer.createConstant(hwndId)
        api.DwmSetWindowAttribute(
            hwnd,
            DWMWA_WINDOW_CORNER_PREFERENCE,
            IntByReference(dwmCornerPreference(maximized)),
            4,
        )
        api.DwmSetWindowAttribute(
            hwnd,
            DWMWA_SYSTEMBACKDROP_TYPE,
            IntByReference(DWMSBT_TRANSIENTWINDOW),
            4,
        )
        api.DwmSetWindowAttribute(
            hwnd,
            DWMWA_BORDER_COLOR,
            IntByReference(DWM_BORDER_COLORREF),
            4,
        )
    } catch (e: Throwable) {
        // Win10 / missing dwmapi / unrealised peer: square corners.
    }
}
