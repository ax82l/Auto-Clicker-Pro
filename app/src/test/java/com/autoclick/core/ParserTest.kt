package com.autoclick.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ParserTest {

    private fun lit(v: Int) = Num.Lit(v)
    private fun v(name: String) = Num.Var(name)

    @Test
    fun parsesBasicCommands() {
        val r = Parser.parse("tap 540 1200\nwait 500\nswipe 1 2 3 4 400\nhold 5 6 700")
        assertTrue(r.errors.toString(), r.ok)
        assertEquals(4, r.commands.size)
        assertEquals(Command.Tap(1, lit(540), lit(1200)), r.commands[0])
        assertEquals(Command.Wait(2, lit(500), lit(500)), r.commands[1])
        assertEquals(Command.Swipe(3, lit(1), lit(2), lit(3), lit(4), lit(400)), r.commands[2])
        assertEquals(Command.Hold(4, lit(5), lit(6), lit(700)), r.commands[3])
    }

    @Test
    fun waitRange() {
        val r = Parser.parse("wait 300..700")
        assertTrue(r.errors.toString(), r.ok)
        assertEquals(Command.Wait(1, lit(300), lit(700)), r.commands[0])
    }

    @Test
    fun commentsAndBlankLinesAreIgnored() {
        val r = Parser.parse("# header\n\n  tap 1 2   # trailing\n")
        assertTrue(r.errors.toString(), r.ok)
        assertEquals(listOf<Command>(Command.Tap(3, lit(1), lit(2))), r.commands)
    }

    @Test
    fun nestedRepeat() {
        val r = Parser.parse("repeat 2\n  repeat forever\n    tap 1 2\n  end\nend")
        assertTrue(r.errors.toString(), r.ok)
        val outer = r.commands[0] as Command.Repeat
        assertEquals(lit(2), outer.count)
        val inner = outer.body[0] as Command.Repeat
        assertEquals(lit(-1), inner.count)
        assertEquals(1, inner.body.size)
    }

    @Test
    fun arcCommand() {
        val r = Parser.parse("arc 300 1500 700 500 bend 40 600")
        assertTrue(r.errors.toString(), r.ok)
        assertEquals(
            Command.Arc(1, lit(300), lit(1500), lit(700), lit(500), lit(40), lit(600)),
            r.commands[0]
        )
    }

    @Test
    fun bezierCommand() {
        val r = Parser.parse("bezier 300 1500 900 1000 300 500 700")
        assertTrue(r.errors.toString(), r.ok)
        assertEquals(
            Command.Bezier(1, lit(300), lit(1500), lit(900), lit(1000), lit(300), lit(500), lit(700)),
            r.commands[0]
        )
    }

    @Test
    fun pathBlock() {
        val r = Parser.parse("path 600\n  1 2\n  3 4\nend")
        assertTrue(r.errors.toString(), r.ok)
        assertEquals(
            Command.Path(1, listOf(Point(1f, 2f), Point(3f, 4f)), lit(600)),
            r.commands[0]
        )
    }

    @Test
    fun multiBlock() {
        val r = Parser.parse("multi 500\n  finger 1 2 3 4\n  finger 5 6 7 8\nend")
        assertTrue(r.errors.toString(), r.ok)
        val m = r.commands[0] as Command.Multi
        assertEquals(lit(500), m.durationMs)
        assertEquals(2, m.fingers.size)
    }

    @Test
    fun variablesInArguments() {
        val r = Parser.parse("set n 5\nadd n -1\ntap \$n 2\nwait \$a..\$b")
        assertTrue(r.errors.toString(), r.ok)
        assertEquals(Command.SetVar(1, "n", lit(5)), r.commands[0])
        assertEquals(Command.AddVar(2, "n", lit(-1)), r.commands[1])
        assertEquals(Command.Tap(3, v("n"), lit(2)), r.commands[2])
        assertEquals(Command.Wait(4, v("a"), v("b")), r.commands[3])
    }

    @Test
    fun randomCommand() {
        val r = Parser.parse("random n 1 10")
        assertTrue(r.errors.toString(), r.ok)
        assertEquals(Command.RandomVar(1, "n", lit(1), lit(10)), r.commands[0])
    }

    @Test
    fun ifElse() {
        val r = Parser.parse("if \$n >= 2\n  tap 1 2\nelse\n  tap 3 4\nend")
        assertTrue(r.errors.toString(), r.ok)
        val c = r.commands[0] as Command.If
        assertEquals(Condition.Compare(v("n"), ">=", lit(2)), c.cond)
        assertEquals(listOf<Command>(Command.Tap(2, lit(1), lit(2))), c.thenBody)
        assertEquals(listOf<Command>(Command.Tap(4, lit(3), lit(4))), c.elseBody)
    }

    @Test
    fun whileWithPixelCondition() {
        val r = Parser.parse("while not pixel 5 6 #00ff00 tol 8\n  wait 50\nend")
        assertTrue(r.errors.toString(), r.ok)
        val c = r.commands[0] as Command.While
        assertEquals(
            Condition.Not(Condition.Pixel(lit(5), lit(6), 0x00FF00, 8)),
            c.cond
        )
        assertEquals(1, c.body.size)
    }

    @Test
    fun colorIsNotACommentButTrailingCommentIs() {
        val r = Parser.parse("if pixel 5 5 #FF0000 # is it red?\n  tap 1 1 # go\nend\n#FF0000 whole line comment")
        assertTrue(r.errors.toString(), r.ok)
        val c = r.commands[0] as Command.If
        assertEquals(Condition.Pixel(lit(5), lit(5), 0xFF0000, 0), c.cond)
        assertEquals(1, c.thenBody.size)
        assertEquals(1, r.commands.size)
    }

    @Test
    fun stopCommand() {
        val r = Parser.parse("stop")
        assertTrue(r.errors.toString(), r.ok)
        assertEquals(Command.Stop(1), r.commands[0])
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
    fun elseWithoutIfIsAnError() {
        val r = Parser.parse("tap 1 2\nelse")
        assertEquals(listOf(2), r.errors.map { it.line })
    }

    @Test
    fun badVariableNameIsAnError() {
        val r = Parser.parse("set 1x 5")
        assertEquals(listOf(1), r.errors.map { it.line })
    }

    @Test
    fun badConditionIsAnError() {
        val r = Parser.parse("if \$a === 3\n  tap 1 1\nend")
        assertEquals(1, r.errors.first().line)
    }

    @Test
    fun badRangeIsAnError() {
        val r = Parser.parse("wait 700..300")
        assertEquals(listOf(1), r.errors.map { it.line })
    }
}
