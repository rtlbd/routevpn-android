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
| Interface `PrivateKey`, peer `PresharedKey` | Config files from `FileConfigStore` (`filesDir/<name>.conf`, plain text, app-private) | Impersonate the user's device on the VPN server |
| AWG obfuscation values (`H1`–`H4`, `I1`–`I5`, `S*`, `J*`) | Same config files | Lets a censor fingerprint the server |
| Server endpoints | Same | Server blocking |
| Account access/refresh tokens, prepaid card numbers | `account/session/SessionManager` keeps the access token in memory only; the refresh token and user are sealed by `account/store/KeystoreSecretBox` (AES-GCM, API 23+; `UnencryptedSecretBox` on API 21–22) in the DataStore `account`. Card numbers are sent once at sign-in and never stored | Account takeover, subscription abuse |
| RouteVPN device WireGuard key pair | `account/store/DeviceKeyStore`: created on the phone, private key sealed by the same `SecretBox` in the DataStore `account`; only the public key is sent (`POST /vpn/config`). The "RouteVPN" tunnel config (with that private key) is stored by `FileConfigStore` like any tunnel | Impersonate the device on the VPN server |
| Settings (`UserKnobs`) | DataStore `settings` (`preferencesDataStoreFile("settings")`) | Low; never put secrets here |

## Rules

1. **No secrets in code, resources, `BuildConfig`, Gradle files, CI logs or git.** API base URLs are
   fine; API keys are not (anything in an APK is public). Signing material lives only in GitHub
   secrets (see `routevpn-build-release`).
2. **Never log or export secrets.** No `Log.*` of `Config`, `toAwgQuickString()`,
   `toAwgUserspaceString()`, keys, tokens, `Authorization` headers or full API responses. The in-app
   log viewer (`LogViewerActivity`) exports logcat through a FileProvider, so anything logged can
   end up in a user's bug report. Release builds must not enable HTTP body logging.
3. **Backups stay off.** `android:allowBackup="false"` is set in `ui/src/main/AndroidManifest.xml`;
   keep it. If you ever enable backup, add `dataExtractionRules`/`fullBackupContent` that exclude
   `files/*.conf`, DataStore, and token storage.
4. **Tokens:** store refresh tokens encrypted with a Keystore-backed AES-GCM key (see below); keep
   access tokens in memory only. Rotate refresh tokens on every use; on 401 refresh once, then
   force re-login. Clear tokens, cached configs and `UserKnobs.runningTunnels` on logout and bring
   the tunnel down first. Do not parse JWTs for authorisation decisions on the client; the server
   decides. Reading `exp` to schedule a refresh is fine.
   `androidx.security:security-crypto` (EncryptedSharedPreferences) is deprecated; do not add it.
5. **Configs at rest:** `FileConfigStore` is app-private and that is the upstream baseline. If you
   add encryption, do it in a new `ConfigStore` implementation (the interface exists:
   `configStore/ConfigStore.kt`) wired in `Application.onCreate`, with a migration path, and keep
   `FileConfigStore` untouched. Note `FileConfigStore.save` truncates then writes (not atomic): write
   to a temp file and rename if you build on it.
6. **Exported components** (keep the existing protection when editing the manifest):
   - `TunnelManager$IntentReceiver`: exported, guarded by
     `${applicationId}.permission.CONTROL_TUNNELS` (`protectionLevel="dangerous"`) **and**
     `UserKnobs.allowRemoteControlIntents` (off by default).
   - `QuickTileService`: `BIND_QUICK_SETTINGS_TILE`.
   - `GoBackend$VpnService`: `BIND_VPN_SERVICE`, not exported.
   - The log FileProvider: not exported, grant-uri only.
   New components default to `exported="false"`.
7. **Admin policy:** `AdminKnobs` reads managed restrictions (`app_restrictions.xml`,
   `disable_config_export`). Respect it in any new export/share feature (QR, file, clipboard).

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
  at boot without the user present. (`BiometricAuthenticator` already gates revealing the private
  key in `TunnelEditorFragment`; keep UI gating separate from storage encryption.)
- Handle `KeyPermanentlyInvalidatedException` / Keystore loss: wipe and re-fetch from the server,
  never crash in `Application.onCreate`.
- Prefer DataStore (already a dependency) holding encrypted blobs over new crypto libraries.

## API client (RouteVPN backend)

- HTTPS only. Add `res/xml/network_security_config.xml` with `cleartextTrafficPermitted="false"`
  when the first API call lands; do not trust user CAs in release.
- Certificate pinning: pin the SPKI of the issuing CA/intermediate plus a backup pin, with an
  expiry plan; a wrong pin bricks login for every user. Never pin on the VPN data path (the engine
  authenticates by public key).
- Timeouts, no automatic retry on non-idempotent requests, and no tokens in URLs/query strings.
- Server-supplied configs are untrusted input: parse with `Config.parse()` and surface
  `BadConfigException` through `ErrorMessages`; never execute or eval anything from the payload.
- With Always-on lockdown, API calls only work while the tunnel is up (see `vpn-lifecycle`).
- Do not send device identifiers beyond what the backend contract requires; `Application.USER_AGENT`
  already includes model and build fingerprint, so review it before sending it to the RouteVPN API.

## OWASP MASVS checklist for a change

| MASVS | Check in this repo |
|---|---|
| STORAGE-1/2 | Secrets only in app-private storage or Keystore-encrypted; not in logs, backups, clipboard (clipboard copy of keys exists via `ClipboardUtils` — keep it user-initiated). |
| CRYPTO-1/2 | Platform crypto only (Keystore, `Curve25519` in `crypto/` for WireGuard keys); no custom ciphers, no hard-coded keys/IVs. |
| AUTH-1/2 | Server-side session validation, token rotation, logout clears everything. |
| NETWORK-1/2 | TLS everywhere for the API, no cleartext, pinning with backup pin. |
| PLATFORM-1/2/3 | Exported components permission-guarded; no implicit intents carrying secrets; WebViews (none today) not added without review. |
| CODE-1/2/3/4 | minSdk/targetSdk current, dependencies scanned (Dependency review + govulncheck in CI), input validation in the config parser. |
| RESILIENCE | Root/tamper detection is **not** a goal: the app has a root-only kernel backend (`AwgQuickBackend`). Do not add root blocking. |
| PRIVACY-1/2 | No analytics/ads SDKs in the VPN path; no traffic logging; data minimisation in API calls. |

Report findings using `CODE_REVIEW.md` §2 (Security review requirements).
