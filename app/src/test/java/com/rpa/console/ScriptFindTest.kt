package com.rpa.console

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class ScriptFindTest {
    @Test
    fun findsEveryPlaceIgnoringCase() {
        val text = "click(Point(1,2));\nCLICK(p);\nvar clicked = Click;"
        assertArrayEquals(intArrayOf(0, 19, 33, 43), ScriptFind.find(text, "click"))
        assertArrayEquals(intArrayOf(19), ScriptFind.find(text, "CLICK(p)"))
    }

    @Test
    fun spacesAndSignsMustMatch() {
        val text = "wait(500); wait (500);"
        assertArrayEquals(intArrayOf(0), ScriptFind.find(text, "wait(500)"))
        assertArrayEquals(intArrayOf(11), ScriptFind.find(text, "wait (500)"))
        assertArrayEquals(intArrayOf(0, 11), ScriptFind.find(text, "wait"))
    }

    @Test
    fun nothingToFind() {
        assertArrayEquals(IntArray(0), ScriptFind.find("abc", ""))
        assertArrayEquals(IntArray(0), ScriptFind.find("abc", "abcd"))
        assertArrayEquals(IntArray(0), ScriptFind.find("abc", "x"))
        assertArrayEquals(IntArray(0), ScriptFind.find("", "a"))
    }

    @Test
    fun matchesDoNotOverlap() {
        assertArrayEquals(intArrayOf(0, 2), ScriptFind.find("aaaaa", "aa"))
    }

    @Test
    fun offsetsStayThoseOfTheText() {
        // Lower-casing "İ" as a whole string makes it two characters; letter by letter it stays one.
        val text = "İx = 1; x = 2;"
        assertArrayEquals(intArrayOf(1, 8), ScriptFind.find(text, "x ="))
    }

    @Test
    fun manyMatches() {
        val text = "ab".repeat(10_000)
        val found = ScriptFind.find(text, "b")
        assertEquals(10_000, found.size)
        assertEquals(19_999, found.last())
    }

    @Test
    fun startsFromTheCursor() {
        val starts = intArrayOf(5, 20, 40)
        assertEquals(0, ScriptFind.nearest(starts, 0))
        assertEquals(0, ScriptFind.nearest(starts, 5))
        assertEquals(1, ScriptFind.nearest(starts, 6))
        assertEquals(2, ScriptFind.nearest(starts, 40))
        // after the last one: round to the first
        assertEquals(0, ScriptFind.nearest(starts, 41))
        assertEquals(-1, ScriptFind.nearest(IntArray(0), 3))
    }

    @Test
    fun nextAndPreviousGoRound() {
        assertEquals(1, ScriptFind.step(3, 0, 1))
        assertEquals(0, ScriptFind.step(3, 2, 1))
        assertEquals(2, ScriptFind.step(3, 0, -1))
        assertEquals(-1, ScriptFind.step(0, 0, 1))
    }

    @Test
    fun marksOnlyAWindowAroundTheCurrentMatch() {
        assertEquals(0 until 5, ScriptFind.window(5, 3, 300))
        assertEquals(0 until 300, ScriptFind.window(1000, 10, 300))
        assertEquals(350 until 650, ScriptFind.window(1000, 500, 300))
        assertEquals(700 until 1000, ScriptFind.window(1000, 990, 300))
        assertEquals(IntRange.EMPTY, ScriptFind.window(0, -1, 300))
    }
}
