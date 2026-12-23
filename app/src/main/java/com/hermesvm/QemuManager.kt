package com.hermesvm

import android.content.Context
import android.os.Build
import android.os.Environment
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.TimeUnit

class QemuManager(private val context: Context) {
    private val downloader = AssetDownloader(context)

    @Volatile
    private var process: Process? = null

    fun isRunning(): Boolean = process?.isAlive == true

    fun hasSharedStorageAccess(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            true
        }
    }

    fun startVm(
        config: VmConfig,
        onLog: (String) -> Unit,
        onExit: (Int) -> Unit
    ): Process {
        val qemuBin = downloader.qemuBinaryFile()
        if (!qemuBin.exists()) {
            throw IllegalStateException(
                "libqemu.so missing in APK nativeLibraryDir. Rebuild via build-apk.yml with QEMU packaging enabled."
            )
        }
        val shareEnabled = hasSharedStorageAccess()
        if (shareEnabled) {
            downloader.sharedDir.mkdirs()
            onLog("[host] Mounted /storage/emulated/0/Hermes -> /root/shared (rw)")
        } else {
            onLog("[host] All Files Access not granted; booting without /sdcard/Hermes 9p share.")
        }

        val paths = QemuPaths(
            qemuBinary = qemuBin.absolutePath,
            efiFirmware = downloader.firmwareFile().absolutePath,
            osDisk = downloader.osDiskFile().absolutePath,
            memoryDisk = downloader.memoryDiskFile().absolutePath,
            sharedDir = downloader.sharedDir.absolutePath
        )

        val cmd = QemuCommandBuilder.buildCommand(paths, config, shareEnabled)
        onLog("[host] Exec: ${cmd.joinToString(" ")}")

        val pb = ProcessBuilder(cmd).redirectErrorStream(true)
        pb.environment().apply {
            val nativeLibDir = context.applicationInfo.nativeLibraryDir
            put("LD_LIBRARY_PATH", nativeLibDir)
            put("TMPDIR", context.cacheDir.absolutePath)
            put("HOME", context.filesDir.absolutePath)
        }

        val proc = pb.start()
        process = proc

        Thread({
            try {
                proc.inputStream.bufferedReader().forEachLine { line ->
                    onLog(line)
                }
            } catch (_: Exception) {
            }
            val code = try { proc.waitFor() } catch (_: InterruptedException) { -1 }
            process = null
            onExit(code)
        }, "qemu-serial-reader").start()

        return proc
    }

    /**
     * Attempts a clean ACPI powerdown via the loopback QEMU monitor so ext4 & SQLite
     * flush safely on hermes-memory.qcow2 before exiting.
     */
    fun stopVmSafely(monitorPort: Int, onLog: (String) -> Unit) {
        val proc = process ?: return
        try {
            Socket().use { sock ->
                sock.connect(InetSocketAddress("127.0.0.1", monitorPort), 1500)
                sock.getOutputStream().apply {
                    write("system_powerdown\n".toByteArray())
                    flush()
                }
            }
            onLog("[host] Sent ACPI system_powerdown to VM (waiting up to 12s)...")
        } catch (e: Exception) {
            onLog("[host] Monitor unavailable (${e.message}); sending SIGTERM...")
            proc.destroy()
        }

        val exitedCleanly = try {
            proc.waitFor(12, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            false
        }

        if (!exitedCleanly && proc.isAlive) {
            onLog("[host] VM still alive after ACPI timeout; sending quit to monitor...")
            try {
                Socket().use { sock ->
                    sock.connect(InetSocketAddress("127.0.0.1", monitorPort), 1000)
                    sock.getOutputStream().apply {
                        write("quit\n".toByteArray())
                        flush()
                    }
                }
                proc.waitFor(3, TimeUnit.SECONDS)
            } catch (_: Exception) {
            }
        }

        if (proc.isAlive) {
            onLog("[host] Forcing process termination.")
            proc.destroyForcibly()
        }
        process = null
    }

    fun isTcpPortOpen(port: Int, timeoutMs: Int = 800): Boolean {
        return try {
            Socket().use { sock ->
                sock.connect(InetSocketAddress("127.0.0.1", port), timeoutMs)
                true
            }
        } catch (_: Exception) {
            false
        }
    }
}
