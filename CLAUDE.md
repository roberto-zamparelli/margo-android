# Margo for Android — project brief

## What this is
A native Android version of **Margo**, a PDF reader/annotator for scientific papers.
The desktop version (Python + PySide6 + PyMuPDF) is at
https://github.com/roberto-zamparelli/margo — clone it next to this project
(`../margo-desktop`) and read `margo.py` as the reference for behaviour and,
above all, for the **annotation format**.

Owner: Roberto Zamparelli. He has some programming experience (bash, a little
Python) but has never built an app: explain Android-specific steps briefly, give
exact commands, and ask him to try things on the tablet at each milestone.

Licence: AGPL-3.0-or-later (same as desktop). Credit line in About/README:
"Vibe-coded by Roberto Zamparelli with Claude Opus 5.5".

## Target device
- Honor MagicPad 2 (ROD2-W09), Android 16, MagicOS 10, 3000×1920 screen.
- Magic-Pencil 3 stylus (pressure; side/tap gestures — check what actually reaches
  the app as MotionEvents/KeyEvents; probably no hover). Clip-on keyboard.
- Tested via USB debugging (`adb`). The dev machine is "Mario" (Ubuntu 26.04,
  Android Studio installed).

## Technical choices (decided)
- Native app, Kotlin, Jetpack Compose for the UI (Views only where Compose is awkward,
  e.g. the page canvas if needed). minSdk 29 or higher is fine — it is a personal app.
- PDF engine: **MuPDF** Android/Java bindings (Artifex, `com.artifex.mupdf:fitz`,
  AGPL). It is the same engine as PyMuPDF, so annotations, appearance streams and
  custom keys behave the same as on desktop.
- Open files through the Storage Access Framework (open document, "open with" intent
  for application/pdf). Save incrementally back to the same URI, keep the original
  safe on failure.

## Compatibility requirement (most important)
A PDF annotated on the tablet must open and stay editable in desktop Margo, and
vice versa. Reuse exactly the desktop format:
- Comments: FreeText annotations with a custom appearance stream and a private
  `/MargoData` JSON key (v3: id, rect, text, fs, color, lines, marks, anchor, leader).
- Leaders (arrows from anchored comments): PolyLine annotation with
  `MargoData {"kind":"leader","id":...}`, lighter colour, small arrowhead.
- Marks (highlight/underline/strike/squiggly) and Draw (ink) as standard annotations.
- Comment colours: red (default) 0.78,0,0 · black 0.10,0.10,0.10 · blue 0.05,0.25,0.75.
- Text flow into white space, font shrinking and orthogonal leader routing: port the
  algorithms from margo.py (`text_box`, `write_comment`, occupancy mask, InkMap).
Write a small round-trip test: annotate on Android → open with PyMuPDF on the desktop
and check `MargoData`; and the reverse.

## Milestones (show each one on the tablet before moving on)
1. Repository: `gh repo create roberto-zamparelli/margo-android --public`, AGPL licence,
   README linking to the desktop repo; add a link back in the desktop README.
   Empty Compose app runs on the tablet via adb.
2. Viewer: open a PDF, smooth scrolling over hundreds of pages (render tiles/pages
   lazily, cache bitmaps), pinch zoom, fit width, page indicator, links with back.
3. Pen vs finger: stylus draws/annotates, finger scrolls and zooms (palm rejection by
   tool type). Find out what the Pencil's tap/double-tap delivers and use it to switch
   tools if possible.
4. Draw (ink) and Mark (text highlight etc. from a stylus stroke over text).
5. Comments: tap a spot, type with the keyboard (or on-screen), anchored comments with
   leaders — same look as desktop. Select / move / delete / edit / recolour.
6. Saving (incremental), undo, comments list, search.
7. Polish: toolbar for tablet, dark/presentation mode, About, release APK through
   GitHub Releases (signed APK built by a GitHub Actions workflow).

## Working rules
- Commit after each working step with a clear message; push to GitHub.
- Don't invent features beyond the desktop app without asking.
- Keep the app small and fast; no analytics, no network access.
