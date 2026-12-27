#!/usr/bin/env python3
import argparse
import hashlib
import io
import re
import struct
import zipfile


ARM64_MANIFEST = "assets/standalone/runtime-arm64-v8a.properties"
ARM32_MANIFEST = "assets/standalone/runtime-armeabi-v7a.properties"
BUNDLE = "assets/standalone/node-engine.zip"
BUNDLE_SHA = "assets/standalone/node-engine.sha256"
RUNTIME = {
    "libopencode.so", "libocpty.so", "libocspake.so", "libgit.so", "librg.so",
    "libocwgcf.so", "libocwireproxy.so",
}
NODE_RUNTIME = {
    "libnode.so", "libocpty.so", "libc++_shared.so", "libcares.so", "libcrypto.so", "libssl.so",
    "libicui18n.so", "libicuuc.so", "libicudata.so", "libsqlite3.so", "libz.so",
}
WARP_LIBRARIES = {"libocwgcf.so", "libocwireproxy.so"}
ARM32_RUNTIME = NODE_RUNTIME | WARP_LIBRARIES
SYSTEM_LIBRARIES = {"libc.so", "libm.so", "libdl.so", "liblog.so", "libandroid.so", "libstdc++.so", "libgcc_s.so"}
CLIENT_LIBRARIES = {"libconscrypt_jni.so", "libjingle_peerconnection_so.so"}
ARM32_FORBIDDEN = (RUNTIME | {"libcodex.so"}) - ARM32_RUNTIME
BUNDLE_REQUIRED = {
    "main.mjs", "package.json", "shims/bun.mjs", "shims/bun-sqlite.mjs", "shims/bun-ffi.mjs",
    "shims/ws.mjs", "adapters/codex.mjs", "adapters/warp-health.mjs", "etc/tls/cert.pem",
}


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


def read_dynamic(data):
    if data[4] != 1:
        raise ValueError("ARM32 ELF expected")
    phoff = struct.unpack_from("<I", data, 28)[0]
    entsize, count = struct.unpack_from("<HH", data, 42)
    loads, dynamic, interp = [], None, None
    for index in range(count):
        pos = phoff + index * entsize
        kind, offset, vaddr, _, filesz, _, _, _ = struct.unpack_from("<IIIIIIII", data, pos)
        if kind == 1:
            loads.append((vaddr, filesz, offset))
        elif kind == 2:
            dynamic = (offset, filesz)
        elif kind == 3:
            interp = data[offset:offset + filesz].split(b"\0")[0].decode()
    if dynamic is None:
        raise ValueError("Missing PT_DYNAMIC")

    def vaddr_to_offset(address):
        for vaddr, size, offset in loads:
            if vaddr <= address < vaddr + size:
                return address - vaddr + offset
        raise ValueError("Dynamic address outside PT_LOAD")

    entries, cursor = [], dynamic[0]
    limit = dynamic[0] + dynamic[1]
    while cursor + 8 <= limit:
        tag, value = struct.unpack_from("<iI", data, cursor)
        cursor += 8
        if tag == 0:
            break
        entries.append((tag, value))
    special = {}
    for tag, value in entries:
        if tag != 1:
            special.setdefault(tag, value)
    if 5 not in special:
        raise ValueError("Missing DT_STRTAB")
    strtab = vaddr_to_offset(special[5])

    def text(offset):
        start = strtab + offset
        return data[start:data.index(b"\0", start)].decode("utf-8")

    return {
        "interp": interp,
        "needed": [text(value) for tag, value in entries if tag == 1],
        "soname": text(special[14]) if 14 in special else None,
        "runpath": text(special[29]) if 29 in special else None,
        "rpath": text(special[15]) if 15 in special else None,
    }


def verify_node_library(data, name):
    info = read_dynamic(data)
    allowed = NODE_RUNTIME | SYSTEM_LIBRARIES
    for needed in info["needed"]:
        if needed not in allowed:
            raise ValueError(f"{name}: unexpected dependency {needed}")
    if name == "libnode.so":
        if info["interp"] != "/system/bin/linker":
            raise ValueError("libnode.so is not a PIE for /system/bin/linker")
    elif info["interp"] is not None:
        raise ValueError(f"{name}: unexpected PT_INTERP")
    if name == "libocpty.so":
        for needed in info["needed"]:
            if needed not in SYSTEM_LIBRARIES:
                raise ValueError(f"libocpty.so links unexpected library {needed}")
        if b"napi_register_module_v1\0" not in data or b"oc_spawn\0" not in data:
            raise ValueError("libocpty.so does not export the N-API entry point")
        return
    if name != "libsqlite3.so" and info["soname"] not in (None, name):
        raise ValueError(f"{name}: unexpected SONAME {info['soname']}")
    if info["rpath"] is not None:
        raise ValueError(f"{name}: RPATH must not be used")
    if info["runpath"] not in (None, "$ORIGIN"):
        raise ValueError(f"{name}: unexpected RUNPATH {info['runpath']}")
    non_system = [needed for needed in info["needed"] if needed not in SYSTEM_LIBRARIES]
    if non_system and info["runpath"] != "$ORIGIN":
        raise ValueError(f"{name}: RUNPATH must be $ORIGIN")
    if name != "libnode.so" and "libnode.so" in info["needed"]:
        raise ValueError(f"{name}: must not depend on libnode.so")


def verify_warp_arm32(data, name):
    info = read_dynamic(data)
    if info["interp"] != "/system/bin/linker":
        raise ValueError(f"{name}: unexpected interpreter {info['interp']!r}")
    for needed in info["needed"]:
        if needed not in SYSTEM_LIBRARIES:
            raise ValueError(f"{name}: unexpected dependency {needed}")
    if info["runpath"] is not None or info["rpath"] is not None:
        raise ValueError(f"{name}: RPATH/RUNPATH must not be used")


def read_manifest(apk, entries, path, allowed, required):
    if entries.count(path) != 1 or apk.getinfo(path).file_size > 4096:
        raise ValueError(f"Missing, duplicated or oversized runtime manifest {path}")
    expected = {}
    for entry in apk.read(path).decode("ascii").splitlines():
        name, separator, digest = entry.partition("=")
        if not separator or name not in allowed or name in expected or not re.fullmatch(r"[0-9a-f]{64}", digest):
            raise ValueError(f"Invalid runtime manifest entry for {name!r} in {path}")
        expected[name] = digest
    if set(required) - set(expected):
        raise ValueError(f"Missing runtime libraries in {path}: {sorted(set(required) - set(expected))}")
    return expected


def verify_bundle(apk, entries):
    if entries.count(BUNDLE) != 1 or entries.count(BUNDLE_SHA) != 1:
        raise ValueError("Missing or duplicated Node engine bundle")
    expected = apk.read(BUNDLE_SHA).decode("ascii").strip()
    if not re.fullmatch(r"[0-9a-f]{64}", expected):
        raise ValueError("Invalid Node engine bundle checksum file")
    with apk.open(BUNDLE) as archive:
        if hashlib.file_digest(archive, "sha256").hexdigest() != expected:
            raise ValueError("Node engine bundle checksum mismatch")
    raw = apk.read(BUNDLE)
    with zipfile.ZipFile(io.BytesIO(raw)) as bundle:
        names = bundle.namelist()
        if len(names) != len(set(names)):
            raise ValueError("Duplicate member in Node engine bundle")
        for item in names:
            if item.startswith("/") or "\\" in item or any(part in ("", ".", "..") for part in item.split("/")):
                raise ValueError(f"Unsafe Node engine bundle entry {item!r}")
        missing = BUNDLE_REQUIRED - set(names)
        if missing:
            raise ValueError(f"Node engine bundle missing {sorted(missing)}")
        if sum(1 for item in names if item.startswith("extracted/")) < 50:
            raise ValueError("Node engine bundle has too few extracted assets")
        if sum(info.file_size for info in bundle.infolist()) > 96 * 1024 * 1024:
            raise ValueError("Node engine bundle is unexpectedly large")
        bad = bundle.testzip()
        if bad is not None:
            raise ValueError(f"Corrupt Node engine bundle member {bad}")
    return expected


def verify(path, *, universal=False):
    with zipfile.ZipFile(path) as apk:
        entries = apk.namelist()
        expected = read_manifest(apk, entries, ARM64_MANIFEST, RUNTIME | {"libcodex.so"}, RUNTIME)
        arm64_prefix = "lib/arm64-v8a/"
        arm32_prefix = "lib/armeabi-v7a/"
        prefixes = (arm64_prefix, arm32_prefix) if universal else (arm64_prefix,)
        natives = [entry for entry in entries if entry.startswith("lib/")]
        if any(not entry.startswith(prefixes) or entry.count("/") != 2 or not entry.endswith(".so") for entry in natives):
            raise ValueError("Unexpected native entry in standalone APK")
        if len(natives) != len(set(natives)):
            raise ValueError("Duplicate native APK entry")
        if not {arm64_prefix + name for name in expected}.issubset(natives):
            raise ValueError("APK is missing an ARM64 runtime library from its manifest")
        expected32 = {}
        bundle_digest = None
        if universal:
            expected32 = read_manifest(apk, entries, ARM32_MANIFEST, ARM32_RUNTIME, ARM32_RUNTIME)
            if not {arm32_prefix + name for name in expected32}.issubset(natives):
                raise ValueError("APK is missing an ARM32 runtime library from its manifest")
            for folder in prefixes:
                if not {folder + name for name in CLIENT_LIBRARIES}.issubset(natives):
                    raise ValueError(f"Missing remote client libraries in {folder}")
            bundle_digest = verify_bundle(apk, entries)
        arm32_count = 0
        for entry in natives:
            name = entry.rsplit("/", 1)[1]
            arm32 = entry.startswith(arm32_prefix)
            with apk.open(entry) as library:
                if arm32:
                    arm32_count += 1
                    data = library.read()
                    if (name in ARM32_FORBIDDEN or name.startswith("liboct_")
                            or (name not in expected32 and arm64_prefix + name not in natives)):
                        raise ValueError(f"Unexpected ARM32 library: {entry}")
                    verify_elf(io.BytesIO(data), entry, arm32=True)
                    if name in expected32:
                        if hashlib.sha256(data).hexdigest() != expected32[name]:
                            raise ValueError(f"Runtime checksum mismatch: {entry}")
                        if name in WARP_LIBRARIES:
                            verify_warp_arm32(data, name)
                        else:
                            verify_node_library(data, name)
                else:
                    verify_elf(library, entry, arm32=False)
                    if name in expected:
                        library.seek(0)
                        if hashlib.file_digest(library, "sha256").hexdigest() != expected[name]:
                            raise ValueError(f"Runtime checksum mismatch: {name}")
    summary = f"Verified {len(natives) - arm32_count} ARM64 and {arm32_count} ARM32 libraries and {len(expected) + len(expected32)} runtime checksums"
    if bundle_digest:
        summary += f"; Node bundle sha256 {bundle_digest[:16]}"
    print(summary)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="Verify the standalone ARM64 runtime and optional ARM32 runtime")
    parser.add_argument("apk")
    parser.add_argument("--universal", action="store_true")
    args = parser.parse_args()
    verify(args.apk, universal=args.universal)
