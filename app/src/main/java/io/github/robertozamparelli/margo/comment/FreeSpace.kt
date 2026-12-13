// SPDX-License-Identifier: AGPL-3.0-or-later
package io.github.robertozamparelli.margo.comment

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/*
 * Port of desktop Margo's layout engine (margo.py: _dilate, _runs, Layout, FreeSpace).
 * A comment's text flows only into the white parts of the rectangle the user drew,
 * column by column, at the largest font size (9 pt down to 4 pt) at which it fits.
 * Keep this in step with margo.py: comments must come out the same on both.
 */

const val COMMENT_MAX_FS = 9.0
const val COMMENT_MIN_FS = 4.0
const val COMMENT_FS_STEP = 0.25
const val COMMENT_PAD = 1.5       // clearance kept around page content (pt)
const val BOX_PAD = 3.0           // space between an anchored comment and its box (pt)
const val LEADER_WIDTH = 0.5      // line width of boxes and leader arrows (pt)
const val LEADER_SEARCH = 40.0    // how far (pt) to look for a white gap
const val ARROW_LEN = 3.0         // length of the arrowhead (pt)
const val LEADER_LIGHTEN = 0.55   // box and arrow: comment colour mixed with white
const val LINE_SPACING = 1.15     // line height = font size * this
const val CONT_MARK = ">"         // marks a jump to the next column
const val MIN_SLOT_EM = 5.0       // ignore white gaps narrower than 5 x font size
const val MASK_SCALE = 4          // pixels per pt for white-space detection
const val INK_THRESHOLD = 242     // a pixel is "occupied" if any of R, G, B is below this

// Android only (not in margo.py): writing between the lines of the text. When a rectangle
// has no white space by the rules above, a zoomed-in view may use a thinner clearance and
// fonts below 4 pt; a comment smaller than COMMENT_MIN_FS is such a "tight" comment.
const val TIGHT_PAD = 0.3         // clearance around page content (pt)
const val TIGHT_MIN_FS = 1.5      // smallest font size at any zoom
const val TIGHT_MAX_FS = COMMENT_MIN_FS - COMMENT_FS_STEP
const val TIGHT_BOX_PAD = 0.3     // box around an anchored tight comment
const val TIGHT_READABLE_DP = 8.0 // font size on screen, in dp, below which a tight comment is not offered

/** A rectangle in page coordinates (points, y down), in doubles like PyMuPDF's. */
data class Box(val x0: Double, val y0: Double, val x1: Double, val y1: Double) {
    val width get() = x1 - x0
    val height get() = y1 - y0
    fun union(o: Box) = Box(min(x0, o.x0), min(y0, o.y0), max(x1, o.x1), max(y1, o.y1))
    fun intersect(o: Box) = Box(max(x0, o.x0), max(y0, o.y0), min(x1, o.x1), min(y1, o.y1))
    fun contains(x: Double, y: Double) = x >= x0 && x < x1 && y >= y0 && y < y1
    fun offset(dx: Double, dy: Double) = Box(x0 + dx, y0 + dy, x1 + dx, y1 + dy)
}

/** A placed piece of text: x, baseline y, text. */
data class TextLine(val x: Double, val b: Double, val text: String)

/** White strip: top y, x0, x1. */
data class Slot(val y: Double, val x0: Double, val x1: Double)

/** Placed word: text[start, end) at x, baseline b, strip ending at xr. */
data class Piece(val start: Int, val end: Int, val x: Double, val b: Double, val xr: Double)

class Layout(
    val fs: Double,
    val lines: List<TextLine>,
    val marks: List<TextLine>,
    val slots: List<Slot>,
    val pieces: List<Piece>,
    /** char index after a newline -> (x, baseline, right edge) */
    val nlStarts: Map<Int, Triple<Double, Double, Double>>,
) {
    /** Position (x, baseline) of every cursor position 0..len(text). */
    fun carets(text: String): List<Pair<Double, Double>> {
        val n = text.length
        val sp = Helv.width(" ", fs)
        val pos = arrayOfNulls<Pair<Double, Double>>(n + 1)
        val lim = DoubleArray(n + 1) { Double.NaN }
        for ((c, v) in nlStarts) if (c <= n) {
            pos[c] = v.first to v.second; lim[c] = v.third
        }
        for (p in pieces) for (c in p.start..min(p.end, n)) {
            pos[c] = (p.x + Helv.width(text, fs, p.start, c)) to p.b; lim[c] = p.xr
        }
        for (c in 0..n) {
            if (pos[c] != null) continue
            if (c == 0) {
                if (slots.isNotEmpty()) {
                    val s = slots[0]
                    pos[0] = s.x0 to (s.y + fs * LINE_SPACING * 0.5 + fs * 0.35)
                    lim[0] = s.x1
                } else {
                    pos[0] = 0.0 to 0.0; lim[0] = 0.0
                }
            } else {
                val (px, pb) = pos[c - 1]!!
                lim[c] = lim[c - 1]
                val nx = px + (if (text[c - 1] == ' ') sp else 0.0)
                pos[c] = min(nx, lim[c]) to pb
            }
        }
        return pos.map { it!! }
    }
}

/** The white space inside a rectangle of a page, and text flow into it (desktop: FreeSpace). */
class FreeSpace(
    val rect: Box,
    occupied: BooleanArray,  // mask of the rectangle's pixels at MASK_SCALE, row-major
    private val w: Int,
    private val h: Int,
    /** page coordinates of pixel (0, 0) */
    private val ox: Double,
    private val oy: Double,
    pad: Double = COMMENT_PAD,
    val minFs: Double = COMMENT_MIN_FS,
    val maxFs: Double = COMMENT_MAX_FS,
) {
    private val cum: Array<IntArray> // column-wise prefix sums of the dilated mask
    private val regionCache = HashMap<Long, List<List<Slot>>>()

    init {
        val occ = dilate(occupied, w, h, ceil(pad * MASK_SCALE - 1e-9).toInt())
        cum = Array(h + 1) { IntArray(w) }
        for (y in 0 until h) {
            val prev = cum[y]
            val row = cum[y + 1]
            for (x in 0 until w) row[x] = prev[x] + if (occ[y * w + x]) 1 else 0
        }
    }

    private fun intervals(y: Double, lh: Double, minW: Double): List<Pair<Double, Double>> {
        val s = MASK_SCALE.toDouble()
        val r = rect
        val ry0 = max(0, floor((y - oy) * s).toInt())
        val ry1 = min(h, ceil((y + lh - oy) * s).toInt())
        val out = ArrayList<Pair<Double, Double>>()
        var a = -1
        for (x in 0..w) {
            val free = x < w && (ry1 <= ry0 || cum[ry1][x] - cum[ry0][x] == 0)
            if (free && a < 0) a = x
            if (!free && a >= 0) {
                val x0 = max(r.x0, ox + a / s)
                val x1 = min(r.x1, ox + x / s)
                if (x1 - x0 >= minW) out.add(x0 to x1)
                a = -1
            }
        }
        return out
    }

    /** Horizontal white strips, one text line high. */
    private fun bands(fs: Double): List<Pair<Double, List<Pair<Double, Double>>>> {
        val r = rect
        val lh = fs * LINE_SPACING
        val minW = MIN_SLOT_EM * fs
        val out = ArrayList<Pair<Double, List<Pair<Double, Double>>>>()
        var y = r.y0
        while (y + lh <= r.y1 + 1e-6) {
            // look up to half a line further down for a wider strip, so that
            // descenders of the line above do not cut notches into the band
            var bestY = 0.0
            var bestTot = 0.0
            var bestIvs: List<Pair<Double, Double>>? = null
            var yy = y
            while (yy <= (if (bestIvs != null && bestIvs.isNotEmpty()) bestY else y) + 0.5 * lh + 1e-6 &&
                yy + lh <= r.y1 + 1e-6
            ) {
                val ivs = intervals(yy, lh, minW)
                var tot = 0.0
                for ((a, b) in ivs) tot += b - a
                if (bestIvs == null || tot > bestTot + 0.5) {
                    bestY = yy; bestTot = tot; bestIvs = ivs
                }
                yy += 0.5
            }
            if (bestIvs != null && bestIvs.isNotEmpty()) {
                out.add(bestY to bestIvs)
                y = bestY + lh
            } else {
                y = yy
            }
        }
        return out
    }

    /** Strips chained into columns ("regions"), in reading order. */
    fun regions(fs: Double): List<List<Slot>> {
        val key = Math.round(fs * 100)
        regionCache[key]?.let { return it }

        fun ov(a0: Double, a1: Double, b0: Double, b1: Double) = min(a1, b1) - max(a0, b0)
        data class P(val idx: Int, val x0: Double, val x1: Double)

        fun linked(p: P, x0: Double, x1: Double) = ov(p.x0, p.x1, x0, x1) >= 0.5 * min(p.x1 - p.x0, x1 - x0)

        val regions = ArrayList<ArrayList<Slot>>()
        var prev = listOf<P>()
        for ((y, ivs) in bands(fs)) {
            val cur = ArrayList<P>()
            for ((x0, x1) in ivs) {
                var idx: Int? = null
                val cands = prev.filter { linked(it, x0, x1) }
                if (cands.size == 1) {
                    val p = cands[0]
                    if (ivs.count { (u0, u1) -> linked(p, u0, u1) } == 1) idx = p.idx // one-to-one continuation
                }
                if (idx == null) {
                    regions.add(ArrayList())
                    idx = regions.size - 1
                }
                regions[idx].add(Slot(y, x0, x1))
                cur.add(P(idx, x0, x1))
            }
            prev = cur
        }
        val sorted = regions.sortedWith(compareBy<List<Slot>>({ it[0].y }, { it[0].x0 }))
        regionCache[key] = sorted
        return sorted
    }

    /** Put [text] into the regions at font size [fs]; second = whether all of it fits. */
    fun flow(text: String, fs: Double): Pair<Layout, Boolean> {
        val regions = regions(fs)
        data class S(val ri: Int, val y: Double, val x0: Double, val x1: Double)
        val slots = ArrayList<S>()
        regions.forEachIndexed { ri, reg -> for (s in reg) slots.add(S(ri, s.y, s.x0, s.x1)) }
        // tokens: [start, end] of a word, or a newline (start = -1 - index)
        val tokens = ArrayList<IntArray>()
        for (m in TOKEN.findAll(text)) {
            if (m.value == "\n") tokens.add(intArrayOf(-1, m.range.first))
            else tokens.add(intArrayOf(m.range.first, m.range.last + 1))
        }
        val lh = fs * LINE_SPACING
        val sp = Helv.width(" ", fs)
        val markW = Helv.width(" $CONT_MARK", fs)
        fun baseline(y: Double) = y + lh * 0.5 + fs * 0.35

        var widest = 0.0
        for (s in slots) widest = max(widest, s.x1 - s.x0)
        val lines = ArrayList<TextLine>()
        val marks = ArrayList<TextLine>()
        val pieces = ArrayList<Piece>()
        val nlStarts = HashMap<Int, Triple<Double, Double, Double>>()
        var i = 0
        var k = 0
        while (i < tokens.size && k < slots.size) {
            val (ri, y, x0, x1) = slots[k]
            val jump = k + 1 < slots.size && slots[k + 1].ri != ri &&
                slots[k + 1].y <= y + 0.5 // next column is beside, not below
            val avail = x1 - x0 - (if (jump) markW else 0.0)
            val words = ArrayList<String>()
            var w = 0.0
            while (i < tokens.size) {
                val t = tokens[i]
                if (t[0] == -1) {
                    i++
                    if (k + 1 < slots.size) {
                        val n = slots[k + 1]
                        nlStarts[t[1] + 1] = Triple(n.x0, baseline(n.y), n.x1)
                    }
                    break
                }
                val a = t[0]
                val e = t[1]
                val word = text.substring(a, e)
                val tw = Helv.width(word, fs)
                val extra = if (words.isNotEmpty()) sp else 0.0
                if (w + extra + tw <= avail) {
                    pieces.add(Piece(a, e, x0 + w + extra, baseline(y), x1))
                    words.add(word)
                    w += extra + tw
                    i++
                } else if (words.isEmpty() && tw > widest - markW) { // longer than any strip: split
                    var n = 0
                    while (n < word.length && Helv.width(word, fs, 0, n + 1) <= avail) n++
                    if (n > 0) {
                        pieces.add(Piece(a, a + n, x0, baseline(y), x1))
                        words.add(word.substring(0, n))
                        tokens[i] = intArrayOf(a + n, e)
                    }
                    break
                } else {
                    break
                }
            }
            if (words.isNotEmpty()) lines.add(TextLine(x0, baseline(y), words.joinToString(" ")))
            if (jump && i < tokens.size) marks.add(TextLine(x1 - Helv.width(CONT_MARK, fs), baseline(y), CONT_MARK))
            k++
        }
        val fits = i >= tokens.size
        return Layout(fs, lines, marks, slots.map { Slot(it.y, it.x0, it.x1) }, pieces, nlStarts) to fits
    }

    /** Whether any text at all fits (at the smallest font size). */
    fun hasRoom() = regions(minFs).isNotEmpty()

    /** Largest font size at which [text] fits (null: it does not fit even at [minFs]). */
    fun fit(text: String): Layout? {
        val n = floor((maxFs - minFs) / COMMENT_FS_STEP + 1e-9).toInt() + 1
        fun size(j: Int) = minFs + j * COMMENT_FS_STEP
        fun attempt(j: Int): Layout? = flow(text, size(j)).let { (lay, ok) -> if (ok) lay else null }

        attempt(n - 1)?.let { return it }
        var loLay = attempt(0) ?: return null
        var lo = 0
        var hi = n - 1
        while (hi - lo > 1) {
            val mid = (lo + hi) / 2
            val lay = attempt(mid)
            if (lay != null) {
                lo = mid; loLay = lay
            } else {
                hi = mid
            }
        }
        return loLay
    }

    companion object {
        // Python's \s also matches Unicode spaces (e.g. no-break space):  does the same.
        private val TOKEN = Regex("\\n|[^\\s]+")

        /** Grow occupied areas of a mask by r pixels (box dilation; desktop: _dilate). */
        fun dilate(m: BooleanArray, w: Int, h: Int, r: Int): BooleanArray {
            if (r <= 0) return m
            val tmp = BooleanArray(w * h)
            val row = IntArray(w + 1)
            for (y in 0 until h) {
                for (x in 0 until w) row[x + 1] = row[x] + if (m[y * w + x]) 1 else 0
                for (x in 0 until w) {
                    val a = max(0, x - r)
                    val b = min(w, x + r + 1)
                    tmp[y * w + x] = row[b] - row[a] > 0
                }
            }
            val out = BooleanArray(w * h)
            val col = IntArray(h + 1)
            for (x in 0 until w) {
                for (y in 0 until h) col[y + 1] = col[y] + if (tmp[y * w + x]) 1 else 0
                for (y in 0 until h) {
                    val a = max(0, y - r)
                    val b = min(h, y + r + 1)
                    out[y * w + x] = col[b] - col[a] > 0
                }
            }
            return out
        }

        /** Mask of non-white pixels: any of R, G, B below the threshold (desktop: occupancy). */
        fun occupied(argb: IntArray, threshold: Int = INK_THRESHOLD): BooleanArray =
            BooleanArray(argb.size) { i ->
                val c = argb[i]
                (c shr 16 and 0xff) < threshold || (c shr 8 and 0xff) < threshold || (c and 0xff) < threshold
            }
    }
}

/** Box around the placed text of a comment, padded (desktop: text_box). */
fun textBox(lay: Layout): Box? {
    var r: Box? = null
    for (t in lay.lines + lay.marks) {
        val q = Box(t.x, t.b - lay.fs * 0.8, t.x + Helv.width(t.text, lay.fs), t.b + lay.fs * 0.25)
        r = r?.union(q) ?: q
    }
    val pad = if (lay.fs < COMMENT_MIN_FS) TIGHT_BOX_PAD else BOX_PAD
    return r?.let { Box(it.x0 - pad, it.y0 - pad, it.x1 + pad, it.y1 + pad) }
}
