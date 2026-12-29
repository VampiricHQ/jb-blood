#!/usr/bin/env bash
# Build a private, version-matched copy of the Blood checker with type table export.
set -euo pipefail
cd "$(dirname "$0")/.."
root=$PWD/build
source_dir=$root/blood-src
out=$root/native
revision=41b020de0f8213cccfbd1d538d937ca0eb4b9c1a
mkdir -p "$root"
stamp=$(sha256sum native/{build.sh,prepare.py,insight.blood} | sha256sum)
if [[ -x "$out/blood-insight" && -d "$out/std-store/k2-std" && -e "$out/build-id" && $(cat "$out/build-id") == "$stamp" ]]; then
    exit 0
fi
compiler=${BLOOD_EXECUTABLE:-blood}
[[ $("$compiler" -V) == 'blood 0.0.24 (store vintage #e480e909)' ]] || {
    echo "Building the native helper requires Blood 0.0.24." >&2
    exit 1
}
if [[ ! -d "$source_dir" ]]; then
    git clone --depth 1 --quiet --branch v0.0.24 https://github.com/anomalyco/blood.git "$source_dir"
fi
[[ $(git -C "$source_dir" rev-parse HEAD) == "$revision" ]] || {
    echo "Expected the Blood 0.0.24 source at $revision." >&2
    exit 1
}
python3 native/prepare.py "$source_dir"
export BLOOD_DAEMON=0 BLOOD_OFFLINE=1 BLOOD_CACHE_DIR=$root/compiler-cache
unset BLOOD_STD_STORE BLOOD_DB
stage=$(mktemp -d "$root/insight-build-XXXXXXXX")
trap 'rm -rf "$stage"' EXIT
(
    cd "$source_dir"
    "$compiler" build --release --opt 2 --db "$root/compiler-store" blood.drive.main -o "$stage/blood-insight"
    mkdir "$stage/std-store"
    "$stage/blood-insight" build --std-store "$stage/std-store"
)
cp "$source_dir"/{LICENSE,THIRD-PARTY-NOTICES.md,UNICODE-LICENSE.txt} "$stage/"
printf '%s\n' "$stamp" > "$stage/build-id"
rm -rf "$out"
mv "$stage" "$out"
