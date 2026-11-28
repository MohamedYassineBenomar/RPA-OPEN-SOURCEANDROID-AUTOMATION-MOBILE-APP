package com.rpa.console

import android.content.Context
import android.text.format.DateUtils
import android.util.Log
import java.io.File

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
