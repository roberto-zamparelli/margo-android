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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.lifecycleScope
import io.github.robertozamparelli.margo.debug.InputLog
import io.github.robertozamparelli.margo.pdf.PdfDocument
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

    private lateinit var pdfView: PdfView

    private val backCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = pdfView.back()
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
        setContent { MaterialTheme { Screen() } }
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_VIEW) intent.data?.let { open(it) }
    }

    private fun open(uri: Uri) {
        loading = true
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { PdfDocument.open(this@MainActivity, uri) } }
            loading = false
            result.onSuccess { d ->
                val old = pdf
                pdf = d
                page = 0
                pdfView.setDocument(d)
                old?.close()
            }.onFailure { e ->
                toast("Cannot open the PDF: ${e.message ?: e.javaClass.simpleName}")
            }
        }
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
        return super.dispatchKeyEvent(event)
    }

    /** As on the desktop: choosing the active tool again goes back to plain viewing. */
    private fun selectTool(t: Tool, toggle: Boolean = true) {
        tool = if (toggle && t == tool) Tool.VIEW else t
        pdfView.tool = tool
    }

    // Keys the page view did not use: the desktop's tool shortcuts.
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (pdf != null && !event.isCtrlPressed && !event.isAltPressed && !event.isMetaPressed) {
            when (keyCode) {
                KeyEvent.KEYCODE_S -> selectTool(Tool.SELECT, toggle = false)
                KeyEvent.KEYCODE_C -> selectTool(Tool.COMMENT, toggle = false)
                KeyEvent.KEYCODE_D -> selectTool(Tool.DRAW, toggle = false)
                KeyEvent.KEYCODE_V, KeyEvent.KEYCODE_ESCAPE -> selectTool(Tool.VIEW, toggle = false)
                else -> {
                    val style = MarkStyle.entries.firstOrNull { KeyEvent.keyCodeFromString("KEYCODE_${it.key}") == keyCode }
                        ?: return super.onKeyDown(keyCode, event)
                    markStyle = style
                    selectTool(Tool.MARK, toggle = false)
                }
            }
            return true
        }
        if (pdf != null && event.isCtrlPressed && keyCode == KeyEvent.KEYCODE_G) {
            askPage = true
            return true
        }
        if (event.isCtrlPressed && keyCode == KeyEvent.KEYCODE_O) {
            openDocument.launch(arrayOf("application/pdf"))
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    override fun onDestroy() {
        super.onDestroy()
        pdfView.setDocument(null)
        pdf?.close()
    }

    @Composable
    private fun Screen() {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
                Toolbar()
                if (pdf != null && tool != Tool.VIEW) HintRow()
                Box(Modifier.weight(1f).fillMaxWidth()) {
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
                        }
                    }
                    if (loading) CircularProgressIndicator(Modifier.align(Alignment.Center))
                }
            }
            if (askPage) GoToPageDialog()
        }
    }

    @Composable
    private fun Toolbar() {
        val d = pdf
        Row(
            Modifier.fillMaxWidth().height(48.dp).background(MaterialTheme.colorScheme.surfaceVariant)
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = { openDocument.launch(arrayOf("application/pdf")) }) { Text("Open") }
            IconButton(onClick = { pdfView.back() }, enabled = canBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
            }
            IconButton(onClick = { pdfView.forward() }, enabled = canForward) {
                Icon(Icons.AutoMirrored.Filled.ArrowForward, contentDescription = "Forward")
            }
            Spacer(Modifier.width(8.dp))
            Text(
                d?.name ?: "",
                Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.titleSmall,
            )
            if (d != null) {
                for (t in listOf(Tool.SELECT, Tool.COMMENT, Tool.MARK, Tool.DRAW)) {
                    val on = t == tool
                    TextButton(
                        onClick = { selectTool(t) },
                        colors = if (on) ButtonDefaults.textButtonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                        ) else ButtonDefaults.textButtonColors(),
                    ) { Text(t.label) }
                }
                Spacer(Modifier.width(16.dp))
                TextButton(onClick = { askPage = true }) { Text("${page + 1} / ${d.pageCount}") }
                TextButton(onClick = { pdfView.fitWidth() }) { Text("Fit width") }
            }
        }
    }

    /** Second row, as on the desktop: what the active tool does. */
    @Composable
    private fun HintRow() {
        val pending = when (tool) {
            Tool.DRAW -> "  (test only: strokes are not saved yet)"
            Tool.VIEW -> ""
            else -> "  (not available yet)"
        }
        val text = if (tool == Tool.MARK) "${markStyle.label}: ${tool.hint}" else tool.hint
        Text(
            text + pending,
            Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant)
                .padding(horizontal = 16.dp, vertical = 4.dp),
            style = MaterialTheme.typography.bodySmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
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
