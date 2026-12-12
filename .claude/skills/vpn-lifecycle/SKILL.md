---
name: vpn-lifecycle
description: Android VpnService lifecycle for RouteVPN - VPN consent, connect/disconnect, connection status, Always-on VPN and kill switch (lockdown), auto-connect on boot, reconnection on network change, DNS, MTU, routing, split tunnelling, Quick Settings tile, remote-control intents, battery behaviour. Use when building or changing anything that starts, stops, restores or reconnects a tunnel, or that touches routes, DNS, MTU or per-app VPN rules.
---

# VPN lifecycle (RouteVPN)

Read `amneziawg-engine` first for the engine internals. This skill covers how the *app* drives the
engine and how Android's VPN platform features fit in. It describes the code as it is; extend it,
do not restructure it.

## Who does what today

| Concern | Code | Behaviour |
|---|---|---|
| Backend choice | `Application.determineBackend()` | `AwgQuickBackend` if the user enabled the kernel module, root works and the kernel supports it; otherwise `GoBackend` (normal case). |
| Single entry point for state | `TunnelManager.setTunnelState(tunnel, state)` | Runs `Backend.setState` on `Dispatchers.IO`, updates `ObservableTunnel`, remembers `lastUsedTunnel`, persists running set via `saveState()`. **All UI/tile/intent paths must go through this.** |
| Connection status | `TunnelManager.setupStatusCallbacks()` + `GoBackend.launchStatusJob()` | `State.UP` = interface up; `ConnectionStatus.CONNECTED` only after the first handshake. Show "Connecting…" until then. |
| VPN consent | `TunnelToggleActivity`, `BaseFragment`/`TunnelListFragment` | `GoBackend.VpnService.prepare(ctx)` returns an Intent → launch it, retry only on `RESULT_OK`. Backend throws `VPN_NOT_AUTHORIZED` if skipped. |
| Always-on VPN | `GoBackend.VpnService.onStartCommand` → `AlwaysOnCallback` → `TunnelManager.restoreState(true)` | System starts the service with no component from our package; the app re-ups the previously running tunnels. |
| Boot restore | `BootShutdownReceiver` | Only acts for `AwgQuickBackend`; for `GoBackend`, boot connect is delegated to Android's Always-on VPN. `restoreState(false)` respects `UserKnobs.restoreOnBoot`. |
| Network change | `util/NetworkState.kt` → `Application.onNetworkChange()` | On Wi-Fi ↔ cellular switch, toggles every UP tunnel DOWN → 500 ms → UP. Ignores `NONE` (waits for the next network). |
| Quick tile | `QuickTileService` | Toggles `lastUsedTunnel`; falls back to `TunnelToggleActivity` for consent. |
| RouteVPN tunnel | `vpn/RouteTunnel`, `vpn/RouteTunnelGateway`, `vpn/VpnController`, `accountui/SignOutUseCase` | One tunnel named `RouteVPN`, saved through `TunnelManager.create`/`setTunnelConfig` so Always-on, boot restore and the tile reuse the last config offline. It counts as ours only with the `TunnelOwnershipStore` mark (account DataStore): a user tunnel already named `RouteVPN` is renamed (`RouteVPN-old…`), never overwritten. `VpnController` (plain Kotlin) runs connect: consent first (screen), device key → `/vpn/config` → `RouteConfig` → save → `RouteTunnel.up`; save + up are `NonCancellable`. If the API is unreachable (offline, or lockdown while down) it brings the saved config up. On open, an ended plan brings a running tunnel down with a notice. A refused refresh token (`SessionState.SignedOut`) only opens login; the tunnel is left running. A 401 while the session still exists (refresh failed: offline, 5xx, 429) is a Retry, not a logout. Sign-out cancels a connect in flight and `startTunnel` re-checks the session before save and up. Logout (`SignOutUseCase`): tunnel DOWN first, then server logout, then tunnel/config (plus renamed copies holding the device key), running set, device key and location are removed; delete account calls the server first (lockdown) and cleans up only on success. |
| Remote control | `TunnelManager.IntentReceiver` | `REFRESH_TUNNEL_STATES` always; `SET_TUNNEL_UP/DOWN` (extra `tunnel`) only if `UserKnobs.allowRemoteControlIntents` and the caller holds `${applicationId}.permission.CONTROL_TUNNELS`. Action strings are `org.amnezia.awg.action.*`; keep them stable (third-party automation depends on them). |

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

- Persisted intent: `UserKnobs.runningTunnels` (`enabled_configs`) + `restoreOnBoot` +
  `lastUsedTunnel`. Reuse these; do not add parallel flags.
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
- **Routes:** every peer's `AllowedIPs` becomes `addRoute`. To exclude LAN, use a computed
  AllowedIPs set (the editor's "exclude private IPs" logic in `ui/.../viewmodel/PeerProxy.kt`).
  `excludeRoute()` (API 33+) is not used by the engine; do not add it without a minSdk-safe fallback.
- **Split tunnelling:** `IncludedApplications` *or* `ExcludedApplications`, never both (parser
  rejects it). Never exclude the app itself from a full tunnel unless the API traffic must bypass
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
