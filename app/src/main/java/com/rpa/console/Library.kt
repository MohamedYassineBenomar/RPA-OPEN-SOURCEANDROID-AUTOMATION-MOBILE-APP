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
