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
        monoData: Uri?,
        monoBcl: Uri?,
        log: (String) -> Unit
    ): Uri {
        require(packs.isNotEmpty()) { "اختر ملف PCK واحدًا على الأقل." }
        val workDir = File(context.cacheDir, "apk-build-${System.nanoTime()}").apply {
            if (!mkdirs()) throw IOException("تعذّر إنشاء مجلد العمل.")
        }
        try {
            val template = File(workDir, "template.apk")
            log("نسخ قالب Godot…")
            open(templateUri).use { input ->
                FileOutputStream(template).use { output -> input.copyTo(output, BUFFER_SIZE) }
            }
            validateTemplate(template)

            val monoAssemblies =
                if (monoData != null) MonoAssemblies.collect(context, monoData, monoBcl, log)
                else emptyList()

            val mergedPack = File(workDir, "main.pck")
            PckMerger.merge(context.contentResolver, packs, mergedPack, log)

            val unsigned = File(workDir, "unsigned.apk")
            log("إضافة الحزمة المدمجة وملف أوامر Godot إلى القالب…")
            repack(template, mergedPack, unsigned, monoAssemblies, log)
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
            if (zip.getEntry("AndroidManifest.xml") == null || zip.getEntry("classes.dex") == null) {
                throw IOException("قالب APK غير صالح أو لا يحتوي على تطبيق Android قابل للتشغيل.")
            }
        }
    }

    private fun repack(
        template: File,
        mainPack: File,
        outputFile: File,
        assemblies: List<PckFile>,
        log: (String) -> Unit
    ) {
        val commandLine = commandLine(listOf("--main-pack", "res://main.pck"))
        val counter = CountingStream(BufferedOutputStream(FileOutputStream(outputFile)))
        val names = HashSet<String>()
        val replacementPaths = assemblies.map { "assets/${it.name}" }.toSet()
        ZipFile(template).use { input ->
            ZipOutputStream(counter, StandardCharsets.UTF_8).use { output ->
                output.setLevel(6)
                val buffer = ByteArray(BUFFER_SIZE)
                val entries = input.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (isSignatureFile(entry.name) ||
                        entry.name == MAIN_PACK_PATH ||
                        entry.name == COMMAND_LINE_PATH ||
                        entry.name in replacementPaths
                    ) continue
                    if (!names.add(entry.name)) throw IOException("اسم ZIP مكرر في القالب: ${entry.name}")
                    copyEntry(input, entry, output, counter, buffer)
                }

                log("إضافة main.pck…")
                val packEntry = ZipEntry(MAIN_PACK_PATH).apply { time = FIXED_TIME }
                val (packSize, packCrc) = checksum(mainPack)
                putStored(output, counter, packEntry, packSize, packCrc, 4)
                FileInputStream(mainPack).use { it.copyTo(output, BUFFER_SIZE) }
                output.closeEntry()

                val commandEntry = ZipEntry(COMMAND_LINE_PATH).apply { time = FIXED_TIME }
                val commandCrc = CRC32().apply { update(commandLine) }.value
                putStored(output, counter, commandEntry, commandLine.size.toLong(), commandCrc, 4)
                output.write(commandLine)
                output.closeEntry()

                for (assembly in assemblies) {
                    val entryName = "assets/${assembly.name}"
                    if (!names.add(entryName)) {
                        throw IOException("مسار Mono مكرر في APK: $entryName")
                    }
                    log("إضافة ${assembly.name}…")
                    val (size, crc) = checksum(assembly.uri)
                    val assemblyEntry = ZipEntry(entryName).apply { time = FIXED_TIME }
                    putStored(output, counter, assemblyEntry, size, crc, 4)
                    open(assembly.uri).use { it.copyTo(output, BUFFER_SIZE) }
                    output.closeEntry()
                }
            }
        }
        if (outputFile.length() >= Int.MAX_VALUE) {
            throw IOException("حجم APK يتجاوز حد ZIP البالغ 2 GiB.")
        }
    }

    private fun copyEntry(
        input: ZipFile,
        entry: ZipEntry,
        output: ZipOutputStream,
        counter: CountingStream,
        buffer: ByteArray
    ) {
        val copy = ZipEntry(entry.name).apply {
            time = entry.time
            comment = entry.comment
            method = entry.method
        }
        if (entry.method == ZipEntry.STORED) {
            copy.size = entry.size
            copy.compressedSize = entry.size
            copy.crc = entry.crc
            putStored(
                output,
                counter,
                copy,
                entry.size,
                entry.crc,
                if (entry.name.startsWith("lib/") && entry.name.endsWith(".so")) 16 * 1024 else 4
            )
        } else {
            output.putNextEntry(copy)
        }
        input.getInputStream(entry).use { it.copyTo(output, buffer.size) }
        output.closeEntry()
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
        val prefix = counter.count + LOCAL_HEADER_SIZE + nameLength + ALIGNMENT_FIELD_SIZE
        val padding = ((alignment - (prefix % alignment)) % alignment).toInt()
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

    private fun commandLine(arguments: List<String>): ByteArray {
        val output = java.io.ByteArrayOutputStream()
        fun writeInt(value: Int) {
            output.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array())
        }
        writeInt(arguments.size)
        for (argument in arguments) {
            val bytes = argument.toByteArray(StandardCharsets.UTF_8)
            writeInt(bytes.size)
            output.write(bytes)
        }
        return output.toByteArray()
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
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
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

    private fun checksum(uri: Uri): Pair<Long, Long> {
        val crc = CRC32()
        var size = 0L
        open(uri).use { input ->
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

    private fun open(uri: Uri): InputStream =
        context.contentResolver.openInputStream(uri) ?: throw IOException("تعذّر فتح الملف المحدد.")

    private fun isSignatureFile(name: String): Boolean {
        if (!name.startsWith("META-INF/", ignoreCase = true)) return false
        val leaf = name.substringAfterLast('/').uppercase(Locale.ROOT)
        return leaf == "MANIFEST.MF" || leaf == "INDEX.LIST" || leaf.startsWith("SIG-") ||
            leaf.endsWith(".SF") || leaf.endsWith(".RSA") ||
            leaf.endsWith(".DSA") || leaf.endsWith(".EC")
    }

    private fun outputFileName(firstPackName: String): String {
        val base = firstPackName.substringBeforeLast('.', firstPackName)
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .take(100)
            .ifBlank { "Godot-game" }
        return "$base.apk"
    }

    private companion object {
        const val MAIN_PACK_PATH = "assets/main.pck"
        const val COMMAND_LINE_PATH = "assets/_cl_"
        const val APK_MIME = "application/vnd.android.package-archive"
        const val BUFFER_SIZE = 64 * 1024
        const val FIXED_TIME = 1_600_000_000_000L
        const val LOCAL_HEADER_SIZE = 30L
        const val ALIGNMENT_FIELD_SIZE = 6
        const val ALIGNMENT_EXTRA_ID = 0xD935
    }
}
