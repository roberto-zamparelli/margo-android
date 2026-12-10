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
