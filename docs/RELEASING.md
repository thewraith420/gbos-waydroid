# Cutting a release (maintainers)

Nothing here uploads anything by itself.

1. **Clean tree.** `tools/scrub.sh` must pass. It fails on keys, tokens, personal paths, third-party binaries and
   anything over 5 MiB. Add your own identifiers, one regex per line, to `~/.config/gbos-scrub-extra`.
2. **Build the artifacts.**
   ```sh
   tools/make-release.sh --out ~/gbos-dist --shim /path/to/the/tested/vulkan.hybrid64.so --write-lock
   ```
   It re-runs the scrub, builds `input-bridge`, `vpd-stub`, `libgb-sf-waydroid.so`, `libgb-hwc-waydroid.so`,
   `libnative_bridge_vdso.so`, and the Vulkan shim with the pinned NDK (r27c, checked by
   revision), copies in the tested shim if you pass one, writes `SHA256SUMS`, builds a deterministic source archive
   of the files git tracks (stage new files with `git add` first; untracked files are left out), and
   with `--write-lock` rewrites [`prebuilt.sha256`](../prebuilt.sha256).
3. **Commit `prebuilt.sha256` with the release**, so a checkout names exactly the assets it expects.
4. **Publish** with the commands the script prints (`git tag`, `gh release create ...`).
5. **Check from the outside.** On a clean directory:
   `installer/gbos-install.py fetch-prebuilt --url <release URL> --dest D` must verify, and
   `installer/gbos-install.py prepare ... --ndk auto` must say each binary "matches the published checksum".

Why it is safe to trust a downloaded prebuilt: the expected checksums live in the repository, not next to the
download, and the Android binaries are reproducible. Rebuilding gives identical bytes. The shim is the exception: the tested
binary was linked with host `gcc`, so only the download can be checked against `prebuilt.sha256`, not rebuilt.

`VERSION` holds the release name. Bump it first.

## Checks

GitHub runs these on every push to `main` and on every pull request ([checks.yml](../.github/workflows/checks.yml)), the
tests on both Debian 13 and Ubuntu 26.04. To run them yourself:

| Command | What it checks |
|---|---|
| `tools/scrub.sh` | nothing private or third-party in the tree; on your own PC it also uses your `~/.config/gbos-scrub-extra`, which GitHub does not have, so still run it before you commit |
| `tools/check-syntax.py` | every shell, Python, JavaScript, XML and JSON file parses |
| `tools/check-java.sh` | the phone helper, GBOS Cast and the image's apps compile (downloads about 200 MB the first time) |
| `tools/test-host-services.py` | how the Phone Hub services handle failures |
| `tools/test-helper-pace.sh` | when GBOS Cast asks a PC to start the phone helper again |
| `host/phonehub/gb-offstage-viewer.py --self-test` | the phone window's video, pointer and key handling |
| `tools/test-addons-plan.sh`, `tools/test-camera-setting.sh`, `tools/test-input-bridge-parse.sh`, `tools/test-zygote-stub.py` | the installer's add-on choices and its camera setting, the display size parser, the zygote stub (build it first) |

They need no phone and no Googlebook image, so they say nothing about video on a real graphics chip, the phone link
itself or GBOS starting up: try those on a real PC before a release.
