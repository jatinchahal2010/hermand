#!/usr/bin/env python3
"""
Downloads Termux's aarch64 qemu-system-aarch64-headless .deb and its recursive
runtime shared-library dependencies, then normalizes filenames + SONAME/RUNPATH
with patchelf so Android extracts and executes them from nativeLibraryDir.
"""

import os
import re
import shutil
import subprocess
import sys
import tempfile
import urllib.request
from pathlib import Path

BASE_REPO = "https://packages.termux.dev/apt/termux-main"
PACKAGES_URL = f"{BASE_REPO}/dists/stable/main/binary-aarch64/Packages"
ROOT_PACKAGE = "qemu-system-aarch64-headless"
OUT_DIR = Path("app/src/main/jniLibs/arm64-v8a")

# Libraries supplied by Android OS (never bundle these).
ANDROID_SYSTEM_LIBS = {
    "libc.so", "libm.so", "libdl.so", "liblog.so", "libandroid.so",
    "libz.so", "libstdc++.so", "libEGL.so", "libGLESv2.so", "libvulkan.so",
    "libOpenSLES.so", "libmediandk.so", "libnativewindow.so",
}

def fetch_packages_index() -> dict[str, dict[str, str]]:
    print(f"Fetching Termux Packages index from {PACKAGES_URL}...")
    data = urllib.request.urlopen(PACKAGES_URL, timeout=60).read().decode("utf-8", errors="replace")
    index: dict[str, dict[str, str]] = {}
    for block in data.strip().split("\n\n"):
        entry: dict[str, str] = {}
        last_key = None
        for line in block.splitlines():
            if line.startswith(" ") and last_key:
                entry[last_key] += " " + line.strip()
            elif ":" in line:
                k, v = line.split(":", 1)
                entry[k.strip()] = v.strip()
                last_key = k.strip()
        if "Package" in entry:
            index[entry["Package"]] = entry
    print(f"Indexed {len(index)} packages.")
    return index

def parse_depends(dep_line: str) -> list[str]:
    names = []
    for chunk in dep_line.split(","):
        # Pick first alternative in "a | b"
        first = chunk.strip().split("|")[0].strip()
        if not first:
            continue
        pkg = re.split(r"[\s(<]", first)[0].strip()
        if pkg:
            names.append(pkg)
    return names

def download_and_extract(pkg: str, index: dict[str, dict[str, str]], extract_root: Path):
    entry = index.get(pkg)
    if not entry or "Filename" not in entry:
        return
    url = f"{BASE_REPO}/{entry['Filename']}"
    with tempfile.NamedTemporaryFile(suffix=".deb", delete=False) as tf:
        deb_path = Path(tf.name)
    try:
        print(f"  -> {pkg}")
        urllib.request.urlretrieve(url, deb_path)
        subprocess.run(["dpkg-deb", "-x", str(deb_path), str(extract_root)], check=True)
    finally:
        deb_path.unlink(missing_ok=True)

def needed_libs(elf: Path) -> list[str]:
    out = subprocess.check_output(["patchelf", "--print-needed", str(elf)], text=True, stderr=subprocess.DEVNULL)
    return [line.strip() for line in out.splitlines() if line.strip()]

def android_safe_lib_name(orig: str) -> str:
    # Android PackageInstaller only extracts filenames matching lib*.so (no trailing version digits).
    if orig.endswith(".so") and orig.startswith("lib"):
        return orig
    m = re.match(r"^(lib.+?)\.so\.(.+)$", orig)
    if m:
        base = re.sub(r"[^A-Za-z0-9_]", "_", m.group(1))
        ver = re.sub(r"[^A-Za-z0-9_]", "_", m.group(2))
        return f"{base}_v{ver}.so"
    clean = re.sub(r"[^A-Za-z0-9_]", "_", orig)
    if not clean.startswith("lib"):
        clean = "lib" + clean
    return clean + ".so"

def main():
    if shutil.which("patchelf") is None or shutil.which("dpkg-deb") is None:
        sys.exit("ERROR: patchelf and dpkg-deb are required.")

    index = fetch_packages_index()
    if ROOT_PACKAGE not in index:
        sys.exit(f"ERROR: {ROOT_PACKAGE} not found in Termux index.")

    # BFS dependency closure
    visited = set()
    queue = [ROOT_PACKAGE]
    while queue:
        pkg = queue.pop(0)
        if pkg in visited or pkg not in index:
            continue
        visited.add(pkg)
        deps = parse_depends(index[pkg].get("Depends", ""))
        for d in deps:
            if d not in visited and d in index:
                queue.append(d)

    # Skip bloated non-essential packages if pulled indirectly
    skip_prefixes = ("ncurses-ui", "bash", "dash", "coreutils", "termux-tools")
    pkgs = sorted(p for p in visited if not p.startswith(skip_prefixes))

    with tempfile.TemporaryDirectory() as tmp:
        extract_root = Path(tmp) / "root"
        extract_root.mkdir(parents=True)
        print(f"Downloading {len(pkgs)} packages...")
        for pkg in pkgs:
            download_and_extract(pkg, index, extract_root)

        prefix = extract_root / "data/data/com.termux/files/usr"
        qemu_bin = prefix / "bin/qemu-system-aarch64"
        lib_dir = prefix / "lib"
        if not qemu_bin.exists():
            sys.exit(f"ERROR: qemu-system-aarch64 binary missing in extracted archive.")

        # Map all available shared objects (including symlinks resolved to real files)
        available: dict[str, Path] = {}
        for item in lib_dir.iterdir():
            if ".so" in item.name and (item.is_file() or item.is_symlink()):
                real = item.resolve()
                if real.is_file():
                    available[item.name] = real

        OUT_DIR.mkdir(parents=True, exist_ok=True)
        for old in OUT_DIR.glob("*.so"):
            old.unlink()

        # Walk DT_NEEDED transitively from qemu-system-aarch64
        name_map: dict[str, str] = {}
        copied: set[str] = set()
        pending: list[tuple[str, Path]] = [("libqemu.so", qemu_bin)]
        rename_rules: list[tuple[Path, list[tuple[str, str]]]] = []

        while pending:
            target_name, src_path = pending.pop(0)
            if target_name in copied:
                continue
            dst_path = OUT_DIR / target_name
            shutil.copy2(src_path, dst_path)
            dst_path.chmod(0o755)
            copied.add(target_name)

            replacements: list[tuple[str, str]] = []
            try:
                deps = needed_libs(dst_path)
            except subprocess.CalledProcessError:
                deps = []

            for dep in deps:
                if dep in ANDROID_SYSTEM_LIBS:
                    continue
                if dep not in available:
                    print(f"  [warn] Unresolved DT_NEEDED '{dep}' from {target_name}")
                    continue
                safe = name_map.setdefault(dep, android_safe_lib_name(dep))
                if safe != dep:
                    replacements.append((dep, safe))
                if safe not in copied:
                    pending.append((safe, available[dep]))
            rename_rules.append((dst_path, replacements))

        # Patch SONAME, DT_NEEDED, and RUNPATH to $ORIGIN
        for dst_path, replacements in rename_rules:
            if dst_path.name != "libqemu.so":
                subprocess.run(["patchelf", "--set-soname", dst_path.name, str(dst_path)], check=False)
            for old_dep, new_dep in replacements:
                subprocess.run(["patchelf", "--replace-needed", old_dep, new_dep, str(dst_path)], check=False)
            subprocess.run(["patchelf", "--set-rpath", "$ORIGIN", str(dst_path)], check=False)

        total_mb = sum(p.stat().st_size for p in OUT_DIR.glob("*.so")) / (1024 * 1024)
        print(f"Packaged {len(copied)} native files into {OUT_DIR} ({total_mb:.1f} MB).")

if __name__ == "__main__":
    main()
