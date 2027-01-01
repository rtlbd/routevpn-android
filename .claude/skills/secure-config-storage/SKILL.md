---
name: secure-config-storage
description: Security rules for RouteVPN data - tunnel configs and private keys at rest, Android Keystore, account tokens (JWT access/refresh), secure API client (TLS, certificate pinning, network security config), DataStore preferences, logging and crash-report redaction, backups, exported components, and an OWASP MASVS checklist for a VPN client. Use when storing or transmitting credentials, tokens, configs or keys, adding an API call, adding a manifest component, or reviewing security.
---

# Secure configuration, credentials and API (RouteVPN)

Pair with the vendored Google skills `android-intent-security`, `android-permissions-security` and
`android-jni-security` for platform-level checks. This skill adds what is specific to a VPN client
and to this codebase.

## What is sensitive

| Asset | Where it is today | Exposure if leaked |
|---|---|---|
| Interface `PrivateKey`, peer `PresharedKey` | The "RouteVPN" tunnel config from `FileConfigStore` (`filesDir/RouteVPN.conf`, plain text, app-private). Tunnels imported in older versions are deleted on start (`vpn/LegacyTunnelCleanup`). The app has no way to show, copy, share or export a config | Impersonate the user's device on the VPN server |
| AWG obfuscation values (`H1`–`H4`, `I1`–`I5`, `S*`, `J*`) | Same config files | Lets a censor fingerprint the server |
| Server endpoints | Same | Server blocking |
| Account access/refresh tokens, prepaid card numbers | `account/session/SessionManager` keeps the access token in memory only; the refresh token and user are sealed by `account/store/KeystoreSecretBox` (AES-GCM, API 23+; `UnencryptedSecretBox` on API 21–22) in the DataStore `account`. Card numbers are sent once at sign-in and never stored | Account takeover, subscription abuse |
| RouteVPN device WireGuard key pair | `account/store/DeviceKeyStore`: created on the phone, private key sealed by the same `SecretBox` in the DataStore `account`; only the public key is sent (`POST /vpn/config`). The "RouteVPN" tunnel config (with that private key) is stored by `FileConfigStore` like any tunnel | Impersonate the device on the VPN server |
| This phone's Core device id, its public key, the prepare marker (an account id), the public key of a registration without an answer yet, and the last five public keys of devices from earlier sessions that may still be on the Core | `account/store/DataStoreCoreDeviceStore` in the DataStore `account`, not encrypted (no secret in it). Cleared on every sign-in, sign-out and account deletion (only those last public keys stay: one is added after a session that ended without sign-out or a sign-out that could not remove the device, and goes when that device is used again or removed; they may be other accounts', so account deletion clears only its own), and when this phone is removed from the devices | Low. Never logged |
| Settings (`UserKnobs`, `QuickTileState`, split tunnelling) | DataStore `settings` (`preferencesDataStoreFile("settings")`); split tunnelling keeps on/off, mode and two package lists under `routevpn_split_tunnel_*` (`splittunnel/SplitTunnelStore`), kept after sign-out | Low (package names say which apps are installed: never logged, only counts); never put secrets here |
| Fleet network profile (`account/network`: interface address, DNS, routes, every fleet server's endpoint, public key and AWG obfuscation values; no private key) | Own DataStore `network_profile` (`NetworkProfileStore`, one versioned JSON value with the device id, `ETag` and fetch time, re-checked by `NetworkProfileParser` on every read), from `GET /devices/{id}/network`; a second key `network_profile_limits` holds only refresh timestamps (`RefreshLimits`) and survives the clears below. App-private, not encrypted, like the tunnel config. Cleared on sign-out (`RouteSignOutSteps.clearNetworkProfile`), by a `404` and when the device id changes; a profile of another device id is never returned | Same as the config's endpoints and obfuscation values (server blocking, fingerprinting). Server-supplied input: endpoints, keys and obfuscation keys/values are validated (no newlines, no `#`, known AWG keys only) before anything can turn them into config lines. Never logged (`toString` of the DTOs and models prints counts and key names only) |
| Account snapshot (`account/store/AccountSnapshot`: last plan name, status, end date and device counts, last region list, server of the last config: region, country, city) | Own DataStore `account_snapshot` (`AccountSnapshotStore`, one versioned JSON value with the account id), written by `AccountRepository` from `GET subscriptions/current`, `GET vpn/servers` and the VPN screen's connects. App-private, not encrypted (no secret in it). Read only for the signed-in account id; cleared on every sign-in, sign-out and account deletion | Low (which plan, when it ends, which server). Display only: a stored plan never decides a connect (the Core does). Never logged |
| App links and "about" texts (`appinfo/AppInfo`: renew, support, FAQ, privacy, terms, website, taglines, company) and the last `features.local_switching` with its time | DataStore `app_info` (own file, kept after sign-out), from the public `GET /app/config` | Public values, but treated as untrusted input: re-validated on every read, never logged (`AppInfo.toString` names fields only) |
| FAQ, privacy policy, terms (`pages/PageStore`) | DataStore `app_pages` (own file, kept after sign-out), from the public `GET /app/pages/{page}` | Public texts, untrusted input: plain text only, checked by `PageParser` on arrival and on every read; no links or markup are interpreted |

## Rules

1. **No secrets in code, resources, `BuildConfig`, Gradle files, CI logs or git.** API base URLs are
   fine; API keys are not (anything in an APK is public). Signing material lives only in GitHub
   secrets (see `routevpn-build-release`).
2. **Never log or export secrets.** No `Log.*` of `Config`, `toAwgQuickString()`,
   `toAwgUserspaceString()`, keys, tokens, `Authorization` headers or full API responses (and no
   tunnel names that could identify a user; `LegacyTunnelCleanup` logs counts only). The in-app
   log viewer (`LogViewerActivity`, opened from Settings) exports logcat through a FileProvider, so
   anything logged can end up in a user's bug report. Release builds must not enable HTTP body
   logging. There is no config export (the zip exporter, QR/clipboard copy and the "reveal
   private key" editor were removed); do not add one without a security review. The viewer
   shows and exports the app's `AmneziaWG/` tags as `RouteVPN/` (`util/LogTags`); that is
   presentation only and redacts nothing.
3. **Backups stay off.** `android:allowBackup="false"` is set in `ui/src/main/AndroidManifest.xml`;
   keep it. Some manufacturers' phone-to-phone transfer ignores it on Android 12+, so
   `res/xml/data_extraction_rules.xml` also excludes the DataStores `account`, `account_snapshot` and
   `network_profile` and `RouteVPN.conf`. A new file with account data or sealed values goes in there
   and in `DataExtractionRulesTest`. If you ever enable backup, replace `fullBackupContent="false"`
   with rules too and exclude every `files/*.conf`.
4. **Tokens:** store refresh tokens encrypted with a Keystore-backed AES-GCM key (see below); keep
   access tokens in memory only. Rotate refresh tokens on every use; on 401 refresh once.
   Force re-login only when the Core itself refuses the refresh token (`400` with its error envelope
   and `invalid_token`); any other answer or none keeps the session (`docs/api/core-api.md`, "When the
   refresh fails"). Clear tokens, cached configs and `UserKnobs.runningTunnels` on logout and bring
   the tunnel down first. Do not parse JWTs for authorisation decisions on the client; the server
   decides. Reading `exp` to schedule a refresh is fine.
   `androidx.security:security-crypto` (EncryptedSharedPreferences) is deprecated; do not add it.
5. **Configs at rest:** `FileConfigStore` is app-private and that is the upstream baseline. If you
   add encryption, do it in a new `ConfigStore` implementation (the interface exists:
   `configStore/ConfigStore.kt`) wired in `Application.onCreate`, with a migration path, and keep
   `FileConfigStore` untouched. Note `FileConfigStore.save` truncates then writes (not atomic): write
   to a temp file and rename if you build on it.
6. **Exported components** (the complete list; keep it this short):
   - `launch/LaunchActivity`: launcher (`MAIN`/`LAUNCHER`) and the tile long-press target
     (`QS_TILE_PREFERENCES`). Takes no extras; it only restores the session and routes.
   - `QuickTileService`: guarded by `BIND_QUICK_SETTINGS_TILE`.
   - `BootShutdownReceiver`: `BOOT_COMPLETED`/`ACTION_SHUTDOWN` (system broadcasts); with
     GoBackend it does nothing beyond starting the process at boot (its restore/save paths act
     only for `AwgQuickBackend`, which the app never selects).
   - `GoBackend$VpnService` (from `:tunnel`): guarded by `BIND_VPN_SERVICE`.
   Everything else is `exported="false"`: the RouteVPN screens (including the menu
   `AccountActivity`, `about/AboutActivity` and `about/LicencesActivity`), `RouteSettingsActivity`,
   `splittunnel/SplitTunnelActivity`, `TunnelToggleActivity`, `LogViewerActivity` and its
   FileProvider (grant-uri only), and `splittunnel/PackageRemovedReceiver`
   (`PACKAGE_FULLY_REMOVED`, a protected broadcast only the system sends; the system delivers it
   to unexported receivers, so no other app can reach it; it only removes the package from the
   split-tunnelling lists and from the saved RouteVPN config, without an engine call, so it never
   starts, stops or reconnects the tunnel). The same class is also registered at run time for
   `PACKAGE_REMOVED`, `PACKAGE_ADDED` and `EXTERNAL_APPLICATIONS_(UN)AVAILABLE` (archived and
   keep-data removals, apps that come back; all protected broadcasts; an app that is back is
   re-applied, which can reconnect the tunnel once) with `ContextCompat.registerReceiver(...,
   RECEIVER_NOT_EXPORTED)`; below API 33 that is guarded by the app's signature-level
   `DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION` (merged from androidx.core), and the system, which
   sends the broadcast, still reaches it. Runtime receivers count as components here too: register
   them not exported. There is
   **no** remote-control receiver (`TunnelManager$IntentReceiver`, `SET_TUNNEL_UP/DOWN`) and no
   `CONTROL_TUNNELS` permission any more. New components default to `exported="false"`; a new
   exported one, or one that changes tunnel state from outside the app, needs a security review.
7. **Permissions:** `INTERNET`, `ACCESS_NETWORK_STATE`, `RECEIVE_BOOT_COMPLETED`,
   `SYSTEM_ALERT_WINDOW` (API 34+, tile fallback), `WRITE_EXTERNAL_STORAGE` (API ≤ 28, log
   export). No `CAMERA` (the QR scanner is gone). No managed-configuration restrictions
   (`AdminKnobs`/`app_restrictions.xml` were removed with config export). No
   `QUERY_ALL_PACKAGES`: split tunnelling sees other apps through a `<queries>` entry for
   `MAIN`/`LAUNCHER` intents only.

## Android Keystore pattern (for tokens or config encryption)

```kotlin
// Key: AES-256-GCM, never leaves the TEE/StrongBox, not exportable.
val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
    .setKeySize(256)
    .build()
KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply { init(spec) }.generateKey()
// Encrypt: Cipher "AES/GCM/NoPadding", store iv (12 bytes) + ciphertext; decrypt with GCMParameterSpec(128, iv).
```

- minSdk is 21: `KeyGenParameterSpec` needs API 23. Gate it and decide the API 21–22 behaviour
  explicitly (e.g. app-private storage only), do not silently store plain text under a "secure" name.
- Do **not** require user authentication on the key for VPN configs: Always-on VPN starts the tunnel
  at boot without the user present. (The app has no biometric prompt any more; if UI gating comes
  back, keep it separate from storage encryption.)
- Handle `KeyPermanentlyInvalidatedException` / Keystore loss: wipe and re-fetch from the server,
  never crash in `Application.onCreate`. Any other Keystore error may pass: delete, replace and
  register nothing. `account/store/SealedValues` decides which it is; read sealed values through it,
  and never create a Keystore key while opening. A new sealed value belongs in `SealedValues.KEYS`:
  sign-out deletes the Keystore key when none of them is stored.
- Prefer DataStore (already a dependency) holding encrypted blobs over new crypto libraries.

## API client (RouteVPN backend)

- HTTPS only. Add `res/xml/network_security_config.xml` with `cleartextTrafficPermitted="false"`
  when the first API call lands; do not trust user CAs in release.
- Certificate pinning: pin the SPKI of the issuing CA/intermediate plus a backup pin, with an
  expiry plan; a wrong pin bricks login for every user. Never pin on the VPN data path (the engine
  authenticates by public key).
- Timeouts, no automatic retry on non-idempotent requests, and no tokens in URLs/query strings.
  OkHttp's `retryOnConnectionFailure` stays off; only `account/api/ApiHostInterceptor`
  sends again: any request to the API's next domain while it was not sent yet (no connection, or TLS
  did not prove the domain), and a `GET` also after that. Never extend the second to
  `POST`/`PATCH`/`DELETE`. Domain names from the Core are checked (`ApiHosts`) and never logged.
- Server-supplied configs are untrusted input: parse with `Config.parse()` and surface
  `BadConfigException` through `ErrorMessages`; never execute or eval anything from the payload.
- With Always-on lockdown, API calls only work while the tunnel is up (see `vpn-lifecycle`).
- `GET /app/config` and `GET /app/pages/{page}` are public: `SessionManager.isPublicRequest` sends them without a token and a
  401 there never refreshes or signs out. Only `appinfo/AppInfoRepository` and `pages/PageRepository` call them. Links from it
  are server-supplied input: `AppInfoParser` applies the Core's own rules (`LinkRule`: `https://`
  URLs in printable ASCII with a host and no user info, ≤ 2048 bytes; one-line texts without
  control characters, ZWJ/ZWNJ allowed), so the app and the Core accept the same values;
  `Navigation.openUrl` refuses anything that is not https and hands links to the browser
  (`ACTION_VIEW` in the `BROWSABLE` category), never to a WebView. Never log link values,
  taglines or full responses.
- Do not send device identifiers beyond what the backend contract requires; `Application.USER_AGENT`
  already includes model and build fingerprint, so review it before sending it to the RouteVPN API.

## OWASP MASVS checklist for a change

| MASVS | Check in this repo |
|---|---|
| STORAGE-1/2 | Secrets only in app-private storage or Keystore-encrypted; not in logs, backups or the clipboard (the app has no key/config copy or export). |
| CRYPTO-1/2 | Platform crypto only (Keystore, `Curve25519` in `crypto/` for WireGuard keys); no custom ciphers, no hard-coded keys/IVs. |
| AUTH-1/2 | Server-side session validation, token rotation, logout clears everything. |
| NETWORK-1/2 | TLS everywhere for the API, no cleartext, pinning with backup pin. |
| PLATFORM-1/2/3 | Only the exported components listed in rule 6, each permission-guarded or harmless; no implicit intents carrying secrets; WebViews (none today) not added without review. |
| CODE-1/2/3/4 | minSdk/targetSdk current, dependencies scanned (Dependency review + govulncheck in CI), input validation in the config parser. |
| RESILIENCE | Root/tamper detection is **not** a goal (rooted users are legitimate; `:tunnel` still contains the root-only `AwgQuickBackend`, though the app always uses `GoBackend`). Do not add root blocking. |
| PRIVACY-1/2 | No analytics/ads SDKs in the VPN path; no traffic logging; data minimisation in API calls. |

Report findings using `CODE_REVIEW.md` §2 (Security review requirements).
