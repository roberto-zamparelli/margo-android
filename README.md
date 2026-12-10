# Margo for Android

**A PDF reader and annotator for scientific papers — Android version.**

This is the Android (tablet) companion of [Margo](https://github.com/roberto-zamparelli/margo),
the desktop PDF reader/annotator. The goal is that a PDF annotated on the tablet opens and
stays editable in desktop Margo, and vice versa: comments written into the white space of
the page, anchored comments with leader arrows, marks and freehand drawing, all stored as
standard PDF annotations in the same format as the desktop app.

**Status:** early development. Milestone 2 (viewer: open, smooth scrolling, pinch zoom,
fit width, page indicator, links with back/forward) is done; annotating is not there yet.

## Building

Requirements: Android Studio (or the Android SDK plus a JDK 17+ with a compiler).

```sh
./gradlew assembleDebug          # builds app/build/outputs/apk/debug/app-debug.apk
./gradlew installDebug           # installs it on a device connected with USB debugging
```

If the system Java is only a runtime, use the JDK bundled with Android Studio:
`JAVA_HOME=/opt/android-studio/jbr ./gradlew assembleDebug`.

## License and credits

Margo for Android is free software, released under the **GNU Affero General Public License,
version 3 or later** (see `LICENSE`). PDF rendering and annotation will use
[MuPDF](https://mupdf.com/) by Artifex (AGPL).

Vibe-coded by Roberto Zamparelli with Claude Opus 5.5.
