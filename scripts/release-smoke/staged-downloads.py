#!/usr/bin/env python3
"""Test engine and voice-pack downloads before they are uploaded.

The catalog points at a release asset that doesn't exist yet (the upload waits
on Max's yes), so a build can't install it. This serves the staged archives to
a scratch build from a loopback server instead, without touching what any
shipped build fetches:

  patch <checkout> <archive>...   In a SCRATCH checkout (`git worktree add`),
      make the downloader fetch each named archive (matched by file name) from
      http://127.0.0.1:<port>/<name>, and allow cleartext to 127.0.0.1 only.
      The catalog, its URLs and shas are untouched: the install records the
      real URL, so the app sees the release it will see after the upload.
      `--suffix .x` also sets the debug build's applicationIdSuffix (a
      throwaway package). Never commit a patched checkout.

  serve <archive>...   Check each archive's sha256 against its SHA256SUMS (if
      its folder has one) and against the catalog source (the sha must appear
      in app/src/main/java/.../install/), then serve exactly those files on
      127.0.0.1:<port> with `adb reverse` to the test phone, until Ctrl-C or
      SIGTERM. The reverse is removed on exit.
"""
import argparse
import hashlib
import http.server
import re
import signal
import subprocess
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
INSTALL = "app/src/main/java/app/marmalade/tts/install"
FETCH = "(URL(url).openConnection() as HttpURLConnection)"
NETWORK_CONFIG = """<?xml version="1.0" encoding="utf-8"?>
<!-- staged-downloads.py: test builds only, never committed. -->
<network-security-config>
    <domain-config cleartextTrafficPermitted="true">
        <domain includeSubdomains="false">127.0.0.1</domain>
    </domain-config>
</network-security-config>
"""


def sha256(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for block in iter(lambda: f.read(1 << 20), b""):
            h.update(block)
    return h.hexdigest()


def patch(a) -> None:
    root = Path(a.checkout).resolve()
    if root == REPO:
        sys.exit("refusing to patch this checkout; use a scratch `git worktree add` copy")
    names = sorted(Path(p).name for p in a.archives)
    installer = root / INSTALL / "EngineInstaller.kt"
    src = installer.read_text()
    if FETCH not in src:
        sys.exit(f"{installer}: the fetch line moved; update FETCH in this script")
    installer.write_text(src.replace(FETCH, "(URL(StagedDownloads.rewrite(url)).openConnection() as HttpURLConnection)", 1))
    staged = ",\n        ".join(f'"{n}"' for n in names)
    (root / INSTALL / "StagedDownloads.kt").write_text(
        "// staged-downloads.py: test builds only, never committed.\n"
        "package app.marmalade.tts.install\n\n"
        "internal object StagedDownloads {\n"
        f"    private val staged = setOf(\n        {staged},\n    )\n\n"
        "    fun rewrite(url: String): String {\n"
        "        val name = url.substringAfterLast('/')\n"
        f'        return if (name in staged) "http://127.0.0.1:{a.port}/$name" else url\n'
        "    }\n}\n")
    (root / "app/src/main/res/xml/staged_network_security.xml").write_text(NETWORK_CONFIG)
    manifest = root / "app/src/main/AndroidManifest.xml"
    m = manifest.read_text()
    if "networkSecurityConfig" in m:
        sys.exit(f"{manifest} already names a networkSecurityConfig; merge by hand")
    manifest.write_text(m.replace("<application", '<application\n        android:networkSecurityConfig="@xml/staged_network_security"', 1))
    # The manifest guard (#127) rightly refuses an unlisted hook; this one is the test's.
    allow = root / "app/manifest-allowlist.txt"
    allow.write_text(allow.read_text() + "# staged-downloads.py: test builds only, never committed.\n"
                     "networkSecurityConfig @xml/staged_network_security\n")
    if a.suffix:
        gradle = root / "app/build.gradle.kts"
        g, n = re.subn(r'applicationIdSuffix = "\.debug"', f'applicationIdSuffix = "{a.suffix}"', gradle.read_text())
        if n != 1:
            sys.exit(f"{gradle}: expected one debug applicationIdSuffix, found {n}")
        gradle.write_text(g)
    print(f"patched {root}: {len(names)} archive(s) from 127.0.0.1:{a.port}" + (f", debug suffix {a.suffix}" if a.suffix else ""))


def check(archives: list[Path]) -> None:
    catalog = "\n".join(p.read_text() for p in (REPO / INSTALL).glob("*.kt"))
    for path in archives:
        got = sha256(path)
        sums = path.parent / "SHA256SUMS"
        if sums.exists():
            listed = {line.split()[-1].lstrip("*"): line.split()[0] for line in sums.read_text().splitlines() if line.strip()}
            if listed.get(path.name) != got:
                sys.exit(f"{path.name}: sha {got} doesn't match SHA256SUMS ({listed.get(path.name)})")
        if got not in catalog:
            sys.exit(f"{path.name}: sha {got} isn't in the catalog ({INSTALL})")
        print(f"ok {path.name} {got}" + (" (SHA256SUMS + catalog)" if sums.exists() else " (catalog)"))


def _stop(*_):
    """`kill` (SIGTERM) cleans up like Ctrl-C does; otherwise the reverse stays."""
    raise KeyboardInterrupt


def serve(a) -> None:
    archives = [Path(p).resolve() for p in a.archives]
    check(archives)
    by_name = {p.name: p for p in archives}

    class Handler(http.server.SimpleHTTPRequestHandler):
        def translate_path(self, path):
            name = path.split("?")[0].rsplit("/", 1)[-1]
            # Anything not staged maps to a path that doesn't exist: 404.
            return str(by_name.get(name, "/nonexistent/staged-downloads"))

        def list_directory(self, path):
            self.send_error(404)

    adb = ["adb", "-s", a.serial] if a.serial else ["adb"]
    signal.signal(signal.SIGTERM, _stop)
    subprocess.run([*adb, "reverse", f"tcp:{a.port}", f"tcp:{a.port}"], check=True, timeout=20)
    print(f"serving {len(archives)} archive(s) on 127.0.0.1:{a.port} (adb reverse set)", flush=True)
    try:
        http.server.ThreadingHTTPServer(("127.0.0.1", a.port), Handler).serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        subprocess.run([*adb, "reverse", "--remove", f"tcp:{a.port}"], timeout=20)
        print("adb reverse removed")


def main() -> None:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--port", type=int, default=18176)
    sub = p.add_subparsers(dest="cmd", required=True)
    pp = sub.add_parser("patch")
    pp.add_argument("checkout")
    pp.add_argument("archives", nargs="+")
    pp.add_argument("--suffix", help="debug applicationIdSuffix, e.g. .c176")
    ps = sub.add_parser("serve")
    ps.add_argument("archives", nargs="+")
    ps.add_argument("--serial", help="the test phone's adb serial")
    a = p.parse_args()
    patch(a) if a.cmd == "patch" else serve(a)


if __name__ == "__main__":
    main()
