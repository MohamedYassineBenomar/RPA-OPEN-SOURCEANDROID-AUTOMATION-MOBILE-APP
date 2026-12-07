package com.rpa.console

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Bundle

/**
 * Shows Android's file picker for the floating console, which cannot do it itself (it is not an
 * activity). Invisible: it opens the picker, saves the chosen text file into the library, tells the
 * console what happened, and closes, leaving the user where they were.
 */
class FilePickActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return // the picker is already open
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(Library.pickTextFileIntent(), REQUEST)
        } catch (e: ActivityNotFoundException) {
            ConsoleService.fileImported(this, Library.Imported(getString(R.string.no_file_picker), null))
            finish()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (intent.getStringExtra(EXTRA_PURPOSE) == Library.FILE_IMPORT) {
            // The console asks which project the file goes in.
            if (resultCode == RESULT_OK && uri != null) {
                try {
                    ConsoleService.filePicked(this, Library.readPicked(this, uri))
                } catch (e: Exception) {
                    ConsoleService.fileImported(this, Library.Imported(getString(R.string.file_unreadable, e.message ?: e.javaClass.simpleName), null))
                }
            } else {
                ConsoleService.fileImported(this, null)
            }
            finish()
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
            return
        }
        val project = intent.getStringExtra(EXTRA_PROJECT)
        val result = if (resultCode == RESULT_OK && uri != null && project != null) {
            Library.importFile(
                this, Library.get(this), intent.getStringExtra(EXTRA_PURPOSE) ?: Library.FILE_NEW_VERSION,
                project, intent.getStringExtra(EXTRA_SCRIPT), intent.getIntExtra(EXTRA_VERSION, 0), uri,
            )
        } else {
            null // cancelled
        }
        ConsoleService.fileImported(this, result)
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    companion object {
        private const val REQUEST = 43
        private const val EXTRA_PURPOSE = "purpose"
        private const val EXTRA_PROJECT = "project"
        private const val EXTRA_SCRIPT = "script"
        private const val EXTRA_VERSION = "version"

        fun intent(context: Context, purpose: String, projectId: String, scriptId: String?, version: Int): Intent =
            Intent(context, FilePickActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                .putExtra(EXTRA_PURPOSE, purpose)
                .putExtra(EXTRA_PROJECT, projectId)
                .putExtra(EXTRA_SCRIPT, scriptId)
                .putExtra(EXTRA_VERSION, version)
    }
}
