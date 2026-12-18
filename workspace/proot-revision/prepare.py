"""Generate the small upstream source subsets from verified local archives."""
import gzip
import io
import hashlib
from pathlib import Path
import sys
import tarfile

inputs = {
    "src.tgz": "28e0a1275420680ace26bcea811441ecdd7dfabdd62bb451d89dcba15b9934ef",
    "talloc.tar.gz": "85ecf9e465e20f98f9950a52e9a411e14320bc555fa257d87697b7e7a9b1d8a6",
    "json-c.tgz": "024d302a3aadcbf9f78735320a6d5aedf8b77876c8ac8bbb95081ca55054c7eb",
    "shmem.tgz": "1e5ff8459bc0a8c229dd8a94b27d119987e09ef3414331c2b5ebfff20b98e867",
}

def needed(name, rel):
    if name == "src.tgz":
        return rel == "COPYING" or rel.startswith("src/")
    if name == "talloc.tar.gz":
        return rel in {"talloc.c", "talloc.h"}
    if name == "shmem.tgz":
        return rel in {"shmem.c", "shm.h", "LICENSE"}
    return rel.startswith("cmake/") or rel in {
        "CMakeLists.txt", "AUTHORS", "COPYING", "doc/CMakeLists.txt",
        "json.h.cmakein", "json-c.pc.in", "README.md",
    } or "/" not in rel and rel.endswith((".h", ".c", ".in", ".cmake"))

def prepare(src, out):
    out.mkdir(exist_ok=True)
    for name, digest in inputs.items():
        path = src / name
        if hashlib.sha256(path.read_bytes()).hexdigest() != digest:
            raise SystemExit("Unexpected upstream source: " + name)
        with tarfile.open(path) as archive, (out / name).open("wb") as dest:
            with gzip.GzipFile(filename="", fileobj=dest, mode="wb", mtime=0) as zipped:
                with tarfile.open(fileobj=zipped, mode="w", format=tarfile.GNU_FORMAT) as result:
                    for member in sorted(archive, key=lambda m: m.name):
                        rel = member.name.partition("/")[2]
                        if member.isfile() and needed(name, rel):
                            content = archive.extractfile(member).read()
                            if name == "src.tgz" and rel == "src/path/binding.c":
                                # Use a neutral directory in the upstream bind examples.
                                content = content.replace(b"/" + b"home/ced:", b"/example/user:")
                            item = tarfile.TarInfo(rel)
                            item.size = len(content)
                            item.mode = member.mode & 0o755
                            result.addfile(item, io.BytesIO(content))

if __name__ == "__main__":
    prepare(Path(sys.argv[1]), Path(sys.argv[2]))
