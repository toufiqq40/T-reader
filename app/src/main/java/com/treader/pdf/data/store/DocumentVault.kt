package com.treader.pdf.data.store

import android.content.Context
import android.net.Uri
import android.os.StatFs
import android.provider.OpenableColumns
import com.treader.pdf.TLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest

/**
 * Outcome of [DocumentVault.ensureReadable]: the URI to read, whether this call created the
 * private copy (so the UI can say so, the way Acrobat announces it), and whether the
 * document is backed by a copy at all.
 */
data class VaultedDocument(val uri: Uri, val imported: Boolean, val saved: Boolean)

/** How much of the user's storage the private copies take (Settings). */
data class VaultStats(val documents: Int, val bytes: Long)

/**
 * Keeps a private copy of every document opened from another app (Chrome, WhatsApp, a
 * file manager, a mail client…).
 *
 * Those apps hand out a **temporary** `content://` grant. It cannot be persisted, so as
 * soon as the source app is closed — or its process is killed to reclaim memory — the
 * grant disappears and the open document stops reading: the "file has run out of session"
 * error. Copying the bytes once, on open, makes the document independent of whoever sent
 * it. The copy needs no permission afterwards, lives in our own storage, and is keyed by
 * the source URI, so re-opening the same entry from Recents reuses it instead of copying
 * again — even when that provider is no longer reachable to answer questions.
 *
 * Layout: `filesDir/library/<key>/<document.ext>`. The folder name is derived from the
 * source URI alone, so a copy can always be found again without asking the provider for
 * anything; the inner file keeps the original name so sharing still presents a sensible
 * file name and extension. [MAX_KEPT_DOCS] newest copies are kept, least recently used
 * first out.
 */
object DocumentVault {

    private const val DIR_NAME = "library"
    private const val MAX_KEPT_DOCS = 40
    private const val MAX_IMPORT_BYTES = 400L * 1024L * 1024L
    private const val FREE_SPACE_HEADROOM_BYTES = 32L * 1024L * 1024L
    private const val PARTIAL_SUFFIX = ".part"

    private fun root(context: Context): File =
        File(context.filesDir, DIR_NAME).apply { if (!exists()) mkdirs() }

    /** The existing private copy of [source], or null when it was never imported. */
    fun existing(context: Context, source: Uri): File? {
        if (source.scheme == "file") return null
        val folder = File(root(context), vaultDirName(source.toString()))
        if (!folder.isDirectory) return null
        return folder.listFiles()
            ?.firstOrNull { it.isFile && it.length() > 0 && !it.name.endsWith(PARTIAL_SUFFIX) }
    }

    /**
     * Returns a URI that stays readable for the rest of this document's life: the private
     * copy, importing it first when needed. Falls back to [source] when the file cannot be
     * copied (already a plain path, too large, out of space, or unreadable) so callers
     * keep the previous behaviour instead of failing outright.
     */
    suspend fun ensureReadable(context: Context, source: Uri): VaultedDocument =
        withContext(Dispatchers.IO) {
            // A plain file path cannot be revoked mid-read the way a content grant can, and
            // "all files access" covers the storage it points at.
            // A plain path needs no copy: it cannot be revoked mid-read.
            if (source.scheme == "file") {
                return@withContext VaultedDocument(source, imported = false, saved = true)
            }
            existing(context, source)?.let { copy ->
                copy.setLastModified(System.currentTimeMillis())
                return@withContext VaultedDocument(Uri.fromFile(copy), imported = false, saved = true)
            }
            val copyUri = importCopy(context, source)
            if (copyUri != null) VaultedDocument(copyUri, imported = true, saved = true)
            else VaultedDocument(source, imported = false, saved = false)
        }

    /** Drops the private copy of [source] (used when a document leaves Recents). */
    fun delete(context: Context, source: Uri) {
        try {
            File(root(context), vaultDirName(source.toString())).deleteRecursively()
        } catch (_: Exception) {
        }
    }

    /** Count and size of the saved copies, for the Settings row. */
    fun stats(context: Context): VaultStats {
        var documents = 0
        var bytes = 0L
        root(context).listFiles()?.filter { it.isDirectory }?.forEach { folder ->
            val copy = folder.listFiles()?.firstOrNull { it.isFile } ?: return@forEach
            documents++
            bytes += copy.length()
        }
        return VaultStats(documents, bytes)
    }

    /** Removes every saved copy (Settings → Saved copies → Clear). */
    fun clearAll(context: Context) {
        try {
            root(context).listFiles()?.forEach { it.deleteRecursively() }
        } catch (_: Exception) {
        }
    }

    private fun importCopy(context: Context, source: Uri): Uri? {
        val folder = File(root(context), vaultDirName(source.toString()))
        val target = File(folder, vaultFileName(queryDisplayName(context, source)))
        val partial = File(folder, target.name + PARTIAL_SUFFIX)
        return try {
            val descriptor = context.contentResolver.openFileDescriptor(source, "r") ?: return null
            descriptor.use { pfd ->
                val size = pfd.statSize
                if (size > MAX_IMPORT_BYTES) {
                    TLog.w("DocumentVault", "skip import: $size bytes exceeds cap")
                    return null
                }
                if (size > 0 && freeBytes(root(context)) < size + FREE_SPACE_HEADROOM_BYTES) {
                    TLog.w("DocumentVault", "skip import: $size bytes, not enough free space")
                    return null
                }
                if (!folder.isDirectory && !folder.mkdirs()) return null
                context.contentResolver.openInputStream(source)?.use { input ->
                    partial.outputStream().use { out -> input.copyTo(out, DEFAULT_BUFFER_SIZE) }
                } ?: return null
            }
            if (!partial.renameTo(target)) {
                partial.delete()
                return null
            }
            target.setLastModified(System.currentTimeMillis())
            folder.setLastModified(System.currentTimeMillis())
            prune(context, keep = folder)
            Uri.fromFile(target)
        } catch (e: Exception) {
            TLog.w("DocumentVault", "import failed", e)
            partial.delete()
            null
        }
    }

    /** Drops [PARTIAL_SUFFIX] leftovers of a killed copy and the oldest documents past
     *  [MAX_KEPT_DOCS]; [keep] survives even if it is the oldest touch. */
    private fun prune(context: Context, keep: File) {
        val folders = root(context).listFiles()?.filter { it.isDirectory } ?: return
        folders.filter { it != keep && System.currentTimeMillis() - it.lastModified() > 24L * 60 * 60 * 1000 }
            .forEach { folder ->
                // A folder this old that holds only a partial file is a crashed import.
                val contents = folder.listFiles().orEmpty()
                if (contents.isNotEmpty() && contents.all { it.name.endsWith(PARTIAL_SUFFIX) }) {
                    folder.deleteRecursively()
                }
            }
        val kept = root(context).listFiles()?.filter { it.isDirectory } ?: return
        if (kept.size <= MAX_KEPT_DOCS) return
        kept.filter { it != keep }
            .sortedBy { it.lastModified() }
            .take(kept.size - MAX_KEPT_DOCS)
            .forEach { it.deleteRecursively() }
    }

    private fun freeBytes(dir: File): Long = try {
        StatFs(dir.absolutePath).availableBytes
    } catch (_: Exception) {
        Long.MAX_VALUE
    }

    private fun queryDisplayName(context: Context, source: Uri): String? =
        try {
            context.contentResolver.query(source, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0) cursor.getString(idx) else null
                    } else null
                }
        } catch (_: Exception) {
            null
        }

    /**
     * Folder name for a source URI: a hash of the URI itself, so Recents always maps to the
     * same copy and the name is always a legal, separator-free path segment.
     */
    internal fun vaultDirName(sourceKey: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(sourceKey.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(32)
    }

    /**
     * File name inside the copy's folder, derived from the document's display name so the
     * extension survives — DOCX/PPTX detection and sharing keep working on the copy.
     */
    internal fun vaultFileName(displayName: String?): String {
        val base = displayName
            ?.substringBeforeLast('.', "")
            // Dots are allowed inside the name (titles like "No 3.Summing Amp"); path
            // separators and anything odder are dropped, and stray edge dots are trimmed so
            // the name can never become a traversal or a hidden file.
            ?.filter { it.isLetterOrDigit() || it in " -_.()&+" }
            ?.trim()
            ?.trim('.')
            ?.trim()
            ?.take(64)
            .orEmpty()
        val ext = displayName
            ?.substringAfterLast('.', "")
            ?.lowercase()
            ?.filter { it.isLetterOrDigit() }
            ?.take(5)
            .orEmpty()
        val name = base.ifBlank { DEFAULT_FILE_NAME }
        return if (ext.isEmpty()) name else "$name.$ext"
    }

    private const val DEFAULT_FILE_NAME = "document"
}
