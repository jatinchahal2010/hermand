package com.hermesvm

/**
 * Pure JVM command builder for headless QEMU ARM64 VM execution.
 * Kept free of Android framework imports so unit tests run quickly on CI.
 */
data class QemuPaths(
    val qemuBinary: String,
    val efiFirmware: String,
    val osDisk: String,
    val memoryDisk: String,
    val sharedDir: String
)

object QemuCommandBuilder {
    const val SHARE_MOUNT_TAG = "HermesShare"

    fun buildCommand(
        paths: QemuPaths,
        config: VmConfig,
        shareEnabled: Boolean
    ): List<String> {
        val ram = config.ramMb.coerceIn(512, 4096)
        val smp = config.cpuCores.coerceIn(1, 8)

        val args = mutableListOf(
            paths.qemuBinary,
            "-machine", "virt",
            // Impdef pointer auth avoids heavy TCG PAC emulation overhead on ARM64.
            "-cpu", "max,pauth-impdef=on",
            "-accel", "tcg,thread=multi",
            "-smp", smp.toString(),
            "-m", ram.toString(),
            "-nographic",
            "-serial", "stdio",
            "-monitor", "tcp:127.0.0.1:${config.monitorPort},server,nowait",
            "-bios", paths.efiFirmware,
            // 1. OS disk: Debian 13 (Trixie) + systemd + Docker + Chromium CDP + Hermes runtime seed.
            "-drive", "if=virtio,file=${paths.osDisk},format=qcow2,cache=writeback",
            // 2. Persistent Hermes memory disk (ext4 label HERMES_MEM -> /root/.hermes).
            "-drive", "if=virtio,file=${paths.memoryDisk},format=qcow2,cache=writeback",
            // Loopback-only hostfwd: unreachable from Wi-Fi/LAN.
            "-netdev",
            "user,id=net0," +
                "hostfwd=tcp:127.0.0.1:${config.dashboardPort}-:19119," +
                "hostfwd=tcp:127.0.0.1:${config.webappPort}-:19120," +
                "hostfwd=tcp:127.0.0.1:${config.sshPort}-:22",
            "-device", "virtio-net-pci,netdev=net0"
        )

        if (shareEnabled) {
            args += listOf(
                "-fsdev", "local,id=fsdev0,path=${paths.sharedDir},security_model=none",
                "-device", "virtio-9p-pci,fsdev=fsdev0,mount_tag=$SHARE_MOUNT_TAG"
            )
        }

        return args
    }
}
