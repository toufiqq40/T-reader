package com.treader.pdf.pdf

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.treader.pdf.TLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.security.MessageDigest

object FileHasher {
    private const val FULL_HASH_LIMIT = 10L * 1024L * 1024L
    private const val SAMPLE_SIZE = 1024 * 1024

    suspend fun computeFingerprint(context: Context, uri: Uri): Pair<String, Long> =
        withContext(Dispatchers.IO) {
            val pfd = context.contentResolver.openFileDescriptor(uri, "r")
                ?: error("Unable to open PDF descriptor")

            pfd.use {
                val size = it.statSize
                val digest = MessageDigest.getInstance("SHA-256")
                digest.update(size.toString().toByteArray(Charsets.UTF_8))

                if (size in 1..FULL_HASH_LIMIT) {
                    context.contentResolver.openInputStream(uri)?.use { stream ->
                        val buf = ByteArray(64 * 1024)
                        var read: Int
                        while (stream.read(buf).also { n -> read = n } != -1) {
                            digest.update(buf, 0, read)
                        }
                    }
                } else {
                    try {
                        // Read through a dup()'d descriptor whose fd we own outright:
                        // detachFd() transfers ownership to the FileInputStream, which
                        // then closes it exactly once via use{}. Wrapping the PFD's own
                        // fd instead would be a hazard either way: closing it could
                        // close a reused fd number, and leaving it unclosed lets the
                        // finalizer close that number at an arbitrary later time.
                        val dupFd = it.dup().detachFd()
                        FileInputStream(dupFd).use { fis ->
                            val channel = fis.channel
                            val buf = ByteBuffer.allocate(SAMPLE_SIZE)
                            // A single channel.read() is NOT guaranteed to fill the buffer;
                            // hashing a short first read made the same file fingerprint
                            // differently between opens, orphaning its notes/bookmarks.
                            fun updateSample(position: Long) {
                                buf.clear()
                                var total = 0
                                while (buf.hasRemaining()) {
                                    val n = channel.read(buf, position + total)
                                    if (n < 0) break
                                    total += n
                                }
                                if (total > 0) digest.update(buf.array(), 0, total)
                            }
                            updateSample(0L)
                            if (size > SAMPLE_SIZE * 2L) updateSample((size / 2L) - (SAMPLE_SIZE / 2L))
                            if (size > SAMPLE_SIZE.toLong()) updateSample((size - SAMPLE_SIZE).coerceAtLeast(0L))
                        }
                    } catch (e: Exception) {
                        TLog.w("FileHasher", "channel sampling failed; stream fallback", e)
                        // The channel path may have partially updated the digest; restart
                        // cleanly so the fallback fingerprint matches the primary path.
                        digest.reset()
                        digest.update(size.toString().toByteArray(Charsets.UTF_8))
                        context.contentResolver.openInputStream(uri)?.use { stream ->
                            val buf = ByteArray(SAMPLE_SIZE)
                            var total = 0
                            while (total < SAMPLE_SIZE) {
                                val n = stream.read(buf, total, SAMPLE_SIZE - total)
                                if (n < 0) break
                                total += n
                            }
                            if (total > 0) digest.update(buf, 0, total)
                        }
                    }
                }

                val hex = digest.digest().joinToString("") { b -> "%02x".format(b) }
                hex to size.coerceAtLeast(0L)
            }
        }
}
