#!/bin/bash
# Compiles every Android part (the phone helper, GBOS Cast and the apps that go into the image) and checks their
# manifests and resources. Nothing is packed or signed, so it needs no key and no Googlebook image: only a JDK, curl
# and unzip. The two tools it downloads are the ones the installer uses, checked against sources.lock.
# Usage: tools/check-java.sh [DOWNLOAD_DIR]      (default: ~/.cache/gbos-check; about 200 MB)
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
DL="${1:-${XDG_CACHE_HOME:-$HOME/.cache}/gbos-check}"; mkdir -p "$DL"
T="$(mktemp -d "${TMPDIR:-/var/tmp}/javacheck.XXXXXX")"; trap 'rm -r "$T"' EXIT

fetch() {   # fetch NAME: the pinned file's path, downloaded if it is not there yet
    local url sum f
    IFS='|' read -r _ url _ sum _ < <(grep "^$1 " "$ROOT/sources.lock" | tr -d ' ')
    f="$DL/${url##*/}"
    [ -f "$f" ] || { curl -fsSL --retry 3 -o "$f.part" "$url"; mv "$f.part" "$f"; }
    echo "$sum  $f" | sha256sum -c --quiet >&2 || { echo "$f is not the pinned file; delete it and try again" >&2; return 1; }
    echo "$f"
}
ANDROID="$(fetch tool_android_all)"
unzip -q -o "$(fetch tool_aapt2)" aapt2 -d "$T"

REL=$(javac -version 2>&1 | awk '{split($2,v,"."); print (v[1]>21 ? 21 : v[1])}')      # as in the build scripts
fail=0
for app in "$ROOT"/android/*/; do
    name=$(basename "$app"); out="$T/$name"; mkdir -p "$out/gen" "$out/classes"; n=0
    more=""     # gb_helpers hosts three of the others in one process and is built together with them
    [ "$name" != gb_helpers ] || more="$ROOT/android/waydroid_platform $ROOT/android/continuity_bridge $ROOT/android/ethcfg_app"
    if {
        # android-all holds the framework's resources too, so it can stand in for the image's framework-res.apk.
        if [ -f "$app/AndroidManifest.xml" ]; then
            if [ -d "$app/res" ]; then "$T/aapt2" compile --dir "$app/res" -o "$out/res.zip"; fi &&
            "$T/aapt2" link -o "$out/app.apk" -I "$ANDROID" --manifest "$app/AndroidManifest.xml" --java "$out/gen" \
                --min-sdk-version 34 --target-sdk-version 35 --auto-add-overlay $([ ! -f "$out/res.zip" ] || echo -R "$out/res.zip")
        fi &&
        find "$app" $more "$out/gen" -name '*.java' -not -path '*/build/*' -not -path '*/signer/*' > "$out/files" &&
        n=$(wc -l < "$out/files") &&
        { [ "$n" = 0 ] || javac --release "$REL" -nowarn -cp "$ANDROID" -d "$out/classes" "@$out/files"; }
    } > "$out/log" 2>&1; then echo "ok    $name ($n Java files)"
    else fail=1; echo "FAIL  $name"; sed "s|$ROOT/||" "$out/log"; fi
done
[ $fail = 0 ] && echo "all passed" || echo "FAILED"
exit $fail
