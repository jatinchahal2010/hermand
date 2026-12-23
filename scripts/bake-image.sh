#!/usr/bin/env bash
set -euo pipefail

# Builds:
#   1. hermes-debian13-arm64.qcow2  (OS + systemd + Docker + Chromium CDP + Hermes seed)
#   2. hermes-memory.qcow2          (blank 8 GB sparse ext4 disk labeled HERMES_MEM)
#   3. QEMU_EFI.fd                  (ARM64 UEFI firmware)
#   4. SHA256SUMS.txt

OUT_DIR="${1:-vm-artifacts}"
BASE_URL="https://cloud.debian.org/images/cloud/trixie/latest/debian-13-genericcloud-arm64.qcow2"
WORKDIR="$(mktemp -d)"
MNT="${WORKDIR}/mnt"
NBD="/dev/nbd0"

cleanup() {
    set +e
    for target in "${MNT}/dev/pts" "${MNT}/dev" "${MNT}/proc" "${MNT}/sys"; do
        mountpoint -q "$target" && umount -lf "$target"
    done
    mountpoint -q "$MNT" && umount -lf "$MNT"
    qemu-nbd --disconnect "$NBD" >/dev/null 2>&1 || true
    rm -rf "$WORKDIR"
}
trap cleanup EXIT

mkdir -p "$OUT_DIR" "$MNT"

echo "[1/7] Downloading Debian 13 (Trixie) genericcloud ARM64..."
curl -fL --retry 3 "$BASE_URL" -o "${WORKDIR}/base.qcow2"
cp "${WORKDIR}/base.qcow2" "${WORKDIR}/work.qcow2"

echo "[2/7] Expanding OS image to 14G..."
qemu-img resize "${WORKDIR}/work.qcow2" 8G

modprobe nbd max_part=8
qemu-nbd --discard=unmap --connect="$NBD" "${WORKDIR}/work.qcow2"
sleep 2
partprobe "$NBD" || true

# Detect root ext4 partition dynamically
ROOT_PART=""
for p in "${NBD}p1" "${NBD}p2" "${NBD}p3"; do
    if [ -b "$p" ] && blkid "$p" | grep -q 'TYPE="ext4"'; then
        ROOT_PART="$p"
        break
    fi
done
if [ -z "$ROOT_PART" ]; then
    echo "ERROR: Could not locate ext4 root partition on $NBD" >&2
    lsblk "$NBD" >&2
    exit 1
fi
PART_NUM="${ROOT_PART#${NBD}p}"
echo "Found root partition: $ROOT_PART (partition #$PART_NUM)"

growpart "$NBD" "$PART_NUM" || true
e2fsck -f -y "$ROOT_PART" || true
resize2fs "$ROOT_PART"

mount "$ROOT_PART" "$MNT"
mount --bind /dev "${MNT}/dev"
mount --bind /dev/pts "${MNT}/dev/pts"
mount -t proc proc "${MNT}/proc"
mount -t sysfs sys "${MNT}/sys"

# Prepare DNS inside chroot
rm -f "${MNT}/etc/resolv.conf"
cp /etc/resolv.conf "${MNT}/etc/resolv.conf"

# Copy qemu-aarch64-static for cross-arch chroot execution on x86_64 runners
if [ -f /usr/bin/qemu-aarch64-static ]; then
    cp /usr/bin/qemu-aarch64-static "${MNT}/usr/bin/"
fi

echo "[3/7] Installing packages & Hermes Agent inside Debian 13 ARM64 chroot..."
chroot "$MNT" /usr/bin/env -i     HOME=/root     PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin     DEBIAN_FRONTEND=noninteractive     bash -euxo pipefail -c '
    apt-get update
    apt-get install -y --no-install-recommends         ca-certificates curl git socat docker.io openssh-server e2fsprogs libatomic1 procps iproute2 tzdata         tmux nano less jq

    # Install official Hermes Agent into /root/.hermes (later moved to /opt/hermes-seed
    # so mounting a dedicated persistent ext4 disk on /root/.hermes never hides it).
    curl -fsSL https://raw.githubusercontent.com/NousResearch/hermes-agent/main/scripts/install.sh | bash -s -- --skip-setup ||         curl -fsSL https://raw.githubusercontent.com/NousResearch/hermes-agent/main/scripts/install.sh | bash

    # Move initial ~/.hermes to seed folder for first-boot population of HERMES_MEM disk
    rm -rf /opt/hermes-seed
    mv /root/.hermes /opt/hermes-seed
    mkdir -p /root/.hermes /root/shared

    apt-get clean
    rm -rf /var/lib/apt/lists/* /var/cache/apt/archives/* /usr/share/doc/* /usr/share/man/* /usr/share/info/* /tmp/* /var/tmp/*
    rm -rf /root/.cache /root/.npm /var/log/journal/* /var/log/*.log
    find /usr/share/locale -mindepth 1 -maxdepth 1 ! -name "en*" -exec rm -rf {} + 2>/dev/null || true
'

echo "[4/7] Configuring fstab, networking, cloud-init disable, and systemd units..."
# Disable cloud-init metadata stall under offline QEMU
touch "${MNT}/etc/cloud/cloud-init.disabled" 2>/dev/null || true

# Guarantee DHCP on virtio-net-pci interface
mkdir -p "${MNT}/etc/systemd/network"
cat > "${MNT}/etc/systemd/network/20-qemu-virtio.network" <<'EOF'
[Match]
Name=en* eth*

[Network]
DHCP=yes
EOF

# Separate persistent memory disk + rw Android /sdcard/Hermes 9p share
cat > "${MNT}/etc/fstab" <<'EOF'
LABEL=HERMES_MEM  /root/.hermes  ext4  defaults,nofail,noatime  0  2
HermesShare       /root/shared   9p    trans=virtio,version=9p2000.L,msize=1048576,rw,_netdev,nofail,x-systemd.device-timeout=5s  0  0
EOF

# First-boot seeding script (never overwrites user MEMORY.md, USER.md, state.db, .env, or config.yaml)
cat > "${MNT}/usr/local/sbin/hermes-mem-init.sh" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail

mkdir -p /root/.hermes /root/shared

# Seed runtime onto blank HERMES_MEM disk on first boot only
if [ ! -f /root/.hermes/.seeded ] && [ -d /opt/hermes-seed ]; then
    cp -a /opt/hermes-seed/. /root/.hermes/
    touch /root/.hermes/.seeded
fi

# Inject local headless Chromium CDP default if config.yaml does not specify browser:
CFG="/root/.hermes/config.yaml"
if [ ! -f "$CFG" ]; then
    cat > "$CFG" <<YAML
browser:
  cdp_url: http://127.0.0.1:9222
  cloud_provider: local
YAML
fi

# Optional SSH key import from /sdcard/Hermes/authorized_keys
if [ -f /root/shared/authorized_keys ]; then
    mkdir -p /root/.ssh
    chmod 700 /root/.ssh
    cp /root/shared/authorized_keys /root/.ssh/authorized_keys
    chmod 600 /root/.ssh/authorized_keys
fi
EOF
chmod +x "${MNT}/usr/local/sbin/hermes-mem-init.sh"

# Wrapper to find the real hermes binary path regardless of installer layout
cat > "${MNT}/usr/local/bin/hermes-exec" <<'EOF'
#!/usr/bin/env bash
export HOME=/root
export HERMES_HOME=/root/.hermes
export PATH="/root/.local/bin:/root/.hermes/hermes-agent/venv/bin:/usr/local/bin:/usr/bin:/bin"
if [ -x /root/.local/bin/hermes ]; then
    exec /root/.local/bin/hermes "$@"
elif [ -x /root/.hermes/hermes-agent/venv/bin/hermes ]; then
    exec /root/.hermes/hermes-agent/venv/bin/hermes "$@"
else
    exec hermes "$@"
fi
EOF
chmod +x "${MNT}/usr/local/bin/hermes-exec"

cat > "${MNT}/etc/systemd/system/hermes-mem-init.service" <<'EOF'
[Unit]
Description=Initialize Hermes Persistent Memory Disk
After=local-fs.target
Before=hermes-gateway.service hermes-dashboard.service

[Service]
Type=oneshot
ExecStart=/usr/local/sbin/hermes-mem-init.sh
RemainAfterExit=yes

[Install]
WantedBy=multi-user.target
EOF

cat > "${MNT}/etc/systemd/system/-cdp.service" <<'EOF'
[Unit]
Description=Headless Chromium CDP for Hermes Browser Use
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
ExecStart=/usr/bin/--headless=new --no-sandbox --disable-gpu --disable-dev-shm-usage --remote-debugging-address=127.0.0.1 --remote-debugging-port=9222 about:blank
Restart=always
RestartSec=5

[Install]
WantedBy=multi-user.target
EOF

cat > "${MNT}/etc/systemd/system/hermes-gateway.service" <<'EOF'
[Unit]
Description=Hermes Agent Gateway
After=network-online.target hermes-mem-init.service -cdp.service
Wants=network-online.target

[Service]
Type=simple
User=root
WorkingDirectory=/root
Environment=HOME=/root
Environment=HERMES_HOME=/root/.hermes
ExecStart=/usr/local/bin/hermes-exec gateway run
Restart=always
RestartSec=5

[Install]
WantedBy=multi-user.target
EOF

cat > "${MNT}/etc/systemd/system/hermes-dashboard.service" <<'EOF'
[Unit]
Description=Hermes Agent Original Web Dashboard (127.0.0.1:9119)
After=network-online.target hermes-mem-init.service
Wants=network-online.target

[Service]
Type=simple
User=root
WorkingDirectory=/root
Environment=HOME=/root
Environment=HERMES_HOME=/root/.hermes
ExecStart=/usr/local/bin/hermes-exec dashboard --host 127.0.0.1 --port 9119 --no-open
Restart=always
RestartSec=5

[Install]
WantedBy=multi-user.target
EOF

# Relay QEMU SLIRP port forwards into guest loopback so Hermes Dashboard keeps its loopback binding.
cat > "${MNT}/etc/systemd/system/hermes-fwd-dashboard.service" <<'EOF'
[Unit]
Description=SLIRP Loopback Relay for Hermes Dashboard (19119 -> 127.0.0.1:9119)
After=network.target hermes-dashboard.service

[Service]
Type=simple
ExecStart=/usr/bin/socat TCP-LISTEN:19119,bind=0.0.0.0,fork,reuseaddr TCP:127.0.0.1:9119
Restart=always
RestartSec=2

[Install]
WantedBy=multi-user.target
EOF

cat > "${MNT}/etc/systemd/system/hermes-fwd-webapp.service" <<'EOF'
[Unit]
Description=SLIRP Loopback Relay for Hermes Webapp (19120 -> 127.0.0.1:9120)
After=network.target hermes-gateway.service

[Service]
Type=simple
ExecStart=/usr/bin/socat TCP-LISTEN:19120,bind=0.0.0.0,fork,reuseaddr TCP:127.0.0.1:9120
Restart=always
RestartSec=2

[Install]
WantedBy=multi-user.target
EOF

chroot "$MNT" systemctl enable     systemd-networkd.service     docker.service     ssh.service     hermes-mem-init.service     -cdp.service     hermes-gateway.service     hermes-dashboard.service     hermes-fwd-dashboard.service     hermes-fwd-webapp.service

# Remove static qemu helper from guest image
rm -f "${MNT}/usr/bin/qemu-aarch64-static"

# Restore symlink resolv.conf for systemd-resolved if present
if [ -e "${MNT}/run/systemd/resolve/stub-resolv.conf" ] || [ -x "${MNT}/usr/lib/systemd/systemd-resolved" ]; then
    ln -sf /run/systemd/resolve/stub-resolv.conf "${MNT}/etc/resolv.conf"
fi

echo "[5/7] Unmounting and compressing hermes-debian13-arm64.qcow2..."
fstrim -v "${MNT}" || true
sync
umount "${MNT}/dev/pts"
umount "${MNT}/dev"
umount "${MNT}/proc"
umount "${MNT}/sys"
umount "$MNT"
qemu-nbd --disconnect "$NBD"

qemu-img check "${WORKDIR}/work.qcow2"
qemu-img convert -O qcow2 -c "${WORKDIR}/work.qcow2" "${OUT_DIR}/hermes-debian13-arm64.qcow2"

echo "[6/7] Creating blank sparse 8GB persistent memory disk (hermes-memory.qcow2)..."
MEM_RAW="${WORKDIR}/hermes-memory.raw"
truncate -s 8G "$MEM_RAW"
mkfs.ext4 -F -L HERMES_MEM "$MEM_RAW"
qemu-img convert -f raw -O qcow2 -c "$MEM_RAW" "${OUT_DIR}/hermes-memory.qcow2"

echo "[7/7] Copying UEFI firmware and generating SHA256SUMS.txt..."
cp /usr/share/qemu-efi-aarch64/QEMU_EFI.fd "${OUT_DIR}/QEMU_EFI.fd"
(cd "$OUT_DIR" && sha256sum hermes-debian13-arm64.qcow2 hermes-memory.qcow2 QEMU_EFI.fd > SHA256SUMS.txt)
ls -lh "$OUT_DIR"
