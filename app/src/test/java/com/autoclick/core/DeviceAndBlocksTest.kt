package com.autoclick.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EvdevTest {

    private val sample = """
        add device 1: /dev/input/event3
          name:     "fts_ts"
          events:
            KEY (0001): 014a
            ABS (0003): 002f  : value 0, min 0, max 9, fuzz 0, flat 0, resolution 0
                        0030  : value 0, min 0, max 255, fuzz 0, flat 0, resolution 0
                        0035  : value 0, min 0, max 1079, fuzz 0, flat 0, resolution 0
                        0036  : value 0, min 0, max 2399, fuzz 0, flat 0, resolution 0
                        0039  : value 0, min 0, max 65535, fuzz 0, flat 0, resolution 0
          input props:
            INPUT_PROP_DIRECT
        add device 2: /dev/input/event0
          name:     "gpio-keys"
          events:
            KEY (0001): 0074
    """.trimIndent()

    @Test
    fun findsTheTouchscreenInGeteventOutput() {
        val devices = Evdev.parseDevices(sample)
        assertEquals(1, devices.size)
        val d = Evdev.pickTouchscreen(devices)
        assertNotNull(d)
        d!!
        assertEquals("/dev/input/event3", d.path)
        assertEquals("fts_ts", d.name)
        assertEquals(1079, d.maxX)
        assertEquals(2399, d.maxY)
        assertEquals(9, d.maxSlot)
        assertEquals(255, d.maxTouchMajor)
        assertEquals(0, d.maxPressure)
        assertTrue(d.direct)
    }

    @Test
    fun encodes64BitEvents() {
        val bytes = Evdev.encode(listOf(Ev(Evdev.EV_ABS, Evdev.ABS_MT_POSITION_X, 100)), true)
        assertEquals(24, bytes.size)
        assertEquals(3, bytes[16].toInt())
        assertEquals(0, bytes[17].toInt())
        assertEquals(0x35, bytes[18].toInt())
        assertEquals(100, bytes[20].toInt())
    }

    @Test
    fun encodes32BitEvents() {
        val bytes = Evdev.encode(listOf(Ev(Evdev.EV_SYN, 0, 0), Ev(Evdev.EV_KEY, Evdev.BTN_TOUCH, 1)), false)
        assertEquals(32, bytes.size)
        assertEquals(1, bytes[16 + 8].toInt())
        assertEquals(1, bytes[16 + 12].toInt())
    }

    @Test
    fun trackingIdMinusOneIsAllOnes() {
        val bytes = Evdev.encode(listOf(Ev(Evdev.EV_ABS, Evdev.ABS_MT_TRACKING_ID, -1)), true)
        for (i in 20..23) assertEquals(-1, bytes[i].toInt())
    }

    private val dev = TouchDevice("/dev/input/event3", "t", 1079, 2399, 9, 0, 0, true)

    @Test
    fun mapsPortraitCorners() {
        val s = ScreenInfo(1080, 2400, 0)
        assertEquals(0 to 0, Evdev.toRaw(0f, 0f, s, dev))
        assertEquals(1079 to 2399, Evdev.toRaw(1079f, 2399f, s, dev))
    }

    @Test
    fun mapsRotatedScreenBackToPanelAxes() {
        // rotation 1 (landscape): display (0,0) is the panel's top-right corner
        val s = ScreenInfo(2400, 1080, 1)
        assertEquals(1079 to 0, Evdev.toRaw(0f, 0f, s, dev))
        // display bottom-right (2399, 1079) is the panel's bottom-left corner
        assertEquals(0 to 2399, Evdev.toRaw(2399f, 1079f, s, dev))
    }
}

class ScreenFrameTest {

    private fun le(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())

    @Test
    fun readsAPixelFromRawScreencap() {
        // header: width=2, height=2, format=1; then 4 RGBA pixels
        val header = le(2) + le(2) + le(1)
        val pixels = byteArrayOf(
            1, 2, 3, -1, // (0,0)
            10, 20, 30, -1, // (1,0)
            40, 50, 60, -1, // (0,1)
            -1, -128, 5, -1 // (1,1)  = 255, 128, 5
        )
        val data = header + pixels
        assertEquals(0x0A141E, ScreenFrame.pixel(data, 1, 0))
        assertEquals(0x28323C, ScreenFrame.pixel(data, 0, 1))
        assertEquals((255 shl 16) or (128 shl 8) or 5, ScreenFrame.pixel(data, 1, 1))
    }

    @Test
    fun alsoHandlesA16ByteHeader() {
        val header = le(1) + le(1) + le(1) + le(0)
        val data = header + byteArrayOf(7, 8, 9, -1)
        assertEquals((7 shl 16) or (8 shl 8) or 9, ScreenFrame.pixel(data, 0, 0))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsPixelsOutsideTheScreen() {
        val data = le(1) + le(1) + le(1) + byteArrayOf(1, 2, 3, -1)
        ScreenFrame.pixel(data, 5, 5)
    }
}

class BlockCodecTest {

    private val script = listOf(
        "jitter 4",
        "tap 540 1200",
        "wait 300..700",
        "arc 1 2 3 4 bend 40 600",
        "path 600",
        "  1 2",
        "  3 4",
        "end",
        "multi 500",
        "  finger 1 2 3 4",
        "end",
        "set n 0",
        "repeat 3",
        "  add n 1",
        "  if \$n >= 2",
        "    tap \$n 5",
        "  else",
        "    wait 10",
        "  end",
        "end",
        "while not pixel 5 5 #FF0000 tol 8",
        "  wait 50",
        "end",
        "repeat forever",
        "  stop",
        "end"
    ).joinToString("\n") + "\n"

    @Test
    fun scriptSurvivesABlockRoundTrip() {
        val parsed = Parser.parse(script)
        assertTrue(parsed.errors.toString(), parsed.ok)

        val nodes = BlockCodec.fromCommands(parsed.commands)
        val written = BlockCodec.toScript(nodes)
        assertEquals(script, written.text)

        val again = Parser.parse(written.text)
        assertTrue(again.errors.toString(), again.ok)
        assertEquals(parsed.commands, again.commands)
    }

    @Test
    fun lineMapPointsAtEachBlockHeader() {
        val nodes = BlockCodec.fromCommands(Parser.parse("tap 1 2\nrepeat 2\n  tap 3 4\nend").commands)
        val written = BlockCodec.toScript(nodes)
        assertEquals(1, written.lineOf[nodes[0]])
        assertEquals(2, written.lineOf[nodes[1]])
        assertEquals(3, written.lineOf[nodes[1].children[0]])
    }

    @Test
    fun newBlocksProduceValidScript() {
        // these only make sense inside another block, so they are tested separately
        val contextual = setOf(BlockKind.BREAK, BlockKind.CONTINUE, BlockKind.FINGER)
        val nodes = BlockKind.values().filter { it !in contextual }.map { kind ->
            BlockNode(kind).also { n ->
                // an empty repeat / while / if is (rightly) reported as an error
                if ((kind.shape == Shape.C || kind.shape == Shape.IF) && n.children.isEmpty()) {
                    n.children.add(BlockNode(BlockKind.WAIT))
                }
            }
        }
        val text = BlockCodec.toScript(nodes).text
        val r = Parser.parse(text)
        assertTrue(r.errors.toString() + "\n" + text, r.ok)
    }

    @Test
    fun breakAndContinueBlocksWorkInsideALoop() {
        val loop = BlockNode(BlockKind.REPEAT)
        loop.children.add(BlockNode(BlockKind.BREAK))
        loop.children.add(BlockNode(BlockKind.CONTINUE))
        val r = Parser.parse(BlockCodec.toScript(listOf(loop)).text)
        assertTrue(r.errors.toString(), r.ok)
    }

    private val library = listOf(
        "def circle cx cy r",
        "  set a (\$cx + \$r)",
        "  tap \$a \$cy",
        "end",
        "set k 10",
        "sub k 3",
        "mul k 2",
        "div k 7",
        "mod k 5",
        "set x ((\$k * 2) + 10)",
        "call circle 600 1300 400",
        "include library",
        "repeat 3",
        "  if \$k > 1",
        "    break",
        "  else",
        "    continue",
        "  end",
        "end",
        "multi",
        "  tap 100 200 80",
        "  arc 300 1500 700 500 bend 40 600",
        "end",
        "pinch 540 1200 100 400 500 45",
        "rotate 540 1200 250 0 90 600",
        "circle 540 1200 300 800",
        "rect 300 900 480 600 900",
        "write \"Hi\" 200 1000 120 2500",
        "key back",
        "text \"hello\"",
        "read score 100 50 300 80",
        "if find coin.png sim 90 area 0 0 1080 1200",
        "  tap \$found_x \$found_y",
        "end",
        "if findcolor #FF0000 tol 10",
        "  tap 1 1",
        "end"
    ).joinToString("\n") + "\n"

    @Test
    fun everyNewConstructSurvivesABlockRoundTrip() {
        val parsed = Parser.parse(library)
        assertTrue(parsed.errors.toString(), parsed.ok)
        val nodes = BlockCodec.fromCommands(parsed.commands)
        assertEquals(library, BlockCodec.toScript(nodes).text)
        val kinds = nodes.map { it.kind }
        assertTrue(BlockKind.IFIMAGE in kinds && BlockKind.IFCOLOR in kinds && BlockKind.DEF in kinds)
        assertEquals(2, nodes[kinds.indexOf(BlockKind.MULTI)].children.size)
    }
}
