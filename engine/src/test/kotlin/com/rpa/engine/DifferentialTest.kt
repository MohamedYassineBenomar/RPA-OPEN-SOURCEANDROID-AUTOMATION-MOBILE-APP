package com.rpa.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Runs scripts in the interpreter and in the JavaScript reference on the same synthetic screens and
 * requires identical behaviour, call for call.
 *
 * Set RPA_SAMPLE_SCRIPT to a script file to include it (used for large real-world scripts that are
 * not part of the repository).
 */
class DifferentialTest {
    private val workDir = File(System.getProperty("java.io.tmpdir"), "rpa-diff-" + System.nanoTime())

    private fun scenes(): List<Pair<String, Scene>> {
        val l = Scene.Companion
        val noise = Scene(emptyList(), 0x808080, 120)

        val headerOnly = Scene(
            listOf(l.layer(0, 740, 1080, 60, 0x3050F0)),
            0x707070, 100,
        )

        fun game(variant: Int): Scene {
            val layers = ArrayList<IntArray>()
            // pop-up that comes and goes
            if (variant == 2) layers.add(l.layer(100, 1000, 880, 900, 0xFFC848, noise = 6, period = 90, phase = 1))
            // header strip the script uses to recognise the game screen
            layers.add(l.layer(0, 740, 1080, 60, 0x3050F0))
            // marker dots beside the called number, and the ball itself with two dark "digits"
            layers.add(l.layer(770, 490, 55, 120, if (variant == 1) 0xE04040 else 0x28C828))
            layers.add(l.layer(850, 500, 44, 96, 0x101010, period = 35, phase = 0, ellipse = true))
            layers.add(l.layer(930, 500, 40, 96, 0x202020, ellipse = true))
            layers.add(l.layer(860, 505, 60, 80, 0x181818, period = 35, phase = 1))
            layers.add(l.layer(820, 470, 200, 150, 0xFAFAFA))
            // timer: light digits on a dark bar
            layers.add(l.layer(30, 170, 36, 64, 0xFFFFFF, ellipse = true))
            layers.add(l.layer(96, 170, 30, 64, 0xFFFFFF))
            layers.add(l.layer(150, 170, 36, 64, 0xFFFFFF, period = 20, phase = 0, ellipse = true))
            layers.add(l.layer(150, 176, 30, 50, 0xFFFFFF, period = 20, phase = 1))
            layers.add(l.layer(230, 196, 28, 40, 0xF0F0F0))
            layers.add(l.layer(270, 196, 28, 40, 0xF0F0F0, ellipse = true))
            layers.add(l.layer(0, 140, 360, 120, 0x202840))
            // card: some daubed cells, dark "digits" in the others
            for (r in 0 until 5) for (c in 0 until 5) {
                val x = 24 + 212 * c
                val y = 897 + 216 * r
                if ((r * 5 + c) % (5 + variant) == 3) {
                    layers.add(l.layer(x - 12, y - 45, 200, 200, 0xE07020, ellipse = true))
                } else {
                    layers.add(l.layer(x + 30, y + 6, 44, 90, 0x101820, ellipse = (r + c) % 2 == 0))
                    layers.add(l.layer(x + 100, y + 6, 40, 90, 0x182028, ellipse = c % 2 == 1))
                }
            }
            layers.add(l.layer(0, 840, 1080, 1110, 0xFCFCFC))
            // power-up bar and buttons
            layers.add(l.layer(40, 2020, 600, 90, 0xC040D0, noise = 10, flicker = true))
            layers.add(l.layer(700, 2020, 340, 110, if (variant == 0) 0x2040F0 else 0xD06020))
            return Scene(layers, 0x304050, 25)
        }
        return listOf(
            "noise" to noise, "header" to headerOnly,
            "game0" to game(0), "game1" to game(1), "game2" to game(2),
        )
    }

    private fun compare(name: String, src: String, scene: Scene, maxSleeps: Int, clickAt: Set<Int>) {
        val host = FakeHost(scene, maxSleeps, clickAt)
        val rt = Interp(host)
        val program = rt.compile(src)
        try {
            rt.run(program)
        } catch (e: ScriptError) {
            throw AssertionError("[$name] script failed: ${e.describe()}")
        }
        val expected = JsReference.run(src, scene, maxSleeps, clickAt, File(workDir, name))
        val actual = host.trace
        val n = minOf(expected.size, actual.size)
        for (i in 0 until n) {
            if (expected[i] != actual[i]) {
                val from = maxOf(0, i - 5)
                throw AssertionError(
                    "[$name] behaviour differs at step $i\n reference: ${expected.subList(from, minOf(expected.size, i + 3))}" +
                        "\n interpreter: ${actual.subList(from, minOf(actual.size, i + 3))}"
                )
            }
        }
        assertEquals("[$name] number of host calls", expected.size, actual.size)
        assertTrue("[$name] warnings: ${host.logs}", host.logs.isEmpty())
        val taps = actual.count { it.startsWith("tap") }
        val shows = actual.count { it.startsWith("overlay") }
        println("[$name] ${actual.size} host calls match (taps=$taps, overlay updates=$shows, pixels read=${host.pixelReads})")
    }

    @Test
    fun sampleScriptMatchesReference() {
        val path = System.getenv("RPA_SAMPLE_SCRIPT")
        assumeTrue("RPA_SAMPLE_SCRIPT not set", path != null && File(path).isFile)
        assumeTrue("node is not installed", JsReference.nodeAvailable())
        val src = File(path!!).readText()
        for ((name, scene) in scenes()) {
            compare(name, src, scene, 700, setOf(1, 420, 430))
        }
    }

    @Test
    fun builtInScriptMatchesReference() {
        assumeTrue("node is not installed", JsReference.nodeAvailable())
        val src = """
            fun C(n,v){var a=[];var k=0;while(k<n){a.push(v);k=k+1;}return a;}
            fun E(a,b){return(a-a%b)/b;}
            fun Ab(x){if(x<0){return 0-x;}return x;}
            var pts=[];var q=0;while(q<400){pts.push(Point(20+(q%20)*50,300+E(q,20)*90));q=q+1;}
            var hist=C(8,0);var prev=C(400,0);var tick=0;var total=0;
            var label=OnScreenText(10,10);label.clickable(true);label.setText("go");label.show();
            fun bucket(c){if(c==null){return 7;}var s=c.red()+c.green()*2+c.blue()%7;return E(s,128)%7;}
            fun step(){
              var cs=Color.getAll(pts);if(cs==null){return 0;}
              var changed=0;var i=0;
              while(i<400){var b=bucket(cs[i]);hist[b]=hist[b]+1;if(b!=prev[i]){changed=changed+1;}prev[i]=b;i=i+1;}
              return changed;
            }
            while(true){
              tick=tick+1;
              var ch=step();total=total+ch/3;
              if(ch>40 and tick%3==0 or ch==0){click(Point(100+ch%7*3,200+tick%11),CParam(1,30,0,20));}
              if(tick%17==0){var v=Region(tick,ch,50,40).readAsNumber(TParam.whitelist("0123456789"),-1);
                label.setText("t"+tick+" v"+v+" h"+hist[tick%8]+" "+(total-total%1));label.show();}
              if(label.getClickState()==1){wait(40);}
              wait(7);
            }
        """.trimIndent()
        for ((name, scene) in scenes()) compare("mini-$name", src, scene, 300, setOf(3, 50))
    }
}
