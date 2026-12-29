---
name: vpn-lifecycle
description: Android VpnService lifecycle for RouteVPN - VPN consent, connect/disconnect, connection status, Always-on VPN and kill switch (lockdown), auto-connect on boot, reconnection on network change, DNS, MTU, routing, split tunnelling, Quick Settings tile, restore after restart, battery behaviour. Use when building or changing anything that starts, stops, restores or reconnects a tunnel, or that touches routes, DNS, MTU or per-app VPN rules.
---

# VPN lifecycle (RouteVPN)

Read `amneziawg-engine` first for the engine internals. This skill covers how the *app* drives the
engine and how Android's VPN platform features fit in. It describes the code as it is; extend it,
do not restructure it.

## Who does what today

| Concern | Code | Behaviour |
|---|---|---|
| Backend | `Application.createBackend()` | Always `GoBackend` (userspace, `VpnService`). `AwgQuickBackend` (root + kernel module) stays in `:tunnel` but the app never selects it; there is no kernel-module or tools-installer setting. |
| Single entry point for state | `TunnelManager.setTunnelState(tunnel, state)` | Runs `Backend.setState` on `Dispatchers.IO`, updates `ObservableTunnel`, remembers `lastUsedTunnel`, persists running set via `saveState()`. **All UI/tile/intent paths must go through this.** |
| Connection status | `TunnelManager.setupStatusCallbacks()` + `GoBackend.launchStatusJob()` | `State.UP` = interface up; `ConnectionStatus.CONNECTED` only after the first handshake. Show "Connecting…" until then. |
| VPN consent | `vpn/VpnActivity` (connect button, through `VpnController`), `activity/TunnelToggleActivity` (tile) | `GoBackend.VpnService.prepare(ctx)` returns an Intent → launch it, retry only on `RESULT_OK`. Backend throws `VPN_NOT_AUTHORIZED` if skipped. |
| Always-on VPN | `GoBackend.VpnService.onStartCommand` → `AlwaysOnCallback` → `TunnelManager.restoreState(true)` | System starts the service with no component from our package; the app re-ups the previously running tunnels. |
| Restore after restart | `TunnelManager.onTunnelsLoaded` → `restoreState(true)`; `BootShutdownReceiver` | Process start (including the one `BOOT_COMPLETED` causes) re-ups the tunnels in `UserKnobs.runningTunnels` (forced) if VPN consent was already given; it can never show the consent dialog. `BootShutdownReceiver` returns at once unless the backend is `AwgQuickBackend`, which the app never selects, so its shutdown save and `restoreState(false)` never run: it only wakes the process at boot. The running set is saved by `TunnelManager.setTunnelState` (and `LegacyTunnelCleanup`). `UserKnobs.restoreOnBoot` has no effect and there is no setting for it (the old settings screen hid it with GoBackend too). Android's Always-on VPN is the reliable boot connect and the only kill switch. Adding a real on/off switch means changing the forced restore in `TunnelManager`: lifecycle work with its own tests. |
| Network change | `util/NetworkState.kt` → `Application.onNetworkChange()` → `RouteTunnel.reconnect` | On Wi-Fi ↔ cellular switch, toggles every UP tunnel DOWN → 500 ms → UP under `RouteTunnel.lock` (skipped if it is no longer up once the lock is held). Ignores `NONE` (waits for the next network). Also asks `NetworkProfileRefresher.onNetworkChange` for a fleet profile refresh 5 s later (read-only, never touches the tunnel). |
| Quick tile | `QuickTileService` (+ `widget/SlashDrawable` icon below API 28) | Tap toggles `lastUsedTunnel` (the "RouteVPN" tunnel, the only one left) through `RouteTunnel.toggle` (under `RouteTunnel.lock`; the direction comes from the state the tile showed) → `ObservableTunnel.setStateAsync` → `TunnelManager.setTunnelState`; falls back to `TunnelToggleActivity` (same call) for consent. No tunnel yet (signed out, never connected) → opens `LaunchActivity`. Long press (`QS_TILE_PREFERENCES`) opens `LaunchActivity`. Settings offers "add tile" on API 33+ (`StatusBarManager.requestAddTileService`). |
| RouteVPN tunnel | `vpn/RouteTunnel`, `vpn/RouteTunnelGateway`, `vpn/VpnController`, `accountui/SignOutUseCase` | One tunnel named `RouteVPN`, saved through `TunnelManager.create`/`setTunnelConfig` so Always-on, boot restore and the tile reuse the last config offline. It counts as ours only with the `TunnelOwnershipStore` mark (account DataStore): an old user tunnel already named `RouteVPN` is never adopted: `save` deletes it (as `LegacyTunnelCleanup` does). `save`, `putBack`, `setApps`/`dropMissingApps` (split tunnelling), `up`, `down`, `toggle` (tile), `reconnect` (network change), `delete` and the cleanup share `RouteTunnel.lock`, because `GoBackend.setState` is not synchronised (two transitions at once can end in the wrong state or leak an engine handle); only `TunnelManager.restoreState` (Always-on, restore at process start) runs without it. `VpnController` (plain Kotlin) runs connect: consent first (screen), then for a specific region with a usable fleet profile (`NetworkProfileRepository`: enabled, this device, not expired, servers in the region; the device's first connect only after "prepare at sign-in": `ConnectPreparer`, which never touches the tunnel) the **local switch** (ADR-0048 Phase 4): servers in `ServerOrder` (SHA-256 rendezvous of device id + server key), config from `LocalTunnelConfig` (profile address/DNS/MTU, the server's own obfuscation, no PSK) through `RouteConfig.build`, save → up, then 3 s for a handshake on that peer (`HandshakeProbe` = `RouteTunnelGateway`'s per-peer statistics; older handshakes do not count) → next server → put the previous config back → `refresh(SWITCH_FAILED)` → one more round unless it answered "no profile" (`NOT_AVAILABLE`/`NO_DEVICE`/`UNAUTHENTICATED`) → previous config back → the Core path. The profile comes from `profileForSwitch()` (kill switch: with `features.local_switching` off, only a profile confirmed within 15 min, else one non-forced refresh decides). At a process start the flag is the stored last answer (at most 7 days old) until `/app/config` answers. **AUTO** connects locally the same way when the profile has the Core's order (`auto_rank`): `ServerOrder.auto` (servers silent within the last hour while another one answered last, `VpnSessionMemory.silentServers`), at most 3 servers, no refresh and no second round, `profileForAuto()` (never a request), no server tried without a network (`NetworkPresence`). Disconnect, the tile (`RouteTunnel.switchedOff`), the end of the plan or of the session mid-switch: `RouteTunnel.putBack` brings the tunnel down and saves the pre-switch config again, or deletes the tunnel if there was none or it cannot be stored, so an unverified server is never left running or saved. Closing the screen does not stop a connect (`VpnControllerHost`: one controller per process, handed to the next screen), but with no VPN screen visible it starts nothing more than 60 s after the tap (`stopIfAbandoned`: a frozen process may run again hours later); a killed process leaves the last server saved. Sign-out sets `VpnSessionMemory.signingOut` (`SignOutSteps.beginSignOut`/`endSignOut`) so nothing is applied while the session ends. AUTO without an order or a network, no/expired profile, no server in the region, feature off, unbuildable servers: the Core path at once: device key → `POST /vpn/connect` (+ polling) → `RouteConfig` (+ split-tunnelling line) → save → `RouteTunnel.up`; save + up (and the restore) are `NonCancellable`, the handshake wait and the refresh are cancellable (a new location cancels the switch; `switchOrigin` keeps the pre-switch config so a later Core connect is not sent through an unverified server). Each switch saves a config on a running tunnel, so GoBackend tears the interface down and up (no in-place peer swap: engine work); with Always-on + lockdown that is a short block, not a leak. Outcomes are logged as one `Connect: path=…` line per connect (counts and times, `VpnSessionMemory.switches`; `docs/api/core-api.md`). If the API is unreachable (offline, or lockdown while down) it brings the saved config up. On open the screen shows the plan, regions and last server stored at the previous load (`AccountSnapshotStore`); while something is shown a failed load stays quiet and runs again at the next CONNECTED (lockdown lets the API through only then). A stored plan (`VpnUiState.subscriptionStored`) never disables Connect and never stops a tunnel; only the Core's answer does. On open, an ended plan (from the Core) brings a running tunnel down with a notice. `ConnectionClock` (started by `Application` on `RouteTunnelLink`) keeps `VpnSessionMemory.connectedSince` for a tunnel the tile, Always-on or boot restore started, and drops the API's pooled connections on every tunnel state change. A refused refresh token (`SessionState.SignedOut`) only opens login; the tunnel is left running unless it was started here and its server has not answered yet (`VpnSessionMemory.unanswered`). A 401 while the session still exists (refresh failed: offline, 5xx, 429) is a Retry, not a logout. Sign-out cancels a connect in flight and `startTunnel` re-checks the session before save and up. Logout (`SignOutUseCase`): tunnel DOWN first, then server logout, then tunnel/config (plus renamed copies holding the device key), running set, device key and location are removed (the split-tunnelling setting stays); delete account calls the server first (lockdown) and cleans up only on success. |
| Old tunnels | `vpn/LegacyTunnelCleanup` (started in `Application.onCreate`), rule in `vpn/LegacyTunnels` | After `TunnelManager` has loaded, deletes every tunnel except the RouteVPN-owned "RouteVPN" (QR/file imports from versions with the classic screens, renamed `RouteVPN-old…` copies), bringing a running one down first, then `saveState()`; if the last used tunnel was deleted, RouteVPN becomes the tile's tunnel. Deletes nothing if the ownership mark cannot be read. Before it, `vpn/KernelTunnelShutdown` runs once for users of the removed kernel mode (`enable_kernel_module` knob): a throwaway `AwgQuickBackend` (root) brings their running kernel tunnels down, since GoBackend cannot see them, then the knob is removed. |
| Remote control | none | Removed: no exported `TunnelManager$IntentReceiver`, no `SET_TUNNEL_UP/DOWN`/`REFRESH_TUNNEL_STATES` intents, no `CONTROL_TUNNELS` permission, no "allow remote control" setting. Do not add a tunnel-controlling exported component without a security review (`secure-config-storage`). |

## Kill switch

Android has no app-level API that blocks traffic after the VPN goes away. A real kill switch is
**Always-on VPN + "Block connections without VPN" (lockdown)**, set by the user (or an EMM/DPC) in
system settings.

- Deep-link users there: `startActivity(Intent(Settings.ACTION_VPN_SETTINGS))`.
- Read status (API 29+): `VpnService.isAlwaysOn()` / `isLockdownEnabled()` on the running service.
- Inside the tunnel, `GoBackend` already makes the VPN the only path when there is exactly one peer
  with `0.0.0.0/0` or `::/0` (it does *not* call `allowFamily`, so the uncovered family is blocked).
  For full-tunnel configs always include both `0.0.0.0/0` and `::/0`, otherwise IPv6 leaks.
- With lockdown on, the app's own API calls (login, subscription, server list) are also blocked
  while the tunnel is down. Design the "connect" flow so config fetching works while connected, or
  fetch before enabling lockdown; never call `VpnService.protect()` on arbitrary app sockets to
  bypass it.
- Never claim "kill switch on" in UI unless `isLockdownEnabled()` is true.

## Auto-connect / reconnect rules

- Persisted intent: `UserKnobs.runningTunnels` (`enabled_configs`) + `lastUsedTunnel`
  (`restoreOnBoot` exists but only the `AwgQuickBackend` boot path reads it). Reuse these; do not add parallel flags.
- Reconnect must stay idempotent and serialised. Reuse `TunnelManager.setTunnelState` through a
  `RouteTunnel` method that holds `RouteTunnel.lock`; do not call `Backend.setState` from new code
  paths. If you add retry/backoff, cancel it when the user taps
  Disconnect and when a new network arrives.
- Use exponential backoff with a cap (e.g. 1 s → 30 s) and stop after the user disconnects.
  WireGuard roams by itself; a full DOWN/UP is only needed when the underlying network changes
  family/path or the handshake goes stale (no handshake for > ~180 s, see `getStatistics`).
- Subscription expiry (RouteVPN backend): bring the tunnel DOWN through `TunnelManager`, clear
  `runningTunnels`, and stop auto-reconnect so Always-on does not fight the expiry.
- Never reconnect from a `BroadcastReceiver.onReceive` synchronously; launch on `applicationScope`.

## Foreground service / notification

`GoBackend.VpnService` is a `VpnService` that the system binds while the VPN is established (the
status bar shows the VPN key icon), so today it is not promoted to a foreground service. If you add
a persistent "Connected" notification, post it from the app layer through a normal notification
channel (request `POST_NOTIFICATIONS` on API 33+). Do not add `startForeground()` to the upstream
`GoBackend.VpnService` without checking the API 34+ foreground-service-type rules for VPN apps and
testing on API 34–36.

## DNS, MTU, routing

- **DNS:** comes only from `Interface.DNS`. Settings > DNS (`dns/`: `DnsStore`, `DnsRules`,
  `DnsApplier`) replaces that line: `VpnController` passes every config through `DnsSource` just
  before saving it (which also remembers the servers RouteVPN sent, for "Default"), and a change on
  the screen rewrites the saved config with `RouteTunnel.setDns` (under `RouteTunnel.lock`; an UP
  tunnel reconnects once, 0.7 s after the last tap). The saved config never stays behind the setting:
  `LegacyTunnelCleanup` ends with `DnsApplier.reconcile` at every process start, and the config a
  failed or cancelled local switch puts back goes through `DnsSource.restore`. Public IPv4 addresses only: tunnels carry no
  IPv6, home network addresses are not reachable, and `addDnsServer` throws for loopback. Without
  DNS servers, Android keeps using the underlying network's resolver → DNS leak. Server-provided configs must include DNS. Private DNS
  (DoT) set by the user still applies on top of the VPN.
- **Encrypted DNS (DoT, DoH):** `addDnsServer` takes addresses only, so such a config has
  `DNS = 198.18.0.53` (`DnsProxy.ADDRESS`), which exists nowhere. The engine hook (see
  `amneziawg-engine`) hands the queries to `dns/proxy/DnsProxy`, which asks the server over TLS with
  the app's own sockets, through the tunnel. Rules: a query is never sent in plain (failure =
  SERVFAIL); the server's own name is asked at RouteVPN's DNS servers (`DnsBootstrap`), never through
  the system resolver, which would ask the proxy itself; `DnsStore.active` keeps the server for the
  saved config, so Always-on, boot restore and a failed change still get answers
  (`DnsApplier.start` at process start); switching between two encrypted servers needs no reconnect;
  `AccountContainer.dropApiConnections` also drops the DNS server's connections.
- **MTU:** `Interface.MTU`, default 1280 in `GoBackend` (safe for IPv6 and most mobile networks).
  AmneziaWG junk/padding (`Jc`, `S1`–`S4`) does not change the inner MTU, but large `S1`/`S2`
  values add bytes to handshake packets; if handshakes fail only on some networks, test lower MTU
  (1280 → 1200) before touching AWG parameters.
- **Routes:** every peer's `AllowedIPs` becomes `addRoute`. Routes come from the server config
  (`/vpn/config`); to exclude LAN, the server (or `RouteConfig`) must send a computed AllowedIPs
  set (the upstream editor's "exclude private IPs" list, removed with the editor, is the model).
  `excludeRoute()` (API 33+) is not used by the engine; do not add it without a minSdk-safe fallback.
- **Split tunnelling:** implemented, see the section below. `IncludedApplications` *or*
  `ExcludedApplications`, never both (parser rejects it). Never exclude the app itself from a full
  tunnel unless the API traffic must bypass the VPN by design (document why).
- **Metered/underlying networks:** `setMetered(false)` and `setUnderlyingNetworks(null)` are
  intentional upstream choices; leave them.

## Split tunnelling (per-app)

Package `ui/.../splittunnel/`, wired by `SplitTunnelContainer` (`Application.getAccount().splitTunnel`,
every build). Screen: Menu → "Split tunnelling" (`SplitTunnelActivity`).

- **Setting:** `SplitTunnelStore` in the app's `settings` DataStore (`routevpn_split_tunnel_enabled`,
  `_mode`, `_excluded`, `_included`): on/off, mode EXCLUDE ("selected apps bypass VPN") or INCLUDE
  ("only selected apps use VPN"), one package list per mode. Kept on sign-out. No secrets.
- **Rules (`SplitTunnelRules`, plain Kotlin):** per-app lines the server sends are dropped (like
  `PrivateKey` in `RouteConfig`); off, or nothing usable in the current mode's list, adds nothing
  (every app uses the VPN; the screen warns for an empty include list); otherwise one
  `ExcludedApplications`/`IncludedApplications` line goes into `[Interface]`. Uninstalled (or, on API
  30+, invisible) apps, malformed names and RouteVPN's own package are never listed: GoBackend calls
  `addDisallowedApplication`/`addAllowedApplication` without catching `NameNotFoundException`, so one
  missing app would stop the tunnel from coming up. In INCLUDE mode RouteVPN's own API calls
  therefore go outside the tunnel (as while the VPN is off), except with encrypted DNS: then every
  save in `RouteTunnel` adds RouteVPN to the list (`DnsRules.withOwnApp`), because it asks the DNS
  server for the chosen apps.
- **Connect:** `VpnController` reads `SplitTunnelSource` at every connect and `RouteConfig.build`
  adds the line; the saved config carries it, so the tile, Always-on, restore after restart and the
  network-change reconnect follow the same rules without reading the setting.
- **Change while saved/connected:** the screen hands every change to `SplitTunnelApplier.change`
  (application scope: the DataStore write, then the debounce), so leaving the screen right after a
  tap cannot leave a change stored but never applied. The applier rebuilds the saved config with
  `RouteTunnel.setApps` (under `RouteTunnel.lock`, on `Dispatchers.IO`, through
  `TunnelManager.setTunnelConfig`): an UP tunnel reconnects once, a DOWN one is only saved, no tunnel
  means "next connect". 1.5 s after the last change, or at once when the screen stops (`flush`
  waits for writes in flight and hands back the result of the apply it runs, or of the one already
  running). The screen shows a snackbar (with the reason and Retry); after it is closed, a short
  toast (Android 12+ toasts show two lines). Failures keep the old config. The tile and the
  network reconnect take the same lock; Always-on's `restoreState` does not.
- **Removed apps:** a connect must never fail because a listed app is gone, and a removal never
  reconnects the tunnel.
  - `InstalledAppsConfigStore` wraps `FileConfigStore`: every config load (the forced restore at a
    process start included) leaves out apps that are not installed and writes that back to the
    file, so a later restore cannot bring the old line back.
  - `PackageRemovedReceiver` in the manifest (`PACKAGE_FULLY_REMOVED`, `exported="false"`, also while
    RouteVPN is not running): drops the app from both lists and from the saved config.
  - The same class registered at run time (`RECEIVER_NOT_EXPORTED`, once per process from the
    start-up cleanup, `SplitTunnelContainer.watchRemovedApps`) for `PACKAGE_REMOVED` and
    `EXTERNAL_APPLICATIONS_UNAVAILABLE`: archived apps (Android 15, `EXTRA_REPLACING` +
    `EXTRA_ARCHIVAL`) and `uninstall -k` send no `PACKAGE_FULLY_REMOVED` and cannot be received from
    the manifest on API 26+. Only the saved config changes; the lists keep the app for when it is back.
  - The same runtime receiver gets `PACKAGE_ADDED` (with or without `EXTRA_REPLACING`: unarchiving
    and reinstalling a kept-data app are "replacing") and `EXTERNAL_APPLICATIONS_AVAILABLE`: if the
    setting uses the app, `SplitTunnelMaintenance.onPackagesAvailable` schedules one apply, which
    puts it back into the saved config (a reconnect only if it had been left out). Without this, an
    included app would bypass the VPN after it came back until the next change.
  - Both use `RouteTunnel.dropMissingApps`: re-reads the saved config through
    `InstalledAppsConfigStore` (cache and file), **no engine call**; a running tunnel keeps its old
    rules (a removed app cannot send traffic).
  - Start-up cleanup (`LegacyTunnelCleanup.start` → `SplitTunnelMaintenance.cleanUp`): prunes apps
    gone for good from the lists, drops missing apps from the saved config, then applies the setting;
    that reconnects an UP tunnel only for a stored change that never reached it, not for a removal.
  - Known gap (engine): if a later user change reconnects and the new config fails, GoBackend rolls
    back to the config it was running, which can still name an app removed while connected.
- **Package visibility:** `<queries>` for `MAIN`/`LAUNCHER` (not `QUERY_ALL_PACKAGES`). The screen
  lists launcher apps (`AppCatalog`; preinstalled launcher apps such as Chrome are ordinary apps),
  and with "Show system apps" the other visible apps that request `INTERNET` (tagged "System app"
  when preinstalled).
- **Always-on + lockdown:** apps outside the VPN (excluded apps, or apps not in the include list)
  get no network at all; the screen says so. Never present split tunnelling as a way around
  lockdown.
- **Logs:** counts and exception class names only, never package names.

## Battery and memory

- No polling loops in app code; the engine's status thread stops after the first handshake. The one
  exception is `vpn/TrafficFeed` (download/upload on the VPN screen): the engine has no traffic
  callback, so it reads the counters once a second, only while that screen is visible (collected in
  `repeatOnLifecycle(STARTED)`) and the VPN is connected. Do not collect it anywhere else.
- `PersistentKeepalive` (usually 25 s) is what keeps NAT mappings alive; do not add app-level pings.
- Avoid wake locks and exact alarms for reconnection; rely on `NetworkCallback`.
- Test Doze: `adb shell dumpsys deviceidle force-idle`, then verify the tunnel recovers on unidle.

## Checklist for a lifecycle change

- [ ] Goes through `TunnelManager`, runs on `applicationScope`/`Dispatchers.IO`.
- [ ] Handles `BackendException.Reason` values with `ErrorMessages`, no raw text to users.
- [ ] Consent path tested (first install, after revoke in system settings).
- [ ] Another VPN app taking over → our state goes DOWN, no reconnect storm.
- [ ] Always-on + lockdown on → boot, reconnect, disconnect behave; no leaks (see `tunnel-testing`).
- [ ] Wi-Fi ↔ cellular, airplane mode on/off, Doze.
- [ ] API 21, 29 (isAlwaysOn), 30+ (package visibility for split tunnelling), 33+ (notifications permission), 36.
- [ ] Split tunnelling: both modes on a real server (excluded app bypasses, included-only app
      tunnels), change while connected reconnects once, uninstall a listed app then connect; archive
      a listed app (Android 15) or `adb uninstall -k` it while connected, then use the tile and a
      Wi-Fi ↔ mobile switch: no reconnect at the removal, and both still connect.
