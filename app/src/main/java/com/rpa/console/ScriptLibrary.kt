package com.rpa.console

import java.io.File
import java.io.IOException
import java.util.Properties
import kotlin.random.Random

/**
 * The user's projects, the scripts in each project, and every saved version of each script.
 *
 * Everything is kept as plain files under [root]:
 *
 *     <root>/<project id>/project.properties            name, created
 *     <root>/<project id>/<script id>/script.properties  name, created, pinned version, next number
 *     <root>/<project id>/<script id>/v<n>.txt           the code of version n
 *     <root>/<project id>/<script id>/v<n>.properties    when version n was saved, its note, and
 *                                                        the text file it is linked to, if any
 *
 * A saved version never changes: editing a script means saving a new version. The exception is a
 * version linked to a text file: it follows that file, and its saved copy is refreshed from it.
 * Folder names are ids, so renaming never moves files. Only java.io is used, so this class is
 * tested on the JVM; reading linked files is the app's job.
 */
class ScriptLibrary(val root: File) {

    /** Points at one script. */
    data class Ref(val projectId: String, val scriptId: String)

    class Project(val id: String, val name: String, val created: Long, val scripts: List<Script>) {
        /** When something in the project last changed. */
        val updated: Long get() = scripts.maxOfOrNull { it.updated } ?: created
    }

    class Script(
        val projectId: String,
        val id: String,
        val name: String,
        val created: Long,
        /** The version Play uses; 0 means "always the newest". */
        val pinned: Int,
        /** Newest first. */
        val versions: List<Version>,
    ) {
        val ref: Ref get() = Ref(projectId, id)
        val latest: Version? get() = versions.firstOrNull()

        /** The version Play runs: the pinned one if it still exists, otherwise the newest. */
        val toPlay: Version? get() = versions.firstOrNull { it.number == pinned } ?: latest
        val updated: Long get() = latest?.saved ?: created
    }

    class Version(
        val number: Int,
        val saved: Long,
        val note: String,
        val length: Long,
        /** Where the linked text file is (an Android content URI), or "" when not linked. */
        val link: String = "",
        /** The linked file's name, for display. */
        val linkName: String = "",
    ) {
        val linked: Boolean get() = link.isNotEmpty()
    }

    /** What [saveVersion] did: [created] is false when the code was the same as the newest version. */
    data class Saved(val number: Int, val created: Boolean)

    init {
        root.mkdirs()
    }

    // ----- reading ------------------------------------------------------------------------------

    /** All projects, sorted by name. */
    @Synchronized
    fun projects(): List<Project> =
        dirs(root).mapNotNull { readProject(it) }.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })

    @Synchronized
    fun project(id: String): Project? = readProject(File(root, id))

    @Synchronized
    fun script(ref: Ref): Script? = readScript(ref.projectId, File(File(root, ref.projectId), ref.scriptId))

    /** The code of one version, or null if it does not exist. */
    @Synchronized
    fun code(ref: Ref, number: Int): String? {
        val f = versionFile(ref, number, ".txt")
        return if (f.isFile) f.readText(Charsets.UTF_8) else null
    }

    @Synchronized
    fun findScript(projectId: String, name: String): Script? =
        project(projectId)?.scripts?.firstOrNull { it.name.equals(clean(name), ignoreCase = true) }

    /** "Script 1", "Script 2", ...: the first such name not used in the project. */
    @Synchronized
    fun nextScriptName(projectId: String): String {
        val used = project(projectId)?.scripts?.map { it.name.lowercase() }?.toHashSet() ?: hashSetOf()
        var n = 1
        while ("script $n" in used) n++
        return "Script $n"
    }

    // ----- projects -----------------------------------------------------------------------------

    @Synchronized
    fun createProject(name: String): Project {
        val taken = projects().map { it.name }
        val id = newId(root)
        val dir = File(root, id)
        if (!dir.mkdirs()) throw IOException("could not create $dir")
        val now = System.currentTimeMillis()
        writeProps(File(dir, PROJECT_FILE), mapOf("name" to unique(clean(name), taken), "created" to now.toString()))
        return readProject(dir) ?: throw IOException("could not read the new project")
    }

    @Synchronized
    fun renameProject(id: String, name: String): Boolean {
        val p = project(id) ?: return false
        val taken = projects().filter { it.id != id }.map { it.name }
        writeProps(File(File(root, id), PROJECT_FILE), mapOf("name" to unique(clean(name), taken), "created" to p.created.toString()))
        return true
    }

    @Synchronized
    fun deleteProject(id: String): Boolean {
        val dir = File(root, id)
        if (!isId(id) || !File(dir, PROJECT_FILE).isFile) return false
        return dir.deleteRecursively()
    }

    // ----- scripts ------------------------------------------------------------------------------

    /** Creates a script whose first version is [code], optionally linked to a text file. */
    @Synchronized
    fun createScript(
        projectId: String, name: String, code: String, note: String = "", link: String = "", linkName: String = "",
    ): Script {
        val p = project(projectId) ?: throw IOException("no such project")
        val id = newId(File(root, projectId))
        val dir = File(File(root, projectId), id)
        if (!dir.mkdirs()) throw IOException("could not create $dir")
        val now = System.currentTimeMillis()
        writeScriptProps(dir, unique(clean(name), p.scripts.map { it.name }), now, pinned = 0, next = 2)
        writeVersion(dir, 1, code, note, now, link, linkName)
        return readScript(projectId, dir) ?: throw IOException("could not read the new script")
    }

    @Synchronized
    fun renameScript(ref: Ref, name: String): Boolean {
        val s = script(ref) ?: return false
        val others = project(ref.projectId)?.scripts?.filter { it.id != ref.scriptId }?.map { it.name } ?: emptyList()
        writeScriptProps(scriptDir(ref), unique(clean(name), others), s.created, s.pinned, nextNumber(ref))
        return true
    }

    @Synchronized
    fun deleteScript(ref: Ref): Boolean {
        if (!isId(ref.projectId) || !isId(ref.scriptId)) return false
        val dir = scriptDir(ref)
        if (!File(dir, SCRIPT_FILE).isFile) return false
        return dir.deleteRecursively()
    }

    /** Chooses the version Play runs; 0 means "always the newest". */
    @Synchronized
    fun pin(ref: Ref, number: Int): Boolean {
        val s = script(ref) ?: return false
        if (number != 0 && s.versions.none { it.number == number }) return false
        writeScriptProps(scriptDir(ref), s.name, s.created, number, nextNumber(ref))
        return true
    }

    // ----- versions -----------------------------------------------------------------------------

    /**
     * Saves [code] as the script's next version, unless it is identical to the newest one. The new
     * version can be linked to a text file ([link], [linkName]).
     */
    @Synchronized
    fun saveVersion(ref: Ref, code: String, note: String = "", link: String = "", linkName: String = ""): Saved {
        val s = script(ref) ?: throw IOException("no such script")
        val latest = s.latest
        if (latest != null && code(ref, latest.number) == code) return Saved(latest.number, false)
        val n = nextNumber(ref)
        val now = System.currentTimeMillis()
        writeVersion(scriptDir(ref), n, code, note, now, link, linkName)
        writeScriptProps(scriptDir(ref), s.name, s.created, s.pinned, n + 1)
        return Saved(n, true)
    }

    @Synchronized
    fun setNote(ref: Ref, number: Int, note: String): Boolean {
        val v = version(ref, number) ?: return false
        writeVersionMeta(scriptDir(ref), number, v.saved, note, v.link, v.linkName)
        return true
    }

    /** Links a version to a text file, or unlinks it when [link] is empty. The code is not changed. */
    @Synchronized
    fun setLink(ref: Ref, number: Int, link: String, linkName: String): Boolean {
        val v = version(ref, number) ?: return false
        writeVersionMeta(scriptDir(ref), number, v.saved, v.note, link, if (link.isEmpty()) "" else linkName)
        return true
    }

    /**
     * Replaces the saved copy of a linked version with what its file holds now. Returns false (and
     * changes nothing) when the version is not linked or the code is the same.
     */
    @Synchronized
    fun refreshLinkedCopy(ref: Ref, number: Int, code: String): Boolean {
        val v = version(ref, number) ?: return false
        if (!v.linked || code(ref, number) == code) return false
        writeAtomically(versionFile(ref, number, ".txt"), code.toByteArray(Charsets.UTF_8))
        return true
    }

    /** Every file a version is linked to, so the app knows which file permissions it still needs. */
    @Synchronized
    fun linkedFiles(): Set<String> =
        projects().flatMap { p -> p.scripts.flatMap { s -> s.versions.filter { it.linked }.map { it.link } } }.toSet()

    /** Deletes one version. The last remaining version cannot be deleted: delete the script instead. */
    @Synchronized
    fun deleteVersion(ref: Ref, number: Int): Boolean {
        val s = script(ref) ?: return false
        if (s.versions.size <= 1 || s.versions.none { it.number == number }) return false
        versionFile(ref, number, ".txt").delete()
        versionFile(ref, number, ".properties").delete()
        if (s.pinned == number) writeScriptProps(scriptDir(ref), s.name, s.created, 0, nextNumber(ref))
        return true
    }

    // ----- files --------------------------------------------------------------------------------

    private fun version(ref: Ref, number: Int): Version? = script(ref)?.versions?.firstOrNull { it.number == number }

    private fun scriptDir(ref: Ref) = File(File(root, ref.projectId), ref.scriptId)

    private fun versionFile(ref: Ref, number: Int, ext: String) = File(scriptDir(ref), "v$number$ext")

    private fun nextNumber(ref: Ref): Int {
        val props = readProps(File(scriptDir(ref), SCRIPT_FILE))
        val stored = props?.getProperty("next")?.toIntOrNull() ?: 1
        val highest = versionNumbers(scriptDir(ref)).maxOrNull() ?: 0
        return Math.max(stored, highest + 1)
    }

    private fun readProject(dir: File): Project? {
        if (!isId(dir.name)) return null
        val props = readProps(File(dir, PROJECT_FILE)) ?: return null
        val scripts = dirs(dir).mapNotNull { readScript(dir.name, it) }
            .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
        return Project(dir.name, props.getProperty("name") ?: "Project", props.long("created"), scripts)
    }

    private fun readScript(projectId: String, dir: File): Script? {
        if (!isId(projectId) || !isId(dir.name)) return null
        val props = readProps(File(dir, SCRIPT_FILE)) ?: return null
        val versions = versionNumbers(dir).sortedDescending().map { n ->
            val meta = readProps(File(dir, "v$n.properties"))
            val code = File(dir, "v$n.txt")
            Version(
                n, meta?.long("saved") ?: code.lastModified(), meta?.getProperty("note") ?: "", code.length(),
                meta?.getProperty("link") ?: "", meta?.getProperty("link_name") ?: "",
            )
        }
        return Script(
            projectId, dir.name, props.getProperty("name") ?: "Script", props.long("created"),
            props.getProperty("pinned")?.toIntOrNull() ?: 0, versions,
        )
    }

    private fun versionNumbers(dir: File): List<Int> =
        (dir.list() ?: emptyArray()).mapNotNull { VERSION_FILE.matchEntire(it)?.groupValues?.get(1)?.toIntOrNull() }

    private fun writeScriptProps(dir: File, name: String, created: Long, pinned: Int, next: Int) {
        writeProps(
            File(dir, SCRIPT_FILE),
            mapOf("name" to name, "created" to created.toString(), "pinned" to pinned.toString(), "next" to next.toString()),
        )
    }

    private fun writeVersion(dir: File, n: Int, code: String, note: String, saved: Long, link: String, linkName: String) {
        writeAtomically(File(dir, "v$n.txt"), code.toByteArray(Charsets.UTF_8))
        writeVersionMeta(dir, n, saved, note, link, linkName)
    }

    private fun writeVersionMeta(dir: File, n: Int, saved: Long, note: String, link: String, linkName: String) {
        val values = linkedMapOf("saved" to saved.toString(), "note" to note.trim())
        if (link.isNotEmpty()) {
            values["link"] = link
            values["link_name"] = linkName
        }
        writeProps(File(dir, "v$n.properties"), values)
    }

    private fun writeProps(file: File, values: Map<String, String>) {
        val p = Properties()
        for ((k, v) in values) p.setProperty(k, v)
        val out = java.io.ByteArrayOutputStream()
        p.store(out, null)
        writeAtomically(file, out.toByteArray())
    }

    private fun readProps(file: File): Properties? {
        if (!file.isFile) return null
        return try {
            Properties().apply { file.inputStream().use { load(it) } }
        } catch (e: IOException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    /**
     * Writes a whole file or nothing: the data goes to a temporary file, is flushed to the storage
     * chip, and only then takes the real name, so a crash or power cut never leaves half a script.
     */
    private fun writeAtomically(file: File, bytes: ByteArray) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        java.io.FileOutputStream(tmp).use { out ->
            out.write(bytes)
            out.flush()
            out.fd.sync()
        }
        if (!tmp.renameTo(file)) {
            tmp.delete()
            throw IOException("could not write $file")
        }
    }

    private fun Properties.long(key: String): Long = getProperty(key)?.toLongOrNull() ?: 0L

    companion object {
        private const val PROJECT_FILE = "project.properties"
        private const val SCRIPT_FILE = "script.properties"
        private val VERSION_FILE = Regex("v(\\d+)\\.txt")
        private val ID = Regex("[a-z0-9]{6,32}")

        private fun isId(s: String) = ID.matches(s)

        private fun dirs(parent: File): List<File> = parent.listFiles()?.filter { it.isDirectory } ?: emptyList()

        private fun newId(parent: File): String {
            while (true) {
                val id = java.lang.Long.toString(System.currentTimeMillis(), 36) +
                    java.lang.Long.toString(Random.nextLong(36L * 36 * 36 * 36), 36).padStart(4, '0')
                if (!File(parent, id).exists()) return id
            }
        }

        /** One line, trimmed, at most 80 characters; never empty. */
        fun clean(name: String): String {
            val s = name.replace(Regex("\\s+"), " ").trim().take(80)
            return s.ifEmpty { "Untitled" }
        }

        /**
         * Projects by when something in them last changed: newest first, or oldest first. Projects
         * changed at the same moment keep their name order.
         */
        fun byDate(projects: List<Project>, newestFirst: Boolean): List<Project> =
            projects.sortedWith(dateOrder(newestFirst, { it.updated }, { it.name }))

        /** Scripts by when their newest version was saved: newest first, or oldest first. */
        fun scriptsByDate(scripts: List<Script>, newestFirst: Boolean): List<Script> =
            scripts.sortedWith(dateOrder(newestFirst, { it.updated }, { it.name }))

        /** Versions newest first (as stored), or oldest first. */
        fun versionsByDate(versions: List<Version>, newestFirst: Boolean): List<Version> =
            if (newestFirst) versions.sortedByDescending { it.number } else versions.sortedBy { it.number }

        private fun <T> dateOrder(newestFirst: Boolean, time: (T) -> Long, name: (T) -> String): Comparator<T> {
            val oldestFirst = compareBy(time)
            return (if (newestFirst) oldestFirst.reversed() else oldestFirst).thenBy(String.CASE_INSENSITIVE_ORDER, name)
        }

        /** [name], or "name (2)", "name (3)", ... if a sibling already uses it. */
        fun unique(name: String, taken: Collection<String>): String {
            val used = taken.map { it.lowercase() }.toHashSet()
            if (name.lowercase() !in used) return name
            var n = 2
            while ("$name ($n)".lowercase() in used) n++
            return "$name ($n)"
        }
    }
}
