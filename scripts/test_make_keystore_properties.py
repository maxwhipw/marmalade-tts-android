"""make-keystore-properties.sh (#305 L22): the file it writes is mode 600 even over an old 0644 one, and
java.util.Properties (how app/build.gradle.kts reads it) gets every password back exactly.

Runs a copy of the script in a temp dir with a stub keepassxc-cli and an empty stand-in keystore: no real
keystore, database or properties file is read or written."""
from __future__ import annotations

import os
import shutil
import stat
import subprocess
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).resolve().parent / "make-keystore-properties.sh"

STUB = """#!/bin/sh
# keepassxc-cli show [-s] -a <attr> <db> <entry>: Password from $STUB_DIR/pw-<entry>; no keyAlias attribute.
for last; do :; done
case "$*" in *"-a Password"*) cat "$STUB_DIR/pw-$last" ;; *) exit 1 ;; esac
"""

# Reads as app/build.gradle.kts does (load(InputStream): ISO-8859-1), and prints each value's UTF-16 units in hex,
# so no console encoding stands between Java and the comparison.
READER = """import java.io.FileInputStream;
import java.util.Properties;
public class Read {
    public static void main(String[] a) throws Exception {
        Properties p = new Properties();
        try (FileInputStream in = new FileInputStream(a[0])) { p.load(in); }
        for (int i = 1; i < a.length; i++) {
            StringBuilder hex = new StringBuilder();
            for (char c : p.getProperty(a[i]).toCharArray()) hex.append(String.format("%04x", (int) c));
            System.out.println(hex);
        }
    }
}
"""

KEYS = ("storeFile", "storePassword", "keyAlias", "keyPassword",
        "distStoreFile", "distStorePassword", "distKeyAlias", "distKeyPassword")


class MakeKeystorePropertiesTest(unittest.TestCase):
    def setUp(self):
        self.tmp = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.tmp)
        (self.tmp / "scripts").mkdir()
        shutil.copy(SCRIPT, self.tmp / "scripts" / SCRIPT.name)
        (self.tmp / "bin").mkdir()
        stub = self.tmp / "bin" / "keepassxc-cli"
        stub.write_text(STUB)
        stub.chmod(0o755)
        self.keystore = self.tmp / "k e\\y.jks"
        self.keystore.write_bytes(b"")
        self.out = self.tmp / "keystore.properties"

    def run_script(self, passwords: dict[str, str]) -> None:
        for entry, pw in passwords.items():
            (self.tmp / f"pw-{entry}").write_text(pw + "\n")
        args = [str(self.tmp / "scripts" / SCRIPT.name), str(self.tmp / "db.kdbx"), "upload", str(self.keystore)]
        if "dist" in passwords:
            args += ["dist", str(self.keystore)]
        env = {**os.environ, "PATH": f"{self.tmp / 'bin'}:{os.environ['PATH']}", "STUB_DIR": str(self.tmp),
               "HOME": str(self.tmp)}
        subprocess.run(["bash", *args], check=True, env=env, capture_output=True, text=True)

    def test_an_old_world_readable_file_ends_up_mode_600(self):
        self.out.write_text("old\n")
        self.out.chmod(0o644)
        self.run_script({"upload": "pw"})
        self.assertEqual(0o600, stat.S_IMODE(self.out.stat().st_mode))
        self.assertNotIn("old", self.out.read_text())

    @unittest.skipUnless(shutil.which("java"), "needs java to read the file as Gradle does")
    def test_java_properties_reads_every_value_back(self):
        upload, dist = "a\\b\\\\c=d:e #f \\u0041 trail\\", " pässwörd 密码 😀"
        self.run_script({"upload": upload, "dist": dist})
        (self.tmp / "Read.java").write_text(READER)
        got = subprocess.run(["java", str(self.tmp / "Read.java"), str(self.out), *KEYS],
                             check=True, capture_output=True, text=True).stdout.split()
        want = [str(self.keystore), upload, "upload", upload, str(self.keystore), dist, "dist", dist]
        self.assertEqual([v.encode("utf-16-be").hex() for v in want], got)


if __name__ == "__main__":
    unittest.main()
