// SPDX-License-Identifier: AGPL-3.0-or-later
package io.github.robertozamparelli.margo.pdf

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import com.artifex.mupdf.fitz.Matrix
import com.artifex.mupdf.fitz.android.AndroidDrawDevice
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.math.ceil

/**
 * A square piece of a page rendered at a given zoom level (level = pixels per point × 1024).
 * [ver] is the page's version: it goes up each time the page's annotations change.
 */
data class TileKey(val page: Int, val level: Int, val tx: Int, val ty: Int, val ver: Int = 0)

/** A whole page at low resolution, shown while tiles are on their way. */
data class PreviewKey(val page: Int, val ver: Int = 0)

/**
 * Renders page previews and tiles on background threads. All public methods are called
 * from the UI thread; results come back on the UI thread and call [onReady].
 */
class TileRenderer(private val doc: PdfDocument, private val onReady: () -> Unit) {

    /** What the last frame needed; queued work that is no longer wanted is skipped. */
    @Volatile
    var wanted: Set<Any> = emptySet()

    private val main = Handler(Looper.getMainLooper())
    private val pending = HashSet<Any>()
    private val free = ArrayDeque<Bitmap>()
    @Volatile
    private var dead = false

    private val tiles = object : LruCache<TileKey, Bitmap>(TILE_CACHE) {
        override fun entryRemoved(evicted: Boolean, key: TileKey, old: Bitmap, new: Bitmap?) {
            synchronized(free) { if (free.size < 16) free.addLast(old) }
        }
    }

    private val previews = object : LruCache<PreviewKey, Bitmap>(PREVIEW_BYTES) {
        override fun sizeOf(key: PreviewKey, value: Bitmap) = value.byteCount
    }

    private val version = HashMap<Int, Int>()
    private val previous = HashMap<Int, Int>()

    /** Current version of [page]; tiles of older versions are only drawn as stand-ins. */
    fun version(page: Int) = version[page] ?: 0

    /** The version before the last change, or -1. */
    fun previousVersion(page: Int) = previous[page] ?: -1

    /** The page's content changed: render it again (old tiles stay visible meanwhile). */
    fun pageChanged(page: Int) {
        val v = version(page)
        previous[page] = v
        version[page] = v + 1
    }

    // Newest request first: what the user is looking at now matters more than what
    // scrolled past a moment ago.
    private val executor = ThreadPoolExecutor(
        THREADS, THREADS, 30, TimeUnit.SECONDS,
        object : LinkedBlockingDeque<Runnable>() {
            override fun offer(e: Runnable) = offerFirst(e)
        },
    ) { r -> Thread(r, "margo-render").apply { priority = Thread.NORM_PRIORITY - 1 } }

    fun tile(key: TileKey): Bitmap? = tiles.get(key)

    fun preview(key: PreviewKey): Bitmap? = previews.get(key)

    /** Queue rendering of tiles/previews not in cache. Set [wanted] first. */
    fun request(keys: Collection<Any>) {
        for (key in keys) {
            if (!pending.add(key)) continue
            executor.execute { work(key) }
        }
    }

    private fun work(key: Any) {
        if (dead || key !in wanted) {
            main.post { pending.remove(key) }
            return
        }
        val bmp: Bitmap? = try {
            when (key) {
                is TileKey -> renderTile(key)
                is PreviewKey -> renderPreview(key.page)
                else -> null
            }
        } catch (e: RuntimeException) {
            null
        }
        main.post {
            pending.remove(key)
            if (dead || bmp == null) return@post
            when (key) {
                is TileKey -> tiles.put(key, bmp)
                is PreviewKey -> previews.put(key, bmp)
            }
            onReady()
        }
    }

    private fun renderTile(k: TileKey): Bitmap? {
        val dl = doc.displayList(k.page) ?: return null
        val bmp = synchronized(free) { free.removeLastOrNull() }
            ?: Bitmap.createBitmap(TILE, TILE, Bitmap.Config.ARGB_8888)
        val s = k.level / 1024f
        val b = doc.pageBounds[k.page]
        draw(dl, bmp, Matrix(s, 0f, 0f, s, -b.left * s - k.tx * TILE, -b.top * s - k.ty * TILE))
        return bmp
    }

    private fun renderPreview(page: Int): Bitmap? {
        val dl = doc.displayList(page) ?: return null
        val b = doc.pageBounds[page]
        val s = PREVIEW_WIDTH / b.width()
        val bmp = Bitmap.createBitmap(PREVIEW_WIDTH.toInt(), ceil(b.height() * s).toInt(), Bitmap.Config.ARGB_8888)
        draw(dl, bmp, Matrix(s, 0f, 0f, s, -b.left * s, -b.top * s))
        return bmp
    }

    private fun draw(dl: com.artifex.mupdf.fitz.DisplayList, bmp: Bitmap, ctm: Matrix) {
        bmp.eraseColor(Color.WHITE)
        val dev = AndroidDrawDevice(bmp, 0, 0, 0, 0, bmp.width, bmp.height, false)
        try {
            dl.run(dev, ctm, null)
            dev.close()
        } finally {
            dev.destroy()
        }
    }

    fun shutdown() {
        dead = true
        executor.shutdownNow()
        tiles.evictAll()
        previews.evictAll()
    }

    companion object {
        const val TILE = 512
        const val PREVIEW_WIDTH = 720f
        private const val THREADS = 2
        private const val TILE_CACHE = 140 // tiles of 1 MB each
        private const val PREVIEW_BYTES = 80 shl 20
    }
}
