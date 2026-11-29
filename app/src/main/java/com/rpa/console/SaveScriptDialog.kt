package com.rpa.console

import android.app.Activity
import android.view.View
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.Toast

/**
 * Saves a script (e.g. one shared from another app) into a project: an existing project or a new
 * one, as a new script, or as the next version of the script with the same name.
 */
internal object SaveScriptDialog {
    fun show(activity: Activity, code: String, onSaved: (Library.Loaded) -> Unit) {
        val lib = Library.get(activity)
        val ui = Views(activity)
        val projects = lib.projects().sortedByDescending { it.updated }

        val group = RadioGroup(activity)
        val radios = projects.map { p ->
            RadioButton(activity).apply {
                id = View.generateViewId()
                text = p.name
                setTextColor(activity.getColor(R.color.text))
                group.addView(this)
            }
        }
        val newRadio = RadioButton(activity).apply {
            id = View.generateViewId()
            text = activity.getString(R.string.new_project_option)
            setTextColor(activity.getColor(R.color.text))
            group.addView(this)
        }
        val newName = ui.input(activity.getString(R.string.project_name), if (projects.isEmpty()) activity.getString(R.string.default_project) else "")
        val scriptName = ui.input(activity.getString(R.string.script_name))
        val hint = ui.text(activity.getString(R.string.same_name_hint), 12f)

        fun selectedProject(): ScriptLibrary.Project? {
            val i = radios.indexOfFirst { it.isChecked }
            return if (i >= 0) projects[i] else null
        }

        var autoName = ""
        fun refreshName() {
            val p = selectedProject()
            val suggestion = if (p != null) lib.nextScriptName(p.id) else "Script 1"
            if (scriptName.text.toString() == autoName) scriptName.setText(suggestion)
            autoName = suggestion
            newName.visibility = if (p == null) View.VISIBLE else View.GONE
        }
        group.setOnCheckedChangeListener { _, _ -> refreshName() }
        (radios.firstOrNull() ?: newRadio).isChecked = true
        refreshName()

        ui.dialog()
            .setTitle(R.string.save_to_project)
            .setView(ui.dialogBody(ui.label(activity.getString(R.string.project)), group, newName, ui.label(activity.getString(R.string.script_name)), scriptName, hint))
            .setPositiveButton(R.string.save) { _, _ ->
                try {
                    val project = selectedProject() ?: run {
                        val wanted = ScriptLibrary.clean(newName.text.toString().ifBlank { activity.getString(R.string.default_project) })
                        lib.projects().firstOrNull { it.name.equals(wanted, ignoreCase = true) } ?: lib.createProject(wanted)
                    }
                    val name = scriptName.text.toString().ifBlank { lib.nextScriptName(project.id) }
                    val existing = lib.findScript(project.id, name)
                    val loaded: Library.Loaded
                    val message: String
                    if (existing != null) {
                        val r = lib.saveVersion(existing.ref, code)
                        loaded = Library.Loaded(existing.ref, r.number)
                        message = if (r.created) activity.getString(R.string.saved_version_of, r.number, existing.name, project.name)
                        else activity.getString(R.string.already_saved, existing.name, r.number)
                    } else {
                        val s = lib.createScript(project.id, name, code)
                        loaded = Library.Loaded(s.ref, 1)
                        message = activity.getString(R.string.saved_new_script, s.name, project.name)
                    }
                    Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
                    onSaved(loaded)
                } catch (e: Exception) {
                    Toast.makeText(activity, activity.getString(R.string.save_failed, e.message ?: ""), Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
