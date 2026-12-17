package com.tianshangfei.mobileuse.background

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.Locale

/** Only the phone's private history screen can request a local, read-only descriptor.
 * No directory listing, file name or audio is returned to a remote client. */
internal object CallRecording {
    private val name = Regex("""(?:.*\((\+?[0-9]{7,15})\)|(\+?[0-9]{7,15}))_([0-9]{14})\.(?:mp3|m4a|amr|wav)""", RegexOption.IGNORE_CASE)
    private val stamp = DateTimeFormatter.ofPattern("uuuuMMddHHmmss", Locale.ROOT)
        .withResolverStyle(ResolverStyle.STRICT)

    fun match(files: Sequence<String>, dial: Long, answered: Long, tail: String,
              zone: ZoneId = ZoneId.systemDefault()): String? {
        if (!tail.matches(Regex("[0-9]{4}")) || dial <= 0) return null
        // Older records only have the dial time. The dialer times out after 45 s.
        val window = if (answered == 0L) dial - 1500..dial + 50000 else {
            if (answered !in dial..dial + 60000) return null
            answered - 3000..answered + 5000
        }
        return files.filter { file ->
            val parts = name.matchEntire(file)?.groupValues ?: return@filter false
            if (!(parts[1] + parts[2]).endsWith(tail)) return@filter false
            val local = runCatching { LocalDateTime.parse(parts[3], stamp) }.getOrNull() ?: return@filter false
            val offset = zone.rules.getValidOffsets(local).singleOrNull() ?: return@filter false
            local.toInstant(offset).toEpochMilli() in window
        }.singleOrNull()
    }

    fun open(user: Int, dial: Long, answered: Long, tail: String): ParcelFileDescriptor? = runCatching {
        val dir = File("/storage/emulated/$user/MIUI/sound_recorder/call_rec")
        if (dir.canonicalFile != dir) return null
        val file = File(dir, match(dir.list()?.asSequence() ?: return null, dial, answered, tail) ?: return null)
        if (file.canonicalFile != file || !file.isFile) return null
        val fd = Os.open(file.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK, 0)
        try {
            val stat = Os.fstat(fd)
            if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_size <= 0) return null
            ParcelFileDescriptor.dup(fd)
        } finally {
            Os.close(fd)
        }
    }.getOrNull()
}
