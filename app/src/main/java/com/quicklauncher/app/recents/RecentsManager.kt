package com.quicklauncher.app.recents

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.quicklauncher.app.launcherApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

enum class RecentsStatus(val label: String) {
    DISABLED("Off"),
    STARTING("Starting"),
    RUNNING("Active"),
    NEEDS_ROOT("Root needed"),
    NEEDS_OVERLAY("Overlay needed"),
    ERROR("Error")
}

/**
 * Owns the root helper process and the foreground overlay service.
 *
 * Nothing here modifies system partitions: the helper is an app_process JVM launched as root
 * from a dex asset, and the overview is a TYPE_APPLICATION_OVERLAY window owned by Vega.
 */
object RecentsManager {
    private const val HELPER_DEX = "vega_recents_helper.dex"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _status = MutableStateFlow(RecentsStatus.DISABLED)
    val status: StateFlow<RecentsStatus> = _status
    val helperConnected = MutableStateFlow(false)

    @Volatile private var lastLaunchAt = 0L
    @Volatile private var lastServiceLaunchAt = 0L
    @Volatile private var serviceStarted = false
    @Volatile private var workerRunning = false
    @Volatile private var pendingSync = false
    @Volatile private var appContext: Context? = null
    private var worker: Job? = null

    private fun enabled(context: Context): Boolean =
        context.launcherApp.settings.recentsGestureEnabled.value

    /** Called when the setting changes, when Vega resumes, and from BOOT_COMPLETED. */
    fun sync(context: Context) {
        val app = context.applicationContext
        appContext = app
        if (!enabled(app) && _status.value == RecentsStatus.DISABLED && !helperConnected.value && !serviceStarted) {
            return
        }
        if (enabled(app) && _status.value == RecentsStatus.RUNNING && helperConnected.value) return
        pendingSync = true
        if (workerRunning) return
        workerRunning = true
        worker = scope.launch {
            try {
                while (pendingSync) {
                    pendingSync = false
                    val ctx = appContext ?: break
                    if (enabled(ctx)) startInternal(ctx) else stopInternal(ctx)
                }
            } finally {
                workerRunning = false
            }
        }
    }

    private fun startInternal(context: Context) {
        if (!enabled(context)) {
            _status.value = RecentsStatus.DISABLED
            return
        }
        if (_status.value == RecentsStatus.RUNNING && helperConnected.value) return
        if (_status.value == RecentsStatus.STARTING && serviceStarted && !helperConnected.value) return

        _status.value = RecentsStatus.STARTING
        if (!hasRoot()) {
            _status.value = RecentsStatus.NEEDS_ROOT
            return
        }
        if (!Settings.canDrawOverlays(context)) {
            runSu("appops set ${context.packageName} SYSTEM_ALERT_WINDOW allow", 8000)
            if (!Settings.canDrawOverlays(context)) {
                _status.value = RecentsStatus.NEEDS_OVERLAY
                return
            }
        }
        val dex = extractHelper(context)
        if (dex == null) {
            _status.value = RecentsStatus.ERROR
            return
        }
        launchHelper(context, dex.absolutePath)
        startOverlayService(context)
        if (helperConnected.value) _status.value = RecentsStatus.RUNNING
    }

    private fun stopInternal(context: Context) {
        _status.value = RecentsStatus.DISABLED
        helperConnected.value = false
        stopOverlayService(context)
        runSu(
            "pkill -CONT com.miui.home 2>/dev/null; " +
                "pkill -f '[c]om.quicklauncher.app.recents.RecentsHelper' 2>/dev/null; true",
            5000
        )
    }

    /** Called by the overlay service whenever its localhost link to the helper changes. */
    fun onHelperConnected(connected: Boolean) {
        helperConnected.value = connected
        if (connected) {
            if (_status.value != RecentsStatus.DISABLED) _status.value = RecentsStatus.RUNNING
        } else if (_status.value == RecentsStatus.RUNNING) {
            _status.value = RecentsStatus.STARTING
        }
    }

    /**
     * Called by the overlay service's reconnect loop. Re-extracts/starts the helper at most
     * once every few seconds if the link cannot be established (for example after it was killed).
     */
    fun launchHelperIfNeeded(context: Context) {
        val app = context.applicationContext
        if (!enabled(app)) return
        val now = SystemClock.elapsedRealtime()
        synchronized(this) {
            if (now - lastServiceLaunchAt < 7000L) return
            lastServiceLaunchAt = now
        }
        val dex = helperDexFile(app)
        if (!dex.isFile || dex.length() <= 0L) return
        launchHelper(app, dex.absolutePath)
    }

    private fun startOverlayService(context: Context) {
        try {
            serviceStarted = true
            val intent = Intent(context, RecentsOverlayService::class.java)
                .setAction(RecentsOverlayService.ACTION_START)
            ContextCompat.startForegroundService(context, intent)
        } catch (_: Throwable) {
            serviceStarted = false
            _status.value = RecentsStatus.ERROR
        }
    }

    private fun stopOverlayService(context: Context) {
        serviceStarted = false
        try {
            context.stopService(Intent(context, RecentsOverlayService::class.java))
        } catch (_: Throwable) {
        }
    }

    private fun hasRoot(): Boolean {
        val out = runSu("id", 12000)
        return out.contains("uid=0")
    }

    private fun startSu(command: String): Process {
        return try {
            ProcessBuilder("su", "-c", command)
                .redirectErrorStream(true)
                .start()
        } catch (_: Throwable) {
            ProcessBuilder("/system/bin/su", "-c", command)
                .redirectErrorStream(true)
                .start()
        }
    }

    private fun runSu(command: String, timeoutMs: Long): String {
        return try {
            val process = startSu(command)
            val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                try { process.destroy() } catch (_: Throwable) {}
                return ""
            }
            process.inputStream.bufferedReader().use { it.readText() }.trim()
        } catch (_: Throwable) {
            ""
        }
    }

    private fun helperDexFile(context: Context): File = File(context.filesDir, HELPER_DEX)

    private fun extractHelper(context: Context): File? {
        val out = helperDexFile(context)
        val tmp = File(context.filesDir, "$HELPER_DEX.tmp")
        return try {
            context.assets.open(HELPER_DEX).use { input ->
                FileOutputStream(tmp).use { output -> input.copyTo(output) }
            }
            if (out.exists()) out.delete()
            if (!tmp.renameTo(out)) {
                tmp.delete()
                return null
            }
            out.setReadable(true, false)
            out
        } catch (_: Throwable) {
            try { tmp.delete() } catch (_: Throwable) {}
            null
        }
    }

    /**
     * Start the helper as root. The su process is left running as its parent on purpose: if
     * the Vega process goes away, the helper can finish its current gesture and resume MiuiHome.
     */
    private fun launchHelper(context: Context, dexPath: String) {
        val now = SystemClock.elapsedRealtime()
        synchronized(this) {
            if (now - lastLaunchAt < 1200L) return
            lastLaunchAt = now
        }
        val escaped = dexPath.replace("'", "'\\''")
        val cmd = "CLASSPATH='$escaped' app_process /system/bin " +
            "com.quicklauncher.app.recents.RecentsHelper --port $RECENTS_HELPER_PORT"
        try {
            // Detach completely: no pipes are left behind for the long-lived helper to fill.
            val shellCmd = "$cmd >/dev/null 2>&1"
            val process = try {
                ProcessBuilder("su", "-c", shellCmd)
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.to(File("/dev/null")))
                    .start()
            } catch (_: Throwable) {
                ProcessBuilder("/system/bin/su", "-c", shellCmd)
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.to(File("/dev/null")))
                    .start()
            }
            // Keep a reference only briefly; su exits and the helper is reparented.
            process.toString()
        } catch (_: Throwable) {
        }
    }

    /** Opens the "Display over other apps" screen for Vega. */
    fun overlaySettingsIntent(context: Context): Intent =
        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION).apply {
            data = android.net.Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
}
