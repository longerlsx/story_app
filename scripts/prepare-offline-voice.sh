#!/usr/bin/env bash
set -euo pipefail
# Prepare only the selected Ayato voice. Run separately from Gradle.
# Historical audition caches are not packaged. Publish assets only after validation.
ALLOW_DOWNLOAD=yes
case "${1:-}" in
  "") ;;
  --offline) ALLOW_DOWNLOAD=no ;;
  --help|-h) echo "Usage: scripts/prepare-offline-voice.sh [--offline]"; exit 0 ;;
  *) echo "Unknown option: $1" >&2; exit 2 ;;
esac
[[ $# -le 1 ]] || exit 2
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
CACHE="$ROOT/.local-tts/tools/ayato-resources"
NATIVE="$ROOT/.local-tts/ayato/native"
TARGET_ASSETS="$ROOT/.local-tts/ayato/assets/ayato-guetlzy-v1"
mkdir -p "$ROOT/.local-tts/ayato/assets"
ASSETS="$(mktemp -d "$ROOT/.local-tts/ayato/.prepared-XXXXXX")"
trap 'rm -rf "$ASSETS"' EXIT
MODEL="$ROOT/.local-tts/audition-models/guetlzy-mnn-20261113"
APK="$ROOT/.local-tts/audition-models/bert-vits2-mnn-20261112/Voine-v2.0.0-original.apk"
PYTHON="$ROOT/.local-tts/tools/bv2-audition-py310/bin/python"
mkdir -p "$CACHE" "$ASSETS" "$NATIVE/include" "$NATIVE/arm64-v8a" "$NATIVE/cppjieba/deps/limonp"
fetch() {
  if [[ ! -f "$CACHE/$1" ]]; then
    [[ "$ALLOW_DOWNLOAD" == yes ]] || { echo "Missing offline dependency: $CACHE/$1" >&2; exit 1; }
    curl -fL --retry 2 "$2" -o "$CACHE/$1.part"
    mv "$CACHE/$1.part" "$CACHE/$1"
  fi
}
fetch mnn.tar.gz https://codeload.github.com/alibaba/MNN/tar.gz/8d9f6131ac3ea61cde7e1d0edab52f56c7420926
fetch jieba.tar.gz https://codeload.github.com/yanyiwu/cppjieba/tar.gz/340de007f96d2a476fa1b2b525c2b1e4fea4b4a7
fetch limonp.tar.gz https://codeload.github.com/yanyiwu/limonp/tar.gz/5c82a3f17e4e0adc6a5decfe245054b0ed533d1a
fetch voine-v2.tar.gz https://codeload.github.com/Voine/Bert-VITS2-MNN/tar.gz/refs/tags/v2.0.0
for archive in mnn jieba limonp voine-v2; do tar -xzf "$CACHE/$archive.tar.gz" -C "$CACHE"; done
cp -R "$CACHE/MNN-8d9f6131ac3ea61cde7e1d0edab52f56c7420926/include/MNN" "$NATIVE/include/"
cp -R "$CACHE/cppjieba-340de007f96d2a476fa1b2b525c2b1e4fea4b4a7/include" "$NATIVE/cppjieba/"
cp -R "$CACHE/limonp-5c82a3f17e4e0adc6a5decfe245054b0ed533d1a/include" "$NATIVE/cppjieba/deps/limonp/"
python3 - "$ROOT" "$MODEL" "$APK" "$ASSETS" "$NATIVE" <<'PY'
import hashlib, shutil, sys, zipfile
from pathlib import Path
root, model, apk, assets, native = map(Path, sys.argv[1:])
def digest(path):
    sha=hashlib.sha256()
    with path.open('rb') as f:
        for block in iter(lambda:f.read(1024*1024),b''): sha.update(block)
    return sha.hexdigest()
def check(path, expected):
    if not path.is_file():
        raise SystemExit(f'Missing verified voice dependency: {path}. See docs/knowledge/offline-voice-dependencies.md')
    if digest(path) != expected:
        raise SystemExit(f'Voice dependency checksum mismatch: {path}')
models = {
 'bert-distilled-voine.mnn':'756197286c18bdf78c30b1aede62b5fbf1608f7b5ae119fb24bd72374e5b987d',
 'enc.mnn':'4a2a995d402a782e949e50fafe0bc9c15aa5b8a6e7a5b322b3359f3d11434043',
 'duration.mnn':'ffe26a04788c627f8b0d5ec883f9bf63520a4811dd39a560ade58bc80e7e0285',
 'decode.mnn':'2711a8051d3a7ba93e4428ea09049525301193f3042f1d4bcfee44579f72e9e7',
}
for name, sha in models.items():
    check(model/name, sha)
    shutil.copyfile(model/name, assets/name)
check(apk, '22dd87d7b1562f9616d38c56e9a51840ccefb4244010d9eeb680d9c1342ce969')
with zipfile.ZipFile(apk) as z:
    for name, sha in {
      'libMNN.so':'8d3252ba52676c319b2c70a8d1389e22fa28f38a66baba051b755fb2f86c3dc9',
      'libMNN_Express.so':'6b2d23bf86afff235910778946e703ce1e8779eb909a5cb5b74c27d8693afc5f',
    }.items():
        path=native/'arm64-v8a'/name
        path.write_bytes(z.read('lib/arm64-v8a/'+name))
        check(path,sha)
PY
NOTICES="$ROOT/.local-tts/ayato/assets/voice-notices"
mkdir -p "$NOTICES"
cp "$CACHE/MNN-8d9f6131ac3ea61cde7e1d0edab52f56c7420926/LICENSE.txt" "$NOTICES/MNN-LICENSE.txt"
cp "$CACHE/cppjieba-340de007f96d2a476fa1b2b525c2b1e4fea4b4a7/LICENSE" "$NOTICES/cppjieba-LICENSE.txt"
cp "$CACHE/limonp-5c82a3f17e4e0adc6a5decfe245054b0ed533d1a/LICENSE" "$NOTICES/limonp-LICENSE.txt"
cp "$CACHE/Bert-VITS2-MNN-2.0.0/LICENSE" "$NOTICES/Voine-LICENSE.txt"
tar -xOf "$ROOT/.local-tts/tools/bv2-audition-resources/Bert-VITS2-f046571ad63592c0b424e40a429e34182ca41357.tar.gz" Bert-VITS2-f046571ad63592c0b424e40a429e34182ca41357/LICENSE > "$NOTICES/Bert-VITS2-LICENSE.txt"
# The reusable exporter fixes symbols/pinyin/tone resources to BV2 1.1.1.
"$PYTHON" "$ROOT/scripts/prepare_mnn_chinese_frontend.py" \
  --source-archive "$ROOT/.local-tts/tools/bv2-audition-resources/Bert-VITS2-f046571ad63592c0b424e40a429e34182ca41357.tar.gz" \
  --voine-source "$CACHE/Bert-VITS2-MNN-2.0.0" \
  --vocab "$ROOT/.local-tts/audition-models/guetlzy-bv2-20261112/chinese-roberta-wwm-ext-large/vocab.txt" \
  --output "$ASSETS/frontend"
python3 - "$ASSETS" <<'PY'
import hashlib, json, sys
from pathlib import Path
root=Path(sys.argv[1])
def digest(path):
    sha=hashlib.sha256()
    with path.open('rb') as f:
        for block in iter(lambda:f.read(1024*1024),b''): sha.update(block)
    return sha.hexdigest()
files=[{'name':p.relative_to(root).as_posix(),'size':p.stat().st_size,
        'sha256':digest(p)}
       for p in sorted(root.rglob('*')) if p.is_file() and p!=root/'manifest.json']
(root/'manifest.json').write_text(json.dumps({'voice':'神里绫人','sid':7,'sampleRate':44100,
 'runtime':'MNN 3.5 CPU 2 threads per inference; BERT/enc/duration High, decode Low','files':files},ensure_ascii=False,indent=2)+'\n')
print(f'Ayato ready: {len(files)} assets, {sum(f["size"] for f in files)/1024**2:.1f} MiB')
PY
# Keep the previous complete assets available if preparation fails above.
PREVIOUS="$ROOT/.local-tts/ayato/.previous-assets"
rm -rf "$PREVIOUS"
if [[ -d "$TARGET_ASSETS" ]]; then mv "$TARGET_ASSETS" "$PREVIOUS"; fi
if ! mv "$ASSETS" "$TARGET_ASSETS"; then
  if [[ -d "$PREVIOUS" ]]; then mv "$PREVIOUS" "$TARGET_ASSETS"; fi
  exit 1
fi
rm -rf "$PREVIOUS"
