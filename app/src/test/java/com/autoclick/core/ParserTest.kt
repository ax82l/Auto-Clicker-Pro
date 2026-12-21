package com.autoclick.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ParserTest {

    private fun lit(v: Int) = Num.Lit(v)
    private fun v(name: String) = Num.Var(name)
    private fun lines(src: String) = Parser.parse(src).errors.map { it.line }

    @Test
    fun basicCommands() {
        val r = Parser.parse("tap 540 1200\nwait 500\nswipe 1 2 3 4 400\nhold 5 6 700\ntap 1 2 90")
        assertTrue(r.errors.toString(), r.ok)
        assertEquals(Command.Tap(1, lit(540), lit(1200)), r.commands[0])
        assertEquals(Command.Wait(2, lit(500), lit(500)), r.commands[1])
        assertEquals(Command.Swipe(3, lit(1), lit(2), lit(3), lit(4), lit(400)), r.commands[2])
        assertEquals(Command.Hold(4, lit(5), lit(6), lit(700)), r.commands[3])
        assertEquals(Command.Tap(5, lit(1), lit(2), lit(90)), r.commands[4])
    }

    @Test
    fun commentsColorsAndQuotes() {
        val src = "if pixel 5 5 #FF0000 # red?\n  tap 1 1 # go\nend\n#FF0000 comment\ntext \"item #5 here\""
        val r = Parser.parse(src)
        assertTrue(r.errors.toString(), r.ok)
        assertEquals(Condition.Pixel(lit(5), lit(5), 0xFF0000, 0), (r.commands[0] as Command.If).cond)
        assertEquals(Command.Type(5, "item #5 here"), r.commands[1])
    }

    @Test
    fun expressionsAndVariables() {
        val r = Parser.parse("set n 5\nset m = \$n * 2 + 10\ntap (\$n + 1) \$m\nsub n 1\nmod n 3\nwait \$a..\$b")
        assertTrue(r.errors.toString(), r.ok)
        assertEquals(Command.SetVar(1, "n", lit(5)), r.commands[0])
        val expr = Num.Bin('+', Num.Bin('*', v("n"), lit(2)), lit(10))
        assertEquals(Command.SetVar(2, "m", expr), r.commands[1])
        assertEquals(Command.Tap(3, Num.Bin('+', v("n"), lit(1)), v("m")), r.commands[2])
        assertEquals(Command.ArithVar(4, "n", '-', lit(1)), r.commands[3])
        assertEquals(Command.ArithVar(5, "n", '%', lit(3)), r.commands[4])
        assertEquals(Command.Wait(6, v("a"), v("b")), r.commands[5])
    }

    @Test
    fun functionsLoopsAndIncludes() {
        val r = Parser.parse(
            "include lib\ndef pair x y\n  tap \$x \$y\nend\ncall pair 1 2\n" +
                "repeat 2\n  if \$i > 1\n    break\n  else\n    continue\n  end\nend"
        )
        assertTrue(r.errors.toString(), r.ok)
        assertEquals(Command.Include(1, "lib"), r.commands[0])
        assertEquals(Command.Def(2, "pair", listOf("x", "y"), listOf(Command.Tap(3, v("x"), v("y")))), r.commands[1])
        assertEquals(Command.Call(5, "pair", listOf(lit(1), lit(2))), r.commands[2])
    }

    @Test
    fun multiTakesAnyGesture() {
        val r = Parser.parse(
            "multi\n  arc 300 1500 700 500 bend 40 600\n  bezier 300 1500 900 1000 300 500 700\n" +
                "  path 400\n    1 2\n    3 4\n  end\n  circle 5 5 9 300\nend"
        )
        assertTrue(r.errors.toString(), r.ok)
        val m = r.commands[0] as Command.Multi
        assertEquals(null, m.durationMs)
        assertEquals(4, m.body.size)
        assertTrue(m.body[2] is Command.Path)
    }

    @Test
    fun fingerLinesNeedAMultiDuration() {
        assertEquals(listOf(1), lines("multi\n  finger 1 2 3 4\nend"))
        assertTrue(Parser.parse("multi 500\n  finger 1 2 3 4\nend").ok)
        assertEquals(listOf(1), lines("finger 1 2 3 4"))
    }

    @Test
    fun newGestureCommands() {
        val r = Parser.parse(
            "circle 1 2 3 400\nrect 1 2 3 4 500\npinch 1 2 3 4 500\npinch 1 2 3 4 500 45\n" +
                "rotate 1 2 3 0 90 600\nwrite \"Hi there\" 10 20 100 2000\nread score 1 2 3 4"
        )
        assertTrue(r.errors.toString(), r.ok)
        assertEquals(null, (r.commands[2] as Command.Pinch).angle)
        assertEquals(lit(45), (r.commands[3] as Command.Pinch).angle)
        assertEquals("Hi there", (r.commands[5] as Command.Write).text)
        assertEquals("score", (r.commands[6] as Command.ReadNum).name)
    }

    @Test
    fun keysAndText() {
        val r = Parser.parse("key back\nkey 66\ntext hello")
        assertTrue(r.errors.toString(), r.ok)
        assertEquals(Command.Key(1, 4, "back"), r.commands[0])
        assertEquals(Command.Key(2, 66, "66"), r.commands[1])
        assertEquals(listOf(1), lines("key nonsense"))
    }

    @Test
    fun findConditions() {
        val r = Parser.parse(
            "if find coin.png sim 80 area 0 0 100 200\n  tap 1 1\nend\n" +
                "while not findcolor #00FF00 tol 5\n  wait 10\nend"
        )
        assertTrue(r.errors.toString(), r.ok)
        val c1 = (r.commands[0] as Command.If).cond as Condition.FindImage
        assertEquals("coin.png", c1.name)
        assertEquals(lit(80), c1.sim)
        assertEquals(listOf(lit(0), lit(0), lit(100), lit(200)), c1.area)
        val c2 = ((r.commands[1] as Command.While).cond as Condition.Not).inner as Condition.FindColor
        assertEquals(0x00FF00, c2.rgb)
        assertEquals(lit(5), c2.tol)
        assertEquals(listOf(1), lines("if find a.png sim 150\n  tap 1 1\nend").take(1))
    }

    @Test
    fun errorsCarryLineNumbers() {
        assertEquals(listOf(2, 3), lines("tap 1 2\nfoo 3\ntap x y\n# fine"))
        assertEquals(listOf(1), lines("repeat 3\n  tap 1 2"))
        assertEquals(listOf(1), lines("repeat 3\nend"))
        assertEquals(listOf(2), lines("tap 1 2\nend"))
        assertEquals(listOf(2), lines("tap 1 2\nelse"))
        assertEquals(listOf(1), lines("set 1x 5"))
        assertEquals(listOf(1), lines("wait 700..300"))
        assertEquals(listOf(1), lines("tap 5 6 0"))
        assertEquals(listOf(1), lines("break"))
        assertEquals(listOf(2), lines("repeat 2\n  def f\n    tap 1 1\n  end\nend").take(1))
        assertEquals(listOf(2), lines("multi\n  wait 5\nend").take(1))
    }
}
