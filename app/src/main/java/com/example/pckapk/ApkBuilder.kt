package com.example.pckapk

import android.content.Context
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.android.apksig.ApkSigner
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.Calendar
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import javax.security.auth.x500.X500Principal

object ApkBuilder {
    private const val SIGNING_ALIAS = "pckapk-local-signing-key"
    private const val MAIN_PACK_ASSET = "assets/main.pck"
    private const val COMMAND_LINE_ASSET = "assets/_cl_"
    private const val BUFFER_SIZE = 64 * 1024

    fun build(
        context: Context,
        templateUri: Uri,
        mainPackUri: Uri,
        destinationUri: Uri
    ) {
        val workDir = File(context.cacheDir, "apk-build-${System.nanoTime()}").apply {
            if (!mkdirs()) throw IOException("تعذّر إنشاء مجلد العمل")
        }
        val template = File(workDir, "template.apk")
        val pack = File(workDir, "main.pck")
        val unsignedApk = File(workDir, "unsigned.apk")
        val signedApk = File(workDir, "signed.apk")
        try {
            copyFromUri(context, templateUri, template)
            copyFromUri(context, mainPackUri, pack)
            requireZipTemplate(template)
            assemble(template, pack, unsignedApk)
            sign(context, unsignedApk, signedApk)
            copyToUri(context, signedApk, destinationUri)
        } finally {
            workDir.deleteRecursively()
        }
    }

    private fun requireZipTemplate(file: File) {
        ZipFile(file).use { zip ->
            if (zip.getEntry("AndroidManifest.xml") == null) {
                throw IOException("الملف المختار ليس APK صالحًا: لا يوجد AndroidManifest.xml")
            }
            if (zip.getEntry("classes.dex") == null) {
                throw IOException("قالب Godot غير مكتمل: لا يوجد classes.dex")
            }
        }
    }

    private fun assemble(templateFile: File, packFile: File, outputFile: File) {
        val commandLine = "--main-pack\nres://main.pck\n".toByteArray(StandardCharsets.UTF_8)
        val names = HashSet<String>()
        val counter = CountingOutputStream(FileOutputStream(outputFile))
        ZipFile(templateFile).use { source ->
            ZipOutputStream(counter, StandardCharsets.UTF_8).use { output ->
                output.setLevel(6)
                val entries = source.entries()
                val buffer = ByteArray(BUFFER_SIZE)
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (isOldSignature(entry.name) ||
                        entry.name == MAIN_PACK_ASSET ||
                        entry.name == COMMAND_LINE_ASSET
                    ) {
                        continue
                    }
                    if (!names.add(entry.name)) throw IOException("اسم ZIP مكرر في القالب: ${entry.name}")
                    copyZipEntry(source, entry, output, counter, buffer)
                }
                putFile(output, MAIN_PACK_ASSET, packFile)
                putBytes(output, COMMAND_LINE_ASSET, commandLine)
            }
        }
    }

    private fun copyZipEntry(
        source: ZipFile,
        entry: ZipEntry,
        output: ZipOutputStream,
        counter: CountingOutputStream,
        buffer: ByteArray
    ): ZipEntry {
        val outEntry = ZipEntry(entry.name)
        if (entry.time >= 0) outEntry.time = entry.time
        outEntry.comment = entry.comment
        outEntry.method = entry.method
        if (entry.method == ZipEntry.STORED) {
            outEntry.size = entry.size
            outEntry.compressedSize = entry.size
            outEntry.crc = entry.crc
            outEntry.extra = alignmentExtra(
                counter.count,
                entry.name.toByteArray(StandardCharsets.UTF_8).size,
                if (entry.name.endsWith(".so", ignoreCase = true)) 16 else 4
            )
        }
        output.putNextEntry(outEntry)
        source.getInputStream(entry).use { input ->
            copyStream(input, output, buffer)
        }
        output.closeEntry()
        return outEntry
    }

    private fun putFile(
        output: ZipOutputStream,
        name: String,
        file: File
    ) {
        val entry = ZipEntry(name)
        entry.method = ZipEntry.DEFLATED
        output.putNextEntry(entry)
        FileInputStream(file).use { copyStream(it, output, ByteArray(BUFFER_SIZE)) }
        output.closeEntry()
    }

    private fun putBytes(
        output: ZipOutputStream,
        name: String,
        bytes: ByteArray
    ) {
        val entry = ZipEntry(name)
        entry.method = ZipEntry.DEFLATED
        output.putNextEntry(entry)
        output.write(bytes)
        output.closeEntry()
    }

    private fun alignmentExtra(offset: Long, nameLength: Int, alignment: Int): ByteArray {
        val padding = ((alignment - ((offset + 30 + nameLength + 4) % alignment)) % alignment).toInt()
        return byteArrayOf(
            0xD9.toByte(), 0x35, padding.toByte(), 0x00
        ) + ByteArray(padding)
    }

    private fun isOldSignature(name: String): Boolean {
        if (!name.startsWith("META-INF/", ignoreCase = true)) return false
        val leaf = name.substringAfterLast('/').uppercase(Locale.ROOT)
        return leaf == "MANIFEST.MF" || leaf == "INDEX.LIST" || leaf.startsWith("SIG-") ||
            leaf.endsWith(".SF") || leaf.endsWith(".RSA") ||
            leaf.endsWith(".DSA") || leaf.endsWith(".EC")
    }

    private fun sign(context: Context, input: File, output: File) {
        val (privateKey, certificate) = signingIdentity(context)
        val signer = ApkSigner.SignerConfig.Builder(
            "PckApk",
            privateKey,
            listOf(certificate)
        ).build()
        ApkSigner.Builder(listOf(signer))
            .setInputApk(input)
            .setOutputApk(output)
            .setMinSdkVersion(29)
            .setV1SigningEnabled(true)
            .setV2SigningEnabled(true)
            .setV3SigningEnabled(true)
            .build()
            .sign()
    }

    private fun signingIdentity(context: Context): Pair<PrivateKey, X509Certificate> {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!store.containsAlias(SIGNING_ALIAS)) {
            val start = Calendar.getInstance()
            val end = Calendar.getInstance().apply { add(Calendar.YEAR, 25) }
            val spec = KeyGenParameterSpec.Builder(
                SIGNING_ALIAS,
                KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY
            )
                .setKeySize(3072)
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
        val key = store.getKey(SIGNING_ALIAS, null) as? PrivateKey
            ?: throw IOException("تعذّر الوصول إلى مفتاح التوقيع المحلي")
        val cert = store.getCertificate(SIGNING_ALIAS) as? X509Certificate
            ?: throw IOException("تعذّر قراءة شهادة التوقيع")
        return key to cert
    }

    private fun copyFromUri(context: Context, uri: Uri, destination: File) {
        val input = context.contentResolver.openInputStream(uri)
            ?: throw IOException("تعذّر فتح الملف المحدد")
        input.use { source ->
            FileOutputStream(destination).use { target ->
                copyStream(source, target, ByteArray(BUFFER_SIZE))
            }
        }
        if (destination.length() == 0L) throw IOException("الملف المحدد فارغ")
    }

    private fun copyToUri(context: Context, source: File, uri: Uri) {
        val output = context.contentResolver.openOutputStream(uri, "w")
            ?: throw IOException("تعذّر فتح ملف الإخراج")
        output.use { target ->
            FileInputStream(source).use { copyStream(it, target, ByteArray(BUFFER_SIZE)) }
        }
    }

    private fun copyStream(input: java.io.InputStream, output: OutputStream, buffer: ByteArray) {
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            output.write(buffer, 0, read)
        }
    }

    private class CountingOutputStream(output: OutputStream) : OutputStream() {
        private val delegate = output
        var count: Long = 0
            private set

        override fun write(value: Int) {
            delegate.write(value)
            count++
        }

        override fun write(buffer: ByteArray, offset: Int, length: Int) {
            delegate.write(buffer, offset, length)
            count += length
        }

        override fun flush() = delegate.flush()

        override fun close() = delegate.close()
    }
}
