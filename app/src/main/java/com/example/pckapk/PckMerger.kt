package com.example.pckapk

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.security.MessageDigest

object PckMerger {
    private const val MAGIC = 0x43504447
    private const val DIRECTORY_ENCRYPTED = 1
    private const val RELATIVE_FILE_BASE = 2
    private const val SPARSE_BUNDLE = 4
    private const val FILE_ENCRYPTED = 1
    private const val FILE_REMOVED = 2
    private const val MAX_ENTRIES = 500_000
    private const val MAX_PATH_BYTES = 1 shl 20
    private const val ALIGNMENT = 32L
    private const val COPY_BUFFER_SIZE = 64 * 1024
    private const val MAX_PCK_SIZE = Int.MAX_VALUE.toLong()

    private data class GodotVersion(val major: Int, val minor: Int, val patch: Int) :
        Comparable<GodotVersion> {
        override fun compareTo(other: GodotVersion): Int =
            compareValuesBy(this, other, { it.major }, { it.minor }, { it.patch })

        override fun toString(): String = "$major.$minor.$patch"
    }

    private data class Entry(
        val path: String,
        val offset: Long,
        val size: Long,
        val md5: ByteArray,
        val flags: Int,
        val source: FileChannel
    )

    private data class Pack(
        val format: Int,
        val version: GodotVersion,
        val entries: List<Entry>
    )

    fun merge(
        resolver: ContentResolver,
        inputs: List<PckFile>,
        output: File,
        log: (String) -> Unit
    ) {
        require(inputs.isNotEmpty()) { "لم يتم اختيار أي حزمة." }
        val channels = mutableListOf<FileChannel>()
        try {
            val parsed = inputs.map { input ->
                log("قراءة ${input.name}…")
                val descriptor = resolver.openFileDescriptor(input.uri, "r")
                    ?: throw IOException("تعذّر فتح ${input.name}.")
                val stream = ParcelFileDescriptor.AutoCloseInputStream(descriptor)
                val channel = stream.channel
                channels.add(channel)
                try {
                    parse(channel)
                } catch (e: Exception) {
                    throw IOException("${input.name}: ${e.message ?: "بيانات PCK غير صالحة"}", e)
                }
            }

            val first = parsed.first()
            if (parsed.any { it.format != first.format }) {
                throw IOException("الحزم المختارة تستخدم صيغ PCK مختلفة.")
            }
            if (parsed.any { it.version.major != first.version.major }) {
                throw IOException("الحزم المختارة صادرة من أجيال Godot مختلفة.")
            }
            val targetVersion = parsed.maxOf { it.version }

            val merged = LinkedHashMap<String, Entry>()
            var replaced = 0
            for (pack in parsed) {
                for (entry in pack.entries) {
                    if (entry.flags and FILE_REMOVED != 0) {
                        merged.remove(entry.path)
                    } else {
                        if (merged.put(entry.path, entry) != null) replaced++
                    }
                }
            }
            log("Godot $targetVersion — ${merged.size} ملف؛ استُبدل $replaced ملفًا.")
            write(output, first.format, targetVersion, merged.values.toList(), log)
            log("اكتمل دمج ملفات PCK.")
        } finally {
            channels.forEach { runCatching { it.close() } }
        }
    }

    private fun parse(channel: FileChannel): Pack {
        val length = channel.size()
        val head = read(channel, 0, 20)
        if (head.int != MAGIC) throw IOException("الملف لا يبدأ بترويسة GDPC.")
        val format = head.int
        if (format !in 1..3) throw IOException("صيغة PCK رقم $format غير مدعومة.")
        val version = GodotVersion(head.int, head.int, head.int)
        if (version.major !in 1..10 || version.minor < 0 || version.patch < 0) {
            throw IOException("إصدار Godot في الترويسة غير صالح.")
        }

        var fileBase = 0L
        var directoryPosition: Long
        if (format == 1) {
            directoryPosition = 84L
        } else {
            val flagsAndBase = read(channel, 20, if (format == 3) 20 else 12)
            val flags = flagsAndBase.int
            if (flags and DIRECTORY_ENCRYPTED != 0) {
                throw IOException("دليل الملفات مشفّر ولا يمكن دمجه دون مفتاح التشفير.")
            }
            if (flags and SPARSE_BUNDLE != 0) {
                throw IOException("صيغة PCK المجزأة (sparse) غير مدعومة.")
            }
            fileBase = flagsAndBase.long
            directoryPosition = when (format) {
                2 -> 96L
                else -> flagsAndBase.long
            }
        }
        val minimumDirectoryPosition = if (format == 1) 84L else if (format == 2) 96L else 104L
        if (directoryPosition < minimumDirectoryPosition ||
            directoryPosition > length - Integer.BYTES
        ) {
            throw IOException("إزاحة دليل ملفات PCK غير صالحة.")
        }

        val countBuffer = read(channel, directoryPosition, 4)
        val count = Integer.toUnsignedLong(countBuffer.int)
        if (count > MAX_ENTRIES.toLong()) throw IOException("عدد ملفات PCK أكبر من الحد المدعوم.")
        var position = directoryPosition + 4
        val records = ArrayList<Entry>(count.toInt())
        val recordBytes = if (format == 1) 32 else 36

        repeat(count.toInt()) {
            val pathSize = Integer.toUnsignedLong(read(channel, position, 4).int)
            position += 4
            if (pathSize == 0L || pathSize > MAX_PATH_BYTES.toLong()) {
                throw IOException("طول مسار غير صالح داخل PCK.")
            }
            val pathBytes = read(channel, position, pathSize.toInt())
            position += pathSize
            val path = normalizePath(
                ByteArray(pathBytes.remaining()).also(pathBytes::get).toString(Charsets.UTF_8)
                    .trimEnd('\u0000')
            )
            val record = read(channel, position, recordBytes)
            position += recordBytes
            val storedOffset = record.long
            val size = record.long
            val md5 = ByteArray(16).also(record::get)
            val flags = if (format == 1) 0 else record.int
            if (flags and FILE_ENCRYPTED != 0) {
                throw IOException("الملف المشفّر غير مدعوم: $path")
            }
            if (storedOffset < 0 || size < 0) throw IOException("حجم أو إزاحة غير صالحة: $path")
            if (flags and FILE_REMOVED == 0) {
                val offset = safeAdd(fileBase, storedOffset)
                if (!fits(offset, size, length)) throw IOException("بيانات الملف خارج حدود PCK: $path")
                records.add(Entry(path, offset, size, md5, flags, channel))
            } else {
                records.add(Entry(path, 0, 0, md5, flags, channel))
            }
            if (position > length) throw IOException("دليل PCK مبتور.")
        }
        return Pack(format, version, records)
    }

    private fun normalizePath(raw: String): String {
        val path = raw.replace('\\', '/')
        val relative = when {
            path.startsWith("res://") -> path.removePrefix("res://")
            path.startsWith("/") || path.contains(':') -> throw IOException("مسار غير آمن داخل PCK.")
            else -> path
        }
        val parts = relative.split('/')
        if (relative.isBlank() || parts.any { it == ".." || it.isBlank() }) {
            throw IOException("مسار غير صالح داخل PCK: $raw")
        }
        return "res://${parts.joinToString("/")}"
    }

    private fun write(
        output: File,
        format: Int,
        version: GodotVersion,
        entries: List<Entry>,
        log: (String) -> Unit
    ) {
        val pathBytes = entries.map { it.path.toByteArray(Charsets.UTF_8) }
        val pathLengths = pathBytes.map {
            if (format == 1) it.size else align(it.size.toLong(), 4L).toInt()
        }
        val recordLength = if (format == 1) 32 else 36
        val headerLength = when (format) {
            1 -> 84
            2 -> 96
            else -> 104
        }
        var directoryLength = 4L
        for (i in entries.indices) {
            directoryLength = safeAdd(directoryLength, 4L + pathLengths[i] + recordLength)
        }
        val fileBase = align(safeAdd(headerLength.toLong(), directoryLength), ALIGNMENT)
        if (fileBase >= MAX_PCK_SIZE) throw IOException("دليل PCK المدمج أكبر من حد ZIP.")
        var nextDataOffset = fileBase
        val newOffsets = LongArray(entries.size)
        for (i in entries.indices) {
            newOffsets[i] = nextDataOffset
            nextDataOffset = align(safeAdd(nextDataOffset, entries[i].size), ALIGNMENT)
            if (nextDataOffset >= MAX_PCK_SIZE) throw IOException("حجم PCK المدمج يتجاوز 2 GiB.")
        }

        output.parentFile?.let { if (!it.exists() && !it.mkdirs()) throw IOException("تعذّر إنشاء مجلد العمل.") }
        RandomAccessFile(output, "rw").use { file ->
            file.setLength(0)
            val channel = file.channel
            val header = littleEndian(headerLength)
            header.putInt(MAGIC).putInt(format)
                .putInt(version.major).putInt(version.minor).putInt(version.patch)
            if (format >= 2) {
                val flags = if (format == 3) RELATIVE_FILE_BASE else 0
                header.putInt(flags).putLong(fileBase)
                if (format == 3) header.putLong(headerLength.toLong())
            }
            header.position(header.limit())
            header.flip()
            writeFully(channel, header)

            val count = littleEndian(4).putInt(entries.size)
            count.flip()
            writeFully(channel, count)
            entries.forEachIndexed { index, entry ->
                val pathSize = pathLengths[index]
                val record = littleEndian(4 + pathSize + recordLength)
                record.putInt(pathSize).put(pathBytes[index])
                while (record.position() < 4 + pathSize) record.put(0)
                record.putLong(
                    if (format == 1) newOffsets[index] else newOffsets[index] - fileBase
                )
                record.putLong(entry.size)
                record.put(entry.md5)
                if (format >= 2) record.putInt(entry.flags and FILE_REMOVED.inv())
                record.flip()
                writeFully(channel, record)
            }

            val buffer = ByteBuffer.allocate(COPY_BUFFER_SIZE)
            val digest = MessageDigest.getInstance("MD5")
            var mismatchCount = 0
            entries.forEachIndexed { index, entry ->
                if (index % 100 == 0) log("دمج الملفات ${index + 1} / ${entries.size}…")
                channel.position(newOffsets[index])
                digest.reset()
                var copied = 0L
                while (copied < entry.size) {
                    buffer.clear()
                    buffer.limit(minOf(buffer.capacity().toLong(), entry.size - copied).toInt())
                    val read = entry.source.read(buffer, entry.offset + copied)
                    if (read <= 0) throw IOException("تعذّرت قراءة ${entry.path}.")
                    buffer.flip()
                    digest.update(buffer.asReadOnlyBuffer())
                    while (buffer.hasRemaining()) channel.write(buffer)
                    copied += read
                }
                val actualMd5 = digest.digest()
                if (entry.md5.any { it.toInt() != 0 } && !actualMd5.contentEquals(entry.md5)) {
                    mismatchCount++
                }
            }
            file.setLength(nextDataOffset)
            if (mismatchCount > 0) {
                log("تحذير: لم تتطابق بصمة MD5 لعدد $mismatchCount من الملفات.")
            }
        }
    }

    private fun read(channel: FileChannel, position: Long, length: Int): ByteBuffer {
        if (position < 0 || length < 0 || position > channel.size() - length) {
            throw IOException("ملف PCK مبتور أو تالف.")
        }
        val buffer = littleEndian(length)
        var offset = position
        while (buffer.hasRemaining()) {
            val count = channel.read(buffer, offset)
            if (count <= 0) throw IOException("تعذّرت قراءة بيانات PCK.")
            offset += count
        }
        buffer.flip()
        return buffer
    }

    private fun writeFully(channel: FileChannel, buffer: ByteBuffer) {
        while (buffer.hasRemaining()) channel.write(buffer)
    }

    private fun littleEndian(size: Int): ByteBuffer =
        ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)

    private fun align(value: Long, boundary: Long): Long {
        if (value > Long.MAX_VALUE - (boundary - 1)) throw IOException("تجاوز رقمي في حجم PCK.")
        return (value + boundary - 1) / boundary * boundary
    }

    private fun safeAdd(left: Long, right: Long): Long {
        if (left < 0 || right < 0 || left > Long.MAX_VALUE - right) {
            throw IOException("تجاوز رقمي في إزاحة PCK.")
        }
        return left + right
    }

    private fun fits(offset: Long, size: Long, fileLength: Long): Boolean =
        offset >= 0 && size >= 0 && offset <= fileLength && size <= fileLength - offset
}
