package com.rpa.engine

import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** Prints how fast a script's main loop runs. Informational: set RPA_SAMPLE_SCRIPT to use it. */
class SpeedTest {
    @Test
    fun mainLoopSpeed() {
        val path = System.getenv("RPA_SAMPLE_SCRIPT")
        assumeTrue("RPA_SAMPLE_SCRIPT not set", path != null && File(path).isFile)
        val src = File(path!!).readText()
        val layers = listOf(
            Scene.layer(0, 740, 1080, 60, 0x3050F0),
            Scene.layer(770, 490, 55, 120, 0x28C828),
            Scene.layer(850, 500, 44, 96, 0x101010, ellipse = true),
            Scene.layer(930, 500, 40, 96, 0x202020, ellipse = true),
            Scene.layer(820, 470, 200, 150, 0xFAFAFA),
            Scene.layer(0, 840, 1080, 1110, 0xFCFCFC),
        )
        val scene = Scene(layers, 0x304050, 25)
        for (round in 0 until 4) {
            val host = FakeHost(scene, 600, setOf(1))
            val rt = Interp(host)
            val t0 = System.nanoTime()
            val program = rt.compile(src)
            val t1 = System.nanoTime()
            rt.run(program)
            val t2 = System.nanoTime()
            val ticks = host.trace.count { it == "sleep 5" }
            println(
                "round $round: compile ${(t1 - t0) / 1_000_000} ms, run ${(t2 - t1) / 1_000_000} ms for $ticks loop ticks " +
                    "(${"%.2f".format((t2 - t1) / 1e6 / maxOf(ticks, 1))} ms per tick, ${host.pixelReads} pixels)"
            )
        }
    }
}
