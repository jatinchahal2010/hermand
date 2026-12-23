# Hermes VM for Android

A minimal Jetpack Compose launcher that boots a real **Debian 13 (Trixie) ARM64** virtual machine via headless **QEMU (`libqemu.so`)** in an Android Foreground Service, and opens the **original Hermes Agent Web Dashboard (`http://127.0.0.1:9119`)** directly in your phone's browser — no embedded WebView and no custom UI port.

## Features
- **Full Linux (`systemd` + Docker + Chromium CDP):** Real Debian 13 kernel inside QEMU (`-cpu max,pauth-impdef=on -accel tcg,thread=multi`).
- **Original Hermes UI in Phone Browser:** Opens `http://127.0.0.1:9119` (`hermes dashboard`) and optional `http://127.0.0.1:9120` (`hermes webapp`). Inside the VM, `socat` relays QEMU SLIRP forwards into loopback so Hermes keeps its default `127.0.0.1` binding cleanly.
- **Persistent Hermes Memory Disk:** Separate `ext4` virtual disk (`hermes-memory.qcow2`, label `HERMES_MEM`) mounted at `/root/.hermes` so `MEMORY.md`, `USER.md`, `state.db`, API keys, and sessions survive OS upgrades and get proper POSIX locking.
- **Shared `/sdcard/Hermes` Folder (Read/Write):** Mounted via Virtio-9P (`HermesShare`) at `/root/shared` for dropping files and folders from any Android file manager.
- **Clean ACPI Shutdown:** Sends `system_powerdown` via loopback QEMU monitor (`127.0.0.1:4444`) before exiting to avoid SQLite corruption.
- **First-Run Auto-Download + SHA-256 Check:** Pulls OS image, memory disk, and `QEMU_EFI.fd` from your repo's GitHub Releases (or imports offline from `/sdcard/Hermes/vm-assets/`).

## Build & Release on GitHub (No PC Needed)
1. Upload/push all files in this folder to a GitHub repository (`main` branch).
2. Open the **Actions** tab:
   - Run **Build Debian 13 Hermes VM Images** → bakes `hermes-debian13-arm64.qcow2`, `hermes-memory.qcow2`, `QEMU_EFI.fd`, and `SHA256SUMS.txt`, runs a headless boot smoke test, and publishes them to **Releases**.
   - Run **Build, Test & Release Hermes VM APK** → bundles Termux ARM64 `libqemu.so` + dependencies via `scripts/fetch-qemu-android.py`, runs `testDebugUnitTest`, `lintDebug`, builds APKs, and publishes them to **Releases**.
3. Install `app-debug.apk` from your **Releases** page on your Android (`arm64-v8a`) phone.
4. Open **Hermes VM** → tap **Grant Storage Access** and **Allow Background** → tap **Boot VM**.

## Notes & Limitations
- **Speed:** Phones without exposed `/dev/kvm` run QEMU in software emulation (`TCG`). Multi-threaded TCG and `pauth-impdef=on` help, but Debian boot typically takes 30–120+ seconds depending on CPU.
- **First-time Hermes setup:** Open the original Hermes Dashboard at `http://127.0.0.1:9119` (or SSH on `127.0.0.1:2222` after dropping your `authorized_keys` into `/sdcard/Hermes/authorized_keys`) to configure your LLM provider API key.
