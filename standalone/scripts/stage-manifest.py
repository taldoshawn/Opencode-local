#!/usr/bin/env python3
import hashlib, pathlib, struct, sys

root = pathlib.Path(__file__).resolve().parents[2]
abi = sys.argv[1] if len(sys.argv) > 1 else 'arm64-v8a'
folder = root / 'app/src/main/jniLibs' / abi
files = sorted(folder.glob('*.so'))
names = {p.name for p in files}
ARM32_SUPPORT = {'libc++_shared.so', 'libcares.so', 'libcrypto.so', 'libssl.so', 'libicui18n.so',
                 'libicuuc.so', 'libicudata.so', 'libsqlite3.so', 'libz.so'}
WARP = {'libocwgcf.so', 'libocwireproxy.so'}


def interp(data):
    is64 = data[4] == 2
    if is64:
        phoff = struct.unpack_from('<Q', data, 32)[0]
        entsize, count = struct.unpack_from('<HH', data, 54)
    else:
        phoff = struct.unpack_from('<I', data, 28)[0]
        entsize, count = struct.unpack_from('<HH', data, 42)
    for i in range(count):
        pos = phoff + i * entsize
        if is64:
            kind, _, offset, _, _, size, _, _ = struct.unpack_from('<IIQQQQQQ', data, pos)
        else:
            kind, offset, _, _, size, _, _, _ = struct.unpack_from('<IIIIIIII', data, pos)
        if kind == 3:
            return data[offset:offset + size].rstrip(b'\0').decode()
    return None


if abi == 'armeabi-v7a':
    node32 = {'libnode.so', 'libocpty.so'} | WARP
    assert node32 <= names, names
    assert 'libopencode.so' not in names and not any(n.startswith('liboct_') for n in names), names
    assert names <= (node32 | ARM32_SUPPORT), names
    for p in files:
        data = p.read_bytes()
        assert data[:4] == b'\x7fELF' and data[4] == 1 and data[5] == 1, p
        assert struct.unpack_from('<H', data, 18)[0] == 40, p
        expected = '/system/bin/linker' if p.name in ({'libnode.so'} | WARP) else None
        assert interp(data) == expected, (p, interp(data))
elif 'libnode.so' in names:
    node64 = {'libnode.so', 'libocpty.so'} | WARP
    assert {'libnode.so', 'libocpty.so'} <= names, names
    assert 'libopencode.so' not in names and not any(n.startswith('liboct_') for n in names), names
    assert names <= (node64 | ARM32_SUPPORT), names
    for p in files:
        data = p.read_bytes()
        assert data[:4] == b'\x7fELF' and data[4] == 2 and data[5] == 1, p
        assert struct.unpack_from('<H', data, 18)[0] == 62, p
        expected = '/system/bin/linker64' if p.name in ({'libnode.so'} | WARP) else None
        assert interp(data) == expected, (p, interp(data))
else:
    assert 'libopencode.so' in names, names
    for p in files:
        data = p.read_bytes()
        assert data[:4] == b'\x7fELF' and data[4] == 2, p
        machine = struct.unpack_from('<H', data, 18)[0]
        assert machine == {'arm64-v8a': 183, 'x86_64': 62}[abi], (p, machine)
        if p.name not in {'libocpty.so', 'libocspake.so', 'libcodex.so'}:
            assert b'/system/bin/linker64\0' in data, p
        assert b'/lib/ld-linux-aarch64.so.1\0' not in data, p
out = root / f'app/src/main/assets/standalone/runtime-{abi}.properties'
out.parent.mkdir(parents=True, exist_ok=True)
out.write_text(''.join(f'{p.name}={hashlib.sha256(p.read_bytes()).hexdigest()}\n' for p in files))
print(out)
