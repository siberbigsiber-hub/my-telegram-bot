package com.example.pckapk

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor()
    private var templateUri: Uri? = null
    private val packs = mutableListOf<PckFile>()
    private var gameDllsUri: Uri? = null
    private var monodroidUri: Uri? = null
    private var outputUri: Uri? = null
    private var busy = false

    private lateinit var templateText: TextView
    private lateinit var packSummary: TextView
    private lateinit var packList: LinearLayout
    private lateinit var buildButton: Button
    private lateinit var installButton: Button
    private lateinit var progressBar: ProgressBar
    private lateinit var statusText: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        templateText = findViewById(R.id.txtTemplate)
        packSummary = findViewById(R.id.txtPck)
        packList = findViewById(R.id.packList)
        buildButton = findViewById(R.id.btnBuild)
        installButton = findViewById(R.id.btnInstall)
        progressBar = findViewById(R.id.progress)
        statusText = findViewById(R.id.txtStatus)

        findViewById<Button>(R.id.btnTemplate).setOnClickListener {
            openDocument(REQUEST_TEMPLATE, false)
        }
        findViewById<Button>(R.id.btnPck).setOnClickListener {
            AlertDialog.Builder(this)
                .setItems(arrayOf("اختيار ملفات PCK أو EXE", "اختيار مجلد الحزم")) { _, which ->
                    if (which == 0) openDocument(REQUEST_PACKS, true) else openTree(REQUEST_TREE)
                }
                .show()
        }
        findViewById<Button>(R.id.btnMono).setOnClickListener {
            openTree(REQUEST_GAME_DLLS)
        }
        findViewById<Button>(R.id.btnBcl).setOnClickListener {
            openTree(REQUEST_MONODROID)
        }
        findViewById<Button>(R.id.btnClearMono).setOnClickListener {
            gameDllsUri = null
            monodroidUri = null
            showMono()
        }
        findViewById<Button>(R.id.btnClear).setOnClickListener {
            packs.clear()
            showPacks()
        }
        buildButton.setOnClickListener { buildApk() }
        installButton.setOnClickListener { installApk() }
        renderTemplate()
        showMono()
        showPacks()
        updateControls()
    }

    private fun openDocument(requestCode: Int, multiple: Boolean) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = if (requestCode == REQUEST_TEMPLATE) {
                "application/vnd.android.package-archive"
            } else {
                "*/*"
            }
            if (multiple) putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
            )
        }
        startActivityForResult(intent, requestCode)
    }

    private fun openTree(requestCode: Int) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
            )
        }
        startActivityForResult(intent, requestCode)
    }

    @Deprecated("Uses the platform document picker for broad Android version compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data
        when (requestCode) {
            REQUEST_TEMPLATE -> {
                if (uri == null) return
                if (!displayName(uri).endsWith(".apk", ignoreCase = true)) {
                    appendStatus("اختر ملف قالب بامتداد APK.")
                    return
                }
                persistReadPermission(uri)
                templateUri = uri
                renderTemplate()
                appendStatus("تم اختيار قالب Godot: ${displayName(uri)}")
            }
            REQUEST_PACKS -> {
                val selected = mutableListOf<Uri>()
                data?.clipData?.let { clip ->
                    for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let(selected::add)
                }
                if (selected.isEmpty()) uri?.let(selected::add)
                selected.forEach(::persistReadPermission)
                addPacks(selected.map { PckFile(displayName(it), it) })
            }
            REQUEST_TREE -> {
                if (uri == null) return
                persistReadPermission(uri)
                try {
                    addPacks(listPckChildren(uri))
                } catch (e: Exception) {
                    appendStatus("تعذّر قراءة المجلد: ${e.message ?: e.javaClass.simpleName}")
                }
            }
            REQUEST_GAME_DLLS -> {
                if (uri == null) return
                persistReadPermission(uri)
                gameDllsUri = uri
                showMono()
                appendStatus("تم اختيار مجلد Game_DLLs.")
            }
            REQUEST_MONODROID -> {
                if (uri == null) return
                persistReadPermission(uri)
                monodroidUri = uri
                showMono()
                appendStatus("تم اختيار مجلد monodroid؛ يجب أن يحتوي Mono.Android.dll.")
            }
        }
    }

    private fun listPckChildren(treeUri: Uri): List<PckFile> {
        val result = mutableListOf<PckFile>()
        val columns = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE
        )
        val visited = HashSet<String>()
        fun visit(parentId: String, depth: Int) {
            if (depth > 64) throw IllegalStateException("مجلدات الحزم متداخلة أكثر من الحد المسموح.")
            if (!visited.add(parentId)) return
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
            contentResolver.query(childrenUri, columns, null, null, null)?.use { cursor ->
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
                    if (cursor.getString(mimeColumn) == DocumentsContract.Document.MIME_TYPE_DIR) {
                        visit(id, depth + 1)
                    } else if (isPackName(name)) {
                        result.add(
                            PckFile(name, DocumentsContract.buildDocumentUriUsingTree(treeUri, id))
                        )
                    }
                }
            }
                ?: throw IllegalStateException("مزوّد الملفات لم يُرجع محتويات المجلد")
        }
        visit(DocumentsContract.getTreeDocumentId(treeUri), 0)
        return result
    }

    private fun persistReadPermission(uri: Uri) {
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: SecurityException) {
            appendStatus("سيبقى الوصول إلى ${displayName(uri)} لهذه الجلسة فقط.")
        }
    }

    private fun addPacks(selected: List<PckFile>) {
        val pckFiles = selected.filter { isPackName(it.name) }
        if (pckFiles.isEmpty()) {
            appendStatus("لم يتم اختيار أي ملف بامتداد PCK أو EXE.")
            return
        }
        pckFiles.forEach { pack ->
            packs.removeAll { it.uri == pack.uri }
            packs.add(pack)
        }
        showPacks()
        appendStatus("أُضيف ${pckFiles.size} ملف؛ الحزم تُعالج بالترتيب الظاهر ويمكن تغييره بالسهمين.")
    }

    private fun showPacks() {
        if (!::packList.isInitialized) return
        packList.removeAllViews()
        packs.forEachIndexed { index, pack ->
            val row = LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                orientation = LinearLayout.HORIZONTAL
            }
            row.addView(
                TextView(this).apply {
                    text = "${index + 1}. ${pack.name}"
                    setPadding(0, dp(4), dp(4), dp(4))
                },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
            row.addView(smallButton("↑", index > 0) {
                packs.swap(index, index - 1)
            })
            row.addView(smallButton("↓", index < packs.lastIndex) {
                packs.swap(index, index + 1)
            })
            row.addView(smallButton("×", true) { packs.removeAt(index) })
            packList.addView(row)
        }
        packSummary.text = if (packs.isEmpty()) {
            "لم يتم اختيار ملفات PCK أو EXE"
        } else {
            "الترتيب من الأعلى إلى الأسفل؛ الحزمة اللاحقة تستبدل الملفات المتكررة."
        }
        updateControls()
    }

    private fun smallButton(textValue: String, enabled: Boolean, action: () -> Unit) =
        Button(this).apply {
            text = textValue
            isAllCaps = false
            isEnabled = enabled && !busy
            minWidth = 0
            minimumWidth = 0
            setOnClickListener {
                action()
                showPacks()
            }
        }

    private fun buildApk() {
        val template = templateUri ?: return
        if (packs.isEmpty()) return
        val monodroid = monodroidUri
        if (monodroid == null) {
            appendStatus("اختر مجلد monodroid أولًا؛ يجب أن يحتوي Mono.Android.dll.")
            return
        }
        val selectedPacks = packs.toList()
        val gameDlls = gameDllsUri
        setBusy(true)
        outputUri = null
        installButton.visibility = View.GONE
        statusText.text = "يُرجى الانتظار…"
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        worker.execute {
            try {
                val result = ApkBuilder(applicationContext)
                    .build(template, selectedPacks, gameDlls, monodroid) { message ->
                        runOnUiThread { appendStatus(message) }
                    }
                runOnUiThread {
                    outputUri = result
                    appendStatus("اكتمل البناء. حُفظ APK في مجلد Download.")
                    installButton.visibility = View.VISIBLE
                }
            } catch (e: Exception) {
                runOnUiThread {
                    appendStatus("فشل البناء: ${e.message ?: e.javaClass.simpleName}")
                }
            } finally {
                runOnUiThread {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    setBusy(false)
                }
            }
        }
    }

    private fun installApk() {
        val uri = outputUri ?: return
        if (!packageManager.canRequestPackageInstalls()) {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:$packageName")
                )
            )
            appendStatus("اسمح بالتثبيت من هذا المصدر، ثم اضغط «تثبيت التطبيق» مجددًا.")
            return
        }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, APK_MIME)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(intent)
        } catch (e: Exception) {
            appendStatus("تعذّر فتح مثبت الحزم: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun renderTemplate() {
        templateText.text = templateUri?.let { "القالب: ${displayName(it)}" } ?: "لم يتم اختيار القالب"
    }

    private fun showMono() {
        val dataLabel = gameDllsUri?.let(::treeName) ?: "اختياري"
        val bclLabel = monodroidUri?.let(::treeName) ?: "مطلوب"
        findViewById<TextView>(R.id.txtMono).text = "Game_DLLs: $dataLabel"
        findViewById<TextView>(R.id.txtBcl).text = "monodroid: $bclLabel"
    }

    private fun treeName(uri: Uri): String =
        contentResolver.query(
            DocumentsContract.buildDocumentUriUsingTree(
                uri,
                DocumentsContract.getTreeDocumentId(uri)
            ),
            arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
            null,
            null,
            null
        )?.use { cursor ->
            val index = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            if (cursor.moveToFirst() && index >= 0) cursor.getString(index) else null
        } ?: DocumentsContract.getTreeDocumentId(uri).substringAfterLast(':')

    private fun updateControls() {
        if (!::buildButton.isInitialized) return
        buildButton.isEnabled =
            !busy && templateUri != null && packs.isNotEmpty() && monodroidUri != null
        findViewById<Button>(R.id.btnTemplate).isEnabled = !busy
        findViewById<Button>(R.id.btnPck).isEnabled = !busy
        findViewById<Button>(R.id.btnClear).isEnabled = !busy && packs.isNotEmpty()
        findViewById<Button>(R.id.btnMono).isEnabled = !busy
        findViewById<Button>(R.id.btnBcl).isEnabled = !busy
        findViewById<Button>(R.id.btnClearMono).isEnabled = !busy
    }

    private fun setBusy(value: Boolean) {
        busy = value
        progressBar.visibility = if (busy) View.VISIBLE else View.GONE
        updateControls()
        showPacks()
    }

    private fun appendStatus(message: String) {
        val previous = statusText.text.toString()
        statusText.text = if (previous.isBlank()) message else "$previous\n$message"
    }

    private fun displayName(uri: Uri): String =
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (cursor.moveToFirst() && index >= 0) cursor.getString(index) else null
            } ?: uri.lastPathSegment?.substringAfterLast('/') ?: "file"

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        worker.shutdownNow()
        super.onDestroy()
    }

    private companion object {
        const val REQUEST_TEMPLATE = 10
        const val REQUEST_PACKS = 11
        const val REQUEST_TREE = 12
        const val REQUEST_GAME_DLLS = 13
        const val REQUEST_MONODROID = 14
        const val APK_MIME = "application/vnd.android.package-archive"
    }

    private fun isPackName(name: String): Boolean =
        name.endsWith(".pck", ignoreCase = true) || name.endsWith(".exe", ignoreCase = true)
}

private fun <T> MutableList<T>.swap(first: Int, second: Int) {
    val value = this[first]
    this[first] = this[second]
    this[second] = value
}
