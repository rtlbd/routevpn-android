# Changelog

All notable changes to RouteVPN for Android. The release workflow publishes the section of the
version being released as the GitHub Release notes, so every release needs a `## [x.y.z]` section
here before it is tagged (see `docs/ci-cd/release-process.md`).

The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/).

## [Unreleased]

## [1.3.12]

### Added
- The app knows several addresses of the RouteVPN service. When a network blocks one, it goes on with
  the next by itself, and learns new ones from the service. A payment, a card or a connect is never
  sent twice.
- When no address can be reached, the app looks them up again over encrypted DNS, in case the
  network's DNS gives wrong answers.

### Changed
- Split tunnelling with "only selected apps": RouteVPN's own requests now go through the VPN too, so
  the plan and the locations load where the service is blocked.

## [1.3.11]

### Changed
- With "Auto" selected, the app connects straight to the best server for this phone without asking
  the service first, as it already does for a chosen country, when the service supports it. This
  also works right after opening the app, and while the service cannot be reached. When a server
  does not answer within a few seconds the next one is tried (three at most), and the next Connect
  starts with the one that worked. If none answers, or before the phone has its list of
  servers, it connects as before.
- A connect goes on for up to a minute when you leave the VPN screen, and the screen shows it when you
  come back.

### Fixed
- Switching the VPN off with the Quick Settings tile while it is connecting now stops the connect.
  Before, it could switch itself on again.
- A server that never answered no longer stays selected or running when a connect is cancelled, the
  plan or the login ends, or no server can be reached.
- You stay logged in when the connection drops, the network or VPN changes, or something between
  the phone and the service answers with an error page. Before, the app could log you out with
  "Your session has ended". Now only the service itself can end your login.
- After such a problem the Devices and Menu screens no longer say that your session has ended while
  you are still logged in.
- When the phone's secure storage does not answer for a moment, the app no longer logs you out or
  adds the phone to your account a second time. It tries again, and offers Retry if that fails.
- Logging in again to the same account after your session has ended uses the phone's existing place
  in your account instead of taking another device slot. This also works with a prepaid card, and
  when another account was used on the phone in between.
- When logging out cannot remove the phone from your account (for example without a connection), the
  next login to that account on this phone replaces the old entry instead of adding another one.
- If the phone's secure storage is damaged, logging out and in again now repairs it.
- Moving to a new phone with a transfer app no longer takes this phone's login and connection along
  (Android 12 and later). Log in on the new phone instead.

## [1.3.7]

### Changed
- The first Connect after signing in is faster: with an active plan the app gets the connection
  ready in the background right after sign-in (or once a plan is bought), when the service supports
  it. Nothing connects until you tap Connect.
- A new connection is picked up sooner: the app asks for it more often in the first moments.

### Fixed
- Canceling a connect or logging out while the phone is being added to the account no longer
  leaves an unknown device that uses up a slot.
- When the connection drops while the phone is being added to the account, the next try finds the
  phone there instead of adding it a second time.

## [1.3.6]

### Added
- Settings has a DNS page: RouteVPN's own DNS (default), "Block ads" (AdGuard), "Family"
  (Cloudflare, blocks malware and adult sites) or your own servers, by IP address, DNS over TLS
  (DoT) or DNS over HTTPS (DoH). The two blocking services use DoH unless you choose DoT or off.
- The FAQ, privacy policy and terms open in the app when the service has them written, and open
  without internet once they have been read. Until then their links open in the browser as before.
- The registration form names the terms and the privacy policy below "Create account".

### Changed
- Without a link to renew, an ended plan no longer asks to renew or get one.
- The Google Play version has no links to buy or renew a plan, and updates come from Google Play.

### Fixed
- With a hardware keyboard, the screens no longer turn grey while no button has the focus.

### CI
- The AAB of a release is now built from the `googleplay` build type and the APKs from `release`
  as before; the release checks that each has the right one. File names are unchanged.
- `setup-android`, `attest-build-provenance`, `action-gh-release` and `upload-artifact` run on
  Node.js 24 (v4.0.4, v4.2.2, v3.1.0 and v7.0.2): GitHub has deprecated Node.js 20 for actions.

## [1.3.5]

### Added
- The VPN screen can show an offer or news below the plan, when the service has one. The X closes
  it for good; a new message shows again.

## [1.3.4]

### Added
- While connected, the VPN screen shows the download and upload speed and how much data this
  connection has used.

### Changed
- The VPN screen has a new layout: the status, the connection time and a smaller connect button in
  one card, then the server location and the plan. With "Auto" selected it shows the country it is
  connected to. In the last three days of a plan the days left and "Renew" appear.
- A bar at the bottom opens Home, Locations and Menu; it replaces the menu button at the top.
- Split tunnelling moved from Settings to the menu, with "On" or "Off" next to it.

## [1.3.3]

### Added
- "Sign up" on the login screen opens the registration form directly. An address that already has
  an account goes to its password step instead of waiting for a code that would never come.
- The login screen can show a short notice at the top (maintenance, an outage) and a banner above
  the version (an offer, news), when the service has one. Nothing is shown otherwise.

### Changed
- The login screen is simpler: the logo, the field, "Log in" and "Sign up" sit together in the
  middle on phones and tablets. A prepaid card number is grouped in fours while you type it.

## [1.3.2]

### Changed
- Choosing a server location now opens a full list instead of a small dropdown. Each country is
  listed once, with its flag; a country with several cities opens to show them. You can search by
  country or city (in English or Bengali), see how busy each server is (low, medium or high load)
  and find the locations you used recently at the top. The location field on the VPN screen shows
  the country's flag.

## [1.3.1]

### Changed
- The app remembers your plan, its end date, the server locations and the server you last used.
  The VPN screen and the menu show them straight away when the app opens, also without an
  internet connection, and update them in the background. The menu also picks up a name or
  e-mail changed on the website.
- A VPN started from the Quick Settings tile, by Always-on VPN or after a restart now shows its
  connection time and the server it uses on the VPN screen.

### Fixed
- "No internet connection" no longer appears on the VPN screen or in the menu when the phone is
  online but the network or the VPN has just changed: the app retries such a request once on a
  fresh connection. Sending a connect, a card or a payment is never repeated. While the screen
  has your plan and locations, a failed refresh no longer shows an error; the app tries again
  later and when the VPN connects.

## [1.3.0]

### Changed
- Switching region is faster: once your phone has connected once, choosing another location (or
  connecting to a chosen location) goes straight to a server of that region without waiting for
  the RouteVPN servers to set up a new connection. If none of the region's servers answers within
  a few seconds each, the app falls back to the usual connect. AUTO connects as before. The
  connection still restarts briefly while it switches. If the service turns this off, the app
  goes back to the usual connect within 15 minutes.

### Added
- Groundwork for switching servers without reconnecting through the Core (data layer only,
  nothing visible yet): the app reads the device's network profile (`GET
  /devices/{id}/network`) and the `features.local_switching` flag of `/app/config`, checks the
  profile, and keeps it in its own private storage with its `ETag`. It refreshes at start, after
  sign-in or registration, when the VPN connects, every 15 minutes while connected and after a
  network change, at most once a minute and 30 times an hour, honouring `Retry-After`, also
  across app restarts; a `404` removes it, and signing out or a new device registration clears
  it. The debug mock serves a
  sample profile.

## [1.1.3]

### Changed
- The e-mail code and password-reset screens show the 6-digit code in six separate boxes. The box
  for the next digit is outlined in blue, and all boxes turn red when the code is wrong. Pasting
  a whole code, the keyboard's code suggestion and TalkBack work as before.

## [1.1.2]

### Fixed
- Registering in the app keeps the chosen password. The app now sends it with the e-mail code;
  the Core removes a password that the code request does not repeat, so with 1.1.1 and earlier an
  account confirmed in the app had no password afterwards (sign in with an e-mail code or use
  "Forgot password"). The password is kept in memory only until the code is accepted.

## [1.1.1]

### Added
- Split tunnelling (Settings → Split tunnelling, marked NEW): choose apps that bypass RouteVPN
  ("Selected apps bypass VPN") or the only apps that use it ("Only selected apps use VPN"), with
  search and an optional list of system apps. The choice is kept on the phone (also after
  logging out) and applies about 1.5 seconds after the last change, or at once when you leave the
  screen: if RouteVPN is connected it reconnects with the new list, otherwise the list applies at
  the next connect. Apps that are uninstalled leave the list by themselves, and apps that are
  uninstalled, archived or removed with their data kept leave the saved connection without a
  reconnect, so the Quick Settings tile, Always-on VPN and the reconnect after a network change
  keep working; such an app is put back into the connection when it returns. RouteVPN itself is not offered (it keeps using the VPN when other apps bypass it).
  With "Only selected apps use VPN" and no app picked, every app uses the VPN. Search ignores
  Latin accents and finds Bengali letters however they are typed; search and "Show system apps" stay
  above the list. The Settings row shows the state ("Off", "2 apps bypass VPN", …). In English
  and Bengali.
- Menu: a HELP section (FAQ, Support) and an ABOUT section (Privacy Policy, Terms of Service,
  About RouteVPN). The links open in the browser and come from the RouteVPN server; an entry
  without a link is hidden, and so is HELP when it has neither FAQ nor Support.
- About RouteVPN screen: logo, the tagline set on the server (in Bengali when the app is in
  Bengali and the server has one), the website link, and "© <year> <company>".
- Open-source licences screen (from About): every component the app ships, grouped by licence,
  with the copyright notices from their own licence files and each licence text once. The
  licence texts are re-wrapped to the screen width instead of keeping their 80-column lines.

### Changed
- The Renew and Support links now come from the RouteVPN server (`GET /app/config`
  `links`), set by an admin, instead of being fixed when the app is built. The app keeps the last
  links it received for offline use (also after logging out) and hides a link the server does not
  set. The app checks links and texts with the server's own rules (a link is an `https://`
  address in plain ASCII), so a link the server accepted is never hidden; a damaged copy on the
  phone is replaced by the next answer.
- The account screen is now the Menu (also the hamburger button's name for screen readers): one
  card with the account, the plan and a full-width "Renew or change plan" button, then ACCOUNT
  (Devices, Settings), HELP, ABOUT, a card with Log out and Delete account (only Delete account
  in red), and the app version at the bottom. Log out and Delete account work as before.
- Settings: the Quick Settings and logs rows have icons like the Menu, and the Quick Settings
  row has no chevron (it opens a system prompt, not another screen).
- Settings: Split tunnelling is the first row. Menu rows can carry a small chip after the title
  (used for "NEW"); with a large font the title wraps and the chip keeps its size.
- The Quick Settings tile and the reconnect after a network change wait for a connect or a
  split tunnelling change that is in progress instead of running the VPN engine at the same time,
  and a tile tap is decided by what the tile showed when it was tapped.
- The app asks Android to see the apps that have a launcher icon (a `<queries>` entry, no
  `QUERY_ALL_PACKAGES`), so the split tunnelling list works on Android 11 and later.
- Bengali: "Back" is read out the same way ("ফিরে যান") on every screen, and the Menu counts
  devices like the Devices screen.
- The app no longer names its tunnel engine: key-length errors say "Keys must be 32 bytes", and
  the log viewer shows and exports the app's log tags as `RouteVPN/…` (the tags in code stay
  `AmneziaWG/…`). The engine is credited on the open-source licences screen.
- The app's version check and links share one `GET /app/config` call, which is never sent with
  the account's token and never signs anyone out.

### Removed
- Settings: the Version card (app and engine version). The app version stays at the bottom of
  the menu.
- Menu: the "Help & support" row (replaced by Support under HELP).
- Build: the `routevpnRenewUrl` and `routevpnSupportUrl` Gradle properties (and
  `BuildConfig.RENEW_URL` / `SUPPORT_URL`).

## [1.1.0]

### Added
- A RouteVPN Settings screen, opened from the account menu: add the RouteVPN tile to Quick
  Settings (Android 13+), view and export the logs, and see the app and engine versions. In English and Bengali, in the RouteVPN dark design.

### Changed
- The Quick Settings tile turns the RouteVPN connection on and off; before the first connection
  it opens the app. A long press on the tile opens the app (it used to open the old tunnel list).
- The app always uses the built-in AmneziaWG engine, also on rooted phones.
- The app is always dark, like the RouteVPN screens; the separate dark theme switch is gone.
- The emulator workflow's screenshots run captures only the login screen; the tunnel list,
  add-tunnel sheet and QR scanner screenshots were removed with those screens.

### Removed
- The old tunnel list and tunnel editor inherited from AmneziaWG/WireGuard (Settings > Advanced),
  together with adding tunnels from a QR code, a file or by hand, exporting tunnels as a zip
  file, and the old settings screen. The app now only has the RouteVPN screens: login, VPN,
  account, devices and settings.
- The camera permission (it was only used by the QR code scanner).
- The root kernel module mode, the command-line tools installer, the "multiple tunnels at once"
  option and the "allow remote control apps" option.
- Languages other than English and Bengali.
- Tunnels added with the old screens are deleted when the updated app starts; only the RouteVPN
  connection, your sign-in and your settings are kept. A connected old tunnel is disconnected
  first, including one the removed kernel module mode started (this asks for root once). An old
  tunnel you named "RouteVPN" is deleted too instead of being kept as "RouteVPN-old". Save any of those configurations elsewhere before updating if you still need them.
- Build: the `zxing-android-embedded` (QR scanner), `androidx.biometric` and
  `androidx.preference` dependencies.

### Security
- Other apps can no longer turn tunnels on or off: the `SET_TUNNEL_UP`/`SET_TUNNEL_DOWN`
  intents and the `CONTROL_TUNNELS` permission were removed, as were the managed-configuration
  restrictions (admin policy) that only applied to the removed export features.

## [1.0.8]

### Security
- Manual build (`build.yml`) builds only the branch or tag it is started on ("Use workflow
  from"); the `ref` input is gone. Building another ref from a run started on `main` could let
  that code write `main`'s caches, which the signed release restores (CodeQL cache-poisoning
  alerts). The manual build also no longer saves the Go cache.
- Native tunnel library: built with Go 1.26.12 (was 1.25.14, which no longer gets security
  fixes since Go 1.27), and `golang.org/x/crypto` 0.42.0 → 0.61.0, `golang.org/x/net` 0.44.0 →
  0.65.0, `golang.org/x/sys` 0.36.0 → 0.51.0 (Dependabot alerts #1–#16). The flagged code
  (`x/crypto/ssh`, `x/net/html`) is not used by the tunnel; govulncheck now reports no known
  vulnerability, reachable or not. Go 1.27 waits for a staticcheck release that supports it.

## [1.0.7]

### Changed
- The app now talks to the RouteVPN Core API (`/api/v1/` on `routevpnApiBaseUrl`) instead of
  the earlier draft contract: `{"data": …}` responses, the Core's lower-case error codes, the
  profile after every sign-in, e-mail codes that may confirm without signing in (then the
  password step opens), card sign-in that registers the phone in the same call, and account
  deletion with the password or a redeemed card. How the app uses each call:
  `docs/api/core-api.md`; `docs/api/backend-prompt.md` is retired.
- This phone becomes a Core device at its first connect (with a new key pair; the Core never
  takes a public key twice), and registers again by itself when it was removed elsewhere.
  Connecting waits until the server has confirmed the connection (up to 30 seconds).
- Server locations are the Core's regions (`sg`, `us-west`, …): a country with more than one
  region shows the city as well; regions outside the plan are not listed.
- New passwords need at least 12 characters, as the Core requires.
- Staff accounts with two-factor authentication cannot sign in on the phone and get a message
  saying so.
- Error messages for the Core's codes in English and Bengali (account suspended, card in use,
  subscription required, bandwidth limit, connection not ready); messages for codes the Core
  does not send were removed.
- The debug mock API follows the Core contract (test accounts in `MockBackendInterceptor`).

## [1.0.6]

### Added
- Groundwork for RouteVPN accounts, not visible in the app yet: an API client for the RouteVPN
  backend (contract in `docs/api/backend-prompt.md`, now with two-step login and prepaid cards),
  session handling with automatic token refresh, the refresh token encrypted with an Android
  Keystore key (Android 6.0+), prepaid card number checks, and a mock API for debug builds. New
  dependencies: OkHttp 4.12, Retrofit 3.0 and kotlinx.serialization 1.9.
- A network security config refuses cleartext HTTP app-wide and trusts only system CAs outside
  debug builds (`network_security_config.xml`); the VPN tunnel is not affected.
- CI runs the app's JVM unit tests (`:ui:testDebugUnitTest`).
- A new launch screen opens the app: it restores the RouteVPN session and goes to the login screen
  or the VPN screen, on a navy splash without a white flash. The classic tunnel list, editor and QR
  import stay in the app (later under Settings > Advanced); builds without a RouteVPN API still
  open them directly.
- Foundations for the RouteVPN screens: dark navy theme and widget styles from the approved
  designs, all API calls of the contract in the account layer (registration, email codes,
  password reset, devices, VPN config, account deletion and more), a WireGuard key pair created on
  the phone with its private key sealed like the session, the chosen server location, the
  "RouteVPN" tunnel helpers and messages for every API error, in English and Bengali.
- The debug mock API answers every endpoint the app uses (test accounts in
  `MockBackendInterceptor`).
- The API contract (`docs/api/backend-prompt.md`) adds device-bound refresh tokens: a session
  signed in with a Keystore P-256 key can only be refreshed with a signature from that key. It is
  optional for clients; the app does not use it yet.
- The app talks to the RouteVPN API at `https://api.rtlbd.com/v1/` (`routevpnApiBaseUrl` in
  `gradle.properties`). Debug builds use the mock API when built with `-ProutevpnApiBaseUrl=`;
  the emulator tests do this.
- Login in two steps: one field takes an email or a 12-digit RouteVPN prepaid (scratch) card number (Damm check digit). A card
  signs in directly; a known email asks for the password, a new one opens registration, and an
  unverified one opens the 6-digit email code screen. Forgot password sends a code to reset it.
  Errors show under the field they belong to. When the server ends the session, the app returns to
  the login screen and leaves a running VPN alone.
- VPN screen: a large Connect button (off, connecting, connected and plan-ended looks), the plan,
  and a server location list with AUTO first; the choice is remembered and changing it while
  connected reconnects. Connecting creates the phone's WireGuard key once (the private key never
  leaves the phone), fetches a config for this device and keeps it, so Always-on VPN, start on boot
  and the Quick Settings tile work offline. Clear messages for no internet (with Retry), an ended
  or missing plan (Renew), too many devices (opens Devices), no server in a country (use AUTO) and
  a broken server config. A plan that ended while connected disconnects with a notice, and a build
  older than the server's minimum version asks to update.
- Account screen: name and email (or "Card ••••1234" for prepaid card accounts), subscription
  status with a Renew link, Devices, Settings, Help & support, Log out and Delete account. Log out
  disconnects the VPN first, then ends the session and removes the tunnel, the device key and the
  chosen location from the phone. Deleting the account asks for the password (or the card number).
- Devices screen: the account's devices with "x of N devices used", this phone marked, Remove with
  confirmation, and loading, empty and error states with Retry.
- Settings > Advanced: manual tunnels opens the classic tunnel list, editor and QR import. The
  Quick Settings tile opens the start screen when there is no tunnel yet.
- Build properties `routevpnRenewUrl` and `routevpnSupportUrl` for the "Renew plan" and
  "Help & support" links (hidden when empty). New dependency: `androidx.lifecycle:lifecycle-viewmodel-ktx`
  2.9.4, the same version as the lifecycle runtime already in the app, for the screens' ViewModels.
- The RouteVPN tunnel is marked as created by the app: a tunnel the user already had under the
  name "RouteVPN" is kept under "RouteVPN-old" instead of being overwritten, and log out also
  removes renamed copies of the RouteVPN tunnel. A failed token refresh (server busy, no
  connection) shows Retry instead of sending a signed-in user to the login screen, and a connect
  still in progress stops when the user logs out.
- `routevpnApiBaseUrl` and `routevpnApiPins` are checked at build time (https, at least two
  well-formed `sha256/` pins).

### Changed
- Releases are automated: the **Prepare release** workflow bumps the version and versionCode,
  moves the `[Unreleased]` changelog entries into the new version and opens a release pull request;
  merging it lets **Tag release** tag the merge commit and start the release build, which still
  ends in a draft GitHub Release to review and publish. Tagging by hand keeps working.

## [1.0.5]

### Changed
- The AmneziaWG engine (`amneziawg-go`) is updated from v3.1.20260814 to v3.1.20261116, its
  latest release: bug fixes only, no protocol or configuration-format change. Configurations
  with `Jmin` greater than `Jmax` are now refused when the tunnel starts instead of producing
  broken junk packets.

## [1.0.4]

### Removed
- Tunnels can now be added only by scanning a QR code: "Import from file or archive" and "Create
  from scratch" are gone, together with file and archive import.
- Android TV support (the TV launcher entry and its file import screen).

### Changed
- Release builds now take `versionName` from `gradle.properties` and fail when the tag does not
  match it, when `versionCode` is not higher than in every earlier release tag, or when this
  changelog has no section for the version.
- Release assets now include a signed Android App Bundle (`routevpn-<version>-release.aab`),
  `SBOM.spdx.json`, `release.json`, this changelog section and, when a checksum signing key is
  configured, a detached signature of `SHA256SUMS.txt`. Builds carry GitHub build provenance when the
  repository supports artifact attestations.
- APK and AAB signatures and signing certificate fingerprints are verified before publishing.
- New RouteVPN app icon and logo, in the style of RouteDNS: a green shield with a red disc and a
  white keyhole. It replaces the upstream "W" on the launcher icon, the empty tunnel list, the
  Settings version entry and the Quick Settings tile. Android 8+ gets an adaptive icon, Android 13+
  a themed (one-colour) icon. Sources and colours: `docs/brand/`.
- The native tunnel library is built with Go 1.25.14 (was 1.24.2, below what `go.mod` requires).
- Updated AndroidX, Material Components (1.13.0), Kotlin coroutines (1.11.0) and the desugared JDK
  library to their newest versions that still support Android 5.0 (`minSdk` 21).
- CI, release and emulator workflows run on GitHub-hosted `ubuntu-latest` runners instead of the
  self-hosted runner; pull requests from forks get CI again.
- Pull requests get three more CI checks: Go static checks of the native tunnel library (gofmt,
  go vet, staticcheck, govulncheck), a lint and security audit of the workflows (actionlint,
  shellcheck, zizmor) and a dependency review. New pull request template, `CONTRIBUTING.md`,
  `CODE_REVIEW.md`, `CODEOWNERS` and documented branch protection for `main`.
- CodeQL code scanning (`codeql.yml`) builds the Java/Kotlin code with the native submodules and
  uses SHA-pinned actions; its automatic build failed and its unpinned actions failed workflow lint.
- Developer tooling only: `CLAUDE.md` and Claude Code skills in `.claude/skills/` (six RouteVPN
  skills for the AmneziaWG engine, VPN lifecycle, secure storage, tunnel testing, architecture and
  build/release, plus nine unmodified official Android skills from Google). No app code changed.

### Security
- GitHub Actions are pinned to commit SHAs where the SHA could be verified, workflow permissions
  are reduced to what each job needs, and pull requests from forks no longer run on the
  self-hosted runner.
- `softprops/action-gh-release` and `actions/attest-build-provenance` are pinned to commit SHAs.

## [1.0.3]

### Added
- Support for Android 5.0 and 6.0 (`minSdk` 21, previously 24).
- Instrumented smoke tests and a manual emulator workflow (API 21, 23, 24, 26, 29, 34).

### Changed
- `versionCode` 15.

## [1.0.2]

### Changed
- Release workflow creates draft GitHub Releases; GitHub Actions moved to their Node 24 versions.

### Known issues
- Built with the same `versionCode` (14) as 1.0.1, so it does not install as an update over 1.0.1.

## [1.0.1]

### Changed
- Rebranded to RouteVPN; application ID `io.routedns.awg`.

### Fixed
- `PersistentKeepalive` values that are not an integer between 0 and 65535 are rejected when a
  configuration is imported or saved, instead of failing when the tunnel starts.
