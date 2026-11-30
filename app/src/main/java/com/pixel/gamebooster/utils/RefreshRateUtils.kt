package com.pixel.gamebooster.utils

import android.content.Context
import android.hardware.display.DisplayManager
import android.view.Display
import kotlin.math.roundToInt

object RefreshRateUtils {
    private const val FALLBACK_REFRESH_RATE = 120

    const val CLEAR_PREFERRED_DISPLAY_MODE_COMMAND = "cmd display clear-user-preferred-display-mode 0"

    private fun defaultDisplay(context: Context): Display? =
        (context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager)?.getDisplay(Display.DEFAULT_DISPLAY)

    /**
     * Highest refresh rate the panel supports at its current resolution (e.g. 90 on a
     * Pixel 7a, 120 on a Pixel 8 Pro), so the lock never asks for a mode that doesn't exist.
     */
    fun highestRefreshRate(context: Context): Int {
        val display = defaultDisplay(context) ?: return FALLBACK_REFRESH_RATE
        val current = display.mode
        val rate = runCatching {
            display.supportedModes
                .filter { it.physicalWidth == current.physicalWidth && it.physicalHeight == current.physicalHeight }
                .maxOfOrNull { it.refreshRate }
        }.getOrNull()
        return rate?.roundToInt()?.takeIf { it > 0 } ?: FALLBACK_REFRESH_RATE
    }

    /** `cmd display` call that pins the panel to [rate] at its current resolution. */
    fun lockPreferredDisplayModeCommand(context: Context, rate: Int): String {
        val mode = defaultDisplay(context)?.mode
        val width = mode?.physicalWidth ?: 1080
        val height = mode?.physicalHeight ?: 2400
        // cmd display set-user-preferred-display-mode <width> <height> <refreshRate> <displayId>
        return "cmd display set-user-preferred-display-mode $width $height $rate 0"
    }
}
