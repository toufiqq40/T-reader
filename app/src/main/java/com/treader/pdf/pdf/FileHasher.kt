package com.treader.pdf.pdf

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.FileInputStream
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
                digest.update(size.toString().toByteArray())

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
                        FileInputStream(it.fileDescriptor).use { fis ->
                            val channel = fis.channel
                            val buf = ByteBuffer.allocate(SAMPLE_SIZE)

                            channel.position(0)
                            buf.clear()
                            val head = channel.read(buf)
                            if (head > 0) digest.update(buf.array(), 0, head)

                            if (size > SAMPLE_SIZE * 2L) {
                                channel.position((size / 2L) - (SAMPLE_SIZE / 2L))
                                buf.clear()
                                val mid = channel.read(buf)
                                if (mid > 0) digest.update(buf.array(), 0, mid)
                            }

                            if (size > SAMPLE_SIZE.toLong()) {
                                channel.position((size - SAMPLE_SIZE).coerceAtLeast(0L))
                                buf.clear()
                                val tail = channel.read(buf)
                                if (tail > 0) digest.update(buf.array(), 0, tail)
                            }
                        }
                    } catch (_: Exception) {
                        context.contentResolver.openInputStream(uri)?.use { stream ->
                            val buf = ByteArray(SAMPLE_SIZE)
                            val n = stream.read(buf)
                            if (n > 0) digest.update(buf, 0, n)
                        }
                    }
                }

                val hex = digest.digest().joinToString("") { b -> "%02x".format(b) }
                hex to size.coerceAtLeast(0L)
            }
        }
}
