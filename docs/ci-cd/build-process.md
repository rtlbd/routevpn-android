# Build process

## Requirements for local builds

JDK 17, the Android SDK (`ANDROID_HOME`), and network access; Gradle downloads the NDK
(`26.1.10909125`) and CMake. The native `libwg-go` build downloads Go 1.26.12 (pinned with its SHA-256 in
`tunnel/tools/libwg-go/Makefile`), which satisfies `go.mod`, so no automatic toolchain download is needed.

```sh
git clone --recurse-submodules https://github.com/rtlbd/routevpn-android
cd routevpn-android
./gradlew :tunnel:testDebugUnitTest :ui:testDebugUnitTest   # unit tests
./gradlew :ui:assembleDebug                  # debug APK (io.routedns.awg.debug)
./gradlew :ui:bundleGoogleplay               # unsigned AAB for Google Play (all ABIs)
./gradlew -PamneziawgSplitAbi=true :ui:assembleRelease   # unsigned per-ABI + universal APKs
./gradlew :ui:writeReleaseDependencies       # ui/build/sbom/release-dependencies.txt
./gradlew :ui:lintRelease                    # lint report (not run in CI by default)
python3 scripts/ci/test_release_tool.py      # release tooling tests
```

On memory-constrained machines add `--max-workers=2 -Dorg.gradle.parallel=false` (CI does).

## Variants

| Build type | Application ID | Notes |
|---|---|---|
| `debug` | `io.routedns.awg.debug` | `versionName` suffix `-debug` |
| `release` | `io.routedns.awg` | R8 + resource shrinking; unsigned (signed by `release.yml`) |
| `googleplay` | `io.routedns.awg` | `initWith(release)` plus `BuildConfig.GOOGLE_PLAY`; the AAB of a release |

There are no product flavors. The AAB is built from `googleplay`, the APKs from `release`. The only
difference is `appinfo/GooglePlayRule`: the Play build has no Renew, Website, FAQ, privacy or terms
link (FAQ, privacy and terms show only when they are written in the Core), banners and the notice
have no link, and "Update" opens the app's page on Google Play. Google Play does not allow links
to a purchase outside Play, and wants updates to come from Play. The two share the
native libraries of `:tunnel`'s `release` build type (`matchingFallbacks`), so those are built once.

## ABIs and outputs

Every build contains `arm64-v8a`, `armeabi-v7a`, `x86` and `x86_64`. With `-PamneziawgSplitAbi=true`
`assembleRelease` produces `ui-<abi>-release-unsigned.apk` for each ABI plus
`ui-universal-release-unsigned.apk`; the release workflow renames them to
`routevpn-<version>-<abi>.apk` / `routevpn-<version>-universal.apk` after signing. All split APKs
share the same `versionCode` (they are distributed through GitHub, where users pick one; Google
Play uses the AAB instead).

Minimum Android version: `minSdk` in `settings.gradle.kts` (21 = Android 5.0); target and compile
SDK 36. Native libraries are aligned to 16 KB pages (`zipalign -P 16`, NDK linker flag
`max-page-size=16384`).

## Versions

`gradle.properties`:

| Property | Meaning |
|---|---|
| `amneziawgVersionName` | `versionName`; the release tag must be `v` + this value |
| `amneziawgVersionCode` | `versionCode`; must increase with every release, never reused |
| `amneziawgPackageName` | `applicationId` (`io.routedns.awg`); never change it for a released app |

`versionCode` is not derived from `versionName`. Use the next integer after the highest released
one; `python3 scripts/ci/release_tool.py check-version --tag v<version>` prints it as
`highest_previous_version_code` and fails if the new code is not higher.

## RouteVPN API address

The account layer (`ui/.../account/`) reads its server from Gradle properties.
`routevpnApiBaseUrl` is set in the committed `gradle.properties` (three domains of the same Core);
`routevpnApiPins` is optional, passed with `-P` or set in `~/.gradle/gradle.properties`. A `-P`
value overrides the committed one.

| Property | Meaning |
|---|---|
| `routevpnApiBaseUrl` | API origins, comma-separated, the main one first, e.g. `https://api.routevpn.net,https://api.rtlbd.com` (`/api/v1/` is appended). HTTPS only. All of them must be the same Core ([API domains](../api/core-api.md#api-domains)); a build with one uses no other. **Never remove one from service that a released app has built in** |
| `routevpnApiPins` | Comma-separated SPKI pins `sha256/…` for those hosts: none, or at least two (primary and backup) |

`routevpnApiBaseUrl` and `routevpnApiPins` are checked when Gradle configures the `:ui` project: a
non-https address, a single pin or a malformed pin fails the build instead of every app start.

Neither is a secret (both end up in the APK). With an empty `routevpnApiBaseUrl`
(`./gradlew :ui:assembleDebug -ProutevpnApiBaseUrl=`), debug builds use the
in-app mock API (`account/mock/MockBackendInterceptor`, test accounts in its KDoc). A release
build without an address has nothing to show (the app has no screens without the RouteVPN API):
the launch screen shows a short error and closes, so release builds must set it. The API
contract is the RouteVPN Core API (`docs/api/core-api.md`). The emulator workflow (`scripts/ci/emulator-run.sh`)
builds with an empty address, so the instrumented tests and screenshots run against the mock.

The app's links (Renew, Support, FAQ, privacy, terms, website) and its "about" texts are
not build settings: an admin sets them in the Core, and the app reads them from
`GET /app/config` (`docs/api/core-api.md`, App config). The former `routevpnRenewUrl` and
`routevpnSupportUrl` properties are gone; passing them has no effect. The debug mock sends sample links
(`https://example.com/…`) and texts, so mock builds show every entry.
