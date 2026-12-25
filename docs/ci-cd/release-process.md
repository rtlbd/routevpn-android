# Release process

## Automated release (recommended)

Three clicks, and nothing to edit by hand except the release notes:

1. **Write the notes.** Every pull request with a user-visible change adds a line under
   `## [Unreleased]` in `CHANGELOG.md`. That section becomes the GitHub Release notes.
2. **Actions → Prepare release → Run workflow** on `main`. Choose `patch` / `minor` / `major`, or
   type an exact `version` (e.g. `1.0.6` or `1.1.0-rc.1`). Tick *dry run* to only see the result.
   [`prepare-release.yml`](../../.github/workflows/prepare-release.yml):
   * sets `amneziawgVersionName` to the new version and `amneziawgVersionCode` to one more than the
     highest versionCode of the current file and of every `v*` tag;
   * moves the `[Unreleased]` entries into a new `## [X.Y.Z]` section;
   * validates the result with `release_tool.py check-version` (the same check as `release.yml`);
   * pushes `release/vX.Y.Z`, opens a pull request, and starts CI and CodeQL on it.
   It stops with an error if `[Unreleased]` is empty, if the version is not higher than the current
   one, or if its tag already exists.
3. **Review and merge the pull request** (edit `CHANGELOG.md` on the branch first if the notes
   need changes). [`tag-release.yml`](../../.github/workflows/tag-release.yml) runs on the merge,
   sees that `gradle.properties` names a version without a tag, validates it again, tags the merge
   commit `vX.Y.Z` and starts `release.yml` on that tag.
4. **Publish** the draft release after reviewing it (§4 below).

Do **not** create releases or tags in the GitHub UI: "Draft a new release" with a new tag tags
whatever `main` is at, which is how the first v1.0.5 run failed (tag on a commit still at 1.0.4).

Notes:

* This repository also carries the upstream amneziawg-android tags `v1.1.0` … `v3.1.20260814`, so
  those version numbers are taken: a `minor` bump from 1.0.x would be `1.1.0` and is refused. Use the
  `version` input to pick a free number (e.g. `1.2.0`; `v1.2.x` has no tags).
* For a pre-release, enter e.g. `1.2.0-rc.1` as `version`. A `patch` bump from `1.2.0-rc.N` gives
  `1.2.0`.
* Any merge to `main` that changes the version in `gradle.properties` to an untagged version is
  tagged and released the same way, also when the version was edited by hand (the manual flow
  below). Don't push the tag yourself as well; the second push fails with "already exists".
* GitHub-token pushes and pull requests do not start other workflows. That is why the workflows
  start CI, CodeQL and `release.yml` explicitly with `workflow_dispatch`. The release run still
  sees the tag as `github.ref`, so a `github-release` environment limited to `v*` tags keeps working.
* One-time setting: **Settings → Actions → General → Workflow permissions → "Allow GitHub Actions to
  create and approve pull requests"** must be on, or step 2 pushes the branch but cannot open the
  pull request (the error message contains the link to open it yourself).

## Manual release

### 1. Prepare (pull request)

1. In `gradle.properties` set `amneziawgVersionName` to the new version (`1.0.5`, or
   `1.1.0-rc.1` for a pre-release) and `amneziawgVersionCode` to the next integer above every
   released one.
2. In `CHANGELOG.md` move the relevant `## [Unreleased]` entries into a new `## [1.0.5]` section.
   That section becomes the release notes; the release fails if it is missing or empty.
3. Open a pull request, wait for CI, merge.

You can check the version before tagging:

```sh
python3 scripts/ci/release_tool.py check-version --tag v1.0.5
```

### 2. Tag

```sh
git checkout main && git pull
git tag v1.0.5            # or: git tag -a v1.0.5 -m "RouteVPN 1.0.5"
git push origin v1.0.5
```

With `tag-release.yml` in place this step happens automatically when the pull request from step 1
is merged; push the tag yourself only if that workflow did not run.

Accepted tags: `vMAJOR.MINOR.PATCH` and `vMAJOR.MINOR.PATCH-(alpha|beta|rc).N`. Pre-release tags
create a GitHub pre-release with `"latest": false` in `release.json`. Do not create the release in
the GitHub UI first; the workflow creates it.

## 3. What `release.yml` does

| Step | Fails when |
|---|---|
| Validate tag, version and changelog | bad tag format; tag ≠ `amneziawgVersionName`; `versionCode` ≤ any other `v*` tag's; no changelog section |
| Build AAB and APKs (unsigned) | Gradle fails; container memory below 1.2 GiB |
| Verify build outputs | an APK is missing or extra; `aapt2` reports a different package, `versionCode`, `versionName`, `minSdk` or ABI set; the AAB lacks native libraries for an ABI, or is not the Google Play build (and the APKs must not be) |
| Sign and verify APKs and AAB | signing secrets missing; a signature does not verify; APKs signed by different certificates; certificate ≠ `RELEASE_CERT_SHA256` (when set); AAB certificate mismatch |
| Checksums | any checksum does not verify |
| Sign checksums | key configured but import/sign/verify fails, or fingerprint ≠ `CHECKSUMS_GPG_FINGERPRINT` |
| SBOM | dependency list missing or SBOM structurally invalid |
| Build provenance attestation | never fails the release; recorded in `release.json` and the notes |
| Release metadata and notes, publish | key material found among the assets; upload fails |

## 4. Review and publish

Open the draft on the *Releases* page and check:

* assets: 5 APKs, the AAB, `SHA256SUMS.txt`, `SBOM.spdx.json`, `release.json`, `CHANGELOG-v1.0.5.md`
  (and `SHA256SUMS.txt.sig` + `routevpn-checksums-signing-key.asc` when checksum signing is set up);
* the APK certificate SHA-256 in the notes is your release certificate;
* the job summary of the workflow run.

Install the APK for your device on a test phone, then **Publish release**. Publishing marks it as
latest (unless it is a pre-release).

## 5. Google Play (optional, later)

After publishing, run `play-publish.yml` ([google-play.md](google-play.md)).

## If something fails

Fix the cause on `main`, then either tag a new version or move the tag (the workflow uses the
workflow file and code of the tagged commit):

```sh
git push origin :refs/tags/v1.0.5 && git tag -f v1.0.5 origin/main && git push origin v1.0.5
```

Only move a tag whose release was never published. Delete the leftover draft release first. See
[troubleshooting.md](troubleshooting.md).

A tag you push yourself starts `release.yml` as before. `tag-release.yml` never moves or deletes
tags; it only creates a missing one.

## Not yet verified

The following have been checked only statically or locally, not in a real run on GitHub:

* the whole `release.yml` (first real test is the next tag), including `aapt2` output parsing,
  `apksigner` output parsing and the ABI split file names of AGP 8.13;
* the Gradle task `:ui:writeReleaseDependencies` (first run is the next CI run);
* OpenPGP checksum signing (only the "no key configured" path was exercised locally);
* `actions/attest-build-provenance` on this repository (availability depends on plan/visibility);
* everything in `play-publish.yml` that talks to Google or GitHub APIs.
* `prepare-release.yml` and `tag-release.yml` on GitHub: the release tooling they call is unit-tested
  and was dry-run against this repository's tags, and actionlint/zizmor pass, but pushing the branch,
  opening the pull request and dispatching CI, CodeQL and `release.yml` are first exercised by the
  first real run.
