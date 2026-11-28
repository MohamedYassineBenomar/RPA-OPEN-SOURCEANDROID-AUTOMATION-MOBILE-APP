package com.rpa.engine

import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Random

/** Whatever text ends up in the console, the engine must answer with a script error, never crash. */
class RobustnessTest {
    private val sample = """
        // sample covering most of the syntax
        var total = 0; var names = ["a", "b"]; var m = Map();
        fun add(a, b = 2) { return a + b; }
        class Box { var w = 1; init(v) { this.v = v; } get() { return this.v * this.w; } static make() { return Box(3); } }
        var sq = (x) => x * x;
        for (var i = 0; i < 4; i++) { if (i % 2 == 0) { continue; } total += add(i) + sq(i); }
        for (var n : names) { total = total + n.length(); }
        do { total--; } while (total > 100);
        var t = total > 3 ? "big" : 'small';
        while (true) { if (total >= 0 and !(total < 0) or false) { break; } }
        m.put("k", [1, 2, 3][1]); names[0] = Box.make().get() + names.size;
        print(t + " " + total + " " + m.get("k") + " " + names[0]);
        /* done */
    """.trimIndent()

    private fun attempt(src: String) {
        val host = FakeHost(null, maxSleeps = 50)
        val rt = Interp(host)
        val watchdog = Thread {
            try {
                Thread.sleep(300)
                rt.stop()
            } catch (_: InterruptedException) {
            }
        }
        watchdog.start()
        try {
            rt.run(rt.compile(src))
        } catch (e: ScriptError) {
            assertTrue("error without a message for: $src", !e.message.isNullOrEmpty())
            e.describe()
        } catch (e: Throwable) {
            fail("engine crashed with $e on script:\n$src")
        } finally {
            watchdog.interrupt()
            watchdog.join()
        }
    }

    @Test
    fun sampleRunsCleanly() {
        val logs = runScript(sample)
        assertTrue(logs.toString(), logs.size == 1 && logs[0].startsWith("big "))
    }

    @Test
    fun everyTruncationIsHandled() {
        for (cut in 0..sample.length) attempt(sample.substring(0, cut))
    }

    @Test
    fun randomDamageIsHandled() {
        val rnd = Random(42)
        val junk = "(){}[];,.+-*/%!=<>?:\"' \n&|#@\\x9"
        repeat(1500) {
            val sb = StringBuilder(sample)
            repeat(1 + rnd.nextInt(3)) {
                val at = rnd.nextInt(sb.length)
                when (rnd.nextInt(3)) {
                    0 -> sb.deleteCharAt(at)
                    1 -> sb.insert(at, junk[rnd.nextInt(junk.length)])
                    else -> sb.setCharAt(at, junk[rnd.nextInt(junk.length)])
                }
            }
            attempt(sb.toString())
        }
    }

    @Test
    fun wrongKindsOfValuesAreReportedNotThrown() {
        val snippets = listOf(
            "var a = null; a[0] = 1;", "var a = 5; a.push(1);", "var s = \"x\"; s.nope();", "print(1 < \"a\");",
            "var p = Point(1, 2); p.z;", "click(5);", "click(Point(1, 1), \"x\");", "Color(\"nope\");",
            "var a = [1]; a[-1] = 2;", "Color.getAll(5);", "Region(1, 1, 1, 1).click(\"img\");", "new 5;",
            "Math.floor(\"a\");", "var f = 3; f.x = 1;", "OnScreenText(1, 2).nope();", "Str.format(\"%d\", \"x\");",
            "var a = []; a.removeAt(3);", "for (var x : 5) {}", "\"abc\".split(\"(\");", "wait(\"soon\");",
            "class A {} var a = A(); a.missing();", "class A < 5 {}", "swipe([Point(1,1)]);", "this.x = 1;",
            "Touch.up();", "var m = Map(); m.nope();", "CParam.nope(1);", "TParam(1,2,3,4,5,6,7,8).nope();",
        )
        for (s in snippets) attempt(s)
    }
}
