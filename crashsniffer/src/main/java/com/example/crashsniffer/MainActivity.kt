package com.example.crashsniffer

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.example.crashsniffer.databinding.ActivityMainBinding
import java.io.File
import java.io.RandomAccessFile
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {
    private lateinit var ui: ActivityMainBinding
    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var hasRoot = false

    private val refresher = object : Runnable {
        override fun run() {
            ui.status.text = if (hasRoot) LoggerService.status else "Waiting for root access…"
            ui.btnStart.isEnabled = hasRoot && !LoggerService.running
            ui.btnStop.isEnabled = LoggerService.running
            handler.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = ActivityMainBinding.inflate(layoutInflater)
        setContentView(ui.root)

        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
        }
        checkRoot()
        loadApps()

        ui.appInput.setOnClickListener { ui.appInput.showDropDown() }
        ui.btnStart.setOnClickListener { confirmStart() }
        ui.btnStop.setOnClickListener {
            startService(Intent(this, LoggerService::class.java).setAction(LoggerService.STOP))
        }
        ui.btnView.setOnClickListener { viewLastLog() }
        ui.btnCopy.setOnClickListener { copyLastLog() }
        ui.btnShare.setOnClickListener { shareLastLog() }
    }

    override fun onResume() {
        super.onResume()
        handler.post(refresher)
    }

    override fun onPause() {
        handler.removeCallbacks(refresher)
        super.onPause()
    }

    private fun checkRoot() = thread {
        val rootAvailable = try {
            val process = ProcessBuilder("su", "-c", "id").redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            process.waitFor()
            process.exitValue() == 0 && "uid=0" in output
        } catch (_: Exception) {
            false
        }
        runOnUiThread {
            hasRoot = rootAvailable
            if (!rootAvailable) {
                toast("Root denied. Enable root in the VM and grant it to CrashSniffer.")
            }
        }
    }

    private fun loadApps() = thread {
        val pm = packageManager
        val apps = try {
            pm.getInstalledApplications(0)
                .filter {
                    it.flags and ApplicationInfo.FLAG_SYSTEM == 0 && it.packageName != packageName
                }
                .map { "${it.loadLabel(pm)} — ${it.packageName}" }
                .sortedBy { it.lowercase() }
        } catch (e: Exception) {
            runOnUiThread { toast("Could not list installed apps: ${e.message}") }
            emptyList()
        }
        runOnUiThread {
            ui.appInput.setAdapter(
                ArrayAdapter(this, android.R.layout.simple_dropdown_item_1line, apps)
            )
        }
    }

    private fun confirmStart() {
        AlertDialog.Builder(this)
            .setTitle("Sensitive diagnostic capture")
            .setMessage(
                "Root access will record the device's full logcat output, which may contain " +
                    "private data from other apps. The complete log is saved locally; share it " +
                    "only with someone you trust. This does not clear the device logs."
            )
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Continue") { _, _ -> startCapture() }
            .show()
    }

    private fun startCapture() {
        val target = ui.appInput.text.toString().substringAfterLast("— ").trim()
        if (!target.matches(PACKAGE_NAME)) {
            toast("Invalid package name")
            return
        }
        ui.logText.text = ""
        val intent = Intent(this, LoggerService::class.java)
            .putExtra(LoggerService.EXTRA_PACKAGE, target)
            .putExtra(LoggerService.EXTRA_LAUNCH, ui.launchCheck.isChecked)
        ContextCompat.startForegroundService(this, intent)
    }

    private fun lastLog(): File? =
        File(filesDir, "logs").listFiles()
            ?.filter { it.name.endsWith(".txt") && !it.name.endsWith("_full.txt") }
            ?.maxByOrNull { it.lastModified() }

    private fun tail(file: File, maxBytes: Int): String =
        RandomAccessFile(file, "r").use { raf ->
            val size = minOf(raf.length(), maxBytes.toLong()).toInt()
            raf.seek(raf.length() - size)
            val bytes = ByteArray(size)
            raf.readFully(bytes)
            String(bytes, Charsets.UTF_8)
        }

    private fun viewLastLog() {
        val file = lastLog() ?: return toast("No log yet")
        ui.logText.text = tail(file, VIEW_MAX_BYTES)
        ui.scroll.post { ui.scroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun copyLastLog() {
        val file = lastLog() ?: return toast("No log yet")
        val clipboard = getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(ClipData.newPlainText("log", tail(file, COPY_MAX_BYTES)))
        toast(if (file.length() > COPY_MAX_BYTES) "Copied the last 100 KB" else "Copied")
    }

    private fun shareLastLog() {
        val file = lastLog() ?: return toast("No log yet")
        val uri = FileProvider.getUriForFile(this, "$packageName.files", file)
        val send = Intent(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        send.clipData = ClipData.newRawUri("", uri)
        startActivity(Intent.createChooser(send, "Share log"))
    }

    private fun toast(message: String) =
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()

    private companion object {
        val PACKAGE_NAME = Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+")
        const val REQUEST_NOTIFICATIONS = 1
        const val VIEW_MAX_BYTES = 200_000
        const val COPY_MAX_BYTES = 100_000
    }
}
