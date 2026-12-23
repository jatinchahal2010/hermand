package com.hermesvm

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

class AssetDownloader(private val context: Context) {
    val vmDir: File = File(context.filesDir, "vm").apply { mkdirs() }
    val sharedDir: File = File("/storage/emulated/0/Hermes")
    val offlineImportDir: File = File(sharedDir, "vm-assets")

    fun osDiskFile(): File = File(vmDir, AssetManifest.OS_DISK)
    fun memoryDiskFile(): File = File(vmDir, AssetManifest.MEMORY_DISK)
    fun firmwareFile(): File = File(vmDir, AssetManifest.EFI_FIRMWARE)
    fun qemuBinaryFile(): File = File(context.applicationInfo.nativeLibraryDir, "libqemu.so")

    fun refreshPresence() {
        VmStateStore.update {
            it.copy(
                osDiskReady = osDiskFile().exists() && osDiskFile().length() > 1_000_000L,
                memoryDiskReady = memoryDiskFile().exists() && memoryDiskFile().length() > 100_000L,
                firmwareReady = firmwareFile().exists() && firmwareFile().length() > 100_000L,
                qemuBinaryReady = qemuBinaryFile().exists()
            )
        }
    }

    /**
     * Downloads OS image, UEFI firmware, and (only if missing or overwriteMemory=true)
     * the blank persistent memory disk. Never overwrites existing Hermes memory by default.
     */
    fun ensureAssets(
        config: VmConfig,
        overwriteOs: Boolean = false,
        overwriteMemory: Boolean = false,
        onLog: (String) -> Unit
    ) {
        val checksums = fetchChecksums(config, onLog)

        val targets = listOf(
            Triple(AssetManifest.EFI_FIRMWARE, firmwareFile(), overwriteOs),
            Triple(AssetManifest.OS_DISK, osDiskFile(), overwriteOs),
            Triple(AssetManifest.MEMORY_DISK, memoryDiskFile(), overwriteMemory)
        )

        for ((name, dest, force) in targets) {
            if (dest.exists() && dest.length() > 100_000L && !force) {
                onLog("[assets] Keeping existing $name (${formatMb(dest.length())})")
                continue
            }

            // Support offline import from /sdcard/Hermes/vm-assets/<file>
            val localImport = File(offlineImportDir, name)
            if (localImport.exists() && localImport.canRead() && localImport.length() > 100_000L) {
                onLog("[assets] Importing $name from /sdcard/Hermes/vm-assets/...")
                copyWithProgress(localImport, dest, name)
                verifySha256(dest, name, checksums, onLog)
                refreshPresence()
                continue
            }

            val url = AssetManifest.releaseAssetUrl(config.githubRepo, config.releaseTag, name)
            onLog("[assets] Downloading $name from $url")
            downloadWithTemp(url, dest, name)
            verifySha256(dest, name, checksums, onLog)
            refreshPresence()
        }
    }

    private fun fetchChecksums(config: VmConfig, onLog: (String) -> Unit): Map<String, String> {
        return try {
            val url = URL(AssetManifest.releaseAssetUrl(config.githubRepo, config.releaseTag, AssetManifest.CHECKSUMS))
            val conn = (url.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 10_000
                readTimeout = 15_000
            }
            if (conn.responseCode in 200..299) {
                val text = conn.inputStream.bufferedReader().use { it.readText() }
                conn.disconnect()
                AssetManifest.parseChecksums(text)
            } else {
                conn.disconnect()
                onLog("[assets] No SHA256SUMS.txt found (HTTP ${conn.responseCode}); skipping checksum check.")
                emptyMap()
            }
        } catch (e: Exception) {
            onLog("[assets] Could not fetch SHA256SUMS.txt: ${e.message}")
            emptyMap()
        }
    }

    private fun downloadWithTemp(urlString: String, dest: File, label: String) {
        val tmp = File(dest.parentFile, "${dest.name}.part")
        if (tmp.exists()) tmp.delete()

        val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 20_000
            readTimeout = 60_000
            setRequestProperty("User-Agent", "HermesVM-Android/0.1")
        }

        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("Download failed for $label (HTTP $code). Verify repo & release tag.")
            }
            val total = conn.contentLengthLong
            var readTotal = 0L
            val buf = ByteArray(64 * 1024)
            conn.inputStream.use { input ->
                FileOutputStream(tmp).use { out ->
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        readTotal += n
                        val frac = if (total > 0) readTotal.toFloat() / total.toFloat() else null
                        VmStateStore.update {
                            it.copy(
                                state = VmState.DOWNLOADING,
                                downloadLabel = "Downloading $label (${formatMb(readTotal)}" +
                                    (if (total > 0) " / ${formatMb(total)}" else "") + ")",
                                downloadProgress = frac
                            )
                        }
                    }
                }
            }
            if (dest.exists()) dest.delete()
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
        } catch (e: Exception) {
            if (tmp.exists()) tmp.delete()
            throw e
        } finally {
            conn.disconnect()
            VmStateStore.update { it.copy(downloadProgress = null, downloadLabel = null) }
        }
    }

    private fun copyWithProgress(src: File, dest: File, label: String) {
        val tmp = File(dest.parentFile, "${dest.name}.part")
        val total = src.length()
        var copied = 0L
        val buf = ByteArray(64 * 1024)
        src.inputStream().use { input ->
            FileOutputStream(tmp).use { out ->
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    copied += n
                    VmStateStore.update {
                        it.copy(
                            state = VmState.DOWNLOADING,
                            downloadLabel = "Importing $label (${formatMb(copied)} / ${formatMb(total)})",
                            downloadProgress = if (total > 0) copied.toFloat() / total.toFloat() else null
                        )
                    }
                }
            }
        }
        if (dest.exists()) dest.delete()
        tmp.renameTo(dest)
        VmStateStore.update { it.copy(downloadProgress = null, downloadLabel = null) }
    }

    private fun verifySha256(
        file: File,
        name: String,
        checksums: Map<String, String>,
        onLog: (String) -> Unit
    ) {
        val expected = checksums[name] ?: return
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        file.inputStream().use { input ->
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        if (!actual.equals(expected, ignoreCase = true)) {
            file.delete()
            throw SecurityException("SHA-256 mismatch for $name! Expected $expected, got $actual")
        }
        onLog("[assets] Verified SHA-256 for $name")
    }

    private fun formatMb(bytes: Long): String = String.format("%.1f MB", bytes / (1024.0 * 1024.0))
}
