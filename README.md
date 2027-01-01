# Margo for Android

**A PDF reader and annotator for scientific papers — Android version.**

This is the Android (tablet) companion of [Margo](https://github.com/roberto-zamparelli/margo),
the desktop PDF reader/annotator. The goal is that a PDF annotated on the tablet opens and
stays editable in desktop Margo, and vice versa: comments written into the white space of
the page, anchored comments with leader arrows, marks and freehand drawing, all stored as
standard PDF annotations in the same format as the desktop app.

## What it does

- Smooth scrolling over hundreds of pages, pinch zoom, fit width, links with back/forward.
- **Pen and finger:** the stylus annotates, the finger scrolls and zooms (palm rejection).
- **Comments** typed with the keyboard into the white space of the page, shrinking the font
  if needed; **anchored comments** with an arrow to a word; select, move, edit, recolour
  (red, black, blue), delete.
- **Marks** (highlight, underline, strike out, wavy underline) letter by letter, and **drawing**
  (hold the pen still to make a straight line), with an eraser for each.
- **Select** text with the pen, in reading order (also across pages: the document scrolls
  when the pen nears the edge of the screen) or by **rectangle** (table columns, copied with
  tabs between cells); copy it, search for it or mark it.
- **Several documents** open at once (tap the title to switch, Ctrl+Tab, Ctrl+W), each
  reopening where you left it; **recent files** on the start screen and in the menu.
- **Saving** into the same file, incrementally, also automatically when you leave the app
  (local files and Google Drive); Save as; **undo** and **redo** (the curved
  arrows), also after saving.
- **Find** (Ctrl+F), **Notes** (the list of comments, F9), **presentation** (F5),
  **dark mode**, quick reference (F1).
- Keyboard shortcuts as on the desktop when a keyboard is attached; a long press of the pen
  on empty space switches Comment / Mark (the desktop's right-click).
- **Pen button** (S Pen and other pens with a side button): hold it while drawing to erase,
  while marking to clear marks; a press beside the text switches Comment / Mark.
- No network access, no analytics.

## Installing

Download `Margo-<version>.apk` from the
[Releases](https://github.com/roberto-zamparelli/margo-android/releases) page on the tablet
and open it; Android asks once to allow installing apps from the browser or file manager.
Requires Android 10 or later on a 64-bit ARM device.

For the computer, download desktop Margo (Linux, macOS, Windows) from its
[latest release](https://github.com/roberto-zamparelli/margo/releases/latest).

Tested on a Honor MagicPad 2 with the Magic-Pencil 3 and on a Samsung Galaxy Tab S6 Lite
with the S Pen. It should work on any Android 10+ tablet with an active pen (USI and
similar); reports from other devices are welcome in the
[Issues](https://github.com/roberto-zamparelli/margo-android/issues).

## Building

Requirements: Android Studio (or the Android SDK plus a JDK 17+ with a compiler).

```sh
./gradlew assembleDebug          # builds app/build/outputs/apk/debug/app-debug.apk
./gradlew installDebug           # installs it on a device connected with USB debugging
```

Release APKs are built and signed by the GitHub Actions workflow
`.github/workflows/release.yml` when a release is published.

If the system Java is only a runtime, use the JDK bundled with Android Studio:
`JAVA_HOME=/opt/android-studio/jbr ./gradlew assembleDebug`.

## License and credits

Margo for Android is free software, released under the **GNU Affero General Public License,
version 3 or later** (see `LICENSE`). PDF rendering and annotation use
[MuPDF](https://mupdf.com/) by Artifex (AGPL).

Vibe-coded by Roberto Zamparelli with Claude Opus 5.5.
