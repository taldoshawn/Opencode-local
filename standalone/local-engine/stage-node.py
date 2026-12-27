#!/usr/bin/env python3
"""Stage the Node 24 engine runtime for one Android ABI.

Usage:
  stage-node.py --abi armeabi-v7a --out app/src/main --bundle <dir> [--ndk "$ANDROID_NDK_HOME"]
  stage-node.py --abi x86_64 --out app/src/main --bundle <dir>

Writes:
  jniLibs/<abi>/libnode.so          Termux node binary, NEEDED/RUNPATH rewritten to $ORIGIN
  jniLibs/<abi>/lib<name>.so        dependency closure (libc++_shared, c-ares, OpenSSL, ICU, SQLite, zlib)
  jniLibs/<abi>/libocpty.so         N-API addon built from standalone/native/ocpty-addon.c
  assets/standalone/runtime-<abi>.properties
  assets/standalone/node-engine.zip + node-engine.sha256   (only with --bundle)

Inputs are pinned in node-engine-<termux-arch>.lock (downloads verified by SHA-256).
"""
import argparse
import hashlib
import io
import json
import lzma
import os
import pathlib
import posixpath
import shutil
import struct
import subprocess
import sys
import tarfile
import tempfile
import urllib.request
import zipfile

HERE = pathlib.Path(__file__).resolve().parent
ROOT = HERE.parents[1]
POOL = "https://packages-cf.termux.dev/apt/termux-main/"
SYSTEM_LIBRARIES = {"libc.so", "libm.so", "libdl.so", "liblog.so", "libandroid.so", "libstdc++.so", "libgcc_s.so"}
ABIS = {
    "armeabi-v7a": {"arch": "arm", "triple": "armv7a-linux-androideabi29", "class": 1, "machine": 40,
                    "linker": "/system/bin/linker", "page": 4096},
    "x86_64": {"arch": "x86_64", "triple": "x86_64-linux-android29", "class": 2, "machine": 62,
               "linker": "/system/bin/linker64", "page": 4096},
}
EXPECTED_LIBRARIES = {
    "libc++_shared.so", "libcares.so", "libcrypto.so", "libssl.so",
    "libicui18n.so", "libicuuc.so", "libicudata.so", "libsqlite3.so", "libz.so",
}


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def fetch_debs(arch, cache):
    lock = HERE / f"node-engine-{arch}.lock"
    debs = []
    for line in lock.read_text().splitlines():
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        digest, name, path = line.split()
        cache.mkdir(parents=True, exist_ok=True)
        target = cache / f"{arch}-{name}.deb"
        if not target.is_file() or sha256(target.read_bytes()) != digest:
            request = urllib.request.Request(POOL + path, headers={"User-Agent": "curl/8.5.0"})
            last = None
            for _ in range(3):
                try:
                    with urllib.request.urlopen(request, timeout=180) as response:
                        data = response.read()
                    break
                except Exception as error:  # noqa: BLE001 - retried, then surface
                    last = error
            else:
                raise SystemExit(f"download failed for {name}: {last}")
            if sha256(data) != digest:
                raise SystemExit(f"SHA-256 mismatch for {name}")
            target.write_bytes(data)
        debs.append((name, target))
    return debs


def read_deb(path):
    raw = path.read_bytes()
    if raw[:8] != b"!<arch>\n":
        raise ValueError(f"Not a Debian package: {path}")
    position, members = 8, {}
    while position < len(raw):
        header = raw[position:position + 60]
        name = header[:16].decode().strip().rstrip("/")
        size = int(header[48:58].decode().strip())
        members[name] = raw[position + 60:position + 60 + size]
        position += 60 + size + (size & 1)
    if "data.tar.xz" in members:
        data = lzma.decompress(members["data.tar.xz"])
    elif "data.tar.gz" in members:
        data = members["data.tar.gz"]
    else:
        raise ValueError(f"Unsupported compression in {path}")
    return tarfile.open(fileobj=io.BytesIO(data))


def normalize(name):
    name = posixpath.normpath(name).lstrip("/")
    while name.startswith("./"):
        name = name[2:]
    return name


def read_dynamic(data):
    if data[:4] != b"\x7fELF":
        raise ValueError("Not an ELF file")
    elf_class = data[4]
    if data[5] != 1:
        raise ValueError("Big-endian ELF is unexpected")
    is64 = elf_class == 2
    fmt = "<Q" if is64 else "<I"
    phoff = struct.unpack_from(fmt, data, 32 if is64 else 28)[0]
    phentsize, phnum = struct.unpack_from("<HH", data, 54 if is64 else 42)
    segments = []
    for index in range(phnum):
        offset = phoff + index * phentsize
        if is64:
            p_type, p_flags, p_offset, p_vaddr, _, p_filesz, _, p_align = struct.unpack_from("<IIQQQQQQ", data, offset)
        else:
            p_type, p_offset, p_vaddr, _, p_filesz, _, p_flags, p_align = struct.unpack_from("<IIIIIIII", data, offset)
        segments.append({"type": p_type, "offset": p_offset, "vaddr": p_vaddr, "filesz": p_filesz,
                         "flags": p_flags, "align": p_align})

    def vaddr_to_offset(address):
        for segment in segments:
            if segment["type"] == 1 and segment["vaddr"] <= address < segment["vaddr"] + segment["filesz"]:
                return address - segment["vaddr"] + segment["offset"]
        raise ValueError(f"Address {address:#x} outside PT_LOAD")

    entry = {}
    dynamic = None
    interp = None
    for segment in segments:
        if segment["type"] == 3:
            interp = data[segment["offset"]:segment["offset"] + segment["filesz"]].split(b"\0")[0].decode()
        if segment["type"] == 2:
            dynamic = segment
    if dynamic is None:
        raise ValueError("No PT_DYNAMIC segment")
    entries, cursor = [], dynamic["offset"]
    step, entry_fmt = (16, "<qQ") if is64 else (8, "<iI")
    while cursor + step <= dynamic["offset"] + dynamic["filesz"]:
        tag, value = struct.unpack_from(entry_fmt, data, cursor)
        entries.append({"tag": tag, "value": value, "offset": cursor})
        cursor += step
        if tag == 0:
            break
    special = {}
    for item in entries:
        if item["tag"] != 1:
            special.setdefault(item["tag"], item)
    if 5 not in special:
        raise ValueError("No DT_STRTAB")
    strtab = vaddr_to_offset(special[5]["value"])

    def string_at(offset):
        end = data.index(b"\0", strtab + offset)
        return data[strtab + offset:end].decode("utf-8", "strict")

    info = {
        "class": elf_class, "machine": struct.unpack_from("<H", data, 18)[0],
        "type": struct.unpack_from("<H", data, 16)[0], "interp": interp, "segments": segments,
        "dynamic": entries, "strtab": strtab, "string_at": string_at,
    }
    info["needed"] = [string_at(item["value"]) for item in entries if item["tag"] == 1]
    soname = next((item for item in entries if item["tag"] == 14), None)
    info["soname"] = string_at(soname["value"]) if soname else None
    runpath = next((item for item in entries if item["tag"] == 29), None)
    rpath = next((item for item in entries if item["tag"] == 15), None)
    info["runpath"] = string_at(runpath["value"]) if runpath else (string_at(rpath["value"]) if rpath else None)
    return info


def final_name(name):
    if ".so." in name:
        return name.split(".so.", 1)[0] + ".so"
    return name


def extract_packages(debs):
    node = None
    libraries = {}
    headers = {}
    ca_cert = None
    for package, deb in debs:
        archive = read_deb(deb)
        members = {normalize(member.name): member for member in archive.getmembers()}

        def resolve(name, depth=0):
            name = normalize(name)
            member = members.get(name)
            if member is None or depth > 8:
                return None
            if member.issym():
                target = posixpath.normpath(posixpath.join(posixpath.dirname(name), member.linkname))
                return resolve(target, depth + 1)
            return archive.extractfile(member).read() if member.isfile() else None

        for name, member in members.items():
            if name.endswith("/usr/bin/node") and member.isfile():
                node = archive.extractfile(member).read()
            if package == "nodejs-lts" and "/usr/include/node/" in name and member.isfile():
                headers[name.split("/usr/include/node/", 1)[1]] = archive.extractfile(member).read()
            if package == "ca-certificates" and name.endswith("/etc/tls/cert.pem") and member.isfile():
                ca_cert = archive.extractfile(member).read()
            if "/usr/lib/" not in name:
                continue
            part = name.split("/usr/lib/", 1)[1]
            if "/" in part or ".so" not in part:
                continue
            data = resolve(name)
            if data and data[:4] == b"\x7fELF":
                libraries.setdefault(part, data)
    if not node:
        raise SystemExit("node binary missing from packages")
    if not ca_cert:
        raise SystemExit("ca-certificates bundle missing from packages")
    return node, libraries, headers, ca_cert


def resolve_closure(node, libraries):
    by_name = {}
    for base, data in libraries.items():
        info = read_dynamic(data)
        by_name[base] = (base, data, info)
        if info["soname"]:
            by_name.setdefault(info["soname"], (base, data, info))
    selected, queue = {}, list(read_dynamic(node)["needed"])
    while queue:
        name = queue.pop(0)
        if name in SYSTEM_LIBRARIES or name in selected:
            continue
        hit = by_name.get(name)
        if not hit:
            raise SystemExit(f"Unresolved dependency {name}")
        base, data, info = hit
        if base in selected:
            continue
        selected[base] = (data, info)
        queue.extend(info["needed"])
    finals = {final_name(base): base for base in selected}
    if len(finals) != len(selected):
        raise SystemExit("Two libraries collapse to the same Android name")
    if set(finals) != EXPECTED_LIBRARIES:
        raise SystemExit(f"Unexpected closure: {sorted(finals)}")
    return selected, finals


def patch_elf(data, label, selected, finals, *, executable):
    info = read_dynamic(data)
    name_map = {}
    for base, (_library, library_info) in selected.items():
        final = final_name(base)
        name_map[base] = final
        if library_info["soname"]:
            name_map[library_info["soname"]] = final
    valid_finals = set(finals)

    def needed_target(old):
        if old in SYSTEM_LIBRARIES:
            return old
        if old in valid_finals:
            return old
        if old in name_map:
            return name_map[old]
        raise SystemExit(f"{label}: unexpected dependency {old}")

    expected_soname = None if executable else final_name(label)
    patches = {}
    for item in info["dynamic"]:
        tag, value = item["tag"], item["value"]
        if tag == 1:
            old = info["string_at"](value)
            new = needed_target(old)
        elif tag == 14:
            old = info["string_at"](value)
            new = expected_soname or old
        elif tag in (15, 29):
            old = info["string_at"](value)
            new = "$ORIGIN"
        else:
            continue
        if old != new:
            if len(new.encode()) > len(old.encode()):
                raise SystemExit(f"{label}: cannot inline-replace {old!r} with {new!r}")
            if value in patches and patches[value][1] != new:
                raise SystemExit(f"{label}: conflicting string patch at {value}")
            patches[value] = (old, new)
    referenced = set()
    for item in info["dynamic"]:
        if item["tag"] in (1, 14, 15, 29):
            referenced.add(item["value"])
    out = bytearray(data)
    for value, (old, new) in patches.items():
        start = info["strtab"] + value
        encoded = new.encode() + b"\0"
        end = start + len(encoded)
        for other in referenced:
            if other == value:
                continue
            other_start = info["strtab"] + other
            if start <= other_start < end:
                raise SystemExit(f"{label}: patch overlaps dynamic string {info['string_at'](other)!r}")
        out[start:start + len(encoded)] = encoded
    patched = bytes(out)
    verify_elf(patched, label, selected, finals, executable=executable, info=read_dynamic(patched))
    return patched


def verify_elf(data, label, selected, finals, *, executable, info=None, abi=None):
    info = info or read_dynamic(data)
    allowed = SYSTEM_LIBRARIES | set(finals)
    for needed in info["needed"]:
        if needed not in allowed:
            raise SystemExit(f"{label}: unexpected NEEDED {needed}")
    non_system = [name for name in info["needed"] if name not in SYSTEM_LIBRARIES]
    if non_system and info["runpath"] != "$ORIGIN":
        raise SystemExit(f"{label}: RUNPATH is {info['runpath']!r}, expected $ORIGIN")
    if not executable:
        expected = final_name(label)
        if info["soname"] and info["soname"] != expected:
            raise SystemExit(f"{label}: SONAME {info['soname']} != {expected}")
    if abi is not None:
        spec = ABIS[abi]
        if info["class"] != spec["class"] or info["machine"] != spec["machine"]:
            raise SystemExit(f"{label}: wrong ELF class/machine")
        if executable:
            if info["type"] != 3 or info["interp"] != spec["linker"]:
                raise SystemExit(f"{label}: not a PIE with {spec['linker']} interpreter")
        elif info["type"] != 3:
            raise SystemExit(f"{label}: shared object expected")
        loads = [segment for segment in info["segments"] if segment["type"] == 1]
        if not loads:
            raise SystemExit(f"{label}: no PT_LOAD")
        for segment in loads:
            if segment["align"] < spec["page"] or (segment["vaddr"] - segment["offset"]) % spec["page"]:
                raise SystemExit(f"{label}: misaligned PT_LOAD")


def build_addon(abi, out_file, cache, ndk, headers):
    spec = ABIS[abi]
    include = cache / f"include-{abi}"
    include.mkdir(parents=True, exist_ok=True)
    for name, payload in headers.items():
        target = include / name
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(payload)
    if not (include / "node_api.h").is_file():
        raise SystemExit("node_api.h missing from nodejs-lts headers")
    if not ndk:
        raise SystemExit("--ndk or ANDROID_NDK_HOME is required to build libocpty.so")
    compiler = pathlib.Path(ndk) / "toolchains/llvm/prebuilt/linux-x86_64/bin" / (spec["triple"] + "-clang")
    if not compiler.is_file():
        raise SystemExit(f"NDK compiler not found: {compiler}")
    command = [
        str(compiler), "-shared", "-fPIC", "-O2", "-Wall", "-Wextra", "-Werror",
        "-Wl,-z,max-page-size=4096", "-I", str(include),
        str(ROOT / "standalone/native/ocpty-addon.c"), "-o", str(out_file),
    ]
    subprocess.run(command, check=True)
    data = out_file.read_bytes()
    info = read_dynamic(data)
    if info["class"] != spec["class"] or info["machine"] != spec["machine"]:
        raise SystemExit("libocpty.so has the wrong architecture")
    for needed in info["needed"]:
        if needed not in SYSTEM_LIBRARIES:
            raise SystemExit(f"libocpty.so links unexpected library {needed}")
    if b"napi_register_module_v1\0" not in data or b"oc_spawn\0" not in data:
        raise SystemExit("libocpty.so does not export the N-API entry point")


def verify_addon(abi, path):
    spec = ABIS[abi]
    data = path.read_bytes()
    info = read_dynamic(data)
    if info["class"] != spec["class"] or info["machine"] != spec["machine"] or info["type"] != 3:
        raise SystemExit("libocpty.so has the wrong ELF header")
    for needed in info["needed"]:
        if needed not in SYSTEM_LIBRARIES:
            raise SystemExit(f"libocpty.so links unexpected library {needed}")
    if b"napi_register_module_v1\0" not in data or b"oc_spawn\0" not in data:
        raise SystemExit("libocpty.so does not export the N-API entry point")


def zip_bundle(bundle, assets):
    required = ["main.mjs", "package.json", "shims/bun.mjs", "shims/bun-sqlite.mjs", "shims/bun-ffi.mjs",
                "shims/ws.mjs", "adapters/codex.mjs", "adapters/warp-health.mjs", "etc/tls/cert.pem"]
    for name in required:
        if not (bundle / name).is_file():
            raise SystemExit(f"Bundle missing {name}")
    if (bundle / "main.mjs").stat().st_size < 1_000_000:
        raise SystemExit("Bundle main.mjs is unexpectedly small")
    extracted = sorted(path for path in (bundle / "extracted").iterdir() if path.is_file())
    if len(extracted) < 50:
        raise SystemExit(f"Bundle has only {len(extracted)} extracted assets")
    files = sorted((path for path in bundle.rglob("*") if path.is_file()), key=lambda p: p.relative_to(bundle).as_posix())
    archive = assets / "node-engine.zip"
    with zipfile.ZipFile(archive, "w", zipfile.ZIP_DEFLATED, compresslevel=6) as output:
        for path in files:
            relative = path.relative_to(bundle).as_posix()
            info = zipfile.ZipInfo(relative, date_time=(2024, 1, 1, 0, 0, 0))
            info.compress_type = zipfile.ZIP_DEFLATED
            info.external_attr = 0o100644 << 16
            output.writestr(info, path.read_bytes())
    with zipfile.ZipFile(archive) as check:
        bad = check.testzip()
        if bad is not None:
            raise SystemExit(f"Corrupt bundle member {bad}")
    digest = sha256(archive.read_bytes())
    (assets / "node-engine.sha256").write_text(digest + "\n")
    return archive, digest, len(files)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--abi", required=True, choices=sorted(ABIS))
    parser.add_argument("--out", required=True, help="Android source set root (app/src/main)")
    parser.add_argument("--bundle", help="Directory produced by relink-node.py")
    parser.add_argument("--ndk", default=os.environ.get("ANDROID_NDK_HOME"), help="Android NDK root")
    parser.add_argument("--cache", default=os.environ.get("NODE_ENGINE_CACHE", ".local/node-engine-cache"))
    parser.add_argument("--ocpty", help="Prebuilt libocpty.so for this ABI (skips NDK compile)")
    parser.add_argument("--skip-addon", action="store_true", help="Offline staging check without libocpty.so")
    args = parser.parse_args()

    abi = args.abi
    spec = ABIS[abi]
    out = pathlib.Path(args.out).resolve()
    cache = pathlib.Path(args.cache).resolve()
    jni = out / "jniLibs" / abi
    assets = out / "assets" / "standalone"
    jni.mkdir(parents=True, exist_ok=True)
    assets.mkdir(parents=True, exist_ok=True)
    for old in jni.glob("*.so"):
        old.unlink()

    debs = fetch_debs(spec["arch"], cache)
    node, libraries, headers, ca_cert = extract_packages(debs)
    selected, finals = resolve_closure(node, libraries)
    patched_node = patch_elf(node, "libnode.so", selected, finals, executable=True)
    verify_elf(patched_node, "libnode.so", selected, finals, executable=True, abi=abi)
    (jni / "libnode.so").write_bytes(patched_node)
    for base, (data, _info) in sorted(selected.items()):
        final = final_name(base)
        patched = patch_elf(data, base, selected, finals, executable=False)
        verify_elf(patched, final, selected, finals, executable=False, abi=abi)
        (jni / final).write_bytes(patched)

    addon = jni / "libocpty.so"
    if args.ocpty:
        shutil.copyfile(args.ocpty, addon)
        verify_addon(abi, addon)
    elif not args.skip_addon:
        build_addon(abi, addon, cache, args.ndk, headers)
        verify_addon(abi, addon)

    lines = []
    for path in sorted(jni.glob("*.so")):
        lines.append(f"{path.name}={sha256(path.read_bytes())}")
    manifest = assets / f"runtime-{abi}.properties"
    manifest.write_text("\n".join(lines) + "\n")
    print(f"staged {abi}: {len(lines)} libraries, {sum(path.stat().st_size for path in jni.glob('*.so'))} bytes -> {jni}")
    print(manifest)

    if args.bundle:
        bundle = pathlib.Path(args.bundle).resolve()
        cert = bundle / "etc" / "tls" / "cert.pem"
        cert.parent.mkdir(parents=True, exist_ok=True)
        cert.write_bytes(ca_cert)
        archive, digest, count = zip_bundle(bundle, assets)
        print(f"bundle: {count} files, {archive.stat().st_size} bytes, sha256 {digest}")
        print(archive)


if __name__ == "__main__":
    main()
