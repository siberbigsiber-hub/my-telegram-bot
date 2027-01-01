package com.example.pckapk

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale

object MonoAssemblies {
    private const val MAX_DEPTH = 64
    private const val TARGET = ".mono/assemblies/Release"
    private const val BUFFER_SIZE = 64 * 1024

    fun validateMonodroid(context: Context, monodroid: Uri) {
        var foundMonoAndroid = false
        walkTree(context, monodroid) { name, _ ->
            if (name.equals("Mono.Android.dll", ignoreCase = true)) {
                foundMonoAndroid = true
            }
        }
        if (!foundMonoAndroid) {
            throw IOException(
                "لم يتم العثور على Mono.Android.dll في مجلد monodroid. " +
                    "انسخ Mono.Android.dll من bcl/godot_android_ext إلى مجلد monodroid ثم اختره مجددًا."
            )
        }
    }

    fun collect(
        context: Context,
        gameDlls: Uri?,
        monodroid: Uri,
        assetsDirectory: File,
        log: (String) -> Unit
    ): List<File> {
        val assemblyDirectory = File(assetsDirectory, TARGET)
        val flattenedDirectory = File(assetsDirectory, ".mono-assemblies-flat")
        flattenedDirectory.deleteRecursively()
        if (!flattenedDirectory.mkdirs()) {
            throw IOException("تعذّر تجهيز مجلد DLL.")
        }
        val filesByName = LinkedHashMap<String, File>()
        try {
            if (gameDlls != null) {
                log("قراءة ملفات DLL الخاصة باللعبة…")
                walkTree(context, gameDlls) { name, uri ->
                    copyDll(context, uri, name, flattenedDirectory, filesByName)
                }
            }

            val extractedDlls = if (assemblyDirectory.exists()) {
                assemblyDirectory.walkTopDown()
                    .filter { it.isFile && it.extension.equals("dll", ignoreCase = true) }
                    .toList()
            } else {
                emptyList()
            }
            extractedDlls.forEach { source ->
                copyDll(source, source.name, flattenedDirectory, filesByName)
            }

            log("التحقق من مكتبات Android monodroid…")
            walkTree(context, monodroid) { name, uri ->
                copyDll(context, uri, name, flattenedDirectory, filesByName)
            }

            if (assemblyDirectory.exists()) {
                extractedDlls.forEach { source ->
                    if (!source.delete()) throw IOException("تعذّر نقل مكتبة اللعبة: ${source.name}")
                }
            } else if (!assemblyDirectory.mkdirs()) {
                throw IOException("تعذّر إنشاء assets/$TARGET.")
            }
            for (staged in flattenedDirectory.listFiles().orEmpty()) {
                val destination = File(assemblyDirectory, staged.name)
                if (destination.exists() && !destination.delete()) {
                    throw IOException("تعذّر استبدال ${staged.name} في مجلد Release.")
                }
                if (!staged.renameTo(destination)) {
                    throw IOException("تعذّر حفظ ${staged.name} في مجلد Release.")
                }
            }
            removeEmptyDirectories(assemblyDirectory)
            val result = assemblyDirectory.listFiles().orEmpty()
                .filter { it.isFile && it.extension.equals("dll", ignoreCase = true) }
            log("أُضيفت ${result.size} مكتبة DLL إلى assets/$TARGET/.")
            return result
        } finally {
            flattenedDirectory.deleteRecursively()
        }
    }

    private fun walkTree(
        context: Context,
        tree: Uri,
        onDll: (String, Uri) -> Unit
    ) {
        if (!DocumentsContract.isTreeUri(tree)) {
            throw IOException("اختر مجلدًا من منتقي ملفات Android.")
        }
        val rootId = DocumentsContract.getTreeDocumentId(tree)
        val visited = HashSet<String>()

        fun visit(documentId: String, depth: Int) {
            if (depth > MAX_DEPTH) throw IOException("مجلد DLL متداخل أكثر من الحد المسموح.")
            if (!visited.add(documentId)) return
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, documentId)
            val columns = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE
            )
            context.contentResolver.query(childrenUri, columns, null, null, null)?.use { cursor ->
                val idColumn = cursor.getColumnIndexOrThrow(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID
                )
                val nameColumn = cursor.getColumnIndexOrThrow(
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME
                )
                val mimeColumn = cursor.getColumnIndexOrThrow(
                    DocumentsContract.Document.COLUMN_MIME_TYPE
                )
                while (cursor.moveToNext()) {
                    val name = cursor.getString(nameColumn) ?: continue
                    val id = cursor.getString(idColumn) ?: continue
                    val directory =
                        cursor.getString(mimeColumn) == DocumentsContract.Document.MIME_TYPE_DIR
                    if (directory) {
                        visit(id, depth + 1)
                    } else if (name.endsWith(".dll", ignoreCase = true)) {
                        onDll(name, DocumentsContract.buildDocumentUriUsingTree(tree, id))
                    }
                }
            } ?: throw IOException("تعذّرت قراءة مجلد DLL.")
        }

        visit(rootId, 0)
    }

    private fun copyDll(
        context: Context,
        uri: Uri,
        name: String,
        destination: File,
        filesByName: MutableMap<String, File>
    ) {
        validateDllName(name)
        val key = name.lowercase(Locale.ROOT)
        val staged = File(destination, name)
        val input = context.contentResolver.openInputStream(uri)
            ?: throw IOException("تعذّر فتح مكتبة DLL: $name")
        input.use { source ->
            FileOutputStream(staged).use { target -> source.copyTo(target, BUFFER_SIZE) }
        }
        filesByName.put(key, staged)?.takeIf { it != staged }?.delete()
    }

    private fun copyDll(
        source: File,
        name: String,
        destination: File,
        filesByName: MutableMap<String, File>
    ) {
        validateDllName(name)
        val key = name.lowercase(Locale.ROOT)
        val staged = File(destination, name)
        source.inputStream().use { input ->
            FileOutputStream(staged).use { output -> input.copyTo(output, BUFFER_SIZE) }
        }
        filesByName.put(key, staged)?.takeIf { it != staged }?.delete()
    }

    private fun validateDllName(name: String) {
        if (!name.endsWith(".dll", ignoreCase = true) ||
            name.isBlank() || name == "." || name == ".." ||
            name.contains('/') || name.contains('\\') || name.contains(':')
        ) {
            throw IOException("اسم DLL غير صالح: $name")
        }
    }

    private fun removeEmptyDirectories(directory: File) {
        directory.walkBottomUp()
            .filter { it.isDirectory && it != directory && it.list().isNullOrEmpty() }
            .forEach { it.delete() }
    }
}
