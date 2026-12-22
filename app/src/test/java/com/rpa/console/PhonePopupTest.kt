package com.rpa.console

import com.rpa.console.StuckMessage.Text
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The pictures are drawn with the places and colours measured on a Redmi Note 15 (1080 x 2392). */
class PhonePopupTest {
    private class Picture(val w: Int = 1080, val h: Int = 2392, back: Int = 0x948EB2) : PhonePopup.Pixels {
        val px = IntArray(w * h) { back }
        override fun at(x: Int, y: Int) = px[y * w + x]

        fun box(l: Int, t: Int, r: Int, b: Int, color: Int, round: Int = 0): Picture {
            for (y in t..b) for (x in l..r) {
                val dx = Math.max(0, Math.max(l + round - x, x - (r - round)))
                val dy = Math.max(0, Math.max(t + round - y, y - (b - round)))
                if (dx * dx + dy * dy <= round * round) px[y * w + x] = color
            }
            return this
        }

        /** A button with its label: strokes across its middle. */
        fun button(l: Int, t: Int, r: Int, b: Int, color: Int, ink: Int): Picture {
            box(l, t, r, b, color, 45)
            val quarter = (r - l) / 6
            for (x in l + quarter until r - quarter step 18) box(x, t + (b - t) / 3, x + 6, b - (b - t) / 3, ink)
            return this
        }

        fun find() = PhonePopup.findSheet(this, w, h)
    }

    private val blue = 0x3482FF
    private val grey = 0xF0F0F0
    private val white = 0xFFFFFF

    private fun card(back: Int = 0x948EB2) = Picture(back = back).box(32, 1490, 1046, 2358, white, 90)

    private fun battery() = card().button(98, 2156, 522, 2292, grey, 0).button(556, 2156, 980, 2292, blue, white)

    @Test
    fun lowBatteryWindowIsClosedWithTheGreyButton() {
        val s = battery().find()
        assertNotNull(s)
        assertTrue(s!!.harmless)
        assertTrue("${s.button.x},${s.button.y}", Math.abs(s.button.x - 310) <= 3 && Math.abs(s.button.y - 2224) <= 3)
    }

    @Test
    fun theSameSheetHigherUpAndInDarkMode() {
        val s = Picture(back = 0x101820).box(32, 1600, 1046, 2000, 0x242424, 90)
            .button(98, 1800, 522, 1936, 0x3D3D3D, white).button(556, 1800, 980, 1936, 0x277AF7, white).find()
        assertTrue(s!!.harmless)
        assertTrue(s.button.holds(310, 1868) && !s.button.holds(556, 1868))
    }

    @Test
    fun buttonsUnderEachOtherTheLowestGreyOne() {
        val s = card().button(98, 1800, 980, 1936, blue, white).button(98, 1970, 980, 2106, grey, 0)
            .button(98, 2140, 980, 2276, grey, 0).find()
        assertTrue(s!!.harmless)
        assertTrue("${s.button.y}", Math.abs(s.button.y - 2208) <= 3)
    }

    @Test
    fun aSingleBlueButtonIsNotKnownToBeHarmless() {
        val s = card().button(98, 2156, 980, 2292, blue, white).find()
        assertFalse(s!!.harmless)
        assertTrue(PhonePopup.isHarmless("Got it"))
        assertFalse(PhonePopup.isHarmless("Update now"))
    }

    @Test
    fun inLandscape() {
        val s = Picture(2392, 1080).box(700, 300, 1690, 1050, white, 90)
            .button(766, 860, 1178, 996, grey, 0).button(1212, 860, 1624, 996, blue, white).find()
        assertTrue(s!!.harmless)
        assertTrue(s.button.holds(972, 928))
    }

    @Test
    fun otherThingsAreLeftAlone() {
        assertNull("an empty screen", Picture().find())
        assertNull("a card without buttons", card().find())
        // A window of the game: a pink button, with or without a grey one.
        assertNull("another colour", card().button(98, 2156, 522, 2292, grey, 0).button(556, 2156, 980, 2292, 0xD1408F, white).find())
        // A game's blue button straight on its picture.
        assertNull("no card", Picture().button(98, 2156, 522, 2292, grey, 0).button(556, 2156, 980, 2292, blue, white).find())
        // A page of an app, white from edge to edge.
        assertNull("a whole page", Picture(back = white).button(98, 2156, 522, 2292, grey, 0).button(556, 2156, 980, 2292, blue, white).find())
        // Two coloured buttons: which one is harmless is not known.
        assertNull("green and blue", card().button(98, 2156, 522, 2292, 0x20C060, white).button(556, 2156, 980, 2292, blue, white).find()?.takeIf { it.harmless })
        assertNull("sizes that differ", card().button(300, 2156, 522, 2292, grey, 0).button(556, 2156, 980, 2292, blue, white).find())
        assertNull("a blue strip", card().box(98, 2156, 980, 2176, blue).find())
        assertNull("a blue area", card().box(98, 1600, 980, 2292, blue).find())
        assertNull("a small blue button in a corner", card().button(700, 2156, 980, 2292, blue, white).find())
    }

    private fun line(text: String, x: Int, y: Int, w: Int = 400, h: Int = 50) =
        Text(text, x, y, w, h, text.split(' ').mapIndexed { i, t -> Text(t, x + i * 100, y, 90, h) })

    @Test
    fun knownMessagesAreFoundByTheirWords() {
        val lines = listOf(line("Turn on Battery Saver?", 100, 1000), line("Turn on", 700, 1300), line("NO THANKS", 400, 1300))
        val m = PhonePopup.findByWords(lines, 2400)
        assertEquals("NO THANKS", m!!.label)
        assertEquals("Turn on Battery Saver?", m.title)
        assertEquals(600, m.x)
        // The gentlest button wins, whatever the order.
        val two = listOf(line("Battery is low", 100, 1000), line("OK", 700, 1300), line("Got it", 400, 1300))
        assertEquals("Got it", PhonePopup.findByWords(two, 2400)!!.label)
    }

    @Test
    fun twoButtonsReadAsOneLineAreToldApart() {
        val m = PhonePopup.findByWords(listOf(line("Turn on Battery Saver?", 100, 1000), line("NO THANKS TURN ON", 500, 1250)), 2400)
        assertEquals("NO THANKS", m!!.label)
        // The middle of its own two words, not of the line: that would be between the buttons.
        assertEquals(595, m.x)
        assertEquals(1275, m.y)
        // The label of two words before the single one beside it, which may do something.
        val ok = PhonePopup.findByWords(listOf(line("Turn on Battery Saver?", 100, 1000), line("NOT NOW OK", 500, 1250)), 2400)
        assertEquals("NOT NOW", ok!!.label)
        val later = PhonePopup.findByWords(listOf(line("System update available", 100, 1000), line("Remind me later Install now", 100, 1250)), 2400)
        assertEquals("Remind me later", later!!.label)
    }

    @Test
    fun ordinaryWordsAreNot() {
        assertNull("no known message", PhonePopup.findByWords(listOf(line("Finish game?", 100, 1000), line("Cancel", 400, 1300)), 2400))
        assertNull("no harmless button", PhonePopup.findByWords(listOf(line("Battery is low", 100, 1000), line("Turn on", 400, 1300)), 2400))
        assertNull("button above", PhonePopup.findByWords(listOf(line("Battery is low", 100, 1000), line("Cancel", 400, 700)), 2400))
        assertNull("button far below", PhonePopup.findByWords(listOf(line("Battery is low", 100, 100), line("Cancel", 400, 2300)), 2400))
    }

    @Test
    fun theLogSaysWhatTheWindowSaid() {
        val b = PhonePopup.Box(98, 2156, 522, 2292)
        val lines = listOf(
            line("PAUSE", 330, 190, 420, 110),
            line("Less than 10% of battery remaining", 133, 1890, 812, 56),
            line("Turn on Battery saver to add 3 hours 29", 131, 2000, 812, 48),
            line("minutes.", 131, 2060, 170, 40),
            Text("Got it Battery saver", 249, 2200, 664, 50, listOf(
                Text("Got", 249, 2200, 70, 50), Text("it", 335, 2200, 36, 50),
                Text("Battery", 626, 2200, 160, 50), Text("saver", 800, 2200, 113, 50),
            )),
        )
        val said = PhonePopup.describe(lines, b, 2392)
        assertEquals("Less than 10% of battery remaining", said.first)
        assertEquals("Got it", said.second)
    }
}
