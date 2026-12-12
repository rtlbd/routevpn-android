<!--
Thanks for the pull request. Fill in every section; write "N/A" with a short reason where a
section does not apply, rather than deleting it. Reviewers use CODE_REVIEW.md; the process is in
CONTRIBUTING.md. Never paste secrets, keystores, private keys, tunnel configurations or personal
data into a pull request, its screenshots or its logs.
-->

## Summary and Purpose

<!-- What does this change do, and why is it needed? One or two short paragraphs. -->

## Type of Change

<!-- Tick all that apply. The PR title follows Conventional Commits, e.g. "fix(ui): ...". -->

- [ ] `feat`: new feature
- [ ] `fix`: bug fix
- [ ] `refactor`: code change that neither fixes a bug nor adds a feature
- [ ] `perf`: performance improvement
- [ ] `test`: tests only
- [ ] `docs`: documentation only
- [ ] `build`: Gradle, dependencies, toolchains (Go, NDK, JDK)
- [ ] `ci`: GitHub Actions workflows or `scripts/ci/`
- [ ] `chore`: maintenance (no production code change)
- [ ] Release preparation (version bump and `CHANGELOG.md` section)
- [ ] Upstream merge (amneziawg-android / wireguard-android)

## Changes Made

<!-- The main changes, grouped by area. -->

- **App (`ui/`)**:
- **Tunnel library (`tunnel/`, Java)**:
- **Native library (`tunnel/tools/libwg-go`, Go)**:
- **Build, CI/CD, docs**:

## Related Issues

<!-- "Closes #123", "Refs #456", or "None". -->

## Testing and Validation

<!-- How did you verify this? Tick what you ran and add anything manual. -->

- [ ] CI is green (unit tests and debug build, Go checks, workflow lint, dependency review)
- [ ] `./gradlew :tunnel:testDebugUnitTest :ui:testDebugUnitTest :ui:assembleDebug` passes locally
- [ ] `scripts/ci/go-checks.sh` passes (changes under `tunnel/tools/libwg-go`)
- [ ] `python3 scripts/ci/test_release_tool.py` and `python3 scripts/ci/test_play_publish.py` pass (changes under `scripts/ci/`)
- [ ] New or changed behaviour has unit tests (`tunnel/src/test`) or instrumented tests (`ui/src/androidTest`)
- [ ] Tested on a device or emulator. Android versions / devices:
- [ ] Tunnel connects, passes traffic, and reconnects after a network change (VPN changes)
- [ ] Emulator workflow run (`emulator.yml`), for UI or minimum-SDK changes. Run link:

<!-- For UI changes, add before/after screenshots (no real configurations or keys in them). -->

## Security Checklist

- [ ] No secrets, keys, keystores, tokens or real tunnel configurations are committed or logged
- [ ] Private keys and preshared keys never leave the device and are never logged or shown in plain text unnecessarily
- [ ] Untrusted input (configurations, QR codes, intents, server responses) is validated before use
- [ ] No new exported Android components, intent actions or permissions; or they are listed and justified below
- [ ] New network endpoints use HTTPS only; no cleartext traffic and no weakened TLS
- [ ] New or updated dependencies are from trusted sources, pinned, and pass dependency review
- [ ] Workflow changes keep least-privilege `permissions:`, SHA-pinned actions and `persist-credentials: false`, and pass zizmor
- [ ] Not security relevant (explain):

## Database Changes and Migration

<!--
The app has no SQL database. It stores data on the device: tunnel configurations
(`*.conf` files, FileConfigStore), DataStore and SharedPreferences settings, and the
running-tunnel state used after a reboot. Describe any change to what is stored or to its format,
and how data written by the previous release is read or migrated after an update.
-->

- [ ] No change to stored data or its format
- [ ] Stored data changes. Format, migration path from the previous release, and what happens if migration fails:

## API Compatibility and Breaking Changes

<!--
Interfaces to check: the configuration file format (wg-quick / AmneziaWG keys), the JNI functions
between GoBackend and libwg-go, the exported intents (SET_TUNNEL_UP / SET_TUNNEL_DOWN /
REFRESH_TUNNEL_STATES) and the CONTROL_TUNNELS permission, the Quick Settings tile, managed
configuration (app_restrictions.xml), the application ID, minSdk / targetSdk, and any backend
API the app calls.
-->

- [ ] No breaking change
- [ ] Breaking change. What breaks, who is affected, and the migration or deprecation plan:

## Performance Impact

<!-- Battery, memory, start-up time, tunnel throughput or latency, APK size, background work. -->

- [ ] No measurable impact expected
- [ ] Impact measured or expected (numbers, how measured):

## Deployment Requirements

- [ ] None: ships with the next regular release
- [ ] `amneziawgVersionCode` / `amneziawgVersionName` bumped in `gradle.properties` (release PRs only)
- [ ] `CHANGELOG.md` updated (user-visible changes go under `## [Unreleased]`)
- [ ] Needs new or changed repository secrets, variables, environments or rulesets (describe; never paste values)
- [ ] Needs a backend or server change deployed first (describe the order)
- [ ] Documentation updated (`README.md`, `docs/`)

## Rollback Considerations

<!--
Android cannot install a lower versionCode over a higher one, so a rollback is a new release
with a higher versionCode that reverts the change (docs/ci-cd/disaster-recovery.md). Say whether
reverting this pull request is safe on its own, and whether data written by this version can be
read by the previous one.
-->

- [ ] Reverting this pull request is safe and needs nothing else
- [ ] Rollback needs extra steps (data written by this version, server-side changes, released keys):

## Developer Checklist

- [ ] The branch is up to date with `main` and the title follows Conventional Commits
- [ ] The pull request does one thing; unrelated changes are in separate pull requests
- [ ] Code follows CODE_REVIEW.md, and I reviewed my own diff first
- [ ] Go code is formatted with `gofmt`; Kotlin/Java follow the style of the surrounding code
- [ ] No new warnings from the build, `go vet`, staticcheck, actionlint or zizmor
- [ ] Changes to upstream-derived code are minimal, so upstream merges stay simple
- [ ] New user-visible strings are in `ui/src/main/res/values/strings.xml` (not hard-coded)
- [ ] No build outputs, APKs, keystores or local files (`local.properties`, IDE settings) are committed
