#!/usr/bin/env bash
# Build the Mandarin VITS voice pack zh-chaowen-medium.tar.gz (#173).
#
#   scripts/vits-pack-zh/build_pack.sh <work dir>
#
# Downloads chaowen at the pinned revision (sha256-checked), builds
# pinyin-zh.txt, and packs model.onnx, model.onnx.json, MODEL_CARD,
# PROVENANCE.md and pinyin-zh.txt under zh-chaowen-medium/. The tarball is
# byte-reproducible (sorted names, fixed mtime and owner, gzip -n), so its
# sha256 can be checked against VoicePackCatalog. Building is local only:
# uploading to the engines release needs Max's yes.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
work=$(mkdir -p "${1:?work dir}" && cd "$1" && pwd)
id=zh-chaowen-medium
rev=cf910fb59f1d79ab3b625a63993a108751c6c25d
base="https://huggingface.co/rhasspy/piper-voices/resolve/$rev/zh/zh_CN/chaowen/medium"
onnx_sha=83a5268616ad0aa2d3e2b67158824b5e23b24e0973473ce28859c059457b824e
json_sha=$(cat "$here/model.onnx.json.sha256")

dl() { [ -s "$work/$2" ] || curl -sSfL -A marmalade-research-bot -o "$work/$2" "$base/$1"; }
dl zh_CN-chaowen-medium.onnx model.onnx
dl zh_CN-chaowen-medium.onnx.json model.onnx.json
dl MODEL_CARD MODEL_CARD
echo "$onnx_sha  $work/model.onnx" | sha256sum -c --quiet
echo "$json_sha  $work/model.onnx.json" | sha256sum -c --quiet

stage="$work/stage/$id"
rm -rf "$work/stage" && mkdir -p "$stage"
cp "$work/model.onnx" "$work/model.onnx.json" "$work/MODEL_CARD" "$stage/"
cp "$here/PROVENANCE.md" "$stage/"
python3 "$here/build_pinyin_dict.py" "$stage/pinyin-zh.txt" --cache "$work/cache"

tar -C "$work/stage" --sort=name --mtime=@0 --owner=0 --group=0 --numeric-owner -cf - "$id" \
  | gzip -n -9 > "$work/$id.tar.gz"
sha=$(sha256sum "$work/$id.tar.gz" | cut -d' ' -f1)
size=$(stat -c %s "$work/$id.tar.gz")
installed=$(find "$stage" -type f -exec stat -c %s {} + | awk '{s+=$1} END {print s}')
echo "$id  sha256=$sha  sizeBytes=$size  installedBytes=$installed"
