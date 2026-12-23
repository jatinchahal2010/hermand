package com.hermesvm

import org.junit.Assert.assertEquals
import org.junit.Test

class AssetManifestTest {
    @Test
    fun releaseAssetUrl_handlesLatestAndTagged() {
        assertEquals(
            "https://github.com/acme/hermes-vm/releases/latest/download/hermes-memory.qcow2",
            AssetManifest.releaseAssetUrl("acme/hermes-vm", "latest", AssetManifest.MEMORY_DISK)
        )
        assertEquals(
            "https://github.com/acme/hermes-vm/releases/download/v0.2.0/QEMU_EFI.fd",
            AssetManifest.releaseAssetUrl("acme/hermes-vm", "v0.2.0", AssetManifest.EFI_FIRMWARE)
        )
    }

    @Test
    fun parseChecksums_readsValidLines() {
        val sample = """
            # comment line
            0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef  hermes-debian13-arm64.qcow2
            fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210 *QEMU_EFI.fd
            invalid line
        """.trimIndent()

        val parsed = AssetManifest.parseChecksums(sample)
        assertEquals(2, parsed.size)
        assertEquals(
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
            parsed["hermes-debian13-arm64.qcow2"]
        )
    }

    @Test
    fun logBuffer_capsSize() {
        val buf = LogBuffer(maxLines = 3)
        buf.add("one")
        buf.add("two")
        buf.add("three")
        buf.add("four")
        assertEquals(listOf("two", "three", "four"), buf.snapshot())
    }
}
