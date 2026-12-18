package com.rpa.console

import com.rpa.console.StuckMessage.Text
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class StuckMessageTest {
    private val phrases = listOf("isntresponding")
    private val waits = listOf("wait")
    private val screenH = 2392

    /** A line of text; its words share its box, split evenly, which is close enough here. */
    private fun line(text: String, x: Int, y: Int, w: Int, h: Int): Text {
        val parts = text.split(' ').filter { it.isNotEmpty() }
        val each = w / parts.size
        return Text(text, x, y, w, h, parts.mapIndexed { i, p -> Text(p, x + i * each, y, each, h) })
    }

    private fun find(vararg lines: Text, blocks: List<Text> = lines.toList()) =
        StuckMessage.find(blocks, lines.toList(), phrases, waits, screenH)

    @Test
    fun lettersDropsSpacingCaseAndApostrophes() {
        assertEquals("isntresponding", StuckMessage.letters("isn't responding"))
        assertEquals("isntresponding", StuckMessage.letters("Isn’t  Responding"))
        assertEquals("isntresponding", StuckMessage.letters("isnt responding."))
        assertEquals("", StuckMessage.letters(" ' - "))
    }

    @Test
    fun phraseIsTheFixedPartOfATitle() {
        assertEquals("isntresponding", StuckMessage.phrase("%1\$s isn't responding"))
        assertEquals("isntresponding", StuckMessage.phrase("%2\$s isn't responding"))
        assertEquals("isntresponding", StuckMessage.phrase("Process %1\$s isn't responding"))
        assertEquals("nerépondpas", StuckMessage.phrase("%1\$s ne répond pas"))
        assertEquals("", StuckMessage.phrase("%1\$s"))
    }

    /** The sheet at the bottom of a 1080 x 2392 Xiaomi screen: the title, then Wait and OK side by side. */
    @Test
    fun sheetWithWaitAndOkSideBySide() {
        val found = find(
            line("ON - Play Again", 60, 2190, 470, 60),
            line("Bingo Game isn't responding", 160, 1895, 760, 62),
            line("Wait", 262, 2070, 98, 48),
            line("OK", 735, 2070, 66, 48),
        )
        assertNotNull(found)
        assertEquals(311, found!!.x)
        assertEquals(2094, found.y)
    }

    /** The card in the middle of a stock Android screen: Close app and Wait under each other. */
    @Test
    fun cardWithCloseAppAboveWait() {
        val found = find(
            line("Settings isn't responding", 170, 1040, 620, 60),
            line("Close app", 250, 1180, 210, 46),
            line("Wait", 250, 1310, 100, 46),
        )
        assertNotNull(found)
        assertEquals(300, found!!.x)
        assertEquals(1333, found.y)
    }

    @Test
    fun waitAndOkReadAsOneLine() {
        val found = find(
            line("Some App isn't responding", 160, 1895, 760, 62),
            line("Wait OK", 262, 2070, 540, 48),
        )
        assertNotNull(found)
        // the word, not the middle of the line (which is between the buttons)
        assertEquals(262 + 135, found!!.x)
    }

    @Test
    fun aTitleOverTwoLinesIsFoundAsOneBlock() {
        val first = line("A Very Long Application Name isn't", 170, 1000, 700, 60)
        val second = line("responding", 170, 1064, 260, 60)
        val close = line("Close app", 250, 1200, 210, 46)
        val wait = line("Wait", 250, 1330, 100, 46)
        val block = Text(first.text + "\n" + second.text, 170, 1000, 700, 124)
        val found = StuckMessage.find(listOf(block, close, wait), listOf(first, second, close, wait), phrases, waits, screenH)
        assertNotNull(found)
        assertEquals(1353, found!!.y)
    }

    @Test
    fun readingsWithOtherApostrophesAndCase() {
        assertNotNull(find(line("Game isn’t responding", 160, 1895, 600, 62), line("WAIT", 262, 2070, 98, 48)))
        assertNotNull(find(line("Game isnt responding", 160, 1895, 600, 62), line("wait", 262, 2070, 98, 48)))
    }

    @Test
    fun nothingWithoutBothParts() {
        assertNull(find(line("Wait", 262, 2070, 98, 48), line("OK", 735, 2070, 66, 48)))
        assertNull(find(line("Game isn't responding", 160, 1895, 600, 62), line("OK", 735, 2070, 66, 48)))
        assertNull(find())
    }

    @Test
    fun waitMustBeBelowTheTitleAndNear() {
        // above the title
        assertNull(find(line("Wait", 262, 300, 98, 48), line("Game isn't responding", 160, 1895, 600, 62)))
        // more than 45 % of the screen below it
        assertNull(find(line("Game isn't responding", 160, 200, 600, 62), line("Wait", 262, 1400, 98, 48)))
    }

    @Test
    fun waitInsideASentenceIsNotAButton() {
        assertNull(find(
            line("The server isn't responding", 100, 900, 700, 50),
            line("Please wait a moment and try again", 100, 980, 800, 50),
        ))
        // RPA Console's own log on screen
        assertNull(find(
            line("Android says the app on screen is not answering", 40, 400, 900, 40),
            line("Pressed Wait on Android's message (1 in this run)", 40, 450, 900, 40),
        ))
    }

    @Test
    fun theNearestWaitBelowTheTitleIsPressed() {
        val found = find(
            line("Game isn't responding", 160, 1000, 600, 62),
            line("Wait", 250, 1500, 100, 46),
            line("Wait", 250, 1200, 100, 46),
        )
        assertEquals(1223, found!!.y)
    }

    @Test
    fun shortPhrasesAreIgnored() {
        assertNull(StuckMessage.find(
            listOf(line("no", 10, 10, 40, 40)), listOf(line("no", 10, 10, 40, 40), line("Wait", 10, 100, 80, 40)),
            listOf("no"), waits, screenH,
        ))
    }
}
