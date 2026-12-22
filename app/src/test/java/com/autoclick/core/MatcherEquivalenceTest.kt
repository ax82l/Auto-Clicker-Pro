package com.autoclick.core

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.random.Random

class MatcherEquivalenceTest {
    @Test
    fun sameAnswersAsTheReferenceOnASeededCorpus() {
        val rnd = Random(42)
        val sims = intArrayOf(50, 70, 85, 90, 95, 100)
        repeat(500) { case ->
            val w = 60 + rnd.nextInt(100)
            val h = 60 + rnd.nextInt(100)
            val style = case % 3 // noise, flat, repeated pattern
            val screen = Frame(w, h, IntArray(w * h) { i ->
                when (style) {
                    0 -> rnd.nextInt(0x1000000)
                    1 -> 0x336699
                    else -> if (((i % w) / 6 + (i / w) / 6) % 2 == 0) 0xFFFFFF else 0x102030
                }
            })
            val tw = 8 + rnd.nextInt(40)
            val th = 8 + rnd.nextInt(40)
            val x = rnd.nextInt(w - tw)
            val y = rnd.nextInt(h - th)
            val present = case % 4 != 0
            val tpl = Frame(tw, th, IntArray(tw * th) { i ->
                val source = screen.rgb[(y + i / tw) * w + x + i % tw]
                when {
                    !present -> rnd.nextInt(0x1000000)
                    case % 4 == 2 && i < tw * th / 5 -> 0 // partly hidden
                    else -> source
                }
            })
            val area = if (case % 2 == 0) null
            else intArrayOf(rnd.nextInt(w / 3), rnd.nextInt(h / 3), w / 2 + rnd.nextInt(w), h / 2 + rnd.nextInt(h))
            val sim = sims[case % sims.size]
            assertEquals(
                "case $case",
                TemplateMatcherReference.find(screen, tpl, sim, area),
                TemplateMatcher.find(screen, tpl, sim, area)
            )
        }
    }
}
