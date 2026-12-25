#!/usr/bin/env python3
import argparse
import hashlib
import re
import struct
import zipfile


MANIFEST = "assets/standalone/runtime-arm64-v8a.properties"
RUNTIME = {
    "libopencode.so", "libocpty.so", "libocspake.so", "libgit.so", "librg.so",
    "libocwgcf.so", "libocwireproxy.so",
}


CLIENT_LIBRARIES = {"libconscrypt_jni.so", "libjingle_peerconnection_so.so"}


def verify_elf(library, name, *, arm32=False):
    header = library.read(64)
    elf_class, machine, page = (1, 40, 4096) if arm32 else (2, 183, 16384)
    if (len(header) != 64 or header[:4] != b"\x7fELF" or header[4:7] != bytes((elf_class, 1, 1))
            or struct.unpack_from("<H", header, 18)[0] != machine):
        raise ValueError(f"Unexpected ELF architecture in {name}")
    if arm32:
        offset = struct.unpack_from("<I", header, 28)[0]
        entry_size, count = struct.unpack_from("<HH", header, 42)
    else:
        offset = struct.unpack_from("<Q", header, 32)[0]
        entry_size, count = struct.unpack_from("<HH", header, 54)
    if entry_size != (32 if arm32 else 56) or not 1 <= count <= 128 or not (52 if arm32 else 64) <= offset <= 65536:
        raise ValueError(f"Invalid ELF program header in {name}")
    library.seek(offset)
    load_segment = False
    for _ in range(count):
        segment = library.read(entry_size)
        if len(segment) != entry_size:
            raise ValueError(f"Truncated ELF program header in {name}")
        if arm32:
            kind, position, address, _, _, _, _, alignment = struct.unpack("<8I", segment)
        else:
            kind, _, position, address, _, _, _, alignment = struct.unpack("<IIQQQQQQ", segment)
        if kind == 1:
            load_segment = True
            if alignment < page or (position - address) % page != 0:
                raise ValueError(f"Misaligned ELF load segment in {name}")
    if not load_segment:
        raise ValueError(f"Missing ELF load segments in {name}")


def verify(path, *, universal=False):
    with zipfile.ZipFile(path) as apk:
        entries = apk.namelist()
        if entries.count(MANIFEST) != 1 or apk.getinfo(MANIFEST).file_size > 4096:
            raise ValueError("Missing, duplicated or oversized runtime manifest")
        expected = {}
        for entry in apk.read(MANIFEST).decode("ascii").splitlines():
            name, separator, digest = entry.partition("=")
            if not separator or name not in (RUNTIME | {"libcodex.so"}) or name in expected or not re.fullmatch(r"[0-9a-f]{64}", digest):
                raise ValueError(f"Invalid runtime manifest entry for {name!r}")
            expected[name] = digest
        if "libcodex.so" in expected:
            expected_libraries = RUNTIME | {"libcodex.so"}
        else:
            expected_libraries = RUNTIME
        if expected.keys() != expected_libraries:
            raise ValueError(f"Missing runtime libraries: {sorted(expected_libraries - expected.keys())}")
        prefix = "lib/arm64-v8a/"
        remote_prefix = "lib/armeabi-v7a/"
        prefixes = (prefix, remote_prefix) if universal else (prefix,)
        natives = [entry for entry in entries if entry.startswith("lib/")]
        if any(not entry.startswith(prefixes) or entry.count("/") != 2 or not entry.endswith(".so") for entry in natives):
            raise ValueError("Unexpected native entry in standalone APK")
        if len(natives) != len(set(natives)):
            raise ValueError("Duplicate native APK entry")
        if not {prefix + name for name in expected}.issubset(natives):
            raise ValueError("APK is missing a runtime library from its manifest")
        if universal:
            for folder in prefixes:
                if not {folder + name for name in CLIENT_LIBRARIES}.issubset(natives):
                    raise ValueError(f"Missing remote client libraries in {folder}")
        arm32_count = 0
        for entry in natives:
            name = entry.rsplit("/", 1)[1]
            arm32 = entry.startswith(remote_prefix)
            if arm32:
                arm32_count += 1
                if name in RUNTIME or name == "libcodex.so" or name.startswith("liboct_") or prefix + name not in natives:
                    raise ValueError(f"Unexpected ARM32 library: {entry}")
            with apk.open(entry) as library:
                verify_elf(library, entry, arm32=arm32)
                if name in expected:
                    library.seek(0)
                    if hashlib.file_digest(library, "sha256").hexdigest() != expected[name]:
                        raise ValueError(f"Runtime checksum mismatch: {name}")
    print(f"Verified {len(natives)-arm32_count} ARM64 and {arm32_count} ARM32 libraries and {len(expected_libraries)} runtime checksums")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="Verify the standalone ARM64 runtime and optional ARM32 client")
    parser.add_argument("apk")
    parser.add_argument("--universal", action="store_true")
    args = parser.parse_args()
    verify(args.apk, universal=args.universal)
