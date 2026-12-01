#!/usr/bin/env bash
# Writes keystore.properties (gitignored) from a KeePassXC entry, so the
# keystore password never sits in shell history or a dotfile you might sync.
#
# Usage:
#   scripts/make-keystore-properties.sh <db.kdbx> <entry-name> [keystore.jks] \
#       [dist-entry-name] [dist-keystore.jks]
#
# Example (upload key only):
#   scripts/make-keystore-properties.sh ~/Passwords.kdbx marmalade-upload \
#       ~/secure/marmalade-upload.jks
#
# Example (with the dist quartet — a real distribution build needs it too;
# decided 2026-08-09 the dist key IS the upload key, so both quartets point
# at the same keystore, see docs/release/CI-SIGNING.md):
#   scripts/make-keystore-properties.sh ~/Passwords.kdbx marmalade-upload \
#       ~/secure/marmalade-upload.jks marmalade-upload ~/secure/marmalade-upload.jks
#
# The KeePassXC entry's Password field must hold the keystore password
# (the same password is used for the store and the key — that's how
# keytool's default PKCS12 format works). The entry name doubles as the
# key alias unless the entry has a custom attribute "keyAlias".
#
# See docs/release/SIGNING.md for the one-time keystore generation steps.

set -euo pipefail

DB=${1:?usage: $0 <keepassxc-db.kdbx> <entry-name> [keystore.jks]}
ENTRY=${2:?usage: $0 <keepassxc-db.kdbx> <entry-name> [keystore.jks]}
KEYSTORE=${3:-$HOME/secure/marmalade-upload.jks}

REPO_ROOT=$(cd "$(dirname "$0")/.." && pwd)
OUT="$REPO_ROOT/keystore.properties"

if ! command -v keepassxc-cli >/dev/null 2>&1; then
    echo "keepassxc-cli not found. It ships with KeePassXC — on Debian/Ubuntu" >&2
    echo "it's part of the 'keepassxc' package; flatpak users can use" >&2
    echo "  flatpak run --command=keepassxc-cli org.keepassxc.KeePassXC ..." >&2
    exit 1
fi

if [ ! -f "$KEYSTORE" ]; then
    echo "Keystore not found at $KEYSTORE — generate it first (docs/release/SIGNING.md)." >&2
    exit 1
fi

PASSWORD=$(keepassxc-cli show -s -a Password "$DB" "$ENTRY")
ALIAS=$(keepassxc-cli show -a keyAlias "$DB" "$ENTRY" 2>/dev/null || echo "$ENTRY")

# A value in java.util.Properties' format: Gradle reads the file with
# load(InputStream), which decodes ISO-8859-1, so anything past ASCII goes in
# as \uXXXX (UTF-16, as Java counts); a backslash is an escape there, and
# leading whitespace is dropped.
prop() {
    local LC_ALL=C.UTF-8 v=${1//\\/\\\\} out="" c n i
    case $v in [[:space:]]*) v="\\$v" ;; esac
    for ((i = 0; i < ${#v}; i++)); do
        c=${v:i:1}
        printf -v n '%d' "'$c"
        if ((n < 128)); then
            out+=$c
        elif ((n < 0x10000)); then
            printf -v c '\\u%04x' "$n"; out+=$c
        else
            ((n -= 0x10000))
            printf -v c '\\u%04x\\u%04x' $((0xD800 + (n >> 10))) $((0xDC00 + (n & 0x3FF))); out+=$c
        fi
    done
    printf '%s' "$out"
}

# umask only applies to a new file: remove an old (perhaps 0644) one first.
umask 077
rm -f "$OUT"
cat > "$OUT" <<EOF
storeFile=$(prop "$KEYSTORE")
storePassword=$(prop "$PASSWORD")
keyAlias=$(prop "$ALIAS")
keyPassword=$(prop "$PASSWORD")
EOF

# Optional second quartet: the distribution key that signs the fdroid
# flavor (permanent F-Droid/GitHub identity — currently the same keystore
# as the upload key).
if [ $# -ge 4 ]; then
    DIST_ENTRY=$4
    DIST_KEYSTORE=${5:-$HOME/secure/marmalade-upload.jks}
    if [ ! -f "$DIST_KEYSTORE" ]; then
        echo "Dist keystore not found at $DIST_KEYSTORE — generate it first (docs/release/CI-SIGNING.md)." >&2
        exit 1
    fi
    DIST_PASSWORD=$(keepassxc-cli show -s -a Password "$DB" "$DIST_ENTRY")
    DIST_ALIAS=$(keepassxc-cli show -a keyAlias "$DB" "$DIST_ENTRY" 2>/dev/null || echo "$DIST_ENTRY")
    cat >> "$OUT" <<EOF
distStoreFile=$(prop "$DIST_KEYSTORE")
distStorePassword=$(prop "$DIST_PASSWORD")
distKeyAlias=$(prop "$DIST_ALIAS")
distKeyPassword=$(prop "$DIST_PASSWORD")
EOF
fi

echo "Wrote $OUT (mode 600). It is gitignored — never commit it."
echo "Build a signed release with: ./gradlew :app:bundleRelease"
