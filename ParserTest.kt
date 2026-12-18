package com.autoclick.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ParserTest {

    @Test
    fun parsesBasicCommands() {
        val r = Parser.parse("tap 540 1200\nwait 500\nswipe 1 2 3 4 400\nhold 5 6 700")
        assertTrue(r.errors.toString(), r.ok)
        assertEquals(4, r.commands.size)
        assertEquals(Command.Tap(1, 540, 1200), r.commands[0])
        assertEquals(Command.Wait(2, 500L, 500L), r.commands[1])
        assertEquals(Command.Swipe(3, 1, 2, 3, 4, 400), r.commands[2])
        assertEquals(Command.Hold(4, 5, 6, 700), r.commands[3])
    }

    @Test
    fun waitRange() {
        val r = Parser.parse("wait 300..700")
        assertTrue(r.errors.toString(), r.ok)
        assertEquals(Command.Wait(1, 300L, 700L), r.commands[0])
    }

    @Test
    fun commentsAndBlankLinesAreIgnored() {
        val r = Parser.parse("# header\n\n  tap 1 2   # trailing\n")
        assertTrue(r.errors.toString(), r.ok)
        assertEquals(listOf<Command>(Command.Tap(3, 1, 2)), r.commands)
    }

    @Test
    fun nestedRepeat() {
        val r = Parser.parse("repeat 2\n  repeat forever\n    tap 1 2\n  end\nend")
        assertTrue(r.errors.toString(), r.ok)
        val outer = r.commands[0] as Command.Repeat
        assertEquals(2, outer.count)
        val inner = outer.body[0] as Command.Repeat
        assertEquals(-1, inner.count)
        assertEquals(1, inner.body.size)
    }

    @Test
    fun arcCommand() {
        val r = Parser.parse("arc 300 1500 700 500 bend 40 600")
        assertTrue(r.errors.toString(), r.ok)
        assertEquals(Command.Arc(1, 300, 1500, 700, 500, 40, 600), r.commands[0])
    }

    @Test
    fun bezierCommand() {
        val r = Parser.parse("bezier 300 1500 900 1000 300 500 700")
        assertTrue(r.errors.toString(), r.ok)
        assertEquals(Command.Bezier(1, 300, 1500, 900, 1000, 300, 500, 700), r.commands[0])
    }

    @Test
    fun pathBlock() {
        val r = Parser.parse("path 600\n  1 2\n  3 4\nend")
        assertTrue(r.errors.toString(), r.ok)
        assertEquals(
            Command.Path(1, listOf(Point(1f, 2f), Point(3f, 4f)), 600),
            r.commands[0]
        )
    }

    @Test
    fun multiBlock() {
        val r = Parser.parse("multi 500\n  finger 1 2 3 4\n  finger 5 6 7 8\nend")
        assertTrue(r.errors.toString(), r.ok)
        val m = r.commands[0] as Command.Multi
        assertEquals(500, m.durationMs)
        assertEquals(2, m.fingers.size)
    }

    @Test
    fun reportsErrorsWithLineNumbers() {
        val r = Parser.parse("tap 1 2\nfoo 3\ntap x y\n# fine")
        assertEquals(listOf(2, 3), r.errors.map { it.line })
    }

    @Test
    fun unclosedBlockIsReportedAtItsOpeningLine() {
        val r = Parser.parse("repeat 3\n  tap 1 2")
        assertEquals(listOf(1), r.errors.map { it.line })
    }

    @Test
    fun emptyRepeatIsAnError() {
        val r = Parser.parse("repeat 3\nend")
        assertEquals(listOf(1), r.errors.map { it.line })
    }

    @Test
    fun strayEndIsAnError() {
        val r = Parser.parse("tap 1 2\nend")
        assertEquals(listOf(2), r.errors.map { it.line })
    }

    @Test
    fun badRangeIsAnError() {
        val r = Parser.parse("wait 700..300")
        assertEquals(listOf(1), r.errors.map { it.line })
    }
}
