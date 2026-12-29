package com.treader.pdf.pdf

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

object FileHasher {
    private const val FULL_HASH_LIMIT = 10L * 1024L * 1024L
    private const val SAMPLE_SIZE = 1024 * 1024
    private const val BUFFER_SIZE = 64 * 1024

    suspend fun computeFingerprint(context: Context, uri: Uri): Pair<String, Long> =
        withContext(Dispatchers.IO) {
            // statSize is only a sizing hint. Some providers return -1 for a pipe or cloud
            // document; those inputs are hashed in full rather than receiving a weak fingerprint.
            val size = context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1L
            val digest = MessageDigest.getInstance("SHA-256")
            digest.update(size.toString().toByteArray())

            when {
                size in 1..FULL_HASH_LIMIT -> hashRange(context, uri, 0L, size, digest)
                size > FULL_HASH_LIMIT -> {
                    hashRange(context, uri, 0L, SAMPLE_SIZE.toLong(), digest)
                    if (size > SAMPLE_SIZE * 2L) {
                        hashRange(
                            context, uri,
                            (size / 2L) - (SAMPLE_SIZE / 2L),
                            SAMPLE_SIZE.toLong(), digest
                        )
                    }
                    if (size > SAMPLE_SIZE.toLong()) {
                        hashRange(context, uri, size - SAMPLE_SIZE, SAMPLE_SIZE.toLong(), digest)
                    }
                }
                else -> hashRange(context, uri, 0L, Long.MAX_VALUE, digest)
            }

            val hex = digest.digest().joinToString("") { "%02x".format(it) }
            hex to size.coerceAtLeast(0L)
        }

    /** Hashes exactly [length] bytes after [start], or to EOF when length is Long.MAX_VALUE. */
    private suspend fun hashRange(
        context: Context,
        uri: Uri,
        start: Long,
        length: Long,
        digest: MessageDigest
    ) {
        val stream = context.contentResolver.openInputStream(uri)
            ?: throw IOException("Cannot open document for fingerprinting")
        stream.use { input ->
            skipFully(input, start)
            val remaining = if (length == Long.MAX_VALUE) Long.MAX_VALUE else length
            var left = remaining
            val buffer = ByteArray(BUFFER_SIZE)
            while (left > 0L) {
                coroutineContext.ensureActive()
                val wanted = minOf(buffer.size.toLong(), left).toInt()
                val count = input.read(buffer, 0, wanted)
                when {
                    count < 0 -> {
                        if (length != Long.MAX_VALUE && left > 0L) {
                            throw IOException("Document changed while it was being hashed")
                        }
                        return@use
                    }
                    count == 0 -> {
                        val value = input.read()
                        if (value < 0) {
                            if (length != Long.MAX_VALUE) throw IOException("Unexpected end of document")
                            return@use
                        }
                        digest.update(value.toByte())
                        if (length != Long.MAX_VALUE) left--
                    }
                    else -> {
                        digest.update(buffer, 0, count)
                        if (length != Long.MAX_VALUE) left -= count
                    }
                }
            }
        }
    }

    private fun skipFully(input: InputStream, distance: Long) {
        var left = distance.coerceAtLeast(0L)
        val buffer = ByteArray(BUFFER_SIZE)
        while (left > 0L) {
            val skipped = input.skip(left)
            if (skipped > 0L) {
                left -= skipped
                continue
            }
            val wanted = minOf(buffer.size.toLong(), left).toInt()
            val count = input.read(buffer, 0, wanted)
            when {
                count < 0 -> throw IOException("Unexpected end of document")
                count == 0 -> {
                    if (input.read() < 0) throw IOException("Unexpected end of document")
                    left--
                }
                else -> left -= count
            }
        }
    }
}
