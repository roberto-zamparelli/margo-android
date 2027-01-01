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
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.OverScroller
import io.github.robertozamparelli.margo.comment.Box
import io.github.robertozamparelli.margo.comment.COMMENT_MAX_FS
import io.github.robertozamparelli.margo.comment.TIGHT_MAX_FS
import io.github.robertozamparelli.margo.comment.TIGHT_MIN_FS
import io.github.robertozamparelli.margo.comment.TIGHT_PAD
import io.github.robertozamparelli.margo.comment.TIGHT_READABLE_DP
import io.github.robertozamparelli.margo.comment.COMMENT_COLORS
import io.github.robertozamparelli.margo.comment.FreeSpace
import io.github.robertozamparelli.margo.comment.Helv
import io.github.robertozamparelli.margo.comment.LEADER_LIGHTEN
import io.github.robertozamparelli.margo.comment.LEADER_WIDTH
import io.github.robertozamparelli.margo.comment.LINE_SPACING
import io.github.robertozamparelli.margo.comment.Layout
import io.github.robertozamparelli.margo.comment.TextLine
import io.github.robertozamparelli.margo.comment.lighter
import io.github.robertozamparelli.margo.comment.textBox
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
        /** An annotation was selected ("comment", "annotation") or deselected (null). */
        fun onSelectionChanged(kind: String?)
        /** A comment is being typed (true) or no longer (false). */
        fun onSessionChanged(active: Boolean)
        /** Ask the user; [yes] runs if they agree. */
        fun onConfirm(title: String, message: String, yes: () -> Unit)

        /** The pen was held still on empty space (the desktop's right-click). */
        fun onPenLongPress()

        /** Text was selected ([summary] for the status line) or the selection cleared (null). */
        fun onTextSelection(summary: String?)

        /** An arrow point waits for its comment rectangle (true) or no longer (false). */
        fun onArrowPending(pending: Boolean) {}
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

    /**
     * Dark mode: pages are shown with light and dark swapped but colours kept (like CSS
     * invert + hue-rotate(180deg)): a yellow highlight stays yellowish, red comments reddish.
     * Only the screen changes, never the PDF.
     */
    var dark = false
        set(value) {
            field = value
            val f = if (value) android.graphics.ColorMatrixColorFilter(darkMatrix()) else null
            smooth.colorFilter = f
            sharp.colorFilter = f
            whitePaint.color = if (value) Color.BLACK else Color.WHITE
            bgPaint.color = if (value) Color.rgb(0x30, 0x30, 0x30) else Color.rgb(0x80, 0x80, 0x80)
            invalidate()
        }

    private fun darkMatrix(): android.graphics.ColorMatrix {
        val invert = android.graphics.ColorMatrix(
            floatArrayOf(
                -1f, 0f, 0f, 0f, 255f,
                0f, -1f, 0f, 0f, 255f,
                0f, 0f, -1f, 0f, 255f,
                0f, 0f, 0f, 1f, 0f,
            ),
        )
        // hue rotation by 180 degrees (the matrix of CSS hue-rotate)
        val c = -1f
        val sn = 0f
        val hue = android.graphics.ColorMatrix(
            floatArrayOf(
                0.213f + c * 0.787f - sn * 0.213f, 0.715f - c * 0.715f - sn * 0.715f, 0.072f - c * 0.072f + sn * 0.928f, 0f, 0f,
                0.213f - c * 0.213f + sn * 0.143f, 0.715f + c * 0.285f + sn * 0.140f, 0.072f - c * 0.072f - sn * 0.283f, 0f, 0f,
                0.213f - c * 0.213f - sn * 0.787f, 0.715f - c * 0.715f + sn * 0.715f, 0.072f + c * 0.928f + sn * 0.072f, 0f, 0f,
                0f, 0f, 0f, 1f, 0f,
            ),
        )
        invert.postConcat(hue)
        return invert
    }
    private val r = RectF()
    private val src = Rect()
    private val dst = Rect()
    private val dstF = RectF()

    init {
        isFocusable = true
        isFocusableInTouchMode = true
    }

    // ---- document and layout -------------------------------------------------------

    fun setDocument(d: PdfDocument?, state: ViewState? = null) {
        renderer?.shutdown()
        renderer = null
        doc = d
        history.clear(); future.clear()
        contentBoxes.clear()
        ghosts.clear()
        stroke = null
        erase = null
        mark = null
        session = null
        cdrag = null
        pendingAnchor = null
        selPage = -1
        selBox = null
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
            if (state != null && width > 0) {
                needsFit = false
                restore(state.pos)
                history.addAll(state.history)
                future.addAll(state.future)
                notifyHistory()
            }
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

    /**
     * In "fit text width" the text edges sit at the screen edges, and a slightly slanted
     * drag would push them off: there finger and pen scroll only vertically. A pinch, or a
     * double tap to another fit, unlocks it (arrow keys still pan sideways).
     */
    private val lockX get() = fitMode == Fit.TEXT && abs(scale - fitModeScale) < fitModeScale * 0.005f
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

    // When a toolbar row appears or goes (e.g. on selecting a comment), the view's top edge
    // moves: scroll by the same amount, so that the page does not jump under the pen.
    private var lastTop = Int.MIN_VALUE
    private var lastWidth = 0

    private val winPos = IntArray(2)

    // Compose lays out its children while drawing, after pre-draw listeners have run: so the
    // shift is applied in onDraw, where the new position is known; the listener only makes
    // sure onDraw runs when the view was moved without being invalidated.
    private val keepInPlace = android.view.ViewTreeObserver.OnPreDrawListener {
        getLocationInWindow(winPos)
        if (winPos[1] != lastTop) invalidate()
        true
    }

    /** Keep the page still on screen when a bar above the view appears or disappears. */
    private fun keepPageInPlace() {
        getLocationInWindow(winPos)
        val top = winPos[1]
        if (doc != null && lastTop != Int.MIN_VALUE && top != lastTop && width == lastWidth) {
            offY += top - lastTop
            clamp()
        }
        lastTop = top
        lastWidth = width
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        viewTreeObserver.addOnPreDrawListener(keepInPlace)
    }

    override fun onDetachedFromWindow() {
        viewTreeObserver.removeOnPreDrawListener(keepInPlace)
        super.onDetachedFromWindow()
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
        // the on-screen keyboard shrinks the view from below: keep the comment being typed in sight
        if (session != null) keepSessionVisible()
        level = 0
        settle()
    }

    /**
     * Scroll so that the comment being typed is visible above the keyboard: its whole
     * rectangle if it fits on screen, otherwise at least the line with the cursor.
     */
    private fun keepSessionVisible() {
        val s = session ?: return
        if (doc == null || height == 0) return
        val m = 16 * resources.displayMetrics.density
        val top = sy(s.page, s.rect.y0)
        val bottom = sy(s.page, s.rect.y1)
        if (bottom > height - m) offY += min(bottom - (height - m), top - m).coerceAtLeast(0f)
        else if (top < m) offY += top - m
        clamp()
        val c = s.carets.getOrNull(s.cur)
        val fs = s.layout?.fs ?: 0.0
        if (c != null) {
            val cTop = sy(s.page, c.second - fs)
            val cBottom = sy(s.page, c.second + fs * 0.4)
            if (cBottom > height - m) offY += cBottom - (height - m)
            else if (cTop < m) offY += cTop - m
            clamp()
        }
        invalidate()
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
        keepPageInPlace()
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
        override fun onScaleBegin(det: ScaleGestureDetector): Boolean {
            fitMode = null // a pinch leaves the fit (and its vertical-only scrolling)
            return true
        }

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
            if (!lockX) offX += dx
            offY += dy
            clamp()
            invalidate()
            return true
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            if (scaleDetector.isInProgress) return false
            scroller.fling(
                offX.toInt(), offY.toInt(), if (lockX) 0 else -vx.toInt(), -vy.toInt(),
                0, max(0f, maxW * scale - width).toInt(), 0, max(0f, totalH * scale - height).toInt(),
            )
            postInvalidateOnAnimation()
            return true
        }

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            tap(e.x, e.y)
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (!doubleTapComment(e.x, e.y)) cycleFit(e.x, e.y)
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
            commitSession() // as on the desktop, changing tool finishes the comment
            clearTextSel()
            clearSelection()
            pendingAnchor = null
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
                pen && (tool != Tool.VIEW || session != null || onSelectedComment(e.x, e.y)) -> Gesture.PEN_TOOL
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
    private class MarkDrag(val page: Int, val text: PageText, val i: Int, var j: Int, var rects: List<RectF>, val style: MarkStyle)

    /**
     * Something just added to the page, drawn on top until the page's new tiles are
     * ready, so the annotation never blinks.
     */
    private class Ghost(
        val page: Int, val stroke: Stroke?, val mark: MarkDrag?, val style: MarkStyle, val rgb: FloatArray,
        val comment: GhostComment? = null, val erase: Erase? = null,
    ) {
        var ver = 0
    }

    private class GhostComment(val lines: List<TextLine>, val marks: List<TextLine>, val fs: Double, val color: DoubleArray, val box: Box?)

    /** Draw tool: the pen removes the drawings it crosses instead of drawing (desktop: draw_mode). */
    var erasing = false
        set(value) {
            field = value
            removeCallbacks(hold)
            stroke = null
            erase = null
            invalidate()
        }

    /** An eraser stroke: its path, the page's drawings and those touched so far. */
    private class Erase(val page: Int, val cands: List<PdfDocument.AnnotInfo>, var x: Float, var y: Float) {
        val hit = LinkedHashSet<Int>()
    }

    private var erase: Erase? = null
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
    private val erasePaint = Paint(inkPaint)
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

    // Long press of the pen on empty space = the desktop's right-click: Comment <-> Mark,
    // next colour in Draw. Only if the pen stays still from the start.
    private var pressX = 0f
    private var pressY = 0f
    private var pressFired = false
    private val longPress = Runnable {
        pressFired = true
        stroke = null
        erase = null
        mark = null
        cdrag = null
        performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
        listener?.onPenLongPress()
        invalidate()
    }

    /** Is the screen point on (or very near) a character? */
    private fun onTextAt(x: Float, y: Float): Boolean {
        val d = doc ?: return false
        val i = pageAt((y + offY) / scale)
        if (i >= d.pageCount) return false
        val text = d.pageText(i) ?: return false
        if (text.size == 0) return false
        toPage(i, x, y, pt)
        return text.onText(pt[0], pt[1], max(2f, 10f / scale))
    }

    /**
     * The pen's side button (S Pen and similar) held as the stroke begins: in Draw the
     * stroke erases, in Mark it clears marks (away from the text: back to Comment), in
     * Comment it switches to Mark. Decided at the start of each stroke; presses
     * while hovering are left to the system.
     */
    private var buttonStroke = false

    /** True if the event belongs to a long press (and must not reach the tool). */
    private fun longPressEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pressFired = false
                removeCallbacks(longPress)
                if (buttonStroke) return false
                if (session != null || tool !in setOf(Tool.COMMENT, Tool.MARK, Tool.DRAW)) return false
                val pg = pagePoint(e.x, e.y)
                if (pg >= 0 && doc?.annotAt(pg, pp[0], pp[1], max(4f, 12f / scale)) != null) return false
                pressX = e.x
                pressY = e.y
                postDelayed(longPress, LONG_PRESS_MS)
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                if (pressFired) return true
                if (kotlin.math.hypot(e.x - pressX, e.y - pressY) > LONG_PRESS_SLOP_DP * resources.displayMetrics.density) {
                    removeCallbacks(longPress)
                }
                return false
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPress)
                return pressFired.also { pressFired = false }
            }
        }
        return pressFired
    }

    private fun penToolEvent(e: MotionEvent) {
        val d = doc ?: return
        if (tool == Tool.SELECT && session == null && cdrag == null) { // selecting does not change the file
            selectEvent(e)
            invalidate()
            return
        }
        if (!d.editable) {
            if (e.actionMasked == MotionEvent.ACTION_DOWN) listener?.onStatus("This document cannot be annotated.")
            return
        }
        if (e.actionMasked == MotionEvent.ACTION_DOWN) {
            buttonStroke = e.buttonState and PEN_BUTTONS != 0
            // the button in Comment, or in Mark away from the text: as the long press
            // (desktop: right-click), Comment <-> Mark
            if (buttonStroke && session == null && cdrag == null &&
                (tool == Tool.COMMENT || (tool == Tool.MARK && !onTextAt(e.x, e.y)))
            ) {
                pressFired = true
                performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                listener?.onPenLongPress()
                return
            }
        }
        if (longPressEvent(e)) return
        when {
            session != null || cdrag != null || tool == Tool.COMMENT || tool == Tool.VIEW -> commentEvent(e)
            tool == Tool.DRAW -> if (erasing || buttonStroke) eraseEvent(e) else drawEvent(e)
            tool == Tool.MARK -> markEvent(e)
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

    private fun eraseEvent(e: MotionEvent) {
        val d = doc!!
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val i = pageAt((e.y + offY) / scale)
                if (i >= d.pageCount) return
                listener?.onStatus(null)
                toPage(i, e.x, e.y, pt)
                erase = Erase(i, d.drawings(i), pt[0], pt[1]).also { eraseTo(it, pt[0], pt[1]) }
            }
            MotionEvent.ACTION_MOVE -> {
                val s = erase ?: return
                for (h in 0..e.historySize) {
                    val x = if (h < e.historySize) e.getHistoricalX(0, h) else e.x
                    val y = if (h < e.historySize) e.getHistoricalY(0, h) else e.y
                    toPage(s.page, x, y, pt)
                    eraseTo(s, pt[0], pt[1])
                }
            }
            MotionEvent.ACTION_UP -> {
                val s = erase ?: return
                erase = null
                val n = d.eraseDrawings(s.page, s.hit)
                if (n > 0) {
                    committed(Ghost(s.page, null, null, markStyle, inkRgb, erase = s))
                    listener?.onStatus("$n drawing${if (n == 1) "" else "s"} erased (Undo brings ${if (n == 1) "it" else "them"} back).")
                }
            }
            MotionEvent.ACTION_CANCEL -> erase = null
        }
    }

    /** Move the eraser to (x, y): the drawings it touches on the way will go (desktop: erase_hits). */
    private fun eraseTo(s: Erase, x: Float, y: Float) {
        val tol = max(3f, 6f * resources.displayMetrics.density / scale)
        for (a in s.cands) {
            if (a.xref !in s.hit && a.strokes.any { touches(s.x, s.y, x, y, it, tol) }) s.hit.add(a.xref)
        }
        s.x = x; s.y = y
    }

    private fun touches(ax: Float, ay: Float, bx: Float, by: Float, st: FloatArray, tol: Float): Boolean {
        if (st.size == 2) return pointSeg(st[0], st[1], ax, ay, bx, by) < tol
        var k = 0
        while (k + 3 < st.size) {
            if (segSeg(ax, ay, bx, by, st[k], st[k + 1], st[k + 2], st[k + 3]) < tol) return true
            k += 2
        }
        return false
    }

    private fun pointSeg(px: Float, py: Float, ax: Float, ay: Float, bx: Float, by: Float): Float {
        val dx = bx - ax
        val dy = by - ay
        val l = dx * dx + dy * dy
        val t = if (l == 0f) 0f else (((px - ax) * dx + (py - ay) * dy) / l).coerceIn(0f, 1f)
        return dist(px, py, ax + t * dx, ay + t * dy)
    }

    /** Distance between segments a-b and c-d (0 if they cross). */
    private fun segSeg(ax: Float, ay: Float, bx: Float, by: Float, cx: Float, cy: Float, dx: Float, dy: Float): Float {
        fun side(ox: Float, oy: Float, px: Float, py: Float, qx: Float, qy: Float) =
            (px - ox) * (qy - oy) - (py - oy) * (qx - ox) > 0
        if (side(ax, ay, bx, by, cx, cy) != side(ax, ay, bx, by, dx, dy) &&
            side(cx, cy, dx, dy, ax, ay) != side(cx, cy, dx, dy, bx, by)
        ) return 0f
        return min(
            min(pointSeg(ax, ay, cx, cy, dx, dy), pointSeg(bx, by, cx, cy, dx, dy)),
            min(pointSeg(cx, cy, ax, ay, bx, by), pointSeg(dx, dy, ax, ay, bx, by)),
        )
    }

    /** The drawings about to go, washed out with the paper's colour. */
    private fun drawErase(canvas: Canvas, s: Erase) {
        pageRect(s.page, r)
        val b = doc!!.pageBounds[s.page]
        erasePaint.color = if (dark) Color.argb(200, 0, 0, 0) else Color.argb(200, 255, 255, 255)
        erasePaint.strokeWidth = 3f * max(scale, 1f)
        for (a in s.cands) {
            if (a.xref !in s.hit) continue
            for (st in a.strokes) {
                if (st.size < 2) continue
                inkPath.rewind()
                inkPath.moveTo(r.left + (st[0] - b.left) * scale, r.top + (st[1] - b.top) * scale)
                if (st.size == 2) inkPath.rLineTo(0.01f, 0f)
                var k = 2
                while (k + 1 < st.size) {
                    inkPath.lineTo(r.left + (st[k] - b.left) * scale, r.top + (st[k + 1] - b.top) * scale); k += 2
                }
                canvas.drawPath(inkPath, erasePaint)
            }
        }
    }

    // ---- Select tool: text in reading order, or the text inside a rectangle (tables) ----

    /** Select by rectangle (only the text inside it, by rows and cells) instead of text flow. */
    var selectRect = false
        set(value) {
            field = value
            clearTextSel()
        }

    /** Selected text: line rectangles on one or more pages, and the text. */
    private class TextSel(val parts: List<Pair<Int, List<RectF>>>, val text: String)

    /** A text-flow selection from character i0 of page p0 to character j of page p1. */
    private class SelDrag(val p0: Int, val i0: Int, var p1: Int, var j: Int) {
        var parts: List<Pair<Int, List<RectF>>> = emptyList()
    }

    private var textSel: TextSel? = null
    private var selDrag: SelDrag? = null
    private var selRectDrag: FloatArray? = null // page, x0, y0, x1, y1 (page coordinates)
    private var selRectRows: List<RectF> = emptyList()

    val hasTextSelection get() = textSel != null
    val selectedText get() = textSel?.text

    fun clearTextSel() {
        stopSelScroll()
        if (textSel == null && selDrag == null && selRectDrag == null) return
        textSel = null
        selDrag = null
        selRectDrag = null
        listener?.onTextSelection(null)
        invalidate()
    }

    /** Mark the selected text with [style] in colour [rgb] (the desktop's selection menu). */
    fun markSelection(style: MarkStyle, rgb: FloatArray) {
        val t = textSel ?: return
        val d = doc ?: return
        if (!d.editable) return listener?.onStatus("This document cannot be annotated.") ?: Unit
        clearTextSel()
        if (d.addMarkups(t.parts, style, rgb)) {
            for ((pg, _) in t.parts) renderer?.pageChanged(pg)
            listener?.onEdited()
        }
        invalidate()
    }

    /** Pages p0..p1 of a text-flow selection, each with its first and last character. */
    private fun selRanges(s: SelDrag): List<Triple<Int, Int, Int>> {
        val d = doc!!
        val fwd = s.p0 < s.p1 || (s.p0 == s.p1 && s.i0 <= s.j)
        val (pa, ia, pb, ib) = if (fwd) listOf(s.p0, s.i0, s.p1, s.j) else listOf(s.p1, s.j, s.p0, s.i0)
        val out = ArrayList<Triple<Int, Int, Int>>()
        for (pg in pa..pb) {
            val n = d.pageText(pg)?.size ?: 0
            if (n == 0) continue
            out.add(Triple(pg, if (pg == pa) ia else 0, if (pg == pb) ib else n - 1))
        }
        return out
    }

    /** Move the end of the selection being dragged to screen point (x, y). */
    private fun selDragTo(x: Float, y: Float) {
        val d = doc!!
        selDrag?.let { s ->
            val pg = min(pageAt((y + offY) / scale), d.pageCount - 1)
            val text = d.pageText(pg)
            if (text == null || text.size == 0) return@let // keep the end on the last page with text
            toPage(pg, x, y, pt)
            val j = text.nearest(pt[0], pt[1])
            if (pg != s.p1 || j != s.j || s.parts.isEmpty()) {
                s.p1 = pg
                s.j = j
                s.parts = selRanges(s).map { (p, a, b) -> p to d.pageText(p)!!.lineRects(a, b) }
            }
        }
        selRectDrag?.let { r ->
            val pg = r[0].toInt()
            toPage(pg, x, y, pt)
            r[3] = pt[0]; r[4] = pt[1]
            selRectRows = d.pageText(pg)?.rectSelect(rectOf(r))?.second ?: emptyList()
        }
    }

    // While selecting, the pen near the top or bottom edge scrolls the document, faster
    // the closer it gets, so that a selection can go on into the next pages.
    private var selX = 0f
    private var selY = 0f
    private var selScrolling = false

    private val selScroll = object : Runnable {
        override fun run() {
            if (selDrag == null && selRectDrag == null) return stopSelScroll()
            val v = edgeSpeed(selY)
            if (v == 0f) return stopSelScroll()
            val before = offY
            offY += v
            clamp()
            if (offY != before) {
                selDragTo(selX, selY)
                invalidate()
            }
            postOnAnimation(this)
        }
    }

    /** Scroll speed (pixels per frame) for the pen at screen y: 0 away from the edges. */
    private fun edgeSpeed(y: Float): Float {
        val edge = 48f * resources.displayMetrics.density
        val max = 28f * resources.displayMetrics.density
        return when {
            y < edge -> -max * min(1f, (edge - y) / edge)
            y > height - edge -> max * min(1f, (y - (height - edge)) / edge)
            else -> 0f
        }
    }

    private fun stopSelScroll() {
        if (!selScrolling) return
        selScrolling = false
        removeCallbacks(selScroll)
    }

    private fun selectEvent(e: MotionEvent) {
        val d = doc!!
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                clearTextSel()
                val i = pageAt((e.y + offY) / scale)
                if (i >= d.pageCount) return
                val text = d.pageText(i)
                if (text == null || text.size == 0) {
                    listener?.onStatus("No text on this page.")
                    return
                }
                toPage(i, e.x, e.y, pt)
                selX = e.x; selY = e.y
                if (selectRect) {
                    selRectDrag = floatArrayOf(i.toFloat(), pt[0], pt[1], pt[0], pt[1])
                    selRectRows = emptyList()
                    return
                }
                if (!text.onText(pt[0], pt[1], max(2f, 10f / scale))) {
                    listener?.onStatus("Start the stroke on the text.")
                    return
                }
                listener?.onStatus(null)
                val n = text.nearest(pt[0], pt[1])
                selDrag = SelDrag(i, n, i, n)
                selDragTo(e.x, e.y)
            }
            MotionEvent.ACTION_MOVE -> {
                if (selDrag == null && selRectDrag == null) return
                selX = e.x; selY = e.y
                selDragTo(e.x, e.y)
                if (!selScrolling && edgeSpeed(e.y) != 0f) {
                    selScrolling = true
                    postOnAnimation(selScroll)
                }
            }
            MotionEvent.ACTION_UP -> {
                stopSelScroll()
                selDrag?.let { s ->
                    selDrag = null
                    val t = selRanges(s).joinToString("\n") { (p, a, b) -> d.pageText(p)!!.text(a, b) }.trim()
                    if (s.parts.isNotEmpty() && t.isNotEmpty()) {
                        textSel = TextSel(s.parts, t)
                        val np = s.parts.size
                        listener?.onTextSelection(
                            (if (np > 1) "Selected text on $np pages." else "Selected.") + " Ctrl+C or Copy copies it.",
                        )
                    }
                }
                selRectDrag?.let { r ->
                    selRectDrag = null
                    val pg = r[0].toInt()
                    val (t, rows) = d.pageText(pg)?.rectSelect(rectOf(r)) ?: ("" to emptyList())
                    if (t.isNotEmpty()) {
                        textSel = TextSel(listOf(pg to rows), t)
                        val n = t.count { it == '\n' } + 1
                        listener?.onTextSelection("Selected $n row${if (n == 1) "" else "s"}. Copy puts cells separated by tabs.")
                    } else {
                        listener?.onStatus("No text inside the rectangle.")
                    }
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                stopSelScroll()
                selDrag = null
                selRectDrag = null
            }
        }
    }

    private fun rectOf(r: FloatArray) = RectF(min(r[1], r[3]), min(r[2], r[4]), max(r[1], r[3]), max(r[2], r[4]))

    private fun drawTextSelection(canvas: Canvas) {
        fun fill(pg: Int, rects: List<RectF>) {
            if (pg !in visiblePages) return
            for (rc in rects) {
                canvas.drawRect(
                    sx(pg, rc.left.toDouble()), sy(pg, rc.top.toDouble()),
                    sx(pg, rc.right.toDouble()), sy(pg, rc.bottom.toDouble()), selTextFill,
                )
            }
        }
        textSel?.let { for ((pg, rects) in it.parts) fill(pg, rects) }
        selDrag?.let { for ((pg, rects) in it.parts) fill(pg, rects) }
        selRectDrag?.let { r ->
            val pg = r[0].toInt()
            fill(pg, selRectRows)
            val rr = rectOf(r)
            canvas.drawRect(
                sx(pg, rr.left.toDouble()), sy(pg, rr.top.toDouble()),
                sx(pg, rr.right.toDouble()), sy(pg, rr.bottom.toDouble()), selPaint,
            )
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
                mark = MarkDrag(i, text, n, n, text.lineRects(n, n), if (buttonStroke) MarkStyle.CLEAR else markStyle)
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
                if (m.rects.isNotEmpty() && d.addMarkup(m.page, m.style, m.rects, markRgb)) {
                    if (m.style == MarkStyle.CLEAR) {
                        renderer?.pageChanged(m.page)
                        listener?.onEdited()
                    } else {
                        committed(Ghost(m.page, null, m, m.style, markRgb))
                    }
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
        if (session != null) { // as on the desktop: undo while typing cancels the comment
            cancelSession()
            listener?.onStatus("Comment editing cancelled.")
            return
        }
        clearSelection()
        listener?.onStatus(null)
        showChanged(d.undo() ?: return)
    }

    /** Do again the last undone change (not while a comment is being typed). */
    fun redo() {
        val d = doc ?: return
        if (session != null) return
        clearSelection()
        listener?.onStatus(null)
        showChanged(d.redo() ?: return)
    }

    private fun showChanged(pages: List<Int>) {
        for (pg in pages) renderer?.pageChanged(pg)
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
        if (style == MarkStyle.HIGHLIGHT || style == MarkStyle.CLEAR) {
            markFillPaint.color = if (style == MarkStyle.CLEAR) android.graphics.Color.argb(70, 120, 120, 120)
            else Style.argb(Style.lighter(rgb), 160)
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

    // ---- text search (desktop: find) ------------------------------------------------

    /** Matches: page and one rectangle per line (page coordinates). */
    private var findHits: List<Pair<Int, List<RectF>>> = emptyList()
    private var findCur = -1
    private val findPaint = Paint().apply { style = Paint.Style.FILL }

    /** Show the matches; [cur] (if >= 0) is made visible and drawn stronger. */
    fun setFind(hits: List<Pair<Int, List<RectF>>>, cur: Int) {
        findHits = hits
        findCur = cur
        hits.getOrNull(cur)?.let { (pg, rects) -> scrollToRect(pg, rects[0]) }
        invalidate()
    }

    /** Make a page rectangle visible, putting it a third down the screen if it was not. */
    private fun scrollToRect(page: Int, rc: RectF) {
        if (doc == null) return
        scroller.forceFinished(true)
        val cy = sy(page, ((rc.top + rc.bottom) / 2).toDouble())
        val cx = sx(page, ((rc.left + rc.right) / 2).toDouble())
        if (cy < 40 || cy > height - 40) offY += cy - height / 3f
        if (cx < 20 || cx > width - 20) offX += cx - width / 2f
        clamp()
    }

    private fun drawFindHits(canvas: Canvas) {
        for ((i, h) in findHits.withIndex()) {
            val (pg, rects) = h
            if (pg !in visiblePages) continue
            findPaint.color = if (i == findCur) Color.argb(150, 255, 120, 0) else Color.argb(70, 255, 200, 0)
            for (rc in rects) {
                canvas.drawRect(
                    sx(pg, rc.left.toDouble()) - 1, sy(pg, rc.top.toDouble()) - 1,
                    sx(pg, rc.right.toDouble()) + 1, sy(pg, rc.bottom.toDouble()) + 1, findPaint,
                )
            }
        }
    }

    private fun drawOverlays(canvas: Canvas) {
        drawFindHits(canvas)
        inkPaint.strokeWidth = max(1f, Style.INK_WIDTH * scale)
        // Ghosts stay until their page has been rendered again with the new annotation.
        ghosts.removeAll { g ->
            val visible = g.page in visiblePages
            if (visible && g.page in incomplete) {
                g.stroke?.let { drawStroke(canvas, it) }
                g.erase?.let { drawErase(canvas, it) }
                g.mark?.let { drawMark(canvas, it, g.style, g.rgb) }
                g.comment?.let { drawCommentText(canvas, g.page, it.lines, it.marks, it.fs, it.color, it.box) }
                false
            } else {
                !visible || (renderer?.version(g.page) ?: 0) >= g.ver
            }
        }
        if (ghosts.isNotEmpty()) postInvalidateOnAnimation()
        stroke?.let { drawStroke(canvas, it) }
        erase?.let { drawErase(canvas, it) }
        mark?.let { drawMark(canvas, it, it.style, markRgb) }
        drawTextSelection(canvas)
        drawCommentOverlays(canvas)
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

    // ---- comments and selection ----------------------------------------------------------
    //
    // As in desktop Margo: drag a rectangle and type; the text flows into the white space.
    // Tapping a word first gives the comment an arrow to it. A comment (or any annotation)
    // can be selected; a selected comment can be dragged with the pen, recoloured, edited
    // (tap it again, or double-tap) or deleted.

    /** Colour for new comments (and for recolouring). */
    var commentColor: DoubleArray = COMMENT_COLORS[0].second

    private class Session(
        val page: Int, val rect: Box, val space: FreeSpace, val editing: Boolean,
        val anchor: Pair<Double, Double>?, var color: DoubleArray,
    ) {
        var text = ""
        var layout: Layout? = null
        var carets: List<Pair<Double, Double>> = emptyList()
        var cur = 0
        var selAnchor: Int? = null      // other end of the selection
        fun sel(): IntRange? {
            val a = selAnchor ?: return null
            if (a == cur) return null
            return minOf(a, cur) until maxOf(a, cur)
        }
    }

    private sealed class CDrag {
        class Rect(val page: Int, val x0: Double, val y0: Double, var x1: Double, var y1: Double) : CDrag()
        class Move(val page: Int, val xref: Int, val x0: Double, val y0: Double, val wasSelected: Boolean) : CDrag() {
            var dx = 0.0
            var dy = 0.0
        }
        class Caret(val sx: Float, val sy: Float) : CDrag()
    }

    private var session: Session? = null
    private var cdrag: CDrag? = null
    private var pendingAnchor: Triple<Int, Double, Double>? = null // page, x, y: the arrow's point
        set(v) {
            val was = field != null
            field = v
            if (was != (v != null)) listener?.onArrowPending(v != null)
        }

    /** Drop the arrow point waiting for its rectangle (the toolbar's Cancel arrow; Esc). */
    fun cancelArrow() {
        if (pendingAnchor == null) return
        pendingAnchor = null
        listener?.onStatus(null)
        invalidate()
    }

    private var selPage = -1
    private var selXref = 0
    private var selBox: Box? = null
    private var selComment = false

    val inSession get() = session != null
    val hasSelection get() = selPage >= 0
    val selectionIsComment get() = selPage >= 0 && selComment

    private val dash = android.graphics.DashPathEffect(floatArrayOf(10f, 6f), 0f)
    private val rectPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 2f; pathEffect = dash; color = Color.rgb(90, 90, 90)
    }
    private val selPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 2.5f; pathEffect = dash; color = Color.rgb(40, 110, 230)
    }
    private val selFill = Paint().apply { color = Color.argb(18, 40, 110, 230) }
    private val slotFill = Paint().apply { color = Color.argb(28, 80, 140, 255) }
    private val selTextFill = Paint().apply { color = Color.argb(90, 60, 120, 255) }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = android.graphics.Typeface.SANS_SERIF; isSubpixelText = true
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pp = FloatArray(2)

    private fun argb(c: DoubleArray, alpha: Int = 255) =
        Color.argb(alpha, (c[0] * 255).toInt(), (c[1] * 255).toInt(), (c[2] * 255).toInt())

    /** Page under the screen point, with the point in page coordinates in [pp]; -1 if none. */
    private fun pagePoint(x: Float, y: Float): Int {
        val d = doc ?: return -1
        val i = pageAt((y + offY) / scale)
        if (i >= d.pageCount) return -1
        toPage(i, x, y, pp)
        return i
    }

    private fun sx(page: Int, x: Double): Float {
        pageRect(page, r); return r.left + ((x - doc!!.pageBounds[page].left) * scale).toFloat()
    }

    private fun sy(page: Int, y: Double): Float {
        pageRect(page, r); return r.top + ((y - doc!!.pageBounds[page].top) * scale).toFloat()
    }

    private fun onSelectedComment(x: Float, y: Float): Boolean {
        if (!selComment || selPage < 0) return false
        val pg = pagePoint(x, y)
        return pg == selPage && selBox?.contains(pp[0].toDouble(), pp[1].toDouble()) == true
    }

    private fun select(page: Int, a: PdfDocument.AnnotInfo) {
        selPage = page
        selXref = a.xref
        selComment = a.comment != null
        selBox = a.comment?.box() ?: Box(a.bounds.left.toDouble(), a.bounds.top.toDouble(), a.bounds.right.toDouble(), a.bounds.bottom.toDouble())
        listener?.onSelectionChanged(if (selComment) "comment" else "annotation")
        listener?.onStatus(
            if (selComment) "Comment selected: drag it with the pen to move it, tap it again to edit it."
            else "Annotation selected.",
        )
        invalidate()
    }

    private fun selectXref(page: Int, xref: Int) {
        doc?.annots(page)?.firstOrNull { it.xref == xref }?.let { select(page, it) }
    }

    fun clearSelection() {
        if (selPage < 0) return
        selPage = -1
        selBox = null
        listener?.onSelectionChanged(null)
        listener?.onStatus(null)
        invalidate()
    }

    /** The annotation under a tap: in the Comment tool only comments count (as on the desktop). */
    private fun hitAt(page: Int, x: Float, y: Float): PdfDocument.AnnotInfo? {
        val tol = max(4f, 12f / scale)
        val a = doc?.annotAt(page, x, y, tol) ?: return null
        if (tool == Tool.COMMENT && a.comment == null) return null
        if (tool != Tool.COMMENT && tool != Tool.VIEW) return null
        return a
    }

    /** A finger (or the pen with no tool) tapped. */
    private fun tap(x: Float, y: Float) {
        val s = session
        if (s != null) {
            val pg = pagePoint(x, y)
            if (pg == s.page && s.rect.contains(pp[0].toDouble(), pp[1].toDouble())) {
                s.selAnchor = null
                moveCursor(nearestCaret(pp[0].toDouble(), pp[1].toDouble()))
            } else {
                commitSession()
            }
            return
        }
        if (textSel != null) return clearTextSel() // a tap elsewhere drops the text selection
        if (tapLink(x, y)) return
        val pg = pagePoint(x, y)
        if (pg < 0) return clearSelection()
        val hit = hitAt(pg, pp[0], pp[1])
        when {
            hit == null -> clearSelection()
            hit.comment != null && pg == selPage && hit.xref == selXref -> editComment(pg, hit.xref)
            else -> select(pg, hit)
        }
    }

    private fun doubleTapComment(x: Float, y: Float): Boolean {
        val s = session
        if (s != null) {
            val pg = pagePoint(x, y)
            if (pg != s.page || !s.rect.contains(pp[0].toDouble(), pp[1].toDouble())) return false
            // select a word
            val c = nearestCaret(pp[0].toDouble(), pp[1].toDouble())
            var a = c
            var b = c
            while (a > 0 && !s.text[a - 1].isWhitespace()) a--
            while (b < s.text.length && !s.text[b].isWhitespace()) b++
            s.selAnchor = a
            moveCursor(b)
            return true
        }
        val pg = pagePoint(x, y)
        if (pg < 0) return false
        val hit = hitAt(pg, pp[0], pp[1]) ?: return false
        if (hit.comment == null) return false
        editComment(pg, hit.xref)
        return true
    }

    /** Pen events for comments: rectangles, arrows, moving, the cursor while typing. */
    private fun commentEvent(e: MotionEvent) {
        val d = doc ?: return
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                cdrag = null
                val pg = pagePoint(e.x, e.y)
                if (pg < 0) return
                val x = pp[0].toDouble()
                val y = pp[1].toDouble()
                val s = session
                if (s != null) {
                    if (pg == s.page && s.rect.contains(x, y)) { // cursor / selection inside the comment
                        val c = nearestCaret(x, y)
                        s.selAnchor = c
                        moveCursor(c)
                        cdrag = CDrag.Caret(e.x, e.y)
                        return
                    }
                    commitSession()
                }
                val hit = hitAt(pg, pp[0], pp[1])
                if (hit != null) {
                    val was = pg == selPage && hit.xref == selXref
                    select(pg, hit)
                    if (hit.comment != null) cdrag = CDrag.Move(pg, hit.xref, x, y, was)
                    return
                }
                clearSelection()
                if (tool == Tool.COMMENT) cdrag = CDrag.Rect(pg, x, y, x, y)
            }
            MotionEvent.ACTION_MOVE -> {
                when (val c = cdrag) {
                    is CDrag.Rect -> {
                        toPage(c.page, e.x, e.y, pp); c.x1 = pp[0].toDouble(); c.y1 = pp[1].toDouble()
                    }
                    is CDrag.Move -> {
                        toPage(c.page, e.x, e.y, pp); c.dx = pp[0] - c.x0; c.dy = pp[1] - c.y0
                    }
                    is CDrag.Caret -> {
                        val s = session ?: return
                        toPage(s.page, e.x, e.y, pp)
                        moveCursor(nearestCaret(pp[0].toDouble(), pp[1].toDouble()))
                    }
                    null -> {}
                }
            }
            MotionEvent.ACTION_UP -> {
                val c = cdrag
                cdrag = null
                when (c) {
                    is CDrag.Caret -> {
                        val s = session ?: return
                        val moved = abs(e.x - c.sx) + abs(e.y - c.sy)
                        if (s.selAnchor == s.cur || moved < 8) s.selAnchor = null // a tap, not a drag
                    }
                    is CDrag.Move -> {
                        if (abs(c.dx) + abs(c.dy) > 1.0) moveComment(c.page, c.xref, c.dx, c.dy)
                        else if (c.wasSelected) editComment(c.page, c.xref) // tapped again: edit
                    }
                    is CDrag.Rect -> rectDone(c, d)
                    null -> {}
                }
            }
            MotionEvent.ACTION_CANCEL -> cdrag = null
        }
    }

    private fun rectDone(c: CDrag.Rect, d: PdfDocument) {
        val pb = d.pageBounds[c.page]
        val r0 = Box(min(c.x0, c.x1), min(c.y0, c.y1), max(c.x0, c.x1), max(c.y0, c.y1))
            .intersect(Box(pb.left.toDouble(), pb.top.toDouble(), pb.right.toDouble(), pb.bottom.toDouble()))
        val pa = pendingAnchor
        var anchor = if (pa != null && pa.first == c.page) pa.second to pa.third else null
        // a "tap" tolerates a little hand movement: under 12 dp on screen
        val dens = resources.displayMetrics.density
        val click = max(r0.width, r0.height) * scale < 12 * dens
        // and it may land a little off a small glyph: 8 dp of tolerance, then snap onto it
        val text = if (click) d.pageText(c.page) else null
        val hit = text != null && text.onText(c.x0.toFloat(), c.y0.toFloat(), max(2f, 8 * dens / scale))
        // Between the lines (zoomed in) a rectangle may be as low as one small line of text.
        val minH = if (tightMinFs() <= TIGHT_MAX_FS) min(6.0, tightMinFs() * LINE_SPACING + 2 * TIGHT_PAD) else 6.0
        when {
            !click && r0.width >= 15 && r0.height >= minH -> {
                pendingAnchor = null
                if (anchor != null && r0.contains(anchor.first, anchor.second)) anchor = null
                startSession(c.page, r0, "", false, anchor, commentColor)
            }
            hit -> {
                val (ax, ay) = text!!.clampToChar(text.nearest(c.x0.toFloat(), c.y0.toFloat()), c.x0.toFloat(), c.y0.toFloat())
                pendingAnchor = Triple(c.page, ax.toDouble(), ay.toDouble()) // (new) point for an arrow
                invalidate()
                listener?.onStatus("Now drag the rectangle for the comment (Cancel arrow or Esc removes the arrow).")
            }
            anchor != null -> listener?.onStatus("Drag a rectangle (a bit larger) for the comment, or Cancel arrow.")
            click -> listener?.onStatus("Tap on the text to point an arrow at it, or drag a rectangle for a simple comment.")
            else -> listener?.onStatus("The rectangle is too small for a comment." + ENLARGE_HINT)
        }
    }

    /**
     * Smallest font for writing between the lines at the present zoom: text must stay
     * readable on screen ([TIGHT_READABLE_DP]), so the more the page is enlarged, the smaller.
     */
    private val ENLARGE_HINT = " To write between the lines, enlarge the text (pinch) and try again."

    private fun tightMinFs(): Double =
        max(TIGHT_MIN_FS, TIGHT_READABLE_DP * resources.displayMetrics.density / scale)

    private fun startSession(
        page: Int, rect: Box, text: String, editing: Boolean, anchor: Pair<Double, Double>?, color: DoubleArray,
        oldFs: Double = COMMENT_MAX_FS,
    ) {
        val d = doc ?: return
        val normal = d.freeSpace(page, rect) ?: return
        // No room by the usual rules: try between the lines (font below 4 pt, thin clearance).
        // An edited tight comment may keep its size even at a lower zoom.
        var space = normal
        var hint: String? = null
        val fits = if (text.isEmpty()) normal.hasRoom() else normal.fit(text) != null
        if (!fits) {
            val tMin = min(tightMinFs(), oldFs)
            val tight = if (tMin <= TIGHT_MAX_FS) d.freeSpace(page, rect, tMin) else null
            if (tight != null && (if (text.isEmpty()) tight.hasRoom() else tight.fit(text) != null)) {
                space = tight
            } else if (text.isEmpty() && tMin > TIGHT_MIN_FS && d.freeSpace(page, rect, TIGHT_MIN_FS)?.hasRoom() == true) {
                hint = "No white space found in that rectangle." + ENLARGE_HINT
            }
        }
        val s = Session(page, rect, space, editing, anchor, color)
        session = s
        if (!setText(text, text.length, quiet = true)) { // should not happen; keep what fits
            setText("", 0, quiet = true)
        }
        listener?.onStatus(
            when {
                hint != null -> hint
                !space.hasRoom() -> "No white space found in that rectangle."
                space !== normal -> "Between the lines (small text). Type the comment; Done = finish."
                else -> "Type the comment. Enter = new paragraph, Ctrl+Enter or Done = finish."
            },
        )
        listener?.onSessionChanged(true)
        requestFocus()
        imm().restartInput(this)
        // Ask once the input connection is up (see onCreateInputConnection): asked at
        // once, before the keyboard is bound to this view, the request is dropped.
        wantKeyboard = true
        postDelayed({ if (wantKeyboard) showKeyboard() }, 300)
        invalidate()
    }

    /** Bring up the on-screen keyboard for the comment being typed (also the toolbar's Keyboard). */
    private var wantKeyboard = false

    fun showKeyboard() {
        wantKeyboard = false
        if (session == null) return
        if (!hasFocus()) requestFocus()
        // With MagicOS's pen writing on, an input started by the pen goes to its pen panel
        // (com.hihonor.globalwrite) instead: a finger tap on Keyboard brings Gboard back.
        imm().showSoftInput(this, 0)
    }

    /** Lay out [new] text; false (and nothing changes) if it does not fit. */
    private fun setText(new: String, cur: Int, quiet: Boolean = false): Boolean {
        val s = session ?: return false
        val lay = s.space.fit(new)
        if (lay == null) {
            if (!quiet) {
                performHapticFeedback(android.view.HapticFeedbackConstants.REJECT)
                listener?.onStatus("No more room: the minimum font size has been reached.")
            }
            return false
        }
        s.text = new
        s.layout = lay
        s.cur = cur
        s.selAnchor = null
        s.carets = lay.carets(new)
        if (imeText.toString() != new) pushToIme(false)
        if (!quiet) keepSessionVisible()
        if (!quiet) listener?.onStatus(String.format(java.util.Locale.US, "Font size %.2f pt.  Enter = new paragraph, Ctrl+Enter or Done = finish.", lay.fs))
        invalidate()
        return true
    }

    /** Insert [t] at the cursor, replacing the selection (or the text being composed). */
    private fun insert(t: String): Boolean {
        val s = session ?: return false
        val clean = t.filter { it == '\n' || Helv.encodable(it) }
        if (clean.length != t.length) listener?.onStatus("That character is not supported yet.")
        val (a, b) = s.sel()?.let { it.first to it.last + 1 } ?: (s.cur to s.cur)
        return setText(s.text.substring(0, a) + clean + s.text.substring(b), a + clean.length)
    }

    private fun moveCursor(c: Int) {
        val s = session ?: return
        s.cur = c.coerceIn(0, s.text.length)
        pushToIme(false)
        invalidate()
    }

    /** Index of the caret closest to (x, y); [only] filters by baseline. */
    private fun nearestCaret(x: Double, y: Double, only: ((Double) -> Boolean)? = null): Int {
        val s = session ?: return 0
        var best = s.cur
        var bd = Double.MAX_VALUE
        s.carets.forEachIndexed { c, (cx, cb) ->
            if (only != null && !only(cb)) return@forEachIndexed
            val dd = (cx - x) * (cx - x) + 4 * (cb - y) * (cb - y)
            if (dd < bd) { best = c; bd = dd }
        }
        return best
    }

    /** Finish the comment being typed and write it into the PDF. */
    fun commitSession() {
        val s = session ?: return
        val d = doc ?: return
        session = null
        hideKeyboard()
        val text = s.text
        val xref = d.endCommentEdit(s.page, s.rect, text, if (text.isBlank()) null else s.layout, s.color, s.anchor)
        val lay = s.layout
        if (xref != null || s.editing) {
            renderer?.pageChanged(s.page)
            if (xref != null && lay != null) {
                val g = Ghost(s.page, null, null, markStyle, markRgb, GhostComment(lay.lines, lay.marks, lay.fs, s.color, if (s.anchor != null) textBox(lay) else null))
                g.ver = renderer?.version(s.page) ?: 0
                ghosts.add(g)
            }
            listener?.onEdited()
        }
        listener?.onSessionChanged(false)
        listener?.onStatus(null)
        invalidate()
    }

    private fun cancelSession() {
        val s = session ?: return
        session = null
        hideKeyboard()
        if (s.editing) {
            doc?.cancelCommentEdit()
            renderer?.pageChanged(s.page)
        }
        listener?.onSessionChanged(false)
        invalidate()
    }

    private fun hideKeyboard() {
        val imm = context.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
        imm.hideSoftInputFromWindow(windowToken, 0)
        imm.restartInput(this)
    }

    /** Edit an existing comment: it leaves the page while being typed. */
    fun editComment(page: Int, xref: Int) {
        val d = doc ?: return
        commitSession()
        clearSelection()
        val data = d.beginCommentEdit(page, xref)
        if (data == null) {
            listener?.onStatus("Only comments made with Margo can be edited.")
            return
        }
        renderer?.pageChanged(page)
        startSession(page, data.rect, data.text, true, data.anchor, data.color, data.fs)
    }

    fun editSelected() {
        if (selComment && selPage >= 0) editComment(selPage, selXref)
    }

    /** Comments list: give a comment new text. Returns its new object number, or null. */
    fun setCommentText(page: Int, xref: Int, text: String): Int? {
        commitSession()
        clearSelection()
        return moveComment(page, xref, 0.0, 0.0, null, text)
    }

    /** Comments list: scroll to a comment and select it (desktop: show_comment). */
    fun showComment(page: Int, xref: Int, rect: RectF) {
        val d = doc ?: return
        commitSession()
        pushHistory()
        showPage(page, max(d.pageBounds[page].top, rect.top - 16))
        val cx = sx(page, ((rect.left + rect.right) / 2).toDouble())
        if (cx < 20 || cx > width - 20) { offX += cx - width / 2f; clamp() }
        selectXref(page, xref)
        invalidate()
    }

    private fun moveComment(page: Int, xref: Int, dx: Double, dy: Double, color: DoubleArray? = null, text: String? = null): Int? {
        val d = doc ?: return null
        val res = d.rewriteComment(page, xref, dx, dy, color, text)
        if (res.xref == null) {
            res.error?.let {
                performHapticFeedback(android.view.HapticFeedbackConstants.REJECT)
                listener?.onStatus(it)
            }
            renderer?.pageChanged(page)
            invalidate()
            return null
        }
        renderer?.pageChanged(page)
        listener?.onEdited()
        selectXref(page, res.xref)
        d.annots(page).firstOrNull { it.xref == res.xref }?.comment?.let { c ->
            val g = Ghost(page, null, null, markStyle, markRgb, GhostComment(c.lines ?: emptyList(), c.marks, c.fs, c.color, if (c.anchor != null) c.box().let { Box(it.x0 + 2, it.y0 + 2, it.x1 - 2, it.y1 - 2) } else null))
            g.ver = renderer?.version(page) ?: 0
            ghosts.add(g)
        }
        invalidate()
        return res.xref
    }

    /** Colour for new comments; also recolours the comment being typed, or the selected one. */
    fun changeCommentColor(rgb: DoubleArray) {
        commentColor = rgb
        val s = session
        if (s != null) {
            s.color = rgb
            invalidate()
        } else if (selComment && selPage >= 0) {
            moveComment(selPage, selXref, 0.0, 0.0, rgb)
        }
    }

    /** Colour shown as current in the toolbar: the comment being typed, the selected one, or the default. */
    fun currentCommentColor(): DoubleArray {
        session?.let { return it.color }
        if (selComment && selPage >= 0) doc?.annots(selPage)?.firstOrNull { it.xref == selXref }?.comment?.let { return it.color }
        return commentColor
    }

    fun deleteSelected() {
        val d = doc ?: return
        if (selPage < 0) return
        val page = selPage
        val xref = selXref
        val undoable = d.undoableDelete(page, xref)
        fun go() {
            clearSelection()
            if (d.deleteAnnot(page, xref)) {
                renderer?.pageChanged(page)
                listener?.onEdited()
                listener?.onStatus(if (undoable) "Deleted (Undo brings it back)." else "Deleted.")
            }
        }
        if (undoable) go()
        else listener?.onConfirm(
            "Delete annotation",
            "This annotation was not made with Margo, so deleting it cannot be undone. Delete it anyway?",
        ) { go() }
    }

    private fun selectionKey(keyCode: Int): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_FORWARD_DEL, KeyEvent.KEYCODE_DEL -> if (selPage >= 0) { deleteSelected(); return true }
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> if (selComment && selPage >= 0) { editSelected(); return true }
            KeyEvent.KEYCODE_ESCAPE -> {
                if (selPage >= 0) { clearSelection(); return true }
                if (pendingAnchor != null) { cancelArrow(); return true }
            }
        }
        return false
    }

    private var deadChar = 0
    private var deadDoubled = false
    private fun isGrave(a: Int) = a == 0x300 || a == 0x2CB

    /** Keys while typing a comment (desktop: key_press with a session). */
    /** The printable form of a dead key's accent (grave key + space gives `). */
    private fun spacingAccent(a: Int): Int = when (a) {
        0x300, 0x2CB -> '`'.code
        0x301, 0x2CA -> '\u00B4'.code
        0x302, 0x2C6 -> '^'.code
        0x303, 0x2DC -> '~'.code
        0x308, 0xA8 -> '\u00A8'.code
        else -> ' '.code
    }

    private fun sessionKey(keyCode: Int, e: KeyEvent): Boolean {
        val s = session ?: return false
        val ctrl = e.isCtrlPressed
        val shift = e.isShiftPressed
        val n = s.text.length
        val cb = s.carets.getOrNull(s.cur)?.second ?: 0.0
        val cx = s.carets.getOrNull(s.cur)?.first ?: 0.0
        fun move(c: Int) {
            if (shift) {
                if (s.selAnchor == null) s.selAnchor = s.cur
            } else {
                s.selAnchor = null
            }
            moveCursor(c)
        }
        val cm = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        when {
            keyCode == KeyEvent.KEYCODE_ESCAPE || (ctrl && keyCode == KeyEvent.KEYCODE_ENTER) -> commitSession()
            keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER -> insert("\n")
            keyCode == KeyEvent.KEYCODE_DEL -> when {
                s.sel() != null -> insert("")
                s.cur > 0 -> setText(s.text.substring(0, s.cur - 1) + s.text.substring(s.cur), s.cur - 1)
            }
            keyCode == KeyEvent.KEYCODE_FORWARD_DEL -> when {
                s.sel() != null -> insert("")
                s.cur < n -> setText(s.text.substring(0, s.cur) + s.text.substring(s.cur + 1), s.cur)
            }
            ctrl && keyCode == KeyEvent.KEYCODE_A -> { s.selAnchor = 0; moveCursor(n) }
            ctrl && (keyCode == KeyEvent.KEYCODE_C || keyCode == KeyEvent.KEYCODE_X) -> {
                val sel = s.sel()
                if (sel != null) {
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("comment", s.text.substring(sel.first, sel.last + 1)))
                    if (keyCode == KeyEvent.KEYCODE_X) insert("")
                }
            }
            ctrl && keyCode == KeyEvent.KEYCODE_V -> {
                val t = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString() ?: ""
                insert(t.replace("\r\n", "\n").replace('\t', ' ').map { if (it == '\n' || Helv.encodable(it)) it else '?' }.joinToString(""))
            }
            ctrl && keyCode == KeyEvent.KEYCODE_Z -> return false // the activity's undo: cancels the comment
            keyCode == KeyEvent.KEYCODE_DPAD_LEFT -> {
                var c = s.cur
                if (ctrl) { // previous word
                    while (c > 0 && s.text[c - 1].isWhitespace()) c--
                    while (c > 0 && !s.text[c - 1].isWhitespace()) c--
                } else c--
                move(c)
            }
            keyCode == KeyEvent.KEYCODE_DPAD_RIGHT -> {
                var c = s.cur
                if (ctrl) { // next word
                    while (c < n && !s.text[c].isWhitespace()) c++
                    while (c < n && s.text[c].isWhitespace()) c++
                } else c++
                move(c)
            }
            keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_DPAD_DOWN -> {
                val t = if (keyCode == KeyEvent.KEYCODE_DPAD_UP) s.carets.map { it.second }.filter { it < cb - 0.1 }.maxOrNull()
                else s.carets.map { it.second }.filter { it > cb + 0.1 }.minOrNull()
                if (t != null) move(nearestCaret(cx, t) { abs(it - t) < 0.1 })
            }
            keyCode == KeyEvent.KEYCODE_MOVE_HOME -> {
                var c = s.cur
                if (ctrl) c = 0 else while (c > 0 && abs(s.carets[c - 1].second - cb) < 0.1) c--
                move(c)
            }
            keyCode == KeyEvent.KEYCODE_MOVE_END -> {
                var c = s.cur
                if (ctrl) c = n else while (c < n && abs(s.carets[c + 1].second - cb) < 0.1) c++
                move(c)
            }
            ctrl || e.isAltPressed && e.unicodeChar == 0 -> return false
            else -> {
                var u = e.unicodeChar
                if (u == 0) return keyCode == KeyEvent.KEYCODE_SHIFT_LEFT || keyCode == KeyEvent.KEYCODE_SHIFT_RIGHT
                if (u and KeyCharacterMap.COMBINING_ACCENT != 0) { // dead key: wait for the letter
                    val acc = u and KeyCharacterMap.COMBINING_ACCENT_MASK
                    if (deadChar == 0) { deadChar = acc; return true }
                    // The grave key twice: acute accent (` ` e -> é). The Honor keyboard has
                    // no other way to type é: the system takes the Alt combinations.
                    if (!deadDoubled && isGrave(deadChar) && isGrave(acc)) {
                        deadChar = 0xB4; deadDoubled = true; return true
                    }
                    u = if (deadDoubled) '`'.code else spacingAccent(deadChar)
                    deadChar = 0; deadDoubled = false
                } else if (deadChar != 0) {
                    val combined = KeyEvent.getDeadChar(deadChar, u)
                    if (combined != 0) u = combined
                    else if (u == ' '.code) u = if (deadDoubled) '`'.code else spacingAccent(deadChar) // accent + space: the accent
                    deadChar = 0; deadDoubled = false
                }
                val ch = u.toChar()
                if (ch.isISOControl()) return false
                if (Helv.encodable(ch)) insert(ch.toString())
                else {
                    performHapticFeedback(android.view.HapticFeedbackConstants.REJECT)
                    listener?.onStatus("That character is not supported yet.")
                }
            }
        }
        return true
    }

    // Keyboards. The input method (on-screen keyboard, and on this tablet also the hardware
    // keyboard) edits [imeText], a mirror of the comment's text; every change it makes is
    // checked (does it still fit? only characters Helvetica has) and copied into the session.
    private val imeText = android.text.SpannableStringBuilder()
    private var imeSyncing = false

    private fun imm() = context.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager

    /** Copy the session's text and cursor into the mirror (after our own edits). */
    private fun pushToIme(restart: Boolean) {
        val s = session ?: return
        val selA = s.sel()?.first ?: s.cur
        val selB = s.sel()?.let { it.last + 1 } ?: s.cur
        if (imeText.toString() != s.text) {
            imeSyncing = true
            imeText.replace(0, imeText.length, s.text)
            imeSyncing = false
            android.view.inputmethod.BaseInputConnection.removeComposingSpans(imeText)
            if (restart) { android.text.Selection.setSelection(imeText, selA, selB); imm().restartInput(this); return }
        }
        android.text.Selection.setSelection(imeText, selA, selB)
        imm().updateSelection(this, selA, selB, -1, -1)
    }

    /** The input method changed the mirror: take the change, or undo it if it does not fit. */
    private fun pullFromIme() {
        val s = session ?: return
        val t = imeText.toString()
        val cur = android.text.Selection.getSelectionEnd(imeText).coerceIn(0, t.length)
        val start = android.text.Selection.getSelectionStart(imeText).coerceIn(0, t.length)
        if (t == s.text) {
            if (cur != s.cur || (start != cur) != (s.sel() != null)) {
                s.cur = cur
                s.selAnchor = if (start != cur) start else null
                invalidate()
            }
            return
        }
        val clean = t.map { if (it == '\n' || Helv.encodable(it)) it else '\u0000' }.joinToString("")
        if (clean.contains('\u0000')) {
            listener?.onStatus("That character is not supported yet.")
            performHapticFeedback(android.view.HapticFeedbackConstants.REJECT)
            post { pushToIme(true) }
            return
        }
        if (!setText(t, cur)) post { pushToIme(true) }
    }

    override fun onCheckIsTextEditor() = session != null

    init {
        if (android.os.Build.VERSION.SDK_INT >= 33) isAutoHandwritingEnabled = false
    }

    override fun onCreateInputConnection(outAttrs: android.view.inputmethod.EditorInfo): android.view.inputmethod.InputConnection? {
        val s = session ?: return null
        outAttrs.inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
        outAttrs.imeOptions = android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI or
            android.view.inputmethod.EditorInfo.IME_FLAG_NO_FULLSCREEN or android.view.inputmethod.EditorInfo.IME_ACTION_NONE
        imeSyncing = true
        imeText.clear()
        imeText.append(s.text)
        imeSyncing = false
        val selA = s.sel()?.first ?: s.cur
        val selB = s.sel()?.let { it.last + 1 } ?: s.cur
        android.text.Selection.setSelection(imeText, selA, selB)
        // The pen draws and annotates; it must not start the system's handwriting input
        // (on Honor tablets, that also swallows the first key typed on the keyboard).
        if (android.os.Build.VERSION.SDK_INT >= 35) outAttrs.setStylusHandwritingEnabled(false)
        outAttrs.initialSelStart = selA
        outAttrs.initialSelEnd = selB
        outAttrs.setInitialSurroundingText(imeText)
        if (wantKeyboard) post { if (wantKeyboard) showKeyboard() }
        return object : android.view.inputmethod.BaseInputConnection(this, true) {
            private var batch = 0
            override fun getEditable(): android.text.Editable = imeText
            private fun log(m: String) {
                if (io.github.robertozamparelli.margo.BuildConfig.DEBUG) android.util.Log.d("MargoIme", m)
            }
            private fun done(r: Boolean): Boolean {
                log("-> '$imeText' sel=${android.text.Selection.getSelectionStart(imeText)},${android.text.Selection.getSelectionEnd(imeText)} batch=$batch")
                if (batch == 0) pullFromIme()
                return r
            }
            override fun beginBatchEdit(): Boolean { batch++; return true }
            override fun endBatchEdit(): Boolean {
                if (batch > 0) batch--
                if (batch == 0) pullFromIme()
                return batch > 0
            }
            override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean { log("commitText " + listOf(text, newCursorPosition)); return done(super.commitText(text, newCursorPosition)) }
            override fun setComposingText(text: CharSequence, newCursorPosition: Int): Boolean { log("setComposingText " + listOf(text, newCursorPosition)); return done(super.setComposingText(text, newCursorPosition)) }
            override fun finishComposingText(): Boolean { log("finishComposing"); return done(super.finishComposingText()) }
            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean { log("deleteSurroundingText " + listOf(beforeLength, afterLength)); return done(super.deleteSurroundingText(beforeLength, afterLength)) }
            override fun setSelection(start: Int, end: Int): Boolean { log("setSelection " + listOf(start, end)); return done(super.setSelection(start, end)) }
            override fun setComposingRegion(start: Int, end: Int): Boolean { log("setComposingRegion " + listOf(start, end)); return done(super.setComposingRegion(start, end)) }
            override fun getExtractedText(request: android.view.inputmethod.ExtractedTextRequest?, flags: Int): android.view.inputmethod.ExtractedText {
                log("getExtractedText")
                return android.view.inputmethod.ExtractedText().apply {
                    text = imeText.toString()
                    startOffset = 0
                    partialStartOffset = -1
                    partialEndOffset = -1
                    selectionStart = android.text.Selection.getSelectionStart(imeText)
                    selectionEnd = android.text.Selection.getSelectionEnd(imeText)
                }
            }

            override fun sendKeyEvent(event: KeyEvent): Boolean {
                // keys the input method passes on (Enter, arrows, Backspace...) go to our key handling
                log("sendKeyEvent $event")
                if (event.action == KeyEvent.ACTION_DOWN) onKeyDown(event.keyCode, event)
                return true
            }
        }
    }

    /** Text of a comment at its exact positions (as on the desktop: letter by letter). */
    private fun drawCommentText(canvas: Canvas, page: Int, lines: List<TextLine>, marks: List<TextLine>, fs: Double, color: DoubleArray, box: Box?) {
        if (box != null) {
            linePaint.color = argb(lighter(color, LEADER_LIGHTEN))
            linePaint.strokeWidth = max(1f, (LEADER_WIDTH * scale).toFloat())
            linePaint.pathEffect = null
            canvas.drawRect(sx(page, box.x0), sy(page, box.y0), sx(page, box.x1), sy(page, box.y1), linePaint)
        }
        textPaint.color = argb(color)
        textPaint.textSize = (fs * scale).toFloat()
        for (t in lines + marks) {
            var cx = t.x
            val by = sy(page, t.b)
            for (ch in t.text) {
                if (!ch.isWhitespace()) canvas.drawText(ch.toString(), sx(page, cx), by, textPaint)
                cx += Helv.width(ch.toString(), fs)
            }
        }
    }

    private fun drawCommentOverlays(canvas: Canvas) {
        val d = doc ?: return
        // selection
        val sb = selBox
        if (sb != null && selPage >= 0) {
            val mv = cdrag as? CDrag.Move
            val dx = if (mv != null && mv.xref == selXref) mv.dx else 0.0
            val dy = if (mv != null && mv.xref == selXref) mv.dy else 0.0
            val l = sx(selPage, sb.x0 - 1.5 + dx)
            val t = sy(selPage, sb.y0 - 1.5 + dy)
            val rr = sx(selPage, sb.x1 + 1.5 + dx)
            val bb = sy(selPage, sb.y1 + 1.5 + dy)
            canvas.drawRect(l, t, rr, bb, selFill)
            canvas.drawRect(l, t, rr, bb, selPaint)
        }
        // rectangle being drawn
        val rd = cdrag as? CDrag.Rect
        if (rd != null) {
            canvas.drawRect(sx(rd.page, min(rd.x0, rd.x1)), sy(rd.page, min(rd.y0, rd.y1)),
                sx(rd.page, max(rd.x0, rd.x1)), sy(rd.page, max(rd.y0, rd.y1)), rectPaint)
        }
        // arrow being set up: from the word to the pen
        val s = session
        val pa = pendingAnchor
        var line: Pair<Pair<Float, Float>, Pair<Float, Float>>? = null
        var lineColor = commentColor
        if (pa != null && pa.first in visiblePages) {
            val a = sx(pa.first, pa.second) to sy(pa.first, pa.third)
            val end = when {
                rd != null && rd.page == pa.first -> sx(rd.page, rd.x0) to sy(rd.page, rd.y0)
                penHover && !hoverX.isNaN() -> hoverX to hoverY
                else -> a
            }
            line = a to end
        } else if (s != null && s.anchor != null) {
            val (ax, ay) = s.anchor
            val ex = ax.coerceIn(s.rect.x0, s.rect.x1)
            val ey = ay.coerceIn(s.rect.y0, s.rect.y1)
            line = (sx(s.page, ax) to sy(s.page, ay)) to (sx(s.page, ex) to sy(s.page, ey))
            lineColor = s.color
        }
        if (line != null) {
            linePaint.color = argb(lineColor)
            linePaint.strokeWidth = 2f
            linePaint.pathEffect = dash
            canvas.drawLine(line.first.first, line.first.second, line.second.first, line.second.second, linePaint)
            dotPaint.color = argb(lineColor)
            canvas.drawCircle(line.first.first, line.first.second, 4f * resources.displayMetrics.density, dotPaint)
        }
        if (s == null || s.page !in visiblePages) return
        // the comment being typed
        canvas.drawRect(sx(s.page, s.rect.x0), sy(s.page, s.rect.y0), sx(s.page, s.rect.x1), sy(s.page, s.rect.y1), rectPaint)
        val lay = s.layout ?: return
        val lh = lay.fs * LINE_SPACING
        for (sl in lay.slots) canvas.drawRect(sx(s.page, sl.x0), sy(s.page, sl.y), sx(s.page, sl.x1), sy(s.page, sl.y + lh), slotFill)
        s.sel()?.let { sel ->
            for (c in sel) {
                val (x1, b1) = s.carets[c]
                val (x2, b2) = s.carets[c + 1]
                if (abs(b1 - b2) < 0.1 && x2 > x1) {
                    canvas.drawRect(sx(s.page, x1), sy(s.page, b1 - lay.fs * 0.85), sx(s.page, x2), sy(s.page, b1 + lay.fs * 0.25), selTextFill)
                }
            }
        }
        drawCommentText(canvas, s.page, lay.lines, lay.marks, lay.fs, s.color, null)
        if (s.carets.isNotEmpty()) {
            val (cx, cb) = s.carets[min(s.cur, s.carets.size - 1)]
            linePaint.color = argb(s.color)
            linePaint.strokeWidth = max(2f, (0.6 * scale).toFloat())
            linePaint.pathEffect = null
            canvas.drawLine(sx(s.page, cx), sy(s.page, cb - lay.fs * 0.8), sx(s.page, cx), sy(s.page, cb + lay.fs * 0.2), linePaint)
        }
    }

    // ---- links and history -----------------------------------------------------------

    /** Follow the link under (x, y), if any. */
    private fun tapLink(x: Float, y: Float): Boolean {
        val d = doc ?: return false
        val i = pageAt((y + offY) / scale)
        if (i >= d.pageCount) return false
        pageRect(i, r)
        if (!r.contains(x, y)) return false
        val b = d.pageBounds[i]
        val px = (x - r.left) / scale + b.left
        val py = (y - r.top) / scale + b.top
        val slop = 4f / scale * resources.displayMetrics.density // a little tolerance for fingers
        val link = d.links(i).firstOrNull {
            px >= it.bounds.left - slop && px <= it.bounds.right + slop &&
                py >= it.bounds.top - slop && py <= it.bounds.bottom + slop
        } ?: return false
        if (link.uri.startsWith("#") || !com.artifex.mupdf.fitz.Link.isExternal(link.uri)) {
            val t = d.resolve(link.uri) ?: return true
            pushHistory()
            showPage(t.page, t.y)
        } else {
            listener?.onExternalLink(link.uri)
        }
        return true
    }

    /** Position of the view, independent of the view's size. */
    data class Pos(val x: Float, val y: Float, val zoom: Float)

    /** Where a document was being read (position and back/forward history), to come back to it. */
    class ViewState(val pos: Pos, val history: List<Pos>, val future: List<Pos>)

    fun viewState(): ViewState? = if (doc == null || width == 0) null else ViewState(pos(), ArrayList(history), ArrayList(future))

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

    // Keys from a physical keyboard are taken here, before the input method sees them, and
    // sent through the window as if there were no input method (to this view, then to the
    // activity's shortcuts). On this tablet the system switches input methods when typing
    // starts after a pen touch (pen handwriting -> normal keyboard): keys sent during the
    // switch were lost or held back for minutes, and the input methods also swallowed
    // shortcuts such as Ctrl+S. The on-screen keyboard is not affected: it talks to
    // [onCreateInputConnection].
    private val preImeDown = HashSet<Int>()

    override fun dispatchKeyEventPreIme(event: KeyEvent): Boolean {
        if (io.github.robertozamparelli.margo.BuildConfig.DEBUG) android.util.Log.d("MargoKey", "preIme $event unicode=${event.unicodeChar}")
        val keyboard = event.source == 0 || // 0: injected with adb
            (event.source and android.view.InputDevice.SOURCE_KEYBOARD) == android.view.InputDevice.SOURCE_KEYBOARD
        if (doc != null && keyboard && !event.isSystem && event.flags and KeyEvent.FLAG_SOFT_KEYBOARD == 0) {
            when (event.action) {
                KeyEvent.ACTION_DOWN -> if (rootView.dispatchKeyEvent(event)) {
                    preImeDown.add(event.keyCode)
                    return true
                }
                KeyEvent.ACTION_UP -> if (preImeDown.remove(event.keyCode)) {
                    rootView.dispatchKeyEvent(event)
                    return true
                }
            }
        }
        return super.dispatchKeyEventPreIme(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (doc == null) return super.onKeyDown(keyCode, event)
        if (session != null) return sessionKey(keyCode, event) || super.onKeyDown(keyCode, event)
        if (selectionKey(keyCode)) return true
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
        private const val LONG_PRESS_MS = 600L
        private const val PEN_BUTTONS = MotionEvent.BUTTON_STYLUS_PRIMARY or MotionEvent.BUTTON_STYLUS_SECONDARY
        // How far the pen may wander during a long press. A held pen trembles by a millimetre
        // or so, more as it lands; 12 pixels (~1 mm on the MagicPad) was too strict.
        private const val LONG_PRESS_SLOP_DP = 10f
        private const val GAP = 8f     // points between pages
        private const val MARGIN = 6f  // pixels left and right at fit width
        private const val PALM_MS = 250L // finger ignored this long after the pen was near
    }
}
