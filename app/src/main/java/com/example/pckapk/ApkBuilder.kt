package com.example.pckapk

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.android.apksig.ApkSigner
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.Calendar
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import javax.security.auth.x500.X500Principal

data class PckFile(val name: String, val uri: Uri)

private class CountingStream(out: OutputStream) : FilterOutputStream(out) {
    var count = 0L
        private set

    override fun write(value: Int) {
        out.write(value)
        count++
    }

    override fun write(buffer: ByteArray, offset: Int, length: Int) {
        out.write(buffer, offset, length)
        count += length
    }
}

class ApkBuilder(private val context: Context) {
    fun build(
        templateUri: Uri,
        packs: List<PckFile>,
        gameDllsUri: Uri?,
        monodroidUri: Uri,
        log: (String) -> Unit
    ): Uri {
        if (packs.isEmpty()) throw IOException("اختر ملف PCK أو EXE واحدًا على الأقل.")
        val workDir = File(context.cacheDir, "apk-build-${System.nanoTime()}").apply {
            if (!mkdirs()) throw IOException("تعذّر إنشاء مجلد العمل.")
        }
        try {
            log("التحقق من مجلد monodroid…")
            MonoAssemblies.validateMonodroid(context, monodroidUri)
            val template = File(workDir, "template.apk")
            log("نسخ قالب Godot…")
            open(templateUri).use { input ->
                FileOutputStream(template).use { output -> input.copyTo(output, BUFFER_SIZE) }
            }
            validateTemplate(template)

            val assetsDirectory = File(workDir, "assets").apply {
                if (!mkdirs()) throw IOException("تعذّر إنشاء مجلد الأصول المؤقت.")
            }
            for (pack in packs) {
                val extension = pack.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                if (extension != "pck" && extension != "exe") {
                    throw IOException("نوع الملف غير مدعوم: ${pack.name}. اختر PCK أو EXE.")
                }
                log("فحص واستخراج ${pack.name}…")
                PckUnpacker.unpack(context, pack.uri, pack.name, assetsDirectory, log)
            }

            val projectBinary = File(assetsDirectory, "project.binary")
            if (!projectBinary.isFile) {
                throw IOException(
                    "لم يتم العثور على assets/project.binary بعد استخراج الحزم؛ " +
                        "تحقق من اختيار حزمة Godot الصحيحة."
                )
            }

            MonoAssemblies.collect(
                context = context,
                gameDlls = gameDllsUri,
                monodroid = monodroidUri,
                assetsDirectory = assetsDirectory,
                log = log
            )

            val unsigned = File(workDir, "unsigned.apk")
            log("إعادة حزم APK مع الموارد المفكوكة…")
            repack(template, assetsDirectory, unsigned)
            val signed = File(workDir, "signed.apk")
            log("توقيع APK…")
            sign(unsigned, signed)

            val outputName = outputFileName(packs.first().name)
            log("حفظ $outputName في مجلد Download…")
            return saveToDownloads(signed, outputName)
        } finally {
            workDir.deleteRecursively()
        }
    }

    private fun validateTemplate(file: File) {
        ZipFile(file).use { zip ->
            if (zip.getEntry("AndroidManifest.xml") == null ||
                zip.getEntry("classes.dex") == null
            ) {
                throw IOException("قالب APK غير صالح أو لا يحتوي تطبيق Android قابلًا للتشغيل.")
            }
        }
    }

    private fun repack(template: File, assetsDirectory: File, outputFile: File) {
        val assetFiles = assetsDirectory.walkTopDown()
            .filter { it.isFile }
            .toList()
        val replacementNames = assetFiles.map { relativeAssetPath(assetsDirectory, it) }.toSet()
        val retainedTemplateEntries = mutableListOf<ZipEntry>()
        val names = HashSet<String>()

        ZipFile(template).use { input ->
            val entries = input.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (isLegacyAssetEntry(entry.name) || entry.name in replacementNames) continue
                if (!names.add(entry.name)) {
                    throw IOException("اسم ZIP مكرر في قالب APK: ${entry.name}")
                }
                retainedTemplateEntries += entry
            }
        }
        val finalCount = retainedTemplateEntries.size + assetFiles.size
        if (finalCount > MAX_ZIP_ENTRIES) {
            throw IOException(
                "عدد إدخالات APK سيكون $finalCount، وهو يتجاوز حد الأمان $MAX_ZIP_ENTRIES " +
                    "قبل حد ZIP القديم البالغ 65,535."
            )
        }
        for (asset in assetFiles) {
            val name = relativeAssetPath(assetsDirectory, asset)
            if (!names.add(name)) throw IOException("اسم مورد مكرر في assets/: $name")
        }
        if (assetFiles.none { it == File(assetsDirectory, "project.binary") }) {
            throw IOException("المورد assets/project.binary مفقود بعد استخراج الحزم.")
        }

        val counter = CountingStream(BufferedOutputStream(FileOutputStream(outputFile)))
        ZipFile(template).use { input ->
            ZipOutputStream(counter).use { output ->
                output.setLevel(6)
                val buffer = ByteArray(BUFFER_SIZE)
                for (entry in retainedTemplateEntries) {
                    copyTemplateEntry(input, entry, output, counter, buffer)
                }
                for (file in assetFiles) {
                    val name = relativeAssetPath(assetsDirectory, file)
                    val entry = ZipEntry(name).apply { time = FIXED_TIME }
                    val (size, crc) = checksum(file)
                    putStored(output, counter, entry, size, crc, 4)
                    FileInputStream(file).use { it.copyTo(output, BUFFER_SIZE) }
                    output.closeEntry()
                }
            }
        }
        if (outputFile.length() >= Int.MAX_VALUE) {
            throw IOException("حجم APK يتجاوز حد ZIP البالغ 2 GiB.")
        }
    }

    private fun copyTemplateEntry(
        input: ZipFile,
        entry: ZipEntry,
        output: ZipOutputStream,
        counter: CountingStream,
        buffer: ByteArray
    ) {
        val isAsset = entry.name == "assets" || entry.name.startsWith("assets/")
        val stored = isAsset || entry.method == ZipEntry.STORED
        val copy = ZipEntry(entry.name).apply {
            time = entry.time
            comment = entry.comment
        }
        if (stored) {
            val (size, crc) = checksum(input, entry, buffer)
            val alignment = if (entry.name.startsWith("lib/") &&
                entry.name.endsWith(".so", ignoreCase = true)
            ) {
                16 * 1024
            } else {
                4
            }
            putStored(output, counter, copy, size, crc, alignment)
        } else {
            copy.method = ZipEntry.DEFLATED
            output.putNextEntry(copy)
        }
        input.getInputStream(entry).use { it.copyTo(output, buffer.size) }
        output.closeEntry()
    }

    private fun isLegacyAssetEntry(name: String): Boolean =
        name == "assets/_cl_" ||
            name.startsWith("assets/_cl_/") ||
            name == "assets/main.pck"

    private fun relativeAssetPath(root: File, file: File): String {
        val rootPath = root.canonicalFile.toPath()
        val filePath = file.canonicalFile.toPath()
        if (!filePath.startsWith(rootPath) || filePath == rootPath) {
            throw IOException("مسار أصل غير آمن: ${file.path}")
        }
        val relative = rootPath.relativize(filePath).toString().replace(File.separatorChar, '/')
        val parts = relative.split('/')
        if (parts.any { it.isBlank() || it == "." || it == ".." || it.contains(':') }) {
            throw IOException("مسار أصل غير صالح: $relative")
        }
        return "assets/$relative"
    }

    private fun putStored(
        output: ZipOutputStream,
        counter: CountingStream,
        entry: ZipEntry,
        size: Long,
        crc: Long,
        alignment: Int
    ) {
        entry.method = ZipEntry.STORED
        entry.size = size
        entry.compressedSize = size
        entry.crc = crc
        val nameLength = entry.name.toByteArray(StandardCharsets.UTF_8).size
        val fixedPrefix = counter.count + LOCAL_HEADER_SIZE + nameLength + ALIGNMENT_FIELD_SIZE
        val padding = (0 until alignment).firstOrNull { candidate ->
            (fixedPrefix + candidate.toLong()) % alignment.toLong() == 0L
        } ?: 0
        entry.extra = ByteBuffer.allocate(ALIGNMENT_FIELD_SIZE + padding)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putShort(ALIGNMENT_EXTRA_ID.toShort())
            .putShort((2 + padding).toShort())
            .putShort(alignment.toShort())
            .array()
            .also { bytes ->
                for (i in 0 until padding) bytes[ALIGNMENT_FIELD_SIZE + i] = 0
            }
        output.putNextEntry(entry)
    }

    private fun sign(input: File, output: File) {
        val (privateKey, certificate) = signingIdentity()
        val config = ApkSigner.SignerConfig.Builder("PckApk", privateKey, listOf(certificate)).build()
        ApkSigner.Builder(listOf(config))
            .setInputApk(input)
            .setOutputApk(output)
            .setMinSdkVersion(29)
            .setV1SigningEnabled(true)
            .setV2SigningEnabled(true)
            .setV3SigningEnabled(true)
            .build()
            .sign()
    }

    private fun signingIdentity(): Pair<PrivateKey, X509Certificate> {
        val alias = "pckapk-local-signing-key"
        val keyStore = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!keyStore.containsAlias(alias)) {
            val start = Calendar.getInstance()
            val end = Calendar.getInstance().apply { add(Calendar.YEAR, 25) }
            val spec = KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY
            )
                .setKeySize(2048)
                .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA512)
                .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1)
                .setCertificateSubject(X500Principal("CN=PckApk Local Signing"))
                .setCertificateSerialNumber(BigInteger.ONE)
                .setCertificateNotBefore(start.time)
                .setCertificateNotAfter(end.time)
                .build()
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore")
                .apply { initialize(spec) }
                .generateKeyPair()
        }
        val privateKey = keyStore.getKey(alias, null) as? PrivateKey
            ?: throw IOException("تعذّر الوصول إلى مفتاح التوقيع.")
        val certificate = keyStore.getCertificate(alias) as? X509Certificate
            ?: throw IOException("تعذّرت قراءة شهادة التوقيع.")
        return privateKey to certificate
    }

    private fun saveToDownloads(file: File, name: String): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, APK_MIME)
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("تعذّر إنشاء APK في مجلد Download.")
        try {
            val output = context.contentResolver.openOutputStream(uri)
                ?: throw IOException("تعذّرت الكتابة في مجلد Download.")
            output.use { stream ->
                FileInputStream(file).use { it.copyTo(stream, BUFFER_SIZE) }
            }
            context.contentResolver.update(
                uri,
                ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) },
                null,
                null
            )
            return uri
        } catch (e: Exception) {
            context.contentResolver.delete(uri, null, null)
            throw e
        }
    }

    private fun checksum(file: File): Pair<Long, Long> {
        val crc = CRC32()
        var size = 0L
        FileInputStream(file).use { input ->
            val buffer = ByteArray(BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                crc.update(buffer, 0, read)
                size += read
            }
        }
        return size to crc.value
    }

    private fun checksum(zip: ZipFile, entry: ZipEntry, buffer: ByteArray): Pair<Long, Long> {
        val crc = CRC32()
        var size = 0L
        zip.getInputStream(entry).use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                crc.update(buffer, 0, read)
                size += read
            }
        }
        return size to crc.value
    }

    private fun open(uri: Uri): InputStream =
        context.contentResolver.openInputStream(uri) ?: throw IOException("تعذّر فتح الملف المحدد.")

    private fun outputFileName(firstPackName: String): String {
        val base = firstPackName.substringBeforeLast('.', firstPackName)
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .take(100)
            .ifBlank { "Godot-game" }
        return "$base.apk"
    }

    private companion object {
        const val APK_MIME = "application/vnd.android.package-archive"
        const val BUFFER_SIZE = 64 * 1024
        const val MAX_ZIP_ENTRIES = 64_000
        const val FIXED_TIME = 1_600_000_000_000L
        const val LOCAL_HEADER_SIZE = 30L
        const val ALIGNMENT_FIELD_SIZE = 6
        const val ALIGNMENT_EXTRA_ID = 0xD935
    }
}
