package com.hermesvm

enum class VmState(val label: String) {
    STOPPED("Stopped"),
    DOWNLOADING("Downloading Images"),
    STARTING("Starting QEMU"),
    BOOTING("Booting Debian & Hermes"),
    READY("Running — UI Ready"),
    STOPPING("Shutting Down Safely"),
    ERROR("Error")
}

data class VmConfig(
    val githubRepo: String = BuildConfig.GITHUB_REPO,
    val releaseTag: String = "latest",
    val ramMb: Int = 1024,
    val cpuCores: Int = 2,
    val dashboardPort: Int = BuildConfig.DASHBOARD_PORT,
    val webappPort: Int = BuildConfig.WEBAPP_PORT,
    val sshPort: Int = BuildConfig.SSH_PORT,
    val monitorPort: Int = BuildConfig.QEMU_MONITOR_PORT,
    val autoOpenBrowser: Boolean = true
)

data class VmSnapshot(
    val state: VmState = VmState.STOPPED,
    val statusDetail: String = "Ready to boot",
    val dashboardReachable: Boolean = false,
    val webappReachable: Boolean = false,
    val downloadProgress: Float? = null,
    val downloadLabel: String? = null,
    val osDiskReady: Boolean = false,
    val memoryDiskReady: Boolean = false,
    val firmwareReady: Boolean = false,
    val qemuBinaryReady: Boolean = false,
    val logs: List<String> = emptyList()
)

class LogBuffer(private val maxLines: Int = 500) {
    private val deque = ArrayDeque<String>()

    @Synchronized
    fun add(line: String) {
        if (line.isBlank()) return
        val sanitized = line.replace("\r", "").take(400)
        deque.addLast(sanitized)
        while (deque.size > maxLines) {
            deque.removeFirst()
        }
    }

    @Synchronized
    fun clear() {
        deque.clear()
    }

    @Synchronized
    fun snapshot(): List<String> = deque.toList()
}
