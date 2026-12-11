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
    /** Unicode code point of each character. */
    private val code: IntArray
    /** Block of each character (lines of different blocks are joined with a newline). */
    private val block: IntArray
    val size: Int

    init {
        val b = ArrayList<Float>()
        val l = ArrayList<Int>()
        val c = ArrayList<Int>()
        val bl = ArrayList<Int>()
        var lineNo = 0
        for ((bn, block) in (st.blocks ?: emptyArray()).withIndex()) {
            for (tl in block.lines ?: emptyArray()) {
                for (ch in tl.chars ?: emptyArray()) {
                    bl.add(bn)
                    val q = ch.quad
                    b.add(min(q.ul_x, q.ll_x)); b.add(min(q.ul_y, q.ur_y))
                    b.add(max(q.ur_x, q.lr_x)); b.add(max(q.ll_y, q.lr_y))
                    l.add(lineNo)
                    c.add(ch.c)
                }
                lineNo++
            }
        }
        box = b.toFloatArray()
        line = l.toIntArray()
        code = c.toIntArray()
        block = bl.toIntArray()
        size = line.size
    }

    // The page as one string for searching (desktop: PageText.search): lines joined with a
    // space, words hyphenated across lines put back together, runs of spaces made one.
    private val flat: Pair<String, IntArray> by lazy {
        val buf = StringBuilder()
        val idx = ArrayList<Int>()
        for (n in 0 until size) {
            if (n > 0 && line[n] != line[n - 1]) {
                if (buf.isNotEmpty() && buf.last() == '-' && Character.isLowerCase(code[n])) {
                    buf.setLength(buf.length - 1)
                    idx.removeAt(idx.size - 1)
                } else if (buf.isNotEmpty() && !buf.last().isWhitespace()) {
                    buf.append(' ')
                    idx.add(-1)
                }
            }
            var cp = code[n]
            if (Character.isWhitespace(cp) || Character.isSpaceChar(cp)) {
                if (buf.isNotEmpty() && buf.last().isWhitespace()) continue
                cp = ' '.code
            }
            val units = Character.toChars(cp)
            buf.append(units)
            repeat(units.size) { idx.add(n) }
        }
        buf.toString() to idx.toIntArray()
    }

    /** Character ranges (first, last) matching [query]. */
    fun search(query: String, matchCase: Boolean, wholeWord: Boolean): List<Pair<Int, Int>> {
        val words = query.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isEmpty()) return emptyList()
        var q = words.joinToString("\\s+") { Regex.escape(it) }
        if (wholeWord) q = "(?<!\\w)$q(?!\\w)"
        val re = if (matchCase) Regex(q) else Regex(q, RegexOption.IGNORE_CASE)
        val (text, idx) = flat
        val out = ArrayList<Pair<Int, Int>>()
        for (m in re.findAll(text)) {
            val ids = m.range.map { idx[it] }.filter { it >= 0 }
            if (ids.isNotEmpty()) out.add(ids.first() to ids.last())
        }
        return out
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

    /** The point (x, y) moved inside the box of character [n]. */
    fun clampToChar(n: Int, x: Float, y: Float): Pair<Float, Float> {
        val k = n * 4
        return x.coerceIn(box[k], box[k + 2]) to y.coerceIn(box[k + 1], box[k + 3])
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

    private fun str(n: Int) = String(Character.toChars(code[n]))

    /** The text of characters i..j, joining lines (and undoing hyphenation): desktop PageText.text. */
    fun text(i: Int, j: Int): String {
        val a = min(i, j)
        val b = max(i, j)
        val out = StringBuilder()
        for (n in a..b) {
            if (n > a && line[n] != line[n - 1]) {
                if (block[n] != block[n - 1]) out.append('\n')
                else if (out.isNotEmpty() && out.last() == '-' && Character.isLowerCase(code[n])) out.setLength(out.length - 1)
                else if (out.isNotEmpty() && !out.last().isWhitespace()) out.append(' ')
            }
            out.append(str(n))
        }
        return out.toString().trim()
    }

    /**
     * Characters whose centre lies inside [rect], arranged in rows: returns the text and the
     * row rectangles. Cells far apart in a row are separated by a tab, so a table pasted into
     * a spreadsheet keeps its columns. Port of desktop PageText.rect_select.
     */
    fun rectSelect(rect: RectF): Pair<String, List<RectF>> {
        fun cx(n: Int) = (box[n * 4] + box[n * 4 + 2]) / 2
        fun cy(n: Int) = (box[n * 4 + 1] + box[n * 4 + 3]) / 2
        fun h(n: Int) = max(1f, box[n * 4 + 3] - box[n * 4 + 1])
        val idx = (0 until size).filter { cx(it) >= rect.left && cx(it) <= rect.right && cy(it) >= rect.top && cy(it) <= rect.bottom }
            .sortedBy { cy(it) } // stable
        if (idx.isEmpty()) return "" to emptyList()
        val rows = ArrayList<List<Int>>()
        var cur = ArrayList<Int>()
        var curY = 0f
        for (n in idx) {
            if (cur.isNotEmpty() && kotlin.math.abs(cy(n) - curY) > 0.5f * h(n)) {
                rows.add(cur); cur = ArrayList()
            }
            if (cur.isEmpty()) curY = cy(n)
            cur.add(n)
        }
        rows.add(cur)
        val lines = ArrayList<String>()
        val rects = ArrayList<RectF>()
        for (row0 in rows) {
            val row = row0.sortedBy { box[it * 4] }
            val out = StringBuilder()
            var prev = -1
            var seg: RectF? = null
            for (n in row) {
                val ws = Character.isWhitespace(code[n]) || Character.isSpaceChar(code[n])
                if (prev >= 0) {
                    val gap = box[n * 4] - box[prev * 4 + 2]
                    if (gap > max(2f, 0.9f * h(n))) { // a different cell
                        out.append('\t')
                        seg?.let { rects.add(it) }
                        seg = null
                    } else if (gap > 0.12f * h(n) && out.isNotEmpty() && !out.last().isWhitespace() && !ws) {
                        out.append(' ')
                    }
                }
                if (ws && (out.isEmpty() || out.last().isWhitespace())) {
                    prev = n
                    continue
                }
                out.append(str(n))
                val r = RectF(box[n * 4], box[n * 4 + 1], box[n * 4 + 2], box[n * 4 + 3])
                seg = seg?.apply { union(r) } ?: r
                prev = n
            }
            seg?.let { rects.add(it) }
            val l = out.toString().replace(Regex("[ ]*\t[ \t]*"), "\t").trim()
            if (l.isNotEmpty()) lines.add(l)
        }
        return lines.joinToString("\n") to rects.filter { it.width() > 0 }
    }
}
