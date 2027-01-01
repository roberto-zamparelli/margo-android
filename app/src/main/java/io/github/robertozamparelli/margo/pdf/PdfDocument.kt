// SPDX-License-Identifier: AGPL-3.0-or-later
package io.github.robertozamparelli.margo.pdf

import android.content.Context
import android.graphics.RectF
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.util.LruCache
import com.artifex.mupdf.fitz.DisplayList
import com.artifex.mupdf.fitz.Document
import com.artifex.mupdf.fitz.Link
import com.artifex.mupdf.fitz.PDFAnnotation
import com.artifex.mupdf.fitz.PDFDocument
import com.artifex.mupdf.fitz.PDFPage
import com.artifex.mupdf.fitz.Point
import com.artifex.mupdf.fitz.Quad
import com.artifex.mupdf.fitz.Rect
import io.github.robertozamparelli.margo.comment.ARROW_LEN
import io.github.robertozamparelli.margo.comment.Box
import io.github.robertozamparelli.margo.comment.CommentData
import io.github.robertozamparelli.margo.comment.FreeSpace
import io.github.robertozamparelli.margo.comment.Helv
import io.github.robertozamparelli.margo.comment.InkMap
import io.github.robertozamparelli.margo.comment.LEADER_LIGHTEN
import io.github.robertozamparelli.margo.comment.LEADER_WIDTH
import io.github.robertozamparelli.margo.comment.Layout
import io.github.robertozamparelli.margo.comment.MASK_SCALE
import io.github.robertozamparelli.margo.comment.COMMENT_MIN_FS
import io.github.robertozamparelli.margo.comment.TIGHT_MAX_FS
import io.github.robertozamparelli.margo.comment.TIGHT_PAD
import io.github.robertozamparelli.margo.comment.lighter
import io.github.robertozamparelli.margo.comment.routeLeader
import io.github.robertozamparelli.margo.comment.textBox
import io.github.robertozamparelli.margo.ui.MarkStyle
import com.artifex.mupdf.fitz.SeekableInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer

/** A link on a page: its area (page coordinates, points) and its URI. */
class PageLink(val bounds: RectF, val uri: String)

/** Where an internal link points: page index and, if the PDF says so, a point on it. */
class LinkTarget(val page: Int, val x: Float, val y: Float)

/**
 * An open PDF. MuPDF documents must not be used from two threads at once, so every
 * access goes through [lock]. Display lists, once made, can be rendered from any
 * thread in parallel (that is how the tile renderer uses them).
 */
class PdfDocument private constructor(
    private var doc: Document,
    private var pfd: ParcelFileDescriptor?,
    val name: String,
    val uri: Uri,
) {
    private val lock = Any()
    private var closed = false

    val pageCount: Int = doc.countPages()

    /** Page bounds in points, MuPDF page space (origin top-left, y down). */
    val pageBounds: Array<RectF> = Array(pageCount) { i ->
        try {
            val p = doc.loadPage(i)
            try {
                val b = p.bounds
                RectF(b.x0, b.y0, b.x1, b.y1).takeIf { it.width() > 1 && it.height() > 1 }
                    ?: RectF(0f, 0f, 612f, 792f)
            } finally {
                p.destroy()
            }
        } catch (e: RuntimeException) {
            RectF(0f, 0f, 612f, 792f) // broken page: show an empty Letter page
        }
    }

    private val lists = LruCache<Int, DisplayList>(24)
    private val links = HashMap<Int, List<PageLink>>()
    private val texts = LruCache<Int, PageText>(16)

    /** Null for documents that are not PDF (they can be read but not annotated). */
    private var pdf: PDFDocument? = if (doc.isPDF) doc.asPDF() else null

    // Undo works as on the desktop: each step says which annotations to take away and which
    // to re-create from a snapshot of their data. (MuPDF's own journal cannot undo past a
    // save, so it is not used.)
    private sealed class Snap(var xref: Int)
    private class CommentSnap(val data: CommentData, xref: Int) : Snap(xref)
    private class MarkSnap(val type: Int, val quads: Array<Quad>, val color: FloatArray, xref: Int) : Snap(xref)
    private class InkSnap(val strokes: Array<Array<Point>>, val color: FloatArray, val width: Float, xref: Int) : Snap(xref)
    private class LineSnap(val a: Point, val b: Point, val color: FloatArray, val width: Float, xref: Int) : Snap(xref)

    // withPrev: undone together with the step before it (a mark over several pages).
    private class Step(val page: Int, val remove: MutableList<Int>, val restore: List<Snap>, var withPrev: Boolean = false)

    private val undoSteps = ArrayList<Step>()

    /** The undone steps, turned round, for Redo; any new change empties it. */
    private val redoSteps = ArrayList<Step>()

    /** undoSteps.size when last saved; -1 once no undo or redo can lead back to that state. */
    private var savedSteps = 0

    /** Changes not yet written into the file. */
    val dirty: Boolean get() = synchronized(lock) { undoSteps.size != savedSteps }

    private fun push(page: Int, remove: List<Int> = emptyList(), restore: List<Snap> = emptyList()) {
        clearRedo()
        undoSteps.add(Step(page, remove.toMutableList(), restore))
    }

    private fun clearRedo() {
        if (undoSteps.size < savedSteps) savedSteps = -1 // the saved state was among the undone steps
        redoSteps.clear()
    }

    /** An annotation re-created by undo or redo has a new object number: steps must use it. */
    private fun remap(old: Int, new: Int) {
        for (st in undoSteps + redoSteps) for (i in st.remove.indices) if (st.remove[i] == old) st.remove[i] = new
    }

    /** What is needed to re-create an annotation made by Margo; null for others' annotations. */
    private fun snapshot(a: PDFAnnotation): Snap? = try {
        snapshotOrThrow(a)
    } catch (e: RuntimeException) {
        null // MuPDF refuses some properties for some types: treat as not ours
    }

    private fun snapshotOrThrow(a: PDFAnnotation): Snap? {
        val x = a.getObject().asIndirect()
        val color = a.color ?: FloatArray(3)
        val w by lazy { a.borderWidth.let { if (it <= 0f) Style.INK_WIDTH else it } } // only ink and lines have one
        return when (a.type) {
            PDFAnnotation.TYPE_FREE_TEXT -> margoData(a)?.let { CommentData.parse(it) }?.let { CommentSnap(it, x) }
            PDFAnnotation.TYPE_HIGHLIGHT, PDFAnnotation.TYPE_UNDERLINE, PDFAnnotation.TYPE_STRIKE_OUT,
            PDFAnnotation.TYPE_SQUIGGLY -> MarkSnap(a.type, a.quadPoints, color, x)
            PDFAnnotation.TYPE_INK -> InkSnap(a.inkList, color, w, x)
            PDFAnnotation.TYPE_LINE -> a.line.takeIf { it.size >= 2 }?.let { LineSnap(it[0], it[1], color, w, x) }
            else -> null
        }
    }

    /** Write a snapshot back onto the page; returns the new object number. */
    private fun recreate(p: PDFPage, page: Int, sn: Snap): Int? = when (sn) {
        is CommentSnap -> {
            val c = sn.data
            val lay = c.lines?.let { Layout(c.fs, it, c.marks, emptyList(), emptyList(), emptyMap()) }
                ?: layoutFor(p, c.rect, c.text, c.fs)
                ?: Layout(c.fs, emptyList(), emptyList(), emptyList(), emptyList(), emptyMap())
            writeComment(p, page, c.rect, c.text, lay, c.color, c.anchor, c.leader)
        }
        is MarkSnap -> p.createAnnotation(sn.type).also { it.quadPoints = sn.quads; finish(it, sn.color) }.getObject().asIndirect()
        is InkSnap -> p.createAnnotation(PDFAnnotation.TYPE_INK).also {
            it.setInkList(sn.strokes); it.borderWidth = sn.width; finish(it, sn.color)
        }.getObject().asIndirect()
        is LineSnap -> p.createAnnotation(PDFAnnotation.TYPE_LINE).also {
            it.setLine(sn.a, sn.b); it.borderWidth = sn.width; finish(it, sn.color)
        }.getObject().asIndirect()
    }

    private fun restoreAll(p: PDFPage, page: Int, snaps: List<Snap>) {
        for (sn in snaps) {
            val nx = recreate(p, page, sn) ?: continue
            remap(sn.xref, nx)
            sn.xref = nx
        }
    }

    /** Author written into new annotations (/T); empty = none. */
    var author: String = ""

    val editable: Boolean get() = pdf != null


    /** Characters of the page, for marking. */
    fun pageText(page: Int): PageText? = synchronized(lock) {
        if (closed) return null
        texts.get(page)?.let { return it }
        try {
            val p = doc.loadPage(page)
            try {
                val st = p.toStructuredText("preserve-whitespace,preserve-ligatures")
                try {
                    PageText(st).also { texts.put(page, it) }
                } finally {
                    st.destroy()
                }
            } finally {
                p.destroy()
            }
        } catch (e: RuntimeException) {
            null
        }
    }

    /** Matches of [query] on [page]: for each, one rectangle per line. */
    fun search(page: Int, query: String, matchCase: Boolean, wholeWord: Boolean): List<List<RectF>> {
        val t = pageText(page) ?: return emptyList()
        return t.search(query, matchCase, wholeWord).map { (i, j) -> t.lineRects(i, j) }.filter { it.isNotEmpty() }
    }

    /**
     * Add annotations to [page] as one undoable step: [block] returns the object numbers it
     * created. The page must be redrawn afterwards.
     */
    private fun edit(page: Int, block: (PDFPage) -> List<Int>): Boolean = synchronized(lock) {
        if (pdf == null || closed) return false
        val p = doc.loadPage(page) as PDFPage
        try {
            push(page, remove = block(p))
        } finally {
            changed(page)
            p.destroy()
        }
        true
    }

    private fun finish(a: PDFAnnotation, rgb: FloatArray): List<Int> {
        a.setColor(rgb)
        if (author.isNotEmpty()) a.author = author
        a.update()
        return listOf(a.getObject().asIndirect())
    }

    /** Freehand stroke: points x0, y0, x1, y1... in page coordinates. */
    fun addInk(page: Int, pts: FloatArray, n: Int, rgb: FloatArray, width: Float = Style.INK_WIDTH) =
        edit(page) { p ->
            val a = p.createAnnotation(PDFAnnotation.TYPE_INK)
            a.addInkList(Array(n / 2) { Point(pts[2 * it], pts[2 * it + 1]) })
            a.borderWidth = width
            finish(a, rgb)
        }

    fun addLine(page: Int, x0: Float, y0: Float, x1: Float, y1: Float, rgb: FloatArray, width: Float = Style.INK_WIDTH) =
        edit(page) { p ->
            val a = p.createAnnotation(PDFAnnotation.TYPE_LINE)
            a.setLine(Point(x0, y0), Point(x1, y1))
            a.borderWidth = width
            finish(a, rgb)
        }

    /** Text markup over [rects] (one per line). Highlights are made paler, as on the desktop. */
    fun addMarkup(page: Int, style: MarkStyle, rects: List<RectF>, rgb: FloatArray): Boolean =
        if (style == MarkStyle.CLEAR) clearMarkup(page, rects) else edit(page) { p ->
            val a = p.createAnnotation(
                when (style) {
                    MarkStyle.HIGHLIGHT -> PDFAnnotation.TYPE_HIGHLIGHT
                    MarkStyle.UNDERLINE -> PDFAnnotation.TYPE_UNDERLINE
                    MarkStyle.STRIKEOUT -> PDFAnnotation.TYPE_STRIKE_OUT
                    MarkStyle.SQUIGGLY -> PDFAnnotation.TYPE_SQUIGGLY
                    MarkStyle.CLEAR -> error("not a mark")
                },
            )
            a.quadPoints = rects.map { Quad(it.left, it.top, it.right, it.top, it.left, it.bottom, it.right, it.bottom) }
                .toTypedArray()
            finish(a, if (style == MarkStyle.HIGHLIGHT) Style.lighter(rgb) else rgb)
        }

    /**
     * Take the marks (highlight, underline, strike out, wavy) away from the text under
     * [rects] (one per line): each mark loses the part of its lines that overlaps them,
     * and is re-created with what is left. Returns false if no mark was touched.
     */
    fun clearMarkup(page: Int, rects: List<RectF>): Boolean = synchronized(lock) {
        if (pdf == null || closed || rects.isEmpty()) return false
        val p = doc.loadPage(page) as PDFPage
        val made = ArrayList<Int>()
        val snaps = ArrayList<Snap>()
        try {
            for (a in (p.annotations ?: emptyArray()).toList()) {
                if (a.type != PDFAnnotation.TYPE_HIGHLIGHT && a.type != PDFAnnotation.TYPE_UNDERLINE &&
                    a.type != PDFAnnotation.TYPE_STRIKE_OUT && a.type != PDFAnnotation.TYPE_SQUIGGLY
                ) continue
                val quads = a.quadPoints ?: continue
                var touched = false
                val left = ArrayList<RectF>()
                for (q in quads) {
                    var parts = listOf(RectF(
                        minOf(q.ul_x, q.ll_x, q.ur_x, q.lr_x), minOf(q.ul_y, q.ll_y, q.ur_y, q.lr_y),
                        maxOf(q.ul_x, q.ll_x, q.ur_x, q.lr_x), maxOf(q.ul_y, q.ll_y, q.ur_y, q.lr_y),
                    ))
                    for (c in rects) {
                        parts = parts.flatMap { b ->
                            val ov = minOf(b.bottom, c.bottom) - maxOf(b.top, c.top)
                            if (ov < 0.5f * minOf(b.height(), c.height()) || c.right <= b.left || c.left >= b.right) {
                                listOf(b)
                            } else {
                                touched = true
                                listOfNotNull(
                                    RectF(b.left, b.top, c.left, b.bottom).takeIf { it.width() > 1f },
                                    RectF(c.right, b.top, b.right, b.bottom).takeIf { it.width() > 1f },
                                )
                            }
                        }
                    }
                    left.addAll(parts)
                }
                if (!touched) continue
                val sn = snapshot(a) ?: continue
                val type = a.type
                val color = a.color ?: FloatArray(3)
                p.deleteAnnotation(a)
                snaps.add(sn)
                if (left.isNotEmpty()) {
                    val n = p.createAnnotation(type)
                    n.quadPoints = left.map { Quad(it.left, it.top, it.right, it.top, it.left, it.bottom, it.right, it.bottom) }
                        .toTypedArray()
                    made.addAll(finish(n, color))
                }
            }
            if (snaps.isNotEmpty()) push(page, remove = made, restore = snaps)
        } finally {
            changed(page)
            p.destroy()
        }
        snaps.isNotEmpty()
    }

    /** Drawings on [page] (ink and straight lines; not the arrows of comments). */
    fun drawings(page: Int): List<AnnotInfo> = annots(page).filter {
        (it.type == PDFAnnotation.TYPE_INK || it.type == PDFAnnotation.TYPE_LINE) && it.strokes.isNotEmpty()
    }

    /** Remove the drawings [xrefs] from [page] as one undoable step; returns how many went. */
    fun eraseDrawings(page: Int, xrefs: Set<Int>): Int = synchronized(lock) {
        if (pdf == null || closed || xrefs.isEmpty()) return 0
        val p = doc.loadPage(page) as PDFPage
        val snaps = ArrayList<Snap>()
        try {
            for (a in (p.annotations ?: emptyArray()).toList()) {
                if (a.getObject().asIndirect() !in xrefs) continue
                val sn = snapshot(a) ?: continue
                p.deleteAnnotation(a)
                snaps.add(sn)
            }
            if (snaps.isNotEmpty()) push(page, restore = snaps)
        } finally {
            changed(page)
            p.destroy()
        }
        snaps.size
    }

    /** The same mark on several pages ([parts]: page and line rectangles), undone as one step. */
    fun addMarkups(parts: List<Pair<Int, List<RectF>>>, style: MarkStyle, rgb: FloatArray): Boolean = synchronized(lock) {
        var any = false
        for ((page, rects) in parts) {
            if (rects.isEmpty()) continue
            if (!addMarkup(page, style, rects, rgb)) continue
            if (any) undoSteps.last().withPrev = true
            any = true
        }
        any
    }

    /** Undo the last change; returns the pages it was on, or null if there is nothing to undo. */
    fun undo(): List<Int>? = synchronized(lock) {
        if (pdf == null || closed || openEdit >= 0 || undoSteps.isEmpty()) return null
        val pages = ArrayList<Int>()
        do {
            val st = undoSteps.removeAt(undoSteps.size - 1)
            redoSteps.add(apply(st))
            pages.add(st.page)
        } while (st.withPrev && undoSteps.isNotEmpty())
        pages
    }

    /** Do again the last undone change; returns its pages, or null if there is none. */
    fun redo(): List<Int>? = synchronized(lock) {
        if (pdf == null || closed || openEdit >= 0 || redoSteps.isEmpty()) return null
        val pages = ArrayList<Int>()
        do {
            val st = redoSteps.removeAt(redoSteps.size - 1)
            undoSteps.add(apply(st))
            pages.add(st.page)
        } while (redoSteps.lastOrNull()?.withPrev == true) // the rest of a mark over several pages
        pages
    }

    /** Carry out an undo or redo step; returns the step that reverses it. */
    private fun apply(st: Step): Step {
        val p = doc.loadPage(st.page) as PDFPage
        try {
            val snaps = ArrayList<Snap>()
            for (x in st.remove) {
                findAnnot(p, x)?.let { snapshot(it) }?.let { snaps.add(it) }
                removeAnnot(p, x)
            }
            restoreAll(p, st.page, st.restore) // gives the snapshots their new object numbers
            return Step(st.page, st.restore.map { it.xref }.toMutableList(), snaps, st.withPrev)
        } finally {
            changed(st.page)
            p.destroy()
        }
    }

    // While a comment is being edited, Undo cancels the edit.
    fun canUndo(): Boolean = synchronized(lock) { !closed && (openEdit >= 0 || undoSteps.isNotEmpty()) }

    fun canRedo(): Boolean = synchronized(lock) { !closed && openEdit < 0 && redoSteps.isNotEmpty() }

    // ---- annotations: list, hit test ---------------------------------------------------

    /** What the viewer needs to know about an annotation (page coordinates). */
    class AnnotInfo(
        val xref: Int,
        val type: Int,
        val bounds: RectF,
        val quads: List<RectF>,
        val strokes: List<FloatArray>, // x0, y0, x1, y1, ... per stroke (ink, line, polyline)
        val comment: CommentData?,     // a Margo comment
        val leaderOf: String?,         // a Margo leader: id of its comment
    )

    private val annotCache = HashMap<Int, List<AnnotInfo>>()

    fun annots(page: Int): List<AnnotInfo> = synchronized(lock) {
        if (closed || pdf == null) return emptyList()
        annotCache.getOrPut(page) {
            try {
                val p = doc.loadPage(page) as PDFPage
                try {
                    (p.annotations ?: emptyArray()).map(::info)
                } finally {
                    p.destroy()
                }
            } catch (e: RuntimeException) {
                emptyList()
            }
        }
    }

    private fun margoData(a: PDFAnnotation): String? {
        val o = a.getObject().get("MargoData")
        return if (o.isString) o.asString() else null
    }

    private fun info(a: PDFAnnotation): AnnotInfo {
        val type = a.type
        val md = margoData(a)
        val b = a.bounds
        // (MuPDF Java's Rect(Quad) gives an infinite rectangle: take the corners ourselves.)
        val quads = if (a.hasQuadPoints()) a.quadPoints.map { q ->
            RectF(
                minOf(q.ul_x, q.ur_x, q.ll_x, q.lr_x), minOf(q.ul_y, q.ur_y, q.ll_y, q.lr_y),
                maxOf(q.ul_x, q.ur_x, q.ll_x, q.lr_x), maxOf(q.ul_y, q.ur_y, q.ll_y, q.lr_y),
            )
        } else emptyList()
        val strokes = when {
            type == PDFAnnotation.TYPE_INK && a.hasInkList() -> a.inkList.map { st -> FloatArray(st.size * 2) { if (it % 2 == 0) st[it / 2].x else st[it / 2].y } }
            type == PDFAnnotation.TYPE_LINE && a.hasLine() -> a.line.let { l -> listOf(floatArrayOf(l[0].x, l[0].y, l[1].x, l[1].y)) }
            a.hasVertices() -> a.vertices.let { v -> listOf(FloatArray(v.size * 2) { if (it % 2 == 0) v[it / 2].x else v[it / 2].y }) }
            else -> emptyList()
        }
        return AnnotInfo(
            xref = a.getObject().asIndirect(),
            type = type,
            bounds = RectF(b.x0, b.y0, b.x1, b.y1),
            quads = quads,
            strokes = strokes,
            comment = if (type == PDFAnnotation.TYPE_FREE_TEXT && md != null) CommentData.parse(md) else null,
            leaderOf = if (md != null && type == PDFAnnotation.TYPE_POLY_LINE) CommentData.leaderId(md) else null,
        )
    }

    /** The topmost annotation under (x, y), or null (desktop: annot_at). [tol] in points. */
    fun annotAt(page: Int, x: Float, y: Float, tol: Float = 4f): AnnotInfo? {
        var hit: AnnotInfo? = null
        for (a in annots(page)) {
            when {
                a.type == PDFAnnotation.TYPE_POPUP -> {}
                a.quads.isNotEmpty() -> if (a.quads.any { it.contains(x, y) }) hit = a
                a.leaderOf != null -> {} // leader lines belong to their comment
                a.strokes.isNotEmpty() -> if (a.strokes.any { segDist(x, y, it) < tol }) hit = a
                a.comment?.lines != null -> if (a.comment.box().contains(x.toDouble(), y.toDouble())) hit = a
                a.bounds.contains(x, y) -> hit = a
            }
        }
        return hit
    }

    private fun segDist(px: Float, py: Float, s: FloatArray): Float {
        var best = Float.MAX_VALUE
        var k = 0
        while (k + 3 < s.size) {
            val ax = s[k]; val ay = s[k + 1]; val bx = s[k + 2]; val by = s[k + 3]
            val dx = bx - ax; val dy = by - ay
            val l = dx * dx + dy * dy
            val t = if (l == 0f) 0f else (((px - ax) * dx + (py - ay) * dy) / l).coerceIn(0f, 1f)
            best = minOf(best, kotlin.math.hypot(px - ax - t * dx, py - ay - t * dy))
            k += 2
        }
        return best
    }

    // ---- comments ----------------------------------------------------------------------

    /** Render (part of) a page, annotations included, and return its non-white mask. */
    private class Mask(val occ: BooleanArray, val w: Int, val h: Int, val px: Int, val py: Int)

    private fun mask(p: PDFPage, clip: Box?, scale: Int): Mask {
        val pb = p.bounds
        val c = clip ?: Box(pb.x0.toDouble(), pb.y0.toDouble(), pb.x1.toDouble(), pb.y1.toDouble())
        // like MuPDF's fz_round_rect, which PyMuPDF uses for the pixmap of a clip
        val px = kotlin.math.floor(c.x0 * scale + 0.001).toInt()
        val py = kotlin.math.floor(c.y0 * scale + 0.001).toInt()
        val w = maxOf(1, kotlin.math.ceil(c.x1 * scale - 0.001).toInt() - px)
        val h = maxOf(1, kotlin.math.ceil(c.y1 * scale - 0.001).toInt() - py)
        val bmp = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
        bmp.eraseColor(android.graphics.Color.WHITE)
        val dev = com.artifex.mupdf.fitz.android.AndroidDrawDevice(bmp, 0, 0, 0, 0, w, h, false)
        try {
            p.run(dev, com.artifex.mupdf.fitz.Matrix(scale.toFloat(), 0f, 0f, scale.toFloat(), -px.toFloat(), -py.toFloat()), null)
            dev.close()
        } finally {
            dev.destroy()
        }
        val argb = IntArray(w * h)
        bmp.getPixels(argb, 0, w, 0, 0, w, h)
        bmp.recycle()
        return Mask(FreeSpace.occupied(argb), w, h, px, py)
    }

    /** White space in [rect]; with [tightMin], the between-the-lines rules from that font size. */
    private fun freeSpaceOf(p: PDFPage, rect: Box, tightMin: Double? = null): FreeSpace {
        val m = mask(p, rect, MASK_SCALE)
        val ox = m.px.toDouble() / MASK_SCALE
        val oy = m.py.toDouble() / MASK_SCALE
        return if (tightMin == null) FreeSpace(rect, m.occ, m.w, m.h, ox, oy)
        else FreeSpace(rect, m.occ, m.w, m.h, ox, oy, TIGHT_PAD, tightMin, TIGHT_MAX_FS)
    }

    /** Lay out a comment that had font size [oldFs]: a tight one may stay tight (as small as it was). */
    private fun layoutFor(p: PDFPage, rect: Box, text: String, oldFs: Double): Layout? =
        freeSpaceOf(p, rect).fit(text)
            ?: if (oldFs < COMMENT_MIN_FS) freeSpaceOf(p, rect, oldFs).fit(text) else null

    /** The white space in [rect] of [page], as the page is now (for typing a comment). */
    fun freeSpace(page: Int, rect: Box, tightMin: Double? = null): FreeSpace? = synchronized(lock) {
        if (closed) return null
        val p = doc.loadPage(page) as PDFPage
        try {
            freeSpaceOf(p, rect, tightMin)
        } finally {
            p.destroy()
        }
    }

    private fun findAnnot(p: PDFPage, xref: Int): PDFAnnotation? =
        p.annotations?.firstOrNull { it.getObject().asIndirect() == xref }

    /** Delete an annotation; for a comment, also its leader line (desktop: remove_annot). */
    private fun removeAnnot(p: PDFPage, xref: Int) {
        val a = findAnnot(p, xref) ?: return
        val id = margoData(a)?.let { CommentData.parse(it)?.id }
        p.deleteAnnotation(a)
        if (!id.isNullOrEmpty()) {
            for (l in p.annotations ?: emptyArray()) {
                if (l.type == PDFAnnotation.TYPE_POLY_LINE && margoData(l)?.let { CommentData.leaderId(it) } == id) {
                    p.deleteAnnotation(l)
                }
            }
        }
    }

    private fun f3(v: Double) = String.format(java.util.Locale.US, "%.3f", v)
    private fun f2(v: Double) = String.format(java.util.Locale.US, "%.2f", v)

    /**
     * A FreeText annotation whose appearance is our own shaped layout, with /MargoData
     * (desktop: write_comment). With an anchor, the text gets a box and a leader line
     * routed to the anchor. Returns the annotation's object number.
     */
    private fun writeComment(
        p: PDFPage, page: Int, rect: Box, text: String, lay: Layout, color: DoubleArray,
        anchor: Pair<Double, Double>?, storedLeader: List<Pair<Double, Double>>? = null,
    ): Int {
        val d = pdf!!
        val box = if (anchor != null) textBox(lay) else null
        var leader: List<Pair<Double, Double>>? = storedLeader // undo: the line as it was
        if (box != null && leader == null) {
            val m = mask(p, null, InkMap.S)
            leader = routeLeader(InkMap(m.occ, m.w, m.h), anchor!!.first, anchor.second, box)
        }
        val pb = pageBounds[page]
        val pageBox = Box(pb.left.toDouble(), pb.top.toDouble(), pb.right.toDouble(), pb.bottom.toDouble())
        val area = if (box == null) rect else rect.union(box).intersect(pageBox)
        val a = p.createAnnotation(PDFAnnotation.TYPE_FREE_TEXT)
        a.rect = Rect(area.x0.toFloat(), area.y0.toFloat(), area.x1.toFloat(), area.y1.toFloat())
        a.contents = text
        a.setDefaultAppearance("Helv", lay.fs.toFloat(), FloatArray(3) { color[it].toFloat() })
        if (author.isNotEmpty()) a.author = author
        a.update() // let MuPDF finish its own work first, then replace the appearance with ours

        val ops = StringBuilder("q\n")
        if (box != null) {
            val lc = lighter(color, LEADER_LIGHTEN)
            ops.append("${f3(lc[0])} ${f3(lc[1])} ${f3(lc[2])} RG ${f2(LEADER_WIDTH)} w\n")
            ops.append("${f2(box.x0 - area.x0)} ${f2(area.y1 - box.y1)} ${f2(box.width)} ${f2(box.height)} re S\n")
        }
        ops.append("${f3(color[0])} ${f3(color[1])} ${f3(color[2])} rg\nBT\n/MargoF ${f2(lay.fs)} Tf\n")
        for (t in lay.lines + lay.marks) {
            ops.append("1 0 0 1 ${f2(t.x - area.x0)} ${f2(area.y1 - t.b)} Tm ${Helv.pdfString(t.text)} Tj\n")
        }
        ops.append("ET\nQ")
        val font = d.newDictionary().apply {
            put("Type", d.newName("Font")); put("Subtype", d.newName("Type1"))
            put("BaseFont", d.newName("Helvetica")); put("Encoding", d.newName("WinAnsiEncoding"))
        }
        val res = d.newDictionary().apply {
            put("Font", d.newDictionary().apply { put("MargoF", font) })
        }
        val apDict = d.newDictionary().apply {
            put("Type", d.newName("XObject")); put("Subtype", d.newName("Form"))
            put("BBox", Rect(0f, 0f, area.width.toFloat(), area.height.toFloat()))
            put("Resources", res)
        }
        val ap = d.addStream(ops.toString(), apDict)
        val obj = a.getObject()
        obj.put("AP", d.newDictionary().apply { put("N", ap) })
        obj.put("BS", d.newDictionary().apply { put("W", 0) })
        obj.put("CL", d.newNull())
        val xref = obj.asIndirect()
        val cid = "margo-$page-$xref"
        var data = CommentData(cid, rect, text, lay.fs, color, lay.lines, lay.marks, null, null)
        if (box != null && leader != null && leader.size >= 2) {
            data = CommentData(cid, rect, text, lay.fs, color, lay.lines, lay.marks, anchor, leader)
            val lc = lighter(color, LEADER_LIGHTEN)
            val la = p.createAnnotation(PDFAnnotation.TYPE_POLY_LINE)
            for ((x, y) in leader) la.addVertex(x.toFloat(), y.toFloat())
            la.setColor(FloatArray(3) { lc[it].toFloat() })
            la.borderWidth = LEADER_WIDTH.toFloat()
            la.setLineEndingStyles(PDFAnnotation.LINE_ENDING_OPEN_ARROW, PDFAnnotation.LINE_ENDING_NONE)
            if (author.isNotEmpty()) la.author = author
            la.update()
            la.getObject().get("BS").takeIf { it.isDictionary }?.put("S", d.newName("S")) // solid, as desktop writes it
            leaderAppearance(la, leader, lc)
            la.getObject().put("MargoData", d.newString(CommentData.leaderJson(cid)))
        } else if (anchor != null) {
            data = CommentData(cid, rect, text, lay.fs, color, lay.lines, lay.marks, anchor, null)
        }
        obj.put("MargoData", d.newString(data.toJson()))
        return xref
    }

    /** Thin line with a small open arrowhead at the first point (desktop: _leader_appearance). */
    private fun leaderAppearance(a: PDFAnnotation, pts: List<Pair<Double, Double>>, color: DoubleArray) {
        val d = pdf!!
        val r = a.bounds // page coordinates, like PyMuPDF's annot.rect
        val loc = pts.map { (x, y) -> (x - r.x0) to (r.y1 - y) }
        val ops = StringBuilder("q\n${f3(color[0])} ${f3(color[1])} ${f3(color[2])} RG ${f2(LEADER_WIDTH)} w 1 J 1 j\n")
        ops.append("${f2(loc[0].first)} ${f2(loc[0].second)} m ")
        ops.append(loc.drop(1).joinToString(" ") { "${f2(it.first)} ${f2(it.second)} l" }).append(" S\n")
        val (tx, ty) = loc[0]
        var dx = loc[1].first - tx
        var dy = loc[1].second - ty
        val n = kotlin.math.sqrt(dx * dx + dy * dy).let { if (it == 0.0) 1.0 else it }
        dx /= n; dy /= n
        val l = ARROW_LEN
        val w = ARROW_LEN * 0.45
        for (sgn in intArrayOf(1, -1)) {
            ops.append("${f2(tx + l * dx - sgn * w * dy)} ${f2(ty + l * dy + sgn * w * dx)} m ${f2(tx)} ${f2(ty)} l S\n")
        }
        ops.append("Q")
        val apDict = d.newDictionary().apply {
            put("Type", d.newName("XObject")); put("Subtype", d.newName("Form"))
            put("BBox", Rect(0f, 0f, r.x1 - r.x0, r.y1 - r.y0))
        }
        val ap = d.addStream(ops.toString(), apDict)
        a.getObject().put("AP", d.newDictionary().apply { put("N", ap) })
    }

    private fun changed(page: Int) {
        lists.remove(page)
        annotCache.remove(page)
        texts.remove(page)
    }

    /** A new comment. Returns its object number, or null. */
    fun addComment(page: Int, rect: Box, text: String, lay: Layout, color: DoubleArray, anchor: Pair<Double, Double>?): Int? {
        var xref: Int? = null
        edit(page) { p -> listOf(writeComment(p, page, rect, text, lay, color, anchor).also { xref = it }) }
        return xref
    }

    /** Can deleting this annotation be undone? (Only annotations made by Margo, as on the desktop.) */
    fun undoableDelete(page: Int, xref: Int): Boolean = synchronized(lock) {
        if (closed) return false
        val p = doc.loadPage(page) as PDFPage
        try {
            findAnnot(p, xref)?.let { snapshot(it) } != null
        } finally {
            p.destroy()
        }
    }

    /** Delete any annotation (and a comment's leader). */
    fun deleteAnnot(page: Int, xref: Int): Boolean = synchronized(lock) {
        if (pdf == null || closed) return false
        val p = doc.loadPage(page) as PDFPage
        try {
            val a = findAnnot(p, xref) ?: return false
            val sn = snapshot(a)
            removeAnnot(p, xref)
            if (sn != null) push(page, restore = listOf(sn))
            else {
                clearRedo()
                savedSteps = -1 // cannot be undone; the file now differs
            }
        } finally {
            changed(page)
            p.destroy()
        }
        true
    }

    /** A comment for the comments list; [editable]: made by Margo (others' are read only). */
    class CommentEntry(val page: Int, val xref: Int, val text: String, val rect: RectF, val editable: Boolean)

    /** Every comment-like annotation, in reading order (desktop: all_comments). Slow. */
    fun allComments(): List<CommentEntry> {
        val out = ArrayList<CommentEntry>()
        for (pg in 0 until pageCount) synchronized(lock) {
            if (closed || pdf == null) return out
            val p = try {
                doc.loadPage(pg) as? PDFPage
            } catch (e: RuntimeException) {
                null
            } ?: return@synchronized
            try {
                for (a in p.annotations ?: emptyArray()) {
                    val x = a.getObject().asIndirect()
                    val md = margoData(a)
                    val c = md?.let { CommentData.parse(it) }
                    if (c != null) {
                        val b = if (c.lines != null) c.box() else c.rect
                        out.add(CommentEntry(pg, x, c.text, RectF(b.x0.toFloat(), b.y0.toFloat(), b.x1.toFloat(), b.y1.toFloat()), true))
                    } else if (md == null || CommentData.leaderId(md) == null) {
                        val t = (a.contents ?: "").trim()
                        if (t.isNotEmpty() || a.type == PDFAnnotation.TYPE_TEXT || a.type == PDFAnnotation.TYPE_FREE_TEXT) {
                            if (t.isNotEmpty()) {
                                val b = a.bounds
                                out.add(CommentEntry(pg, x, t, RectF(b.x0, b.y0, b.x1, b.y1), false))
                            }
                        }
                    }
                }
            } catch (e: RuntimeException) {
            } finally {
                p.destroy()
            }
        }
        out.sortWith(compareBy<CommentEntry>({ it.page }, { Math.round(it.rect.top) }, { it.rect.left }))
        return out
    }

    /** Result of moving / recolouring a comment: the new object number, or why it failed. */
    class Rewrite(val xref: Int?, val error: String?)

    /**
     * Move a comment by (dx, dy) and/or give it a new colour; the text is laid out again
     * in its new place and the leader re-routed (desktop: rewrite_comment).
     */
    fun rewriteComment(
        page: Int, xref: Int, dx: Double, dy: Double, color: DoubleArray? = null, newText: String? = null,
    ): Rewrite = synchronized(lock) {
        val d = pdf ?: return Rewrite(null, null)
        if (closed) return Rewrite(null, null)
        val p = doc.loadPage(page) as PDFPage
        try {
            val a = findAnnot(p, xref) ?: return Rewrite(null, null)
            val data = margoData(a)?.let { CommentData.parse(it) } ?: return Rewrite(null, "Only comments made with Margo can be moved.")
            var r = data.rect.offset(dx, dy)
            val pr = pageBounds[page]
            // keep it on the page
            val sx = maxOf(0.0, pr.left - r.x0) - maxOf(0.0, r.x1 - pr.right)
            val sy = maxOf(0.0, pr.top - r.y0) - maxOf(0.0, r.y1 - pr.bottom)
            r = r.offset(sx, sy)
            val text = newText ?: data.text
            val sn = CommentSnap(data, xref)
            removeAnnot(p, xref)
            val lay = if (text.isNotBlank()) layoutFor(p, r, text, data.fs) else null
            if (lay == null) {
                restoreAll(p, page, listOf(sn)) // put it back as it was
                changed(page)
                return Rewrite(
                    null,
                    if (text.isNotBlank()) "Not enough white space for this comment."
                    else "A comment cannot be empty (use Delete to delete it).",
                )
            }
            val nx = writeComment(p, page, r, text, lay, color ?: data.color, data.anchor)
            push(page, remove = listOf(nx), restore = listOf(sn))
            changed(page)
            Rewrite(nx, null)
        } finally {
            p.destroy()
        }
    }

    // An edit of an existing comment is one undoable step, open while the user types:
    // the comment is removed when editing starts and written again when it ends.
    private var openEdit = -1
    private var editSnap: CommentSnap? = null

    /** Start editing comment [xref]: it is taken off the page; returns its data. */
    fun beginCommentEdit(page: Int, xref: Int): CommentData? = synchronized(lock) {
        val d = pdf ?: return null
        if (closed || openEdit >= 0) return null
        val p = doc.loadPage(page) as PDFPage
        try {
            val a = findAnnot(p, xref) ?: return null
            val data = margoData(a)?.let { CommentData.parse(it) } ?: return null
            editSnap = CommentSnap(data, xref)
            removeAnnot(p, xref)
            openEdit = page
            changed(page)
            data
        } finally {
            p.destroy()
        }
    }

    /**
     * Finish a comment being typed: write it (a new one, or the edited one). Empty text
     * writes nothing (for an edited comment: it is deleted). Returns the object number.
     */
    fun endCommentEdit(page: Int, rect: Box, text: String, lay: Layout?, color: DoubleArray, anchor: Pair<Double, Double>?): Int? {
        val editing = synchronized(lock) { openEdit >= 0 }
        if (!editing) {
            return if (text.isNotBlank() && lay != null) addComment(page, rect, text, lay, color, anchor) else null
        }
        return synchronized(lock) {
            val p = doc.loadPage(page) as PDFPage
            try {
                val x = if (text.isNotBlank() && lay != null) writeComment(p, page, rect, text, lay, color, anchor) else null
                push(page, remove = listOfNotNull(x), restore = listOfNotNull(editSnap))
                editSnap = null
                x
            } finally {
                openEdit = -1
                changed(page)
                p.destroy()
            }
        }
    }

    /** Give up editing: the comment goes back as it was. */
    fun cancelCommentEdit(): Unit = synchronized(lock) {
        if (openEdit < 0) return
        val page = openEdit
        val p = doc.loadPage(page) as PDFPage
        try {
            editSnap?.let { restoreAll(p, page, listOf(it)) }
        } finally {
            editSnap = null
            openEdit = -1
            changed(page)
            p.destroy()
        }
    }

    /** Debug builds: write a full copy, to check the annotations on the desktop. */
    fun saveCopy(path: String) = synchronized(lock) { pdf?.save(path, "") }

    /** Why saving failed: [noPermission] = Margo may not write that file (offer "Save as"). */
    class SaveException(msg: String, val noPermission: Boolean = false) : IOException(msg)

    /**
     * Write the changes into the file, keeping the original safe:
     *  1. the file is copied into the app's cache and MuPDF appends the changes to the copy
     *     (an incremental update, as the desktop does: the original bytes stay untouched);
     *  2. the copy is opened again as a check;
     *  3. only the new tail is appended to the real file; if that fails, the file is cut
     *     back to its original length.
     * Files MuPDF cannot update incrementally (e.g. damaged ones) are rewritten whole; the
     * document must then be reopened ([SaveResult.reopen]). Slow: call off the main thread.
     */
    fun save(context: Context): SaveResult = synchronized(lock) {
        val d = pdf ?: throw SaveException("This document cannot be annotated.")
        if (closed) throw SaveException("The document is closed.")
        if (openEdit >= 0) throw SaveException("A comment is being edited.")
        val cr = context.contentResolver
        val tmp = File(context.cacheDir, "margo-save.pdf")
        val incremental = d.canBeSavedIncrementally()
        val origLen: Long
        try {
            origLen = cr.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1
            if (incremental) {
                (cr.openInputStream(uri) ?: throw IOException("cannot read the file")).use { input ->
                    tmp.outputStream().use { input.copyTo(it) }
                }
                if (origLen >= 0 && tmp.length() != origLen) throw IOException("the file could not be read whole")
                d.save(tmp.absolutePath, "incremental")
            } else {
                d.save(tmp.absolutePath, "garbage=1,compress")
            }
            // Check the result before touching the real file.
            val check = Document.openDocument(tmp.absolutePath)
            try {
                if (check.countPages() != pageCount) throw IOException("the saved copy is damaged")
            } finally {
                check.destroy()
            }
        } catch (e: IOException) {
            tmp.delete()
            throw SaveException("Saving failed (${e.message}); the file was not changed.")
        } catch (e: RuntimeException) {
            tmp.delete()
            throw SaveException("Saving failed (${e.message}); the file was not changed.")
        }
        try {
            if (incremental && origLen >= 0 && appendTail(context, tmp, origLen)) {
                // done: only the new bytes were written
            } else {
                writeWhole(context, tmp)
            }
        } catch (e: SecurityException) {
            tmp.delete()
            throw SaveException("Margo may not write into this file (${e.message}).", noPermission = true)
        } catch (e: java.io.FileNotFoundException) {
            tmp.delete()
            throw SaveException("Margo may not write into this file (${e.message}).", noPermission = true)
        }
        tmp.delete()
        savedSteps = undoSteps.size
        // Read the document again from the file just written. MuPDF 1.28 otherwise writes the
        // next incremental update at the file's old end, over this one. Object numbers do not
        // change, so the undo steps stay valid.
        reopenLocked(context)
        SaveResult(reopen = false)
    }

    private fun reopenLocked(context: Context) {
        val (nd, npfd) = try {
            openRaw(context, uri)
        } catch (e: Exception) {
            throw SaveException("Saved, but the file could not be read again (${e.message}): close and reopen it before saving again.")
        }
        val od = doc
        val opfd = pfd
        doc = nd
        pfd = npfd
        pdf = if (nd.isPDF) nd.asPDF() else null
        lists.evictAll(); annotCache.clear(); texts.evictAll(); links.clear()
        od.destroy()
        try {
            opfd?.close()
        } catch (_: IOException) {
        }
    }

    class SaveResult(val reopen: Boolean)

    /** The changes are safe elsewhere ("Save as"): do not save them into this file. */
    fun markSaved() = synchronized(lock) { savedSteps = undoSteps.size }

    /**
     * Append tmp[origLen..] to the file. Returns false if the provider cannot open the file
     * for random access (the caller then rewrites it whole); throws if writing failed.
     */
    private fun appendTail(context: Context, tmp: File, origLen: Long): Boolean {
        // Some providers (Google Drive) open files only whole, for reading or for writing:
        // for them "rw" fails and the file is rewritten whole instead.
        val out = try {
            context.contentResolver.openFileDescriptor(uri, "rw")
        } catch (e: IllegalArgumentException) {
            null // mode not supported
        } catch (e: UnsupportedOperationException) {
            null
        } catch (e: java.io.FileNotFoundException) {
            null // also what Drive throws for an unsupported mode
        } ?: return false
        out.use { fd ->
            java.io.FileOutputStream(fd.fileDescriptor).channel.use { ch ->
                if (ch.size() != origLen) throw SaveException("The file was changed by another app; it was not overwritten.")
                try {
                    java.io.FileInputStream(tmp).channel.use { src ->
                        var pos = origLen
                        val end = src.size()
                        while (pos < end) pos += src.transferTo(pos, end - pos, ch.position(pos))
                    }
                    ch.force(true)
                } catch (e: IOException) {
                    try {
                        ch.truncate(origLen) // back to the original
                    } catch (_: IOException) {
                    }
                    throw SaveException("Writing the file failed (${e.message}); it was left as it was.")
                }
            }
        }
        return true
    }

    /** Replace the file's content with [tmp]. If this fails the copy is kept in the cache. */
    private fun writeWhole(context: Context, tmp: File) {
        val cr = context.contentResolver
        // Opening: failures mean "may not write here" (the caller offers Save as).
        val stream = try {
            cr.openOutputStream(uri, "wt")
        } catch (e: Exception) {
            if (e is SecurityException) throw e
            // "wt" unsupported (Google Drive accepts only "w"). Plain "w" may leave old bytes
            // at the end on some providers: use it only if the new file is not shorter.
            val len = try {
                cr.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1L
            } catch (_: Exception) {
                -1L
            }
            if (len < 0 || tmp.length() < len) throw e
            cr.openOutputStream(uri, "w")
        } ?: throw java.io.FileNotFoundException("cannot write")
        try {
            stream.use { out -> tmp.inputStream().use { it.copyTo(out) } }
        } catch (e: IOException) {
            val keep = File(context.getExternalFilesDir(null) ?: context.filesDir, "unsaved-$name")
            tmp.copyTo(keep, overwrite = true)
            throw SaveException("Writing the file failed (${e.message}). A copy with your annotations is in ${keep.absolutePath}.")
        }
    }

    /** Write a complete new file to [target] ("Save as"). */
    fun saveAs(context: Context, target: Uri) = synchronized(lock) {
        val d = pdf ?: throw SaveException("This document cannot be annotated.")
        val tmp = File(context.cacheDir, "margo-save.pdf")
        try {
            d.save(tmp.absolutePath, "garbage=1,compress")
            (context.contentResolver.openOutputStream(target, "wt") ?: throw IOException("cannot write")).use { out ->
                tmp.inputStream().use { it.copyTo(out) }
            }
        } catch (e: IOException) {
            throw SaveException("Saving failed: ${e.message}")
        } catch (e: RuntimeException) {
            throw SaveException("Saving failed: ${e.message}")
        } finally {
            tmp.delete()
        }
    }

    /** The page's display list (content + annotations), or null if it cannot be loaded. */
    fun displayList(page: Int): DisplayList? = synchronized(lock) {
        if (closed) return null
        lists.get(page)?.let { return it }
        try {
            val p = doc.loadPage(page)
            try {
                p.toDisplayList(true).also { lists.put(page, it) }
            } finally {
                p.destroy()
            }
        } catch (e: RuntimeException) {
            null
        }
    }

    fun links(page: Int): List<PageLink> = synchronized(lock) {
        if (closed) return emptyList()
        links.getOrPut(page) {
            try {
                val p = doc.loadPage(page)
                try {
                    (p.links ?: emptyArray<Link>()).mapNotNull { l ->
                        val u = l.uri ?: return@mapNotNull null
                        val b = l.bounds
                        PageLink(RectF(b.x0, b.y0, b.x1, b.y1), u)
                    }
                } finally {
                    p.destroy()
                }
            } catch (e: RuntimeException) {
                emptyList()
            }
        }
    }

    /** Resolve an internal link ("#page=3", named destinations...). */
    fun resolve(uri: String): LinkTarget? = synchronized(lock) {
        if (closed) return null
        try {
            val d = doc.resolveLinkDestination(uri) ?: return null
            val page = doc.pageNumberFromLocation(d)
            if (page < 0 || page >= pageCount) return null
            LinkTarget(page, if (d.hasX()) d.x else Float.NaN, if (d.hasY()) d.y else Float.NaN)
        } catch (e: RuntimeException) {
            null
        }
    }

    fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            lists.evictAll()
            doc.destroy()
            try {
                pfd?.close()
            } catch (_: IOException) {
            }
        }
    }

    class PasswordException : IOException("This PDF is password-protected; that is not supported yet.")

    companion object {
        /** Open [uri]; slow (reads every page's size), call off the main thread. */
        fun open(context: Context, uri: Uri): PdfDocument {
            val name = displayName(context, uri)
            val (doc, keep) = openRaw(context, uri)
            if (doc.needsPassword()) {
                doc.destroy()
                keep?.close()
                throw PasswordException()
            }
            return PdfDocument(doc, keep, name, uri)
        }

        /** The MuPDF document and the file descriptor it reads (null if it reads a copy). */
        private fun openRaw(context: Context, uri: Uri): Pair<Document, ParcelFileDescriptor?> {
            val name = displayName(context, uri)
            val pfd = context.contentResolver.openFileDescriptor(uri, "r")
                ?: throw IOException("Cannot open $name")
            var stream: FdInputStream? = null
            try {
                stream = FdInputStream(pfd)
            } catch (e: IOException) {
                // Not a seekable file (e.g. a stream from another app): read a private copy.
            }
            val doc: Document
            var keep: ParcelFileDescriptor? = pfd
            if (stream != null) {
                doc = Document.openDocument(stream, "application/pdf")
            } else {
                val copy = File(context.cacheDir, "opened.pdf")
                ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input ->
                    copy.outputStream().use { input.copyTo(it) }
                }
                keep = null
                doc = Document.openDocument(copy.absolutePath)
            }
            return doc to keep
        }

        private fun displayName(context: Context, uri: Uri): String {
            try {
                context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { c -> if (c.moveToFirst() && !c.isNull(0)) return c.getString(0) }
            } catch (_: RuntimeException) {
            }
            return uri.lastPathSegment?.substringAfterLast('/') ?: "document.pdf"
        }
    }
}

/** Lets MuPDF read a file descriptor directly, with positional (thread-safe) reads. */
private class FdInputStream(pfd: ParcelFileDescriptor) : SeekableInputStream {
    private val input = FileInputStream(pfd.fileDescriptor)
    private val channel = input.channel
    private val size: Long = channel.size().also { if (it <= 0) throw IOException("not seekable") }
    private var pos = 0L

    override fun read(buf: ByteArray): Int {
        if (pos >= size) return -1
        val n = channel.read(ByteBuffer.wrap(buf), pos)
        if (n <= 0) return -1
        pos += n
        return n
    }

    override fun seek(offset: Long, whence: Int): Long {
        pos = when (whence) {
            0 -> offset
            1 -> pos + offset
            2 -> size + offset
            else -> throw IOException("bad whence $whence")
        }
        return pos
    }

    override fun position(): Long = pos
}
