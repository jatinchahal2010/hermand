package com.hermesvm

object AssetManifest {
    const val OS_DISK = "hermes-debian13-arm64.qcow2"
    const val MEMORY_DISK = "hermes-memory.qcow2"
    const val EFI_FIRMWARE = "QEMU_EFI.fd"
    const val CHECKSUMS = "SHA256SUMS.txt"

    val requiredFiles = listOf(OS_DISK, MEMORY_DISK, EFI_FIRMWARE)

    fun releaseAssetUrl(repo: String, tag: String, fileName: String): String {
        val cleanRepo = repo.trim().trim('/')
        val cleanTag = tag.trim().ifEmpty { "latest" }
        return if (cleanTag.equals("latest", ignoreCase = true)) {
            "https://github.com/$cleanRepo/releases/latest/download/$fileName"
        } else {
            "https://github.com/$cleanRepo/releases/download/$cleanTag/$fileName"
        }
    }

    /**
     * Parses `sha256sum` formatted lines ("<hex>  <filename>" or "<hex> *<filename>").
     */
    fun parseChecksums(text: String): Map<String, String> {
        val result = mutableMapOf<String, String>()
        text.lineSequence().forEach { raw ->
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) return@forEach
            val parts = line.split(Regex("\\s+"), limit = 2)
            if (parts.size != 2) return@forEach
            val hash = parts[0].lowercase()
            val fileName = parts[1].trimStart('*').substringAfterLast('/')
            if (hash.length == 64 && hash.all { it in '0'..'9' || it in 'a'..'f' }) {
                result[fileName] = hash
            }
        }
        return result
    }
}
