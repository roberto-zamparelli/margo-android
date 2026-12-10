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
    private val doc: Document,
    private val pfd: ParcelFileDescriptor?,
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
    private val pdf: PDFDocument? = if (doc.isPDF) doc.asPDF() else null

    /** Pages changed by each undoable operation, newest last. */
    private val undoPages = ArrayList<Int>()

    /** Author written into new annotations (/T); empty = none. */
    var author: String = ""

    val editable: Boolean get() = pdf != null

    init {
        // MuPDF's journal records every change, which gives us undo.
        pdf?.enableJournal()
    }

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

    /** Run [block] on [page] as one undoable operation; the page must be redrawn afterwards. */
    private fun edit(page: Int, label: String, block: (PDFPage) -> Unit): Boolean = synchronized(lock) {
        val d = pdf ?: return false
        if (closed) return false
        val p = doc.loadPage(page) as PDFPage
        try {
            d.beginOperation(label)
            try {
                block(p)
            } finally {
                d.endOperation()
            }
            undoPages.add(page)
        } finally {
            changed(page)
            p.destroy()
        }
        true
    }

    private fun finish(a: PDFAnnotation, rgb: FloatArray) {
        a.setColor(rgb)
        if (author.isNotEmpty()) a.author = author
        a.update()
    }

    /** Freehand stroke: points x0, y0, x1, y1... in page coordinates. */
    fun addInk(page: Int, pts: FloatArray, n: Int, rgb: FloatArray, width: Float = Style.INK_WIDTH) =
        edit(page, "Draw") { p ->
            val a = p.createAnnotation(PDFAnnotation.TYPE_INK)
            a.addInkList(Array(n / 2) { Point(pts[2 * it], pts[2 * it + 1]) })
            a.borderWidth = width
            finish(a, rgb)
        }

    fun addLine(page: Int, x0: Float, y0: Float, x1: Float, y1: Float, rgb: FloatArray, width: Float = Style.INK_WIDTH) =
        edit(page, "Draw line") { p ->
            val a = p.createAnnotation(PDFAnnotation.TYPE_LINE)
            a.setLine(Point(x0, y0), Point(x1, y1))
            a.borderWidth = width
            finish(a, rgb)
        }

    /** Text markup over [rects] (one per line). Highlights are made paler, as on the desktop. */
    fun addMarkup(page: Int, style: MarkStyle, rects: List<RectF>, rgb: FloatArray) =
        edit(page, style.label) { p ->
            val a = p.createAnnotation(
                when (style) {
                    MarkStyle.HIGHLIGHT -> PDFAnnotation.TYPE_HIGHLIGHT
                    MarkStyle.UNDERLINE -> PDFAnnotation.TYPE_UNDERLINE
                    MarkStyle.STRIKEOUT -> PDFAnnotation.TYPE_STRIKE_OUT
                    MarkStyle.SQUIGGLY -> PDFAnnotation.TYPE_SQUIGGLY
                },
            )
            a.quadPoints = rects.map { Quad(it.left, it.top, it.right, it.top, it.left, it.bottom, it.right, it.bottom) }
                .toTypedArray()
            finish(a, if (style == MarkStyle.HIGHLIGHT) Style.lighter(rgb) else rgb)
        }

    /** Undo the last change; returns the page it was on, or null if there is nothing to undo. */
    fun undo(): Int? = synchronized(lock) {
        val d = pdf ?: return null
        if (closed || openEdit >= 0 || !d.canUndo()) return null
        d.undo()
        val page = undoPages.removeLastOrNull()
        if (page != null) changed(page) else {
            lists.evictAll(); annotCache.clear(); texts.evictAll()
        }
        page ?: 0
    }

    // While a comment is being edited its operation is open; Undo then cancels the edit.
    fun canUndo(): Boolean = synchronized(lock) { !closed && (openEdit >= 0 || pdf?.canUndo() == true) }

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
        val quads = if (a.hasQuadPoints()) a.quadPoints.map { RectF(Rect(it).let { r -> RectF(r.x0, r.y0, r.x1, r.y1) }) } else emptyList()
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

    private fun freeSpaceOf(p: PDFPage, rect: Box): FreeSpace {
        val m = mask(p, rect, MASK_SCALE)
        return FreeSpace(rect, m.occ, m.w, m.h, m.px.toDouble() / MASK_SCALE, m.py.toDouble() / MASK_SCALE)
    }

    /** The white space in [rect] of [page], as the page is now (for typing a comment). */
    fun freeSpace(page: Int, rect: Box): FreeSpace? = synchronized(lock) {
        if (closed) return null
        val p = doc.loadPage(page) as PDFPage
        try {
            freeSpaceOf(p, rect)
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
        anchor: Pair<Double, Double>?,
    ): Int {
        val d = pdf!!
        val box = if (anchor != null) textBox(lay) else null
        var leader: List<Pair<Double, Double>>? = null
        if (box != null) {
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
        edit(page, "Comment") { p -> xref = writeComment(p, page, rect, text, lay, color, anchor) }
        return xref
    }

    /** Delete any annotation (and a comment's leader). */
    fun deleteAnnot(page: Int, xref: Int) = edit(page, "Delete") { p -> removeAnnot(p, xref) }

    /** Result of moving / recolouring a comment: the new object number, or why it failed. */
    class Rewrite(val xref: Int?, val error: String?)

    /**
     * Move a comment by (dx, dy) and/or give it a new colour; the text is laid out again
     * in its new place and the leader re-routed (desktop: rewrite_comment).
     */
    fun rewriteComment(page: Int, xref: Int, dx: Double, dy: Double, color: DoubleArray? = null): Rewrite = synchronized(lock) {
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
            d.beginOperation(if (color != null) "Comment colour" else "Move comment")
            removeAnnot(p, xref)
            val lay = freeSpaceOf(p, r).fit(data.text)
            if (lay == null) {
                d.abandonOperation()
                changed(page)
                return Rewrite(null, "Not enough white space for this comment.")
            }
            val nx = writeComment(p, page, r, data.text, lay, color ?: data.color, data.anchor)
            d.endOperation()
            undoPages.add(page)
            changed(page)
            Rewrite(nx, null)
        } finally {
            p.destroy()
        }
    }

    // An edit of an existing comment is one undoable operation, open while the user types:
    // the comment is removed when editing starts and written again when it ends.
    private var openEdit = -1

    /** Start editing comment [xref]: it is taken off the page; returns its data. */
    fun beginCommentEdit(page: Int, xref: Int): CommentData? = synchronized(lock) {
        val d = pdf ?: return null
        if (closed || openEdit >= 0) return null
        val p = doc.loadPage(page) as PDFPage
        try {
            val a = findAnnot(p, xref) ?: return null
            val data = margoData(a)?.let { CommentData.parse(it) } ?: return null
            d.beginOperation("Edit comment")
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
            val d = pdf!!
            val p = doc.loadPage(page) as PDFPage
            try {
                val x = if (text.isNotBlank() && lay != null) writeComment(p, page, rect, text, lay, color, anchor) else null
                d.endOperation()
                undoPages.add(page)
                x
            } finally {
                openEdit = -1
                changed(page)
                p.destroy()
            }
        }
    }

    /** Give up editing: the comment goes back as it was. */
    fun cancelCommentEdit() = synchronized(lock) {
        if (openEdit < 0) return
        pdf?.abandonOperation()
        changed(openEdit)
        openEdit = -1
    }

    /** Debug builds: write a full copy, to check the annotations on the desktop. */
    fun saveCopy(path: String) = synchronized(lock) { pdf?.save(path, "") }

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
            if (doc.needsPassword()) {
                doc.destroy()
                keep?.close()
                throw PasswordException()
            }
            return PdfDocument(doc, keep, name, uri)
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
