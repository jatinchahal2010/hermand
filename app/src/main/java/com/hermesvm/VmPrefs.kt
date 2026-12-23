package com.hermesvm

import android.content.Context

class VmPrefs(context: Context) {
    private val prefs = context.getSharedPreferences("hermes_vm_prefs", Context.MODE_PRIVATE)

    fun load(): VmConfig = VmConfig(
        githubRepo = prefs.getString("github_repo", BuildConfig.GITHUB_REPO) ?: BuildConfig.GITHUB_REPO,
        releaseTag = prefs.getString("release_tag", "latest") ?: "latest",
        ramMb = prefs.getInt("ram_mb", 1024),
        cpuCores = prefs.getInt("cpu_cores", 2),
        autoOpenBrowser = prefs.getBoolean("auto_open_browser", true)
    )

    fun save(config: VmConfig) {
        prefs.edit()
            .putString("github_repo", config.githubRepo.trim())
            .putString("release_tag", config.releaseTag.trim().ifEmpty { "latest" })
            .putInt("ram_mb", config.ramMb.coerceIn(512, 4096))
            .putInt("cpu_cores", config.cpuCores.coerceIn(1, 8))
            .putBoolean("auto_open_browser", config.autoOpenBrowser)
            .apply()
    }
}
