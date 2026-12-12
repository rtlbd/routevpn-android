# Contributing to RouteVPN for Android

This guide covers how changes get from a branch into `main`. What reviewers look for is in
[CODE_REVIEW.md](CODE_REVIEW.md); building and releasing are in [docs/ci-cd/](docs/ci-cd/README.md).

## Ground rules

- Every change reaches `main` through a pull request. Nobody pushes to `main` directly, and nobody
  force-pushes to it (see [docs/ci-cd/branch-protection.md](docs/ci-cd/branch-protection.md)).
- One pull request does one thing. Refactoring, dependency updates and features go in separate
  pull requests.
- Never commit secrets, keystores (`*.jks`, `*.keystore`), `local.properties`, real tunnel
  configurations or private keys. `.gitignore` covers the common files; check `git status` anyway.
- Code inherited from upstream (amneziawg-android, wireguard-android) is changed as little as
  possible, so upstream fixes keep merging.

## Setup

```sh
git clone --recurse-submodules https://github.com/rtlbd/routevpn-android
cd routevpn-android
./gradlew :tunnel:testDebugUnitTest :ui:testDebugUnitTest :ui:assembleDebug
```

Requirements (JDK 17, Android SDK, Go, NDK) and build variants:
[docs/ci-cd/build-process.md](docs/ci-cd/build-process.md). If you cloned without
`--recurse-submodules`, run `git submodule update --init --recursive`.

## Branch naming conventions

Branch from the latest `main` and name the branch `<type>/<short-description>`, lowercase words
joined by hyphens:

| Prefix | Use for | Example |
|---|---|---|
| `feat/` | New features | `feat/account-login` |
| `fix/` | Bug fixes | `fix/keepalive-range-check` |
| `refactor/` | Restructuring without behaviour change | `refactor/tunnel-manager-states` |
| `perf/` | Performance work | `perf/config-load` |
| `test/` | Tests only | `test/config-parser-edge-cases` |
| `docs/` | Documentation only | `docs/release-checklist` |
| `build/` | Gradle, dependencies, Go/NDK/JDK versions | `build/agp-8-14` |
| `ci/` | Workflows and `scripts/ci/` | `ci/go-static-checks` |
| `chore/` | Maintenance | `chore/gitignore-kotlin` |
| `release/` | Release preparation (version bump, changelog) | `release/1.1.0` |
| `upstream/` | Merges from amneziawg-android / wireguard-android | `upstream/2026-12` |

Branches created by Claude Code sessions use the `claude/` prefix; treat them like any other
branch. Delete a branch after its pull request is merged.

## Commit message conventions

Commits follow [Conventional Commits](https://www.conventionalcommits.org/en/v1.0.0/), as the
history already does:

```
<type>(<optional scope>): <summary in the imperative, lowercase, no final period>

<optional body: what changed and why, wrapped at 100 columns>

<optional footers: Closes #123, BREAKING CHANGE: ...>
```

- **Types**: `feat`, `fix`, `refactor`, `perf`, `test`, `docs`, `build`, `ci`, `chore`, `revert`.
- **Scopes** (optional) name the area: `ui`, `tunnel`, `config`, `backend`, `go`, `release`,
  `emulator`, `changelog`, `deps`.
- Keep the summary under about 72 characters. Explain *why* in the body when it is not obvious.
- A breaking change adds `!` after the type (`feat(config)!: ...`) and a `BREAKING CHANGE:` footer.
- Examples from this repository: `feat(ui): RouteVPN logo and app icon in the RouteDNS style`,
  `ci: run all workflows on GitHub-hosted ubuntu-latest runners`,
  `build: Go 1.25.14, newer AndroidX/Material/coroutines, pin action-gh-release`.

Each commit should build. Squash "fix typo" and "address review" commits into the commit they fix
before merging (`git rebase -i` on your own branch, then `git push --force-with-lease`). Never
rewrite history on `main` or on someone else's branch.

## Development workflow

1. **Sync**: `git switch main && git pull --ff-only && git submodule update --init --recursive`.
2. **Branch**: `git switch -c fix/short-description`.
3. **Change**: keep the diff focused; follow [CODE_REVIEW.md](CODE_REVIEW.md).
4. **Test locally** (see [Testing requirements](#testing-requirements)).
5. **Update docs**: `CHANGELOG.md` under `## [Unreleased]` for anything users notice, and `docs/`
   when behaviour, build or CI changes.
6. **Push**: `git push -u origin fix/short-description`.
7. **Open a pull request** (next section).

Keep the branch current with `main` while it is open: `git fetch origin && git rebase origin/main`
(then `git push --force-with-lease`) on your own branch, or merge `main` into it if someone else
also pushes to the branch.

## PR creation process

1. Open the pull request against `main`. GitHub fills in the description from
   [.github/pull_request_template.md](.github/pull_request_template.md): complete every section,
   writing "N/A" with a reason where one does not apply.
2. The title follows the commit convention (`fix(config): ...`); with a single commit, it is that
   commit's summary.
3. Link issues (`Closes #123`). Add screenshots or a screen recording for UI changes, without real
   configurations or keys.
4. Open it as a **draft** while work is in progress, and mark it ready for review when CI is green
   and the template is complete.
5. Reviewers are requested automatically from [.github/CODEOWNERS](.github/CODEOWNERS); add others
   who know the area.
6. Keep pull requests small (ideally under about 400 changed lines, excluding generated files and
   translations). Split larger work into a series.

## Testing requirements

Run what matches your change before asking for review. CI runs all of it again.

| Change | Required locally |
|---|---|
| Any Kotlin/Java change | `./gradlew :tunnel:testDebugUnitTest :ui:testDebugUnitTest :ui:assembleDebug` |
| Configuration parsing or models (`tunnel/`) | New or updated JUnit tests in `tunnel/src/test`, covering valid and invalid input |
| UI, tunnel start/stop, permissions, `minSdk`-sensitive APIs | Manual test on a device or emulator; for larger changes run the `emulator.yml` workflow (API 21–34) |
| Native library (`tunnel/tools/libwg-go`) | `scripts/ci/go-checks.sh` (gofmt, go vet, staticcheck, race-enabled tests when present, govulncheck) and a tunnel that connects and passes traffic on a device |
| Release tooling (`scripts/ci/*.py`) | `python3 scripts/ci/test_release_tool.py` and `python3 scripts/ci/test_play_publish.py` |
| Workflows (`.github/`) | `actionlint` and `zizmor --offline --min-severity medium .github/` if you have them; CI runs both |
| Dependencies | The debug build, plus a check of the dependency's licence and changelog |

Bug fixes come with a test that fails without the fix whenever the code can be unit tested.

### Checks every pull request must pass

These run in [`ci.yml`](.github/workflows/ci.yml) on every pull request and are required for
merging:

| Check | What it does |
|---|---|
| `Unit tests & debug build` | Release tooling tests, `:tunnel:testDebugUnitTest`, `:ui:testDebugUnitTest`, debug APK (including the NDK build of `libwg-go`), release dependency list and SBOM dry run |
| `Go checks (libwg-go)` | `scripts/ci/go-checks.sh`: gofmt, `go mod verify`, `go mod tidy -diff`, `go vet`, staticcheck, `go test -race` (when tests exist), govulncheck |
| `Workflow lint` | actionlint (with shellcheck), shellcheck on `scripts/ci/*.sh`, zizmor workflow security audit |
| `Dependency review` | Fails when a pull request adds a Go module or GitHub Action with a known vulnerability of moderate severity or higher |

Android lint is not a required check yet (it runs on demand in `build.yml`); fix lint warnings in
code you touch.

## Code review process

1. Every pull request needs **at least one approval from a maintainer** who did not write it.
   Security-relevant changes (see [CODE_REVIEW.md](CODE_REVIEW.md#2-security-review-requirements))
   need a reviewer who states in the review that they did a security review.
2. Reviewers aim to respond within two working days. If you are not able to review in that time,
   say so in the pull request.
3. Reviewers label comments **blocking**, **suggestion**, **question** or **nit**. Authors answer every
   comment, either with a change (reply with the commit) or with a reason; the person who opened a
   conversation resolves it.
4. Pushing new commits after an approval dismisses it (branch rule); ask for a re-review.
5. Disagreements are settled in the pull request, with reasons. If two maintainers still disagree,
   the change waits.

## Merge requirements

A pull request is merged when all of these hold:

- [ ] All required checks pass on the latest commit.
- [ ] At least one maintainer approval on the latest commit.
- [ ] All review conversations are resolved.
- [ ] The branch is up to date with `main`.
- [ ] The template is complete, and `CHANGELOG.md` and docs are updated where needed.

How to merge:

- **Create a merge commit** for pull requests whose commits are clean and meaningful (the default in
  this repository, as the history shows). Use **squash and merge** for pull requests with fixup
  commits, with a Conventional Commits title as the squash message.
- The author merges after approval, unless they asked the reviewer to. Delete the branch afterwards.
- Releases are tagged only from `main`, after the release pull request is merged. The **Prepare
  release** workflow opens that pull request and **Tag release** tags the merge commit
  ([docs/ci-cd/release-process.md](docs/ci-cd/release-process.md)). Add user-visible changes under
  `## [Unreleased]` in `CHANGELOG.md` in every pull request: that is where the release notes come
  from.
- If a merged change breaks `main`, revert it with a pull request first (`git revert -m 1 <merge>`),
  then fix it in a new one.
