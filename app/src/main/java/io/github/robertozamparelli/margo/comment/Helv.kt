// SPDX-License-Identifier: AGPL-3.0-or-later
package io.github.robertozamparelli.margo.comment

import java.util.Locale

/**
 * Text measuring and encoding for comments, which use the PDF's standard Helvetica
 * with WinAnsi (Windows-1252) encoding, exactly as desktop Margo.
 */
object Helv {
    private val width = HashMap<Char, Double>(256)
    private val byteOf = HashMap<Char, Int>(256)

    init {
        for ((cp, b, w) in HelvWidths.TABLE) {
            width[cp.toChar()] = w
            byteOf[cp.toChar()] = b
        }
    }

    /** Can Helvetica (WinAnsi) show this character? (desktop: encodable) */
    fun encodable(c: Char) = c in byteOf

    /** Width of [s] at font size [fs] (desktop: text_w). Advances summed, then scaled. */
    fun width(s: CharSequence, fs: Double, from: Int = 0, to: Int = s.length): Double {
        var w = 0.0
        for (i in from until to) w += width[s[i]] ?: width['?']!!
        return w * fs
    }

    /** A PDF string literal in WinAnsi encoding (desktop: _pdf_string). */
    fun pdfString(s: String): String {
        val out = StringBuilder("(")
        for (ch in s) {
            val c = byteOf[ch] ?: 0x3f // '?' as cp1252 'replace' would give
            when {
                c == 0x28 || c == 0x29 || c == 0x5C -> out.append('\\').append(c.toChar())
                c in 32..126 -> out.append(c.toChar())
                else -> out.append('\\').append(String.format(Locale.US, "%03o", c))
            }
        }
        return out.append(')').toString()
    }
}
