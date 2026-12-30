package com.example.pckapk

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import java.io.IOException
import java.util.Locale

object MonoAssemblies {
    private const val TARGET = ".mono/assemblies/Release/"
    private const val MAX_DEPTH = 64

    fun collect(context: Context, data: Uri, bcl: Uri?, log: (String) -> Unit): List<PckFile> {
        val found = LinkedHashMap<String, PckFile>()

        fun add(path: String, uri: Uri) {
            val clean = path.replace('\\', '/')
            val parts = clean.split('/')
            if (clean.isBlank() || parts.any { it.isBlank() || it == "." || it == ".." } ||
                clean.startsWith('/') || clean.contains(':')
            ) {
                throw IOException("مسار مكتبة Mono غير صالح: $path")
            }
            found[clean.lowercase(Locale.ROOT)] = PckFile(TARGET + clean, uri)
        }

        fun children(tree: Uri, documentId: String): List<Child> {
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, documentId)
            val columns = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE
            )
            val result = mutableListOf<Child>()
            context.contentResolver.query(childrenUri, columns, null, null, null)?.use { cursor ->
                val idColumn =
                    cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameColumn =
                    cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeColumn =
                    cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
                while (cursor.moveToNext()) {
                    val name = cursor.getString(nameColumn) ?: continue
                    val id = cursor.getString(idColumn) ?: continue
                    val isDirectory =
                        cursor.getString(mimeColumn) == DocumentsContract.Document.MIME_TYPE_DIR
                    val uri = DocumentsContract.buildDocumentUriUsingTree(tree, id)
                    result += Child(name, id, uri, isDirectory)
                }
            } ?: throw IOException("تعذّرت قراءة محتويات مجلد Mono.")
            return result
        }

        fun rootInfo(tree: Uri): Pair<String, String> {
            if (!DocumentsContract.isTreeUri(tree)) {
                throw IOException("اختر مجلدًا من منتقي ملفات Android.")
            }
            val id = DocumentsContract.getTreeDocumentId(tree)
            val uri = DocumentsContract.buildDocumentUriUsingTree(tree, id)
            val name = context.contentResolver.query(
                uri,
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                val index = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                if (cursor.moveToFirst() && index >= 0) cursor.getString(index) else null
            } ?: id.substringAfterLast(':')
            return id to name
        }

        fun walk(
            tree: Uri,
            id: String,
            prefix: String,
            flattenDlls: Boolean,
            depth: Int = 0
        ) {
            if (depth > MAX_DEPTH) throw IOException("تداخل مجلدات Mono أعمق من المسموح.")
            for (child in children(tree, id)) {
                if (child.isDirectory) {
                    walk(
                        tree,
                        child.id,
                        if (flattenDlls) prefix else prefix + child.name + "/",
                        flattenDlls,
                        depth + 1
                    )
                } else if (!flattenDlls || child.name.endsWith(".dll", ignoreCase = true)) {
                    add(prefix + child.name, child.uri)
                }
            }
        }

        fun findDirectory(tree: Uri, id: String, name: String): Child? =
            children(tree, id).firstOrNull {
                it.isDirectory && it.name.equals(name, ignoreCase = true)
            }

        log("قراءة مكتبات C#…")
        val (dataRootId, dataRootName) = rootInfo(data)
        val dataChildren = children(data, dataRootId)
        val assemblies = dataChildren.firstOrNull {
            it.isDirectory && it.name.equals("Assemblies", ignoreCase = true)
        }
        val monoRoot = dataChildren.firstOrNull {
            it.isDirectory && it.name.equals("Mono", ignoreCase = true)
        }

        if (assemblies != null) {
            val monoLib = monoRoot?.let { findDirectory(data, it.id, "lib") }
            if (monoLib != null) walk(data, monoLib.id, "", flattenDlls = true)
            walk(data, assemblies.id, "", flattenDlls = false)
        } else if (dataRootName.equals("Assemblies", ignoreCase = true)) {
            walk(data, dataRootId, "", flattenDlls = false)
        } else if (dataRootName.equals("Mono", ignoreCase = true)) {
            walk(data, dataRootId, "", flattenDlls = true)
        } else {
            val monoLib = monoRoot?.let { findDirectory(data, it.id, "lib") }
            if (monoLib != null) walk(data, monoLib.id, "", flattenDlls = true)
            walk(data, dataRootId, "", flattenDlls = false)
        }

        if (bcl != null) {
            val (bclRootId, _) = rootInfo(bcl)
            val bclChildren = children(bcl, bclRootId)
            if (bclChildren.none {
                    !it.isDirectory && it.name.equals("mscorlib.dll", ignoreCase = true)
                }
            ) {
                throw IOException("مجلد مكتبات Android المختار لا يحتوي mscorlib.dll.")
            }
            bclChildren.filter { it.isDirectory }.forEach {
                walk(bcl, it.id, "", flattenDlls = true)
            }
            bclChildren.filter { !it.isDirectory && it.name.endsWith(".dll", ignoreCase = true) }
                .forEach { add(it.name, it.uri) }
        }

        if (found.keys.none { it.substringAfterLast('/').equals("mscorlib.dll", true) }) {
            throw IOException("لم يتم العثور على mscorlib.dll. اختر مجلد بيانات Mono.")
        }
        if (found.keys.none { it.substringAfterLast('/').equals("godotsharp.dll", true) }) {
            throw IOException("لم يتم العثور على GodotSharp.dll في مجلد بيانات Mono.")
        }
        if (found.keys.none { it.substringAfterLast('/').equals("mono.android.dll", true) }) {
            log("تنبيه: لم يتم العثور على Mono.Android.dll في المجلدين المختارين.")
        }
        if (bcl == null) log("تنبيه: لم تُختر مكتبات monodroid؛ قد لا تعمل مكتبات C# على Android.")
        log("تم العثور على ${found.size} مكتبة/ملف Mono.")
        return found.values.toList()
    }

    private data class Child(
        val name: String,
        val id: String,
        val uri: Uri,
        val isDirectory: Boolean
    )
}
