---
name: routevpn-build-release
description: Build, signing and CI/CD for RouteVPN - Gradle commands and variants, NDK/Go native build, R8, APK/AAB outputs and 16 KB alignment, signing keys and GitHub secrets, release/tag process, GitHub Actions workflows (ci, codeql, build, emulator, release, play-publish), action pinning and least-privilege rules. Use when changing Gradle files, dependencies, workflows, versioning, signing or release steps, or when a CI check fails.
---

# Build, signing and CI/CD (RouteVPN)

The authoritative docs are in `docs/ci-cd/` — read the relevant file before changing anything:
`build-process.md`, `workflows.md`, `signing.md`, `release-process.md`, `github-release.md`,
`google-play.md`, `secrets-and-permissions.md`, `branch-protection.md`, `troubleshooting.md`.
This skill is the short version plus the rules.

## Build

```sh
git submodule update --init --recursive        # amneziawg-tools, elf-cleaner (native build fails without them)
./gradlew :tunnel:testDebugUnitTest :ui:testDebugUnitTest
./gradlew :ui:assembleDebug                    # io.routedns.awg.debug
./gradlew :ui:bundleGoogleplay                 # unsigned AAB for Google Play, all ABIs
./gradlew -PamneziawgSplitAbi=true :ui:assembleRelease   # per-ABI + universal unsigned APKs
./gradlew :ui:lintRelease
```

Low-memory machines/CI: `--no-daemon --max-workers=2 -Dorg.gradle.parallel=false`.
JDK 17. The native build downloads the NDK, CMake and the pinned Go toolchain (SHA-256 checked).

- Variants: `debug`, `release` (R8 + resource shrinking, unsigned), `googleplay` (`initWith(release)` plus
  `BuildConfig.GOOGLE_PLAY`, used only by `appinfo/GooglePlayRule`; the AAB is built from it, the APKs from `release`).
- ABIs: `arm64-v8a`, `armeabi-v7a`, `x86`, `x86_64`; native libs 16 KB aligned. Keep both when
  touching CMake/linker flags or packaging.
- Versions: see `build-process.md` §Versions; the release workflow derives the version from the tag.
- R8: keep rules in `ui/proguard-android-optimize.txt` (JNI `native` methods must stay kept). Use the
  vendored `r8-analyzer` skill for keep-rule questions.
- AGP is 8.13; for the AGP 9 move use the vendored `agp-9-upgrade` skill in a dedicated PR.
- `routevpnApiBaseUrl` (`gradle.properties`) must be set for release builds: the app has no
  screens without the RouteVPN API (the classic tunnel list is gone), so an API-less release only
  shows an error. Debug builds with `-ProutevpnApiBaseUrl=` use the in-app mock (emulator workflow).
- `buildFeatures.dataBinding` + kapt stay on even when no layout uses data binding expressions:
  `TunnelManager`/`ObservableTunnel` extend `BaseObservable` and use the generated `BR` class.
- Languages: `androidResources.localeFilters` keeps English and Bengali only; resources for other
  locales (ours or from libraries) are not packaged.
- `emulator.yml` (`scripts/ci/emulator-run.sh`): `tests` runs `SmokeTest`; `screenshots` saves the
  login screen from the launcher only (the tunnel list, add-tunnel sheet and QR screenshots went
  with those screens).

## Signing

- Release key, optional Play upload key and checksum GPG key live **only** in GitHub secrets
  (`ANDROID_KEYSTORE_BASE64`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`,
  `ANDROID_KEY_PASSWORD`, `PLAY_UPLOAD_*`, `CHECKSUMS_GPG_*`). Never commit keystores,
  `keystore.properties`, `local.properties` with secrets, or print secrets in logs.
- Gradle builds are unsigned; `release.yml` signs with `apksigner`/`jarsigner`. Don't add a
  `signingConfigs` block that reads secrets in Gradle.
- `signing.md` warns the currently configured key is a test key that must be replaced before
  public distribution. Don't paper over this.

## Release

Automated: Actions → **Prepare release** (`prepare-release.yml`, runs `release_tool.py prepare`)
opens a `release/vX.Y.Z` pull request with the version bump and the `[Unreleased]` notes moved
into `## [X.Y.Z]`; merging it makes `tag-release.yml` (`release_tool.py pending-release`) tag the
merge commit and dispatch `release.yml` on the tag → build, sign, checksums, SBOM, provenance,
**draft** GitHub release. Manual tagging of `vX.Y.Z` on `main` still works. Never create releases
or tags in the GitHub UI. Upstream amneziawg-android tags `v1.1.0`…`v3.1.x` exist, so those
versions are taken. Every user-visible change adds a line under `## [Unreleased]`. Play upload is
the manual `play-publish.yml`, gated by `PLAY_PUBLISHING_ENABLED`. Details: `release-process.md`.

## Workflow rules (enforced by the `Workflow lint` check)

- Pin every third-party action to a full commit SHA with a `# vX` comment; update
  `secrets-and-permissions.md`'s pin table when you change one.
- `permissions: {}` or `contents: read` at workflow level; grant more per job only when needed.
- `actions/checkout` with `persist-credentials: false`.
- No `${{ github.event.* }}`/inputs interpolated directly into `run:`; pass through `env:`.
- No `pull_request_target`; no secrets in jobs that run fork code.
- Reuse `.github/actions/android-env` for JDK/SDK setup.
- Validate locally: `actionlint`, `shellcheck scripts/ci/*.sh`, `zizmor --offline --min-severity medium .github/`.

## Required checks

`Unit tests & debug build`, `Go checks (libwg-go)`, `Workflow lint`, `Dependency review`
(PRs), plus CodeQL (`codeql.yml`: actions, c-cpp, go, java-kotlin with a manual Gradle build, python).
Branch protection is configured in GitHub settings, not in files — see `branch-protection.md`.

## Dependencies

- Gradle: version catalog `gradle/libs.versions.toml` only; justify each new library (licence,
  size, minSdk, maintenance). Gradle deps are not in the GitHub dependency graph yet.
- Go: `tunnel/tools/libwg-go/go.mod`; run `scripts/ci/go-checks.sh` (includes govulncheck).
- Keep CI behaviour unchanged unless the task is about CI; document workflow changes in
  `docs/ci-cd/workflows.md` and `CHANGELOG.md`.
