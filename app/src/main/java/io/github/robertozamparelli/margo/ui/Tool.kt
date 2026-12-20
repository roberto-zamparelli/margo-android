// SPDX-License-Identifier: AGPL-3.0-or-later
package io.github.robertozamparelli.margo.ui

/** The pen tools, as in desktop Margo. VIEW = no tool: the pen moves the page like a finger. */
enum class Tool(val label: String, val hint: String) {
    VIEW("View", ""),
    SELECT(
        "Select",
        "Drag over text with the pen to select it · Rectangle: only the text inside it (table columns)",
    ),
    COMMENT(
        "Comment",
        "Drag a rectangle with the pen and type · tap a word first for an arrow · " +
            "tap a comment to select / move / delete it · long press on empty space: Mark",
    ),
    MARK("Mark", "Stroke over the text with the pen, letter by letter · long press on empty space: Comment"),
    DRAW("Draw", "Draw with the pen; hold it still for half a second to make the line straight · long press: next colour"),
}

/** CLEAR is not a mark: it takes the marks away from the letters stroked over. */
enum class MarkStyle(val label: String, val key: Char) {
    HIGHLIGHT("Highlight", 'H'),
    UNDERLINE("Underline", 'U'),
    STRIKEOUT("Strike out", 'X'),
    SQUIGGLY("Wavy", 'W'),
    CLEAR("Clear", 'E'), // E in the Draw tool is the eraser
}

const val ERASE_HINT = "Stroke across drawings with the pen, or tap one, to remove them · long press: back to Pen"
