package com.treader.pdf.data

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import com.treader.pdf.TLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

/**
 * All-files access ("Allow all files access") on Android 11+ and the file
 * materialization that makes opened documents survive the source app closing.
 *
 * When a PDF is opened from Chrome, WhatsApp, a file browser etc., the app
 * receives a `content://` URI whose grant expires once the sharing app is
 * closed — reopening then fails with "Access to this folder expired". Two
 * things fix this:
 *
 *  1. Requesting [android.permission.MANAGE_EXTERNAL_STORAGE] so T-reader can
 *     read files directly from storage.
 *  2. Copying the opened document into the app's own private storage
 *     ([materialize]) so rendering never depends on the source app's session.
 */
object StorageAccess {

    /** True when All files access is granted (or the OS predates the permission). */
    fun hasAllFilesAccess(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Environment.isExternalStorageManager()

    /**
     * Opens the system screen where the user can grant All files access.
     * Does nothing when the permission is already granted or on older Android.
     * Returns true when the settings screen was launched.
     */
    fun requestAllFilesAccess(activity: Activity): Boolean {
        if (hasAllFilesAccess(activity)) return false
        return try {
            val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                data = Uri.parse("package:${activity.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NO_HISTORY or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(intent)
            true
        } catch (e: Exception) {
            TLog.w("StorageAccess", "Could not open All files access settings", e)
            false
        }
    }

    /** Directory holding materialized copies of opened documents. */
    fun documentsDir(context: Context): File =
        File(context.filesDir, "documents").apply { mkdirs() }

    /**
     * Copies [uri] into the app's private [documentsDir] and returns a stable
     * `file://` URI that no longer depends on the source app's session.
     * Returns [uri] unchanged when it already points at a file inside the
     * app's own storage (or copying fails, so the caller can fall back).
     */
    suspend fun materialize(context: Context, uri: Uri): Uri =
        withContext(Dispatchers.IO) {
            if (uri.scheme == "file") {
                val path = uri.path ?: return@withContext uri
                val file = File(path)
                if (file.absolutePath.startsWith(documentsDir(context).absolutePath)) {
                    return@withContext uri
                }
            }
            val target = uniqueTarget(context, uri) ?: return@withContext uri
            try {
                context.contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(target).use { output -> input.copyTo(output) }
                } ?: return@withContext uri
            } catch (e: Exception) {
                TLog.w("StorageAccess", "Failed to materialize document", e)
                target.delete()
                return@withContext uri
            }
            Uri.fromFile(target)
        }

    /**
     * A collision-free target path for [uri]'s copy: the display name when
     * available, otherwise a hash-based name, with a numeric suffix if the
     * name is already taken (so two different PDFs named "notes.pdf" don't
     * overwrite each other).
     */
    private fun uniqueTarget(context: Context, uri: Uri): File? {
        val dir = documentsDir(context)
        val name = displayName(context, uri)
        val base = name.substringAfterLast('/').substringBeforeLast('.')
            .ifBlank { "document" }
            .substringAfterLast('/')
        val ext = name.substringAfterLast('.', "")
        val sanitized = base.replace(Regex("[^A-Za-z0-9._-]"), "_")

        fun candidate(suffix: String): File =
            if (ext.isBlank()) File(dir, "$sanitized$suffix")
            else File(dir, "$sanitized$suffix.$ext")

        if (!candidate("").exists()) return candidate("")
        for (i in 1..999) {
            val f = candidate("_$i")
            if (!f.exists()) return f
        }
        return candidate("_${System.currentTimeMillis()}")
    }

    private fun displayName(context: Context, uri: Uri): String {
        context.contentResolver.query(
            uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null
        )?.use { c ->
            if (c.moveToFirst()) {
                val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) return c.getString(idx) ?: "document"
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "document"
    }
}
