package com.example.crashsniffer

import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

private class RootShell {
    private val process = ProcessBuilder("su").redirectErrorStream(true).start()
    private val input = process.outputStream.bufferedWriter()
    private val output = process.inputStream.bufferedReader()

    @Synchronized
    fun run(command: String): String {
        input.write("$command\necho __CRASHSNIFFER_END__\n")
        input.flush()
        val result = StringBuilder()
        while (true) {
            val line = output.readLine() ?: throw IllegalStateException("Root shell closed.")
            if (line == "__CRASHSNIFFER_END__") break
            result.appendLine(line)
        }
        return result.toString().trim()
    }

    fun close() {
        runCatching {
            input.write("exit\n")
            input.flush()
        }
        process.destroy()
    }
}

class LoggerService : Service() {
    companion object {
        const val STOP = "com.example.crashsniffer.STOP"
        const val EXTRA_PACKAGE = "package"
        const val EXTRA_LAUNCH = "launch"

        @Volatile var running = false
        @Volatile var status = "Ready"

        private const val CHANNEL = "logger"
        private const val NOTIFICATION_ID = 1
        private const val MAX_EARLY_LINES = 20_000
        val PACKAGE_NAME = Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+")
        private val TAGS = setOf(
            "DEBUG", "libc", "godot", "Godot", "GodotSharp", "mono", "AndroidRuntime"
        )
        private val THREADTIME_LINE =
            Regex("""^\S+\s+\S+\s+(\d+)\s+\d+\s+[VDIWEFA]\s+(.*?)\s*:.*""")
    }

    @Volatile private var stopRequested = false
    private val pids = ConcurrentHashMap.newKeySet<String>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            stopRequested = true
            if (!running) stopSelf(startId)
            return START_NOT_STICKY
        }
        val target = intent?.getStringExtra(EXTRA_PACKAGE)
        if (target == null || !target.matches(PACKAGE_NAME) || running) return START_NOT_STICKY

        running = true
        stopRequested = false
        pids.clear()
        startInForeground("Waiting for $target")
        val launch = intent.getBooleanExtra(EXTRA_LAUNCH, false)

        thread(name = "CrashSnifferCapture") {
            try {
                capture(target, launch)
            } catch (e: Exception) {
                status = "Error: ${e.message ?: e.javaClass.simpleName}"
            } finally {
                running = false
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                notifyDone()
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun capture(target: String, launch: Boolean) {
        status = "Preparing…"
        val directory = File(filesDir, "logs").apply {
            if (!exists() && !mkdirs()) throw IllegalStateException("Cannot create log directory.")
        }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val baseName = "CrashSniffer_${target}_$stamp"
        val filteredFile = File(directory, "$baseName.txt")
        val fullFile = File(directory, "${baseName}_full.txt")
        val shell = RootShell()

        try {
            if (launch) shell.run("am force-stop $target")

            val marker = File(directory, "${baseName}_marker").apply { writeText(stamp) }
            shell.run("touch -d '2 seconds ago' '${marker.absolutePath}'")
            val logcat = ProcessBuilder(
                "su",
                "-c",
                "echo \u0024\u0024; exec logcat -b main -b system -b crash -v threadtime"
            ).redirectErrorStream(true).start()
            val reader = logcat.inputStream.bufferedReader()
            val logcatPid = reader.readLine()?.trim().orEmpty()
            if (!logcatPid.matches(Regex("\\d+"))) {
                logcat.destroyForcibly()
                throw IllegalStateException("Root logcat did not start: $logcatPid")
            }
            val collectorError = arrayOfNulls<Exception>(1)

            filteredFile.bufferedWriter().use { filtered ->
                fullFile.bufferedWriter().use { full ->
                    val collector = thread(name = "CrashSnifferLogcatCollector") {
                        try {
                            collect(reader, target, filtered, full)
                        } catch (e: Exception) {
                            collectorError[0] = e
                        }
                    }

                    try {
                        if (launch) {
                            Thread.sleep(300)
                            shell.run("monkey -p $target -c android.intent.category.LAUNCHER 1")
                        }
                        status = "Waiting for $target to start…"
                        waitForExit(shell, target)
                    } finally {
                        shell.run("kill $logcatPid")
                        logcat.destroy()
                        collector.join(5_000)
                        if (collector.isAlive) {
                            logcat.destroyForcibly()
                            reader.close()
                            collector.join(1_000)
                        }
                    }
                    collectorError[0]?.let { throw it }
                    appendTombstone(shell, target, marker, filtered)
                }
            }
            marker.delete()

            val copied = shell.run(
                "mkdir -p /sdcard/Download && " +
                    "cp '${filteredFile.absolutePath}' '${fullFile.absolutePath}' /sdcard/Download/ && echo OK"
            )
            status = when {
                pids.isEmpty() -> "Stopped. The app never started."
                "OK" in copied -> "Saved logs in /sdcard/Download"
                else -> "Saved inside the app only. Use Share File."
            }
        } finally {
            shell.close()
        }
    }

    private fun waitForExit(shell: RootShell, target: String) {
        var seen = false
        while (!stopRequested) {
            val alive = shell.run("pidof $target")
                .split(Regex("\\s+"))
                .filter { it.matches(Regex("\\d+")) }
            pids.addAll(alive)
            if (alive.isNotEmpty()) {
                seen = true
                status = "Recording PID ${alive.joinToString()}"
            } else if (seen || pids.isNotEmpty()) {
                break
            }
            Thread.sleep(100)
        }
        status = if (stopRequested) "Stopping capture…" else "Collecting the last lines…"
        Thread.sleep(1_500)
    }

    private fun collect(
        reader: BufferedReader,
        target: String,
        filtered: BufferedWriter,
        full: BufferedWriter
    ) {
        val started = Regex("""Start proc (\d+):${Regex.escape(target)}[/:]""")
        val early = ArrayDeque<String>()

        fun write(writer: BufferedWriter, line: String) {
            writer.write(line)
            writer.newLine()
            writer.flush()
        }

        fun keep(line: String): Boolean {
            if (target in line) return true
            val match = THREADTIME_LINE.find(line) ?: return false
            return match.groupValues[1] in pids || match.groupValues[2] in TAGS
        }

        fun drainEarlyLines() {
            while (early.isNotEmpty()) {
                val line = early.removeFirst()
                if (keep(line)) write(filtered, line)
            }
        }

        while (true) {
            val line = reader.readLine() ?: break
            write(full, line)
            started.find(line)?.let { pids.add(it.groupValues[1]) }
            if (pids.isEmpty()) {
                early.addLast(line)
                if (early.size > MAX_EARLY_LINES) early.removeFirst()
            } else {
                drainEarlyLines()
                if (keep(line)) write(filtered, line)
            }
        }
        drainEarlyLines()
    }

    private fun appendTombstone(
        shell: RootShell,
        target: String,
        marker: File,
        writer: BufferedWriter
    ) {
        val command =
            "find /data/tombstones -type f -name 'tombstone_*' ! -name '*.pb' " +
                "-newer '${marker.absolutePath}' 2>/dev/null | while read f; do " +
                "if grep -Fq '>>> $target' \"\$f\"; then " +
                "echo \"=== \$f\"; head -n 700 \"\$f\"; fi; done"
        val text = shell.run(command)
        if (text.isNotEmpty()) {
            writer.newLine()
            writer.write("========== TOMBSTONES ==========")
            writer.newLine()
            writer.write(text)
            writer.newLine()
            writer.flush()
        }
    }

    private fun notification(text: String, ongoing: Boolean) =
        NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .setContentTitle("CrashSniffer")
            .setContentText(text)
            .setOngoing(ongoing)
            .setAutoCancel(!ongoing)
            .setContentIntent(
                PendingIntent.getActivity(
                    this,
                    0,
                    Intent(this, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    PendingIntent.FLAG_IMMUTABLE
                )
            )
            .build()

    private fun startInForeground(text: String) {
        NotificationManagerCompat.from(this).createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL, NotificationManagerCompat.IMPORTANCE_LOW)
                .setName("Logger")
                .build()
        )
        val type =
            if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(text, true), type)
    }

    private fun notifyDone() {
        try {
            NotificationManagerCompat.from(this).notify(2, notification(status, false))
        } catch (_: SecurityException) {
            // Notification access may be denied.
        }
    }

}
