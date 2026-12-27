#!/usr/bin/env python3
"""Verify the actual universal APK and its pinned AAR; static ELF checks only."""
import hashlib
import pathlib
import re
import struct
import sys
import zipfile

apk_path, aar_path, dependencies_path = map(pathlib.Path, sys.argv[1:])
expected_abis = {"arm64-v8a", "armeabi-v7a", "x86", "x86_64"}
# The canonical notices include these pinned Commons components. Verify
# actual resolved versions, not just the transitive POM declaration.
declared = {
    "org.apache.commons:commons-compress": "1.27.1",
    "commons-codec:commons-codec": "1.17.1",
    "commons-io:commons-io": "2.16.1",
    "org.apache.commons:commons-lang3": "3.16.0",
}
graph = dependencies_path.read_text()
for coord, pin in declared.items():
    resolved = {actual or requested for requested, actual in
                re.findall(re.escape(coord) + r":([\w.\-]+)(?:\s+->\s+([\w.\-]+))?", graph)}
    if coord == "org.apache.commons:commons-compress":
        assert resolved, "Pinned Commons Compress not resolved"
    assert not resolved or resolved == {pin}, f"Update third-party notice: {coord} resolves {resolved}"
    print(f"{coord}: {sorted(resolved) if resolved else 'not resolved (conservative notice retained)'}")


def digest(data):
    return hashlib.sha256(data).hexdigest()

def load_segments(data):
    assert data[:4] == b"\x7fELF" and data[4] in (1, 2) and data[5] in (1, 2)
    endian = "<" if data[5] == 1 else ">"
    if data[4] == 2:
        offset = struct.unpack_from(endian + "Q", data, 32)[0]
        entry_size, count = struct.unpack_from(endian + "HH", data, 54)
        headers = [struct.unpack_from(endian + "IIQQQQQQ", data, offset + n * entry_size) for n in range(count)]
        return [(p[2], p[3], p[7]) for p in headers if p[0] == 1]
    offset = struct.unpack_from(endian + "I", data, 28)[0]
    entry_size, count = struct.unpack_from(endian + "HH", data, 42)
    headers = [struct.unpack_from(endian + "IIIIIIII", data, offset + n * entry_size) for n in range(count)]
    return [(p[1], p[2], p[7]) for p in headers if p[0] == 1]

with zipfile.ZipFile(aar_path) as aar, zipfile.ZipFile(apk_path) as apk:
    expected = {entry.filename.replace("jni/", "lib/", 1): digest(aar.read(entry))
                for entry in aar.infolist()
                if entry.filename.startswith("jni/") and entry.filename.endswith(".so")}
    libs = {entry.filename: entry for entry in apk.infolist()
            if entry.filename.startswith("lib/") and entry.filename.endswith(".so")}
    assert expected and expected.keys() <= libs.keys(), "Missing pinned runtime library"
    assert {name.split("/")[1] for name in libs} == expected_abis, "Universal ABI set changed"
    assert not any(name.lower().endswith((".onnx", ".tar.bz2", ".wav")) for name in apk.namelist()), "Model/fixture bundled in app"
    notice = pathlib.Path("app/src/main/assets/licenses/THIRD-PARTY-NOTICES.txt").read_bytes()
    assert notice and apk.read("assets/licenses/THIRD-PARTY-NOTICES.txt") == notice, "APK notice differs from canonical source"
    print(f"{digest(notice)}  assets/licenses/THIRD-PARTY-NOTICES.txt")
    for name, member in sorted(libs.items()):
        data = apk.read(member)
        sha = digest(data)
        assert member.compress_type == zipfile.ZIP_DEFLATED, f"Uncompressed JNI library: {name}"
        if name in expected:
            assert sha == expected[name], f"Pinned native library bytes changed: {name}"
        loads = load_segments(data)
        assert loads and all(align >= 16384 and pos % 16384 == addr % 16384
                             for pos, addr, align in loads), f"Unaligned ELF PT_LOAD: {name}"
        print(f"{sha}  {name}  bytes={member.file_size} compressed={member.compress_size}  ELF-16KiB-aligned")
    print(f"APK bytes={apk_path.stat().st_size}; ABI count={len(expected_abis)}; native bytes and alignment verified; model not bundled.")
    print("Static ELF check, not a physical 16KiB device runtime test. Compressed JNI increases installed disk usage.")
