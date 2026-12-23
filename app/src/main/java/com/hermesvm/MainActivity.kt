package com.hermesvm

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hermesvm.ui.HermesTheme

class MainActivity : ComponentActivity() {
    private lateinit var prefs: VmPrefs
    private lateinit var downloader: AssetDownloader

    private val notifLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        prefs = VmPrefs(this)
        downloader = AssetDownloader(this)
        downloader.refreshPresence()
        requestNotificationPermissionIfNeeded()

        setContent {
            HermesTheme {
                val snapshot by VmStateStore.state.collectAsStateWithLifecycle()
                var config by remember { mutableStateOf(prefs.load()) }
                var showSettings by remember { mutableStateOf(false) }
                var showResetConfirm by remember { mutableStateOf(false) }

                HermesLauncherScreen(
                    snapshot = snapshot,
                    config = config,
                    hasAllFiles = hasAllFilesAccess(),
                    ignoringBattery = isIgnoringBatteryOptimizations(),
                    onBoot = { QemuService.startAction(this, QemuService.ACTION_START) },
                    onStop = { QemuService.startAction(this, QemuService.ACTION_STOP) },
                    onOpenDashboard = { openInBrowser("http://127.0.0.1:${config.dashboardPort}") },
                    onOpenWebapp = { openInBrowser("http://127.0.0.1:${config.webappPort}") },
                    onDownloadUpdate = { QemuService.startAction(this, QemuService.ACTION_DOWNLOAD_OS) },
                    onRequestStorage = { requestAllFilesAccess() },
                    onRequestBattery = { requestBatteryExemption() },
                    onOpenSettings = { showSettings = true },
                    onCopyLogs = { copyToClipboard(snapshot.logs.joinToString("\n")) },
                    onClearLogs = { VmStateStore.clearLogs() }
                )

                if (showSettings) {
                    SettingsDialog(
                        initial = config,
                        onDismiss = { showSettings = false },
                        onSave = { updated ->
                            config = updated
                            prefs.save(updated)
                            showSettings = false
                            toast("Saved settings")
                        },
                        onResetMemory = {
                            showSettings = false
                            showResetConfirm = true
                        }
                    )
                }

                if (showResetConfirm) {
                    AlertDialog(
                        onDismissRequest = { showResetConfirm = false },
                        title = { Text("Reset Hermes Memory Disk?") },
                        text = {
                            Text(
                                "This replaces hermes-memory.qcow2 (/root/.hermes) with a fresh blank disk, " +
                                    "wiping MEMORY.md, USER.md, state.db, API keys, and sessions. " +
                                    "Your /sdcard/Hermes files are never deleted."
                            )
                        },
                        confirmButton = {
                            TextButton(onClick = {
                                showResetConfirm = false
                                QemuService.startAction(this, QemuService.ACTION_RESET_MEMORY)
                            }) { Text("Reset Memory", color = MaterialTheme.colorScheme.error) }
                        },
                        dismissButton = {
                            TextButton(onClick = { showResetConfirm = false }) { Text("Cancel") }
                        }
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        downloader.refreshPresence()
    }

    private fun openInBrowser(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        } catch (e: Exception) {
            toast("No browser found: ${e.message}")
        }
    }

    private fun hasAllFilesAccess(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Environment.isExternalStorageManager() else true

    private fun requestAllFilesAccess() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                )
            } catch (_: Exception) {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        }
    }

    private fun isIgnoringBatteryOptimizations(): Boolean {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    @SuppressLint("BatteryLife")
    private fun requestBatteryExemption() {
        try {
            startActivity(
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun copyToClipboard(text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("Hermes VM Logs", text))
        toast("Copied serial logs")
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HermesLauncherScreen(
    snapshot: VmSnapshot,
    config: VmConfig,
    hasAllFiles: Boolean,
    ignoringBattery: Boolean,
    onBoot: () -> Unit,
    onStop: () -> Unit,
    onOpenDashboard: () -> Unit,
    onOpenWebapp: () -> Unit,
    onDownloadUpdate: () -> Unit,
    onRequestStorage: () -> Unit,
    onRequestBattery: () -> Unit,
    onOpenSettings: () -> Unit,
    onCopyLogs: () -> Unit,
    onClearLogs: () -> Unit
) {
    val isRunning = snapshot.state == VmState.STARTING ||
        snapshot.state == VmState.BOOTING ||
        snapshot.state == VmState.READY
    val isBusy = snapshot.state == VmState.DOWNLOADING || snapshot.state == VmState.STOPPING

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Hermes VM", fontWeight = FontWeight.SemiBold) },
                actions = {
                    TextButton(onClick = onOpenSettings) { Text("Settings") }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Status & Primary Actions Card
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = snapshot.state.label,
                                style = MaterialTheme.typography.titleMedium,
                                color = when (snapshot.state) {
                                    VmState.READY -> Color(0xFF3FB950)
                                    VmState.ERROR -> MaterialTheme.colorScheme.error
                                    else -> MaterialTheme.colorScheme.primary
                                }
                            )
                            Text(
                                text = snapshot.statusDetail,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Text(
                            text = "${config.cpuCores}vCPU · ${config.ramMb}MB",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    if (snapshot.downloadLabel != null) {
                        Text(snapshot.downloadLabel, style = MaterialTheme.typography.labelSmall)
                        if (snapshot.downloadProgress != null) {
                            LinearProgressIndicator(
                                progress = { snapshot.downloadProgress },
                                modifier = Modifier.fillMaxWidth()
                            )
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = if (isRunning) onStop else onBoot,
                            enabled = !isBusy,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(if (isRunning) "Stop VM" else "Boot VM")
                        }
                        FilledTonalButton(
                            onClick = onOpenDashboard,
                            enabled = snapshot.dashboardReachable,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Open UI :${config.dashboardPort}")
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = onOpenWebapp,
                            enabled = snapshot.webappReachable,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Webapp :${config.webappPort}")
                        }
                        OutlinedButton(
                            onClick = onDownloadUpdate,
                            enabled = !isRunning && !isBusy,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Pull OS Image")
                        }
                    }
                }
            }

            // Runtime & Storage Health Card
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Storage & Runtime", style = MaterialTheme.typography.labelLarge)
                    StatusRow("QEMU engine (libqemu.so)", snapshot.qemuBinaryReady)
                    StatusRow("Debian 13 OS disk", snapshot.osDiskReady)
                    StatusRow("Hermes memory disk (/root/.hermes)", snapshot.memoryDiskReady)
                    StatusRow("UEFI firmware (QEMU_EFI.fd)", snapshot.firmwareReady)
                    StatusRow("/sdcard/Hermes shared folder (rw)", hasAllFiles)
                    StatusRow("Unrestricted background battery", ignoringBattery)

                    if (!hasAllFiles || !ignoringBattery) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (!hasAllFiles) {
                                TextButton(onClick = onRequestStorage) { Text("Grant Storage Access") }
                            }
                            if (!ignoringBattery) {
                                TextButton(onClick = onRequestBattery) { Text("Allow Background") }
                            }
                        }
                    }
                }
            }

            // Live Serial Console Tail
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("VM Serial Console", style = MaterialTheme.typography.labelLarge)
                Row {
                    TextButton(onClick = onCopyLogs) { Text("Copy") }
                    TextButton(onClick = onClearLogs) { Text("Clear") }
                }
            }

            val listState = rememberLazyListState()
            LaunchedEffect(snapshot.logs.size) {
                if (snapshot.logs.isNotEmpty()) {
                    listState.scrollToItem(snapshot.logs.size - 1)
                }
            }

            LazyColumn(
                state = listState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .background(Color(0xFF090C10))
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                if (snapshot.logs.isEmpty()) {
                    item {
                        Text(
                            text = "No serial output yet. Tap Boot VM to start Debian 13 + systemd + Hermes.",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp
                        )
                    }
                } else {
                    items(snapshot.logs) { line ->
                        Text(
                            text = line,
                            color = Color(0xFFC9D1D9),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            lineHeight = 14.sp
                        )
                    }
                }
            }
            Spacer(Modifier.height(4.dp))
        }
    }
}

@Composable
private fun StatusRow(label: String, ok: Boolean) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(label, style = MaterialTheme.typography.bodySmall)
        Text(
            text = if (ok) "OK" else "Missing",
            style = MaterialTheme.typography.labelSmall,
            color = if (ok) Color(0xFF3FB950) else Color(0xFFD29922)
        )
    }
}

@Composable
private fun SettingsDialog(
    initial: VmConfig,
    onDismiss: () -> Unit,
    onSave: (VmConfig) -> Unit,
    onResetMemory: () -> Unit
) {
    var repo by remember { mutableStateOf(initial.githubRepo) }
    var tag by remember { mutableStateOf(initial.releaseTag) }
    var ram by remember { mutableStateOf(initial.ramMb) }
    var cores by remember { mutableStateOf(initial.cpuCores) }
    var autoOpen by remember { mutableStateOf(initial.autoOpenBrowser) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("VM Settings") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedTextField(
                    value = repo,
                    onValueChange = { repo = it },
                    label = { Text("GitHub Repo (owner/repo)") },
                    singleLine = true
                )
                OutlinedTextField(
                    value = tag,
                    onValueChange = { tag = it },
                    label = { Text("Release Tag (e.g. latest)") },
                    singleLine = true
                )
                Text("Guest RAM: $ram MB", style = MaterialTheme.typography.labelMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(1024, 1536, 2048).forEach { opt ->
                        if (ram == opt) {
                            Button(onClick = { ram = opt }) { Text("${opt}") }
                        } else {
                            OutlinedButton(onClick = { ram = opt }) { Text("${opt}") }
                        }
                    }
                }
                Text("vCPU Cores: $cores", style = MaterialTheme.typography.labelMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(1, 2, 4).forEach { opt ->
                        if (cores == opt) {
                            Button(onClick = { cores = opt }) { Text("$opt") }
                        } else {
                            OutlinedButton(onClick = { cores = opt }) { Text("$opt") }
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Auto-open phone browser")
                    Switch(checked = autoOpen, onCheckedChange = { autoOpen = it })
                }
                HorizontalDivider()
                TextButton(onClick = onResetMemory) {
                    Text("Reset Hermes Memory Disk", color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                onSave(
                    initial.copy(
                        githubRepo = repo.trim(),
                        releaseTag = tag.trim().ifEmpty { "latest" },
                        ramMb = ram,
                        cpuCores = cores,
                        autoOpenBrowser = autoOpen
                    )
                )
            }) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}
