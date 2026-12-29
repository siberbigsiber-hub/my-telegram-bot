package com.example.pckapk

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor()
    private var templateUri: Uri? = null
    private var packUri: Uri? = null

    private lateinit var templateName: TextView
    private lateinit var packName: TextView
    private lateinit var buildButton: Button
    private lateinit var progressBar: ProgressBar
    private lateinit var logView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        templateName = findViewById(R.id.templateName)
        packName = findViewById(R.id.packName)
        buildButton = findViewById(R.id.buildButton)
        progressBar = findViewById(R.id.progressBar)
        logView = findViewById(R.id.logView)

        findViewById<Button>(R.id.selectTemplateButton).setOnClickListener {
            openDocument(REQUEST_TEMPLATE, "application/vnd.android.package-archive")
        }
        findViewById<Button>(R.id.selectPackButton).setOnClickListener {
            openDocument(REQUEST_PACK, "*/*")
        }
        buildButton.setOnClickListener {
            val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "application/vnd.android.package-archive"
                putExtra(Intent.EXTRA_TITLE, "Godot-game-signed.apk")
            }
            startActivityForResult(intent, REQUEST_OUTPUT)
        }
    }

    private fun openDocument(request: Int, mimeType: String) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = mimeType
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        startActivityForResult(intent, request)
    }

    @Deprecated("Uses the platform document picker for compatibility with the minSdk")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        when (requestCode) {
            REQUEST_TEMPLATE -> {
                if (!displayName(uri).endsWith(".apk", ignoreCase = true)) {
                    appendLog("اختر ملفًا بامتداد APK.")
                    return
                }
                templateUri = uri
                persistPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                templateName.text = "القالب: ${displayName(uri)}"
                appendLog("تم اختيار قالب Godot.")
                updateBuildEnabled()
            }
            REQUEST_PACK -> {
                if (!displayName(uri).endsWith(".pck", ignoreCase = true)) {
                    appendLog("اختر ملفًا بامتداد PCK.")
                    return
                }
                packUri = uri
                persistPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                packName.text = "الحزمة: ${displayName(uri)}"
                appendLog("تم اختيار الحزمة الرئيسية.")
                updateBuildEnabled()
            }
            REQUEST_OUTPUT -> {
                val template = templateUri ?: return
                val pack = packUri ?: return
                setBusy(true)
                appendLog("جارٍ تجهيز الحزمة وإعادة توقيع APK...")
                worker.execute {
                    try {
                        ApkBuilder.build(
                            context = this,
                            templateUri = template,
                            mainPackUri = pack,
                            destinationUri = uri
                        )
                        runOnUiThread { appendLog("اكتمل البناء وحُفظ APK الموقّع.") }
                    } catch (e: Exception) {
                        runOnUiThread {
                            appendLog("فشل البناء: ${e.message ?: e.javaClass.simpleName}")
                        }
                    } finally {
                        runOnUiThread { setBusy(false) }
                    }
                }
            }
        }
    }

    private fun persistPermission(uri: Uri, flags: Int) {
        try {
            contentResolver.takePersistableUriPermission(uri, flags)
        } catch (_: SecurityException) {
            appendLog("سيبقى الملف متاحًا لهذه الجلسة فقط.")
        }
    }

    private fun displayName(uri: Uri): String =
        contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                val index = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (cursor.moveToFirst() && index >= 0) cursor.getString(index) else null
            } ?: uri.lastPathSegment ?: "ملف"

    private fun updateBuildEnabled() {
        buildButton.isEnabled = templateUri != null && packUri != null
    }

    private fun setBusy(busy: Boolean) {
        findViewById<Button>(R.id.selectTemplateButton).isEnabled = !busy
        findViewById<Button>(R.id.selectPackButton).isEnabled = !busy
        buildButton.isEnabled = !busy && templateUri != null && packUri != null
        progressBar.visibility = if (busy) View.VISIBLE else View.GONE
    }

    private fun appendLog(line: String) {
        val previous = logView.text.toString()
        logView.text = if (previous.isBlank()) line else "$previous\n$line"
    }

    override fun onDestroy() {
        worker.shutdownNow()
        super.onDestroy()
    }

    private companion object {
        const val REQUEST_TEMPLATE = 1
        const val REQUEST_PACK = 2
        const val REQUEST_OUTPUT = 3
    }
}
