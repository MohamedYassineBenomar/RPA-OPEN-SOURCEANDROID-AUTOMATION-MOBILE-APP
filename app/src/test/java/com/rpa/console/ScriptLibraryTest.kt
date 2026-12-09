package com.rpa.console

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ScriptLibraryTest {
    private val dir: File = Files.createTempDirectory("library-test").toFile()

    @After
    fun cleanUp() {
        dir.deleteRecursively()
    }

    private fun lib() = ScriptLibrary(File(dir, "library"))

    @Test
    fun projectsScriptsAndVersionsSurviveAReopen() {
        val lib = lib()
        val p = lib.createProject("Farm game")
        val s = lib.createScript(p.id, "Daily loop", "print(1);", "first try")
        assertEquals(1, s.versions.size)
        assertEquals(Saved(2, true), lib.saveVersion(s.ref, "print(2);", "faster"))
        assertEquals(Saved(3, true), lib.saveVersion(s.ref, "print(3);"))

        // A fresh instance reads the same files.
        val again = lib()
        val project = again.projects().single()
        assertEquals("Farm game", project.name)
        val script = project.scripts.single()
        assertEquals("Daily loop", script.name)
        assertEquals(listOf(3, 2, 1), script.versions.map { it.number })
        assertEquals("faster", script.versions[1].note)
        assertEquals("first try", script.versions[2].note)
        assertEquals("print(2);", again.code(script.ref, 2))
        assertEquals(3, script.toPlay?.number)
    }

    @Test
    fun savingUnchangedCodeDoesNotAddAVersion() {
        val lib = lib()
        val s = lib.createScript(lib.createProject("P").id, "S", "same")
        assertEquals(Saved(1, false), lib.saveVersion(s.ref, "same"))
        assertEquals(1, lib.script(s.ref)!!.versions.size)
    }

    @Test
    fun pinnedVersionIsPlayedUntilUnpinnedOrDeleted() {
        val lib = lib()
        val s = lib.createScript(lib.createProject("P").id, "S", "v1")
        lib.saveVersion(s.ref, "v2")
        lib.saveVersion(s.ref, "v3")
        assertTrue(lib.pin(s.ref, 2))
        assertEquals(2, lib.script(s.ref)!!.toPlay?.number)
        assertFalse("cannot pin a missing version", lib.pin(s.ref, 9))

        assertTrue(lib.deleteVersion(s.ref, 2))
        val after = lib.script(s.ref)!!
        assertEquals(0, after.pinned)
        assertEquals(3, after.toPlay?.number)

        assertTrue(lib.pin(s.ref, 1))
        assertTrue(lib.pin(s.ref, 0))
        assertEquals(3, lib.script(s.ref)!!.toPlay?.number)
    }

    @Test
    fun versionNumbersAreNeverReused() {
        val lib = lib()
        val s = lib.createScript(lib.createProject("P").id, "S", "a")
        lib.saveVersion(s.ref, "b")
        assertTrue(lib.deleteVersion(s.ref, 2))
        assertEquals(Saved(3, true), lib.saveVersion(s.ref, "c"))
        assertEquals(listOf(3, 1), lib.script(s.ref)!!.versions.map { it.number })
    }

    @Test
    fun theLastVersionCannotBeDeleted() {
        val lib = lib()
        val s = lib.createScript(lib.createProject("P").id, "S", "a")
        assertFalse(lib.deleteVersion(s.ref, 1))
        assertEquals("a", lib.code(s.ref, 1))
    }

    @Test
    fun namesStayUniqueAndClean() {
        val lib = lib()
        val a = lib.createProject("  Game\n A ")
        val b = lib.createProject("game a")
        assertEquals("Game A", a.name)
        assertEquals("game a (2)", b.name)
        assertEquals("Untitled", lib.createProject("   ").name)

        assertEquals("Script 1", lib.nextScriptName(a.id))
        val s1 = lib.createScript(a.id, lib.nextScriptName(a.id), "x")
        assertEquals("Script 1", s1.name)
        assertEquals("Script 2", lib.nextScriptName(a.id))
        assertEquals("script 1 (2)", lib.createScript(a.id, "script 1", "y").name)
        assertNotNull(lib.findScript(a.id, "SCRIPT 1"))

        assertTrue(lib.renameScript(s1.ref, "Boss fight"))
        assertEquals("Boss fight", lib.script(s1.ref)!!.name)
        assertTrue(lib.renameProject(a.id, "Game B"))
        assertEquals("Game B", lib.project(a.id)!!.name)
    }

    @Test
    fun renamingKeepsVersionsAndPin() {
        val lib = lib()
        val s = lib.createScript(lib.createProject("P").id, "S", "a")
        lib.saveVersion(s.ref, "b")
        lib.pin(s.ref, 1)
        lib.renameScript(s.ref, "T")
        val after = lib.script(s.ref)!!
        assertEquals(1, after.pinned)
        assertEquals(Saved(3, true), lib.saveVersion(s.ref, "c"))
    }

    @Test
    fun deletingRemovesFilesAndRefusesStrangeIds() {
        val lib = lib()
        val p = lib.createProject("P")
        val s = lib.createScript(p.id, "S", "a")
        assertFalse(lib.deleteScript(ScriptLibrary.Ref(p.id, "..")))
        assertFalse(lib.deleteProject(".."))
        assertTrue(lib.deleteScript(s.ref))
        assertNull(lib.script(s.ref))
        assertTrue(lib.deleteProject(p.id))
        assertTrue(lib.projects().isEmpty())
        assertTrue(File(dir, "library").isDirectory)
    }

    @Test
    fun notesCanBeChangedAndUnicodeCodeIsKept() {
        val lib = lib()
        val s = lib.createScript(lib.createProject("Jeu é"), "Écran ▶", "print(\"héllo ✓\");")
        assertTrue(lib.setNote(s.ref, 1, "works on the new map"))
        val again = lib()
        assertEquals("works on the new map", again.script(s.ref)!!.versions.single().note)
        assertEquals("print(\"héllo ✓\");", again.code(s.ref, 1))
        assertEquals("Jeu é", again.projects().single().name)
    }

    @Test
    fun brokenFilesAreSkipped() {
        val lib = lib()
        val p = lib.createProject("P")
        File(File(dir, "library"), "notaproject").mkdirs()
        File(File(File(dir, "library"), p.id), "zzzzzzzz").mkdirs() // a folder without script.properties
        assertEquals(1, lib.projects().size)
        assertTrue(lib.projects().single().scripts.isEmpty())
    }

    @Test
    fun linkedVersionsKeepTheirFileAndFollowIt() {
        val lib = lib()
        val p = lib.createProject("P")
        val uri = "content://com.example.files/document/farm.txt"
        val s = lib.createScript(p.id, "Farm", "print(1);", "From farm.txt", uri, "farm.txt")
        val v1 = lib.script(s.ref)!!.versions.single()
        assertTrue(v1.linked)
        assertEquals(uri, v1.link)
        assertEquals("farm.txt", v1.linkName)

        // The file changed: the saved copy follows it, without a new version.
        assertTrue(lib.refreshLinkedCopy(s.ref, 1, "print(2);"))
        assertFalse("same code is not rewritten", lib.refreshLinkedCopy(s.ref, 1, "print(2);"))
        assertEquals("print(2);", lib.code(s.ref, 1))
        assertEquals(1, lib.script(s.ref)!!.versions.size)

        // A note change keeps the link; a reopened library still sees it.
        assertTrue(lib.setNote(s.ref, 1, "map 2"))
        val again = lib().script(s.ref)!!.versions.single()
        assertEquals(uri, again.link)
        assertEquals("map 2", again.note)
        assertEquals(setOf(uri), lib.linkedFiles())

        // Unlinked, it is an ordinary saved version again.
        assertTrue(lib.setLink(s.ref, 1, "", ""))
        val plain = lib.script(s.ref)!!.versions.single()
        assertFalse(plain.linked)
        assertEquals("", plain.linkName)
        assertFalse("unlinked versions never change", lib.refreshLinkedCopy(s.ref, 1, "print(3);"))
        assertEquals("print(2);", lib.code(s.ref, 1))
        assertTrue(lib.linkedFiles().isEmpty())
    }

    @Test
    fun aNewVersionCanBeLinkedAndAnOldOneLinkedLater() {
        val lib = lib()
        val s = lib.createScript(lib.createProject("P").id, "S", "a")
        assertEquals(Saved(2, true), lib.saveVersion(s.ref, "b", "From b.txt", "content://x/b", "b.txt"))
        assertTrue(lib.script(s.ref)!!.versions.first { it.number == 2 }.linked)
        assertFalse(lib.script(s.ref)!!.versions.first { it.number == 1 }.linked)
        assertTrue(lib.setLink(s.ref, 1, "content://x/a", "a.txt"))
        assertEquals("a.txt", lib.script(s.ref)!!.versions.first { it.number == 1 }.linkName)
        assertFalse(lib.setLink(s.ref, 7, "content://x/c", "c.txt"))
    }

    @Test
    fun listsSortNewestOrOldestFirst() {
        fun version(n: Int, saved: Long) = ScriptLibrary.Version(n, saved, "", 10)
        fun script(name: String, created: Long, vararg saved: Long) = ScriptLibrary.Script(
            "p", name.lowercase(), name, created, 0,
            saved.mapIndexed { i, t -> version(i + 1, t) }.sortedByDescending { it.number },
        )
        // "Old" was made first but saved again last; "Empty" never got a version (cannot happen on
        // disk, but its creation time counts); "b" and "A" were saved at the same moment.
        val old = script("Old", 100, 100, 900)
        val mid = script("Mid", 300, 500)
        val empty = script("Empty", 400)
        val b = script("b", 200, 600)
        val a = script("A", 200, 600)
        val scripts = listOf(mid, b, old, empty, a)
        assertEquals(listOf("Old", "A", "b", "Mid", "Empty"), ScriptLibrary.scriptsByDate(scripts, true).map { it.name })
        assertEquals(listOf("Empty", "Mid", "A", "b", "Old"), ScriptLibrary.scriptsByDate(scripts, false).map { it.name })

        val p1 = ScriptLibrary.Project("p1", "First", 50, listOf(mid))
        val p2 = ScriptLibrary.Project("p2", "Second", 60, listOf(old, b))
        val p3 = ScriptLibrary.Project("p3", "New and empty", 700, emptyList())
        val projects = listOf(p1, p2, p3)
        assertEquals(listOf("Second", "New and empty", "First"), ScriptLibrary.byDate(projects, true).map { it.name })
        assertEquals(listOf("First", "New and empty", "Second"), ScriptLibrary.byDate(projects, false).map { it.name })

        assertEquals(listOf(2, 1), ScriptLibrary.versionsByDate(old.versions, true).map { it.number })
        assertEquals(listOf(1, 2), ScriptLibrary.versionsByDate(old.versions, false).map { it.number })

        // Real files: the script saved last comes first.
        val lib = lib()
        val p = lib.createProject("Mine")
        val first = lib.createScript(p, "Zed", "print(1);")
        Thread.sleep(5)
        lib.createScript(p, "Alpha", "print(2);")
        Thread.sleep(5)
        lib.saveVersion(first.ref, "print(3);")
        val names = ScriptLibrary.scriptsByDate(lib.project(p.id)!!.scripts, true).map { it.name }
        assertEquals(listOf("Zed", "Alpha"), names)
        assertEquals(listOf("Alpha", "Zed"), lib.project(p.id)!!.scripts.map { it.name })
    }

    private fun ScriptLibrary.createScript(p: ScriptLibrary.Project, name: String, code: String) =
        createScript(p.id, name, code)

    private fun Saved(number: Int, created: Boolean) = ScriptLibrary.Saved(number, created)
}

class ScreenRecorderSizeTest {
    @org.junit.Test
    fun videoSizeKeepsTheShapeWithinWhatEncodersAccept() {
        org.junit.Assert.assertEquals(Pair(864, 1920), ScreenRecorder.videoSize(1080, 2400))
        org.junit.Assert.assertEquals(Pair(1920, 864), ScreenRecorder.videoSize(2400, 1080))
        org.junit.Assert.assertEquals(Pair(720, 1280), ScreenRecorder.videoSize(720, 1280))
        val (w, h) = ScreenRecorder.videoSize(1440, 3200)
        org.junit.Assert.assertTrue(w % 16 == 0 && h % 16 == 0 && w <= 1088 && h <= 1920)
    }
}

class ShotIntervalTest {
    @org.junit.Test
    fun intervalsAreWrittenAsPeopleSayThem() {
        org.junit.Assert.assertEquals("0.5 s", AppSettings.intervalLabel(500))
        org.junit.Assert.assertEquals("1 s", AppSettings.intervalLabel(1_000))
        org.junit.Assert.assertEquals("2.5 s", AppSettings.intervalLabel(2_500))
        org.junit.Assert.assertEquals("30 s", AppSettings.intervalLabel(30_000))
        org.junit.Assert.assertEquals("2 min", AppSettings.intervalLabel(120_000))
        org.junit.Assert.assertEquals("1 min 30 s", AppSettings.intervalLabel(90_000))
    }

    @org.junit.Test
    fun typedSecondsAreReadOrRefused() {
        org.junit.Assert.assertEquals(2_000L, AppSettings.parseInterval("2"))
        org.junit.Assert.assertEquals(500L, AppSettings.parseInterval(" 0.5 "))
        org.junit.Assert.assertEquals(1_500L, AppSettings.parseInterval("1,5"))
        org.junit.Assert.assertEquals(10_000L, AppSettings.parseInterval("10 s"))
        org.junit.Assert.assertEquals(3_600_000L, AppSettings.parseInterval("3600"))
        org.junit.Assert.assertNull("too short", AppSettings.parseInterval("0.2"))
        org.junit.Assert.assertNull("too long", AppSettings.parseInterval("4000"))
        org.junit.Assert.assertNull(AppSettings.parseInterval("abc"))
        org.junit.Assert.assertNull(AppSettings.parseInterval(""))
        org.junit.Assert.assertNull(AppSettings.parseInterval("NaN"))
    }
}

class ScreenshotNameTest {
    @org.junit.Test
    fun namesAreSafeFileNames() {
        fun name(n: String?) = ScriptScreenshots.fileName(n, now = 0L)
        org.junit.Assert.assertEquals("bingo win.png", name("bingo win"))
        org.junit.Assert.assertEquals("card.jpg", name("card.jpg"))
        org.junit.Assert.assertEquals("Card.PNG", name("Card.PNG"))
        org.junit.Assert.assertEquals("a_b_c_.png", name("a/b:c?"))
        org.junit.Assert.assertEquals("hidden.png", name("  ..hidden.  "))
        org.junit.Assert.assertEquals(104, name("x".repeat(300)).length)
        val auto = name(null)
        org.junit.Assert.assertTrue(auto, Regex("""Screenshot \d{4}-\d\d-\d\d \d\d\.\d\d\.\d\d\.\d{3}\.png""").matches(auto))
        org.junit.Assert.assertEquals(auto, name("  "))
        org.junit.Assert.assertEquals(auto, name("..."))
    }
}

class AutoTouchSettingTest {
    private val pkg = "com.rpa.console"
    private val cls = "com.rpa.console.TouchService"

    @Test
    fun switchesOnlyOurServiceOnOrOffAndKeepsTheOthers() {
        assertEquals("$pkg/$cls", AutoTouch.servicesWith(null, pkg, cls, true))
        assertEquals("$pkg/$cls", AutoTouch.servicesWith("", pkg, cls, true))
        assertEquals("", AutoTouch.servicesWith(null, pkg, cls, false))
        // Others stay, in their order; ours is not listed twice, in either of its spellings.
        assertEquals(
            "a.b/a.b.Svc:x.y/.Other:$pkg/$cls",
            AutoTouch.servicesWith("a.b/a.b.Svc:$pkg/.TouchService:x.y/.Other", pkg, cls, true),
        )
        assertEquals(
            "a.b/a.b.Svc:x.y/.Other",
            AutoTouch.servicesWith("a.b/a.b.Svc:$pkg/$cls::x.y/.Other", pkg, cls, false),
        )
        assertEquals("a.b/a.b.Svc", AutoTouch.servicesWith("a.b/a.b.Svc:$pkg/.TouchService", pkg, cls, false))
        // Another app's service with a similar name is not ours.
        assertEquals("com.rpa.console2/$cls:$pkg/$cls", AutoTouch.servicesWith("com.rpa.console2/$cls", pkg, cls, true))
    }
}
