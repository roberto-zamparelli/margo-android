// SPDX-License-Identifier: AGPL-3.0-or-later
package io.github.robertozamparelli.margo.pdf

import android.graphics.Color

/** Colours and sizes shared with desktop Margo (margo.py); keep them identical. */
object Style {
    /** Marks and drawing: yellow, green, blue, pink, orange, red (keys 1–6). */
    val HIGHLIGHT_COLORS: List<Pair<String, FloatArray>> = listOf(
        "yellow" to floatArrayOf(1.0f, 0.85f, 0.1f),
        "green" to floatArrayOf(0.45f, 0.9f, 0.35f),
        "blue" to floatArrayOf(0.45f, 0.75f, 1.0f),
        "pink" to floatArrayOf(1.0f, 0.55f, 0.8f),
        "orange" to floatArrayOf(1.0f, 0.6f, 0.2f),
        "red" to floatArrayOf(0.85f, 0.1f, 0.1f),
    )

    /** Comments: red (default), black, blue. */
    val COMMENT_COLORS: List<Pair<String, FloatArray>> = listOf(
        "red" to floatArrayOf(0.78f, 0.0f, 0.0f),
        "black" to floatArrayOf(0.10f, 0.10f, 0.10f),
        "blue" to floatArrayOf(0.05f, 0.25f, 0.75f),
    )

    const val INK_WIDTH = 1.0f          // pt
    const val HIGHLIGHT_LIGHTEN = 0.5f  // 0 = full colour, 1 = white
    const val HOLD_MS = 500L            // holding the pen still this long straightens a stroke

    /** Default colour index per mark style / drawing, as on the desktop. */
    const val DEFAULT_HIGHLIGHT = 0     // yellow
    const val DEFAULT_LINE_MARK = 5     // red, for underline / strike out / wavy
    const val DEFAULT_DRAW = 5          // red

    /** Mix a colour with white (highlights look better pale). */
    fun lighter(rgb: FloatArray, k: Float = HIGHLIGHT_LIGHTEN) =
        FloatArray(3) { rgb[it] + (1f - rgb[it]) * k }

    fun argb(rgb: FloatArray, alpha: Int = 255) =
        Color.argb(alpha, (rgb[0] * 255).toInt(), (rgb[1] * 255).toInt(), (rgb[2] * 255).toInt())
}
