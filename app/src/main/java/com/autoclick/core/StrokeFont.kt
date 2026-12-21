package com.autoclick.core

/**
 * A tiny single-line font: every glyph is a few strokes on a 4 x 6 grid (x to the right,
 * y down). Letters are drawn as capitals. Used by the 'write' command.
 */
object StrokeFont {

    private fun g(spec: String): List<List<Pair<Float, Float>>> =
        spec.split(';').map { stroke ->
            stroke.trim().split(' ').filter { it.isNotEmpty() }.map { p ->
                val xy = p.split(',')
                xy[0].toFloat() to xy[1].toFloat()
            }
        }

    private val GLYPHS: Map<Char, List<List<Pair<Float, Float>>>> = mapOf(
        'A' to g("0,6 2,0 4,6;1,3 3,3"),
        'B' to g("0,6 0,0 3,0 4,1 4,2 3,3 0,3;3,3 4,4 4,5 3,6 0,6"),
        'C' to g("4,1 3,0 1,0 0,1 0,5 1,6 3,6 4,5"),
        'D' to g("0,0 0,6 2,6 4,4 4,2 2,0 0,0"),
        'E' to g("4,0 0,0 0,6 4,6;0,3 3,3"),
        'F' to g("4,0 0,0 0,6;0,3 3,3"),
        'G' to g("4,1 3,0 1,0 0,1 0,5 1,6 3,6 4,5 4,3 2,3"),
        'H' to g("0,0 0,6;4,0 4,6;0,3 4,3"),
        'I' to g("1,0 3,0;2,0 2,6;1,6 3,6"),
        'J' to g("4,0 4,5 3,6 1,6 0,5"),
        'K' to g("0,0 0,6;4,0 0,3 4,6"),
        'L' to g("0,0 0,6 4,6"),
        'M' to g("0,6 0,0 2,3 4,0 4,6"),
        'N' to g("0,6 0,0 4,6 4,0"),
        'O' to g("1,0 3,0 4,1 4,5 3,6 1,6 0,5 0,1 1,0"),
        'P' to g("0,6 0,0 3,0 4,1 4,2 3,3 0,3"),
        'Q' to g("1,0 3,0 4,1 4,5 3,6 1,6 0,5 0,1 1,0;2,4 4,6"),
        'R' to g("0,6 0,0 3,0 4,1 4,2 3,3 0,3;2,3 4,6"),
        'S' to g("4,1 3,0 1,0 0,1 0,2 1,3 3,3 4,4 4,5 3,6 1,6 0,5"),
        'T' to g("0,0 4,0;2,0 2,6"),
        'U' to g("0,0 0,5 1,6 3,6 4,5 4,0"),
        'V' to g("0,0 2,6 4,0"),
        'W' to g("0,0 1,6 2,3 3,6 4,0"),
        'X' to g("0,0 4,6;4,0 0,6"),
        'Y' to g("0,0 2,3 4,0;2,3 2,6"),
        'Z' to g("0,0 4,0 0,6 4,6"),
        '0' to g("1,0 3,0 4,1 4,5 3,6 1,6 0,5 0,1 1,0"),
        '1' to g("1,1 2,0 2,6;1,6 3,6"),
        '2' to g("0,1 1,0 3,0 4,1 4,2 0,6 4,6"),
        '3' to g("0,0 4,0 2,2 3,3 4,4 4,5 3,6 1,6 0,5"),
        '4' to g("3,6 3,0 0,4 4,4"),
        '5' to g("4,0 0,0 0,3 3,3 4,4 4,5 3,6 1,6 0,5"),
        '6' to g("4,1 3,0 1,0 0,1 0,5 1,6 3,6 4,5 4,4 3,3 0,3"),
        '7' to g("0,0 4,0 1,6"),
        '8' to g("1,3 0,2 0,1 1,0 3,0 4,1 4,2 3,3 1,3 0,4 0,5 1,6 3,6 4,5 4,4 3,3"),
        '9' to g("4,3 1,3 0,2 0,1 1,0 3,0 4,1 4,5 3,6 1,6 0,5"),
        '.' to g("2,5.6 2,6"),
        ',' to g("2,5 1,7"),
        '!' to g("2,0 2,4;2,5.6 2,6"),
        '?' to g("0,1 1,0 3,0 4,1 4,2 2,3 2,4;2,5.6 2,6"),
        '-' to g("1,3 3,3"),
        '+' to g("2,1 2,5;0,3 4,3"),
        '=' to g("0,2 4,2;0,4 4,4"),
        ':' to g("2,1.6 2,2;2,4.6 2,5"),
        '/' to g("0,6 4,0")
    )

    fun supported(ch: Char): Boolean = ch == ' ' || GLYPHS.containsKey(ch.uppercaseChar())

    /**
     * Strokes for [text] with its top-left corner at (x, y). [height] is the letter height in
     * pixels; a letter is two thirds as wide and the advance is one letter height.
     */
    fun layout(text: String, x: Int, y: Int, height: Int): List<List<Point>> {
        val s = height / 6f
        val out = ArrayList<List<Point>>()
        var cursor = x.toFloat()
        for (ch in text) {
            val glyph = GLYPHS[ch.uppercaseChar()]
            if (glyph != null) {
                for (stroke in glyph) {
                    out.add(stroke.map { (gx, gy) -> Point(cursor + gx * s, y + gy * s) })
                }
            }
            cursor += 6f * s
        }
        return out
    }
}
