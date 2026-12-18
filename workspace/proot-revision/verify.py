"""Check both Android revision launchers and compare them with the packaged ABI files."""
from pathlib import Path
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
    for role in ("exec", "loader"):
        name = f"libproot_agy_{role}.so"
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
            assert set(libs) == {"liblog.so", "libandroid.so", "libm.so", "libdl.so", "libc.so"}
            assert all(tag in data for tag in (b"5.1.107.96-rikki-revision", b"RIKKIHUB_AGY_REVISION", b"/system/bin/linker64"))
        else:
            assert not libs and not any(h[0] == 3 for h in headers)
        print(hashlib.sha256(data).hexdigest(), f"{arch}/{name}", len(data), "bytes, 16 KiB aligned")
