package com.flylink.desktop

import androidx.compose.ui.text.font.FontFamily

/**
 * Android actual: unchanged platform system sans-serif. The
 * desktop font unification (explicit YaHei UI / PingFang SC /
 * Noto Sans CJK SC) is a desktop change; Android behaviour is
 * deliberately not altered by it. This file exists only so the
 * common expect has an Android actual for the shared library
 * target.
 */
actual fun flinkSystemFontFamily(): FontFamily = FontFamily.SansSerif
