// Margo for Android — PDF reader/annotator for scientific papers.
// SPDX-License-Identifier: AGPL-3.0-or-later
package io.github.robertozamparelli.margo

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.KeyEvent
import android.view.MotionEvent
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import io.github.robertozamparelli.margo.pdf.Style
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.combinedClickable
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.lifecycleScope
import io.github.robertozamparelli.margo.comment.COMMENT_COLORS
import io.github.robertozamparelli.margo.debug.InputLog
import io.github.robertozamparelli.margo.pdf.PdfDocument
import io.github.robertozamparelli.margo.ui.ERASE_HINT
import io.github.robertozamparelli.margo.ui.MarkStyle
import io.github.robertozamparelli.margo.ui.PdfView
import io.github.robertozamparelli.margo.ui.Tool
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    private var pdf by mutableStateOf<PdfDocument?>(null)
    private var loading by mutableStateOf(false)
    private var page by mutableIntStateOf(0)
    private var canBack by mutableStateOf(false)
    private var canForward by mutableStateOf(false)
    private var askPage by mutableStateOf(false)
    private var tool by mutableStateOf(Tool.VIEW)
    private var markStyle by mutableStateOf(MarkStyle.HIGHLIGHT)
    private var erasing by mutableStateOf(false) // Draw tool: the eraser instead of the pen
    private var status by mutableStateOf<String?>(null)
    private var canUndo by mutableStateOf(false)
    private var canRedo by mutableStateOf(false)
    private var dirty by mutableStateOf(false)
    private var saving: kotlinx.coroutines.Job? = null
    private var offerSaveAs by mutableStateOf(false)
    private var menuOpen by mutableStateOf(false)
    private var aboutOpen by mutableStateOf(false)
    private var helpOpen by mutableStateOf(false)
    private var presentation by mutableStateOf<io.github.robertozamparelli.margo.ui.PresentationView?>(null)
    private var dark by mutableStateOf(false)
    private var textSelected by mutableStateOf(false)

    /** The open documents (as the desktop's several views); [pdf] is the one on screen. */
    private class OpenDoc(val pdf: PdfDocument, var state: io.github.robertozamparelli.margo.ui.PdfView.ViewState? = null)
    private val docs = androidx.compose.runtime.mutableStateListOf<OpenDoc>()
    private var docsMenu by mutableStateOf(false)
    private var recentOpen by mutableStateOf(false)
    private var recent by mutableStateOf<List<Pair<Uri, String>>>(emptyList())
    private var selectRect by mutableStateOf(false)
    private var confirm by mutableStateOf<Triple<String, String, () -> Unit>?>(null)

    // Text search (desktop: the find bar at the bottom)
    private var findOpen by mutableStateOf(false)
    // The field's value, with its selection: reopening Find selects the old text, as usual.
    private var findField by mutableStateOf(androidx.compose.ui.text.input.TextFieldValue(""))
    private val findText get() = findField.text
    private var findCase by mutableStateOf(false)
    private var findWord by mutableStateOf(false)
    private var findCount by mutableStateOf("")
    private var findHits: List<Pair<Int, List<android.graphics.RectF>>> = emptyList()
    private var findCur = -1
    private var findKey: Triple<String, Boolean, Boolean>? = null
    private var findJob: kotlinx.coroutines.Job? = null
    private val findFocus = androidx.compose.ui.focus.FocusRequester()
    private var selection by mutableStateOf<String?>(null) // "comment", "annotation" or null
    private var typing by mutableStateOf(false)
    private var arrowPending by mutableStateOf(false) // an arrow point waits for its rectangle
    private var commentColor by mutableIntStateOf(0)

    /** Colour index per mark style and for drawing (as on the desktop). */
    private val colors = mutableStateMapOf<String, Int>(
        MarkStyle.HIGHLIGHT.name to Style.DEFAULT_HIGHLIGHT,
        MarkStyle.UNDERLINE.name to Style.DEFAULT_LINE_MARK,
        MarkStyle.STRIKEOUT.name to Style.DEFAULT_LINE_MARK,
        MarkStyle.SQUIGGLY.name to Style.DEFAULT_LINE_MARK,
        MarkStyle.CLEAR.name to Style.DEFAULT_HIGHLIGHT, // unused: Clear has no colour
        "DRAW" to Style.DEFAULT_DRAW,
    )

    private lateinit var pdfView: PdfView

    private val backCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            val p = presentation
            if (p != null) p.leave() else pdfView.back()
        }
    }

    private val openDocument = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            // Keep access after a restart (and, for milestone 6, the right to save back).
            val rw = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            try {
                contentResolver.takePersistableUriPermission(uri, rw)
            } catch (_: SecurityException) {
                try {
                    contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (_: SecurityException) {
                }
            }
            open(uri)
        }
    }

    private val createDocument = registerForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")) { uri ->
        val d = pdf
        if (uri == null || d == null) return@registerForActivityResult
        pdfView.commitSession()
        val at = page
        lifecycleScope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { d.saveAs(this@MainActivity, uri) } }
            r.onSuccess {
                try {
                    contentResolver.takePersistableUriPermission(
                        uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                    )
                } catch (_: SecurityException) {
                }
                d.markSaved() // nothing is lost if the old file is left now
                open(uri, at) // go on working on the new file, as the desktop does
            }.onFailure { toast(it.message ?: "Saving failed") }
        }
    }

    private fun refreshEditState() {
        canUndo = pdf?.canUndo() == true
        canRedo = pdf?.canRedo() == true
        dirty = pdf?.dirty == true
        refreshComments()
    }

    /**
     * Write the annotations into the PDF. [auto]: Margo is going to the background (the
     * owner chose automatic saving then), so failures only leave a message.
     */
    private fun save(auto: Boolean = false): kotlinx.coroutines.Job? {
        val d = pdf ?: return null
        if (!d.editable) return null
        pdfView.commitSession()
        if (!d.dirty) {
            if (!auto) status = "No changes to save."
            return null
        }
        saving?.let { if (it.isActive) return it }
        val at = page
        return lifecycleScope.launch {
            if (!auto) status = "Saving…"
            val r = withContext(Dispatchers.IO) { runCatching { d.save(this@MainActivity) } }
            r.onSuccess { res ->
                refreshEditState()
                status = if (auto) null else "Saved."
                if (res.reopen && pdf === d) open(d.uri, at) // the file was rewritten whole
            }.onFailure { e ->
                refreshEditState()
                val noPerm = (e as? PdfDocument.SaveException)?.noPermission == true
                status = if (noPerm) "Not saved: ${e.message} Save makes a copy."
                else (e.message ?: "Saving failed")
                if (noPerm && !auto) offerSaveAs = true
                else if (!auto) toast(e.message ?: "Saving failed")
            }
        }.also { saving = it }
    }

    override fun onStop() {
        super.onStop()
        if (pdf?.dirty == true || typing) save(auto = true)
        // the other open documents too
        val others = docs.map { it.pdf }.filter { it !== pdf && it.dirty && it.editable }
        if (others.isNotEmpty()) lifecycleScope.launch {
            saving?.join()
            for (d in others) withContext(Dispatchers.IO) { runCatching { d.save(this@MainActivity) } }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        pdfView = PdfView(this).apply {
            listener = object : PdfView.Listener {
                override fun onPageChanged(page: Int) {
                    this@MainActivity.page = page
                }

                override fun onHistoryChanged(canBack: Boolean, canForward: Boolean) {
                    this@MainActivity.canBack = canBack
                    this@MainActivity.canForward = canForward
                    backCallback.isEnabled = canBack
                }

                override fun onStatus(msg: String?) {
                    status = msg
                }

                override fun onEdited() {
                    refreshEditState()
                }

                override fun onSelectionChanged(kind: String?) {
                    selection = kind
                    if (kind == "comment") syncCommentColor()
                }

                override fun onTextSelection(summary: String?) {
                    textSelected = summary != null
                    status = summary
                }

                override fun onPenLongPress() {
                    when (tool) { // as the desktop's right-click
                        Tool.COMMENT -> selectTool(Tool.MARK, toggle = false)
                        Tool.MARK -> selectTool(Tool.COMMENT, toggle = false)
                        Tool.DRAW -> if (erasing) eraseMode(false) else {
                            val i = (colors["DRAW"]!! + 1) % Style.HIGHLIGHT_COLORS.size
                            setColor(i)
                            status = "Colour: ${Style.HIGHLIGHT_COLORS[i].first}"
                        }
                        else -> {}
                    }
                }

                override fun onArrowPending(pending: Boolean) {
                    arrowPending = pending
                }

                override fun onSessionChanged(active: Boolean) {
                    typing = active
                    if (active) syncCommentColor()
                    refreshEditState()
                }

                override fun onConfirm(title: String, message: String, yes: () -> Unit) {
                    confirm = Triple(title, message, yes)
                }

                override fun onExternalLink(uri: String) {
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(uri)))
                    } catch (_: ActivityNotFoundException) {
                        toast("No app can open $uri")
                    }
                }
            }
        }
        onBackPressedDispatcher.addCallback(this, backCallback)
        dark = getSharedPreferences("margo", MODE_PRIVATE).getBoolean("dark", false)
        pdfView.dark = dark
        barStyle()
        loadRecent()
        setContent {
            MaterialTheme(colorScheme = if (dark) androidx.compose.material3.darkColorScheme() else androidx.compose.material3.lightColorScheme()) {
                Screen()
            }
        }
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_VIEW) intent.data?.let { open(it) }
    }

    /** Open a PDF in its own view, or switch to it if it is already open (as the desktop). */
    private fun open(uri: Uri, goTo: Int = 0) {
        docs.firstOrNull { it.pdf.uri == uri }?.let { od ->
            switchTo(od)
            if (goTo > 0) pdfView.goToPage(goTo)
            return
        }
        loading = true
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { PdfDocument.open(this@MainActivity, uri) } }
            loading = false
            result.onSuccess { d ->
                val od = OpenDoc(d)
                docs.add(od)
                switchTo(od)
                if (goTo > 0) pdfView.goToPage(goTo)
                addRecent(uri, d.name)
            }.onFailure { e ->
                toast("Cannot open the PDF: ${e.message ?: e.javaClass.simpleName}")
                if (recent.any { it.first == uri }) saveRecent(recent.filter { it.first != uri }) // gone or moved
            }
        }
    }

    /** Show [od], keeping where the current document was being read. */
    private fun switchTo(od: OpenDoc?) {
        val cur = docs.firstOrNull { it.pdf === pdf }
        if (cur === od && od != null) return
        pdfView.commitSession()
        if (cur != null) cur.state = pdfView.viewState()
        if (findOpen) closeFind()
        comments = emptyList(); pickComment(null)
        textSelected = false
        selection = null
        typing = false
        pdf = od?.pdf
        page = 0
        pdfView.setDocument(od?.pdf, od?.state)
        syncPen()
        refreshEditState()
        status = null
    }

    private fun cycleDocument(step: Int) {
        if (docs.size < 2) return
        val i = docs.indexOfFirst { it.pdf === pdf }
        switchTo(docs[(i + step + docs.size) % docs.size])
    }

    /** Close the document on screen (saved first, as when leaving the app). */
    private fun closeDocument() {
        val d = pdf ?: return
        lifecycleScope.launch {
            pdfView.commitSession()
            if (d.dirty && d.editable) {
                save(auto = true)?.join()
                if (d.dirty) { // saving failed: keep it open
                    toast("Not closed: the changes could not be saved (use Save as).")
                    return@launch
                }
            }
            saving?.join()
            val i = docs.indexOfFirst { it.pdf === d }
            val others = docs.filter { it.pdf !== d }
            switchTo(others.getOrNull(minOf(i, others.size - 1)))
            docs.removeAll { it.pdf === d }
            d.close()
        }
    }

    // ---- recent files (as the desktop's Open Recent: the last 12) -----------------------

    private fun loadRecent() {
        val prefs = getSharedPreferences("margo", MODE_PRIVATE)
        val arr = org.json.JSONArray(prefs.getString("recent", "[]"))
        val allowed = contentResolver.persistedUriPermissions.filter { it.isReadPermission }.map { it.uri }.toSet()
        recent = (0 until arr.length()).map { arr.getJSONObject(it) }
            .map { Uri.parse(it.getString("uri")) to it.getString("name") }
            .filter { it.first in allowed } // only files Margo may still open
    }

    private fun addRecent(uri: Uri, name: String) {
        loadRecent()
        val list = (listOf(uri to name) + recent.filter { it.first != uri }).take(12)
        saveRecent(list)
    }

    private fun saveRecent(list: List<Pair<Uri, String>>) {
        val arr = org.json.JSONArray()
        for ((u, n) in list) arr.put(org.json.JSONObject().put("uri", u.toString()).put("name", n))
        getSharedPreferences("margo", MODE_PRIVATE).edit().putString("recent", arr.toString()).apply()
        recent = list
    }

    // Debug builds log every input event (to discover what the Magic-Pencil sends).
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        InputLog.motion("touch", ev)
        return super.dispatchTouchEvent(ev)
    }

    override fun dispatchGenericMotionEvent(ev: MotionEvent): Boolean {
        InputLog.motion("generic", ev)
        return super.dispatchGenericMotionEvent(ev)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        InputLog.key(event)
        // Ctrl+Tab: before the views, which use Tab to move the focus
        if (event.keyCode == KeyEvent.KEYCODE_TAB && event.isCtrlPressed && presentation == null) {
            if (event.action == KeyEvent.ACTION_DOWN) cycleDocument(if (event.isShiftPressed) -1 else 1)
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    /** As on the desktop: choosing the active tool again goes back to plain viewing. */
    private fun selectTool(t: Tool, toggle: Boolean = true) {
        tool = if (toggle && t == tool) Tool.VIEW else t
        pdfView.tool = tool
        eraseMode(false)
    }

    /** Draw tool: the pen draws, or ([on]) removes the drawings it crosses. */
    private fun eraseMode(on: Boolean) {
        erasing = on
        pdfView.erasing = on
        status = null
    }

    private fun colorContext() = if (tool == Tool.DRAW) "DRAW" else markStyle.name

    /** Push the current style and colours to the page view. */
    private fun syncPen() {
        pdfView.markStyle = markStyle
        pdfView.markRgb = Style.HIGHLIGHT_COLORS[colors[markStyle.name]!!].second
        pdfView.inkRgb = Style.HIGHLIGHT_COLORS[colors["DRAW"]!!].second
    }

    private fun chooseMarkStyle(st: MarkStyle) {
        markStyle = st
        if (tool != Tool.MARK) selectTool(Tool.MARK, toggle = false)
        syncPen()
    }

    /** Keys 1–6 / swatches: colour of the current mark style or of drawing. */
    private fun setColor(i: Int) {
        if (tool != Tool.MARK && tool != Tool.DRAW) selectTool(Tool.MARK, toggle = false)
        if (erasing) eraseMode(false) // a colour: back to drawing
        colors[colorContext()] = i
        syncPen()
    }

    private fun undo() {
        pdfView.undo()
    }

    private fun redo() {
        pdfView.redo()
    }

    /** Show as current the colour of the comment being typed or selected. */
    private fun syncCommentColor() {
        val c = pdfView.currentCommentColor()
        val i = COMMENT_COLORS.indexOfFirst { (_, rgb) -> (0..2).all { k -> kotlin.math.abs(rgb[k] - c[k]) < 0.01 } }
        if (i >= 0) commentColor = i
    }

    private fun pickCommentColor(i: Int) {
        commentColor = i
        pdfView.changeCommentColor(COMMENT_COLORS[i].second)
    }

    private val commentContext get() = tool == Tool.COMMENT || typing || selection == "comment"

    // Keys the page view did not use: the desktop's tool shortcuts.
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (pdf != null && keyCode == KeyEvent.KEYCODE_F5) {
            present()
            return true
        }
        if (event.isCtrlPressed && keyCode == KeyEvent.KEYCODE_W) {
            closeDocument()
            return true
        }
        if (event.isCtrlPressed && keyCode == KeyEvent.KEYCODE_O) {
            openDocument.launch(arrayOf("application/pdf"))
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_F1) {
            helpOpen = true
            return true
        }
        if (pdf != null && keyCode == KeyEvent.KEYCODE_F9) {
            toggleComments()
            return true
        }
        if (pdf != null && keyCode == KeyEvent.KEYCODE_F3) {
            findStep(if (event.isShiftPressed) -1 else 1)
            return true
        }
        if (pdf != null && !event.isCtrlPressed && !event.isAltPressed && !event.isMetaPressed) {
            when (keyCode) {
                KeyEvent.KEYCODE_S -> selectTool(Tool.SELECT, toggle = false)
                KeyEvent.KEYCODE_C -> selectTool(Tool.COMMENT, toggle = false)
                KeyEvent.KEYCODE_D -> selectTool(Tool.DRAW, toggle = false)
                KeyEvent.KEYCODE_V, KeyEvent.KEYCODE_ESCAPE -> selectTool(Tool.VIEW, toggle = false)
                in KeyEvent.KEYCODE_1..KeyEvent.KEYCODE_3 ->
                    if (commentContext) pickCommentColor(keyCode - KeyEvent.KEYCODE_1) else setColor(keyCode - KeyEvent.KEYCODE_1)
                in KeyEvent.KEYCODE_4..KeyEvent.KEYCODE_6 -> if (!commentContext) setColor(keyCode - KeyEvent.KEYCODE_1)
                else -> {
                    val style = MarkStyle.entries.firstOrNull { KeyEvent.keyCodeFromString("KEYCODE_${it.key}") == keyCode }
                        ?: return super.onKeyDown(keyCode, event)
                    if (style == MarkStyle.CLEAR && tool == Tool.DRAW) eraseMode(true) else chooseMarkStyle(style)
                }
            }
            return true
        }
        if (pdf != null && event.isCtrlPressed && keyCode == KeyEvent.KEYCODE_C && pdfView.hasTextSelection) {
            copySelection()
            return true
        }
        if (pdf != null && event.isCtrlPressed && keyCode == KeyEvent.KEYCODE_Z) {
            if (event.isShiftPressed) redo() else undo()
            return true
        }
        if (pdf != null && event.isCtrlPressed && keyCode == KeyEvent.KEYCODE_Y) {
            redo()
            return true
        }
        // Debug builds: Ctrl+Shift+D writes a copy of the annotated PDF into the app's cache
        // (adb exec-out run-as io.github.robertozamparelli.margo cat cache/debug-save.pdf > x.pdf).
        if (BuildConfig.DEBUG && pdf != null && event.isCtrlPressed && event.isShiftPressed && keyCode == KeyEvent.KEYCODE_D) {
            val f = java.io.File(cacheDir, "debug-save.pdf")
            runCatching { pdf!!.saveCopy(f.absolutePath) }
                .onSuccess { toast("Saved a copy to ${f.name}") }
                .onFailure { toast("Debug save failed: ${it.message}") }
            return true
        }
        if (pdf != null && event.isCtrlPressed && keyCode == KeyEvent.KEYCODE_G) {
            askPage = true
            return true
        }
        if (pdf != null && event.isCtrlPressed && keyCode == KeyEvent.KEYCODE_F) {
            openFind()
            return true
        }
        if (pdf != null && event.isCtrlPressed && keyCode == KeyEvent.KEYCODE_S) {
            if (event.isShiftPressed) saveAs() else save()
            return true
        }
        if (event.isCtrlPressed && keyCode == KeyEvent.KEYCODE_O) {
            openDocument.launch(arrayOf("application/pdf"))
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private var findFocusTick by mutableIntStateOf(0)

    // Comments panel (desktop: the Comments dock, F9)
    private var commentsOpen by mutableStateOf(false)
    private var comments by mutableStateOf<List<PdfDocument.CommentEntry>>(emptyList())
    private var commentFilter by mutableStateOf("")
    private var picked by mutableStateOf<PdfDocument.CommentEntry?>(null)
    private var pickedText by mutableStateOf("")
    private var commentsJob: kotlinx.coroutines.Job? = null

    private fun toggleComments() {
        commentsOpen = !commentsOpen
        if (commentsOpen) refreshComments() else picked = null
    }

    /** Read the list again (after edits); [keep]: object number to keep selected. */
    private fun refreshComments(keep: Int? = picked?.xref) {
        val d = pdf ?: return
        if (!commentsOpen) return
        commentsJob?.cancel()
        commentsJob = lifecycleScope.launch {
            val list = withContext(Dispatchers.Default) { d.allComments() }
            if (pdf !== d) return@launch
            comments = list
            val sel = list.firstOrNull { it.xref == keep }
            if (sel?.xref != picked?.xref || sel == null) pickComment(sel)
            else picked = sel
        }
    }

    private fun pickComment(c: PdfDocument.CommentEntry?) {
        picked = c
        pickedText = c?.text ?: ""
    }

    private fun applyComment() {
        val c = picked ?: return
        if (!c.editable || pickedText == c.text) return
        val bad = pickedText.filter { it != '\n' && !io.github.robertozamparelli.margo.comment.Helv.encodable(it) }.toSet()
        if (bad.isNotEmpty()) {
            toast("These characters are not supported yet: " + bad.sorted().joinToString(" "))
            return
        }
        val nx = pdfView.setCommentText(c.page, c.xref, pickedText.replace("\r\n", "\n"))
        if (nx != null) {
            status = "Comment updated."
            refreshComments(keep = nx)
        }
    }

    @Composable
    private fun CommentsPanel(modifier: Modifier) {
        Column(modifier.background(MaterialTheme.colorScheme.surfaceVariant).padding(6.dp)) {
            androidx.compose.foundation.text.BasicTextField(
                value = commentFilter,
                onValueChange = { commentFilter = it },
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface),
                cursorBrush = androidx.compose.ui.graphics.SolidColor(MaterialTheme.colorScheme.onSurface),
                modifier = Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface)
                    .padding(horizontal = 8.dp, vertical = 8.dp),
                decorationBox = { inner ->
                    if (commentFilter.isEmpty()) Text(
                        "Search in comments\u2026", style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    inner()
                },
            )
            Spacer(Modifier.height(6.dp))
            val q = commentFilter.trim().lowercase()
            val shown = if (q.isEmpty()) comments else comments.filter { q in it.text.lowercase() }
            androidx.compose.foundation.lazy.LazyColumn(Modifier.weight(1f).fillMaxWidth().background(MaterialTheme.colorScheme.surface)) {
                items(shown.size) { i ->
                    val c = shown[i]
                    val one = c.text.split(Regex("\\s+")).joinToString(" ").let { if (it.length < 160) it else it.take(157) + "\u2026" }
                    Text(
                        "p. ${c.page + 1}   $one",
                        Modifier.fillMaxWidth()
                            .background(if (c.xref == picked?.xref) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
                            .combinedClickable(
                                onClick = { pickComment(c) },
                                onDoubleClick = { pickComment(c); pdfView.showComment(c.page, c.xref, c.rect) },
                            )
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (c.editable) MaterialTheme.colorScheme.onSurface else Color.Gray,
                    )
                }
            }
            Spacer(Modifier.height(6.dp))
            val c = picked
            Text(
                when {
                    c == null -> "Tap a comment to edit it; double-tap to see it in the text."
                    c.editable -> "Comment on page ${c.page + 1}"
                    else -> "Comment on page ${c.page + 1} (made by another program: read only)"
                },
                style = MaterialTheme.typography.bodySmall,
            )
            Spacer(Modifier.height(4.dp))
            androidx.compose.foundation.text.BasicTextField(
                value = pickedText,
                onValueChange = { pickedText = it },
                enabled = c?.editable == true,
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface),
                cursorBrush = androidx.compose.ui.graphics.SolidColor(MaterialTheme.colorScheme.onSurface),
                modifier = Modifier.fillMaxWidth().height(120.dp).background(MaterialTheme.colorScheme.surface)
                    .padding(8.dp)
                    .onPreviewKeyEvent { e ->
                        if (e.type == androidx.compose.ui.input.key.KeyEventType.KeyDown && e.isCtrlPressed &&
                            (e.key == androidx.compose.ui.input.key.Key.Enter || e.key == androidx.compose.ui.input.key.Key.NumPadEnter)
                        ) { applyComment(); true } else false
                    },
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { applyComment() }, enabled = c?.editable == true && pickedText != c.text) {
                    Text("Apply (Ctrl+Enter)")
                }
                Spacer(Modifier.weight(1f))
                if (c != null) TextButton(onClick = { pdfView.showComment(c.page, c.xref, c.rect) }) { Text("Go to") }
            }
        }
    }

    /** Find the selected text (its first line), as the desktop's Find does with a selection. */
    private fun findSelection() {
        val t = pdfView.selectedText ?: return
        val q = t.lineSequence().first().take(80)
        findField = androidx.compose.ui.text.input.TextFieldValue(q)
        if (!findOpen) openFind()
        findStep(1)
    }

    private fun openFind() {
        findOpen = true
        findField = findField.copy(selection = androidx.compose.ui.text.TextRange(0, findField.text.length))
        findFocusTick++ // FindBar focuses its field once it is on screen
    }

    private fun closeFind() {
        findOpen = false
        findJob?.cancel()
        findHits = emptyList(); findCur = -1; findKey = null; findCount = ""
        pdfView.setFind(emptyList(), -1)
        pdfView.requestFocus()
    }

    /** Next (1) or previous (-1) match; a new query searches the whole document first. */
    private fun findStep(direction: Int) {
        val d = pdf ?: return
        if (!findOpen) { openFind(); if (findText.isBlank()) return }
        val q = findText.trim()
        if (q.isEmpty()) { closeFind(); findOpen = true; return }
        val key = Triple(q, findCase, findWord)
        if (key != findKey) {
            findKey = key
            findJob?.cancel()
            val here = page
            findCount = "searching…"
            findJob = lifecycleScope.launch {
                val hits = withContext(Dispatchers.Default) {
                    val out = ArrayList<Pair<Int, List<android.graphics.RectF>>>()
                    for (pg in 0 until d.pageCount) {
                        kotlinx.coroutines.yield()
                        for (rects in d.search(pg, q, findCase, findWord)) out.add(pg to rects)
                    }
                    out
                }
                findHits = hits
                findCur = when {
                    hits.isEmpty() -> -1
                    direction > 0 -> hits.indexOfFirst { it.first >= here }.let { if (it < 0) 0 else it }
                    else -> hits.indexOfLast { it.first <= here }.let { if (it < 0) hits.size - 1 else it }
                }
                showFind()
            }
            return
        }
        if (findHits.isNotEmpty()) findCur = (findCur + direction).mod(findHits.size)
        showFind()
    }

    private fun showFind() {
        pdfView.setFind(findHits, findCur)
        findCount = if (findHits.isEmpty()) "not found" else "${findCur + 1} of ${findHits.size}"
    }

    @Composable
    private fun FindBar() {
        androidx.compose.runtime.LaunchedEffect(findFocusTick) { runCatching { findFocus.requestFocus() } }
        Row(
            Modifier.fillMaxWidth().height(52.dp).background(MaterialTheme.colorScheme.surfaceVariant)
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Find:", style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.width(8.dp))
            androidx.compose.foundation.text.BasicTextField(
                value = findField,
                onValueChange = { findField = it },
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                cursorBrush = androidx.compose.ui.graphics.SolidColor(MaterialTheme.colorScheme.onSurface),
                keyboardOptions = KeyboardOptions(imeAction = androidx.compose.ui.text.input.ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { findStep(1) }),
                modifier = Modifier.width(360.dp).focusRequester(findFocus)
                    .background(MaterialTheme.colorScheme.surface)
                    .padding(horizontal = 8.dp, vertical = 6.dp)
                    .onPreviewKeyEvent { e ->
                        if (e.type != androidx.compose.ui.input.key.KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        when (e.key) {
                            androidx.compose.ui.input.key.Key.Enter, androidx.compose.ui.input.key.Key.NumPadEnter -> {
                                findStep(if (e.isShiftPressed) -1 else 1); true
                            }
                            androidx.compose.ui.input.key.Key.Escape -> { closeFind(); true }
                            androidx.compose.ui.input.key.Key.F3 -> { findStep(if (e.isShiftPressed) -1 else 1); true }
                            else -> false
                        }
                    },
            )
            Spacer(Modifier.width(8.dp))
            val small = PaddingValues(horizontal = 10.dp, vertical = 0.dp)
            val onColors = ButtonDefaults.textButtonColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
            val offColors = ButtonDefaults.textButtonColors()
            fun toggled(on: Boolean) = if (on) onColors else offColors
            TextButton(onClick = { findCase = !findCase; if (findText.isNotBlank()) findStep(1) },
                colors = toggled(findCase), contentPadding = small) { Text("Aa") }
            TextButton(onClick = { findWord = !findWord; if (findText.isNotBlank()) findStep(1) },
                colors = toggled(findWord), contentPadding = small) { Text("\u201cw\u201d") }
            TextButton(onClick = { findStep(-1) }, contentPadding = small) { Text("\u25b2") }
            TextButton(onClick = { findStep(1) }, contentPadding = small) { Text("\u25bc") }
            Text(findCount, Modifier.padding(horizontal = 8.dp).weight(1f), style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { closeFind() }) { Text("\u2715") }
        }
    }

    private fun saveAs() {
        val d = pdf ?: return
        offerSaveAs = false
        createDocument.launch(d.name.removeSuffix(".pdf").removeSuffix(".PDF") + "-annotated.pdf")
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    /** Presentation (F5), as on the desktop: full screen, one page at a time. */
    private fun present() {
        val d = pdf ?: return
        if (presentation != null) return
        pdfView.commitSession()
        val v = io.github.robertozamparelli.margo.ui.PresentationView(this, d, page) { at ->
            presentation = null
            backCallback.isEnabled = canBack
            androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)
                .show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
            pdfView.goToPage(at) // continue where the talk ended
        }
        presentation = v
        backCallback.isEnabled = true
        androidx.core.view.WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        }
        v.post { v.requestFocus() }
    }

    /** Light or dark system bars, to match the theme. */
    private fun barStyle() {
        val t = android.graphics.Color.TRANSPARENT
        val st = if (dark) androidx.activity.SystemBarStyle.dark(t) else androidx.activity.SystemBarStyle.light(t, t)
        enableEdgeToEdge(st, st)
    }

    private fun copySelection() {
        val t = pdfView.selectedText ?: return
        val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
        cm.setPrimaryClip(android.content.ClipData.newPlainText("Margo", t))
        status = "Copied."
    }

    private fun toggleDark() {
        dark = !dark
        pdfView.dark = dark
        barStyle()
        getSharedPreferences("margo", MODE_PRIVATE).edit().putBoolean("dark", dark).apply()
    }

    override fun onDestroy() {
        super.onDestroy()
        pdfView.setDocument(null)
        for (od in docs) od.pdf.close()
    }

    @Composable
    private fun Screen() {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
                Toolbar()
                if (pdf != null && (tool != Tool.VIEW || status != null || selection != null || typing)) OptionsRow()
                Row(Modifier.weight(1f).fillMaxWidth()) {
                Box(Modifier.weight(1f).fillMaxHeight()) {
                    // Always in the composition, so the view (and its caches) is never recreated.
                    AndroidView(factory = { pdfView }, modifier = Modifier.fillMaxSize())
                    if (pdf == null) {
                        Column(
                            Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface),
                            verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text("Margo", style = MaterialTheme.typography.displayMedium)
                            Text("PDF reader and annotator", style = MaterialTheme.typography.bodyLarge)
                            Spacer(Modifier.height(24.dp))
                            Button(onClick = { openDocument.launch(arrayOf("application/pdf")) }) {
                                Text("Open a PDF")
                            }
                            if (recent.isNotEmpty()) {
                                Spacer(Modifier.height(32.dp))
                                Text("Recent", style = MaterialTheme.typography.titleSmall)
                                Box(Modifier.width(420.dp).heightIn(max = 400.dp)) { RecentList { open(it) } }
                            }
                        }
                    }
                    if (loading) CircularProgressIndicator(Modifier.align(Alignment.Center))
                }
                if (pdf != null && commentsOpen) CommentsPanel(Modifier.width(380.dp).fillMaxHeight())
                }
                if (pdf != null && findOpen) FindBar()
            }
            if (askPage) GoToPageDialog()
            if (aboutOpen) AboutDialog()
            if (recentOpen) RecentDialog()
            if (helpOpen) HelpDialog()
            confirm?.let { (title, msg, yes) ->
                AlertDialog(
                    onDismissRequest = { confirm = null },
                    title = { Text(title) },
                    text = { Text(msg) },
                    confirmButton = { TextButton(onClick = { confirm = null; yes() }) { Text("Yes") } },
                    dismissButton = { TextButton(onClick = { confirm = null }) { Text("No") } },
                )
            }
            if (offerSaveAs) AlertDialog(
                onDismissRequest = { offerSaveAs = false },
                title = { Text("Cannot save into this file") },
                text = { Text("Margo was not allowed to write into ${pdf?.name}. Save a copy with your annotations?") },
                confirmButton = { TextButton(onClick = { saveAs() }) { Text("Save a copy…") } },
                dismissButton = { TextButton(onClick = { offerSaveAs = false }) { Text("Cancel") } },
            )
        }
        presentation?.let { v ->
            androidx.compose.runtime.key(v) { AndroidView(factory = { v }, modifier = Modifier.fillMaxSize()) }
        }
    }

    @Composable
    private fun MainMenu() {
        val d = pdf
        @Composable
        fun item(label: String, keys: String, enabled: Boolean = true, action: () -> Unit) =
            DropdownMenuItem(
                text = { Text(label) },
                trailingIcon = { if (keys.isNotEmpty()) Text(keys, style = MaterialTheme.typography.bodySmall) },
                enabled = enabled,
                onClick = { menuOpen = false; action() },
            )
        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
            item("Open recent\u2026", "") { loadRecent(); recentOpen = true }
            item("Save as\u2026", "Ctrl+Shift+S", enabled = d?.editable == true) { saveAs() }
            item("Presentation", "F5", enabled = d != null) { present() }
            item(if (dark) "\u2713 Dark mode" else "Dark mode", "") { toggleDark() }
            HorizontalDivider()
            item("Quick reference", "F1") { helpOpen = true }
            item("About Margo", "") { aboutOpen = true }
        }
    }

    @Composable
    private fun RecentList(onPick: (Uri) -> Unit) {
        if (recent.isEmpty()) {
            Text("(none)", color = MaterialTheme.colorScheme.onSurfaceVariant)
            return
        }
        Column(Modifier.verticalScroll(rememberScrollState())) {
            for ((u, n) in recent) {
                Text(
                    n,
                    Modifier.fillMaxWidth().clickable { onPick(u) }.padding(vertical = 10.dp, horizontal = 4.dp),
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }

    @Composable
    private fun RecentDialog() {
        AlertDialog(
            onDismissRequest = { recentOpen = false },
            title = { Text("Open recent") },
            text = { RecentList { u -> recentOpen = false; open(u) } },
            confirmButton = { TextButton(onClick = { recentOpen = false }) { Text("Close") } },
            dismissButton = {
                if (recent.isNotEmpty()) TextButton(onClick = { saveRecent(emptyList()) }) { Text("Clear list") }
            },
        )
    }

    @Composable
    private fun AboutDialog() {
        val version = try {
            packageManager.getPackageInfo(packageName, 0).versionName
        } catch (_: Exception) {
            "?"
        }
        AlertDialog(
            onDismissRequest = { aboutOpen = false },
            title = { Text("Margo $version") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(
                        "A PDF reader and annotator made for people who read, annotate and comment " +
                            "scientific papers: comments that flow into the white space of the page, with " +
                            "arrows to the text they refer to; highlights, underlining and strike-outs letter " +
                            "by letter; drawing; a searchable list of comments.",
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Annotations are standard PDF annotations, the same as those of Margo for the " +
                            "desktop: a paper annotated here stays editable there, and vice versa.",
                    )
                    Spacer(Modifier.height(8.dp))
                    Text("Built on: MuPDF ${com.artifex.mupdf.fitz.Context.getVersion()?.version ?: ""} (AGPL, Artifex) · Kotlin · Jetpack Compose.")
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Margo is free software, released under the GNU Affero General Public License, " +
                            "version 3 or later, and comes with no warranty. No network access, no analytics.",
                    )
                    Spacer(Modifier.height(8.dp))
                    Text("Vibe-coded by Roberto Zamparelli with Claude Opus 5.5 (Anthropic), 2026.")
                    Spacer(Modifier.height(8.dp))
                    Text("github.com/roberto-zamparelli/margo-android", style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = { TextButton(onClick = { aboutOpen = false }) { Text("OK") } },
        )
    }

    @Composable
    private fun HelpDialog() {
        AlertDialog(
            onDismissRequest = { helpOpen = false },
            title = { Text("Quick reference") },
            text = {
                Text(
                    QUICK_REFERENCE,
                    Modifier.verticalScroll(rememberScrollState()),
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace),
                )
            },
            confirmButton = { TextButton(onClick = { helpOpen = false }) { Text("OK") } },
        )
    }

    @Composable
    private fun Toolbar() = androidx.compose.foundation.layout.BoxWithConstraints {
        val d = pdf
        // Portrait (about 850-960 dp wide on the MagicPad) does not fit the full-size
        // buttons: tighten them and shorten "Fit width".
        val compact = maxWidth < 1100.dp
        val pad = if (compact) 7.dp else 12.dp
        val iconWidth = if (compact) 34.dp else 48.dp
        Row(
            Modifier.fillMaxWidth().height(48.dp).background(MaterialTheme.colorScheme.surfaceVariant)
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ToolButton("Open", pad) { openDocument.launch(arrayOf("application/pdf")) }
            ToolIcon(Icons.AutoMirrored.Filled.ArrowBack, "Back", iconWidth, canBack) { pdfView.back() }
            ToolIcon(Icons.AutoMirrored.Filled.ArrowForward, "Forward", iconWidth, canForward) { pdfView.forward() }
            Spacer(Modifier.width(if (compact) 4.dp else 8.dp))
            // The title: tap for the open documents (the desktop's Window menu) and Close.
            Box(Modifier.weight(1f)) {
                Text(
                    (d?.name ?: "") + (if (dirty) " *" else "") +
                        (if (docs.size >= 2) "   \u25BE ${docs.size} open" else if (d != null) "  \u25BE" else ""),
                    Modifier.clickable(enabled = d != null) { docsMenu = true }.padding(vertical = 8.dp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.titleSmall,
                )
                DropdownMenu(expanded = docsMenu, onDismissRequest = { docsMenu = false }) {
                    for (od in docs) {
                        val cur = od.pdf === d
                        DropdownMenuItem(
                            text = {
                                Text(
                                    (if (cur) "\u2713 " else "    ") + od.pdf.name + if (od.pdf.dirty) " *" else "",
                                    fontWeight = if (cur) androidx.compose.ui.text.font.FontWeight.Bold else null,
                                )
                            },
                            onClick = { docsMenu = false; switchTo(od) },
                        )
                    }
                    if (docs.size >= 2) DropdownMenuItem(
                        text = { Text("Cycle through docs") },
                        trailingIcon = { Text("Ctrl+Tab", style = MaterialTheme.typography.bodySmall) },
                        onClick = { docsMenu = false; cycleDocument(1) },
                    )
                    HorizontalDivider()
                    DropdownMenuItem(
                        text = { Text("Close") },
                        trailingIcon = { Text("Ctrl+W", style = MaterialTheme.typography.bodySmall) },
                        onClick = { docsMenu = false; closeDocument() },
                    )
                }
            }
            if (d != null) {
                for (t in listOf(Tool.SELECT, Tool.COMMENT, Tool.MARK, Tool.DRAW)) {
                    val on = t == tool
                    ToolButton(
                        t.label, pad,
                        container = if (on) MaterialTheme.colorScheme.primary else null,
                        content = if (on) MaterialTheme.colorScheme.onPrimary else null,
                    ) { selectTool(t) }
                }
                Spacer(Modifier.width(if (compact) 8.dp else 16.dp))
                ToolButton(
                    "Notes", pad,
                    container = if (commentsOpen) MaterialTheme.colorScheme.secondaryContainer else null,
                ) { toggleComments() }
                ToolButton("Find", pad) { if (findOpen) closeFind() else openFind() }
                ToolButton("Save", pad, enabled = dirty || typing) { save() }
                // curved arrows, to save width in portrait (Back and Forward are the straight ones)
                ToolIcon(ImageVector.vectorResource(R.drawable.ic_undo), "Undo", iconWidth, canUndo) { undo() }
                ToolIcon(ImageVector.vectorResource(R.drawable.ic_redo), "Redo", iconWidth, canRedo && !typing) { redo() }
                ToolButton("${page + 1} / ${d.pageCount}", pad) { askPage = true }
                ToolButton(if (compact) "Fit" else "Fit width", pad) { pdfView.fitWidth() }
            }
            Box {
                ToolIcon(Icons.Filled.MoreVert, "More", iconWidth) { menuOpen = true }
                MainMenu()
            }
        }
    }

    /** A toolbar icon button: like IconButton, but without its forced 48 dp touch area. */
    @Composable
    private fun ToolIcon(
        icon: ImageVector,
        description: String,
        width: androidx.compose.ui.unit.Dp,
        enabled: Boolean = true,
        onClick: () -> Unit,
    ) {
        Box(
            Modifier.size(width, 40.dp)
                .clip(CircleShape)
                .clickable(enabled = enabled, onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                icon, contentDescription = description,
                tint = if (enabled) MaterialTheme.colorScheme.onSurfaceVariant
                else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
            )
        }
    }

    /** A toolbar text button without the Material minimum width, so the row can be packed tighter. */
    @Composable
    private fun ToolButton(
        label: String,
        pad: androidx.compose.ui.unit.Dp,
        enabled: Boolean = true,
        container: Color? = null,
        content: Color? = null,
        onClick: () -> Unit,
    ) {
        val fg = when {
            !enabled -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
            content != null -> content
            else -> MaterialTheme.colorScheme.primary
        }
        Box(
            Modifier.height(40.dp)
                .clip(androidx.compose.foundation.shape.RoundedCornerShape(50))
                .background(container ?: Color.Transparent)
                .clickable(enabled = enabled, onClick = onClick)
                .padding(horizontal = pad),
            contentAlignment = Alignment.Center,
        ) {
            Text(label, color = fg, style = MaterialTheme.typography.labelLarge, maxLines = 1)
        }
    }

    /**
     * A mark style's name drawn with its own mark in [rgb] (the desktop shows "ab" so
     * decorated): highlighted, underlined, struck out, wavy; Clear stays plain.
     */
    @Composable
    private fun MarkLabel(st: MarkStyle, rgb: FloatArray) {
        var lay by remember { mutableStateOf<TextLayoutResult?>(null) }
        val c = if (st == MarkStyle.HIGHLIGHT) Style.lighter(rgb) else rgb
        val col = Color(c[0], c[1], c[2])
        Text(
            st.label, style = MaterialTheme.typography.bodySmall, maxLines = 1,
            onTextLayout = { lay = it },
            modifier = Modifier.drawWithContent {
                val l = lay
                if (l == null || st == MarkStyle.CLEAR) {
                    drawContent(); return@drawWithContent
                }
                val base = l.firstBaseline
                val em = l.layoutInput.style.fontSize.toPx()
                val w = size.width
                val stroke = 1.3.dp.toPx()
                when (st) {
                    MarkStyle.HIGHLIGHT -> {
                        drawRect(col, Offset(-2.dp.toPx(), base - 0.8f * em), Size(w + 4.dp.toPx(), 1.05f * em))
                        drawContent()
                    }
                    MarkStyle.UNDERLINE -> {
                        drawContent()
                        drawLine(col, Offset(0f, base + 0.15f * em), Offset(w, base + 0.15f * em), stroke)
                    }
                    MarkStyle.STRIKEOUT -> {
                        drawContent()
                        drawLine(col, Offset(0f, base - 0.3f * em), Offset(w, base - 0.3f * em), stroke)
                    }
                    else -> {
                        drawContent()
                        val y = base + 0.2f * em
                        val amp = 1.3.dp.toPx()
                        val step = 2.dp.toPx()
                        val path = Path()
                        var x = 0f
                        var k = 0
                        path.moveTo(x, y - amp)
                        while (x < w) {
                            x += step; k++
                            path.lineTo(x, if (k % 2 == 0) y - amp else y + amp)
                        }
                        drawPath(path, col, style = Stroke(stroke))
                    }
                }
            },
        )
    }

    /** A choice in the options row; the active one has a background and an outline. */
    @Composable
    private fun OptionButton(on: Boolean, onClick: () -> Unit, label: @Composable () -> Unit) {
        val cs = MaterialTheme.colorScheme
        TextButton(
            onClick = onClick,
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
            border = if (on) androidx.compose.foundation.BorderStroke(2.dp, cs.primary) else null,
            colors = if (on) ButtonDefaults.textButtonColors(containerColor = cs.surface, contentColor = cs.onSurface)
            else ButtonDefaults.textButtonColors(),
            modifier = Modifier.padding(horizontal = 2.dp),
        ) { label() }
    }

    /** Second row, as on the desktop: the tool's options (styles, colours) and a hint. */
    @Composable
    private fun OptionsRow() {
        val small = PaddingValues(horizontal = 10.dp, vertical = 0.dp)
        Row(
            Modifier.fillMaxWidth().height(30.dp).background(MaterialTheme.colorScheme.surfaceVariant)
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (tool == Tool.SELECT) {
                // the desktop's selection modes, then (with a selection) its right-click menu
                for ((label, rect) in listOf("Text" to false, "Rectangle" to true)) {
                    OptionButton(selectRect == rect, { selectRect = rect; pdfView.selectRect = rect }) {
                        Text(label, style = MaterialTheme.typography.bodySmall)
                    }
                }
                if (textSelected) {
                    Spacer(Modifier.width(12.dp))
                    TextButton(onClick = { copySelection() }, contentPadding = small) {
                        Text("Copy", style = MaterialTheme.typography.bodySmall)
                    }
                    TextButton(onClick = { findSelection() }, contentPadding = small) {
                        Text("Find", style = MaterialTheme.typography.bodySmall)
                    }
                    for (st in MarkStyle.entries) {
                        val (name, rgb) = Style.HIGHLIGHT_COLORS[colors[st.name]!!]
                        TextButton(onClick = { pdfView.markSelection(st, rgb) }, contentPadding = small) {
                            MarkLabel(st, rgb)
                            if (st != MarkStyle.CLEAR) Text(" ($name)", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                Spacer(Modifier.width(12.dp))
            }
            if (tool == Tool.MARK) {
                for (st in MarkStyle.entries) {
                    OptionButton(st == markStyle, { chooseMarkStyle(st) }) {
                        MarkLabel(st, Style.HIGHLIGHT_COLORS[colors[st.name]!!].second)
                    }
                }
                Spacer(Modifier.width(12.dp))
            }
            if (tool == Tool.DRAW) {
                for ((label, on) in listOf("Pen" to false, "Erase" to true)) {
                    OptionButton(erasing == on, { eraseMode(on) }) {
                        Text(label, style = MaterialTheme.typography.bodySmall)
                    }
                }
                Spacer(Modifier.width(12.dp))
            }
            if ((tool == Tool.MARK && markStyle != MarkStyle.CLEAR) || tool == Tool.DRAW) {
                val current = colors[colorContext()]
                Style.HIGHLIGHT_COLORS.forEachIndexed { i, (name, rgb) ->
                    val c = if (tool == Tool.MARK && markStyle == MarkStyle.HIGHLIGHT) Style.lighter(rgb) else rgb
                    Box(
                        Modifier.padding(horizontal = 4.dp).size(22.dp)
                            .clip(CircleShape)
                            .background(Color(c[0], c[1], c[2]))
                            .border(
                                if (i == current) 2.5.dp else 1.dp,
                                if (i == current) MaterialTheme.colorScheme.primary else Color.Gray,
                                CircleShape,
                            )
                            .clickable { setColor(i) }
                            .semantics { contentDescription = name },
                    )
                }
                Spacer(Modifier.width(12.dp))
            }
            if (commentContext && tool != Tool.MARK && tool != Tool.DRAW) {
                COMMENT_COLORS.forEachIndexed { i, (name, rgb) ->
                    Box(
                        Modifier.padding(horizontal = 4.dp).size(22.dp)
                            .clip(CircleShape)
                            .background(Color(rgb[0].toFloat(), rgb[1].toFloat(), rgb[2].toFloat()))
                            .border(
                                if (i == commentColor) 2.5.dp else 1.dp,
                                if (i == commentColor) MaterialTheme.colorScheme.primary else Color.Gray,
                                CircleShape,
                            )
                            .clickable { pickCommentColor(i) }
                            .semantics { contentDescription = name },
                    )
                }
                Spacer(Modifier.width(12.dp))
            }
            if (typing) TextButton(onClick = { pdfView.commitSession() }, contentPadding = small) { Text("Done") }
            // no Esc on the tablet: the on-screen keyboard on demand, and a way to drop the arrow
            if (typing) TextButton(onClick = { pdfView.showKeyboard() }, contentPadding = small) { Text("Keyboard") }
            if (arrowPending && !typing) TextButton(onClick = { pdfView.cancelArrow() }, contentPadding = small) { Text("Cancel arrow") }
            if (selection == "comment" && !typing) TextButton(onClick = { pdfView.editSelected() }, contentPadding = small) { Text("Edit") }
            if (selection != null && !typing) TextButton(onClick = { pdfView.deleteSelected() }, contentPadding = small) { Text("Delete") }
            val pending = ""
            val hint = status ?: ((if (erasing) ERASE_HINT else tool.hint) + pending)
            Text(
                hint,
                Modifier.weight(1f),
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }

    @Composable
    private fun GoToPageDialog() {
        val d = pdf ?: return
        var text by remember { mutableStateOf("") }
        val go = {
            text.trim().toIntOrNull()?.let { pdfView.goToPage(it - 1) }
            askPage = false
        }
        AlertDialog(
            onDismissRequest = { askPage = false },
            title = { Text("Go to page") },
            text = {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it.filter(Char::isDigit) },
                    label = { Text("Page (1–${d.pageCount})") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Go),
                    keyboardActions = KeyboardActions(onGo = { go() }),
                )
            },
            confirmButton = { TextButton(onClick = go) { Text("Go") } },
            dismissButton = { TextButton(onClick = { askPage = false }) { Text("Cancel") } },
        )
    }
}

private val QUICK_REFERENCE = """
Pen and finger
  Finger: scroll, pinch to zoom, double-tap to zoom, follow links.
  Pen: uses the active tool (tap the tool again to go back to View).
  Long press of the pen on empty space: Comment <-> Mark;
  in Draw, the next colour (from the eraser: back to the pen).
  Pen with a side button (S Pen...): hold it while the tip touches:
  Draw erases; Mark clears marks (beside the text: back to Comment);
  Comment switches to Mark.

Tools (keys with the keyboard attached)
  S Select   C Comment   D Draw   V / Esc View
  H highlight  U underline  X strike out  W wavy
  E clear marks; in Draw, the eraser
  1-6 colour (comments: 1 red, 2 black, 3 blue)

Select
  Text: drag the pen over the text.  Rectangle: only the text inside it
  (rows; cells separated by tabs).  Then Copy (Ctrl+C), Find, a mark,
  or Clear (removes the marks from the selected text).

Mark
  Stroke over the text with the pen. Clear: the stroke removes the marks
  from the letters it passes over.

Draw
  Pen: draw; hold it still for half a second for a straight line.
  Erase: stroke across drawings, or tap one, to remove them.

Comments
  Drag a rectangle with the pen and type. Tap a word first for an arrow.
  Enter = new paragraph, Ctrl+Enter or Done = finish.
  Tap a comment to select it; drag it to move it; tap it again to edit.
  Accent key twice, then a vowel: acute accent (é).

Documents
  Ctrl+O open    Ctrl+W close    Ctrl+Tab next open document
  Tap the title: the open documents.  Menu: Open recent.
  Ctrl+S save (also automatic when you leave Margo)
  Ctrl+Shift+S save as
  Ctrl+Z undo    Ctrl+Shift+Z or Ctrl+Y redo (the curved arrows)
  Ctrl+F find (Enter / F3 next, Shift+Enter previous)
  F9 notes (list of comments)    Ctrl+G go to page
  F5 presentation: tap right / left or swipe; Esc or Back leaves
  F1 this reference
""".trim()
