package com.autoclick.core

enum class Category(val title: String, val color: Int) {
    TOUCH("Touch", 0xFF4C97FF.toInt()),
    TIME("Timing", 0xFF59C059.toInt()),
    CONTROL("Control", 0xFFFFAB19.toInt()),
    VARS("Variables", 0xFFFF6680.toInt()),
    SCREEN("Screen", 0xFF2FB5C9.toInt()),
    DEVICE("Device", 0xFF9966FF.toInt())
}

enum class Shape {
    /** A single line block. */
    STACK,

    /** Header plus a list of text lines (path points). */
    LINES,

    /** A summarized data block (a recording); its lines are not editable. */
    DATA,

    /** C-shaped block holding other blocks (repeat, while, multi, def). */
    C,

    /** C-shaped block with an else section. */
    IF
}

private val PLACEHOLDER = Regex("\\{\\}")

/**
 * [syntax] is the script text with {} where a field goes; [display] is what the block
 * shows on screen, with the same number of {} slots. A blank field at the end of a block
 * is simply left out of the script.
 */
enum class BlockKind(
    val title: String,
    val category: Category,
    val syntax: String,
    val display: String,
    val defaults: List<String>,
    val shape: Shape = Shape.STACK,
    val lineHint: String = "",
    val defaultLines: List<String> = emptyList()
) {
    // ---- touch ----
    TAP(
        "Tap", Category.TOUCH, "tap {} {} {}",
        "tap at x {} y {} hold {} ms", listOf("540", "1200", "")
    ),
    HOLD("Hold", Category.TOUCH, "hold {} {} {}", "hold at x {} y {} for {} ms", listOf("540", "1200", "800")),
    SWIPE(
        "Swipe", Category.TOUCH, "swipe {} {} {} {} {}",
        "swipe from {} {} to {} {} in {} ms", listOf("300", "1500", "300", "500", "400")
    ),
    ARC(
        "Curve", Category.TOUCH, "arc {} {} {} {} bend {} {}",
        "curve from {} {} to {} {} bend {} % in {} ms", listOf("300", "1500", "700", "500", "40", "600")
    ),
    BEZIER(
        "Bezier", Category.TOUCH, "bezier {} {} {} {} {} {} {}",
        "bezier from {} {} via {} {} to {} {} in {} ms",
        listOf("300", "1500", "900", "1000", "300", "500", "700")
    ),
    PATH(
        "Path", Category.TOUCH, "path {}", "draw path in {} ms", listOf("600"),
        Shape.LINES, "x y", listOf("300 1500", "520 1200", "400 500")
    ),
    CIRCLE(
        "Circle", Category.TOUCH, "circle {} {} {} {}",
        "circle at x {} y {} radius {} in {} ms", listOf("540", "1200", "300", "800")
    ),
    RECT(
        "Rectangle", Category.TOUCH, "rect {} {} {} {} {}",
        "rectangle at x {} y {} size {} × {} in {} ms", listOf("300", "900", "480", "600", "900")
    ),
    PINCH(
        "Pinch", Category.TOUCH, "pinch {} {} {} {} {} {}",
        "pinch at x {} y {} radius {} → {} in {} ms angle {}",
        listOf("540", "1200", "100", "400", "500", "")
    ),
    ROTATE(
        "Rotate", Category.TOUCH, "rotate {} {} {} {} {} {}",
        "rotate at x {} y {} radius {} from {}° to {}° in {} ms",
        listOf("540", "1200", "250", "0", "90", "600")
    ),
    WRITE(
        "Write", Category.TOUCH, "write \"{}\" {} {} {} {}",
        "write {} at x {} y {} height {} in {} ms", listOf("Hello", "200", "1000", "120", "2500")
    ),
    MULTI(
        "Multi-touch", Category.TOUCH, "multi {}",
        "multi-touch (ms for finger lines: {})", listOf("500"), Shape.C
    ),
    FINGER(
        "Finger", Category.TOUCH, "finger {} {} {} {}",
        "finger from {} {} to {} {}", listOf("300", "1000", "300", "600")
    ),

    RECORDING(
        "Recording", Category.TOUCH, "trace speed {} {}",
        "replay recording at speed {} %", listOf("100", "panel 1079 2399 screen 1080 2400 0"), Shape.DATA,
        "", listOf("0 0 D 540 1200", "50000 0 U 540 1200")
    ),

    // ---- timing ----
    WAIT("Wait", Category.TIME, "wait {}", "wait {} ms", listOf("500")),
    JITTER("Offset", Category.TIME, "jitter {}", "random offset up to {} px", listOf("5")),

    // ---- control ----
    REPEAT("Repeat", Category.CONTROL, "repeat {}", "repeat {} times", listOf("10"), Shape.C),
    WHILE("While", Category.CONTROL, "while {}", "while {}", listOf("\$n < 5"), Shape.C),
    IF("If / else", Category.CONTROL, "if {}", "if {}", listOf("\$n == 1"), Shape.IF),
    BREAK("Break", Category.CONTROL, "break", "break out of the loop", emptyList()),
    CONTINUE("Continue", Category.CONTROL, "continue", "next iteration", emptyList()),
    STOP("Stop", Category.CONTROL, "stop", "stop script", emptyList()),
    DEF(
        "Define", Category.CONTROL, "def {}",
        "define function {}", listOf("circle cx cy r"), Shape.C
    ),
    CALL("Call", Category.CONTROL, "call {}", "call {}", listOf("circle 600 1300 400")),
    INCLUDE("Include", Category.CONTROL, "include {}", "include functions from script {}", listOf("library")),

    // ---- variables ----
    SET("Set", Category.VARS, "set {} {}", "set {} to {}", listOf("n", "0")),
    ADD("Change", Category.VARS, "add {} {}", "change {} by {}", listOf("n", "1")),
    SUB("Subtract", Category.VARS, "sub {} {}", "decrease {} by {}", listOf("n", "1")),
    MUL("Multiply", Category.VARS, "mul {} {}", "multiply {} by {}", listOf("n", "2")),
    DIV("Divide", Category.VARS, "div {} {}", "divide {} by {}", listOf("n", "2")),
    MOD("Modulo", Category.VARS, "mod {} {}", "take {} modulo {}", listOf("n", "3")),
    RANDOM("Random", Category.VARS, "random {} {} {}", "set {} to random {} to {}", listOf("n", "1", "10")),

    // ---- screen ----
    IFPIXEL(
        "If pixel color", Category.SCREEN, "if pixel {} {} {} tol {}",
        "if pixel at x {} y {} is color {} (±{})",
        listOf("540", "1200", "#FF0000", "10"), Shape.IF
    ),
    IFIMAGE(
        "If image found", Category.SCREEN, "if find {}",
        "if image found: {}", listOf("coin.png sim 90"), Shape.IF
    ),
    IFCOLOR(
        "If color found", Category.SCREEN, "if findcolor {}",
        "if color found: {}", listOf("#FF0000 tol 10"), Shape.IF
    ),
    READ(
        "Read number", Category.SCREEN, "read {} {} {} {} {}",
        "read number into {} from x {} y {} size {} × {}",
        listOf("score", "100", "50", "300", "80")
    ),

    // ---- device ----
    KEY("Key", Category.DEVICE, "key {}", "press key {}", listOf("back")),
    TYPE("Type text", Category.DEVICE, "text \"{}\"", "type text {}", listOf("hello"));

    /** Script text for this kind with the given field values. */
    fun format(fields: List<String>): String {
        var i = 0
        return PLACEHOLDER.replace(syntax) { fields.getOrElse(i++) { "" } }
    }
}

/**
 * One block on the workspace. Plain class on purpose: blocks are compared by identity,
 * so the UI can keep a block -> view map.
 */
class BlockNode(val kind: BlockKind) {
    val fields: MutableList<String> = kind.defaults.toMutableList()
    val lines: MutableList<String> = kind.defaultLines.toMutableList()
    val children: MutableList<BlockNode> = mutableListOf()
    val elseChildren: MutableList<BlockNode> = mutableListOf()

    init {
        if (kind == BlockKind.MULTI) {
            // a new multi-touch block starts with two fingers moving apart
            children.add(BlockNode(BlockKind.FINGER))
            val second = BlockNode(BlockKind.FINGER)
            second.fields.clear()
            second.fields.addAll(listOf("700", "1200", "900", "1500"))
            children.add(second)
        }
    }
}

/** Script text plus the 1-based line each block starts on (for highlighting and errors). */
class ScriptText(val text: String, val lineOf: Map<BlockNode, Int>)

object BlockCodec {

    // ---------- blocks -> text ----------

    fun toScript(nodes: List<BlockNode>): ScriptText {
        val sb = StringBuilder()
        val lineOf = HashMap<BlockNode, Int>()
        var line = 0

        fun emit(depth: Int, s: String) {
            sb.append("  ".repeat(depth)).append(s).append('\n')
            line++
        }

        fun write(list: List<BlockNode>, depth: Int) {
            for (n in list) {
                lineOf[n] = line + 1
                val header = n.kind.format(n.fields).trimEnd()
                when (n.kind.shape) {
                    Shape.STACK -> emit(depth, header)
                    Shape.LINES, Shape.DATA -> {
                        emit(depth, header)
                        for (l in n.lines) {
                            if (l.isBlank()) continue
                            emit(depth + 1, l.trim())
                        }
                        emit(depth, "end")
                    }
                    Shape.C -> {
                        emit(depth, header)
                        write(n.children, depth + 1)
                        emit(depth, "end")
                    }
                    Shape.IF -> {
                        emit(depth, header)
                        write(n.children, depth + 1)
                        if (n.elseChildren.isNotEmpty()) {
                            emit(depth, "else")
                            write(n.elseChildren, depth + 1)
                        }
                        emit(depth, "end")
                    }
                }
            }
        }

        write(nodes, 0)
        return ScriptText(sb.toString(), lineOf)
    }

    // ---------- commands -> blocks ----------

    fun fromCommands(cmds: List<Command>): MutableList<BlockNode> =
        cmds.map { node(it) }.toMutableList()

    private fun make(kind: BlockKind, vararg values: Any): BlockNode {
        val n = BlockNode(kind)
        n.fields.clear()
        for (v in values) n.fields.add(v.toString())
        return n
    }

    private fun container(kind: BlockKind, header: String, body: List<Command>): BlockNode {
        val n = make(kind, header)
        n.children.clear()
        n.children.addAll(body.map { node(it) })
        return n
    }

    private fun node(c: Command): BlockNode = when (c) {
        is Command.Tap -> make(BlockKind.TAP, c.x, c.y, c.durationMs ?: "")
        is Command.Hold -> make(BlockKind.HOLD, c.x, c.y, c.durationMs)
        is Command.Swipe -> make(BlockKind.SWIPE, c.x1, c.y1, c.x2, c.y2, c.durationMs)
        is Command.Arc -> make(BlockKind.ARC, c.x1, c.y1, c.x2, c.y2, c.bend, c.durationMs)
        is Command.Bezier -> make(BlockKind.BEZIER, c.x1, c.y1, c.cx, c.cy, c.x2, c.y2, c.durationMs)
        is Command.Path -> make(BlockKind.PATH, c.durationMs).also { n ->
            n.lines.clear()
            c.points.forEach { n.lines.add("${it.x} ${it.y}") }
        }
        is Command.Circle -> make(BlockKind.CIRCLE, c.cx, c.cy, c.r, c.durationMs)
        is Command.Rect -> make(BlockKind.RECT, c.x, c.y, c.w, c.h, c.durationMs)
        is Command.Pinch -> make(BlockKind.PINCH, c.cx, c.cy, c.r1, c.r2, c.durationMs, c.angle ?: "")
        is Command.Rotate -> make(BlockKind.ROTATE, c.cx, c.cy, c.r, c.from, c.to, c.durationMs)
        is Command.Write -> make(BlockKind.WRITE, c.text, c.x, c.y, c.height, c.durationMs)
        is Command.Multi -> container(BlockKind.MULTI, c.durationMs?.toString() ?: "", c.body)
        is Command.FingerLine -> make(BlockKind.FINGER, c.x1, c.y1, c.x2, c.y2)
        is Command.Wait ->
            if (c.min == c.max) make(BlockKind.WAIT, c.min) else make(BlockKind.WAIT, "${c.min}..${c.max}")
        is Command.Jitter -> make(BlockKind.JITTER, c.px)
        is Command.SetVar -> make(BlockKind.SET, c.name, c.value)
        is Command.AddVar -> make(BlockKind.ADD, c.name, c.delta)
        is Command.ArithVar -> {
            val kind = when (c.op) {
                '-' -> BlockKind.SUB
                '*' -> BlockKind.MUL
                '/' -> BlockKind.DIV
                else -> BlockKind.MOD
            }
            make(kind, c.name, c.value)
        }
        is Command.RandomVar -> make(BlockKind.RANDOM, c.name, c.min, c.max)
        is Command.Repeat -> {
            val count = if (c.count == Num.Lit(-1)) "forever" else c.count.toString()
            container(BlockKind.REPEAT, count, c.body)
        }
        is Command.While -> container(BlockKind.WHILE, condText(c.cond), c.body)
        is Command.If -> {
            val cond = c.cond
            val block = when {
                cond is Condition.Pixel ->
                    make(BlockKind.IFPIXEL, cond.x, cond.y, "#%06X".format(cond.rgb), cond.tolerance)
                cond is Condition.FindImage ->
                    make(BlockKind.IFIMAGE, condText(cond).removePrefix("find "))
                cond is Condition.FindColor ->
                    make(BlockKind.IFCOLOR, condText(cond).removePrefix("findcolor "))
                else -> make(BlockKind.IF, condText(cond))
            }
            block.children.clear()
            block.children.addAll(c.thenBody.map { b -> node(b) })
            block.elseChildren.addAll(c.elseBody.map { b -> node(b) })
            block
        }
        is Command.Break -> make(BlockKind.BREAK)
        is Command.Continue -> make(BlockKind.CONTINUE)
        is Command.Stop -> make(BlockKind.STOP)
        is Command.Def -> container(BlockKind.DEF, (listOf(c.name) + c.params).joinToString(" "), c.body)
        is Command.Call ->
            make(BlockKind.CALL, (listOf(c.name) + c.args.map { it.toString() }).joinToString(" "))
        is Command.Include -> make(BlockKind.INCLUDE, c.name)
        is Command.Key -> make(BlockKind.KEY, c.name)
        is Command.Type -> make(BlockKind.TYPE, c.text)
        is Command.Replay -> make(BlockKind.RECORDING, c.speed, c.trace.header()).also { n ->
            n.lines.clear()
            c.trace.events.forEach { n.lines.add(it.toLine()) }
        }
        is Command.ReadNum -> make(BlockKind.READ, c.name, c.x, c.y, c.w, c.h)
    }

    fun condText(c: Condition): String = when (c) {
        is Condition.Compare -> "${c.left} ${c.op} ${c.right}"
        is Condition.Pixel -> {
            val color = "#%06X".format(c.rgb)
            "pixel ${c.x} ${c.y} $color" + if (c.tolerance > 0) " tol ${c.tolerance}" else ""
        }
        is Condition.FindImage -> {
            val name = if (c.name.any { it.isWhitespace() }) "\"${c.name}\"" else c.name
            "find $name" +
                (c.sim?.let { " sim $it" } ?: "") +
                (c.area?.let { " area " + it.joinToString(" ") } ?: "")
        }
        is Condition.FindColor ->
            "findcolor #%06X".format(c.rgb) +
                (c.tol?.let { " tol $it" } ?: "") +
                (c.area?.let { " area " + it.joinToString(" ") } ?: "")
        is Condition.Not -> "not " + condText(c.inner)
    }
}
