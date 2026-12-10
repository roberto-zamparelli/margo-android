// SPDX-License-Identifier: AGPL-3.0-or-later
package io.github.robertozamparelli.margo.comment

import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/*
 * Port of desktop Margo's leader routing (margo.py: InkMap, _simplify, route_leader):
 * the arrow from an anchored comment to its word runs horizontally and vertically,
 * through the white gaps between text lines. Keep in step with margo.py.
 */

/** Where the page has ink, with prefix sums for fast segment tests (desktop: InkMap). */
class InkMap(dark: BooleanArray, private val w: Int, private val h: Int) {
    private val rc: Array<IntArray> // row-wise prefix sums, h x (w + 1)
    private val cc: Array<IntArray> // column-wise prefix sums, (h + 1) x w
    val width = w.toDouble() / S
    val height = h.toDouble() / S

    init {
        // ink itself costs fully; being very close to ink costs a little, so
        // that lines run in the middle of the gaps between text lines
        val near = FreeSpace.dilate(dark, w, h, 2)  // within 1 pt: like ink
        val around = FreeSpace.dilate(dark, w, h, 5) // within 2.5 pt: avoid
        rc = Array(h) { IntArray(w + 1) }
        cc = Array(h + 1) { IntArray(w) }
        for (y in 0 until h) {
            val r = rc[y]
            for (x in 0 until w) {
                val i = y * w + x
                val ink = (if (near[i]) 10 else 0) + (if (around[i]) 4 else 0)
                r[x + 1] = r[x] + ink
                cc[y + 1][x] = cc[y][x] + ink
            }
        }
    }

    // numpy's round() rounds halves to even, as Math.rint does
    private fun ix(x: Double) = Math.rint(x * S).toInt().coerceIn(0, w - 1)
    private fun iy(y: Double) = Math.rint(y * S).toInt().coerceIn(0, h - 1)

    /** pt of ink along the horizontal segment y, x0..x1. */
    fun hink(y: Double, x0: Double, x1: Double): Double {
        val yi = iy(y)
        val a = ix(min(x0, x1))
        val b = ix(max(x0, x1))
        return (rc[yi][b + 1] - rc[yi][a]) / (10.0 * S)
    }

    /** pt of ink along the vertical segment x, y0..y1. */
    fun vink(x: Double, y0: Double, y1: Double): Double {
        val xi = ix(x)
        val a = iy(min(y0, y1))
        val b = iy(max(y0, y1))
        return (cc[b + 1][xi] - cc[a][xi]) / (10.0 * S)
    }

    companion object {
        const val S = 2 // pixels per pt
    }
}

/** numpy.arange(start, stop, step) */
private fun arange(start: Double, stop: Double, step: Double): DoubleArray {
    val n = max(0, ceil((stop - start) / step).toInt())
    return DoubleArray(n) { start + it * step }
}

/** Python's round(x, 2): the exact binary value, rounded half to even. */
private fun round2(x: Double) = BigDecimal(x).setScale(2, RoundingMode.HALF_EVEN).toDouble()

private fun simplify(pts: List<Pair<Double, Double>>): List<Pair<Double, Double>> {
    val out = ArrayList<Pair<Double, Double>>()
    for (p0 in pts) {
        val p = round2(p0.first) to round2(p0.second)
        if (out.isNotEmpty() && abs(out.last().first - p.first) < 0.05 && abs(out.last().second - p.second) < 0.05) continue
        out.add(p)
    }
    var i = 1
    while (i < out.size - 1) { // drop middle points of straight runs
        val (x0, y0) = out[i - 1]
        val (x1, y1) = out[i]
        val (x2, y2) = out[i + 1]
        if ((abs(x0 - x1) < 0.05 && abs(x1 - x2) < 0.05) || (abs(y0 - y1) < 0.05 && abs(y1 - y2) < 0.05)) {
            out.removeAt(i)
        } else {
            i++
        }
    }
    return out
}

private fun b(c: Boolean) = if (c) 1.0 else 0.0

/**
 * Orthogonal path from the anchor (ax, ay) to the edge of [box], preferring the white gaps
 * between text lines. Tries every route of the form vertical-horizontal-vertical-horizontal
 * and keeps the cheapest (length + ink crossed + turns). Empty if the anchor is inside the box.
 */
fun routeLeader(ink: InkMap, ax: Double, ay: Double, box: Box, wInk: Double = 30.0, wTurn: Double = 6.0): List<Pair<Double, Double>> {
    val bx = box
    if (bx.contains(ax, ay)) return emptyList()
    val step = 0.5
    val pts: List<Pair<Double, Double>>
    if (bx.x0 > ax + 2 || bx.x1 < ax - 2) { // box to the side: enter left/right
        val xe = if (bx.x0 > ax) bx.x0 else bx.x1
        val sg = if (xe > ax) 1.0 else -1.0
        val ys = arange(max(1.0, ay - LEADER_SEARCH), min(ink.height - 1, ay + LEADER_SEARCH), step)
        val xs = arange(ax + sg * step, xe, sg * step) + xe
        var best = Double.MAX_VALUE
        var bi = 0
        var bj = 0
        for (i in ys.indices) {
            val y = ys[i]
            val ye = min(max(y, bx.y0 + 2), bx.y1 - 2) // np.clip
            val v1 = abs(y - ay) + wInk * ink.vink(ax, ay, y)
            for (j in xs.indices) {
                val x = xs[j]
                val h1 = abs(x - ax) + wInk * ink.hink(y, ax, x)
                val v2 = abs(ye - y) + wInk * ink.vink(x, y, ye) * b(abs(ye - y) > 0.1)
                val h2 = abs(xe - x) + wInk * ink.hink(ye, x, xe) * b(abs(xe - x) > 0.1)
                val segs = b(abs(y - ay) > 0.1) + 1 + b(abs(ye - y) > 0.1) + b(abs(xe - x) > 0.1)
                val cost = v1 + h1 + v2 + h2 + wTurn * (segs - 1)
                if (cost < best) {
                    best = cost; bi = i; bj = j
                }
            }
        }
        if (ys.isEmpty()) return emptyList()
        val yg = ys[bi]
        val xc = xs[bj]
        val yE = min(max(yg, bx.y0 + 2), bx.y1 - 2)
        pts = listOf(ax to ay, ax to yg, xc to yg, xc to yE, xe to yE)
    } else { // box above/below: enter top/bottom
        val ye = if (bx.y0 > ay) bx.y0 else bx.y1
        val sg = if (ye > ay) 1.0 else -1.0
        val ys = arange(ay, ye, sg * step) + ye
        var xs = arange(bx.x0 + 2, bx.x1 - 2 + 1e-6, step)
        if (xs.isEmpty()) xs = doubleArrayOf((bx.x0 + bx.x1) / 2)
        var best = Double.MAX_VALUE
        var bi = 0
        var bj = 0
        for (i in ys.indices) {
            val y = ys[i]
            val v1 = abs(y - ay) + wInk * ink.vink(ax, ay, y)
            for (j in xs.indices) {
                val x = xs[j]
                val h1 = abs(x - ax) + wInk * ink.hink(y, ax, x) * b(abs(x - ax) > 0.1)
                val v2 = abs(ye - y) + wInk * ink.vink(x, y, ye) * b(abs(ye - y) > 0.1)
                val segs = b(abs(y - ay) > 0.1) + b(abs(x - ax) > 0.1) + b(abs(ye - y) > 0.1)
                val cost = v1 + h1 + v2 + wTurn * max(segs - 1, 0.0)
                if (cost < best) {
                    best = cost; bi = i; bj = j
                }
            }
        }
        pts = listOf(ax to ay, ax to ys[bi], xs[bj] to ys[bi], xs[bj] to ye)
    }
    return simplify(pts)
}
