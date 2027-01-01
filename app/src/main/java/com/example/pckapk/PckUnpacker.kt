package com.example.pckapk

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.security.MessageDigest

object PckUnpacker {
    private const val MAGIC = 0x43504447L
    private const val PACK_DIRECTORY_ENCRYPTED = 1L
    private const val PACK_RELATIVE_FILE_BASE = 2L
    private const val PACK_SPARSE_BUNDLE = 4L
    private const val FILE_ENCRYPTED = 1L
    private const val FILE_REMOVED = 2L
    private const val MAX_ENTRIES = 500_000
    private const val MAX_PATH_BYTES = 1024 * 1024
    private const val BUFFER_SIZE = 64 * 1024

    private data class Entry(
        val path: String,
        val offset: Long,
        val size: Long,
        val md5: ByteArray,
        val flags: Long
    )

    private data class Pack(
        val start: Long,
        val end: Long,
        val embedded: Boolean,
        val format: Int,
        val engineMajor: Long,
        val flags: Long,
        val fileBase: Long,
        val entries: List<Entry>
    )

    fun unpack(
        context: Context,
        sourceUri: Uri,
        displayName: String,
        assetsDirectory: File,
        log: (String) -> Unit
    ) {
        val descriptor = context.contentResolver.openFileDescriptor(sourceUri, "r")
            ?: throw IOException("تعذّر فتح $displayName.")
        descriptor.use { pfd ->
            FileInputStream(pfd.fileDescriptor).channel.use { channel ->
                val pack = parsePack(channel, displayName)
                if (pack.flags and PACK_DIRECTORY_ENCRYPTED != 0L) {
                    throw IOException("$displayName: دليل الحزمة مشفّر وغير مدعوم.")
                }
                if (pack.flags and PACK_SPARSE_BUNDLE != 0L) {
                    throw IOException("$displayName: حزم PCK المجزأة (sparse) غير مدعومة.")
                }
                for ((index, entry) in pack.entries.withIndex()) {
                    if (entry.flags and FILE_REMOVED != 0L) {
                        continue
                    }
                    if (entry.flags and FILE_ENCRYPTED != 0L) {
                        throw IOException("$displayName: الملف مشفّر: ${entry.path}")
                    }
                    val relative = safeAssetPath(entry.path)
                    val absoluteOffset = resolveOffset(pack, entry, channel.size())
                    val destination = File(assetsDirectory, relative)
                    ensureInside(assetsDirectory, destination)
                    destination.parentFile?.let {
                        if (!it.exists() && !it.mkdirs()) {
                            throw IOException("تعذّر إنشاء مجلد المورد: ${entry.path}")
                        }
                    }
                    val temporary = File(destination.parentFile, ".${destination.name}.extracting")
                    val digest = MessageDigest.getInstance("MD5")
                    try {
                        FileOutputStream(temporary).use { output ->
                            copyAndDigest(channel, absoluteOffset, entry.size, output, digest)
                        }
                        if (!digest.digest().contentEquals(entry.md5)) {
                            throw IOException(
                                "$displayName: فشل التحقق من MD5 للملف ${entry.path}; " +
                                    "أُوقف البناء لأن المورد تالف أو غير مطابق."
                            )
                        }
                        if (destination.exists() && !destination.delete()) {
                            throw IOException("تعذّر استبدال المورد ${entry.path}.")
                        }
                        if (!temporary.renameTo(destination)) {
                            throw IOException("تعذّر حفظ المورد ${entry.path}.")
                        }
                    } finally {
                        temporary.delete()
                    }
                    log("استخراج ${entry.path} (${index + 1}/${pack.entries.size})")
                }
                log("اكتمل استخراج $displayName.")
            }
        }
    }

    private fun parsePack(channel: FileChannel, name: String): Pack {
        val fileLength = channel.size()
        if (fileLength < 4) throw IOException("$name: الملف قصير جدًا ليكون PCK.")
        val embedded = name.endsWith(".exe", ignoreCase = true)
        val start: Long
        val end: Long
        if (embedded) {
            if (fileLength < 12) throw IOException("$name: لا يحتوي تذييل PCK صالحًا.")
            val footer = read(channel, fileLength - 12, 12, fileLength)
            val packSize = footer.long
            if (Integer.toUnsignedLong(footer.int) != MAGIC) {
                throw IOException("$name: لم يُعثر على GDPC في آخر 4 بايتات.")
            }
            if (packSize < 4 || packSize > fileLength - 12) {
                throw IOException("$name: حجم PCK في التذييل غير صالح.")
            }
            start = fileLength - 12 - packSize
            end = fileLength - 12
            if (Integer.toUnsignedLong(read(channel, start, 4, fileLength).int) != MAGIC) {
                throw IOException("$name: موضع GDPC المحسوب من التذييل غير صالح.")
            }
        } else {
            start = 0
            end = fileLength
            if (Integer.toUnsignedLong(read(channel, start, 4, fileLength).int) != MAGIC) {
                throw IOException("$name: الملف لا يبدأ بترويسة Godot GDPC.")
            }
        }

        val fixedHeader = read(channel, start, 20, end)
        if (Integer.toUnsignedLong(fixedHeader.int) != MAGIC) {
            throw IOException("$name: ترويسة GDPC غير صالحة.")
        }
        val format = fixedHeader.int
        if (format !in 1..3) throw IOException("$name: صيغة PCK رقم $format غير مدعومة.")
        val engineMajor = Integer.toUnsignedLong(fixedHeader.int)
        fixedHeader.int
        fixedHeader.int

        var flags = 0L
        var fileBase = 0L
        val directoryPosition: Long
        if (format == 1) {
            directoryPosition = start + 84
        } else {
            val flagsAndBase = read(channel, start + 20, if (format == 3) 20 else 12, end)
            flags = Integer.toUnsignedLong(flagsAndBase.int)
            fileBase = flagsAndBase.long
            directoryPosition = if (format == 3) {
                safeAdd(start, flagsAndBase.long)
            } else {
                start + 96
            }
        }
        if (flags and PACK_DIRECTORY_ENCRYPTED != 0L) {
            throw IOException("$name: flags & 1 يشير إلى حزمة مشفّرة؛ فك التشفير غير مدعوم.")
        }
        if (directoryPosition < start || directoryPosition > end - 4) {
            throw IOException("$name: موضع دليل PCK خارج حدود الحزمة.")
        }
        val count = Integer.toUnsignedLong(read(channel, directoryPosition, 4, end).int)
        if (count > MAX_ENTRIES.toLong()) {
            throw IOException("$name: عدد ملفات PCK أكبر من الحد المدعوم.")
        }
        var position = directoryPosition + 4
        val entries = ArrayList<Entry>(count.toInt())
        repeat(count.toInt()) {
            val pathLength = Integer.toUnsignedLong(read(channel, position, 4, end).int)
            position = safeAdd(position, 4)
            if (pathLength == 0L || pathLength > MAX_PATH_BYTES) {
                throw IOException("$name: طول مسار ملف غير صالح في دليل PCK.")
            }
            val rawPath = read(channel, position, pathLength.toInt(), end)
            val path = ByteArray(rawPath.remaining()).also(rawPath::get)
                .toString(Charsets.UTF_8)
                .trimEnd('\u0000')
            position = safeAdd(position, pathLength)
            val recordLength = if (format == 1) 32 else 36
            val record = read(channel, position, recordLength, end)
            position = safeAdd(position, recordLength.toLong())
            val offset = record.long
            val size = record.long
            val md5 = ByteArray(16).also(record::get)
            val entryFlags = if (format == 1) 0L else Integer.toUnsignedLong(record.int)
            if (offset < 0 || size < 0) throw IOException("$name: إزاحة أو حجم غير صالح: $path")
            entries += Entry(path, offset, size, md5, entryFlags)
        }
        return Pack(start, end, embedded, format, engineMajor, flags, fileBase, entries)
    }

    private fun resolveOffset(pack: Pack, entry: Entry, totalLength: Long): Long {
        val offset = if (pack.embedded && pack.engineMajor == 3L) {
            // Godot 3 embedded PCK entries are indexed from byte zero of the EXE.
            entry.offset
        } else {
            val base = if (pack.format == 3 ||
                pack.flags and PACK_RELATIVE_FILE_BASE != 0L
            ) {
                safeAdd(pack.start, pack.fileBase)
            } else {
                pack.fileBase
            }
            safeAdd(base, entry.offset)
        }
        val upperBound = if (pack.start == 0L) totalLength else pack.end
        if (offset < 0 || entry.size < 0 || offset > upperBound ||
            entry.size > upperBound - offset
        ) {
            throw IOException("إزاحة مورد خارج حدود الملف: ${entry.path}")
        }
        return offset
    }

    private fun safeAssetPath(raw: String): String {
        if (raw.contains("..")) {
            throw IOException("مسار PCK يحتوي على '..' وغير مسموح: $raw")
        }
        val normalized = raw.replace('\\', '/')
        val relative = when {
            normalized.startsWith("res://") -> normalized.removePrefix("res://")
            normalized.startsWith("/") || normalized.contains(':') ->
                throw IOException("مسار PCK غير آمن: $raw")
            else -> normalized
        }
        val segments = relative.split('/')
        if (relative.isBlank() || segments.any {
                it.isBlank() || it == "." || it == ".." ||
                    it.any { char -> char.code < 0x20 || char == '\u007f' }
            }
        ) {
            throw IOException("مسار PCK يحتوي مقطعًا غير صالح أو اجتيازًا للمجلدات: $raw")
        }
        return segments.joinToString("/")
    }

    private fun ensureInside(root: File, target: File) {
        val rootPath = root.canonicalFile.toPath()
        val targetPath = target.canonicalFile.toPath()
        if (!targetPath.startsWith(rootPath)) {
            throw IOException("مسار مورد خارج assets/: ${target.path}")
        }
    }

    private fun copyAndDigest(
        channel: FileChannel,
        offset: Long,
        size: Long,
        output: FileOutputStream,
        digest: MessageDigest
    ) {
        val buffer = ByteBuffer.allocate(BUFFER_SIZE)
        var copied = 0L
        while (copied < size) {
            buffer.clear()
            buffer.limit(minOf(buffer.capacity().toLong(), size - copied).toInt())
            val count = channel.read(buffer, offset + copied)
            if (count <= 0) throw IOException("انتهى PCK قبل اكتمال قراءة المورد.")
            buffer.flip()
            digest.update(buffer.asReadOnlyBuffer())
            while (buffer.hasRemaining()) output.channel.write(buffer)
            copied += count
        }
    }

    private fun read(channel: FileChannel, position: Long, length: Int, upperBound: Long): ByteBuffer {
        if (position < 0 || length < 0 || position > upperBound - length) {
            throw IOException("دليل PCK مبتور أو خارج حدود الملف.")
        }
        val buffer = ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN)
        var cursor = position
        while (buffer.hasRemaining()) {
            val count = channel.read(buffer, cursor)
            if (count <= 0) throw IOException("تعذّرت قراءة بيانات PCK.")
            cursor += count
        }
        buffer.flip()
        return buffer
    }

    private fun safeAdd(left: Long, right: Long): Long {
        if (left < 0 || right < 0 || left > Long.MAX_VALUE - right) {
            throw IOException("تجاوز رقمي في إزاحات PCK.")
        }
        return left + right
    }
}
