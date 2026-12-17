package com.tianshangfei.mobileuse.phone

import android.media.MediaDataSource
import java.io.File
import java.io.RandomAccessFile
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** One authenticated block per second. Bind each block to its call, length and position. */
internal class CallAudioStore(private val dir: File, private val key: () -> SecretKey) {
    private fun file(id: String): File {
        require(id.matches(Regex("[0-9]+-[0-9a-f-]{36}")))
        return File(dir, "$id.rec")
    }

    fun save(id: String, pcm: CallTape.Pcm) {
        require(pcm.size in 4..CallTape.MAX_FRAMES * 4 && pcm.size % 4 == 0)
        val target = file(id)
        val tmp = File(dir, "$id.tmp")
        val secret = key()
        dir.mkdirs()
        try {
            tmp.outputStream().buffered().use { out ->
                val header = CallTape.header(pcm.size)
                out.write(header)
                pcm.pages.forEachIndexed { index, page ->
                    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                    cipher.init(Cipher.ENCRYPT_MODE, secret)
                    check(cipher.iv.size == 12)
                    cipher.updateAAD(aad(id, pcm.size, index))
                    out.write(cipher.iv)
                    out.write(cipher.doFinal(page, 0, minOf(page.size, pcm.size - index * CallTape.PAGE)))
                }
            }
            check(tmp.renameTo(target))
        } finally {
            tmp.delete()
        }
    }

    fun remove(id: String): Boolean = file(id).let { !it.exists() || it.delete() }

    // Only called by the serial history queue. Never delete a system recording.
    fun prune(keep: Set<String>): Boolean {
        if (!dir.exists()) return true
        var ok = true
        for (f in dir.listFiles() ?: return false) {
            if (f.extension == "tmp" || (f.extension == "rec" && f.nameWithoutExtension !in keep)) {
                if (!f.delete()) ok = false
            }
        }
        return ok
    }

    fun open(id: String): Reader = Reader(file(id), id, key())

    class Reader(file: File, private val id: String, private val key: SecretKey) : AutoCloseable {
        private val input = RandomAccessFile(file, "r")
        private val header = ByteArray(44)
        val length: Long
        private var current = -1
        private var buffer = ByteArray(0)

        init {
            try {
                input.readFully(header)
                val size = java.nio.ByteBuffer.wrap(header).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt(40)
                require(size in 4..CallTape.MAX_FRAMES * 4 && size % 4 == 0 && header.contentEquals(CallTape.header(size)))
                length = 44L + size
                require(input.length() == length + ((size + CallTape.PAGE - 1) / CallTape.PAGE) * 28L)
                load(0)
            } catch (e: Exception) {
                input.close()
                throw e
            }
        }

        private fun load(index: Int) {
            if (index == current) return
            val size = length.toInt() - 44
            val block = ByteArray(minOf(CallTape.PAGE, size - index * CallTape.PAGE) + 28)
            input.seek(44L + index * (CallTape.PAGE + 28))
            input.readFully(block)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, block, 0, 12))
            cipher.updateAAD(aad(id, size, index))
            val next = cipher.doFinal(block, 12, block.size - 12)
            buffer.fill(0)
            buffer = next
            current = index
        }

        @Synchronized fun read(position: Long, dst: ByteArray, offset: Int, size: Int): Int {
            if (size == 0) return 0
            if (position !in 0 until length) return -1
            val count = minOf(size, (length - position).toInt())
            var done = 0
            while (done < count) {
                val pos = position.toInt() + done
                val start = if (pos < 44) pos else (pos - 44) % CallTape.PAGE
                val src = if (pos < 44) header else {
                    load((pos - 44) / CallTape.PAGE)
                    buffer
                }
                val n = minOf(count - done, src.size - start)
                src.copyInto(dst, offset + done, start, start + n)
                done += n
            }
            return count
        }

        @Synchronized override fun close() {
            buffer.fill(0)
            input.close()
        }
    }

    class Playback(private val reader: Reader) : MediaDataSource() {
        override fun getSize() = reader.length
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int =
            try { reader.read(position, buffer, offset, size) }
            catch (e: Exception) { throw java.io.IOException("Cannot read local call audio", e) }
        override fun close() = reader.close()
    }

    companion object {
        private fun aad(id: String, size: Int, index: Int) = "call-v1/$id/$size/$index".toByteArray()
    }
}
