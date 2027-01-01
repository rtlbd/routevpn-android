# CLAUDE.md — RouteVPN Android

RouteVPN is an Android VPN client for the **AmneziaWG** protocol (WireGuard with traffic
obfuscation). It is derived from `amnezia-vpn/amneziawg-android`, which derives from
`wireguard-android`. Application ID `io.routedns.awg`; Java/Kotlin namespace `org.amnezia.awg`.

## Non-negotiable constraints

1. **The AmneziaWG engine stays.** `:tunnel` (Java backends, config parser), `tunnel/tools/libwg-go`
   (Go + JNI on `amneziawg-go`) and the native submodules are the product's working VPN engine.
   Do not replace, reimplement, or "simplify" them. New features call the existing `Backend` API
   through `TunnelManager`.
2. **JNI symbols are ABI.** Do not rename or move `org.amnezia.awg.GoBackend` (the class with the
   `native` methods), its methods, or the `org.amnezia.awg` namespace. Keep the R8 rule that keeps
   `native` methods.
3. **Keep upstream files close to upstream.** Files with WireGuard/Amnezia copyright headers are
   merged from upstream. Put RouteVPN logic in new classes/packages (or new modules), not inside
   `GoBackend`, `AwgQuickBackend`, `Config`/`Interface`/`Peer` or `TunnelManager`, unless the task is
   engine work. **Exception:** the inherited tunnel UI (tunnel list/detail/editor, QR and file
   import, zip export, the old settings screen, their fragments, proxies, widgets and preferences,
   other languages) was removed by product decision. Users only see the RouteVPN screens; do not
   bring those files back in upstream merges. The engine and the lifecycle core (`Application`,
   `TunnelManager`, `ObservableTunnel`, `configStore/`, tile, boot receiver, log viewer) stay.
4. **Never log or commit secrets.** No private/preshared keys, full configs, AWG `H*`/`I*` values,
   tokens or signing material in code, logs, tests, docs or CI output.
5. **Engine and lifecycle calls block.** Run `Backend` calls on `Dispatchers.IO`; route every
   connect/disconnect through `TunnelManager.setTunnelState`.
6. **minSdk 21.** Do not raise `minSdk`, `targetSdk` or swap the UI toolkit as a side effect; those
   are product decisions. Ask first.
7. **CI stays least-privilege** (SHA-pinned actions, `permissions` minimal, no secrets on PR
   jobs). Branch protection lives in GitHub settings, documented in `docs/ci-cd/branch-protection.md`.
8. Do not modify business logic when a task is about tooling, docs or CI.

## Layout

| Path | What |
|---|---|
| `tunnel/src/main/java/org/amnezia/awg/backend/` | `Backend`, `GoBackend` (+ inner `VpnService`), `AwgQuickBackend`, `Statistics`, `BackendException` |
| `tunnel/src/main/java/org/amnezia/awg/config/` | AmneziaWG config model and parser |
| `tunnel/src/main/java/org/amnezia/awg/GoBackend.java` | JNI bridge (static `native` methods) |
| `tunnel/tools/libwg-go/` | Go engine wrapper (`api-android.go`, `jni.c`, `go.mod`, `Makefile` with pinned Go + SHA-256) |
| `tunnel/tools/libwg-go/dnshook/` | RouteVPN's own Go package: takes the packets for the DNS address 198.18.0.53 out of the tunnel and passes the queries to the app over a socket pair (`GoBackend.awgDnsSocket`), for DoT and DoH; hooked in with one line of `awgTurnOn` |
| `tunnel/tools/CMakeLists.txt`, `amneziawg-tools/`, `elf-cleaner/` | Native build (git submodules) |
| `ui/src/main/java/org/amnezia/awg/` | App core (inherited): `Application.kt` (always `GoBackend`; `FileConfigStore` wrapped in `splittunnel/InstalledAppsConfigStore`; starts `vpn/LegacyTunnelCleanup`), `model/` (`TunnelManager`, `ObservableTunnel`: `BaseObservable` + generated `BR`, so data binding/kapt stay on), `databinding/` (`ObservableSortedKeyedArrayList` and its base classes), `configStore/`, `util/` (`UserKnobs`, `NetworkState`, `ErrorMessages`, `Extensions`, `LogTags`), `QuickTileService` (tap toggles the RouteVPN tunnel through `RouteTunnel.toggle`; long press opens `LaunchActivity`), `BootShutdownReceiver`, `widget/SlashDrawable` (tile icon), `activity/TunnelToggleActivity` (VPN consent for the tile), `activity/LogViewerActivity` (+ its FileProvider; shows and exports `AmneziaWG/` log tags as `RouteVPN/` through `util/LogTags`). No tunnel list/editor, QR import or zip export |
| `ui/src/main/java/org/amnezia/awg/account/` | RouteVPN account layer: API client, `AccountRepository`, session/tokens, encrypted token store, device WireGuard key (`store/DeviceKeyStore`), chosen location (`store/SelectedLocationStore`), card numbers, debug mock API, fleet network profile for local switching (`network/`: `NetworkProfileRepository`, store, parser, refresh triggers), "prepare at sign-in" (`ConnectPreparer` + `AccountRepository.prepare`: the Core sets the phone up in the background before the first connect; `docs/api/core-api.md`), the last plan, regions and server for the screens (`store/AccountSnapshotStore`, own DataStore `account_snapshot`, per account, cleared on sign-in/out; `StoredPlan`), the API's domains (`api/ApiHosts`: built in + `api.hosts` of `/app/config`; `api/ApiHostInterceptor`: the next one when one is blocked, nothing but a `GET` is ever sent twice; `api/ApiDns`: encrypted DNS when all fail) and `AccountContainer.dropApiConnections` on network/tunnel change; `AccountContainer` via `Application.getAccount()` |
| `ui/src/main/java/org/amnezia/awg/appinfo/` | Public links, "about" texts, the login screen's notice and banner and the VPN screen's banner from `GET /app/config` (`links`, `about`, `login`, `home`): `AppInfo`/`AppLink`, `AppInfoParser` (https-only links, one-line texts), `LoginInfo` + `LoginInfoParser` (also `home`), `AppBanner` (its `identity` = content without the end), `AppInfoStore` (own DataStore `app_info`, kept after sign-out; also the last closed VPN-screen banner and the last `features.local_switching` with its time, used for at most 7 days until a live answer), `AppInfoRepository` (the only caller of `/app/config`, also for the version check; single flight + 5 min TTL; applies `GooglePlayRule`: the `googleplay` build has no purchase, website or fallback links and updates from Play). Via `Application.getAccount().appInfoRepository` |
| `ui/src/main/java/org/amnezia/awg/pages/` | FAQ, privacy policy and terms written in the Core (`GET /app/pages/{page}`): `AppPage`/`PageContent`, `PageTarget` (in the app when written, else the link in the browser, else hidden), `PageParser` (the Core's limits; a bad page is refused as a whole) + `PageText` (bullets), `PageStore` (own DataStore `app_pages`, kept after sign-out), `PageRepository` (fetches only without a copy or for another version; `Application.getAccount().pages`), one screen for all three: `PageActivity`/`PageViewModel`/`PageAdapter` with rows from plain-Kotlin `PageScreen` |
| `ui/src/main/java/org/amnezia/awg/about/` | `AboutActivity` + `AboutViewModel` (logo, server tagline in the app's language, Website, "© year company"; no version), `LicencesActivity` (shows `res/raw/third_party_licences.txt`, the only UI text that names AmneziaWG), plain-Kotlin `AboutContent`, `LicenceText` |
| `ui/src/main/java/org/amnezia/awg/launch/` | `LaunchActivity` (launcher, splash theme, restores the session and routes) and `LaunchRouter` |
| `ui/src/main/java/org/amnezia/awg/auth/` | Login, registration, email code, password reset: `AuthActivity` + one fragment per step (`AuthStepFragments`), rules in plain Kotlin (`AuthFlow`, `AuthValidator`, `AuthMessages`, `CardInput`: card number grouping in the login field), the terms and privacy line below "Create account", `LoginNotices` (notice and banner on step 1) in `LoginColumn` (keeps the form in place), `AuthViewModel` |
| `ui/src/main/java/org/amnezia/awg/vpn/` | VPN home: `VpnActivity`/`VpnViewModel` (thin; status, round button and traffic in one card, location, plan row, bottom bar), logic in `VpnController` + `VpnUiState` + `ConnectErrorRouting` (plain Kotlin, ports in `VpnPorts`), `RouteTunnelGateway`, `RouteTunnel` (the single "RouteVPN" tunnel through `TunnelManager`), `RouteConfig` (adds the device private key and the split-tunnelling line), the location sheet (`LocationSheet`: search, AUTO, recent regions, countries with flags opening to their cities, load; rows built by plain-Kotlin `LocationList`; recent picks in `SelectedLocationStore`), the local connect with AUTO and region switch (ADR-0048 Phase 4: `ServerOrder` (the Core's `auto_rank` for AUTO, rendezvous order for a region), `SilentServers` (servers that were silent while another answered: AUTO tries them last for an hour), `SystemNetworkPresence`, `LocalTunnelConfig` from the fleet profile, `ProfileLocalSwitchSource`, `SwitchMetrics` records/log line; flow in `VpnController` and `docs/api/core-api.md`; `VpnControllerHost` keeps the one controller while a connect runs without a screen), stored copies shown first and quiet failed refreshes (`VpnController`, `VpnUiState.subscriptionStored`: never blocks a connect), `HomeBanner` (offer or news below the plan: hidden once ended or closed by the user), `ConnectionClock` (started by `Application`: connection time for a tunnel the tile, Always-on or boot started), `Traffic` (`TrafficMeter`/`TrafficFeed`: download and upload from the engine's counters, read once a second only while the screen is visible and connected), `LegacyTunnelCleanup`/`LegacyTunnels` (on start, deletes every tunnel except the RouteVPN-owned one; `KernelTunnelShutdown` first stops tunnels the removed kernel mode left running) |
| `ui/src/main/java/org/amnezia/awg/settings/` | `RouteSettingsActivity` (from the menu: DNS, add Quick Settings tile on API 33+, remembered in `QuickTileState`, view logs; no version (the menu shows the app version) and no engine name; no restore-on-boot switch, see vpn-lifecycle) |
| `ui/src/main/java/org/amnezia/awg/dns/` | Settings > DNS: RouteVPN's own servers, AdGuard or Cloudflare Family (off, DoT or DoH), or the user's own (IP, DoT, DoH). `DnsActivity` + `DnsServerSheet` (add, change, delete), `DnsSetting` (choice → `DnsUpstream`), `DnsAddress` (reads typed addresses), `DnsStore` (settings DataStore, kept on sign-out; also the DNS line RouteVPN sent last and the encrypted server in use), `DnsRules` (address check, rewrites only the `DNS` line, `withOwnApp`), `DnsApplier` (application scope; `DnsSource` for every connect, `RouteTunnel.setDns` for a change), `DnsContainer` (`Application.getAccount().dns`), `EngineDnsChannel` (the engine hook's socket). `proxy/`: `DnsProxy` answers the queries of a tunnel whose DNS is 198.18.0.53 over DoT or DoH (`DotUpstream`, `DohUpstream`, `DnsBootstrap`, `DnsCache`, `DnsMessage`); never falls back to plain DNS |
| `ui/src/main/java/org/amnezia/awg/splittunnel/` | Split tunnelling (per-app VPN): `SplitTunnelContainer` (`Application.getAccount().splitTunnel`), `SplitTunnelStore` (settings DataStore, kept on sign-out), `SplitTunnelRules` (server per-app lines dropped, one `Excluded`/`IncludedApplications` line, uninstalled apps and RouteVPN itself left out), `SplitTunnelApplier` (stores the screen's changes and re-saves the RouteVPN config through `RouteTunnel.setApps` in the application scope, reconnects once if up, 1.5 s debounce), `PackageRemovedReceiver` (manifest `PACKAGE_FULLY_REMOVED` + runtime `PACKAGE_REMOVED` for archived/keep-data removals and `PACKAGE_ADDED` to put a chosen app back when it returns) + `SplitTunnelMaintenance` + `InstalledAppsConfigStore` (removed apps leave the saved config without a reconnect), screen `SplitTunnelActivity`/`SplitTunnelViewModel` with logic in `SplitTunnelScreenController`/`SplitTunnelScreen`, `AppCatalog` (launcher apps via `<queries>`, no `QUERY_ALL_PACKAGES`), `SplitTunnelAdapter` + `AppIconLoader` (cache kept by the ViewModel) |
| `ui/src/main/java/org/amnezia/awg/accountui/` | The Menu (`AccountActivity`, third entry of the bottom bar: profile + plan card with Renew, ACCOUNT (Devices, Split tunnelling with On/Off and a summary, Settings), HELP (FAQ, Support), ABOUT (Privacy, Terms, About RouteVPN), Log out / Delete account, version; FAQ, Privacy and Terms open in the app when written, else their link; entries that lead nowhere are hidden, rule in `MenuLinks`) and devices (`DevicesActivity`) + ViewModels, `SignOutUseCase`/`DeleteAccountUseCase` (tunnel DOWN first, then server, then local data) wired by `RouteSignOutSteps` |
| `ui/src/main/java/org/amnezia/awg/{navigation,ui}/` | `Navigation` (intents between screens, settings, logs, about, licences, https-only links), `RouteVpnActivity` base class (edge to edge), `MenuRow` (fills a `layout/menu_row` row) + `MenuRows` (divider rule), `MainTabs` (bottom bar of the VPN screen and the menu: Home, Locations, Menu; `layout/main_tabs`), `BannerCard` (draws an `AppBanner` on the login and the VPN screen), `ApiErrorMessages` (API error code → string), `PlanTexts` (no "renew" or "get a plan" without a Renew link), `ContentColumn` (text screens: one centred column on wide windows), `TextLinks`, `CountryFlags` (ISO code → round flag drawable `flag_<code>`, generated by `scripts/flags/`) |
| `ui/src/main/res/values*/*_routevpn.xml`, `strings_<feature>.xml` | RouteVPN dark theme (`Theme.RouteVPN`, always dark), colours, widget styles; strings per feature in English (`values/`) and Bengali (`values-bn/`), the only two languages the app ships. No user-visible string names AmneziaWG (`NoEngineNameInUiTextTest`) |
| `ui/src/main/res/raw/third_party_licences.txt` | Open-source licences shown in the app: components grouped by licence, copyright lines from their real licence files, each licence text once. Add an entry with every new runtime dependency or Go module (`ThirdPartyLicencesTest` checks the catalog and `go.mod`) |
| `ui/src/test/` | App JVM unit tests (account layer, mock API, `account/network/` profile, account snapshot + `StoredPlan`, API domains and `GET` retry, prepare at sign-in with its races, `appinfo/` (incl. `GooglePlayRule`), `pages/`, `RouteConfig`, `LaunchRouter`, `ApiErrorMessages`, `auth/` flow, `vpn/` controller (incl. stored copies) + `HomeBanner` + `ConnectionClock` + `Traffic` + location list rules, `ui/CountryFlags`, `SelectedLocationStore` recent picks, `accountui/` sign-out + menu links, `about/` + licences file, `util/LogTags`, no engine name in UI text, `splittunnel/` rules, store, applier, screen logic, `dns/` addresses, rules, store, applier, `dns/proxy/` against local DoT and DoH servers) |
| `ui/src/androidTest/` | Instrumented `SmokeTest` (native library, parser on device, launcher → login screen with the debug mock, tile long-press target, settings screen without version, VPN and menu layouts with the bottom bar, VPN banner, split-tunnelling screen lists apps, DNS screen and its sheet, the engine's DNS socket, menu titled "Menu", About and licences screens, FAQ, no CAMERA / remote-control receiver) |
| `tunnel/src/test/` | Parser unit tests |
| `scripts/ci/` | CI scripts (`go-checks.sh`, `emulator-run.sh`, release tooling + tests) |
| `scripts/flags/` | Regenerates the 250 country flag drawables and `CountryFlags.kt` from circle-flags (MIT, pinned); see its README |
| `docs/api/` | How the app uses the RouteVPN Core API (`core-api.md`); the contract is the Core's OpenAPI document |
| `docs/ci-cd/` | Build, signing, release, workflows, branch protection |
| `.claude/skills/` | Claude Code skills (below) |

## Commands

```sh
git submodule update --init --recursive
./gradlew :tunnel:testDebugUnitTest :ui:testDebugUnitTest   # unit tests
./gradlew :ui:assembleDebug                  # debug APK (also builds libwg-go for all ABIs)
./gradlew :ui:assembleRelease                # unsigned, minified: catches R8/JNI issues
./gradlew :ui:bundleGoogleplay               # AAB for Google Play (GooglePlayRule)
./gradlew :ui:connectedDebugAndroidTest      # smoke tests on a device/emulator
scripts/ci/go-checks.sh                      # gofmt, vet, staticcheck, govulncheck (JDK + network needed)
python3 scripts/ci/test_release_tool.py && python3 scripts/ci/test_play_publish.py
```

Memory-constrained: add `--no-daemon --max-workers=2 -Dorg.gradle.parallel=false`.
JDK 17, AGP 8.13, Kotlin 2.2, NDK 26.1, compile/target SDK 36.

## Skills

Project skills live in `.claude/skills/` and load automatically. Use the one that matches the task
**before** editing; several can apply at once.

### RouteVPN skills (written for this codebase)

| Skill | Use when |
|---|---|
| `amneziawg-engine` | Anything in `:tunnel`, libwg-go, the config parser/AWG keys, Go toolchain or `amneziawg-go` bumps, or code that creates/starts/queries tunnels |
| `vpn-lifecycle` | Connect/disconnect, consent, status, Always-on + kill switch (lockdown), restore after restart, reconnection, DNS/MTU/routes, split tunnelling, Quick Settings tile, battery |
| `secure-config-storage` | Storing configs/keys/tokens, Keystore, JWT/session handling, API client/TLS/pinning, manifest components (exported list), logging, MASVS review |
| `tunnel-testing` | Writing or running tests, proving a tunnel change on a real server (through the RouteVPN account flow; there is no config import), leak/kill-switch/reconnect scenarios, release device matrix |
| `routevpn-architecture` | New screens/features (account, subscription, server list + AUTO, settings), ViewModels, repositories, DI, Compose/Material 3 adoption, Kotlin style |
| `routevpn-build-release` | Gradle, dependencies, R8, signing, versioning, release, GitHub Actions, failing CI checks |

### Vendored official Android skills (Google, Apache-2.0, unmodified)

`android-jni-security`, `android-intent-security`, `android-permissions-security`,
`anr-audit-and-fix`, `android-profiler`, `r8-analyzer`, `testing-setup`,
`migrate-xml-views-to-jetpack-compose`, `agp-9-upgrade`.
Source, commit and licence: `.claude/skills/THIRD_PARTY_NOTICES.md`. Where a generic skill and a
RouteVPN skill disagree (e.g. Hilt, Compose-only or root-detection advice), **the RouteVPN skill
and this file win**.

Category → skill:

| Area | Skills |
|---|---|
| Kotlin / Android app code | `routevpn-architecture` |
| Jetpack Compose, Material 3 | `routevpn-architecture`, `migrate-xml-views-to-jetpack-compose` |
| MVVM / Clean Architecture | `routevpn-architecture` |
| VpnService, native tunnel | `vpn-lifecycle`, `amneziawg-engine`, `android-jni-security` |
| AmneziaWG / WireGuard engine | `amneziawg-engine` |
| Secure API, JWT | `secure-config-storage` |
| Keystore, secure config storage | `secure-config-storage` |
| DNS, MTU, routing | `vpn-lifecycle` |
| Kill switch, auto-connect, reconnection | `vpn-lifecycle` |
| Android security, OWASP MASVS | `secure-config-storage`, `android-intent-security`, `android-permissions-security`, `android-jni-security` |
| Unit / integration / UI testing | `tunnel-testing`, `testing-setup` |
| Gradle, signing, CI/CD | `routevpn-build-release`, `r8-analyzer`, `agp-9-upgrade` |
| Performance, battery, memory | `android-profiler`, `anr-audit-and-fix`, `vpn-lifecycle` (battery) |

Rules for skills: do not edit vendored skills in place (update them from source and record the
commit); keep RouteVPN skills accurate when the code they describe changes; do not add skills that
duplicate these or that assume a different stack.

## Conventions

- Branches, Conventional Commits, PR process and required checks: `CONTRIBUTING.md`.
- Review checklist (security, Go, concurrency, storage, compatibility): `CODE_REVIEW.md`.
- PR template: `.github/pull_request_template.md`.
- Log tags: `"AmneziaWG/<Class>"`. User-facing errors via `ErrorMessages`, strings in resources.
- Update `CHANGELOG.md` for user-visible, build or CI changes.
- Dependencies only through `gradle/libs.versions.toml` / `go.mod`, each justified in the PR.
