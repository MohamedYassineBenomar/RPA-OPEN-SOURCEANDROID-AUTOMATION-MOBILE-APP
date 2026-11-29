package com.rpa.console

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast

/**
 * Projects, the scripts in a project, and the versions of a script — one level per screen.
 * Play loads a version into the floating console (starting it if needed) and steps back so the
 * user can open the app to automate.
 */
class LibraryActivity : Activity() {
    private lateinit var lib: ScriptLibrary
    private lateinit var ui: Views
    private lateinit var list: LinearLayout
    private var projectId: String? = null
    private var scriptId: String? = null
    private var playMessage: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        lib = Library.get(this)
        ui = Views(this)
        projectId = intent.getStringExtra(EXTRA_PROJECT)
        scriptId = intent.getStringExtra(EXTRA_SCRIPT)
        list = ui.column(20)
        setContentView(ScrollView(this).apply {
            setBackgroundColor(getColor(R.color.bg))
            fitsSystemWindows = true
            isFillViewport = true
            addView(list)
        })
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    private fun render() {
        list.removeAllViews()
        val pid = projectId
        val sid = scriptId
        when {
            pid != null && sid != null -> {
                val s = lib.script(ScriptLibrary.Ref(pid, sid))
                val p = lib.project(pid)
                if (s == null || p == null) finish() else renderScript(p, s)
            }
            pid != null -> lib.project(pid)?.let { renderProject(it) } ?: finish()
            else -> renderProjects()
        }
    }

    private fun add(v: View) = list.addView(v)

    private fun back(label: String) {
        add(ui.text("‹ $label", 15f, R.color.blue).apply {
            setPadding(0, ui.dp(4), ui.dp(24), ui.dp(12))
            setOnClickListener { finish() }
        })
    }

    private fun header(title: String, subtitle: String) {
        add(ui.title(title))
        add(ui.text(subtitle, 13f).apply { setPadding(0, ui.dp(4), 0, ui.dp(14)) })
    }

    private fun open(project: String, script: String? = null) {
        startActivity(Intent(this, LibraryActivity::class.java).putExtra(EXTRA_PROJECT, project).putExtra(EXTRA_SCRIPT, script))
    }

    // ----- projects -----------------------------------------------------------------------------

    private fun renderProjects() {
        back(getString(R.string.app_name))
        header(getString(R.string.projects_title), getString(R.string.projects_subtitle))
        add(ui.button(getString(R.string.new_project), Views.Kind.PRIMARY) {
            askName(getString(R.string.new_project), "", getString(R.string.create)) { name ->
                safely { open(lib.createProject(name).id) }
            }
        })
        add(ui.space(14))
        val projects = lib.projects()
        if (projects.isEmpty()) add(ui.text(getString(R.string.projects_empty)))
        for (p in projects) {
            val card = ui.card({ open(p.id) }) { projectMenu(p) }
            card.addView(ui.text(p.name, 16f, R.color.text, bold = true))
            val count = resources.getQuantityString(R.plurals.scripts, p.scripts.size, p.scripts.size)
            card.addView(ui.text("$count · ${getString(R.string.updated)} ${Library.ago(p.updated)}", 12f))
            add(card)
        }
        if (projects.isNotEmpty()) add(ui.text(getString(R.string.hold_for_more), 11f))
    }

    private fun projectMenu(p: ScriptLibrary.Project) {
        choose(p.name, listOf(getString(R.string.rename), getString(R.string.delete))) { i ->
            if (i == 0) {
                askName(getString(R.string.rename_project), p.name, getString(R.string.rename)) { safely { lib.renameProject(p.id, it); render() } }
            } else {
                confirm(
                    getString(R.string.delete_project_q, p.name),
                    resources.getQuantityString(R.plurals.delete_project_text, p.scripts.size, p.scripts.size),
                ) {
                    lib.deleteProject(p.id)
                    if (projectId == p.id) finish() else render()
                }
            }
        }
    }

    // ----- scripts in a project -------------------------------------------------------------------

    private fun renderProject(p: ScriptLibrary.Project) {
        back(getString(R.string.projects_title))
        header(p.name, resources.getQuantityString(R.plurals.scripts, p.scripts.size, p.scripts.size))
        add(ui.row(
            ui.button(getString(R.string.new_script), Views.Kind.PRIMARY) { newScript(p) },
            ui.button(getString(R.string.more)) { projectMenu(p) },
        ))
        add(ui.space(14))
        if (p.scripts.isEmpty()) add(ui.text(getString(R.string.scripts_empty)))
        for (s in p.scripts) {
            val card = ui.card({ open(p.id, s.id) }) { scriptMenu(s) }
            val texts = ui.column().apply {
                addView(ui.text(s.name, 16f, R.color.text, bold = true))
                addView(ui.text(scriptSummary(s), 12f))
            }
            texts.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            val play = ui.button("▶ " + getString(R.string.play_short), Views.Kind.PRIMARY, 38) { playScript(s) }
            play.contentDescription = getString(R.string.play_script, s.name)
            card.addView(ui.row(texts, play))
            add(card)
        }
    }

    private fun scriptSummary(s: ScriptLibrary.Script): String {
        val latest = s.latest?.number ?: 0
        val versions = resources.getQuantityString(R.plurals.versions, s.versions.size, s.versions.size)
        val play = if (s.pinned != 0 && s.toPlay?.number != latest) " · ${getString(R.string.plays_version, s.toPlay?.number ?: 0)}" else ""
        return "v$latest · $versions$play · ${Library.ago(s.updated)}"
    }

    private fun newScript(p: ScriptLibrary.Project) {
        val name = ui.input(getString(R.string.script_name), lib.nextScriptName(p.id))
        val code = ui.input(getString(R.string.paste_code_here), clipboardText() ?: "", multiLine = true, mono = true)
        val note = ui.input(getString(R.string.note_optional))
        ui.dialog()
            .setTitle(R.string.new_script)
            .setView(ui.dialogBody(ui.label(getString(R.string.script_name)), name, ui.label(getString(R.string.code)), code, ui.label(getString(R.string.note)), note))
            .setPositiveButton(R.string.save) { _, _ ->
                if (code.text.isBlank()) {
                    toast(getString(R.string.code_empty))
                } else safely {
                    val s = lib.createScript(p.id, name.text.toString(), code.text.toString(), note.text.toString())
                    toast(getString(R.string.saved_as, "${s.name} v1"))
                    render()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun scriptMenu(s: ScriptLibrary.Script) {
        choose(s.name, listOf(getString(R.string.rename), getString(R.string.delete))) { i ->
            if (i == 0) {
                askName(getString(R.string.rename_script), s.name, getString(R.string.rename)) { safely { lib.renameScript(s.ref, it); render() } }
            } else {
                confirm(
                    getString(R.string.delete_script_q, s.name),
                    resources.getQuantityString(R.plurals.delete_script_text, s.versions.size, s.versions.size),
                ) {
                    lib.deleteScript(s.ref)
                    if (scriptId == s.id) finish() else render()
                }
            }
        }
    }

    // ----- versions of a script ---------------------------------------------------------------------

    private fun renderScript(p: ScriptLibrary.Project, s: ScriptLibrary.Script) {
        back(p.name)
        header(s.name, "${p.name} · " + resources.getQuantityString(R.plurals.versions, s.versions.size, s.versions.size))
        val toPlay = s.toPlay
        if (toPlay != null) {
            add(ui.button("▶ " + getString(R.string.play_version, toPlay.number), Views.Kind.PRIMARY, 52) { playScript(s) }.apply {
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 17f)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(52))
            })
            val which = if (s.pinned != 0 && toPlay.number == s.pinned) getString(R.string.play_uses_pinned, toPlay.number)
            else getString(R.string.play_uses_newest)
            add(ui.text(which, 12f).apply { setPadding(0, ui.dp(8), 0, ui.dp(12)) })
        }
        add(ui.row(
            ui.button(getString(R.string.new_version)) { newVersion(s) },
            ui.button(getString(R.string.more)) { scriptMenu(s) },
        ))
        add(ui.space(14))
        for (v in s.versions) {
            val card = ui.card({ versionMenu(s, v) })
            val badges = buildList {
                if (v.number == s.latest?.number) add(getString(R.string.badge_newest))
                if (v.number == toPlay?.number) add("★ " + getString(R.string.badge_play))
            }.joinToString("  ·  ")
            val texts = ui.column().apply {
                addView(ui.text("v${v.number}" + if (badges.isEmpty()) "" else "   $badges", 15f, R.color.text, bold = true))
                addView(ui.text("${Library.ago(v.saved)} · ${Library.size(v.length)}", 12f))
                if (v.note.isNotBlank()) addView(ui.text(v.note, 13f, R.color.text).apply { setTypeface(typeface, Typeface.ITALIC) })
            }
            texts.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            val play = ui.button("▶", Views.Kind.SECONDARY, 38) { play(s, v.number) }
            play.contentDescription = getString(R.string.play_version, v.number)
            card.addView(ui.row(texts, play))
            add(card)
        }
        add(ui.text(getString(R.string.tap_version_for_more), 11f))
    }

    private fun newVersion(s: ScriptLibrary.Script) {
        val latestCode = s.latest?.let { lib.code(s.ref, it.number) } ?: ""
        val clip = clipboardText()
        val start = if (clip != null && clip != latestCode) clip else latestCode
        val code = ui.input(getString(R.string.paste_code_here), start, multiLine = true, mono = true)
        val note = ui.input(getString(R.string.note_optional))
        ui.dialog()
            .setTitle(getString(R.string.new_version_of, s.name))
            .setView(ui.dialogBody(ui.label(getString(R.string.new_version_hint)), code, ui.label(getString(R.string.note)), note))
            .setPositiveButton(R.string.save) { _, _ ->
                if (code.text.isBlank()) {
                    toast(getString(R.string.code_empty))
                    return@setPositiveButton
                }
                safely {
                    val r = lib.saveVersion(s.ref, code.text.toString(), note.text.toString())
                    toast(if (r.created) getString(R.string.saved_as, "v${r.number}") else getString(R.string.no_changes, r.number))
                    render()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun versionMenu(s: ScriptLibrary.Script, v: ScriptLibrary.Version) {
        val pinnedHere = s.pinned == v.number
        val actions = listOf(
            getString(R.string.play_version, v.number),
            if (pinnedHere) getString(R.string.unpin) else getString(R.string.pin, v.number),
            getString(R.string.view_code),
            getString(R.string.copy_code),
            getString(R.string.edit_note),
            getString(R.string.delete_version),
        )
        choose("v${v.number}", actions) { i ->
            when (i) {
                0 -> play(s, v.number)
                1 -> safely {
                    lib.pin(s.ref, if (pinnedHere) 0 else v.number)
                    render()
                }
                2 -> viewCode(s, v)
                3 -> {
                    getSystemService(ClipboardManager::class.java)
                        .setPrimaryClip(ClipData.newPlainText(s.name, lib.code(s.ref, v.number) ?: ""))
                    toast(getString(R.string.copied))
                }
                4 -> askName(getString(R.string.edit_note), v.note, getString(R.string.save), allowEmpty = true) {
                    safely {
                        lib.setNote(s.ref, v.number, it)
                        render()
                    }
                }
                5 -> if (s.versions.size <= 1) {
                    toast(getString(R.string.last_version))
                } else {
                    confirm(getString(R.string.delete_version_q, v.number), getString(R.string.delete_version_text)) {
                        lib.deleteVersion(s.ref, v.number)
                        render()
                    }
                }
            }
        }
    }

    private fun viewCode(s: ScriptLibrary.Script, v: ScriptLibrary.Version) {
        val code = lib.code(s.ref, v.number) ?: return
        val shown = if (code.length > 100_000) code.take(100_000) + "\n…" else code
        val body = ScrollView(this).apply {
            addView(ui.text(shown, 12f, R.color.text).apply {
                typeface = Typeface.MONOSPACE
                setTextIsSelectable(true)
                setPadding(ui.dp(20), ui.dp(8), ui.dp(20), ui.dp(8))
            })
        }
        ui.dialog().setTitle("${s.name} · v${v.number}").setView(body).setPositiveButton(android.R.string.ok, null).show()
    }

    // ----- playing ------------------------------------------------------------------------------

    private fun playScript(s: ScriptLibrary.Script) {
        val v = s.toPlay ?: return
        play(s, v.number)
    }

    /** Loads the version into the console and makes sure the console is on screen. */
    private fun play(s: ScriptLibrary.Script, number: Int) {
        val code = lib.code(s.ref, number) ?: return
        val loaded = Library.Loaded(s.ref, number)
        val replace = {
            ConsoleService.loadFromLibrary(this, loaded, code)
            Library.addRecent(this, s.ref)
            val message = getString(R.string.ready_to_run, "${s.name} v$number")
            if (ConsoleService.isRunning) {
                toast(message)
                moveTaskToBack(true)
            } else {
                playMessage = message
                ConsoleStarter.request(this)
            }
        }
        val unsaved = ConsoleService.unsavedLabel(this)
        if (unsaved != null && !(Library.loaded(this) == loaded && ScriptStore.load(this) == code)) {
            confirm(getString(R.string.replace_unsaved_q), getString(R.string.replace_unsaved_text, unsaved)) { replace() }
        } else {
            replace()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        ConsoleStarter.onResult(this, requestCode, resultCode, data, playMessage ?: getString(R.string.console_started))
    }

    // ----- small dialogs ------------------------------------------------------------------------

    private fun askName(title: String, value: String, positive: String, allowEmpty: Boolean = false, onOk: (String) -> Unit) {
        val input = ui.input(title, value)
        input.setSelection(input.text.length)
        ui.dialog()
            .setTitle(title)
            .setView(ui.dialogBody(input))
            .setPositiveButton(positive) { _, _ ->
                val text = input.text.toString().trim()
                if (text.isEmpty() && !allowEmpty) toast(getString(R.string.name_empty)) else onOk(text)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun confirm(title: String, message: String, onOk: () -> Unit) {
        ui.dialog().setTitle(title).setMessage(message)
            .setPositiveButton(R.string.yes_continue) { _, _ -> onOk() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun choose(title: String, items: List<String>, onPick: (Int) -> Unit) {
        ui.dialog().setTitle(title).setItems(items.toTypedArray()) { _, i -> onPick(i) }.show()
    }

    private fun clipboardText(): String? = try {
        val clip = getSystemService(ClipboardManager::class.java).primaryClip
        if (clip != null && clip.itemCount > 0) clip.getItemAt(0).coerceToText(this)?.toString()?.takeIf { it.isNotBlank() } else null
    } catch (e: RuntimeException) {
        null
    }

    private fun toast(text: CharSequence) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    /** Runs a change to the library, reporting a failure (such as a full storage) instead of crashing. */
    private fun safely(action: () -> Unit) {
        try {
            action()
        } catch (e: Exception) {
            toast(getString(R.string.save_failed, e.message ?: e.javaClass.simpleName))
            render()
        }
    }

    companion object {
        const val EXTRA_PROJECT = "project"
        const val EXTRA_SCRIPT = "script"

        fun open(context: Context) = context.startActivity(Intent(context, LibraryActivity::class.java))
    }
}
