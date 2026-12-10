// SPDX-License-Identifier: AGPL-3.0-or-later
package io.github.robertozamparelli.margo.ui

/** The pen tools, as in desktop Margo. VIEW = no tool: the pen moves the page like a finger. */
enum class Tool(val label: String, val hint: String) {
    VIEW("View", ""),
    SELECT(
        "Select",
        "Drag over text with the pen to select it.",
    ),
    COMMENT(
        "Comment",
        "Drag a rectangle with the pen and type · tap a word first for an arrow · " +
            "tap a comment to select / move / delete it",
    ),
    MARK("Mark", "Drag the pen over the text to mark it · H U X W change the style"),
    DRAW("Draw", "Draw with the pen · fingers still scroll and zoom"),
}

enum class MarkStyle(val label: String, val key: Char) {
    HIGHLIGHT("Highlight", 'H'),
    UNDERLINE("Underline", 'U'),
    STRIKEOUT("Strike out", 'X'),
    SQUIGGLY("Wavy underline", 'W'),
}
