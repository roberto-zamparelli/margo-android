// SPDX-License-Identifier: AGPL-3.0-or-later
package io.github.robertozamparelli.margo.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import com.artifex.mupdf.fitz.Matrix
import com.artifex.mupdf.fitz.android.AndroidDrawDevice
import io.github.robertozamparelli.margo.pdf.PdfDocument
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.min

/**
 * Presentation, as the desktop's (F5): full screen, black, one page at a time.
 * Next: tap on the right two thirds, swipe left, Right / Down / PgDn / Space / N.
 * Previous: tap on the left third, swipe right, Left / Up / PgUp / Backspace / P.
 * Home / End: first / last page. Tapping a link to a page goes there. Esc / Q / F5 / Back: leave.
 */
@SuppressLint("ViewConstructor")
class PresentationView(context: Context, private val doc: PdfDocument, start: Int, private val onLeave: (Int) -> Unit) :
    View(context) {
    var page = start
        private set
    private val executor = Executors.newSingleThreadExecutor()
    private val cache = HashMap<Int, Bitmap>() // the current page and its neighbours
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val dst = RectF()
    private var dead = false

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        setBackgroundColor(Color.BLACK)
    }

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true

        override fun onSingleTapUp(e: MotionEvent): Boolean {
            linkAt(e.x, e.y)?.let { go(it); return true }
            go(if (e.x < width / 3f) page - 1 else page + 1)
            return true
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            if (abs(vx) > abs(vy)) go(if (vx < 0) page + 1 else page - 1)
            return true
        }
    })

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent) = gestures.onTouchEvent(e)

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_PAGE_DOWN,
            KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_N, KeyEvent.KEYCODE_ENTER -> go(page + 1)
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_PAGE_UP,
            KeyEvent.KEYCODE_DEL, KeyEvent.KEYCODE_P -> go(page - 1)
            KeyEvent.KEYCODE_MOVE_HOME -> go(0)
            KeyEvent.KEYCODE_MOVE_END -> go(doc.pageCount - 1)
            KeyEvent.KEYCODE_ESCAPE, KeyEvent.KEYCODE_Q, KeyEvent.KEYCODE_F5 -> leave()
            else -> return super.onKeyDown(keyCode, event)
        }
        return true
    }

    fun leave() {
        if (dead) return
        dead = true
        executor.shutdownNow()
        onLeave(page)
    }

    private fun go(n: Int) {
        val p = n.coerceIn(0, doc.pageCount - 1)
        if (p == page) return
        page = p
        invalidate()
    }

    /** Where the page is drawn, and its scale. */
    private fun place(p: Int, out: RectF): Float {
        val b = doc.pageBounds[p]
        val z = min(width / b.width(), height / b.height())
        val w = b.width() * z
        val h = b.height() * z
        out.set((width - w) / 2, (height - h) / 2, (width + w) / 2, (height + h) / 2)
        return z
    }

    private fun linkAt(x: Float, y: Float): Int? {
        val z = place(page, dst)
        val b = doc.pageBounds[page]
        val px = (x - dst.left) / z + b.left
        val py = (y - dst.top) / z + b.top
        for (l in doc.links(page)) {
            if (l.bounds.contains(px, py)) return doc.resolve(l.uri)?.page
        }
        return null
    }

    private val wanted = HashSet<Int>()

    private fun request(p: Int) {
        if (p !in 0 until doc.pageCount || p in cache || p in wanted || width == 0) return
        wanted.add(p)
        val w = width
        val h = height
        executor.execute {
            val bmp = try {
                render(p, w, h)
            } catch (e: RuntimeException) {
                null
            }
            post {
                wanted.remove(p)
                if (dead || bmp == null) return@post
                cache[p] = bmp
                invalidate()
            }
        }
    }

    private fun render(p: Int, w: Int, h: Int): Bitmap? {
        val dl = doc.displayList(p) ?: return null
        val b = doc.pageBounds[p]
        val z = min(w / b.width(), h / b.height())
        val bmp = Bitmap.createBitmap((b.width() * z).toInt().coerceAtLeast(1), (b.height() * z).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.WHITE)
        val dev = AndroidDrawDevice(bmp, 0, 0, 0, 0, bmp.width, bmp.height, false)
        try {
            dl.run(dev, Matrix(z, 0f, 0f, z, -b.left * z, -b.top * z), null)
            dev.close()
        } finally {
            dev.destroy()
        }
        return bmp
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        cache.clear() // re-render at the new size
        wanted.clear()
    }

    override fun onDraw(canvas: Canvas) {
        // keep the current page and its neighbours
        cache.keys.filter { abs(it - page) > 1 }.forEach { cache.remove(it) }
        val bmp = cache[page]
        if (bmp != null) {
            place(page, dst)
            canvas.drawBitmap(bmp, null, dst, paint)
        }
        request(page)
        request(page + 1)
        request(page - 1)
    }
}
