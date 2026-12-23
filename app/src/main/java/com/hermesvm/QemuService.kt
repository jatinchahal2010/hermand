package com.hermesvm

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class QemuService : Service() {
    companion object {
        const val ACTION_START = "com.hermesvm.ACTION_START"
        const val ACTION_STOP = "com.hermesvm.ACTION_STOP"
        const val ACTION_DOWNLOAD_OS = "com.hermesvm.ACTION_DOWNLOAD_OS"
        const val ACTION_RESET_MEMORY = "com.hermesvm.ACTION_RESET_MEMORY"

        private const val CHANNEL_ID = "hermes_vm_service"
        private const val NOTIF_ID = 9119

        fun startAction(context: Context, action: String) {
            val intent = Intent(context, QemuService::class.java).apply { this.action = action }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && action != ACTION_STOP) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }

    private val worker = Executors.newSingleThreadExecutor()
    private val probeExecutor = Executors.newSingleThreadExecutor()
    private lateinit var manager: QemuManager
    private lateinit var downloader: AssetDownloader
    private lateinit var prefs: VmPrefs
    private var wakeLock: PowerManager.WakeLock? = null
    private val stopping = AtomicBoolean(false)
    private val browserAutoOpened = AtomicBoolean(false)

    override fun onCreate() {
        super.onCreate()
        manager = QemuManager(this)
        downloader = AssetDownloader(this)
        prefs = VmPrefs(this)
        createNotificationChannel()
        downloader.refreshPresence()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> stopVmAndService()
            ACTION_DOWNLOAD_OS -> {
                promoteForeground("Downloading Debian 13 & Hermes images...")
                worker.execute { runDownload(overwriteOs = true, overwriteMemory = false) }
            }
            ACTION_RESET_MEMORY -> {
                promoteForeground("Resetting persistent memory disk...")
                worker.execute { runDownload(overwriteOs = false, overwriteMemory = true) }
            }
            ACTION_START, null -> {
                promoteForeground("Preparing Hermes VM...")
                worker.execute { startVmFlow() }
            }
        }
        return START_NOT_STICKY
    }

    private fun runDownload(overwriteOs: Boolean, overwriteMemory: Boolean) {
        if (manager.isRunning()) {
            VmStateStore.appendLog("[host] Stop the VM before updating or resetting disk images.")
            return
        }
        val config = prefs.load()
        try {
            VmStateStore.update { it.copy(state = VmState.DOWNLOADING, statusDetail = "Fetching images from ${config.githubRepo}") }
            downloader.ensureAssets(config, overwriteOs, overwriteMemory) { VmStateStore.appendLog(it) }
            VmStateStore.update { it.copy(state = VmState.STOPPED, statusDetail = "Images ready to boot") }
            stopForegroundAndSelf()
        } catch (e: Exception) {
            VmStateStore.appendLog("[error] ${e.message}")
            VmStateStore.update { it.copy(state = VmState.ERROR, statusDetail = e.message ?: "Download failed") }
            updateNotification("Download failed")
        }
    }

    private fun startVmFlow() {
        if (manager.isRunning()) {
            VmStateStore.appendLog("[host] VM is already running.")
            return
        }
        stopping.set(false)
        browserAutoOpened.set(false)
        val config = prefs.load()

        try {
            downloader.refreshPresence()
            val missingAssets = !downloader.osDiskFile().exists() ||
                !downloader.memoryDiskFile().exists() ||
                !downloader.firmwareFile().exists()
            if (missingAssets) {
                VmStateStore.update { it.copy(state = VmState.DOWNLOADING, statusDetail = "First-run asset download...") }
                updateNotification("Downloading Debian 13 & Hermes...")
                downloader.ensureAssets(config) { VmStateStore.appendLog(it) }
            }

            acquireWakeLock()
            VmStateStore.update {
                it.copy(
                    state = VmState.STARTING,
                    statusDetail = "Starting QEMU (${config.cpuCores} vCPU, ${config.ramMb} MB RAM)...",
                    dashboardReachable = false,
                    webappReachable = false
                )
            }
            updateNotification("Booting Debian 13 & Hermes...")

            manager.startVm(
                config = config,
                onLog = { line -> VmStateStore.appendLog(line) },
                onExit = { code ->
                    releaseWakeLock()
                    val wasStopping = stopping.get()
                    VmStateStore.appendLog("[host] QEMU exited with code $code")
                    VmStateStore.update {
                        it.copy(
                            state = if (wasStopping || code == 0) VmState.STOPPED else VmState.ERROR,
                            statusDetail = if (wasStopping || code == 0) "VM stopped cleanly" else "QEMU exited ($code)",
                            dashboardReachable = false,
                            webappReachable = false
                        )
                    }
                    stopForegroundAndSelf()
                }
            )

            VmStateStore.update { it.copy(state = VmState.BOOTING, statusDetail = "Waiting for Hermes dashboard (:${config.dashboardPort})...") }
            startProbeLoop(config)
        } catch (e: Exception) {
            releaseWakeLock()
            VmStateStore.appendLog("[error] ${e.message}")
            VmStateStore.update { it.copy(state = VmState.ERROR, statusDetail = e.message ?: "Boot failed") }
            updateNotification("Failed to start VM")
        }
    }

    private fun startProbeLoop(config: VmConfig) {
        probeExecutor.execute {
            while (manager.isRunning() && !stopping.get()) {
                val dashUp = manager.isTcpPortOpen(config.dashboardPort, 750)
                val webUp = manager.isTcpPortOpen(config.webappPort, 500)

                if (dashUp) {
                    VmStateStore.update {
                        it.copy(
                            state = VmState.READY,
                            statusDetail = "Hermes UI listening on 127.0.0.1:${config.dashboardPort}",
                            dashboardReachable = true,
                            webappReachable = webUp
                        )
                    }
                    updateNotification("Hermes UI ready on 127.0.0.1:${config.dashboardPort}")
                    if (config.autoOpenBrowser && browserAutoOpened.compareAndSet(false, true)) {
                        openBrowser("http://127.0.0.1:${config.dashboardPort}")
                    }
                } else {
                    VmStateStore.update {
                        it.copy(
                            dashboardReachable = false,
                            webappReachable = webUp
                        )
                    }
                }

                try {
                    Thread.sleep(2500L)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
    }

    private fun stopVmAndService() {
        stopping.set(true)
        val config = prefs.load()
        VmStateStore.update { it.copy(state = VmState.STOPPING, statusDetail = "Flushing disk & shutting down...") }
        updateNotification("Shutting down safely...")
        worker.execute {
            manager.stopVmSafely(config.monitorPort) { VmStateStore.appendLog(it) }
            releaseWakeLock()
            VmStateStore.update {
                it.copy(
                    state = VmState.STOPPED,
                    statusDetail = "VM stopped cleanly",
                    dashboardReachable = false,
                    webappReachable = false
                )
            }
            stopForegroundAndSelf()
        }
    }

    private fun openBrowser(url: String) {
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        } catch (e: Exception) {
            VmStateStore.appendLog("[host] Could not auto-open browser: ${e.message}")
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HermesVM::CpuWakeLock").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
        wakeLock = null
    }

    private fun promoteForeground(text: String) {
        val notif = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    private fun buildNotification(contentText: String): Notification {
        val config = prefs.load()
        val openAppIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val openUiIntent = PendingIntent.getActivity(
            this, 1,
            Intent(Intent.ACTION_VIEW, Uri.parse("http://127.0.0.1:${config.dashboardPort}")),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this, 2,
            Intent(this, QemuService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_hermes)
            .setContentTitle("Hermes VM")
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent)
            .addAction(0, "Open UI", openUiIntent)
            .addAction(0, "Stop VM", stopIntent)
            .build()
    }

    private fun stopForegroundAndSelf() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notif_channel_desc)
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    override fun onDestroy() {
        releaseWakeLock()
        probeExecutor.shutdownNow()
        worker.shutdown()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
