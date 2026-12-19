package com.autoclick.core

enum class Category(val title: String, val color: Int) {
    TOUCH("Touch", 0xFF4C97FF.toInt()),
    TIME("Timing", 0xFF59C059.toInt()),
    CONTROL("Control", 0xFFFFAB19.toInt()),
    VARS("Variables", 0xFFFF6680.toInt())
}

enum class Shape {
    /** A single line block. */
    STACK,

    /** Header plus a list of text lines (path points, fingers). */
    LINES,

    /** C-shaped block holding other blocks (repeat, while). */
    C,

    /** C-shaped block with an else section. */
    IF
}

private val PLACEHOLDER = Regex("\\{\\}")

/**
 * [syntax] is the script text with {} where a field goes; [display] is what the block
 * shows on screen, with the same number of {} slots.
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
    MULTI(
        "Multi-touch", Category.TOUCH, "multi {}", "multi-touch for {} ms", listOf("500"),
        Shape.LINES, "x1 y1 x2 y2", listOf("300 1000 300 600", "700 1000 700 1400")
    ),

    WAIT("Wait", Category.TIME, "wait {}", "wait {} ms", listOf("500")),
    JITTER("Offset", Category.TIME, "jitter {}", "random offset up to {} px", listOf("5")),

    REPEAT("Repeat", Category.CONTROL, "repeat {}", "repeat {} times", listOf("10"), Shape.C),
    WHILE("While", Category.CONTROL, "while {}", "while {}", listOf("\$n < 5"), Shape.C),
    IF("If / else", Category.CONTROL, "if {}", "if {}", listOf("\$n == 1"), Shape.IF),
    IFPIXEL(
        "If pixel color", Category.CONTROL, "if pixel {} {} {} tol {}",
        "if pixel at x {} y {} is color {} (±{})",
        listOf("540", "1200", "#FF0000", "10"), Shape.IF
    ),
    STOP("Stop", Category.CONTROL, "stop", "stop script", emptyList()),

    SET("Set", Category.VARS, "set {} {}", "set {} to {}", listOf("n", "0")),
    ADD("Change", Category.VARS, "add {} {}", "change {} by {}", listOf("n", "1")),
    RANDOM("Random", Category.VARS, "random {} {} {}", "set {} to random {} to {}", listOf("n", "1", "10"));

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
                    Shape.LINES -> {
                        emit(depth, header)
                        for (l in n.lines) {
                            if (l.isBlank()) continue
                            emit(depth + 1, if (n.kind == BlockKind.MULTI) "finger ${l.trim()}" else l.trim())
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

    private fun node(c: Command): BlockNode = when (c) {
        is Command.Tap -> make(BlockKind.TAP, c.x, c.y, c.durationMs ?: "")
        is Command.Hold -> make(BlockKind.HOLD, c.x, c.y, c.durationMs)
        is Command.Swipe -> make(BlockKind.SWIPE, c.x1, c.y1, c.x2, c.y2, c.durationMs)
        is Command.Arc -> make(BlockKind.ARC, c.x1, c.y1, c.x2, c.y2, c.bend, c.durationMs)
        is Command.Bezier -> make(BlockKind.BEZIER, c.x1, c.y1, c.cx, c.cy, c.x2, c.y2, c.durationMs)
        is Command.Path -> make(BlockKind.PATH, c.durationMs).also { n ->
            n.lines.clear()
            c.points.forEach { n.lines.add("${it.x.toInt()} ${it.y.toInt()}") }
        }
        is Command.Multi -> make(BlockKind.MULTI, c.durationMs).also { n ->
            n.lines.clear()
            c.fingers.forEach {
                n.lines.add("${it.from.x.toInt()} ${it.from.y.toInt()} ${it.to.x.toInt()} ${it.to.y.toInt()}")
            }
        }
        is Command.Wait ->
            if (c.min == c.max) make(BlockKind.WAIT, c.min) else make(BlockKind.WAIT, "${c.min}..${c.max}")
        is Command.Jitter -> make(BlockKind.JITTER, c.px)
        is Command.SetVar -> make(BlockKind.SET, c.name, c.value)
        is Command.AddVar -> make(BlockKind.ADD, c.name, c.delta)
        is Command.RandomVar -> make(BlockKind.RANDOM, c.name, c.min, c.max)
        is Command.Repeat -> {
            val count = if (c.count == Num.Lit(-1)) "forever" else c.count.toString()
            make(BlockKind.REPEAT, count).also { it.children.addAll(c.body.map { b -> node(b) }) }
        }
        is Command.While ->
            make(BlockKind.WHILE, condText(c.cond)).also { it.children.addAll(c.body.map { b -> node(b) }) }
        is Command.If -> {
            val p = c.cond as? Condition.Pixel
            val block =
                if (p != null) make(BlockKind.IFPIXEL, p.x, p.y, "#%06X".format(p.rgb), p.tolerance)
                else make(BlockKind.IF, condText(c.cond))
            block.also {
                it.children.addAll(c.thenBody.map { b -> node(b) })
                it.elseChildren.addAll(c.elseBody.map { b -> node(b) })
            }
        }
        is Command.Stop -> make(BlockKind.STOP)
    }

    fun condText(c: Condition): String = when (c) {
        is Condition.Compare -> "${c.left} ${c.op} ${c.right}"
        is Condition.Pixel -> {
            val color = "#%06X".format(c.rgb)
            "pixel ${c.x} ${c.y} $color" + if (c.tolerance > 0) " tol ${c.tolerance}" else ""
        }
        is Condition.Not -> "not " + condText(c.inner)
    }
}
