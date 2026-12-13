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
| Network change | `util/NetworkState.kt` → `Application.onNetworkChange()` | On Wi-Fi ↔ cellular switch, toggles every UP tunnel DOWN → 500 ms → UP. Ignores `NONE` (waits for the next network). |
| Quick tile | `QuickTileService` (+ `widget/SlashDrawable` icon below API 28) | Tap toggles `lastUsedTunnel` (the "RouteVPN" tunnel, the only one left) through `ObservableTunnel.setStateAsync` → `TunnelManager.setTunnelState`; falls back to `TunnelToggleActivity` for consent. No tunnel yet (signed out, never connected) → opens `LaunchActivity`. Long press (`QS_TILE_PREFERENCES`) opens `LaunchActivity`. Settings offers "add tile" on API 33+ (`StatusBarManager.requestAddTileService`). |
| RouteVPN tunnel | `vpn/RouteTunnel`, `vpn/RouteTunnelGateway`, `vpn/VpnController`, `accountui/SignOutUseCase` | One tunnel named `RouteVPN`, saved through `TunnelManager.create`/`setTunnelConfig` so Always-on, boot restore and the tile reuse the last config offline. It counts as ours only with the `TunnelOwnershipStore` mark (account DataStore): an old user tunnel already named `RouteVPN` is never adopted: `save` deletes it (as `LegacyTunnelCleanup` does). `save`, `delete` and the cleanup share `RouteTunnel.lock`. `VpnController` (plain Kotlin) runs connect: consent first (screen), device key → `/vpn/config` → `RouteConfig` → save → `RouteTunnel.up`; save + up are `NonCancellable`. If the API is unreachable (offline, or lockdown while down) it brings the saved config up. On open, an ended plan brings a running tunnel down with a notice. A refused refresh token (`SessionState.SignedOut`) only opens login; the tunnel is left running. A 401 while the session still exists (refresh failed: offline, 5xx, 429) is a Retry, not a logout. Sign-out cancels a connect in flight and `startTunnel` re-checks the session before save and up. Logout (`SignOutUseCase`): tunnel DOWN first, then server logout, then tunnel/config (plus renamed copies holding the device key), running set, device key and location are removed; delete account calls the server first (lockdown) and cleans up only on success. |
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
- Reconnect must stay idempotent and serialised. Reuse `TunnelManager.setTunnelState`; do not call
  `Backend.setState` from new code paths. If you add retry/backoff, cancel it when the user taps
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

- **DNS:** comes only from `Interface.DNS`. Without DNS servers, Android keeps using the
  underlying network's resolver → DNS leak. Server-provided configs must include DNS. Private DNS
  (DoT) set by the user still applies on top of the VPN.
- **MTU:** `Interface.MTU`, default 1280 in `GoBackend` (safe for IPv6 and most mobile networks).
  AmneziaWG junk/padding (`Jc`, `S1`–`S4`) does not change the inner MTU, but large `S1`/`S2`
  values add bytes to handshake packets; if handshakes fail only on some networks, test lower MTU
  (1280 → 1200) before touching AWG parameters.
- **Routes:** every peer's `AllowedIPs` becomes `addRoute`. Routes come from the server config
  (`/vpn/config`); to exclude LAN, the server (or `RouteConfig`) must send a computed AllowedIPs
  set (the upstream editor's "exclude private IPs" list, removed with the editor, is the model).
  `excludeRoute()` (API 33+) is not used by the engine; do not add it without a minSdk-safe fallback.
- **Split tunnelling:** `IncludedApplications` *or* `ExcludedApplications`, never both (parser
  rejects it). There is no app picker in the app any more; a split-tunnelling feature needs a new
  RouteVPN screen. Never exclude the app itself from a full tunnel unless the API traffic must bypass
  the VPN by design (document why).
- **Metered/underlying networks:** `setMetered(false)` and `setUnderlyingNetworks(null)` are
  intentional upstream choices; leave them.

## Battery and memory

- No polling loops in app code; the engine's status thread stops after the first handshake.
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
- [ ] API 21, 29 (isAlwaysOn), 33+ (notifications permission), 36.
