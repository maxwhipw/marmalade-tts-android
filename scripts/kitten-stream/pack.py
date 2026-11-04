#!/usr/bin/env python3
"""Pack a Kitten bundle directory into the downloadable kitten-direct-v0_8.tar.gz.

    pack.py <bundle> <out.tar.gz>

<bundle> is a kitten-direct-v0_8 directory (split.py's output; v31 was packed
from the APK's copy, removed by issue #112 and still in git history at
v1.3.3:app/src/main/assets/engines-seed/kitten-direct-v0_8). The archive
holds exactly the files its SHA256SUMS lists, plus SHA256SUMS itself (the
bundle's content fingerprint, EngineCatalog's contentFingerprint), under the
wrapper directory kitten-direct-v0_8/ that the catalog's
archiveRoot strips. Models and data only: no espeak-ng-data (the app reads
its own copy from the APK) and nothing executable.

Reproducible: entries sorted, mtime 0, owner 0:0 with no names, modes
0755/0644, ustar headers, gzip -9 with no name or timestamp. The tar is
byte-identical anywhere; the .gz is byte-identical on the same zlib (a
different deflate implementation can pick other, equally valid, bytes).
Prints the archive's sha256 and size, the unpacked size and the sha256 of
SHA256SUMS (contentFingerprint) for EngineCatalog's KITTEN_DIRECT descriptor.

Check a rebuilt archive against the installer before publishing it:
    KITTEN_DOWNLOAD_ARCHIVE=<out.tar.gz> ./gradlew :app:testFdroidDebugUnitTest \
        --tests app.marmalade.tts.install.KittenDownloadTest
Issue #112.
"""
import gzip
import hashlib
import io
import sys
import tarfile
from pathlib import Path

ROOT = "kitten-direct-v0_8"


def sha256(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def listed_files(bundle: Path) -> list[str]:
    """SHA256SUMS' paths, after checking every file on disk is listed and matches."""
    sums = {}
    for line in (bundle / "SHA256SUMS").read_text().splitlines():
        if line.strip():
            digest, name = line.split(maxsplit=1)
            sums[name] = digest
    on_disk = sorted(p.relative_to(bundle).as_posix() for p in bundle.rglob("*")
                     if p.is_file() and p.name != "SHA256SUMS")
    if on_disk != sorted(sums):
        sys.exit(f"SHA256SUMS doesn't list exactly the bundle's files: "
                 f"unlisted {sorted(set(on_disk) - set(sums))}, missing {sorted(set(sums) - set(on_disk))}")
    for name, digest in sums.items():
        data = (bundle / name).read_bytes()
        if sha256(data) != digest:
            sys.exit(f"{name}: sha256 differs from SHA256SUMS")
        if "espeak-ng-data" in name or data[:4] == b"\x7fELF" or name.endswith(".so"):
            sys.exit(f"{name}: espeak data or executable code doesn't belong in the bundle")
    return sorted(sums) + ["SHA256SUMS"]


def info(name: str, size: int = 0, directory: bool = False) -> tarfile.TarInfo:
    ti = tarfile.TarInfo(name)
    ti.type = tarfile.DIRTYPE if directory else tarfile.REGTYPE
    ti.mode = 0o755 if directory else 0o644
    ti.size = size
    ti.mtime = 0
    ti.uid = ti.gid = 0
    ti.uname = ti.gname = ""
    return ti


def main() -> None:
    if len(sys.argv) != 3:
        sys.exit(__doc__)
    bundle, out = Path(sys.argv[1]), Path(sys.argv[2])
    files = listed_files(bundle)
    dirs = sorted({str(Path(f).parent) for f in files} - {"."})

    tar = io.BytesIO()
    with tarfile.open(fileobj=tar, mode="w", format=tarfile.USTAR_FORMAT) as t:
        t.addfile(info(ROOT + "/", directory=True))
        for name in sorted([d + "/" for d in dirs] + files):
            path = ROOT + "/" + name
            if name.endswith("/"):
                t.addfile(info(path, directory=True))
            else:
                data = (bundle / name).read_bytes()
                t.addfile(info(path, len(data)), io.BytesIO(data))
    raw = tar.getvalue()

    gz = io.BytesIO()
    with gzip.GzipFile(filename="", mode="wb", fileobj=gz, compresslevel=9, mtime=0) as g:
        g.write(raw)
    out.write_bytes(gz.getvalue())

    unpacked = sum((bundle / f).stat().st_size for f in files)
    print(f"archive  {out}")
    print(f"sha256   {sha256(gz.getvalue())}")
    print(f"size     {len(gz.getvalue())}")
    print(f"tar      {sha256(raw)} (uncompressed)")
    print(f"unpacked {unpacked} ({len(files)} files)")
    print(f"sums     {sha256((bundle / 'SHA256SUMS').read_bytes())} (SHA256SUMS: the contentFingerprint)")


if __name__ == "__main__":
    main()
