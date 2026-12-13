# Workflows

All workflows run on GitHub-hosted `ubuntu-latest` runners and use the composite action
[`.github/actions/android-env`](../../.github/actions/android-env/action.yml) for JDK 17, Go (from
`tunnel/tools/libwg-go/go.mod`), Gradle, the Android SDK, python3 and a container memory check.

| Workflow | Trigger | Permissions | Secrets | Purpose |
|---|---|---|---|---|
| `ci.yml` | pull request (including forks), push to `main`, manual | `contents: read` | none | Unit tests, debug APK, release tooling tests, SBOM dry run; Go static checks; workflow lint and security audit; dependency review (pull requests) |
| `codeql.yml` | pull request, push to `main`, weekly (Tuesday 10:15 UTC), manual | `security-events: write`, `actions: read`, `contents: read` (job level) | none | CodeQL code scanning: GitHub Actions, C/C++, Go, Java/Kotlin, Python |
| `prepare-release.yml` | manual (on `main`) | `contents: write`, `pull-requests: write`, `actions: write` (job level) | none | Bump version + changelog, open the `release/vX.Y.Z` pull request, start CI and CodeQL on it |
| `tag-release.yml` | push to `main` that changes `gradle.properties`, manual | `contents: write`, `actions: write` (job level) | none | Tag a new, untagged version `vX.Y.Z` and start `release.yml` on the tag |
| `release.yml` | push of a `v*` tag; manual (started by `tag-release.yml`, only on `v*` tags) | `contents: write`, `id-token: write`, `attestations: write` (job level) | signing keys, optional checksum key | Signed APKs + AAB, checksums, SBOM, provenance, `release.json`, draft release |
| `build.yml` | manual | `contents: read` | none | Unsigned validation builds of the branch or tag it is started on, optional lint |
| `emulator.yml` | manual | `contents: read` | none | Instrumented smoke tests on emulators (API 21, 23, 24, 26, 29, 34) |
| `play-publish.yml` | manual, only if `PLAY_PUBLISHING_ENABLED=true` | `contents: read` | Play service account | Upload a released AAB to Google Play (dry run by default) |

## ci.yml

Runs `scripts/ci/test_release_tool.py` and `scripts/ci/test_play_publish.py`, then
`:tunnel:testDebugUnitTest :ui:testDebugUnitTest :ui:assembleDebug :ui:writeReleaseDependencies`, then generates and
validates an SBOM with the debug APK as a stand-in artifact, so the release SBOM path is exercised
on every pull request, including pull requests from forks (they run on a fresh GitHub-hosted VM
without secrets and with a read-only token). Only `main` writes the Gradle cache.

Three more jobs run in parallel with it. Their names, together with the one above, are the
required checks for `main` ([branch-protection.md](branch-protection.md)):

| Job (check name) | Runs | What it does |
|---|---|---|
| `build` (`Unit tests & debug build`) | always | As described above |
| `go` (`Go checks (libwg-go)`) | always | `scripts/ci/go-checks.sh` with the Go release pinned in `tunnel/tools/libwg-go/Makefile`: gofmt, `go mod verify`, `go mod tidy -diff`, `go vet`, staticcheck, `go test -race` (once the library has tests) and govulncheck. cgo is type-checked on the host with the JDK's `jni.h` and a stand-in `android/log.h`; the Android build itself stays in `build`. |
| `workflow-lint` (`Workflow lint`) | always | actionlint (shellcheck on `run:` blocks at warning level, SC2174 excluded), shellcheck on `scripts/ci/*.sh`, and zizmor `--offline --min-severity medium` on `.github/` |
| `dependency-review` (`Dependency review`) | pull requests | `actions/dependency-review-action`: fails when the pull request adds a Go module or GitHub Action with a known vulnerability of moderate severity or higher. Gradle dependencies are not in the dependency graph (see branch-protection.md, "Not covered by CI yet"). Needs the dependency graph turned on in the repository settings; without it the job fails with "Forbidden". |

The tools are pinned by version in the workflow (`ACTIONLINT_VERSION`, `ZIZMOR_VERSION`) and in
`scripts/ci/go-checks.sh` (`STATICCHECK_VERSION`, `GOVULNCHECK_VERSION`); update them in their own
pull request.

## codeql.yml

One job per language; results go to Security → Code scanning. Java/Kotlin uses `build-mode:
manual`: it checks out the submodules, sets up the same environment as CI (`android-env`) and runs
`:ui:assembleDebug` without the Gradle build cache or daemon, so CodeQL sees every compiled file.
CodeQL's `autobuild` does not work here: it checks out without submodules and the native CMake step
fails ("No SOURCES given to target: libwg-quick.so"). C/C++ is analysed without the upstream
submodules (`build-mode: none`), Go with `autobuild`, Actions and Python without a build.

## prepare-release.yml and tag-release.yml

The automated release ([release-process.md](release-process.md#automated-release-recommended)).
`prepare-release.yml` runs `release_tool.py prepare` (version bump, versionCode above every tag,
`[Unreleased]` → `## [X.Y.Z]`, then the same `check-version` as `release.yml`), pushes
`release/vX.Y.Z` and opens a pull request with the release notes. `tag-release.yml` runs
`release_tool.py pending-release` on every push to `main` that touches `gradle.properties`; when the
version has no tag yet it runs `check-version`, creates the tag on that commit through the API and
starts `release.yml` with `workflow_dispatch` on the tag. Otherwise it does nothing.

Both use `GITHUB_TOKEN`, so nothing they push or open starts a workflow by itself (GitHub's rule
against recursive runs). They start CI and CodeQL (on the release branch) and `release.yml` (on the
tag) with `workflow_dispatch`, which that rule allows. Neither workflow can read secrets; the
signing keys stay in `release.yml`'s `github-release` environment.

## release.yml

See [release-process.md](release-process.md) for the steps and [architecture.md](architecture.md)
for the reasoning. Fails without publishing when the tag, version, changelog, outputs, signatures or
certificate fingerprints do not check out, or when signing secrets are missing. The build
provenance step is allowed to fail (artifact attestations need a public repository or GitHub
Enterprise Cloud); `release.json` and the release notes record whether it succeeded.

Besides a pushed `v*` tag it accepts `workflow_dispatch`, which `tag-release.yml` uses on the tag
it creates. The job only runs when the ref is a `v*` tag, so a dispatch on a branch does nothing.

## build.yml

Inputs: `target` (`release_unsigned` or `debug_apk`) and `lint`. It builds the branch or tag picked
in **Use workflow from** (`gh workflow run build.yml --ref <branch>`); there is no separate `ref`
input. A run's cache scope is the ref it was started on, and any step of a run can reach the cache
token, so a run started on `main` that built another branch would let that branch's code write
`main`'s caches, which `release.yml` restores before it signs (CodeQL
`actions/cache-poisoning/poisonable-step`). Started on a branch, the run can only write that
branch's caches. It also only reads the Gradle cache and turns setup-go's cache off
(`go-cache: "false"`; setup-go has no read-only mode).

Release outputs are renamed
`routevpn-<version>-<abi>-UNSIGNED.apk` / `routevpn-<version>-release-UNSIGNED.aab` and kept for
7 days. It previously produced a signed AAB from any ref; that path moved to `release.yml` so that
signing secrets are used only for version tags.

## emulator.yml

Inputs: `api-levels` (a JSON array) and `mode` (`tests`, `screenshots` or `both`). `screenshots` runs
`scripts/ci/emulator-run.sh`, which installs the debug APK (built against the in-app mock API),
starts it from the launcher and saves a real screenshot of the login screen, plus `device.txt`
(API level, model, screen size), as the artifact `screenshots-api-<N>`. (The classic tunnel list,
add-tunnel sheet and QR scanner screenshots went with those screens.) `tests` runs the
instrumented `SmokeTest`. Jobs run one at
a time (`max-parallel: 1`, `concurrency`), make `/dev/kvm` accessible to the runner user with a udev rule, and install the
emulator's X11/GL libraries with `apt-get`. Before the
emulator starts they delete the system images of other API levels and fail early when less than
6 GiB of disk is free; the AVD is removed afterwards.

## play-publish.yml

Inputs: `tag`, `track` (`internal`, `alpha`, `beta`, `production`), `status` (`draft`,
`completed`), `dry-run` (default `true`). See [google-play.md](google-play.md).

## Scripts

| Script | Used by | Purpose |
|---|---|---|
| `scripts/ci/release_tool.py` | release, ci | `check-version`, `changelog`, `sbom`, `validate-sbom`, `release-json` |
| `scripts/ci/play_publish.py` | play-publish | Download/verify the release AAB; upload it to Google Play |
| `scripts/ci/test_*.py` | ci | Unit tests (`python3 scripts/ci/test_release_tool.py`) |
| `scripts/ci/go-checks.sh` | ci | Static checks of `tunnel/tools/libwg-go`; runs locally the same way (Linux, JDK, C compiler) |

The Gradle task `:ui:writeReleaseDependencies` (in `ui/build.gradle.kts`) writes the resolved
release dependencies to `ui/build/sbom/release-dependencies.txt`.
