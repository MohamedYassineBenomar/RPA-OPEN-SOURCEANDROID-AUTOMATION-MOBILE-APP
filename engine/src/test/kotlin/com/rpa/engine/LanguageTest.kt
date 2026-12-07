package com.rpa.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class LanguageTest {
    private fun out(src: String): String = runScript(src).joinToString("|")

    private fun failure(src: String): ScriptError {
        try {
            runScript(src)
        } catch (e: ScriptError) {
            return e
        }
        fail("expected the script to fail: $src")
        throw IllegalStateException()
    }

    @Test
    fun numbersAreFloatingPointAndPrintWithoutTrailingZero() {
        assertEquals("3.5|3|1|-1|2|0.5", out("print(7/2); print(6/2); print(7%3); print(-7%3); print(1e0+1); print(.5);"))
        assertEquals("255|10", out("print(0xFF); print(2+2*4);"))
        assertEquals("7 ok", out("""print(3+4+" ok");"""))
        assertEquals("a12", out("""print("a"+1+2);"""))
    }

    @Test
    fun screenshotsOfTheScreenOrARegion() {
        val host = FakeHost(null)
        val logs = runScript(
            """
            print(screenshot());
            print(screenshot("bingo win"));
            print(Region(10.4, 20.6, 300, 40).screenshot("card 1"));
            ScreenCapture.screenshot("  ");
            print(ScreenCapture.stop() && ScreenCapture.isRunning());
            """,
            host,
        )
        assertEquals(listOf("Pictures/auto.png", "Pictures/bingo win.png", "Pictures/card 1.png", "true"), logs)
        assertEquals(
            listOf(
                "screenshot 0 0 ${Scene.W} ${Scene.H} -",
                "screenshot 0 0 ${Scene.W} ${Scene.H} bingo win",
                "screenshot 10 21 300 40 card 1",
                "screenshot 0 0 ${Scene.W} ${Scene.H} -",
            ),
            host.trace.filter { it.startsWith("screenshot") },
        )
        assertTrue(failure("Region(5, 5, 0, 10).screenshot();").message!!.contains("empty"))
        // A host that cannot save pictures says so.
        val plain = object : ScriptHost by FakeHost(null) {
            override fun saveScreenshot(x: Int, y: Int, w: Int, h: Int, name: String?): String? =
                super.saveScreenshot(x, y, w, h, name)
        }
        try {
            val rt = Interp(plain)
            rt.run(rt.compile("screenshot();"))
            fail("expected an error")
        } catch (e: ScriptError) {
            assertTrue(e.message, e.message!!.contains("cannot be saved"))
        }
    }

    @Test
    fun countingWithXEqualsXPlusConstant() {
        // Local and global counters, fractions, large and negative steps, text, and ++x / x += c.
        assertEquals("10|10|2.5|-3|100005|a12|b1|7|7|3", out(
            """
            var g = 0;
            fun loop() { var k = 0; while (k < 10) { k = k + 1; g = g + 1; } print(k); print(g); }
            loop();
            var h = 0; h = h + 0.5; h = h + 2; print(h);
            var n = 2; n = n + -5; print(n);
            var big = 5; big = big + 100000; print(big);
            var s = "a"; s = s + 1; s = s + 2; print(s);
            fun t() { var u = "b"; u = u + 1; return u; } print(t());
            var p = 5; ++p; p += 1; print(p);
            fun q() { var v = 5; ++v; v += 1; return v; } print(q());
            fun outer() { var w = 1; var add = () => { w = w + 1; }; add(); add(); return w; } print(outer());
            """
        ))
        val e = failure("var z = null; z = z + 1;")
        assertTrue(e.message!!, e.message!!.contains("Cannot add"))
    }

    @Test
    fun integerDivisionIdiomUsedByMinifiedScripts() {
        assertEquals("3|0|12", out("fun E(a,b){return(a-a%b)/b;} print(E(7,2)); print(E(1,5)); print(E(799*3,188));"))
    }

    @Test
    fun onlyNullAndFalseAreFalsy() {
        assertEquals("zero|empty|no-null|no-false", out(
            """
            if (0) { print("zero"); }
            if ("") { print("empty"); }
            if (null) { print("null"); } else { print("no-null"); }
            if (false) { print("false"); } else { print("no-false"); }
            """
        ))
    }

    @Test
    fun logicalOperatorsShortCircuitAndReturnOperands() {
        assertEquals("b|a|null|1|true|false", out(
            """
            var hits = 0;
            fun hit() { hits = hits + 1; return true; }
            print(null or "b"); print("a" or "b"); print(null and hit()); print(hits + 1);
            print(1 < 2 and!false); print(1 > 2 or 2 > 3);
            """
        ))
        assertEquals("true|true", out("print(true && !false); print(false || true);"))
    }

    @Test
    fun minifiedSpacingParses() {
        assertEquals("-1|5|ok", out("""fun f(x){if(x<0){return-1;}return 0-x+10;}print(f(-3));print(f(5));var a=1;if(a==1 and!false){print("ok");}"""))
    }

    @Test
    fun whileForDoAndForEach() {
        assertEquals("10|10|3|abc|6", out(
            """
            var s = 0; var i = 0; while (i < 5) { s = s + i; i = i + 1; } print(s);
            var t = 0; for (var j = 0; j < 5; j++) { t += j; } print(t);
            var n = 0; do { n++; } while (n < 3); print(n);
            var w = ""; for (var ch : ["a", "b", "c"]) { w = w + ch; } print(w);
            var sum = 0; for (var k = 0; k < 10; k = k + 1) { if (k == 4) { break; } if (k % 2 == 1) { continue; } sum = sum + k + 1; } print(sum + 2);
            """
        ))
    }

    @Test
    fun arraysGrowIndexAndReportSize() {
        assertEquals("3|2|9|4|[1, 2, 9, 4]|4|1", out(
            """
            var a = [1, 2];
            print(a.push(3)); print(a[1]); a[2] = 9; print(a[2]); a[3] = 4; print(a.size);
            print(a); print(a.pop()); print(a.removeAt(0) - 1);
            """
        ))
        assertEquals("true|2|x-y", out("""var a=["x","y"]; print(a.contains("y")); print(a.size); print(a.join("-"));"""))
    }

    @Test
    fun readingPastTheEndGivesNullAndAWarning() {
        val host = FakeHost(null)
        val logs = runScript("var a=[1]; var v=a[5]; print(v==null);", host)
        assertEquals(2, logs.size)
        assertTrue(logs[0], logs[0].startsWith("Warning (line 1, column"))
        assertEquals("true", logs[1])
    }

    @Test
    fun stringsBehaveLikeJavaStrings() {
        assertEquals("b|3|true|el|HELLO|2|a,b|true", out(
            """
            var s = "abc"; print(s.charAt(1)); print(s.length()); print(s.charAt(0) == "a");
            print("hello".subString(1, 3)); print("hello".toUpperCase()); print("hello".indexOf("l"));
            print("a b".split(" ").join(",")); print("x" != "y");
            """
        ))
        assertEquals("it's|tab\there", out("print('it\\'s'); print(\"tab\\there\");"))
    }

    @Test
    fun functionsRecurseCloseOverVariablesAndTakeDefaults() {
        assertEquals("120|3|7|null|15", out(
            """
            fun fact(n) { if (n < 2) { return 1; } return n * fact(n - 1); } print(fact(5));
            fun counter() { var c = 0; fun inc() { c = c + 1; return c; } return inc; }
            var f = counter(); f(); f(); print(f());
            fun add(a, b = 5) { return a + b; } print(add(2));
            fun nothing() {} print(nothing());
            var twice = (x) => x * 2; var plus = (a, b) => { return a + b; }; print(plus(twice(5), 5));
            """
        ))
    }

    @Test
    fun functionsMayBeUsedBeforeTheyAreDefinedAndSeeLaterGlobals() {
        assertEquals("42|9", out("print(later()); fun later() { return 42; } fun useG() { return g + 1; } var g = 8; print(useG());"))
    }

    @Test
    fun blockScopedVariablesShadowOuterOnes() {
        assertEquals("inner|outer|2", out(
            """
            var a = "outer"; { var a = "inner"; print(a); } print(a);
            var n = 0; var i = 0; while (i < 2) { var t = 0; t = t + 1; n = n + t; i = i + 1; } print(n);
            """
        ))
    }

    @Test
    fun classesHaveInitFieldsMethodsAndStatics() {
        assertEquals("3|4|5|7|9", out(
            """
            class Vec {
              var tag = 7;
              init(x, y) { this.x = x; this.y = y; }
              len2() { return this.x * this.x + this.y * this.y; }
              static make(v) { return Vec(v, v); }
            }
            var v = new Vec(3, 4); print(v.x); print(v.y); print(Math.sqrt(v.len2())); print(v.tag);
            print(Vec.make(3).x * 3);
            """
        ))
    }

    @Test
    fun compoundAssignmentAndIncrement() {
        assertEquals("5|6|6|8|3|2|12", out(
            """
            var a = 5; print(a++); print(a); print(a--  + 0); a += 3; print(a);
            var arr = [1, 2]; arr[0] += 2; print(arr[0]); print(arr[1]++); arr[1] *= 4; print(arr[1]);
            """
        ))
    }

    @Test
    fun ternaryAndComparisons() {
        assertEquals("yes|no|true|false|true", out("""print(1<2?"yes":"no"); print(null==0?"yes":"no"); print(null==null); print("1"==1); print("a"<"b");"""))
    }

    @Test
    fun mathNumAndStrHelpers() {
        assertEquals("3|4|2|8|42|-1|7|a-b|3 items", out(
            """
            print(Math.floor(3.7)); print(Math.round(3.5)); print(Math.abs(-2)); print(Math.pow(2, 3));
            print(Num.parse("42", -1)); print(Num.parse("x", -1)); print(Math.max(3, 7, 5));
            print(Str.join("-", ["a", "b"])); print(Str.format("%d items", 3));
            """
        ))
    }

    @Test
    fun syntaxErrorsReportLineAndColumn() {
        val e = try {
            Interp(FakeHost(null)).compile("var a = 1;\nvar b = (2 + ;\n")
            null
        } catch (x: ScriptError) {
            x
        }
        assertTrue(e != null)
        assertEquals(2, e!!.line)
        assertEquals(14, e.col)
        assertTrue(e.describe(), e.describe().contains("Expected an expression"))
    }

    @Test
    fun runtimeErrorsNameTheProblemAndTheCallChain() {
        val e = failure("fun inner(x) { return x - 1; }\nfun outer() { return inner(null); }\nouter();")
        assertEquals(1, e.line)
        val text = e.describe()
        assertTrue(text, text.contains("Expected a number here but got null"))
        assertTrue(text, text.contains("inner() called at line 2"))
        assertTrue(text, text.contains("outer() called at line 3"))
    }

    @Test
    fun usefulMessagesForCommonMistakes() {
        assertTrue(failure("print(missing);").describe().contains("Undefined variable 'missing'"))
        assertTrue(failure("var x = 5; x();").describe().contains("'x' is a number, not a function"))
        assertTrue(failure("var c = null; c.red();").describe().contains("Cannot call 'red' on null"))
        assertTrue(failure("var t = Template(1);").describe().contains("does not support yet"))
        assertTrue(failure("fun r() { return r(); } r();").describe().contains("Too much recursion"))
    }

    @Test
    fun stopRequestEndsAnEndlessLoop() {
        val host = FakeHost(null)
        val rt = Interp(host)
        val program = rt.compile("var n = 0; while (true) { n = n + 1; }")
        val t = Thread { Thread.sleep(150); rt.stop() }
        t.start()
        val finished = rt.run(program)
        t.join()
        assertFalse(finished)
    }

    @Test
    fun sysStopEndsTheScriptQuietly() {
        val host = FakeHost(null)
        val rt = Interp(host)
        assertFalse(rt.run(rt.compile("""print("a"); Sys.stop(); print("b");""")))
        assertEquals(listOf("a"), host.logs)
    }

    @Test
    fun clickUsesCParamTimings() {
        val host = FakeHost(null)
        runScript(
            """
            click(Point(10, 20), CParam(2, 40, 15, 50));
            click(Point(1, 2));
            click(Point(5, 6), CParam.hold(30).waitNext(0));
            click(Point(7, 8), 2);
            """, host
        )
        assertEquals(
            listOf(
                "tap 10 20 40", "sleep 15", "tap 10 20 40", "sleep 50",
                "tap 1 2 1", "sleep 100",
                "tap 5 6 30",
                "tap 7 8 1", "tap 7 8 1", "sleep 100",
            ), host.trace
        )
    }

    @Test
    fun onScreenTextShowsOnDemandAndReportsClicksOnce() {
        val host = FakeHost(null, clickAt = setOf(2))
        val logs = runScript(
            """
            var t = OnScreenText(40, 2062); t.setTextSize(22); t.setText(" START ");
            t.setTextColor(Color("#000000")); t.setBackgroundColor(Color("#FFD700")); t.clickable(true);
            print(t.getClickState()); t.show(); print(t.getClickState()); print(t.getClickState()); print(t.getClickState());
            t.setText("x"); t.show();
            """, host
        )
        assertEquals(listOf("0", "0", "1", "0"), logs)
        assertEquals(listOf("overlay  START ", "overlay x"), host.trace)
    }

    @Test
    fun colorsReadFromTheScreenAndCompare() {
        val scene = Scene(listOf(Scene.layer(0, 0, 10, 10, 0x3050F0)), 0xFFFFFF, 0)
        val host = FakeHost(scene)
        val logs = runScript(
            """
            var c = Color.get(Point(5, 5)); print(c.red()); print(c.green()); print(c.blue());
            var all = Color.getAll([Point(5, 5), Point(50, 50), Point(-1, 0)]);
            print(all.size); print(all[1].red()); print(all[2] == null);
            print(c.isSame("#3050F0")); print(c.isSame(Color("#FFFFFF"))); print(Color("#FFD700").green());
            print(Color.getAll(Region(8, 8, 4, 2)).size);
            """, host
        )
        assertEquals(listOf("48", "80", "240", "3", "255", "true", "true", "false", "215", "8"), logs)
    }

    @Test
    fun readAsNumberFiltersAndFallsBack() {
        val host = FakeHost(null)
        val logs = runScript(
            """
            print(Region(1, 1, 50, 40).readAsNumber(TParam.whitelist("0123456789"), -1));
            print(Region(0, 0, 50, 40).readAsNumber("0123456789", -1));
            print(Region(1, 1, 50, 40).readAsString());
            """, host
        )
        // FakeHost reads (x*7 + y*13 + calls*31) % 90 and fails when that is a multiple of five.
        assertEquals(listOf("51", "62", "23"), logs)
    }
}
