// SPDX-License-Identifier: AGPL-3.0-or-later
package io.github.robertozamparelli.margo.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.OverScroller
import io.github.robertozamparelli.margo.pdf.PageText
import io.github.robertozamparelli.margo.pdf.PdfDocument
import io.github.robertozamparelli.margo.pdf.Style
import io.github.robertozamparelli.margo.pdf.PreviewKey
import io.github.robertozamparelli.margo.pdf.TileKey
import io.github.robertozamparelli.margo.pdf.TileRenderer
import io.github.robertozamparelli.margo.pdf.TileRenderer.Companion.TILE
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Continuous vertical view of all pages. Coordinates:
 * - document space: points, pages stacked top to bottom ([pageTop]), centred in [maxW];
 * - screen space: pixels; screen = document × [scale] − ([offX], [offY]).
 */
class PdfView(context: Context) : View(context) {

    interface Listener {
        fun onPageChanged(page: Int)
        fun onHistoryChanged(canBack: Boolean, canForward: Boolean)
        fun onExternalLink(uri: String)
        /** A message for the status line (null clears it). */
        fun onStatus(msg: String?)
        /** The document was changed (or a change undone). */
        fun onEdited()
    }

    var listener: Listener? = null

    private var doc: PdfDocument? = null
    private var renderer: TileRenderer? = null

    private var pageTop = FloatArray(0)
    private var maxW = 0f
    private var totalH = 0f

    private var scale = 1f
    private var offX = 0f
    private var offY = 0f
    private var level = 0        // tile level the view has settled on
    private var prevLevel = 0    // previous level, drawn underneath while the new one renders
    private var needsFit = true
    private var currentPage = -1

    private val history = ArrayList<Pos>()
    private val future = ArrayList<Pos>()

    private val scroller = OverScroller(context)
    private val bgPaint = Paint().apply { color = Color.rgb(0x80, 0x80, 0x80) }
    private val whitePaint = Paint().apply { color = Color.WHITE }
    private val borderPaint = Paint().apply {
        color = Color.argb(0x60, 0, 0, 0); style = Paint.Style.STROKE; strokeWidth = 1f
    }
    private val smooth = Paint(Paint.FILTER_BITMAP_FLAG)
    private val sharp = Paint()
    private val r = RectF()
    private val src = Rect()
    private val dst = Rect()
    private val dstF = RectF()

    init {
        isFocusable = true
        isFocusableInTouchMode = true
    }

    // ---- document and layout -------------------------------------------------------

    fun setDocument(d: PdfDocument?) {
        renderer?.shutdown()
        renderer = null
        doc = d
        history.clear(); future.clear()
        contentBoxes.clear()
        ghosts.clear()
        stroke = null
        mark = null
        fitMode = null
        notifyHistory()
        currentPage = -1
        if (d != null) {
            pageTop = FloatArray(d.pageCount + 1)
            var y = GAP
            maxW = 0f
            for (i in 0 until d.pageCount) {
                pageTop[i] = y
                y += d.pageBounds[i].height() + GAP
                maxW = max(maxW, d.pageBounds[i].width())
            }
            pageTop[d.pageCount] = y
            totalH = y
            renderer = TileRenderer(d) { invalidate() }
            offX = 0f; offY = 0f
            needsFit = true
            if (width > 0) fitWidth()
            requestFocus()
        }
        invalidate()
    }

    private fun fitScale() = if (maxW > 0 && width > 0) (width - 2 * MARGIN) / maxW else 1f
    private fun minScale() = fitScale() * 0.25f
    private fun maxScale() = fitScale() * 10f

    private fun contentLeft(): Float {
        val cw = maxW * scale
        return if (cw < width) (width - cw) / 2 else 0f
    }

    private fun clamp() {
        offX = offX.coerceIn(0f, max(0f, maxW * scale - width))
        offY = offY.coerceIn(0f, max(0f, totalH * scale - height))
    }

    /** Snap the scale to a tile level so tiles are drawn 1:1, and start rendering them. */
    private fun settle() {
        val lv = (scale * 1024).roundToInt()
        if (lv != level) {
            zoomAbout(lv / 1024f, width / 2f, height / 2f)
            prevLevel = level
            level = lv
        }
        invalidate()
    }

    private fun zoomAbout(newScale: Float, fx: Float, fy: Float) {
        val s = newScale.coerceIn(minScale(), maxScale())
        val dx = (fx - contentLeft() + offX) / scale
        val dy = (fy + offY) / scale
        scale = s
        offX = dx * s - (fx - contentLeft())
        offY = dy * s - fy
        clamp()
    }

    fun fitWidth() {
        if (doc == null || width == 0) return
        scroller.forceFinished(true)
        val topDoc = offY / scale
        scale = fitScale()
        offX = 0f
        offY = topDoc * scale
        needsFit = false
        clamp()
        settle()
        fitMode = Fit.WIDTH
        fitModeScale = scale
    }

    // ---- double tap: fit width -> fit text width -> whole page -> fit width ------------

    private enum class Fit { WIDTH, TEXT, PAGE }

    private var fitMode: Fit? = null
    private var fitModeScale = 0f
    private val contentBoxes = HashMap<Int, RectF?>()

    private fun cycleFit(x: Float, y: Float) {
        val d = doc ?: return
        scroller.forceFinished(true)
        val i = pageAt((y + offY) / scale).coerceAtMost(d.pageCount - 1)
        // The mode only counts if nothing (pinch, keys) changed the zoom since.
        val current = fitMode.takeIf { abs(scale - fitModeScale) < fitModeScale * 0.005f }
        var next = when (current) {
            Fit.WIDTH -> Fit.TEXT
            Fit.TEXT -> Fit.PAGE
            else -> Fit.WIDTH
        }
        val b = d.pageBounds[i]
        val box = if (next == Fit.TEXT) contentBox(i) else null
        // Not worth a step if the content fills (nearly) the whole page width.
        if (next == Fit.TEXT && (box == null || box.width() > b.width() * 0.92f)) next = Fit.PAGE
        val docY = (y + offY) / scale // keep the tapped point at the same height
        when (next) {
            Fit.WIDTH -> {
                scale = fitScale(); offX = 0f; offY = docY * scale - y
            }
            Fit.TEXT -> {
                scale = (width - 2 * MARGIN) / box!!.width()
                val boxLeftDoc = (maxW - b.width()) / 2 + (box.left - b.left)
                offX = boxLeftDoc * scale - MARGIN
                offY = docY * scale - y
            }
            Fit.PAGE -> {
                scale = min((width - 2 * MARGIN) / b.width(), (height - 2 * MARGIN) / b.height())
                offX = 0f
                offY = (pageTop[i] + b.height() / 2) * scale - height / 2f
            }
        }
        clamp()
        settle()
        fitMode = next
        fitModeScale = scale
    }

    /**
     * Box around everything printed on page [i] (text, figures), in page coordinates,
     * found by scanning its low-resolution preview for non-white pixels.
     */
    private fun contentBox(i: Int): RectF? {
        if (contentBoxes.containsKey(i)) return contentBoxes[i]
        val rend = renderer ?: return null
        val pv = rend.preview(PreviewKey(i, rend.version(i))) ?: return null // not rendered yet
        val w = pv.width; val h = pv.height
        val px = IntArray(w * h)
        pv.getPixels(px, 0, w, 0, 0, w, h)
        var x0 = w; var y0 = h; var x1 = -1; var y1 = -1
        for (yy in 0 until h) {
            val row = yy * w
            for (xx in 0 until w) {
                val c = px[row + xx]
                if ((c shr 16 and 0xff) < 235 || (c shr 8 and 0xff) < 235 || (c and 0xff) < 235) {
                    if (xx < x0) x0 = xx
                    if (xx > x1) x1 = xx
                    if (yy < y0) y0 = yy
                    if (yy > y1) y1 = yy
                }
            }
        }
        val b = doc!!.pageBounds[i]
        val k = b.width() / w
        val pad = 3f // points of breathing room around the content
        val box = if (x1 < x0) null else RectF(
            b.left + x0 * k - pad, b.top + y0 * k - pad,
            b.left + (x1 + 1) * k + pad, b.top + (y1 + 1) * k + pad,
        ).apply { intersect(b) }
        contentBoxes[i] = box
        return box
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (doc == null) return
        if (needsFit || oldw == 0) {
            fitWidth()
            return
        }
        // Keep the zoom relative to the width and the same point at the top.
        val zoom = scale / ((oldw - 2 * MARGIN) / maxW)
        val topDoc = offY / scale
        val leftDoc = offX / scale
        scale = zoom * fitScale()
        offY = topDoc * scale
        offX = leftDoc * scale
        clamp()
        level = 0
        settle()
    }

    // ---- drawing -------------------------------------------------------------------

    private fun pageRect(i: Int, out: RectF) {
        val b = doc!!.pageBounds[i]
        val left = contentLeft() - offX + (maxW - b.width()) / 2 * scale
        val top = pageTop[i] * scale - offY
        out.set(left, top, left + b.width() * scale, top + b.height() * scale)
    }

    /** First page whose bottom is below document y [yDoc]. */
    private fun pageAt(yDoc: Float): Int {
        val d = doc ?: return 0
        var lo = 0
        var hi = d.pageCount - 1
        while (lo < hi) {
            val mid = (lo + hi) / 2
            if (pageTop[mid] + d.pageBounds[mid].height() < yDoc) lo = mid + 1 else hi = mid
        }
        return lo
    }

    override fun onDraw(canvas: Canvas) {
        // Compose hosts this view without clipping: don't draw under the system bars.
        canvas.clipRect(0, 0, width, height)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)
        val d = doc ?: return
        val rend = renderer ?: return
        val scaling = scaleDetector.isInProgress
        val wanted = LinkedHashSet<Any>()
        val missing = ArrayList<Any>()

        visiblePages.clear()
        incomplete.clear()
        var i = pageAt(offY / scale)
        while (i < d.pageCount && pageTop[i] * scale - offY < height) {
            pageRect(i, r)
            visiblePages.add(i)
            canvas.drawRect(r, whitePaint)
            val ver = rend.version(i)
            val pk = PreviewKey(i, ver)
            wanted.add(pk)
            var pv = rend.preview(pk)
            val previewReady = pv != null
            if (pv == null) {
                missing.add(pk)
                // while the changed page renders, show its previous look
                val old = rend.previousVersion(i)
                if (old >= 0) pv = rend.preview(PreviewKey(i, old))
            }
            if (pv != null) canvas.drawBitmap(pv, null, r, smooth)
            if (r.width() > TileRenderer.PREVIEW_WIDTH * 1.05f) {
                if (prevLevel != 0 && prevLevel != level) drawTiles(canvas, i, prevLevel, ver, null, null)
                val ready = if (scaling) drawTiles(canvas, i, level, ver, null, null)
                else drawTiles(canvas, i, level, ver, wanted, missing)
                if (!ready) incomplete.add(i)
            } else if (!previewReady) {
                incomplete.add(i)
            }
            canvas.drawRect(r, borderPaint)
            i++
        }
        // Prefetch the previews of the next and previous page, so scrolling finds them ready.
        val first = pageAt(offY / scale)
        for (p in intArrayOf(i, first - 1)) {
            val pk = if (p in 0 until d.pageCount) PreviewKey(p, rend.version(p)) else continue
            if (rend.preview(pk) == null) {
                wanted.add(pk); missing.add(0, pk)
            }
        }
        drawOverlays(canvas)
        rend.wanted = wanted // publish only when complete: render threads read it
        rend.request(missing)

        val mid = pageAt((offY + height / 2f) / scale)
        if (mid != currentPage) {
            currentPage = mid
            post { listener?.onPageChanged(mid) }
        }
    }

    private val visiblePages = HashSet<Int>()

    /**
     * Draw the cached tiles of page [i] at [lv] and version [ver] (falling back to the
     * previous version's tiles); collect the missing ones if asked to.
     * Returns true if every visible tile of this version was there.
     */
    private fun drawTiles(canvas: Canvas, i: Int, lv: Int, ver: Int, wanted: MutableSet<Any>?, missing: MutableList<Any>?): Boolean {
        val rend = renderer!!
        val oldVer = rend.previousVersion(i)
        var all = true
        val ls = lv / 1024f
        val b = doc!!.pageBounds[i]
        val pw = ceil(b.width() * ls).toInt()
        val ph = ceil(b.height() * ls).toInt()
        val k = scale / ls // screen pixels per tile pixel
        val ox = r.left.roundToInt().toFloat()
        val oy = r.top.roundToInt().toFloat()
        val vl = max(r.left, 0f); val vt = max(r.top, 0f)
        val vr = min(r.right, width.toFloat()); val vb = min(r.bottom, height.toFloat())
        if (vr <= vl || vb <= vt) return true
        val tx0 = ((vl - ox) / k / TILE).toInt().coerceAtLeast(0)
        val ty0 = ((vt - oy) / k / TILE).toInt().coerceAtLeast(0)
        val tx1 = min(((vr - ox) / k / TILE).toInt(), (pw - 1) / TILE)
        val ty1 = min(((vb - oy) / k / TILE).toInt(), (ph - 1) / TILE)
        val exact = abs(k - 1f) < 1e-4f
        for (ty in ty0..ty1) for (tx in tx0..tx1) {
            val key = TileKey(i, lv, tx, ty, ver)
            var bmp = rend.tile(key)
            wanted?.add(key)
            if (bmp == null) {
                all = false
                missing?.add(key)
                if (oldVer >= 0) bmp = rend.tile(TileKey(i, lv, tx, ty, oldVer))
                if (bmp == null) continue
            }
            val sw = min(TILE, pw - tx * TILE)
            val sh = min(TILE, ph - ty * TILE)
            src.set(0, 0, sw, sh)
            if (exact) {
                dst.set((ox + tx * TILE).toInt(), (oy + ty * TILE).toInt(), (ox + tx * TILE + sw).toInt(), (oy + ty * TILE + sh).toInt())
                canvas.drawBitmap(bmp, src, dst, sharp)
            } else {
                dstF.set(ox + tx * TILE * k, oy + ty * TILE * k, ox + (tx * TILE + sw) * k, oy + (ty * TILE + sh) * k)
                canvas.drawBitmap(bmp, src, dstF, smooth)
            }
        }
        return all
    }

    // ---- touch ---------------------------------------------------------------------

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(det: ScaleGestureDetector): Boolean {
            zoomAbout(scale * det.scaleFactor, det.focusX, det.focusY)
            invalidate()
            return true
        }

        override fun onScaleEnd(det: ScaleGestureDetector) = settle()
    })

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            offX += dx; offY += dy
            clamp()
            invalidate()
            return true
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            if (scaleDetector.isInProgress) return false
            scroller.fling(
                offX.toInt(), offY.toInt(), -vx.toInt(), -vy.toInt(),
                0, max(0f, maxW * scale - width).toInt(), 0, max(0f, totalH * scale - height).toInt(),
            )
            postInvalidateOnAnimation()
            return true
        }

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            tapLink(e.x, e.y)
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            cycleFit(e.x, e.y)
            return true
        }
    })

    // ---- pen and finger ------------------------------------------------------------
    //
    // Fingers always move/zoom the page and follow links. The pen does the same when no
    // tool is active (VIEW); otherwise it uses the tool. Each input device (pen digitiser,
    // touch screen) sends its own DOWN..UP sequence, so gestures are tracked per device.

    /** The active pen tool. */
    var tool: Tool = Tool.VIEW
        set(value) {
            field = value
            invalidate()
        }

    private enum class Gesture { NAV, PEN_TOOL, IGNORE }

    private val gestureOf = HashMap<Int, Gesture>() // by device id
    private var penDown = false
    private var penHover = false
    private var lastPenTime = 0L
    private var hoverX = Float.NaN
    private var hoverY = Float.NaN

    private fun isPen(e: MotionEvent, i: Int = e.actionIndex): Boolean {
        val t = e.getToolType(i)
        return t == MotionEvent.TOOL_TYPE_STYLUS || t == MotionEvent.TOOL_TYPE_ERASER
    }

    /** A finger touching while the pen is on or near the screen is most likely the palm. */
    private fun palmSuspect(now: Long) = penDown || penHover || now - lastPenTime < PALM_MS

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (doc == null) return false
        val pen = isPen(e, 0)
        if (pen) lastPenTime = e.eventTime
        if (e.actionMasked == MotionEvent.ACTION_DOWN) {
            scroller.forceFinished(true)
            val g = when {
                pen && tool != Tool.VIEW -> Gesture.PEN_TOOL
                !pen && palmSuspect(e.eventTime) -> Gesture.IGNORE
                else -> Gesture.NAV
            }
            if (pen) {
                penDown = true
                penHover = false
                // Deliver every pen sample as it comes, not batched once per frame.
                requestUnbufferedDispatch(e)
                // The pen takes over from a finger gesture already in progress.
                cancelNav()
            }
            gestureOf[e.deviceId] = g
        }
        val g = gestureOf[e.deviceId] ?: return true
        when (g) {
            Gesture.IGNORE -> {}
            Gesture.NAV -> navEvent(e)
            Gesture.PEN_TOOL -> penToolEvent(e)
        }
        if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) {
            gestureOf.remove(e.deviceId)
            if (pen) penDown = false
        }
        return true
    }

    private fun navEvent(e: MotionEvent) {
        // The system marks a touch it has recognised as a palm with FLAG_CANCELED: drop the gesture.
        if (e.flags and MotionEvent.FLAG_CANCELED != 0 &&
            (e.actionMasked == MotionEvent.ACTION_POINTER_UP || e.actionMasked == MotionEvent.ACTION_UP)
        ) {
            cancelNav()
            gestureOf[e.deviceId] = Gesture.IGNORE
            return
        }
        scaleDetector.onTouchEvent(e)
        if (!scaleDetector.isInProgress || e.actionMasked != MotionEvent.ACTION_MOVE) gestures.onTouchEvent(e)
    }

    private fun cancelNav() {
        val c = MotionEvent.obtain(0, 0, MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
        scaleDetector.onTouchEvent(c)
        gestures.onTouchEvent(c)
        c.recycle()
        for ((dev, g) in gestureOf) if (g == Gesture.NAV) gestureOf[dev] = Gesture.IGNORE
    }

    override fun onHoverEvent(e: MotionEvent): Boolean {
        if (isPen(e, 0)) {
            lastPenTime = e.eventTime
            when (e.actionMasked) {
                MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE -> {
                    penHover = true; hoverX = e.x; hoverY = e.y
                }
                MotionEvent.ACTION_HOVER_EXIT -> {
                    penHover = false; hoverX = Float.NaN
                }
            }
            if (tool != Tool.VIEW) invalidate()
            return true
        }
        return super.onHoverEvent(e)
    }

    // ---- pen tools: Draw and Mark ------------------------------------------------------

    /** Mark style and colours, set by the toolbar. */
    var markStyle = MarkStyle.HIGHLIGHT
    var markRgb: FloatArray = Style.HIGHLIGHT_COLORS[Style.DEFAULT_HIGHLIGHT].second
    var inkRgb: FloatArray = Style.HIGHLIGHT_COLORS[Style.DEFAULT_DRAW].second

    /** A freehand stroke in page coordinates (points); becomes a straight line if held still. */
    private class Stroke(val page: Int, val rgb: FloatArray) {
        var pts = FloatArray(256)
        var n = 0
        var straight = false
        var endX = 0f
        var endY = 0f
        fun add(x: Float, y: Float) {
            if (n + 2 > pts.size) pts = pts.copyOf(pts.size * 2)
            pts[n++] = x; pts[n++] = y
        }
    }

    /** A mark being dragged over the text: characters i..j. */
    private class MarkDrag(val page: Int, val text: PageText, val i: Int, var j: Int, var rects: List<RectF>)

    /**
     * Something just added to the page, drawn on top until the page's new tiles are
     * ready, so the annotation never blinks.
     */
    private class Ghost(val page: Int, val stroke: Stroke?, val mark: MarkDrag?, val style: MarkStyle, val rgb: FloatArray) {
        var ver = 0
    }

    private var stroke: Stroke? = null
    private var mark: MarkDrag? = null
    private val ghosts = ArrayList<Ghost>()
    private val incomplete = HashSet<Int>() // visible pages still waiting for new tiles
    private var restX = 0f
    private var restY = 0f

    private val inkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val markLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val markFillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val inkPath = android.graphics.Path()
    private val cursorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 2f; color = Color.argb(0xc0, 0x30, 0x30, 0x30)
    }

    /** Holding the pen still for half a second turns the stroke into a straight line. */
    private val hold = Runnable {
        val s = stroke ?: return@Runnable
        if (!s.straight && s.n >= 4 && dist(s.pts[0], s.pts[1], s.pts[s.n - 2], s.pts[s.n - 1]) * scale > 8) {
            s.straight = true
            s.endX = s.pts[s.n - 2]; s.endY = s.pts[s.n - 1]
            listener?.onStatus("Straight line: lift the pen to finish (you can still move the end).")
            invalidate()
        }
    }

    private fun dist(x0: Float, y0: Float, x1: Float, y1: Float) =
        kotlin.math.hypot(x1 - x0, y1 - y0)

    /** Screen point to page coordinates of page [page]. */
    private fun toPage(page: Int, x: Float, y: Float, out: FloatArray) {
        pageRect(page, r)
        val b = doc!!.pageBounds[page]
        out[0] = (x - r.left) / scale + b.left
        out[1] = (y - r.top) / scale + b.top
    }

    private val pt = FloatArray(2)

    private fun penToolEvent(e: MotionEvent) {
        val d = doc ?: return
        if (!d.editable) {
            if (e.actionMasked == MotionEvent.ACTION_DOWN) listener?.onStatus("This document cannot be annotated.")
            return
        }
        when (tool) {
            Tool.DRAW -> drawEvent(e)
            Tool.MARK -> markEvent(e)
            else -> {}
        }
        invalidate()
    }

    private fun drawEvent(e: MotionEvent) {
        val d = doc!!
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val i = pageAt((e.y + offY) / scale)
                if (i >= d.pageCount) return
                toPage(i, e.x, e.y, pt)
                stroke = Stroke(i, inkRgb).also { it.add(pt[0], pt[1]) }
                restX = pt[0]; restY = pt[1]
                removeCallbacks(hold)
                postDelayed(hold, Style.HOLD_MS)
            }
            MotionEvent.ACTION_MOVE -> {
                val s = stroke ?: return
                for (h in 0..e.historySize) {
                    val x = if (h < e.historySize) e.getHistoricalX(0, h) else e.x
                    val y = if (h < e.historySize) e.getHistoricalY(0, h) else e.y
                    toPage(s.page, x, y, pt)
                    if (s.straight) {
                        s.endX = pt[0]; s.endY = pt[1]
                    } else {
                        // skip samples closer than 0.2 pt: the file stays small, the line identical
                        if (dist(s.pts[s.n - 2], s.pts[s.n - 1], pt[0], pt[1]) >= 0.2f) s.add(pt[0], pt[1])
                        if (dist(restX, restY, pt[0], pt[1]) * scale > 3) { // still moving
                            restX = pt[0]; restY = pt[1]
                            removeCallbacks(hold)
                            postDelayed(hold, Style.HOLD_MS)
                        }
                    }
                }
            }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(hold)
                val s = stroke ?: return
                stroke = null
                val p = s.pts
                if (s.straight) {
                    listener?.onStatus(null)
                    if (d.addLine(s.page, p[0], p[1], s.endX, s.endY, s.rgb)) committed(Ghost(s.page, s, null, markStyle, s.rgb))
                } else {
                    var far = 0f
                    var k = 2
                    while (k < s.n) { far = max(far, dist(p[0], p[1], p[k], p[k + 1])); k += 2 }
                    // a tap or a tiny slip is not a drawing
                    if (s.n >= 4 && far * scale > 3 && d.addInk(s.page, p, s.n, s.rgb)) {
                        committed(Ghost(s.page, s, null, markStyle, s.rgb))
                    }
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(hold)
                stroke = null
            }
        }
    }

    private fun markEvent(e: MotionEvent) {
        val d = doc!!
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val i = pageAt((e.y + offY) / scale)
                if (i >= d.pageCount) return
                val text = d.pageText(i)
                if (text == null || text.size == 0) {
                    listener?.onStatus("No text on this page.")
                    return
                }
                toPage(i, e.x, e.y, pt)
                if (!text.onText(pt[0], pt[1], max(2f, 10f / scale))) {
                    listener?.onStatus("Start the stroke on the text.")
                    return
                }
                listener?.onStatus(null)
                val n = text.nearest(pt[0], pt[1])
                mark = MarkDrag(i, text, n, n, text.lineRects(n, n))
            }
            MotionEvent.ACTION_MOVE -> {
                val m = mark ?: return
                toPage(m.page, e.x, e.y, pt)
                val j = m.text.nearest(pt[0], pt[1])
                if (j != m.j) {
                    m.j = j
                    m.rects = m.text.lineRects(m.i, j)
                }
            }
            MotionEvent.ACTION_UP -> {
                val m = mark ?: return
                mark = null
                if (m.rects.isNotEmpty() && d.addMarkup(m.page, markStyle, m.rects, markRgb)) {
                    committed(Ghost(m.page, null, m, markStyle, markRgb))
                }
            }
            MotionEvent.ACTION_CANCEL -> mark = null
        }
    }

    private fun committed(g: Ghost) {
        val rend = renderer ?: return
        rend.pageChanged(g.page)
        g.ver = rend.version(g.page)
        ghosts.add(g)
        listener?.onEdited()
    }

    /** Undo the last annotation change. */
    fun undo() {
        val d = doc ?: return
        val page = d.undo() ?: return
        renderer?.pageChanged(page)
        ghosts.clear()
        listener?.onEdited()
        invalidate()
    }

    private fun drawStroke(canvas: Canvas, s: Stroke) {
        pageRect(s.page, r)
        val b = doc!!.pageBounds[s.page]
        val p = s.pts
        fun sx(x: Float) = r.left + (x - b.left) * scale
        fun sy(y: Float) = r.top + (y - b.top) * scale
        inkPaint.color = Style.argb(s.rgb)
        inkPath.rewind()
        inkPath.moveTo(sx(p[0]), sy(p[1]))
        if (s.straight) {
            inkPath.lineTo(sx(s.endX), sy(s.endY))
        } else {
            var k = 2
            while (k < s.n) {
                inkPath.lineTo(sx(p[k]), sy(p[k + 1])); k += 2
            }
            if (s.n == 2) inkPath.rLineTo(0.01f, 0f) // a dot
        }
        canvas.drawPath(inkPath, inkPaint)
    }

    /** Live look of a mark, as on the desktop (the PDF's own appearance replaces it). */
    private fun drawMark(canvas: Canvas, m: MarkDrag, style: MarkStyle, rgb: FloatArray) {
        pageRect(m.page, r)
        val b = doc!!.pageBounds[m.page]
        val z = scale
        if (style == MarkStyle.HIGHLIGHT) {
            markFillPaint.color = Style.argb(Style.lighter(rgb), 160)
            for (q in m.rects) {
                canvas.drawRect(r.left + (q.left - b.left) * z, r.top + (q.top - b.top) * z,
                    r.left + (q.right - b.left) * z, r.top + (q.bottom - b.top) * z, markFillPaint)
            }
            return
        }
        markLinePaint.color = Style.argb(rgb)
        markLinePaint.strokeWidth = max(1f, 0.8f * z)
        for (q in m.rects) {
            val x0 = r.left + (q.left - b.left) * z
            val x1 = r.left + (q.right - b.left) * z
            val top = r.top + (q.top - b.top) * z
            val h = q.height() * z
            when (style) {
                MarkStyle.STRIKEOUT -> canvas.drawLine(x0, top + h * 0.55f, x1, top + h * 0.55f, markLinePaint)
                MarkStyle.UNDERLINE -> canvas.drawLine(x0, top + h * 0.88f, x1, top + h * 0.88f, markLinePaint)
                else -> { // wavy
                    val y = top + h * 0.92f
                    val amp = 1.2f * z
                    val step = 2f * z
                    inkPath.rewind()
                    var x = x0
                    var up = true
                    inkPath.moveTo(x, y - amp)
                    while (x <= x1) {
                        inkPath.lineTo(x, if (up) y - amp else y + amp)
                        x += step; up = !up
                    }
                    canvas.drawPath(inkPath, markLinePaint)
                }
            }
        }
    }

    private fun drawOverlays(canvas: Canvas) {
        inkPaint.strokeWidth = max(1f, Style.INK_WIDTH * scale)
        // Ghosts stay until their page has been rendered again with the new annotation.
        ghosts.removeAll { g ->
            val visible = g.page in visiblePages
            if (visible && g.page in incomplete) {
                g.stroke?.let { drawStroke(canvas, it) }
                g.mark?.let { drawMark(canvas, it, g.style, g.rgb) }
                false
            } else {
                !visible || (renderer?.version(g.page) ?: 0) >= g.ver
            }
        }
        if (ghosts.isNotEmpty()) postInvalidateOnAnimation()
        stroke?.let { drawStroke(canvas, it) }
        mark?.let { drawMark(canvas, it, markStyle, markRgb) }
        if (tool != Tool.VIEW && penHover && !hoverX.isNaN()) {
            canvas.drawCircle(hoverX, hoverY, 6f * resources.displayMetrics.density, cursorPaint)
        }
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            offX = scroller.currX.toFloat()
            offY = scroller.currY.toFloat()
            clamp()
            postInvalidateOnAnimation()
        }
    }

    // ---- links and history -----------------------------------------------------------

    private fun tapLink(x: Float, y: Float) {
        val d = doc ?: return
        val i = pageAt((y + offY) / scale)
        if (i >= d.pageCount) return
        pageRect(i, r)
        if (!r.contains(x, y)) return
        val b = d.pageBounds[i]
        val px = (x - r.left) / scale + b.left
        val py = (y - r.top) / scale + b.top
        val slop = 4f / scale * resources.displayMetrics.density // a little tolerance for fingers
        val link = d.links(i).firstOrNull {
            px >= it.bounds.left - slop && px <= it.bounds.right + slop &&
                py >= it.bounds.top - slop && py <= it.bounds.bottom + slop
        } ?: return
        if (link.uri.startsWith("#") || !com.artifex.mupdf.fitz.Link.isExternal(link.uri)) {
            val t = d.resolve(link.uri) ?: return
            pushHistory()
            showPage(t.page, t.y)
        } else {
            listener?.onExternalLink(link.uri)
        }
    }

    /** Position of the view, independent of the view's size. */
    private data class Pos(val x: Float, val y: Float, val zoom: Float)

    private fun pos() = Pos(offX / scale, offY / scale, scale / fitScale())

    private fun restore(p: Pos) {
        scroller.forceFinished(true)
        scale = p.zoom * fitScale()
        offX = p.x * scale
        offY = p.y * scale
        clamp()
        settle()
    }

    private fun pushHistory() {
        history.add(pos())
        if (history.size > 100) history.removeAt(0)
        future.clear()
        notifyHistory()
    }

    private fun notifyHistory() = listener?.onHistoryChanged(history.isNotEmpty(), future.isNotEmpty())

    fun back() {
        if (history.isEmpty()) return
        future.add(pos())
        restore(history.removeAt(history.size - 1))
        notifyHistory()
    }

    fun forward() {
        if (future.isEmpty()) return
        history.add(pos())
        restore(future.removeAt(future.size - 1))
        notifyHistory()
    }

    /** Jump to [page] (0-based), recording the jump in the history. */
    fun goToPage(page: Int) {
        val d = doc ?: return
        pushHistory()
        showPage(page.coerceIn(0, d.pageCount - 1), Float.NaN)
    }

    private fun showPage(page: Int, yInPage: Float) {
        scroller.forceFinished(true)
        val b = doc!!.pageBounds[page]
        offY = if (yInPage.isNaN()) (pageTop[page] - GAP) * scale
        else (pageTop[page] + (yInPage - b.top)) * scale - 24 * resources.displayMetrics.density
        clamp()
        invalidate()
    }

    // ---- keyboard ------------------------------------------------------------------

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (doc == null) return super.onKeyDown(keyCode, event)
        val line = height * 0.1f
        val screen = height * 0.9f
        when {
            event.isCtrlPressed && (keyCode == KeyEvent.KEYCODE_EQUALS || keyCode == KeyEvent.KEYCODE_PLUS || keyCode == KeyEvent.KEYCODE_NUMPAD_ADD) -> {
                zoomAbout(scale * 1.25f, width / 2f, height / 2f); settle()
            }
            event.isCtrlPressed && (keyCode == KeyEvent.KEYCODE_MINUS || keyCode == KeyEvent.KEYCODE_NUMPAD_SUBTRACT) -> {
                zoomAbout(scale / 1.25f, width / 2f, height / 2f); settle()
            }
            event.isCtrlPressed && keyCode == KeyEvent.KEYCODE_0 -> fitWidth()
            event.isAltPressed && keyCode == KeyEvent.KEYCODE_DPAD_LEFT -> back()
            event.isAltPressed && keyCode == KeyEvent.KEYCODE_DPAD_RIGHT -> forward()
            // The Honor keyboard has no Page Down / Page Up keys: Alt+Down / Alt+Up instead.
            event.isAltPressed && keyCode == KeyEvent.KEYCODE_DPAD_DOWN -> pageStep(1)
            event.isAltPressed && keyCode == KeyEvent.KEYCODE_DPAD_UP -> pageStep(-1)
            keyCode == KeyEvent.KEYCODE_DPAD_DOWN -> pan(0f, line)
            keyCode == KeyEvent.KEYCODE_DPAD_UP -> pan(0f, -line)
            keyCode == KeyEvent.KEYCODE_DPAD_RIGHT -> pan(line, 0f)
            keyCode == KeyEvent.KEYCODE_DPAD_LEFT -> pan(-line, 0f)
            keyCode == KeyEvent.KEYCODE_PAGE_DOWN -> pageStep(1)
            keyCode == KeyEvent.KEYCODE_PAGE_UP -> pageStep(-1)
            keyCode == KeyEvent.KEYCODE_SPACE -> pageStep(if (event.isShiftPressed) -1 else 1)
            keyCode == KeyEvent.KEYCODE_MOVE_HOME -> pan(0f, -offY)
            keyCode == KeyEvent.KEYCODE_MOVE_END -> pan(0f, totalH * scale)
            else -> return super.onKeyDown(keyCode, event)
        }
        return true
    }

    /**
     * Page Down / Page Up aligned to the pages (port of desktop page_step): a page taller
     * than the window is shown in steps that end with its bottom edge at the bottom of the
     * window; the next step starts at the top of the following page. Two half pages are
     * never shown together.
     */
    private fun pageStep(direction: Int) {
        val d = doc ?: return
        scroller.forceFinished(true)
        val h = height.toFloat()
        val ov = 30f // overlap between steps (pixels)
        fun top(k: Int) = pageTop[k] * scale
        // the strip above the first page counts as being at its top
        val y = max(offY, top(0))
        fun bottom(k: Int) = (pageTop[k] + d.pageBounds[k].height()) * scale
        // the page at the top of the window
        var i = 0
        for (k in 0 until d.pageCount) if (top(k) <= y + 2) i = k else break
        val target = if (direction > 0) {
            when {
                y < top(i) - 2 -> top(i)                       // in the gap above a page
                bottom(i) - (y + h) > 2 -> {                    // the page continues below
                    val rest = bottom(i) - (y + h)
                    if (rest <= h - ov) bottom(i) - h else y + h - ov
                }
                i + 1 < d.pageCount -> top(i + 1)               // page end visible: next page
                else -> bottom(i) - h + GAP * scale
            }
        } else {
            when {
                y > top(i) + 2 -> if (y - top(i) <= h - ov) top(i) else y - h + ov // up inside the page
                i > 0 -> if (bottom(i - 1) - top(i - 1) <= h) top(i - 1) else bottom(i - 1) - h
                else -> 0f
            }
        }
        offY = target
        clamp()
        invalidate()
    }

    private fun pan(dx: Float, dy: Float) {
        scroller.forceFinished(true)
        offX += dx; offY += dy
        clamp()
        invalidate()
    }

    override fun onGenericMotionEvent(e: MotionEvent): Boolean {
        if (doc != null && e.actionMasked == MotionEvent.ACTION_SCROLL) {
            val v = e.getAxisValue(MotionEvent.AXIS_VSCROLL)
            if (e.metaState and KeyEvent.META_CTRL_ON != 0) {
                zoomAbout(scale * (if (v > 0) 1.1f else 1 / 1.1f), e.x, e.y); settle()
            } else {
                pan(-e.getAxisValue(MotionEvent.AXIS_HSCROLL) * 120f, -v * 120f)
            }
            return true
        }
        return super.onGenericMotionEvent(e)
    }

    companion object {
        private const val GAP = 8f     // points between pages
        private const val MARGIN = 6f  // pixels left and right at fit width
        private const val PALM_MS = 250L // finger ignored this long after the pen was near
    }
}
