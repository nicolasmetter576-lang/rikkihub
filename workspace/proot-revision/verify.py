"""Check the Android launchers and compare them with the packaged ABI files."""
from pathlib import Path
from itertools import product
import hashlib
import re
import struct
import subprocess
import sys

source = Path(__file__).resolve().parent
bundled = source.parent / "src/main/jniLibs"
built = Path(sys.argv[1]) if len(sys.argv) == 2 else bundled
if not __debug__:
    raise SystemExit("Assertions required")
for arch, machine in [("x86_64", 62), ("arm64-v8a", 183)]:
    for prefix, role in product(("libproot", "libproot_agy"), ("exec", "loader")):
        name = f"{prefix}_{role}.so"
        path = built / arch / name
        data = path.read_bytes()
        assert data == (bundled / arch / name).read_bytes(), path
        assert data[:6] == b"\x7fELF\x02\x01", path
        kind, cpu = struct.unpack_from("<HH", data, 16)
        assert cpu == machine and kind == (3 if role == "exec" else 2), path
        offset = struct.unpack_from("<Q", data, 32)[0]
        size, count = struct.unpack_from("<HH", data, 54)
        headers = [struct.unpack_from("<IIQQQQQQ", data, offset + i * size) for i in range(count)]
        loads = [h for h in headers if h[0] == 1]
        assert loads and all(h[7] >= 16384 and (h[2] - h[3]) % 16384 == 0 for h in loads), path
        dynamic = subprocess.check_output(["readelf", "-d", str(path)], text=True)
        assert "TEXTREL" not in dynamic
        libs = re.findall(r"Shared library: \[(.*?)\]", dynamic)
        if role == "exec":
            revision = prefix == "libproot_agy"
            extra = {"libandroid.so", "libm.so"} if revision else set()
            assert set(libs) == {"liblog.so", "libdl.so", "libc.so"} | extra, libs
            version = b"5.1.107.96-rikki-revision\0" if revision else b"5.1.107.96-rikki\0"
            assert version in data and b"/system/bin/linker64" in data
            assert (b"RIKKIHUB_AGY_REVISION" in data) == revision
        else:
            assert not libs and not any(h[0] == 3 for h in headers)
        print(hashlib.sha256(data).hexdigest(), f"{arch}/{name}", len(data), "bytes, 16 KiB aligned")
