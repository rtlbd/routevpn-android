#!/usr/bin/env bash
# Regenerates the country flags of the location list:
#   ui/src/main/res/drawable/flag_<code>.xml   one vector drawable per country
#   ui/src/main/java/org/amnezia/awg/ui/CountryFlags.kt   code -> drawable table
#
#   scripts/flags/generate-flags.sh
#
# Source: circle-flags (MIT, https://github.com/HatScripts/circle-flags), at the version and
# checksum pinned below. Converter: svg2vectordrawable (MIT, npm), run once here, never shipped.
# Needs Node.js with npm, Python 3 and network access to registry.npmjs.org.
#
# What flags.py does to each SVG and checks afterwards is described in scripts/flags/README.md.
# Review the diff (and the contact sheet the README describes) before committing new flags.
set -euo pipefail

CIRCLE_FLAGS_VERSION="2.8.3"
CIRCLE_FLAGS_SHA512="62gm4tY7evXzNdLP+nFOzxEtCagbY4nSnrPNn/yOWFAvApvOWCAvyqL+NeLN+nfhGOGc4L+oSgEheqM3XE5w7g=="
SVG2VD_VERSION="2.9.1"

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
work="$(mktemp -d)"
trap 'rm -rf "${work}"' EXIT

mkdir -p "${work}/pkg" "${work}/tool" "${work}/src"
(cd "${work}/pkg" && npm pack --silent "circle-flags@${CIRCLE_FLAGS_VERSION}" >/dev/null)
tarball="${work}/pkg/circle-flags-${CIRCLE_FLAGS_VERSION}.tgz"
actual="$(openssl dgst -sha512 -binary "${tarball}" | openssl base64 -A)"
if [[ "${actual}" != "${CIRCLE_FLAGS_SHA512}" ]]; then
  echo "circle-flags ${CIRCLE_FLAGS_VERSION}: checksum mismatch" >&2
  exit 1
fi
tar -xzf "${tarball}" -C "${work}/src"

(cd "${work}/tool" && npm init -y >/dev/null && npm install --silent --ignore-scripts --no-audit --no-fund \
  "svg2vectordrawable@${SVG2VD_VERSION}")

python3 -I "${repo_root}/scripts/flags/flags.py" \
  --flags "${work}/src/package/flags" \
  --converter "${work}/tool/node_modules/.bin/s2v" \
  --work "${work}/svg" \
  --drawables "${repo_root}/ui/src/main/res/drawable" \
  --kotlin "${repo_root}/ui/src/main/java/org/amnezia/awg/ui/CountryFlags.kt"
