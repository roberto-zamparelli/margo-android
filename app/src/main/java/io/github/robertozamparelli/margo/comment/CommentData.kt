// SPDX-License-Identifier: AGPL-3.0-or-later
package io.github.robertozamparelli.margo.comment

import org.json.JSONArray
import org.json.JSONObject

/** Comment colours, as in desktop Margo: red (default), black, blue. */
val COMMENT_COLORS: List<Pair<String, DoubleArray>> = listOf(
    "red" to doubleArrayOf(0.78, 0.0, 0.0),
    "black" to doubleArrayOf(0.10, 0.10, 0.10),
    "blue" to doubleArrayOf(0.05, 0.25, 0.75),
)

fun lighter(rgb: DoubleArray, k: Double) = DoubleArray(3) { rgb[it] + (1.0 - rgb[it]) * k }

/**
 * A Margo comment as stored in the PDF: the FreeText annotation's private /MargoData key,
 * a JSON object (version 3): id, rect, text, fs, color, lines, marks, anchor, leader.
 * Desktop Margo reads and writes the same; [lines] is null for data from old versions
 * (the layout is then recomputed).
 */
class CommentData(
    val id: String,
    val rect: Box,
    val text: String,
    val fs: Double,
    val color: DoubleArray,
    val lines: List<TextLine>?,
    val marks: List<TextLine>,
    val anchor: Pair<Double, Double>?,
    val leader: List<Pair<Double, Double>>?,
) {
    /** Visible area of the comment (desktop: comment_box). */
    fun box(): Box {
        val ls = lines
        val r = if (ls != null) textBox(Layout(fs, ls, marks, emptyList(), emptyList(), emptyMap())) ?: rect else rect
        return Box(r.x0 - 2, r.y0 - 2, r.x1 + 2, r.y1 + 2)
    }

    /** JSON as Python's json.dumps writes it (ASCII only, ", " and ": " separators). */
    fun toJson(): String {
        val sb = StringBuilder("{")
        fun key(k: String) = sb.append(if (sb.length > 1) ", " else "").append(jsonStr(k)).append(": ")
        key("v"); sb.append(3)
        key("id"); sb.append(jsonStr(id))
        key("rect"); sb.append(nums(rect.x0, rect.y0, rect.x1, rect.y1))
        key("text"); sb.append(jsonStr(text))
        key("fs"); sb.append(num(fs))
        key("color"); sb.append(nums(*color))
        key("lines"); sb.append(tlines(lines ?: emptyList()))
        key("marks"); sb.append(tlines(marks))
        if (anchor != null) {
            key("anchor"); sb.append(nums(anchor.first, anchor.second))
        }
        if (leader != null) {
            key("leader"); sb.append(leader.joinToString(", ", "[", "]") { nums(it.first, it.second) })
        }
        return sb.append("}").toString()
    }

    companion object {
        /** Parse /MargoData; null if it is not a comment (e.g. a leader's data) or is broken. */
        fun parse(json: String): CommentData? = try {
            val o = JSONObject(json)
            if (!o.has("rect") || !o.has("text")) null else {
                fun pair(a: JSONArray) = a.getDouble(0) to a.getDouble(1)
                fun tl(a: JSONArray) = (0 until a.length()).map {
                    val l = a.getJSONArray(it); TextLine(l.getDouble(0), l.getDouble(1), l.getString(2))
                }
                val r = o.getJSONArray("rect")
                val c = o.optJSONArray("color")
                CommentData(
                    id = o.optString("id", ""),
                    rect = Box(r.getDouble(0), r.getDouble(1), r.getDouble(2), r.getDouble(3)),
                    text = o.getString("text"),
                    fs = o.optDouble("fs", COMMENT_MAX_FS),
                    color = if (c != null && c.length() >= 3) doubleArrayOf(c.getDouble(0), c.getDouble(1), c.getDouble(2))
                    else COMMENT_COLORS[0].second,
                    lines = o.optJSONArray("lines")?.let(::tl),
                    marks = o.optJSONArray("marks")?.let(::tl) ?: emptyList(),
                    anchor = o.optJSONArray("anchor")?.let(::pair),
                    leader = o.optJSONArray("leader")?.let { a -> (0 until a.length()).map { pair(a.getJSONArray(it)) } },
                )
            }
        } catch (e: Exception) {
            null
        }

        /** The leader's own /MargoData. */
        fun leaderJson(id: String) = "{\"kind\": \"leader\", \"id\": ${jsonStr(id)}}"

        /** If [json] is a leader's data, the id of its comment. */
        fun leaderId(json: String): String? = try {
            val o = JSONObject(json)
            if (o.optString("kind") == "leader") o.optString("id") else null
        } catch (e: Exception) {
            null
        }

        /** Python's repr of a float ("512.0", "88.325"). */
        fun num(d: Double): String {
            if (d == Math.rint(d) && Math.abs(d) < 1e16) return "${d.toLong()}.0"
            return d.toString()
        }

        private fun nums(vararg d: Double) = d.joinToString(", ", "[", "]") { num(it) }

        private fun tlines(l: List<TextLine>) =
            l.joinToString(", ", "[", "]") { "[${num(it.x)}, ${num(it.b)}, ${jsonStr(it.text)}]" }

        /** A JSON string with everything outside ASCII escaped (json.dumps' ensure_ascii). */
        fun jsonStr(s: String): String {
            val sb = StringBuilder("\"")
            for (ch in s) {
                when {
                    ch == '"' -> sb.append("\\\"")
                    ch == '\\' -> sb.append("\\\\")
                    ch == '\n' -> sb.append("\\n")
                    ch == '\r' -> sb.append("\\r")
                    ch == '\t' -> sb.append("\\t")
                    ch == '\b' -> sb.append("\\b")
                    ch == '\u000c' -> sb.append("\\f")
                    ch.code < 0x20 || ch.code > 0x7f -> sb.append(String.format("\\u%04x", ch.code))
                    else -> sb.append(ch)
                }
            }
            return sb.append('"').toString()
        }
    }
}
