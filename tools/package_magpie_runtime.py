#!/usr/bin/env python3
"""Validate the pinned Android engines before packaging them in the APK."""

import argparse
import hashlib
import json
import shutil
import struct
import sys
import zipfile
from pathlib import Path, PurePosixPath


def load_runtime(root):
    root = Path(root).resolve(strict=True)
    manifest_file = root / "manifest.json"
    manifest_bytes = manifest_file.read_bytes()
    manifest = json.loads(manifest_bytes)
    if manifest.get("abi") != "arm64-v8a" or not manifest.get("version"):
        raise ValueError("Expected a versioned arm64-v8a Android runtime")
    entries = manifest.get("files")
    if not isinstance(entries, list) or not entries:
        raise ValueError("Runtime manifest has no files")
    files = {}
    for item in entries:
        name = item.get("path", "")
        path = PurePosixPath(name)
        if (len(path.parts) != 3 or path.parts[:2] != ("lib", "arm64-v8a")
                or not path.name.startswith("lib") or not path.name.endswith(".so")
                or str(path) != name or "\\" in name):
            raise ValueError("Invalid native library path: " + name)
        if name in files:
            raise ValueError("Duplicate native library: " + name)
        source = root.joinpath(*path.parts).resolve(strict=True)
        if not source.is_relative_to(root) or not source.is_file():
            raise ValueError("Native library escapes runtime directory: " + name)
        digest = item.get("sha256", "")
        if len(digest) != 64 or any(c not in "0123456789abcdef" for c in digest):
            raise ValueError("Invalid SHA-256 for " + name)
        if not str(item.get("sourceUrl", "")).startswith("https://") or not item.get("version"):
            raise ValueError("Missing pinned source/version for " + name)
        with source.open("rb") as stream:
            header = stream.read(64)
            stream.seek(0)
            actual = hashlib.file_digest(stream, "sha256").hexdigest()
        if actual != digest:
            raise ValueError("Runtime checksum mismatch: " + name)
        if (len(header) < 64 or header[:6] != b"\x7fELF\x02\x01"
                or struct.unpack_from("<H", header, 18)[0] != 183
                or struct.unpack_from("<H", header, 16)[0] not in (2, 3)):
            raise ValueError("Expected a 64-bit little-endian AArch64 executable: " + name)
        files[name] = source
    required = {"lib/arm64-v8a/libmagpie.so", "lib/arm64-v8a/libbun.so"}
    if not required.issubset(files):
        raise ValueError("Both the real Magpie and Bun Android engines are required")
    licenses = []
    license_root = root / "licenses"
    if license_root.is_dir():
        for source in sorted(license_root.rglob("*")):
            if source.is_file():
                if not source.resolve().is_relative_to(root):
                    raise ValueError("License path escapes runtime directory")
                licenses.append((source.relative_to(license_root), source))
    if not licenses:
        raise ValueError("Runtime license notices are missing")
    return manifest_bytes, files, licenses


def stage_metadata(root, destination):
    manifest, _, licenses = load_runtime(root)
    destination = Path(destination)
    destination.mkdir(parents=True, exist_ok=True)
    (destination / "manifest.json").write_bytes(manifest)
    for name, source in licenses:
        target = destination / "licenses" / name
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(source, target)


def package_runtime(root, apk):
    _, files, _ = load_runtime(root)
    with zipfile.ZipFile(apk, "a", zipfile.ZIP_DEFLATED) as archive:
        if set(files).intersection(archive.namelist()):
            raise ValueError("APK already contains native engines")
        for name, source in files.items():
            # extractNativeLibs=true installs these in executable nativeLibraryDir.
            archive.write(source, name)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("root", type=Path)
    action = parser.add_mutually_exclusive_group(required=True)
    action.add_argument("--check", action="store_true")
    action.add_argument("--stage", type=Path)
    action.add_argument("--apk", type=Path)
    args = parser.parse_args()
    if args.stage:
        stage_metadata(args.root, args.stage)
    elif args.apk:
        package_runtime(args.root, args.apk)
    else:
        _, files, _ = load_runtime(args.root)
        print("Verified pinned Android engines:", ", ".join(files))


if __name__ == "__main__":
    try:
        main()
    except (ValueError, OSError, KeyError, TypeError) as error:
        print("Android runtime packaging failed:", error, file=sys.stderr)
        sys.exit(1)
