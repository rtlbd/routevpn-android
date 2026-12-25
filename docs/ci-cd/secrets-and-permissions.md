# Secrets, variables, environments and permissions

## Secrets

| Secret | Required | Scope (recommended) | Used by |
|---|---|---|---|
| `ANDROID_KEYSTORE_BASE64` | yes | environment `github-release` | release |
| `ANDROID_KEYSTORE_PASSWORD` | yes | `github-release` | release |
| `ANDROID_KEY_ALIAS` | yes | `github-release` | release |
| `ANDROID_KEY_PASSWORD` | no (defaults to keystore password) | `github-release` | release |
| `PLAY_UPLOAD_KEYSTORE_BASE64`, `PLAY_UPLOAD_KEYSTORE_PASSWORD`, `PLAY_UPLOAD_KEY_ALIAS`, `PLAY_UPLOAD_KEY_PASSWORD` | no | `github-release` | release (AAB) |
| `CHECKSUMS_GPG_PRIVATE_KEY`, `CHECKSUMS_GPG_PASSPHRASE` | no | `github-release` | release |
| `PLAY_SERVICE_ACCOUNT_JSON` | only for Play | environment `google-play` | play-publish |

The existing signing secrets are repository-level and keep working. Moving them into the
`github-release` environment (Settings → Environments → `github-release` → secrets) makes them
available only to that job; then restrict the environment's deployment to tags `v*`.

## Variables

| Variable | Default | Meaning |
|---|---|---|
| `RELEASE_CERT_SHA256` | unset (warning) | Expected APK signing certificate SHA-256; releases fail on mismatch. **Set it.** |
| `PLAY_UPLOAD_CERT_SHA256` | unset | Expected upload certificate when a separate upload key is used |
| `CHECKSUMS_GPG_FINGERPRINT` | unset | Expected OpenPGP key for checksum signatures |
| `RELEASE_MANDATORY_UPDATE` | unset (`false`) | `mandatory_update` in `release.json` |
| `PLAY_PUBLISHING_ENABLED` | unset (disabled) | `true` enables `play-publish.yml` |

## Environments

| Environment | Used by | Recommended protection |
|---|---|---|
| `github-release` | `release.yml` | Deployment: tags `v*` only; holds signing secrets |
| `google-play` | `play-publish.yml` | Required reviewers; deployment: `main`; holds `PLAY_SERVICE_ACCOUNT_JSON` |

GitHub creates an environment without protection the first time a job uses it, so configure them
before relying on them.

## Repository settings

* Settings → Actions → General → Workflow permissions: **Read repository contents** (workflows
  request more per job where needed).
* Settings → Actions → General → Workflow permissions: **Allow GitHub Actions to create and approve
  pull requests** on, so `prepare-release.yml` can open the release pull request. (The workflow
  never approves anything; approval still needs a person.)
* Fork pull request workflows: require approval for all outside collaborators.
* Rules → Rulesets: a tag ruleset for `v*` restricting creation/deletion to maintainers, so only
  they can trigger releases. `tag-release.yml` creates tags with `GITHUB_TOKEN`; if such a ruleset
  blocks it (the step fails with a rule violation), add the GitHub Actions app to the ruleset's
  bypass list where GitHub offers it, or push the tag yourself after merging the release pull
  request.
* Branch protection on `main`: pull requests, required checks, one approval, no force pushes; see
  [branch-protection.md](branch-protection.md) for the exact settings.

## Permissions per job

| Job | Permissions |
|---|---|
| ci (all jobs) / build / emulator | `contents: read` |
| codeql | `security-events: write` (upload results), `actions: read`, `contents: read` |
| release | `contents: write` (release + assets), `id-token: write` + `attestations: write` (provenance) |
| prepare-release | `contents: write` (push `release/vX.Y.Z`), `pull-requests: write` (open the pull request), `actions: write` (start CI and CodeQL on it) |
| tag-release | `contents: write` (create the `vX.Y.Z` tag), `actions: write` (start `release.yml` on it) |
| play-publish | `contents: read` |

Workflow-level defaults are `{}` (release, prepare-release, tag-release, play-publish, codeql) or `contents: read`. Checkouts use
`persist-credentials: false`. Secrets are passed only to the steps that need them, as environment
variables, and never echoed. Signing passwords reach `apksigner`/`jarsigner` through `env:`
indirection, not the command line.

## Action pinning

| Action | Reference |
|---|---|
| `actions/checkout` | `fbc6f3992d24b796d5a048ff273f7fcc4a7b6c09` (v5) |
| `actions/setup-java` | `b6effb05e454b25005698d916606bdc6ffcbf961` (v5) |
| `actions/setup-go` | `924ae3a1cded613372ab5595356fb5720e22ba16` (v6) |
| `gradle/actions/setup-gradle` | `0723195856401067f7a2779048b490ace7a47d7c` (v5) |
| `android-actions/setup-android` | `be39fa834029ff78f1a44aa3bb0819b8fc2bd8fd` (v4.0.4) |
| `actions/upload-artifact` | `cf430e030ddbb5b0abf93d22962f4752f3646cd9` (v7.0.2) |
| `reactivecircus/android-emulator-runner` | `a421e43855164a8197daf9d8d40fe71c6996bb0d` (v2) |
| `softprops/action-gh-release` | `b8fc24e13ab96efed5a0dd7ec0e96411a26065e3` (v3.1.0) |
| `actions/attest-build-provenance` | `4d101475d8b20a2381f78447822ac1eab6504dd8` (v4.2.2) |
| `actions/dependency-review-action` | `bbc44d14a204704ccc493733616cd1e93a0321ec` (v5.0.1) |
| `github/codeql-action` (`init`, `analyze`) | `819595899d1cfe1cc8699600736abce75d59edb3` (v4, v4.39.6) |

Most SHAs are the commits the runner resolved for those tags in earlier runs of this repository
("Download action repository ... (SHA:...)" in the job log). `android-actions/setup-android`,
`actions/upload-artifact`, `softprops/action-gh-release`, `actions/attest-build-provenance`,
`actions/dependency-review-action` and `github/codeql-action` were resolved with `git ls-remote` on the action's repository
(the commit the tag points to, December 2026); check them against the "Set up job" log of their
first run. Update pins deliberately (for example with Dependabot for GitHub Actions), not by
editing tags blindly. The `Workflow lint` job runs zizmor, which fails on an unpinned action.

Command-line tools that CI installs are pinned by exact version: actionlint and zizmor in
`ci.yml`, staticcheck and govulncheck in `scripts/ci/go-checks.sh`. Go tools come through the Go
module proxy and checksum database; zizmor is a PyPI wheel.

## Cache and artifacts

* Gradle cache: written only on `main` (CI) and read-only elsewhere, so pull requests and tags
  cannot poison it. The Gradle wrapper JAR is validated by `setup-gradle`.
* Workflow artifacts (debug APKs, unsigned validation builds, reports) are kept for 7 days. Signed
  release files are not uploaded as workflow artifacts, only to the release.
