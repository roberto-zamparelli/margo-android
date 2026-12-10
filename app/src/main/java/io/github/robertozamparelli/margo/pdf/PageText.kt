// SPDX-License-Identifier: AGPL-3.0-or-later
package io.github.robertozamparelli.margo.pdf

import android.graphics.RectF
import com.artifex.mupdf.fitz.StructuredText
import kotlin.math.max
import kotlin.math.min

/**
 * The characters of a page in reading order, each with its box and its line.
 * Port of desktop Margo's PageText: marks go letter by letter, following lines and columns.
 */
class PageText(st: StructuredText) {
    /** x0, y0, x1, y1 of each character (page coordinates). */
    private val box: FloatArray
    /** Line of each character (a running number: block and line together). */
    private val line: IntArray
    val size: Int

    init {
        val b = ArrayList<Float>()
        val l = ArrayList<Int>()
        var lineNo = 0
        for (block in st.blocks ?: emptyArray()) {
            for (tl in block.lines ?: emptyArray()) {
                for (ch in tl.chars ?: emptyArray()) {
                    val q = ch.quad
                    b.add(min(q.ul_x, q.ll_x)); b.add(min(q.ul_y, q.ur_y))
                    b.add(max(q.ur_x, q.lr_x)); b.add(max(q.ll_y, q.lr_y))
                    l.add(lineNo)
                }
                lineNo++
            }
        }
        box = b.toFloatArray()
        line = l.toIntArray()
        size = line.size
    }

    /** The character nearest to (x, y); vertical distance counts double, as on the desktop. */
    fun nearest(x: Float, y: Float): Int {
        var best = -1
        var bestD = Float.MAX_VALUE
        for (n in 0 until size) {
            val k = n * 4
            val dx = max(max(box[k] - x, 0f), x - box[k + 2])
            val dy = max(max(box[k + 1] - y, 0f), y - box[k + 3])
            val d = dx * dx + 4 * dy * dy
            if (d < bestD) {
                bestD = d; best = n
            }
        }
        return best
    }

    /** Is (x, y) on, or within [tol] points of, a character? */
    fun onText(x: Float, y: Float, tol: Float): Boolean {
        val n = nearest(x, y)
        if (n < 0) return false
        val k = n * 4
        val dx = max(max(box[k] - x, 0f), x - box[k + 2])
        val dy = max(max(box[k + 1] - y, 0f), y - box[k + 3])
        return dx <= tol && dy <= tol
    }

    /** One rectangle per line for the characters i..j (in either order). */
    fun lineRects(i: Int, j: Int): List<RectF> {
        val a = min(i, j)
        val b = max(i, j)
        val out = LinkedHashMap<Int, RectF>()
        for (n in a..b) {
            val k = n * 4
            val r = RectF(box[k], box[k + 1], box[k + 2], box[k + 3])
            out[line[n]]?.union(r) ?: run { out[line[n]] = r }
        }
        return out.values.filter { it.width() > 0 }
    }
}
