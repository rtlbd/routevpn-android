---
name: routevpn-architecture
description: Architecture of the RouteVPN Android app and where new code goes - Kotlin style, existing XML/data-binding UI, MVVM and Clean Architecture boundaries for new features (login, subscription, server list with AUTO), Jetpack Compose and Material 3 adoption rules, coroutines, dependency handling, module layout. Use when adding a screen, feature, ViewModel, repository, API client or Gradle module, or when deciding between XML and Compose.
---

# RouteVPN architecture

## Current state

- Modules: `:tunnel` (Android library, Java, engine — see `amneziawg-engine`) and `:ui` (app,
  Kotlin). `settings.gradle.kts` sets `compileSdk 36`, `minSdk 21`, NDK `26.1.10909125`.
- Users only see the RouteVPN screens (launch, login, VPN home, menu, devices, settings, log
  viewer, about, open-source licences). The inherited WireGuard/AmneziaWG tunnel UI (`MainActivity`, tunnel list/detail/editor
  fragments, `AddTunnelsSheet`, the `viewmodel/` editor proxies, the old preference-based
  `SettingsActivity`, `TunnelImporter`, QR scanner, zip export, `AdminKnobs`, other languages) was
  **removed by product decision**. Do not reintroduce it from upstream merges; new tunnel features
  go through the RouteVPN screens.
- UI: Activities/Fragments with **XML layouts and view binding** for the RouteVPN screens,
  Material Components 1.13, one always-dark theme (`Theme.RouteVPN`; `Application` forces
  `MODE_NIGHT_YES`, no `DynamicColors`). **Data binding + kapt stay enabled**
  (`buildFeatures.dataBinding = true`): `TunnelManager` and `ObservableTunnel` extend
  `androidx.databinding.BaseObservable` and use the generated `BR` class, and
  `databinding/ObservableSortedKeyedArrayList` holds the tunnel list. No Compose, no Hilt, no
  Navigation component.
- State: `TunnelManager` (`BaseObservable`, coroutine API on `Dispatchers.Main.immediate`, IO
  work on `Dispatchers.IO`) + `ObservableTunnel`. Service locator via `Application.get*()`
  (`getBackend()` — always `GoBackend`, `getTunnelManager()`, `getPreferencesDataStore()`,
  `getCoroutineScope()`).
- Coroutines: `applicationScope` (`ui/.../util/Extensions.kt`) for work that outlives a screen.
- Persistence: `FileConfigStore` (the "RouteVPN" tunnel config), DataStore `settings` via
  `UserKnobs` (running set, last used tunnel; `restoreOnBoot` is upstream's, unused with GoBackend). No managed-configuration
  restrictions. On start `vpn/LegacyTunnelCleanup` deletes every tunnel except the RouteVPN-owned
  one (rule in plain Kotlin: `vpn/LegacyTunnels`).
- Account layer (`org.amnezia.awg.account`): `AccountContainer` (manual DI, one per process,
  `Application.getAccount()`) → `AccountRepository` (plain Kotlin, every call of the contract) →
  Retrofit `RouteApi` + `SessionManager` (token interceptor/authenticator) + `DataStoreTokenStore`;
  plus `DeviceKeyStore` (the device's WireGuard key pair, private key sealed),
  `DataStoreCoreDeviceStore` (this phone's Core device id, registered by `ConnectPreparer` right after sign-in or at the first connect, and the marker that this sign-in still has to be prepared),
  `SelectedLocationStore` (chosen location + the last 3 regions picked) and `AccountSnapshotStore` (own DataStore `account_snapshot`: the last
  plan, regions and server per account, shown first by the VPN screen and the menu; display only,
  cleared on sign-in/out); plus `org.amnezia.awg.account.network` (the fleet network profile for
  local switching, ADR-0048: `NetworkProfileRepository` = the only caller of
  `GET /devices/{id}/network`, `current()`/`profile`/`enabled` without network I/O, `refresh(reason)`
  single flight + 60 s floor + 30/h budget + `Retry-After`, the limits kept across restarts in the same DataStore; `profileForSwitch()` = the kill-switch-aware read for the local switch, `profileForAuto()` = the same for AUTO without a request, `refreshAutoOrder()` = asks for an old or missing AUTO order while the tunnel is down; `NetworkProfileStore` (own DataStore
  `network_profile`), `NetworkProfileParser`, `NetworkProfileRefresher` (triggers, started by
  `Application`) and `RouteTunnelLink` (read-only tunnel state); via
  `Application.getAccount().networkProfiles`); plus `org.amnezia.awg.appinfo` (`AppInfoRepository`, the only caller
  of the public `GET /app/config`: version check, and the admin-set links and "about" texts kept
  in their own DataStore `app_info` as `AppInfo`; a null link means "hide that entry"; `GooglePlayRule` filters it for the `googleplay` build, so screens never ask which build it is) and `org.amnezia.awg.pages` (`PageRepository`, the only caller of `GET /app/pages/{page}`: FAQ, privacy, terms, DataStore `app_pages`). The API is the RouteVPN Core API (`docs/api/core-api.md`; its OpenAPI document in `rtlbd/routevpn-core` is the contract); `gradle.properties` sets
  `routevpnApiBaseUrl` (several domains of one Core, `account/api/ApiHosts`); debug builds with it empty
  (`-ProutevpnApiBaseUrl=`, as `scripts/ci/emulator-run.sh` does) use `MockBackendInterceptor`, which implements every endpoint. Results are
  `ApiResult`; map them to text with `ui/ApiErrorMessages` (strings in `strings_errors.xml`).
- RouteVPN screens: `launch/LaunchActivity` is the launcher (routes with `LaunchRouter`); login in
  `auth/` (`AuthActivity` + one fragment per step, rules in `AuthFlow`/`AuthValidator`), VPN home
  in `vpn/` (`VpnActivity` → `VpnViewModel` → `VpnController` through the ports in `VpnPorts`;
  `RouteTunnel` = the single "RouteVPN" tunnel through `TunnelManager` (owned per `TunnelOwnershipStore`), `RouteConfig` adds the
  device private key to the server config), account and devices in `accountui/`
  (`SignOutUseCase`/`DeleteAccountUseCase`, wired by `RouteSignOutSteps`), split tunnelling in
  `splittunnel/` (`SplitTunnelContainer` via `Application.getAccount().splitTunnel`: store, rules,
  applier, removed-app handling; screen `SplitTunnelActivity` → `SplitTunnelViewModel` →
  `SplitTunnelScreenController` + `SplitTunnelScreen`, app list from `AppCatalog`, a
  `RecyclerView`/`ListAdapter` with icons loaded off the main thread into a small `LruCache`
  that the ViewModel keeps across rotations; changes are written and applied by the applier in
  the application scope, not in `viewModelScope`;
  RecyclerView comes with Material, as in the log viewer, with no catalog entry of its own). The pattern: logic in a
  plain-Kotlin class behind small interfaces (JVM-tested with fakes and `MockBackendInterceptor`),
  a thin ViewModel that wires it to `Application.getAccount()`, an Activity/Fragment that renders.
  Each screen's ViewModel reacts to `SessionState.SignedOut` it did not cause by opening login
  with `REASON_SESSION_EXPIRED` and leaves the tunnel alone. Screens extend `ui/RouteVpnActivity`
  (edge to edge, `applySystemBarInsets`), use `Theme.RouteVPN` and the `Widget.RouteVPN.*` /
  `TextAppearance.RouteVPN.*` styles, and open each other through `navigation/Navigation`.
  The VPN screen and the menu share the bottom bar `layout/main_tabs` (`ui/MainTabs`: Home,
  Locations, Menu; two activities without a transition, LOCATIONS opens the location sheet over
  the VPN screen through `Navigation.home`). The menu (`accountui/AccountActivity`) is built from
  `layout/menu_row` rows filled by `ui/MenuRow` (icon tile, title, optional subtitle, chevron,
  "opens in browser" or no end icon; only Delete account is a red `danger` row), grouped in cards under section labels (`Widget.RouteVPN.SectionLabel`); `ui/MenuRows`
  decides the dividers and `accountui/MenuLinks` which link rows show. `about/AboutActivity`
  (tagline, website, "© year company") and `about/LicencesActivity` (`res/raw/third_party_licences.txt`)
  hang off it (`about/LicenceText` re-wraps the hard-wrapped licence prose for the screen and keeps
  lists, URLs and copyright lines as they are). Users never see the engine name: no string resource names AmneziaWG
  (`NoEngineNameInUiTextTest`; the licences file is the one exception) and the log viewer shows
  `AmneziaWG/` tags as `RouteVPN/` (`util/LogTags`); code log tags stay `AmneziaWG/<Class>`.
  Split tunnelling is a menu row (On/Off, summary from `splitTunnel.summary`).
  `settings/RouteSettingsActivity` (opened from the menu, `menu_row` rows) holds "add Quick Settings tile" (API 33+, no end icon: it opens a system
  prompt) and the log viewer; no version (the menu shows the app version) and no engine
  version. It has no restore-on-boot switch: with
  GoBackend `UserKnobs.restoreOnBoot` has no effect (see `vpn-lifecycle`). A build without an API has no screens: `LaunchRouter`
  returns `UNAVAILABLE` and the launch screen shows an error and closes.
- Dependencies: `gradle/libs.versions.toml` only. kapt is used for data binding;
  kotlinx.serialization, OkHttp and Retrofit for the RouteVPN API. Every runtime library and Go
  module the app ships is credited in `ui/src/main/res/raw/third_party_licences.txt` (grouped by
  licence, copyright lines taken from the component's own licence files, each licence text
  once); `ThirdPartyLicencesTest` fails when a catalog library or `go.mod` module is missing.

## Rules for new work

1. **Don't rewrite what works.** The RouteVPN screens stay XML until there is a product reason to
   migrate. New screens may use Compose (below); mixing is fine via `ComposeView`. Do not remove
   data binding while `TunnelManager`/`ObservableTunnel` use `BaseObservable`/`BR`.
2. **Layering for new features** (account, subscription, servers):

   ```
   ui (Activity/Fragment or Composable) ─▶ ViewModel (androidx.lifecycle, StateFlow<UiState>)
        ─▶ use case / repository interface (pure Kotlin) ─▶ data sources (API client, DataStore, ConfigStore)
        ─▶ TunnelManager (the only path to the engine)
   ```

   - ViewModels expose immutable `UiState` via `StateFlow`, accept intents/events as functions,
     never hold `Context`/`View`, and do no blocking IO on Main.
   - Repositories return `Result`-style types; map `BackendException`/`BadConfigException`/HTTP
     errors to UI messages in one place (extend `ErrorMessages`, keep strings in resources).
   - Domain/repository code is plain Kotlin and JVM-unit-testable.
3. **DI:** keep manual construction (an `AppContainer` created in `Application`) unless the feature
   set grows enough to justify Hilt; adding Hilt is its own PR and touches every entry point.
4. **Package placement:** new code goes in new packages under `org.amnezia.awg` in `:ui`
   (e.g. `org.amnezia.awg.account`, `.subscription`, `.servers`, `.api`) or in a new module
   (e.g. `:core-api`). Do not put RouteVPN logic into `:tunnel` or upstream classes.
5. **Server selection / AUTO:** model servers as data (id, country, endpoint, load/latency); AUTO
   is a client-side strategy (lowest latency / server recommendation from the API) that yields a
   `Config` for `TunnelManager`. Keep the strategy pure and testable.
6. **Strings:** all user text in resources, no hard-coded UI strings. The app ships English
   (`values/`) and Bengali (`values-bn/`) only (`localeFilters` in `ui/build.gradle.kts`); every
   string needs both. Inherited core strings (errors, tile, log viewer) are in `strings.xml`;
   RouteVPN features use their own `values/strings_<feature>.xml` with a Bengali
   `values-bn/strings_<feature>.xml` next to it.
7. **Lifecycle-aware collection:** `repeatOnLifecycle(STARTED)` in Views,
   `collectAsStateWithLifecycle()` in Compose.

## Jetpack Compose and Material 3

Compose is **not set up yet**. Before adding it:

- Use the vendored `migrate-xml-views-to-jetpack-compose` skill for setup and interop.
- Check the minSdk of the Compose BOM / AndroidX versions you add: recent AndroidX releases have
  raised their minSdk above 21. Raising this app's `minSdk` drops Android 5.x users and is a
  product decision — ask, don't do it silently.
- Kotlin 2.x: enable the `org.jetbrains.kotlin.plugin.compose` plugin (same version as Kotlin);
  add the BOM and libraries through `libs.versions.toml`.
- Material 3 for new Compose screens; match the existing RouteVPN theme colours
  (`colors_routevpn.xml`, brand in `docs/brand`) so XML and Compose screens look consistent.
- State hoisting, stateless composables with previews, `Modifier` as the first optional param.
- Accessibility: content descriptions on the connect button; a country flag next to the
  country's name is decorative (`Widget.RouteVPN.Flag`, not read by TalkBack); touch targets
  ≥ 48 dp; the connect state must not rely on colour alone.
- After Compose lands, the Google `jetpack-compose-performance` skill (not vendored yet) becomes
  relevant.

## Kotlin style

- Follow the existing code: 4-space indent, `val` over `var`, early returns, `when` over chains.
- No `!!` in new code except where the platform guarantees non-null; prefer `requireNotNull` with
  a message.
- Log tags `"AmneziaWG/<Class>"`; never log secrets (see `secure-config-storage`).
- Catch `Throwable` only at boundaries (receivers, top-level launches) and log with
  `Log.getStackTraceString`, as existing code does.

## Before you finish

- `./gradlew :tunnel:testDebugUnitTest :ui:testDebugUnitTest :ui:assembleDebug` passes.
- No changes to `:tunnel` or upstream-headed files unless the task is engine work (the removed
  tunnel UI is the one exception: it stays removed).
- New dependencies justified in the PR (size, licence, minSdk) and added via the version catalog.
