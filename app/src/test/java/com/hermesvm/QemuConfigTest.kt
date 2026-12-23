package com.hermesvm

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QemuConfigTest {
    @Test
    fun buildCommand_includesDualDisksPortsAndShare() {
        val paths = QemuPaths(
            qemuBinary = "/app/lib/libqemu.so",
            efiFirmware = "/files/vm/QEMU_EFI.fd",
            osDisk = "/files/vm/hermes-debian13-arm64.qcow2",
            memoryDisk = "/files/vm/hermes-memory.qcow2",
            sharedDir = "/storage/emulated/0/Hermes"
        )
        val config = VmConfig(
            githubRepo = "user/hermes-vm-android",
            ramMb = 1024,
            cpuCores = 2
        )
        val cmd = QemuCommandBuilder.buildCommand(paths, config, shareEnabled = true)
        val joined = cmd.joinToString(" ")

        assertTrue(joined.contains("max,pauth-impdef=on"))
        assertTrue(joined.contains("tcg,thread=multi"))
        assertTrue(joined.contains("hostfwd=tcp:127.0.0.1:9119-:19119"))
        assertTrue(joined.contains("hostfwd=tcp:127.0.0.1:9120-:19120"))
        assertTrue(joined.contains("hostfwd=tcp:127.0.0.1:2222-:22"))
        assertTrue(joined.contains("hermes-memory.qcow2"))
        assertTrue(joined.contains("mount_tag=HermesShare"))
        assertTrue(joined.contains("security_model=none"))
    }

    @Test
    fun buildCommand_omitsShareWhenPermissionDenied() {
        val paths = QemuPaths("libqemu.so", "efi", "os", "mem", "/sdcard/Hermes")
        val cmd = QemuCommandBuilder.buildCommand(paths, VmConfig(), shareEnabled = false)
        assertFalse(cmd.any { it.contains("virtio-9p-pci") })
    }
}
