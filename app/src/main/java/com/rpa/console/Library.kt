package com.rpa.console

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.text.format.DateUtils
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

/**
 * The app's one [ScriptLibrary], plus what the console remembers about it: which script version
 * is loaded in the editor, and which scripts were run recently.
 */
object Library {
    private const val TAG = "RpaLibrary"
    private const val PREFS = "console"
    private const val KEY_PROJECT = "loaded_project"
    private const val KEY_SCRIPT = "loaded_script"
    private const val KEY_VERSION = "loaded_version"
    private const val KEY_RECENT = "recent"
    private const val MAX_RECENT = 5

    /** A version of a library script, loaded into the console's editor. */
    data class Loaded(val ref: ScriptLibrary.Ref, val version: Int)

    @Volatile private var library: ScriptLibrary? = null

    fun get(context: Context): ScriptLibrary {
        library?.let { return it }
        synchronized(this) {
            library?.let { return it }
            val root = File(context.applicationContext.filesDir, "library")
            val firstUse = !root.exists()
            val lib = ScriptLibrary(root)
            if (firstUse) keepOldScript(context, lib)
            library = lib
            return lib
        }
    }

    /**
     * Before projects existed the console kept a single script. On the first start of this
     * version, that script becomes "Script 1" in a "My scripts" project, so nothing is lost.
     */
    private fun keepOldScript(context: Context, lib: ScriptLibrary) {
        val old = ScriptStore.load(context)
        if (old.isBlank()) return
        try {
            val p = lib.createProject("My scripts")
            val s = lib.createScript(p.id, "Script 1", old, "Kept from the console")
            setLoaded(context, Loaded(s.ref, 1))
        } catch (e: Exception) {
            Log.w(TAG, "could not keep the old console script", e)
        }
    }

    // ----- the version loaded in the console --------------------------------------------------------

    fun loaded(context: Context): Loaded? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val p = prefs.getString(KEY_PROJECT, null) ?: return null
        val s = prefs.getString(KEY_SCRIPT, null) ?: return null
        return Loaded(ScriptLibrary.Ref(p, s), prefs.getInt(KEY_VERSION, 1))
    }

    fun setLoaded(context: Context, loaded: Loaded?) {
        val e = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        if (loaded == null) {
            e.remove(KEY_PROJECT).remove(KEY_SCRIPT).remove(KEY_VERSION)
        } else {
            e.putString(KEY_PROJECT, loaded.ref.projectId).putString(KEY_SCRIPT, loaded.ref.scriptId)
                .putInt(KEY_VERSION, loaded.version)
        }
        e.apply()
    }

    // ----- recently run -----------------------------------------------------------------------------

    fun recent(context: Context): List<ScriptLibrary.Ref> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_RECENT, "") ?: ""
        return raw.lines().mapNotNull { line ->
            val parts = line.split('/')
            if (parts.size == 2 && parts[0].isNotEmpty() && parts[1].isNotEmpty()) ScriptLibrary.Ref(parts[0], parts[1]) else null
        }
    }

    fun addRecent(context: Context, ref: ScriptLibrary.Ref) {
        val list = listOf(ref) + recent(context).filter { it != ref }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_RECENT, list.take(MAX_RECENT).joinToString("\n") { "${it.projectId}/${it.scriptId}" })
            .apply()
    }

    // ----- versions linked to text files ---------------------------------------------------------------

    /** The code to play, open or run, and a message for the user when there is something to say. */
    class Code(val text: String, val message: String?)

    /**
     * The code of a version. A version linked to a text file is read from that file, and its saved
     * copy refreshed; if the file cannot be read, the saved copy is used and the message says why.
     */
    fun codeFor(context: Context, lib: ScriptLibrary, ref: ScriptLibrary.Ref, number: Int): Code? {
        val v = lib.script(ref)?.versions?.firstOrNull { it.number == number } ?: return null
        val saved = lib.code(ref, number) ?: return null
        if (!v.linked) return Code(saved, null)
        return try {
            val text = readText(context, Uri.parse(v.link))
            if (lib.refreshLinkedCopy(ref, number, text)) Code(text, "v$number updated from ${v.linkName}") else Code(text, null)
        } catch (e: Exception) {
            Log.w(TAG, "could not read ${v.link}", e)
            Code(saved, "Could not read ${v.linkName} (${e.message ?: e.javaClass.simpleName}); using its last saved copy")
        }
    }

    /** Reads a text file the user picked. Refuses files over 2 MB and files that are not text. */
    fun readText(context: Context, uri: Uri): String {
        val input = context.contentResolver.openInputStream(uri) ?: throw IOException("the file cannot be opened")
        val bytes = input.use { stream ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = stream.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                if (out.size() > MAX_FILE_BYTES) throw IOException("the file is larger than 2 MB")
            }
            out.toByteArray()
        }
        if (bytes.any { it == 0.toByte() }) throw IOException("this is not a text file")
        return String(bytes, Charsets.UTF_8).removePrefix("\uFEFF")
    }

    /** The file's name as the user knows it, e.g. "farm.txt". */
    fun fileName(context: Context, uri: Uri): String {
        try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0)?.takeIf { it.isNotBlank() }?.let { return it }
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "no name for $uri", e)
        }
        return uri.lastPathSegment?.substringAfterLast('/')?.ifBlank { null } ?: "file"
    }

    /**
     * Keeps the right to read [uri] after the app restarts, which a link needs. Returns false when
     * the place the file came from does not allow it; the file can then only be copied.
     */
    fun keepAccess(context: Context, uri: Uri): Boolean = try {
        context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        true
    } catch (e: SecurityException) {
        Log.w(TAG, "cannot keep access to $uri", e)
        false
    }

    /** Gives back the right to read files no version links to any more. */
    fun releaseUnusedAccess(context: Context, lib: ScriptLibrary) {
        try {
            val used = lib.linkedFiles()
            for (p in context.contentResolver.persistedUriPermissions) {
                if (p.uri.toString() !in used) {
                    context.contentResolver.releasePersistableUriPermission(p.uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "could not release file access", e)
        }
    }

    private const val MAX_FILE_BYTES = 2 * 1024 * 1024

    // What a picked text file is used for.
    const val FILE_NEW_SCRIPT = "new_script"
    const val FILE_NEW_VERSION = "new_version"
    const val FILE_LINK = "link"

    /** Pick a file first, then choose the project to save it in as a new script (the console asks). */
    const val FILE_IMPORT = "import"

    /** Android's file picker, for one text file. */
    fun pickTextFileIntent(): Intent = Intent(Intent.ACTION_OPEN_DOCUMENT)
        .addCategory(Intent.CATEGORY_OPENABLE)
        .setType("*/*")
        .putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("text/*", "application/octet-stream", "application/javascript", "application/x-javascript"))

    /**
     * What [importFile] did: a message for the user, the script it touched (null on failure) and the
     * version it saved or linked (0 when none).
     */
    class Imported(val message: String, val ref: ScriptLibrary.Ref?, val version: Int = 0)

    /** A text file the user picked, read into memory, not saved anywhere yet. [link] is "" when it can only be copied. */
    class Picked(val name: String, val text: String, val link: String) {
        val linked: Boolean get() = link.isNotEmpty()
    }

    /** Reads a picked file and keeps the right to read it later when the place allows. Throws when it cannot be read. */
    fun readPicked(context: Context, uri: Uri): Picked {
        val text = readText(context, uri)
        val name = fileName(context, uri)
        val linked = keepAccess(context, uri)
        return Picked(name, text, if (linked) uri.toString() else "")
    }

    private fun howHint(context: Context, picked: Picked): String =
        if (picked.linked) context.getString(R.string.file_linked_hint, picked.name) else context.getString(R.string.file_copied_hint, picked.name)

    /** Saves [picked] as a new script (named after the file) in [projectId]. */
    fun importNewScript(context: Context, lib: ScriptLibrary, projectId: String, picked: Picked): Imported {
        val result = try {
            newScript(context, lib, projectId, picked)
        } catch (e: Exception) {
            Imported(context.getString(R.string.save_failed, e.message ?: e.javaClass.simpleName), null)
        }
        releaseUnusedAccess(context, lib)
        return result
    }

    private fun newScript(context: Context, lib: ScriptLibrary, projectId: String, picked: Picked): Imported {
        val name = picked.name
        val s = lib.createScript(projectId, name.substringBeforeLast('.').ifBlank { name }, picked.text,
            context.getString(R.string.from_name, name), picked.link, name)
        return Imported(context.getString(R.string.saved_as, "${s.name} v1") + " · " + howHint(context, picked), s.ref, 1)
    }

    /**
     * Uses a picked text file as a new script in [projectId] ([FILE_NEW_SCRIPT]), as a new version of
     * [scriptId] ([FILE_NEW_VERSION]), or as the file version [version] follows ([FILE_LINK]). The file
     * stays linked, so later edits to it are used, unless the place it came from does not allow a
     * lasting link; then it is copied once.
     */
    fun importFile(
        context: Context, lib: ScriptLibrary, purpose: String, projectId: String, scriptId: String?, version: Int, uri: Uri,
    ): Imported {
        val picked = try {
            readPicked(context, uri)
        } catch (e: Exception) {
            return Imported(context.getString(R.string.file_unreadable, e.message ?: e.javaClass.simpleName), null)
        }
        val text = picked.text
        val name = picked.name
        val linked = picked.linked
        val link = picked.link
        val how = howHint(context, picked)
        val result = try {
            when (purpose) {
                FILE_NEW_SCRIPT -> newScript(context, lib, projectId, picked)
                FILE_NEW_VERSION -> {
                    val ref = ScriptLibrary.Ref(projectId, scriptId ?: return Imported("No script chosen", null))
                    val r = lib.saveVersion(ref, text, context.getString(R.string.from_name, name), link, name)
                    if (!r.created && linked) lib.setLink(ref, r.number, link, name)
                    val what = if (r.created) context.getString(R.string.saved_as, "v${r.number}") else context.getString(R.string.no_changes, r.number)
                    Imported("$what · $how", ref, r.number)
                }
                else -> {
                    val ref = ScriptLibrary.Ref(projectId, scriptId ?: return Imported("No script chosen", null))
                    if (!linked) {
                        Imported(context.getString(R.string.cannot_link, name), null)
                    } else {
                        lib.setLink(ref, version, link, name)
                        val changed = lib.refreshLinkedCopy(ref, version, text)
                        Imported(context.getString(if (changed) R.string.linked_updated else R.string.linked_same, version, name), ref, version)
                    }
                }
            }
        } catch (e: Exception) {
            Imported(context.getString(R.string.save_failed, e.message ?: e.javaClass.simpleName), null)
        }
        releaseUnusedAccess(context, lib)
        return result
    }

    // ----- wording shared by the screens and the console -----------------------------------------------

    /** "Farm bot · v3" with its project: "Game A › Farm bot · v3". */
    fun label(lib: ScriptLibrary, loaded: Loaded): String? {
        val s = lib.script(loaded.ref) ?: return null
        val p = lib.project(loaded.ref.projectId) ?: return null
        return "${p.name} › ${s.name} · v${loaded.version}"
    }

    fun ago(time: Long): CharSequence =
        DateUtils.getRelativeTimeSpanString(time, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)

    fun size(bytes: Long): String = when {
        bytes < 1000 -> "$bytes B"
        bytes < 1_000_000 -> String.format(java.util.Locale.US, "%.1f KB", bytes / 1000.0)
        else -> String.format(java.util.Locale.US, "%.1f MB", bytes / 1_000_000.0)
    }
}
