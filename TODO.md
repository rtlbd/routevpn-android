# RouteVPN for Android: features, gaps and roadmap

What the app does today, what is missing, and what to build next, in priority order. Keep this
file current: tick items off when they ship and add the pull request number.

Legend: **App** = Android work only · **Backend** = needs a RouteVPN Core change · **Ops** =
release, infrastructure or testing work. Status as of the removal of the inherited tunnel UI
(the RouteVPN screens are the only UI).

---

## 1. What the app has today

### Account and sign-in
- [x] Sign in or register with e-mail + password; e-mail verification code; resend code.
- [x] Sign in with a 12-digit scratch card (Damm check digit, spaces/dashes ignored); redeem a card to extend the plan.
- [x] Forgotten password: reset with an e-mail code.
- [x] Profile (view, edit), sign out, delete account (tunnel down first, then server, then local data).
- [x] Devices list; when the device limit is reached the app opens the list so the user can remove one.
- [x] Session restore at launch; access/refresh tokens, refresh tokens encrypted with an Android Keystore key.

### VPN
- [x] One-button Connect / Cancel / Disconnect, with clear states (off, connecting, on, expired, no plan).
- [x] Locations: **AUTO** (best server) or a country/city (Core regions; regions outside the plan are hidden).
- [x] Connected time and server shown while connected.
- [x] AmneziaWG engine (WireGuard with traffic obfuscation), built with Go 1.26.12.
- [x] The phone's own WireGuard key: the private key is generated and kept on the phone; the server never sends one.
- [x] Fallback to the last saved server config when the API cannot be reached.
- [x] Subscription ended → VPN turned off, "Renew" shown; "update the app" message when the version is too old.

### System integration
- [x] Quick Settings tile (tap toggles RouteVPN; long press opens the app); "Add tile" in Settings on Android 13+.
- [x] Android Always-on VPN support; the tunnel is restored after a reboot or process restart.
- [x] Reconnects when the network changes (Wi-Fi ↔ mobile data).
- [x] Settings screen: Quick Settings tile, view/share logs (the app version is at the bottom of the menu; no engine version).
- [x] English and Bengali.

### Menu, help and about
- [x] Menu behind the VPN screen's hamburger: account and plan card with Renew, Devices, Settings, Log out, Delete account, version.
- [x] FAQ, Support, Privacy Policy and Terms of Service links, set by an admin on the Core (`GET /app/config` `links`); an entry without a link is hidden. Kept for offline use.
- [x] About RouteVPN: tagline from the Core (Bengali when the app is in Bengali), website link, "© year company".
- [x] Open-source licences screen (`res/raw/third_party_licences.txt`): the only place the app names AmneziaWG; the log viewer shows `AmneziaWG/` tags as `RouteVPN/`.

### Security baseline
- [x] HTTPS only (`network_security_config`, no cleartext), backups off, no secrets in logs.
- [x] Exported components limited to the launcher, the tile service and the boot receiver.
- [x] No camera permission, no remote-control intents, no config export.
- [x] CI: unit tests, Go checks (vet, staticcheck, govulncheck), CodeQL, workflow lint, emulator smoke tests (API 21/23/34), signed releases with checksums and SBOM.

---

## 2. Open items already known (finish before Play Store)

| # | Item | Where | Notes |
|---|---|---|---|
| 2.1 | **Certificate pinning**: set `routevpnApiPins` (≥ 2 SPKI pins, e.g. ISRG Root X1 + X2) | App + Ops | Not set yet. A wrong pin locks every user out: test on a debug build first. |
| 2.2 | **New release signing key** | Ops | The current certificate is a test key (see `docs/ci-cd/signing.md`). Must change before Play; users of the test-key build cannot update in place. |
| 2.3 | **Device-bound refresh tokens** (app side) | App | Contract is in the Core docs (P-256 key, `refresh_nonce`, proof on `/auth/refresh`); the app does not send `device_key`/proof yet. |
| 2.4 | **Real-server end-to-end tests** | Ops | Handshake, traffic, DNS and IPv6 leak, kill switch, reconnect, Always-on, reboot (see the `tunnel-testing` skill). Nothing has been tested against the live Core yet. |
| 2.5 | **Login error messages** | App | Plan agreed in principle: neutral message for wrong e-mail/card ("Email or card number is not correct"), a separate one for an expired card, never show raw server text. Confirm which error code the Core sends for a bad card. |
| 2.6 | **Verify the app against the Core** | App + Backend | Attach the backend repository and check every endpoint the app calls against the real responses. |
| 2.7 | **Upgrade test from 1.0.8** | Ops | On a phone with old imported tunnels: they are deleted, RouteVPN still connects. On a rooted phone that used kernel mode: the kernel tunnel is brought down (one root prompt). Not tested on a rooted device yet. |
| 2.8 | **Bengali review** | App | `ui/src/main/res/values-bn/strings.xml` (56 engine/config messages) was machine-written; have a native speaker read it. |
| 2.9 | **Go 1.27** | App | Move the engine to Go 1.27.x once govulncheck (and staticcheck built with Go 1.27) can load Go 1.27's standard library. |
| 2.10 | **Lint** | App | 5 old `NewApi` errors (QuickTileService in the manifest, TunnelToggleActivity on minSdk 21) and 11 old unused resources. Fix, then make lint a required check. |
| 2.11 | **"Restore after restart" switch** | App (decision) | There is none: GoBackend restores the running tunnel at every process start (upstream `TunnelManager` behaviour). An off switch needs a TunnelManager change. Decide whether users need it. |
| 2.12 | **GPL source for amneziawg-tools** | Ops + legal | The APK ships `libwg.so` and `libwg-quick.so` built from amneziawg-tools (GPL-2.0); the licences screen credits them and points at the upstream source. GPL-2.0 asks for the corresponding source (or a written offer) with each release. Decide: publish the exact source with releases, or stop packaging the two programs (only `KernelTunnelShutdown` still uses them, once, for users of the removed kernel mode). |
| 2.13 | **Fill in the links on the Core** | Ops (admin) | FAQ, Support, Privacy Policy, Terms of Service, Website, Renew and the taglines come from the admin area (`/admin/app-info`). Until they are set, the app hides those entries (HELP disappears). Set them before the release. |
| 2.14 | **Keep the licences file current** | App | `ThirdPartyLicencesTest` checks the direct catalog libraries and `go.mod` modules; a new transitive library (see `:ui:writeReleaseDependencies`) must be added by hand, with its copyright line from its own licence file. |
| 2.15 | **Screenshots of the new menu and About** | App | Not captured yet: run the emulator workflow (or a device) and attach Menu (with and without links), About and licences in English and Bengali to the PR. |

---

## 3. Missing for a full-featured VPN

### 🔴 Must have (every major VPN app has these)
- [ ] **Kill switch, made visible** (App): Android implements it as Always-on + "Block connections without VPN". Add a screen that explains it, opens the system VPN settings, and shows whether it is on. Detect lockdown and explain why the internet stops when the VPN is off.
- [ ] **Persistent notification** (App): status, server, connected time and a Disconnect action while connected. Also lowers the chance that the system kills the VPN process.
- [ ] **Split tunnelling (per-app)** (App): choose apps that bypass the VPN (banking, local apps) or apps that only use it. The engine already supports `IncludedApplications`/`ExcludedApplications`; only a RouteVPN screen and storage are missing.
- [ ] **Connection health and failover** (App + Backend): detect "connected but no handshake/traffic" and reconnect, or move to another server in the same region; show "reconnecting".
- [ ] **Leak protection checks** (App + Ops): IPv6 routes when the server has no IPv6, DNS only through the tunnel, verified on real servers.

### 🟡 Should have (what makes a VPN feel complete)
- [ ] **Auto-connect rules** (App): connect on untrusted Wi-Fi, on mobile data, or always on app start; trusted Wi-Fi list.
- [ ] **Better server list** (App + Backend): ping/latency or load per location, favourites, search, recently used.
- [ ] **Traffic statistics** (App): download/upload totals and current speed (the engine reports rx/tx bytes).
- [ ] **DNS options** (Backend + App): ad, tracker and malware blocking through the server's DNS; custom DNS for advanced users.
- [ ] **In-app payment and renewal** (App + Backend): bKash/Nagad and/or Google Play Billing, plan comparison, receipts; reminders before the plan expires.
- [ ] **Censorship resistance** (Backend + App): fallback ports and transports when UDP is blocked (e.g. TCP/TLS wrapping), automatic retry on another port.
- [ ] **Notifications** (App + Backend): plan expiring, payment received, new device signed in.
- [ ] **Onboarding and help** (App): first-run guide (VPN permission, kill switch, tile), send logs to support from the app. (FAQ and Support links are in the menu.)
- [ ] **Crash reporting without tracking** (App + Ops): self-hosted or privacy-preserving, opt-in, no traffic data.
- [ ] **App lock** (App, optional): PIN/biometric to open the app on shared phones.

### 🟢 Nice to have (premium / later)
- [ ] **Multi-hop (double VPN)**, **dedicated IP**, **port forwarding** (Backend + App).
- [ ] **Android TV** and tablet layouts, home-screen widget (App).
- [ ] **Referral and family plans** (Backend + App).
- [ ] **More languages** (App): only after English and Bengali are complete and reviewed.
- [ ] **Trust**: public no-logs policy page, independent audit (Ops). (The privacy policy and terms open from the menu once the Core has their links.)
- [ ] **Other platforms**: iOS, Windows, macOS, Linux clients (separate projects).

---

## 4. Recommended order

1. **Before Play Store**: 2.1 pins, 2.2 signing key, 2.4 real-server tests, 2.7 upgrade test, 2.5 login messages, 2.8 Bengali review, 2.12 GPL source, 2.13 links on the Core.
2. **First feature release**: kill switch screen, persistent notification, split tunnelling.
3. **Reliability**: connection health/failover, leak checks, traffic statistics, 2.3 device-bound tokens.
4. **Growth**: in-app payment and expiry reminders, better server list, auto-connect rules, onboarding/help.
5. **Backend-heavy**: DNS filtering, censorship-resistant transports, multi-hop, dedicated IP.
6. **Housekeeping**: 2.9 Go 1.27, 2.10 lint as a required check, 2.11 restore switch decision.
