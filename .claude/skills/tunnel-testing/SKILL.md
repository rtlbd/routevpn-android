---
name: tunnel-testing
description: How to test RouteVPN at every level - JVM unit tests for the config parser, instrumented smoke tests, emulator workflow, and real end-to-end tunnel tests against an AmneziaWG server (handshake, traffic, DNS/IPv6 leak, kill switch, reconnection, Always-on) with a manual device matrix. Use when adding or running tests, verifying a tunnel/lifecycle change, debugging "connects but no traffic", or deciding what evidence a PR needs.
---

# Testing RouteVPN, up to a real tunnel

For generic Android test setup (Robolectric, Compose UI tests, screenshot tests, Hilt testing)
use the vendored `testing-setup` skill. This skill covers what exists in this repo and how to prove
a VPN change actually works.

## What exists

| Level | Location | Command | CI |
|---|---|---|---|
| JVM unit | `tunnel/src/test/java/org/amnezia/awg/config/` (`ConfigTest`, `BadConfigExceptionTest`), JUnit 4 | `./gradlew :tunnel:testDebugUnitTest` | `ci.yml` "Unit tests & debug build" |
| JVM unit (app) | `ui/src/test/java/org/amnezia/awg/` — `account/` (API client, session/token refresh, card numbers, token store, debug mock), `auth/` (`AuthFlow` with a fake backend and with `MockBackendInterceptor`), `account/` snapshot (`AccountSnapshotTest`, `AccountSnapshotStoreTest`, `StoredPlanTest`, `ApiHostInterceptorTest` with `MockWebServer` socket policies, `ApiHostsTest`), `vpn/` (`VpnController` with fake ports, `VpnControllerStoredDataTest` (stored copies, quiet offline load, reload on CONNECTED, last server), `ConnectionClockTest`, `LocationListTest` (location sheet: grouping, search, recent), `RouteConfig` key injection, mock end-to-end, `VpnControllerSplitTunnelTest`: the setting reaches the saved config; local region switch: `ServerOrderTest`, `LocalTunnelConfigTest`, `VpnControllerLocalSwitchTest` and `VpnControllerAutoLocalTest` (AUTO without the Core, `SilentServersTest`) with the real `NetworkProfileRepository` and `FakeHandshakes`, a test clock through the controller's `sleep`/`now`, `VpnLocalSwitchMockBackendTest` end to end), `splittunnel/` (`SplitTunnelRules`, store on a temp DataStore, applier writes/debounce/flush/up/down/failure, removed-app maintenance without reconnects, `InstalledAppsConfigStore` incl. write-back, the screen's rules `SplitTunnelScreen` (incl. Bengali/accents in search) and controller with fakes, `AppCatalogRules`), `accountui/` (sign-out order, delete account, menu links), `appinfo/` (parser, store, repository), `about/` (About content, licences file lists every catalog library and Go module), `util/LogTags`, `ui/CountryFlagsTest` (every ISO country has a flag file, API 21-safe), `account/store/SelectedLocationStoreTest`, `ui/NoEngineNameInUiTextTest` (no string or layout text names AmneziaWG), JUnit 4 + OkHttp `MockWebServer`, `runBlocking` (no coroutines-test) | `./gradlew :ui:testDebugUnitTest` | `ci.yml` "Unit tests & debug build" |
| Go | `tunnel/tools/libwg-go` (`dnshook/dnshook_test.go`: packets in and out of the DNS hook) | `scripts/ci/go-checks.sh` | `ci.yml` "Go checks (libwg-go)" |
| Instrumented smoke | `ui/src/androidTest/java/org/amnezia/awg/SmokeTest.kt` (package id, `libwg-go.so` loads, parse/serialise on device, launcher is `LaunchActivity`, signed out it opens the login screen with the debug mock, the tile long-press (`QS_TILE_PREFERENCES`) resolves to `LaunchActivity`, `settings/RouteSettingsActivity` starts and shows no version or engine name, the menu layout is titled "Menu", `about/AboutActivity` opens with its licences row and copyright line, `about/LicencesActivity` lists the bundled file, the VPN and menu layouts inflate with the bottom bar, `splittunnel/SplitTunnelActivity` lists at least one app with split tunnelling on (the test restores the setting), no `CAMERA` permission, no remote-control receiver or `CONTROL_TUNNELS` permission). Does **not** bring a tunnel up. | `./gradlew :ui:connectedDebugAndroidTest` | `emulator.yml` (manual dispatch, API `[21,23,24,26,29,34]`), runs `scripts/ci/emulator-run.sh` (`MODE=screenshots` saves the login screen only) |
| Release tooling | `scripts/ci/test_release_tool.py`, `test_play_publish.py` | `python3 scripts/ci/test_release_tool.py` | `ci.yml` |

The `ui` JVM tests cover plain-Kotlin code only; there is no Robolectric. `android.util.Log` is a silent
stand-in (`ui/src/test/java/android/util/Log.java`), and `RouteTunnelTest` runs `RouteTunnel` and
`RouteTunnelGateway` over a fake `TunnelOperations` (what they need of `TunnelManager`). Keep new app logic
Android-free so it can be tested there, and add Robolectric only when a change needs it, in its own
PR, with the dependency added to `gradle/libs.versions.toml`.

## Unit-test rules

- Every parser/serialiser change: add cases to `ConfigTest` (round-trip `parse → toAwgQuickString
  → parse`, and `toAwgUserspaceString` contents) and to `BadConfigExceptionTest` for rejects.
- Use documentation IP ranges (`192.0.2.0/24`, `2001:db8::/32`) and throw-away keys. Never commit a
  config that works against a real server.
- New app logic (API client, subscription state, server selection/AUTO) belongs in plain Kotlin
  classes with injected dependencies so it is JVM-testable without Android.

## Real tunnel test (end-to-end)

A tunnel test needs: a reachable AmneziaWG server, a client config for it, VPN consent, and a way
to check traffic. Keep server configs **out of git**.

The app has **no config import** any more (no QR scanner, no file/zip import, no tunnel editor),
and on start it deletes every tunnel except the RouteVPN-owned "RouteVPN" tunnel. So there are two
ways to get a working tunnel onto a device:

- **App end-to-end (preferred for app/lifecycle changes): the RouteVPN account flow.** Build the
  debug app against a test/staging RouteVPN Core whose regions point at your test AmneziaWG server
  (`./gradlew :ui:installDebug -ProutevpnApiBaseUrl=https://<staging-core>`; `http://` is accepted
  only for localhost). Sign in with a test account that has an active plan, pick the test location
  and tap Connect: the app creates the device key, calls `/vpn/config`, builds the config with
  `RouteConfig` and brings "RouteVPN" up through `TunnelManager`. Never use production user
  accounts. The in-app mock API (`-ProutevpnApiBaseUrl=`) returns placeholder configs: good for
  UI and flow tests, but it cannot pass traffic.
- **Engine-only instrumented test:** push a client config to the device (below) and drive
  `GoBackend` or `TunnelManager` from the test. Use a tunnel name other than "RouteVPN" and delete
  it at the end; a leftover would be removed by `LegacyTunnelCleanup` at the next app start anyway.

### 1. Test server

Use a dedicated test server (never production users' servers) running `amneziawg-go` +
`amneziawg-tools` with the same AWG parameters (`Jc`, `Jmin`, `Jmax`, `S1`–`S4`, `H1`–`H4`, `I1`–`I5`)
as the client config. For the emulator a server on the host is reachable at `10.0.2.2`; for a
physical device use a LAN or public test host. Mismatched AWG parameters show up as "no
handshake", which is a useful negative test.

### 2. Engine-only: get the config onto the device without committing it

```sh
adb push /secure/path/test-client.conf /data/local/tmp/awg-e2e.conf
adb shell appops set io.routedns.awg.debug ACTIVATE_VPN allow   # pre-grant VPN consent (debug/test devices only)
```

In an instrumented test read it through the shell (the app cannot read `/data/local/tmp` directly):

```kotlin
val pfd = InstrumentationRegistry.getInstrumentation().uiAutomation
    .executeShellCommand("cat /data/local/tmp/awg-e2e.conf")
val text = ParcelFileDescriptor.AutoCloseInputStream(pfd).bufferedReader().readText()
assumeTrue("no e2e config on device", text.isNotBlank())   // skip, not fail, when absent
val config = Config.parse(text.byteInputStream())
```

Gate such tests with `assumeTrue` (or a custom `@E2E` annotation + instrumentation argument filter)
so `connectedDebugAndroidTest` stays green on machines without a server.

### 3. Assertions

Through the app: the VPN screen's Connect button (the account flow above). In an instrumented
test: the same API the app uses (`Application.getTunnelManager()` `.create(...)` /
`setTunnelState(UP)`), or `GoBackend` directly for engine-only tests. The app always uses
`GoBackend`; `AwgQuickBackend` (root) is not reachable from the app.

- **Handshake:** poll `backend.getStatistics(tunnel)` until `stats.peer(key).latestHandshakeEpochMillis > 0`
  (timeout ~15 s). `totalRx()/totalTx()` must grow after traffic. (`Statistics.isStale()` only means the snapshot is older than 900 ms; it says nothing about the handshake.)
- **Traffic goes through the tunnel:** fetch an IP-echo endpoint on the test server (or one you
  control) and compare with the server's public IP. Don't depend on third-party services in CI.
- **DNS leak:** with `DNS =` set, resolve a name that only the tunnel's resolver answers (e.g. a
  split-horizon name on the test server). Without `DNS =`, the test should demonstrate the leak.
- **Encrypted DNS:** with a DoT or DoH choice the test server's plain DNS (port 53) must see no
  query except the encrypted server's own name; look a name up twice (cache), a blocked one, one with
  a large answer, and one after the server closed its idle connection; a server with the wrong
  certificate must make lookups fail, not fall back. Repeat with "only selected apps".
- **IPv6 leak:** with `AllowedIPs = 0.0.0.0/0` only, IPv6 must be blocked (single-peer `/0` rule in
  `GoBackend`); with `0.0.0.0/0, ::/0` it must go through the tunnel.
- **Down:** after `setTunnelState(DOWN)`, `getRunningTunnelNames()` is empty and the VPN icon goes
  away (`dumpsys connectivity | grep -i vpn`).
- **Bad config:** wrong AWG `H1` → no handshake within timeout, app state stays "Connecting",
  no crash.

### 4. Lifecycle scenarios (manual or UI Automator)

| Scenario | How | Expect |
|---|---|---|
| First consent | fresh install, tap connect | system dialog → connected; deny → `VPN_NOT_AUTHORIZED` message |
| Consent revoked | `adb shell appops set <pkg> ACTIVATE_VPN deny` | clean error, no loop |
| Network switch | `adb shell svc wifi disable` / `enable`, `svc data disable/enable` | `Application.onNetworkChange` reconnects; handshake resumes |
| Airplane mode | `adb shell cmd connectivity airplane-mode enable/disable` | no crash, reconnect after enable |
| Another VPN takes over | start another VPN app | our tunnel DOWN, no reconnect storm |
| Always-on + lockdown | Settings → Network → VPN → gear → Always-on + Block connections without VPN | boot connects; when down, no traffic (kill switch) |
| Reboot | `adb reboot` with Always-on | tunnel restored via `AlwaysOnCallback` |
| Doze | `adb shell dumpsys deviceidle force-idle` then `unforce` | tunnel alive or recovers |
| Quick tile | add it (Settings → "Add to Quick Settings" on API 33+, or edit the system tiles); tap with RouteVPN connected once before; long press | tap toggles the "RouteVPN" tunnel (consent through `TunnelToggleActivity` if needed); before the first connect it opens the app; long press opens the app |
| Restore after restart | connect, `adb reboot` (without Always-on); then disconnect, `adb reboot` | connected before: connects after boot (`BOOT_COMPLETED` starts the process and `TunnelManager.onTunnelsLoaded` calls the forced `restoreState(true)`); disconnected before: stays off |
| Update from a version with the classic screens | install the last release, import a tunnel by QR/file, connect "RouteVPN", install the new build | imported tunnels are gone, "RouteVPN", session and settings stay |
| No remote control | `adb shell am broadcast -a org.amnezia.awg.action.SET_TUNNEL_UP --es tunnel RouteVPN <pkg>` | nothing happens (no receiver) |
| Split tunnelling, exclude | Menu → Split tunnelling → on, "Selected apps bypass VPN", pick a browser; connect; open an IP-echo page in it and in another browser | the picked one shows the phone's own IP, the other the server's |
| Split tunnelling, include | "Only selected apps use VPN", pick one browser | only that browser shows the server's IP; with no app picked the warning shows and every app uses the VPN |
| Change while connected | toggle an app while connected, wait ~2 s (or leave the screen) | one reconnect, snackbar/toast "Saved. RouteVPN reconnected…"; while disconnected: "Saved…", no connect |
| Removed app | pick an app, `adb uninstall <that package>`, connect (also by tile and with Always-on after `adb reboot`) | connects; the app is gone from the lists (`PackageRemovedReceiver`, start-up cleanup); uninstalling it while connected causes no reconnect |
| Archived / keep-data removal | while connected, archive a picked app (Android 15, `adb shell pm archive <pkg>`) or `adb uninstall -k <pkg>`; then tap the tile off and on, and switch Wi-Fi ↔ mobile | no reconnect at the removal; the tile and the network reconnect bring the tunnel up; the app stays picked and is used again once restored |
| Lockdown + split tunnelling | Always-on + "Block connections without VPN", exclude a browser | that browser has no network (the screen's note says so) |
| Local region switch | connect once (the profile is fetched after it), choose another region, then read `RouteVPN/VpnController` in the log viewer; repeat with Always-on + lockdown, and with a region whose servers are unreachable (e.g. block their UDP port on the router) | `Connect: path=local …` and CONNECTED with no `POST vpn/connect`; with lockdown a short block during the rebuild, no leak; unreachable: 3 s per server, the previous region back, then `path=core reason=local_failed` |
| Local AUTO connect | with AUTO and a profile that has `auto_rank`: disconnect, connect; repeat with the first server's UDP port blocked, then connect again; repeat in airplane mode, with Always-on + lockdown, and after switching Wi-Fi ↔ mobile | `Connect: path=local …` with no `POST vpn/connect`; blocked: the next server after 3 s, and the next connect starts with it; airplane mode: the saved config or the error at once |

Logs: `adb logcat -s AmneziaWG/GoBackend:* AmneziaWG/TunnelManager:* AmneziaWG/Application:* AmneziaWG/NetworkState:* "AmneziaWG/<tunnel-name>:*"`
(the Go engine logs under `AmneziaWG/<tunnel-name>`; crashes under `AmneziaWG/Stacktrace`).

### 5. Device matrix for release candidates

Minimum: API 21 (minSdk), 26, 29 (Always-on query APIs), 33/34 (notification permission, FGS
changes), 36 (target), at least one physical arm64 phone on cellular, one 32-bit `armeabi-v7a`
device or emulator image, and an x86_64 emulator. Run the release (minified) build at least once:
R8 issues only appear there.

## CI notes

- `emulator.yml` is manual (`workflow_dispatch`) and does not need secrets. Keep it that way.
- If you add an E2E job, run it only on `workflow_dispatch` in a protected GitHub Environment,
  store the client config as a base64 secret, write it with `umask 077` to a temp file, `adb push`
  it, delete it in an `always()` step, and never `cat`/echo it. Do not run it on `pull_request`
  from forks.

## Evidence a PR needs

- Parser/engine change: unit tests + `go-checks.sh` + a real handshake on one device.
- Lifecycle change: the relevant rows of the scenario table, with logcat excerpts (redacted).
- UI-only change: screenshots (`MODE=screenshots scripts/ci/emulator-run.sh` or the emulator
  workflow) and smoke tests.
