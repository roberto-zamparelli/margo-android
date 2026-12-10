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
import io.github.robertozamparelli.margo.pdf.PdfDocument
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
        strokes.clear()
        stroke = null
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
        val pv = renderer?.preview(i) ?: return null // not rendered yet: try again later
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

        var i = pageAt(offY / scale)
        while (i < d.pageCount && pageTop[i] * scale - offY < height) {
            pageRect(i, r)
            canvas.drawRect(r, whitePaint)
            wanted.add(PreviewKey(i))
            val pv = rend.preview(i)
            if (pv != null) canvas.drawBitmap(pv, null, r, smooth) else missing.add(PreviewKey(i))
            if (r.width() > TileRenderer.PREVIEW_WIDTH * 1.05f) {
                if (prevLevel != 0 && prevLevel != level) drawTiles(canvas, i, prevLevel, null, null)
                if (scaling) drawTiles(canvas, i, level, null, null)
                else drawTiles(canvas, i, level, wanted, missing)
            }
            canvas.drawRect(r, borderPaint)
            i++
        }
        // Prefetch the previews of the next and previous page, so scrolling finds them ready.
        val first = pageAt(offY / scale)
        for (p in intArrayOf(i, first - 1)) {
            if (p in 0 until d.pageCount && rend.preview(p) == null) {
                wanted.add(PreviewKey(p)); missing.add(0, PreviewKey(p))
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

    /** Draw the cached tiles of page [i] at [lv]; collect the missing ones if asked to. */
    private fun drawTiles(canvas: Canvas, i: Int, lv: Int, wanted: MutableSet<Any>?, missing: MutableList<Any>?) {
        val rend = renderer!!
        val ls = lv / 1024f
        val b = doc!!.pageBounds[i]
        val pw = ceil(b.width() * ls).toInt()
        val ph = ceil(b.height() * ls).toInt()
        val k = scale / ls // screen pixels per tile pixel
        val ox = r.left.roundToInt().toFloat()
        val oy = r.top.roundToInt().toFloat()
        val vl = max(r.left, 0f); val vt = max(r.top, 0f)
        val vr = min(r.right, width.toFloat()); val vb = min(r.bottom, height.toFloat())
        if (vr <= vl || vb <= vt) return
        val tx0 = ((vl - ox) / k / TILE).toInt().coerceAtLeast(0)
        val ty0 = ((vt - oy) / k / TILE).toInt().coerceAtLeast(0)
        val tx1 = min(((vr - ox) / k / TILE).toInt(), (pw - 1) / TILE)
        val ty1 = min(((vb - oy) / k / TILE).toInt(), (ph - 1) / TILE)
        val exact = abs(k - 1f) < 1e-4f
        for (ty in ty0..ty1) for (tx in tx0..tx1) {
            val key = TileKey(i, lv, tx, ty)
            val bmp = rend.tile(key)
            wanted?.add(key)
            if (bmp == null) {
                missing?.add(key)
                continue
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

    // ---- pen tools ---------------------------------------------------------------------

    /** A freehand stroke, in page coordinates (points). Not saved yet (milestone 4). */
    private class Stroke(val page: Int) {
        var pts = FloatArray(64)
        var n = 0
        fun add(x: Float, y: Float) {
            if (n + 2 > pts.size) pts = pts.copyOf(pts.size * 2)
            pts[n++] = x; pts[n++] = y
        }
    }

    private val strokes = ArrayList<Stroke>()
    private var stroke: Stroke? = null
    private val inkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(217, 26, 26) // desktop's default ink colour (0.85, 0.1, 0.1)
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val inkPath = android.graphics.Path()
    private val cursorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 2f; color = Color.argb(0xc0, 0x30, 0x30, 0x30)
    }

    private fun penToolEvent(e: MotionEvent) {
        if (tool != Tool.DRAW) return // the other tools come with milestones 4 and 5
        val d = doc ?: return
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val i = pageAt((e.y + offY) / scale)
                if (i >= d.pageCount) return
                pageRect(i, r)
                stroke = Stroke(i).also { addPoint(it, e.x, e.y) }
            }
            MotionEvent.ACTION_MOVE -> {
                val s = stroke ?: return
                for (h in 0 until e.historySize) addPoint(s, e.getHistoricalX(0, h), e.getHistoricalY(0, h))
                addPoint(s, e.x, e.y)
            }
            MotionEvent.ACTION_UP -> {
                stroke?.let { addPoint(it, e.x, e.y); strokes.add(it) }
                stroke = null
            }
            MotionEvent.ACTION_CANCEL -> stroke = null
        }
        invalidate()
    }

    private fun addPoint(s: Stroke, x: Float, y: Float) {
        pageRect(s.page, r)
        val b = doc!!.pageBounds[s.page]
        s.add((x - r.left) / scale + b.left, (y - r.top) / scale + b.top)
    }

    private fun drawStroke(canvas: Canvas, s: Stroke) {
        pageRect(s.page, r)
        val b = doc!!.pageBounds[s.page]
        val p = s.pts
        inkPath.rewind()
        inkPath.moveTo(r.left + (p[0] - b.left) * scale, r.top + (p[1] - b.top) * scale)
        var k = 2
        while (k < s.n) {
            inkPath.lineTo(r.left + (p[k] - b.left) * scale, r.top + (p[k + 1] - b.top) * scale)
            k += 2
        }
        if (s.n == 2) inkPath.rLineTo(0.01f, 0f) // a dot
        canvas.drawPath(inkPath, inkPaint)
    }

    private fun drawOverlays(canvas: Canvas) {
        inkPaint.strokeWidth = max(1f, INK_WIDTH * scale)
        for (s in strokes) drawStroke(canvas, s)
        stroke?.let { drawStroke(canvas, it) }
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
            keyCode == KeyEvent.KEYCODE_DPAD_DOWN -> pan(0f, line)
            keyCode == KeyEvent.KEYCODE_DPAD_UP -> pan(0f, -line)
            keyCode == KeyEvent.KEYCODE_DPAD_RIGHT -> pan(line, 0f)
            keyCode == KeyEvent.KEYCODE_DPAD_LEFT -> pan(-line, 0f)
            keyCode == KeyEvent.KEYCODE_PAGE_DOWN -> pan(0f, screen)
            keyCode == KeyEvent.KEYCODE_PAGE_UP -> pan(0f, -screen)
            keyCode == KeyEvent.KEYCODE_SPACE -> pan(0f, if (event.isShiftPressed) -screen else screen)
            keyCode == KeyEvent.KEYCODE_MOVE_HOME -> pan(0f, -offY)
            keyCode == KeyEvent.KEYCODE_MOVE_END -> pan(0f, totalH * scale)
            else -> return super.onKeyDown(keyCode, event)
        }
        return true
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
        private const val INK_WIDTH = 1f // points, as on the desktop
    }
}
