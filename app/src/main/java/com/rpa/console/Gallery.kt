package com.rpa.console

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.IOException

/** Saves pictures into the phone's gallery, under Pictures/<folder>. */
object Gallery {
    /** A picture's place in the gallery, taken before it is written: [name] is its final name. */
    class Spot internal constructor(val name: String, internal val uri: Uri?, internal val file: File?, internal val mime: String)

    /**
     * Takes a place for [fileName] in Pictures/[folder]. When the name is taken the gallery adds a
     * number, which [Spot.name] reports. A picture is PNG unless [fileName] ends in .jpg or .jpeg.
     * Throws when the gallery refuses. Not on the main thread.
     */
    fun reserve(context: Context, folder: String, fileName: String): Spot {
        val lower = fileName.lowercase()
        val mime = if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) "image/jpeg" else "image/png"
        if (Build.VERSION.SDK_INT < 29) {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), folder)
            if (!dir.isDirectory && !dir.mkdirs()) throw IOException("cannot create $dir (storage permission?)")
            val file = freeFile(dir, fileName)
            if (!file.createNewFile()) throw IOException("cannot create $file")
            return Spot(file.name, null, file, mime)
        }
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, mime)
            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/" + folder)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
            ?: throw IOException("the gallery refused a new picture")
        // The gallery may have changed the name to keep it unique.
        val name = try {
            resolver.query(uri, arrayOf(MediaStore.Images.Media.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (_: RuntimeException) {
            null
        } ?: fileName
        return Spot(name, uri, null, mime)
    }

    /** Writes [picture] into [spot]. Throws (and gives the place up) when it cannot. Not on the main thread. */
    fun write(context: Context, spot: Spot, picture: Bitmap, jpegQuality: Int = 90) {
        val format = if (spot.mime == "image/jpeg") Bitmap.CompressFormat.JPEG else Bitmap.CompressFormat.PNG
        val file = spot.file
        if (file != null) {
            try {
                file.outputStream().use { if (!picture.compress(format, jpegQuality, it)) throw IOException("could not encode") }
            } catch (e: Exception) {
                file.delete()
                throw e
            }
            MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), arrayOf(spot.mime), null)
            return
        }
        val uri = spot.uri ?: return
        val resolver = context.contentResolver
        try {
            val out = resolver.openOutputStream(uri) ?: throw IOException("cannot write the picture")
            out.use { if (!picture.compress(format, jpegQuality, it)) throw IOException("could not encode") }
            resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            discard(context, spot)
            throw e
        }
    }

    /** Gives up a place taken with [reserve] that will not be written. */
    fun discard(context: Context, spot: Spot) {
        try {
            spot.file?.delete()
            spot.uri?.let { context.contentResolver.delete(it, null, null) }
        } catch (_: RuntimeException) {
        }
    }

    /** Saves [picture] as [fileName] in Pictures/[folder] in one go; returns its final name. */
    fun save(context: Context, picture: Bitmap, folder: String, fileName: String, jpegQuality: Int = 90): String {
        val spot = reserve(context, folder, fileName)
        write(context, spot, picture, jpegQuality)
        return spot.name
    }

    /** [name] in [dir], or "name (2).png", "name (3).png", ... when it is taken. */
    private fun freeFile(dir: File, name: String): File {
        var f = File(dir, name)
        if (!f.exists()) return f
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var n = 2
        while (true) {
            f = File(dir, "$stem ($n)$ext")
            if (!f.exists()) return f
            n++
        }
    }
}
