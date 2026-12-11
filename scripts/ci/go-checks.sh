#!/usr/bin/env bash
# Static checks for the native tunnel library tunnel/tools/libwg-go (Go + cgo + JNI).
# Used by the "Go checks (libwg-go)" job in .github/workflows/ci.yml; run it locally the same way:
#
#   scripts/ci/go-checks.sh
#
# Needs Linux, Go >= 1.21 on PATH (it fetches the pinned toolchains itself), a C compiler (gcc or
# clang) and a JDK (for jni.h; found through JAVA_HOME or `java` on PATH). The library itself is
# built for Android by the NDK in the Gradle build; this script only analyses it on the host.
#
# What it runs, in this order (it stops at the first failing check):
#   gofmt, go mod verify, go mod tidy -diff, go vet, staticcheck, go test -race (when tests
#   exist) and govulncheck.
set -euo pipefail

# Versions of the analysis tools. Update them deliberately, in their own pull request.
STATICCHECK_VERSION="v0.8.2"   # staticcheck 2026.2.2
GOVULNCHECK_VERSION="v1.11.0"

# Findings in code inherited unchanged from upstream wireguard-android / amneziawg-android
# (api-android.go, init()): the SIGUSR2 stack-dump handler passes an unbuffered channel to
# signal.Notify (vet: sigchanyzer, staticcheck: SA1017) and loops with for { select {} }
# (staticcheck: S1000). They are excluded here so the check gates new code without editing the
# upstream file; see CODE_REVIEW.md ("Go: native tunnel library"). Remove an exclusion once the
# code it covers is fixed.
VET_FLAGS=(-sigchanyzer=false)
STATICCHECK_CHECKS="inherit,-SA1017,-S1000"

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
module_dir="${repo_root}/tunnel/tools/libwg-go"

fail() {
  if [[ -n "${GITHUB_ACTIONS:-}" ]]; then echo "::error::$*"; else echo "error: $*" >&2; fi
  exit 1
}
group_open=false
step() {
  if [[ -n "${GITHUB_ACTIONS:-}" ]]; then
    if [[ "${group_open}" == true ]]; then echo "::endgroup::"; fi
    echo "::group::$*"; group_open=true
  else
    echo "==> $*"
  fi
}

[[ "$(uname -s)" == Linux ]] || fail "go-checks.sh runs on Linux only (cgo analysis uses the host C compiler)"
command -v go >/dev/null || fail "go is not on PATH"

# Analyse with the same Go release that builds the shipped library (pinned in the Makefile), so
# vet, staticcheck and govulncheck (standard library vulnerabilities) see what ships.
go_version="$(sed -n 's/^GO_VERSION := //p' "${module_dir}/Makefile")"
[[ "${go_version}" =~ ^[0-9]+\.[0-9]+(\.[0-9]+)?$ ]] || fail "cannot read GO_VERSION from ${module_dir}/Makefile"
export GOTOOLCHAIN="go${go_version}"
export GOFLAGS="${GOFLAGS:-} -mod=readonly"

# cgo: api-android.go includes <android/log.h> and jni.c includes <jni.h>. Neither is on a Linux
# host without the NDK, so point cgo at a two-declaration stand-in for android/log.h and at the
# JDK's JNI headers. Only type checking uses them; nothing is linked.
java_home="${JAVA_HOME:-}"
if [[ -z "${java_home}" ]] && command -v java >/dev/null; then
  java_home="$(dirname "$(dirname "$(readlink -f "$(command -v java)")")")"
fi
[[ -f "${java_home}/include/jni.h" ]] || fail "jni.h not found: set JAVA_HOME to a JDK"

work_dir="$(mktemp -d)"
cleanup() {
  if [[ "${group_open}" == true ]]; then echo "::endgroup::"; fi
  rm -rf "${work_dir}"
}
trap cleanup EXIT
mkdir -p "${work_dir}/include/android"
cat > "${work_dir}/include/android/log.h" <<'EOF'
/* Host stand-in for the NDK's <android/log.h>; used only for static analysis. */
#include <stdarg.h>
typedef enum android_LogPriority {
  ANDROID_LOG_UNKNOWN = 0, ANDROID_LOG_DEFAULT, ANDROID_LOG_VERBOSE, ANDROID_LOG_DEBUG,
  ANDROID_LOG_INFO, ANDROID_LOG_WARN, ANDROID_LOG_ERROR, ANDROID_LOG_FATAL, ANDROID_LOG_SILENT
} android_LogPriority;
int __android_log_write(int prio, const char *tag, const char *text);
int __android_log_vprint(int prio, const char *tag, const char *fmt, va_list ap);
EOF
export CGO_ENABLED=1 GOOS=linux
export CGO_CFLAGS="-I${work_dir}/include -I${java_home}/include -I${java_home}/include/linux"

# The tools need a newer Go than the module; build them with automatic toolchain selection into
# a cache directory keyed by version.
tools_dir="${GO_CHECKS_TOOLS_DIR:-${XDG_CACHE_HOME:-${HOME}/.cache}/routevpn-go-checks}"
install_tool() { # <package> <version>
  local name bin
  name="$(basename "$1")"
  bin="${tools_dir}/${name}-$2"
  if [[ ! -x "${bin}/${name}" ]]; then
    GOTOOLCHAIN=auto GOFLAGS='' GOBIN="${bin}" go install "$1@$2" >&2
  fi
  echo "${bin}/${name}"
}

cd "${module_dir}"
step "Go toolchain"
go version

step "gofmt"
unformatted="$("$(go env GOROOT)/bin/gofmt" -l .)"
[[ -z "${unformatted}" ]] || fail "files need gofmt (run: gofmt -w tunnel/tools/libwg-go): ${unformatted//$'\n'/ }"
echo "ok"

step "go mod verify"
go mod verify

step "go mod tidy -diff"
go mod tidy -diff || fail "go.mod/go.sum are not tidy (run: go mod tidy in tunnel/tools/libwg-go)"
echo "ok"

step "go vet"
go vet "${VET_FLAGS[@]}" ./...
echo "ok"

step "staticcheck ${STATICCHECK_VERSION}"
staticcheck="$(install_tool honnef.co/go/tools/cmd/staticcheck "${STATICCHECK_VERSION}")"
"${staticcheck}" -checks "${STATICCHECK_CHECKS}" ./...
echo "ok"

step "go test -race"
if [[ -n "$(find . -name '*_test.go' -print -quit)" ]]; then
  go test -race -count=1 ./...
else
  echo "no Go tests in tunnel/tools/libwg-go; skipped (add *_test.go files and they run here with -race)"
fi

step "govulncheck ${GOVULNCHECK_VERSION}"
govulncheck="$(install_tool golang.org/x/vuln/cmd/govulncheck "${GOVULNCHECK_VERSION}")"
"${govulncheck}" ./...
