# RouteVPN Core API: how the app uses it

The app talks to **RouteVPN Core**, the control plane of the service (repository
`rtlbd/routevpn-core`). The Core's OpenAPI document, `api/openapi/openapi.yaml` in that
repository, is the contract: every path, field, status and error code below comes from it and
from the Core's code. This page records what the app calls, in which order, and what it does with
each answer. If this page and the OpenAPI document disagree, the OpenAPI document wins: fix the
app and this page.

The Core repository's `docs/api/` describes the whole API, including the admin and reseller parts
the app never uses.

## Transport

- Base URL: `routevpnApiBaseUrl` in `gradle.properties` (`https://api.rtlbd.com`). The app
  appends `/api/v1/` (`ApiClientFactory.apiUrl`). HTTPS only; plain HTTP only to `localhost` /
  `127.0.0.1` in tests.
- The API hostname is behind Cloudflare and serves only `/api/` and `/healthz`; the admin API
  and the dashboard's cookie sign-in are not available there. The app sends no
  `X-Token-Transport` header: tokens travel in JSON bodies.
- No certificate pinning: Cloudflare manages the edge certificate and may change it at any time.
  The pinning code in `ApiClientFactory` stays, with no pins configured.
- Every success body is `{"data": …}` (`Envelope`). `204` and `202` have no body.
- Every error is `{"error": {"code", "message", "request_id", "details"}}` with a lower-case
  `code` (`ErrorCodes`). The app shows its own text for each code (`ApiErrorMessages`,
  `strings_errors.xml` in English and Bengali), and the server's `message` only for a code it does
  not know.
- Unknown JSON fields are ignored (`ignoreUnknownKeys`): the Core adds fields within v1.
  The Core itself rejects unknown fields in requests, so the app sends only fields of the spec.

## Sessions

| Call | Answer | App |
|---|---|---|
| `POST auth/login {email, password}` | `200 {mfa_required, tokens?}` | `mfa_required: true` (staff accounts with two-factor authentication) is refused on the phone: `app_two_factor_account`. |
| `POST auth/refresh {refresh_token}` | `200 {data: TokenPair}` | `SessionManager` refreshes once on a `401` and repeats the request; `400 invalid_token` ends the session. |
| `POST auth/logout` (no body, access token) | `204` | Revokes this session only. |
| `GET profile` | `{id, kind, email, email_verified, card_last4, display_name, …}` | `kind` is `email` or `card`; a card account's `email` is a placeholder and is not shown. |
| `PATCH profile {display_name}` | `200` profile | Sets the name typed at registration once the account is confirmed. |

The access token lives in memory only; the refresh token is stored encrypted
(`DataStoreTokenStore`, Android Keystore key). The `TokenPair` carries no user, so after every
sign-in the app reads `GET profile` with the new access token before it saves the session.

## Login (two steps)

Step 1 takes an e-mail address or a 12-digit card number.

- E-mail: `POST auth/identify {email}` → `{exists, email_verified}`.
  - `exists` and confirmed: password step, then `auth/login`.
  - `exists`, not confirmed: code step (`auth/resend-code {email, purpose: "verify_email"}`
    sends a code).
  - not `exists`: registration.
- Card number: checked on the phone first (12 digits, Damm check digit, the same algorithm as
  the Core's `internal/cards/number.go`), then `POST cards/activate` (below).

Registration and codes:

| Call | Answer | App |
|---|---|---|
| `POST auth/register {email, password}` | always `202` | The Core answers the same whether or not the address has an account, so the code screen opens either way. The name is kept on the phone and sent with `PATCH profile` after the code. |
| `POST auth/verify-email/code {email, code, password?}` | `200 {data: TokenPair}` or `204` | Whoever confirms an address with a code becomes the account's owner (Core ADR-0031, amendment of 2026-12-13): the password becomes `password`, or none when it is left out, and earlier sessions end. The app sends the password registered in the same process for that address, kept in memory only; after a restart, or when the code screen was opened from sign-in, it sends none and the user sets one with "Forgot password". `200`: signed in. `204`: confirmed but no session was started (the address was registered before); the app opens the password step with a notice. Wrong or expired code: `401 invalid_login_code`. |
| `POST auth/forgot-password {email}` | `202` | |
| `POST auth/reset-password/code {email, code, new_password}` | `204` | Then the password step. |
| `POST auth/resend-code {email, purpose}` | `202` | `purpose` is `verify_email` or `reset_password`. The app waits 60 s between requests. |

New passwords: at least 12 characters (Core `MinPasswordLength`), checked on the phone; the Core
also refuses a password equal to the e-mail address or one repeated character
(`422 validation_failed`). Sign-in accepts any non-empty password.

## Prepaid cards

- `POST cards/activate {code, device: {name, platform: "android", app_version, public_key}}`
  signs in with a card (no account needed) and registers this phone in the same call:
  `{tokens, device, subscription, rebound}`. `201` for a new card account, `200` when the card
  signs its account in again (`rebound`, for example on a new phone); a card account keeps one
  device, so the new one replaces the old. A card whose time has run out still signs in, with
  `device: null` and `subscription: null`: the app shows the account as expired.
- Errors: `422 invalid_card`; `409 card_in_use` (the card was redeemed by an e-mail account: sign
  in to that account instead); `429 rate_limited`.
- `POST cards/redeem {code}` adds a card's time to the signed-in account. The repository method
  exists (`AccountRepository.redeemCard`); the app has no screen for it yet.

## Subscription

- `GET subscriptions/current` → the active or suspended subscription with `devices_used`, or
  `data: null`.
- With `null`, `GET subscriptions?limit=1` → the newest one (also expired), shown as expired; an
  empty list means the account never had one.

## This phone as a Core device

The phone makes its own AmneziaWG key pair (`DeviceKeyStore`, private key sealed with an Android
Keystore key) and registers only the public key. The private key never leaves the phone; the
Core's config has no `PrivateKey` line and the app adds it (`RouteConfig`). This is the Core's
client-generated key mode (ADR-0007); the Core's server-generated keys (ADR-0034) are for the
dashboard and are not used by the app.

The phone registers lazily, at the first connect (`AccountRepository.ensureDevice`):

1. If a Core device id is stored (`DataStoreCoreDeviceStore`) and its public key is the current
   one, it is used.
2. Otherwise the app makes a **new** key pair (the Core never accepts a public key twice, not
   even after the device is removed) and calls
   `POST devices {name, platform: "android", app_version, public_key}` → `201 Device`, then
   stores the id with the key.

Errors: `403 subscription_required`, `409 device_limit_reached` (the app opens Devices),
`409 conflict` (key already registered; a new key pair is made on the next try),
`429 rate_limited` (10 registrations an hour per account).

Devices screen: `GET devices` (this phone is marked by the stored id), `DELETE devices/{id}` →
`204`. Removing this phone clears the stored id. Sign-out removes this phone
(`DELETE devices/{id}`) and then calls `auth/logout`.

## Locations and connect

- `GET vpn/servers` → `[{region_code, country_code, cities, load, allowed}]`. The app lists the
  regions with `allowed: true`, plus AUTO. Region codes are lower case (`sg`, `us-east`); when a
  country has more than one region, the city is shown with the country.
- `POST vpn/connect {device_id, region_code?}` (no `region_code` for AUTO) → `201` new or `200`
  existing connection `{id, status, server, config?}`.
- While `status` is `provisioning`, the app polls `GET vpn/connections/{id}` (every second, up to
  30 s) until it is `active`; then `config.text` is the tunnel configuration without
  `PrivateKey`.

| Answer | App |
|---|---|
| `403 subscription_required` | Connect is disabled; Renew is offered. |
| `403 forbidden` | The region is not in the plan: `app_region_not_allowed`, AUTO is suggested. |
| `403 bandwidth_limit_reached` | Message. |
| `503 no_server_available` | AUTO is suggested (or Retry when AUTO was chosen). |
| `404 not_found`, `409 conflict` | This phone was removed or revoked elsewhere: the stored id is cleared, the phone registers again with a new key and the connect is tried once more. |
| still `provisioning` after 30 s, or `failed` | `app_connection_not_ready`, Retry. |

## Account deletion

`POST profile/delete` with `{password}` for e-mail accounts (wrong: `401 invalid_credentials`)
or `{card_code}` (a card the account redeemed) for card accounts (wrong: `422 invalid_card`) →
`204`. The app then removes its session, tunnel and keys.

## App config

`GET app/config?platform=android` → `{platform, min_version_code, latest_version_code,
update_url, links, about}`:

```json
{"data": {"platform": "android", "min_version_code": 10, "latest_version_code": 12, "update_url": "https://…",
  "links": {"renew": "https://…", "support": "https://…", "faq": null, "privacy": "https://…", "terms": "https://…", "website": "https://…"},
  "about": {"tagline": {"en": "…", "bn": "…"}, "company": "Route Technologies"}}}
```

- **Public.** `SessionManager` never adds the access token to it, never refreshes for it and never
  signs out because of it (like `auth/*`): it works signed out and with a dead session.
- **One owner.** Every caller goes through `appinfo/AppInfoRepository`: the login screen's
  update check (`AppUpdateCheck`), the VPN screen's (`VpnController`, port
  `VpnAccountSource.appConfig`), the Menu and the About screen. Concurrent callers share one call; a
  success is reused for 5 minutes, a failure is not.
- **Version check.** Below `min_version_code` the app asks for an update. Only a live answer
  decides it: the stored links copy has no version fields, and a failure (offline, 5xx) never
  asks for an update, so the check cannot lock anyone out.
- **Links and texts** (`links`, `about`; all keys always sent, each value a string or null) are
  set by an admin in the Core. The app checks every field with the same rules as the Core's
  `appinfo.Normalize` (`appinfo/AppInfoParser`, links in `appinfo/LinkRule`), so it never hides a
  value the Core saved and never shows one the Core would refuse. Values are trimmed as Go's
  `strings.TrimSpace` does. A link starts with `https://` (lower case), is printable ASCII
  without a backslash (anything else percent-encoded, an internationalised host in its `xn--`
  form), has well-formed `%` escapes in its path and fragment, no user name or password, a host
  that is a domain name (labels of letters, digits, `-` and `_`, the last one not a number), an
  IPv4 address or an IPv6 address in brackets, a port from 1 to 65535 if any, and at most 2048
  bytes. `tagline.en`, `tagline.bn` (at most 160 code points) and `company` (at most 100) are
  single lines without control or format characters, except zero-width non-joiner/joiner
  (Bengali needs them). `LinkRuleTest` carries the Core's `TestCheckLink` vectors: change both
  sides together. Null or empty means unset; an invalid field
  becomes null without affecting the others, and texts are refused, never truncated. `links`
  and `about` are read as raw JSON, so a malformed block cannot fail the response (and skip a
  forced update); a block that is not an object counts as not sent. The Core sends `"links":
  null` and `"about": null` when it cannot read its record ("not available now"): the app then
  keeps its stored copy, while a null member inside a block ("not set") hides that entry.
- **Stored copy.** A success that carries a block replaces that block in the DataStore
  `app_info` (`appinfo/AppInfoStore`, one versioned JSON value, checked again on every read; a
  field null in the answer becomes null). A damaged file is replaced by an empty one
  (`AppInfoStore.corruptionHandler`), so the next answer is stored again. A Core that does not send the keys keeps the stored
  copy. Sign-out does not clear it. A null link hides its button (Renew on the VPN screen and in
  the Menu; FAQ, Support, Privacy Policy and Terms of Service in the Menu; Website on the About
  screen; a tagline that is null for the app's language falls back to English and hides when
  both are null); links open in the browser through `Navigation.openUrl`
  (https only).

## App-only error codes

Outcomes the app makes itself, never sent by the Core (prefix `app_`): `app_invalid_card_format`,
`app_not_signed_in`, `app_two_factor_account`, `app_region_not_allowed`,
`app_connection_not_ready`.

## Debug mock

Debug builds with an empty `routevpnApiBaseUrl` use `MockBackendInterceptor`, which follows this
page (envelopes, codes, the device and connect flow, sample `app/config` links and texts on
`example.com`). Its KDoc lists the test accounts. JVM tests
run the whole client stack against it (`MockBackendInterceptorTest`, `AuthFlowMockBackendTest`,
`VpnMockBackendTest`).
